"""Approaching lead buffer on the OP ("upstream") planner: port off/on, rate limit, lane-gap priority, StarPilot planner unchanged."""
import ast
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

import numpy as np
from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR
from openpilot.common.params import Params
from openpilot.selfdrive.controls.lib.longitudinal_planner import LongitudinalPlanner as StarPilotPlanner
from openpilot.starpilot.lateral.lane_change_preferences import LaneChangePolicy
from openpilot.starpilot.longitudinal import sp_planner_only
from openpilot.starpilot.longitudinal.lead_approach import SOURCES
from openpilot.starpilot.longitudinal.tests.test_cruise_ceiling import snapshot
from openpilot.starpilot.longitudinal.tests.test_lead_approach_planner import DRIVE_NS, KEY, Frame
from openpilot.starpilot.longitudinal.upstream import lead_approach_port
from openpilot.starpilot.longitudinal.upstream.mpc import get_T_FOLLOW
from openpilot.starpilot.longitudinal.upstream.planner import LongitudinalPlanner as UpstreamPlanner

SPEED = 21.535


class LeadApproachPortTests(unittest.TestCase):
  def setUp(self):
    self.cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)
    self.assertTrue(self.cp.openpilotLongitudinalControl)
    self.base = float(get_T_FOLLOW(Frame(0)['selfdriveState'].personality))

  def planner(self):
    return UpstreamPlanner(self.cp, init_v=SPEED)

  def recorded(self, planner):
    calls = []
    original = planner.mpc.update
    def record(*args, **kwargs):
      calls.append(kwargs.get('follow_seconds'))
      return original(*args, **kwargs)
    planner.mpc.update = record
    return calls

  def test_a_port_off_leaves_the_stock_planner_unchanged(self):
    with tempfile.TemporaryDirectory() as directory:
      params = Params(directory)
      port = lead_approach_port.create(params, self.cp)
      self.assertIsNotNone(port)
      stock, off = self.planner(), self.planner()
      stock_calls, off_calls = self.recorded(stock), self.recorded(off)
      for index in range(12):
        sm = Frame(index).with_drive()
        key = port.sample(sm, sm.now_ns)  # LeadApproachBuffer unset: off
        self.assertIsNone(key)
        stock.update(sm, now_ns=sm.now_ns)
        off.update(sm, now_ns=sm.now_ns, lead_approach_key=key)
        self.assertEqual(snapshot(stock), snapshot(off))
        for field in ('x_sol', 'u_sol', 'params'):
          np.testing.assert_array_equal(getattr(stock.mpc, field), getattr(off.mpc, field))
        self.assertAlmostEqual(float(off.mpc.params[0, 4]), self.base)
      self.assertEqual(set(stock_calls + off_calls), {None})  # follow_seconds is never even passed

  def test_a_other_gates_keep_the_stock_output(self):
    for defect in ('stale', 'old_drive', 'gas', 'brake', 'stop', 'off', 'force'):
      with self.subTest(defect=defect):
        stock, selected = self.planner(), self.planner()
        for index in range(10):
          sm = Frame(index)
          if defect == 'stale':
            sm.logMonoTime['radarState'] = sm.now_ns - 250_000_001
          elif defect == 'old_drive':
            sm.logMonoTime['modelV2'] = DRIVE_NS - 1
          elif defect in ('gas', 'brake'):
            setattr(sm['carState'], defect + 'Pressed', True)
          elif defect == 'stop':
            sm['modelV2'].action.shouldStop = True
          elif defect == 'off':
            sm['carControl'].longActive = False
          elif defect == 'force':
            sm['controlsState'].forceDecel = True
          stock.update(sm, now_ns=sm.now_ns)
          selected.update(sm, now_ns=sm.now_ns, lead_approach_key=KEY)
          self.assertEqual(snapshot(stock), snapshot(selected))
          np.testing.assert_array_equal(stock.mpc.params, selected.mpc.params)

  def test_b_approaching_slower_lead_lengthens_and_ramps_the_follow_time(self):
    planner = self.planner()
    calls = self.recorded(planner)
    follows = []
    for index in range(20):
      sm = Frame(index, approach=index < 8)
      planner.update(sm, now_ns=sm.now_ns, lead_approach_key=KEY)
      follows.append(float(planner.mpc.params[0, 4]))
      self.assertEqual(planner.mpc.solution_status, 0)
    self.assertIsNotNone(calls[0])  # approach is active from the first frame
    sent = [value for value in calls if value is not None]
    self.assertTrue(sent)
    for value in sent:
      self.assertGreater(value, self.base)
    self.assertAlmostEqual(follows[0], self.base + 0.05)  # first step: one frame of the 1.0 s/s rise
    self.assertGreater(follows[7], self.base)
    # rate limited: up at most 1.0 s/s, down at most 0.6 s/s on 50 ms frames
    for previous, current in zip(follows, follows[1:]):
      self.assertLessEqual(current - previous, 0.05 + 1e-9)
      self.assertGreaterEqual(current - previous, -0.03 - 1e-9)
    self.assertAlmostEqual(follows[1], self.base + 0.10)
    self.assertAlmostEqual(follows[7], 1.73104381, places=7)
    self.assertAlmostEqual(follows[8], follows[7] - 0.03)
    self.assertAlmostEqual(follows[-1], self.base)
    self.assertLessEqual(max(follows), 3.0)

  def test_b_reset_state_blocks_the_buffer(self):
    planner = self.planner()
    for index in range(8):
      sm = Frame(index)
      sm['controlsState'].longControlState = 'off'
      planner.update(sm, now_ns=sm.now_ns, lead_approach_key=KEY)
      self.assertAlmostEqual(float(planner.mpc.params[0, 4]), self.base)
      self.assertIsNone(planner.lead_approach.effective)

  def test_c_approach_blocks_the_lane_gap_and_resets_its_ramp(self):
    planner = self.planner()
    policy = LaneChangePolicy(minimum_speed_mps=0., close_gap=True, close_gap_seconds=.75)
    follows = []
    for index in range(25):
      sm = Frame(index, approach=index < 8, lane_change=True)
      planner.update(sm, now_ns=sm.now_ns, lead_approach_key=KEY, lane_change_policy=policy)
      follows.append(float(planner.mpc.params[0, 4]))
      if planner.lead_approach.effective > 1.45:
        self.assertGreater(follows[-1], 1.45)
        self.assertIsNone(planner.lane_change_gap.ramped_follow)
    first_base = follows.index(1.45)
    self.assertGreater(first_base, 8)
    self.assertAlmostEqual(follows[first_base + 1], 1.42)  # the lane gap resumes from the base gap once approach releases
    self.assertLess(follows[-1], 1.45)

  def test_c_lane_gap_alone_is_unchanged_without_a_key(self):
    policy = LaneChangePolicy(minimum_speed_mps=0., close_gap=True, close_gap_seconds=.75)
    with_key_none, plain = self.planner(), self.planner()
    for index in range(12):
      sm = Frame(index, approach=False, lane_change=True)
      plain.update(sm, now_ns=sm.now_ns, lane_change_policy=policy)
      with_key_none.update(sm, now_ns=sm.now_ns, lane_change_policy=policy, lead_approach_key=None)
      np.testing.assert_array_equal(plain.mpc.params, with_key_none.mpc.params)
    self.assertLess(float(plain.mpc.params[0, 4]), self.base)

  def test_d_starpilot_planner_is_unchanged_and_matches_the_port(self):
    upstream, starpilot, default = self.planner(), StarPilotPlanner(self.cp, init_v=SPEED), StarPilotPlanner(self.cp, init_v=SPEED)
    sp_follows, up_follows = [], []
    for index in range(20):
      sm = Frame(index, approach=index < 8)
      upstream.update(sm, now_ns=sm.now_ns, lead_approach_key=KEY)
      starpilot.update(sm, now_ns=sm.now_ns, lead_approach_key=KEY)
      default.update(sm, now_ns=sm.now_ns)
      up_follows.append(float(upstream.mpc.params[0, 4]))
      sp_follows.append(float(starpilot.mpc.params[0, 4]))
      self.assertAlmostEqual(float(default.mpc.params[0, 4]), self.base)
    self.assertAlmostEqual(sp_follows[1], 1.55)
    self.assertAlmostEqual(sp_follows[7], 1.73104381, places=7)
    np.testing.assert_allclose(up_follows, sp_follows)


class PortWiringTests(unittest.TestCase):
  def test_create_is_none_on_icbm_or_without_openpilot_long(self):
    cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)
    self.assertIsNotNone(lead_approach_port.create('p', cp, icbm=False))
    self.assertIsNone(lead_approach_port.create('p', cp, icbm=True))
    self.assertIsNone(lead_approach_port.create('p', SimpleNamespace(openpilotLongitudinalControl=False), icbm=False))

  def test_port_returns_a_key_only_while_the_saved_setting_is_on_and_a_drive_is_current(self):
    cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)
    with tempfile.TemporaryDirectory() as directory:
      params = Params(directory)
      port = lead_approach_port.create(params, cp)
      sm = Frame(0).with_drive()
      self.assertIsNone(port.sample(sm, sm.now_ns))
      params.put_bool('LeadApproachBuffer', True, block=True)
      sm = Frame(20).with_drive()
      key = port.sample(sm, sm.now_ns)
      assert key is not None
      self.assertEqual(key.drive_id, DRIVE_NS)
      no_device = Frame(20)  # no deviceState evidence: no key
      self.assertIsNone(lead_approach_port.LeadApproachPort(params, cp).sample(no_device, no_device.now_ns))
      Path(params.get_param_path('LeadApproachBuffer')).write_bytes(b'0')
      sm = Frame(60).with_drive()
      self.assertIsNone(port.sample(sm, sm.now_ns))

  def test_it_reuses_the_starpilot_plannerd_gates(self):
    from openpilot.selfdrive.controls import plannerd as starpilot_plannerd
    self.assertIs(lead_approach_port.lead_approach_for_frame, starpilot_plannerd.lead_approach_for_frame)

  def test_upstream_plannerd_subscribes_every_source_and_hosts_the_port(self):
    source = (Path(__file__).parents[1] / 'upstream' / 'plannerd.py').read_text()
    tree = ast.parse(source)
    native = next(node.value for node in ast.walk(tree) if isinstance(node, ast.Assign) and
                  any(isinstance(t, ast.Name) and t.id == 'native_inputs' for t in node.targets))
    names = {element.value for element in native.elts}  # type: ignore[attr-defined]
    for service in SOURCES:
      self.assertIn(service, names)
    self.assertIn("lead_approach_port.create(params, CP, icbm=icbm_planner)", source)
    self.assertIn("lead_approach_key=lead_approach_key", source)
    self.assertIn("lead_approach is not None", source)  # deviceState is subscribed for the key (also for Extra Boost)

  def test_the_setting_is_no_longer_starpilot_only(self):
    self.assertNotIn('LeadApproachBuffer', sp_planner_only.SP_ONLY_KEYS)


if __name__ == '__main__':
  unittest.main()
