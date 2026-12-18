"""Add Extra Boost (ConvergeToSetSpeed) on the OP ("upstream") planner: port off/on, same boost as the StarPilot planner, never with
Set Speed Assist, the onroad badge field, StarPilot planner unchanged.

Scripted planner tests (static / unit test), not road evidence. The planners run their real code; only the MPC solver is whatever the
host has (these frames are an open road, where the MPC candidate and the cruise candidate are well above the boost)."""
import ast
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import numpy as np

from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR
from openpilot.common.params import Params
from openpilot.selfdrive.controls.lib.longitudinal_planner import LongitudinalPlanner as StarPilotPlanner
from openpilot.starpilot.longitudinal import encouragement, sp_planner_only
from openpilot.starpilot.longitudinal.encouragement import MAX_BOOST
from openpilot.starpilot.longitudinal.set_speed_assist.controller import SetSpeedAssistController
from openpilot.starpilot.longitudinal.set_speed_assist.tests.helpers import FakeParams
from openpilot.starpilot.longitudinal.tests.test_conditional_handoff import DRIVE
from openpilot.starpilot.longitudinal.tests.test_encouragement import frame
from openpilot.starpilot.longitudinal.upstream import extra_boost_port, force_stop_port
from openpilot.starpilot.longitudinal.upstream.mpc import T_IDXS
from openpilot.starpilot.longitudinal.upstream.planner import LongitudinalPlanner as UpstreamPlanner

SPEED = 20.
FRAMES = 230


def car_params():
  cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)
  cp.openpilotLongitudinalControl = True
  return cp


def make_frame(tick, *, a_desired=0., gas=False, force_decel=False, set_kph=None):
  sm, now = frame(tick)
  sm.all_checks = lambda services=None: True  # the upstream planner publishes with no service list
  sm['carState'].vEgo = SPEED
  sm['carState'].aEgo = 0.
  sm['carState'].gasPressed = gas
  if set_kph is not None:
    sm['carState'].vCruise = set_kph
  sm['controlsState'].forceDecel = force_decel
  sm['selfdriveState'].enabled = True
  sm['carControl'].longActive = True
  sm['modelV2'].action.desiredAcceleration = a_desired
  return sm, now


class Run:
  """One planner. kind: 'upstream' or 'starpilot'. assist: the SetSpeedAssist param (None leaves the planner's own controller)."""

  def __init__(self, kind, *, assist=None):
    self.kind = kind
    self.planner = (UpstreamPlanner if kind == 'upstream' else StarPilotPlanner)(car_params(), init_v=SPEED)
    if assist is not None:
      self.planner.set_speed_assist = SetSpeedAssistController(params=FakeParams(SetSpeedAssist=assist), dt=.05)
      self.assist_params = self.planner.set_speed_assist.params

  def step(self, tick, extra, *, drive_id=DRIVE, **frame_args):
    sm, now = make_frame(tick, **frame_args)
    if self.kind == 'upstream':
      self.planner.update(sm, now_ns=now, drive_id=drive_id, extra_boost=extra)
    else:
      self.planner.update(sm, now_ns=now, drive_id=drive_id, experimental_speed_nudge=extra)
    self.sm = sm
    return self

  @property
  def boost(self):
    return (self.planner.extra_boost_state if self.kind == 'upstream' else self.planner.encouragement).boost

  def state(self):
    p = self.planner
    return (float(p.output_a_target), float(p.a_cruise), str(p.mpc.source), bool(p.output_should_stop), float(p.extra_boost_mps2),
            float(p.accel_boost_added), tuple(float(x) for x in p.v_desired_trajectory[:4]))

  def published(self, *, drive_id=DRIVE):
    pm = Mock()
    if self.kind == 'upstream':
      self.planner.publish(self.sm, pm, starpilot_plan=(drive_id, False))
      sent = {call.args[0]: call.args[1] for call in pm.send.call_args_list}
      return sent['starpilotLongitudinalPlan']
    self.planner.plan_drive_id = drive_id
    self.planner.publish(self.sm, pm)
    return {call.args[0]: call.args[1] for call in pm.send.call_args_list}['starpilotLongitudinalPlan']


class OffTests(unittest.TestCase):
  def test_off_leaves_the_stock_planner_unchanged(self):
    default, off = Run('upstream'), Run('upstream')
    for tick in range(FRAMES):
      args = {'a_desired': .1 * ((tick // 20) % 3), 'gas': 60 <= tick < 90}
      self.assertEqual(default.step(tick, False, **args).state(), off.step(tick, False, **args).state())
      self.assertEqual(off.planner.extra_boost_mps2, 0.)
    self.assertIsNone(off.planner.extra_boost_state.drive_id)  # Encouragement never ran

  def test_off_companion_is_exactly_the_force_stop_companion(self):
    run = Run('upstream')
    for tick in range(60):
      run.step(tick, False)
    sm = run.sm
    pm = Mock()
    run.planner.publish(sm, pm, starpilot_plan=(DRIVE, False))
    plan, companion = (next(c.args[1] for c in pm.send.call_args_list if c.args[0] == name)
                       for name in ('longitudinalPlan', 'starpilotLongitudinalPlan'))
    expected = force_stop_port.companion(plan, None, drive_id=DRIVE, distance_braking=False,
                                         planner_cruise_speed=run.planner.planner_cruise_speed)
    self.assertEqual(companion.to_bytes(), expected.to_bytes())
    self.assertEqual(companion.starpilotLongitudinalPlan.extraBoostMps2, 0.)

  def test_other_gates_keep_the_stock_output(self):
    for defect in ('gas', 'force_decel', 'no_drive'):
      with self.subTest(defect=defect):
        stock, selected = Run('upstream'), Run('upstream')
        for tick in range(120):
          args = {'gas': defect == 'gas', 'force_decel': defect == 'force_decel'}
          drive_id = 0 if defect == 'no_drive' else DRIVE
          a = stock.step(tick, False, drive_id=drive_id, **args)
          b = selected.step(tick, True, drive_id=drive_id, **args)
          self.assertEqual(a.state(), b.state())
          self.assertEqual(b.boost, 0.)


class OnTests(unittest.TestCase):
  def test_coasting_is_boosted_like_the_starpilot_planner(self):
    upstream, starpilot, stock = Run('upstream'), Run('starpilot'), Run('upstream')
    boosted = False
    for tick in range(FRAMES):
      up, sp, base = upstream.step(tick, True), starpilot.step(tick, True), stock.step(tick, False)
      self.assertAlmostEqual(up.boost, sp.boost, places=9, msg=tick)
      self.assertAlmostEqual(up.planner.output_a_target, sp.planner.output_a_target, places=9, msg=tick)
      self.assertAlmostEqual(up.planner.extra_boost_mps2, sp.planner.extra_boost_mps2, places=9, msg=tick)
      self.assertLessEqual(up.planner.output_a_target, up.planner.a_cruise + 1e-6)
      boosted |= up.planner.output_a_target > base.planner.output_a_target + .05
    self.assertTrue(boosted)
    self.assertAlmostEqual(upstream.boost, MAX_BOOST)
    self.assertAlmostEqual(float(upstream.planner.output_a_target), MAX_BOOST, delta=.01)
    self.assertAlmostEqual(upstream.planner.extra_boost_mps2, MAX_BOOST, delta=.01)
    self.assertEqual(float(stock.planner.output_a_target), 0.)  # the stock candidate chain alone leaves this coast alone

  def test_boost_never_passes_the_mpc_candidate(self):
    LIMIT = .3

    def limited(run):  # the MPC candidate (a lead, say) allows only LIMIT m/s^2: the boost may not go past it
      mpc, original = run.planner.mpc, run.planner.mpc.update

      def update(*args, **kwargs):
        original(*args, **kwargs)
        mpc.a_solution = np.full_like(mpc.a_solution, LIMIT)
        mpc.v_solution = SPEED + LIMIT * T_IDXS
      mpc.update = update
      return run

    upstream, starpilot = limited(Run('upstream')), limited(Run('starpilot'))
    for tick in range(FRAMES):
      up, sp = upstream.step(tick, True), starpilot.step(tick, True)
      self.assertLessEqual(up.planner.output_a_target, LIMIT + 1e-6)
      self.assertAlmostEqual(up.planner.output_a_target, sp.planner.output_a_target, places=9, msg=tick)
    self.assertGreater(upstream.boost, 0.)
    self.assertAlmostEqual(float(upstream.planner.output_a_target), LIMIT, delta=.01)  # lifted all the way up to it, and no further

  def test_stopped_or_blocked_frames_publish_no_boost(self):
    for defect in ('gas', 'force_decel', 'no_drive'):
      with self.subTest(defect=defect):
        run = Run('upstream')
        for tick in range(FRAMES):
          run.step(tick, True, drive_id=0 if defect == 'no_drive' else DRIVE, gas=defect == 'gas', force_decel=defect == 'force_decel')
          self.assertEqual(run.planner.extra_boost_mps2, 0.)
          self.assertEqual(run.boost, 0.)

  def test_the_badge_field_is_published_in_the_companion(self):
    upstream, starpilot = Run('upstream'), Run('starpilot')
    for tick in range(FRAMES):
      upstream.step(tick, True)
      starpilot.step(tick, True)
    up, sp = upstream.published(), starpilot.published()
    self.assertAlmostEqual(up.starpilotLongitudinalPlan.extraBoostMps2, MAX_BOOST, delta=.01)
    self.assertEqual(up.starpilotLongitudinalPlan.extraBoostMps2, sp.starpilotLongitudinalPlan.extraBoostMps2)
    self.assertTrue(up.valid)
    self.assertEqual(up.starpilotLongitudinalPlan.driveStartMonoTime, DRIVE)
    self.assertEqual(up.starpilotLongitudinalPlan.version, 1)


class ExclusivityTests(unittest.TestCase):
  def test_set_speed_assist_wins_on_both_planners(self):
    for kind in ('upstream', 'starpilot'):
      with self.subTest(planner=kind):
        both, assist_only = Run(kind, assist=True), Run(kind, assist=True)
        for tick in range(FRAMES):
          a, b = both.step(tick, True), assist_only.step(tick, False)
          self.assertTrue(a.planner.set_speed_assist_active)
          self.assertEqual(a.state(), b.state())
          self.assertEqual(a.boost, 0.)
          self.assertEqual(a.planner.extra_boost_mps2, 0.)
        self.assertEqual(both.published().starpilotLongitudinalPlan.extraBoostMps2, 0.)

  def test_switching_set_speed_assist_on_stops_a_running_boost(self):
    for kind in ('upstream', 'starpilot'):
      with self.subTest(planner=kind):
        run = Run(kind, assist=False)
        for tick in range(100):
          run.step(tick, True)
        self.assertGreater(run.boost, 0.)
        run.assist_params.values['SetSpeedAssist'] = True
        for tick in range(100, 160):
          run.step(tick, True)
          if run.planner.set_speed_assist_active:
            self.assertEqual(run.planner.extra_boost_mps2, 0.)
        self.assertTrue(run.planner.set_speed_assist_active)
        self.assertEqual(run.boost, 0.)

  def test_saved_settings_with_both_on_leave_extra_boost_off_and_assist_on(self):
    from openpilot.starpilot.longitudinal.set_speed_assist import controller
    with tempfile.TemporaryDirectory() as directory:
      params = Params(directory)
      for key in ('ConvergeToSetSpeed', 'SetSpeedAssist'):
        Path(params.get_param_path(key)).write_bytes(b'1')
      port = extra_boost_port.create(params, car_params())
      assert port is not None
      self.assertFalse(port.sample(1))
      self.assertTrue(controller.SetSpeedAssistController(params=params)._read_enabled())
      Path(params.get_param_path('SetSpeedAssist')).write_bytes(b'0')
      self.assertTrue(port.sample(2_000_000_000))
      self.assertFalse(controller.SetSpeedAssistController(params=params)._read_enabled())


class WiringTests(unittest.TestCase):
  def test_create_is_none_unless_saved_on_with_openpilot_long_and_not_icbm(self):
    with tempfile.TemporaryDirectory() as on_dir, tempfile.TemporaryDirectory() as off_dir, tempfile.TemporaryDirectory() as unset_dir:
      on, off, unset = Params(on_dir), Params(off_dir), Params(unset_dir)
      Path(on.get_param_path('ConvergeToSetSpeed')).write_bytes(b'1')
      Path(off.get_param_path('ConvergeToSetSpeed')).write_bytes(b'0')
      self.assertIsNotNone(extra_boost_port.create(on, car_params(), icbm=False))
      self.assertIsNone(extra_boost_port.create(off, car_params(), icbm=False))  # setting off: stock plannerd, nothing registered
      self.assertIsNone(extra_boost_port.create(unset, car_params(), icbm=False))  # only a saved On counts, as sample() reads it
      self.assertIsNone(extra_boost_port.create(None, car_params(), icbm=False))
      self.assertIsNone(extra_boost_port.create(on, car_params(), icbm=True))
      self.assertIsNone(extra_boost_port.create(on, SimpleNamespace(openpilotLongitudinalControl=False), icbm=False))
      self.assertIsNone(extra_boost_port.create(Mock(), car_params(), icbm=False))  # a mock's truthy get_bool is not a saved On

  def test_port_reads_the_saved_setting(self):
    with tempfile.TemporaryDirectory() as directory:
      params = Params(directory)
      Path(params.get_param_path('ConvergeToSetSpeed')).write_bytes(b'1')
      port = extra_boost_port.create(params, car_params())
      assert port is not None
      self.assertTrue(port.sample(1))
      Path(params.get_param_path('ConvergeToSetSpeed')).write_bytes(b'0')
      self.assertTrue(port.sample(500_000_000))  # read about once a second
      self.assertFalse(port.sample(2_000_000_000))

  def test_the_logic_is_the_starpilot_planners(self):
    self.assertIs(extra_boost_port.Encouragement, encouragement.Encouragement)
    self.assertIs(extra_boost_port.NudgePreferences, encouragement.NudgePreferences)
    self.assertIs(extra_boost_port.road_lateral_accel, encouragement.road_lateral_accel)

  def test_upstream_plannerd_hosts_the_port_and_publishes_the_companion(self):
    source = (Path(__file__).parents[1] / 'upstream' / 'plannerd.py').read_text()
    ast.parse(source)
    self.assertIn("extra_boost_port.create(params, CP, icbm=icbm_planner)", source)
    self.assertIn("extra_boost=extra_boost_on", source)
    self.assertIn("extra_boost is not None) and", source)  # deviceState is subscribed for the drive id
    self.assertIn("force_stop is not None or icbm_planner or extra_boost_on", source)

  def test_the_setting_is_no_longer_starpilot_only(self):
    self.assertNotIn('ConvergeToSetSpeed', sp_planner_only.SP_ONLY_KEYS)
    self.assertIn('RelaxedPersonalityBoostStrength', sp_planner_only.SP_ONLY_KEYS)  # the per-personality scales stay StarPilot-only


if __name__ == '__main__':
  unittest.main()
