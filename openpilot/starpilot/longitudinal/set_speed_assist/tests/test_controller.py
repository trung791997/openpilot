"""
Copyright (c) 2026-, Zeph Leggett.

This file is part of zoompilot and is licensed under the MIT License.
See the LICENSE.md file in the root directory for more details.

Ported from zoompilot (e2e_set_speed tests, commits e6baf0b50 and 2e9506a87) as unittest, see ../NOTICE.md.
"""
import unittest

import numpy as np

import openpilot.cereal.messaging as messaging
from openpilot.cereal import log
from openpilot.common.realtime import DT_MDL as DT
from openpilot.starpilot.longitudinal.set_speed_assist import approach
from openpilot.starpilot.longitudinal.set_speed_assist import controller as c
from openpilot.starpilot.longitudinal.set_speed_assist.controller import (Inhibit, SetSpeedAssistController, lead_launch, op_long_cruise_jerk,
                                                                          xcp_confirmed_a_lead)
from openpilot.starpilot.longitudinal.set_speed_assist.tests.helpers import ENGAGED, T_IDXS, FakeParams, build_sm, near, plan_ramp

V_EGO = 20.
STANDARD = log.LongitudinalPersonality.standard
A_CRUISE = 0.5  # the planner's cruise candidate
SETTLE_FRAMES = round(2. / (c.RISE_JERK * DT)) + 10  # a 2 m/s^2 gap
FAR = 40.  # m/s under the target: the root is past every ceiling


def run(ctl, n, sm, a_model=0., a_cruise=A_CRUISE, **kwargs):
  args = {**ENGAGED, **kwargs}
  out = a_model
  for _ in range(n):
    out = ctl.update(sm, a_model, a_cruise, **args)
  return out


def new_controller(enabled=True):
  return SetSpeedAssistController(params=FakeParams(SetSpeedAssist=enabled), dt=DT)


def _plan(f):
  return np.asarray([f(t) for t in T_IDXS])


def bend_ahead(lat):
  """A bend 5-8 s out that takes lat m/s^2 at today's speed."""
  return _plan(lambda t: lat / V_EGO if 5. <= t <= 8. else 0.)


class TestController(unittest.TestCase):
  def settled(self, a_cruise=A_CRUISE, **kwargs):
    ctl = new_controller()
    run(ctl, SETTLE_FRAMES, build_sm(V_EGO), a_cruise=a_cruise, **kwargs)
    self.assertAlmostEqual(ctl.lift, ctl.floor, places=6)
    return ctl

  def test_param_key(self):
    self.assertEqual(c.PARAM, "SetSpeedAssist")

  def test_disabled_passes_model_through(self):
    ctl = new_controller(enabled=False)
    self.assertEqual(run(ctl, 200, build_sm(V_EGO), a_model=0.1), 0.1)
    self.assertEqual(ctl.inhibit, Inhibit.disabled)

  def test_idle_resets_at_once(self):
    for kwargs in ({"is_e2e": False}, {"reset_state": True}):
      with self.subTest(kwargs):
        ctl = self.settled()
        self.assertEqual(run(ctl, 1, build_sm(V_EGO), a_model=0.05, **kwargs), 0.05)
        self.assertEqual((ctl.inhibit, ctl.lift), (Inhibit.inactive, 0.))

  def test_lifts_from_the_first_frame_on_the_jerk_budget(self):
    # the first frame starts at the model's; then the candidate rises at RISE_JERK, however far the floor is
    ctl = new_controller()
    cands = [run(ctl, 1, build_sm(V_EGO), a_cruise=1.5) for _ in range(SETTLE_FRAMES)]
    self.assertEqual(cands[0], 0.)
    self.assertAlmostEqual(cands[1], c.RISE_JERK * DT, places=9)
    self.assertLessEqual(max(np.diff(cands)), c.RISE_JERK * DT + 1e-9)
    self.assertAlmostEqual(cands[-1], 1.5, places=6)
    self.assertEqual(ctl.inhibit, Inhibit.none)

  def test_candidate_rise_never_exceeds_the_jerk(self):
    # whatever raises the candidate (engaging, a floor that jumps, the fade or the gain coming back) it rises at most
    # RISE_JERK; only the model's own rise passes through
    ctl = new_controller()
    cands = []
    for i in range(600):
      a_cruise = 0.2 if i < 100 else 1.5 if i < 300 else 0.4  # the floor steps up, then down
      bend = bend_ahead(2.0) if 150 <= i < 200 else None  # a bend comes and goes
      cands.append(run(ctl, 1, build_sm(V_EGO, yaw_rate=0. if bend is None else bend), a_cruise=a_cruise))
    self.assertLessEqual(max(np.diff(cands)), c.RISE_JERK * DT + 1e-9)
    self.assertGreater(max(np.diff(cands)), 0.9 * c.RISE_JERK * DT)  # and it does rise at that rate
    # the model's own rise is never held back: it passes through on top of the jerk, and the candidate stays above it
    ctl = self.settled()
    prev, a_prev = run(ctl, 1, build_sm(V_EGO), a_model=0.), 0.
    for a_model in np.linspace(0., 1.2, 60):
      out = run(ctl, 1, build_sm(V_EGO), a_model=float(a_model))
      self.assertLessEqual(out - prev, c.RISE_JERK * DT + max(0., a_model - a_prev) + 1e-9)
      self.assertGreaterEqual(out, a_model)
      prev, a_prev = out, a_model

  def test_small_gap_rises_no_faster_than_the_jerk(self):
    ctl = new_controller()
    cands = [run(ctl, 1, build_sm(V_EGO), a_cruise=0.1) for _ in range(SETTLE_FRAMES)]
    self.assertLessEqual(max(np.diff(cands)), c.RISE_JERK * DT + 1e-9)
    self.assertAlmostEqual(cands[-1], 0.1, places=6)

  def test_floor_is_the_cruise_candidate(self):
    # with the model holding, the e2e candidate meets chill mode's acceleration and goes no higher
    self.assertAlmostEqual(run(new_controller(), SETTLE_FRAMES, build_sm(V_EGO), a_model=0.2), A_CRUISE, places=6)
    self.assertEqual(run(new_controller(), SETTLE_FRAMES, build_sm(V_EGO), a_model=0.7), 0.7)

  def test_never_adds_throttle_over_the_set_speed(self):
    # the cruise candidate braking: nothing to lift toward
    self.assertEqual(run(new_controller(), SETTLE_FRAMES, build_sm(V_EGO), a_model=-0.05, a_cruise=-0.3), -0.05)

  def test_lift_fades_in_above_walking_pace(self):
    for v, gain in (((c.MIN_SPEED + c.FULL_SPEED) / 2, 0.5), (c.MIN_SPEED - 1., 0.)):
      with self.subTest(v=v):
        ctl = new_controller()
        run(ctl, 1, build_sm(v), a_cruise=1.5)
        self.assertAlmostEqual(ctl.gain, gain, places=6)

  def test_leaves_stop_and_go_braking_alone(self):
    # a gentle stop under walking pace: nothing pulls the model's braking toward the cruise candidate
    self.assertEqual(run(new_controller(), SETTLE_FRAMES, build_sm(c.MIN_SPEED - 1.), a_model=-0.15), -0.15)

  def test_gain_fades_the_lift_as_the_model_slows(self):
    ctl = new_controller()
    a_model = sum(c.GAIN_BP) / 2
    run(ctl, SETTLE_FRAMES, build_sm(V_EGO), a_model=a_model)
    self.assertAlmostEqual(ctl.lift, 0.5 * (A_CRUISE - a_model), places=6)
    run(ctl, SETTLE_FRAMES, build_sm(V_EGO), a_model=c.GAIN_BP[0])
    self.assertEqual(ctl.lift, 0.)

  def test_never_lowers_the_model(self):
    # over the set speed, braking or a bend ahead: the e2e candidate is the model's or above
    for sm, a_model, a_cruise in [(build_sm(V_EGO), 0.2, -0.5), (build_sm(V_EGO), -1.5, A_CRUISE),
                                  (build_sm(V_EGO, yaw_rate=bend_ahead(1.5 * c.FADE_LAT_BP[1])), 0., A_CRUISE)]:
      ctl = self.settled()
      for _ in range(200):
        self.assertGreaterEqual(run(ctl, 1, sm, a_model=a_model, a_cruise=a_cruise), a_model)
      self.assertEqual(ctl.lift, 0.)

  def test_lets_go_of_the_models_braking_at_once(self):
    ctl = self.settled(a_cruise=1.5)
    # halfway into the fade, the lift drops to its new value in one frame instead of easing off
    a_model = sum(c.GAIN_BP) / 2
    run(ctl, 1, build_sm(V_EGO), a_model=a_model, a_cruise=1.5)
    self.assertAlmostEqual(ctl.lift, 0.5 * (ctl.floor - a_model), places=6)
    ctl = self.settled(a_cruise=1.5)
    self.assertEqual(run(ctl, 1, build_sm(V_EGO), a_model=-0.5, a_cruise=1.5), -0.5)
    self.assertEqual(ctl.lift, 0.)

  def test_far_plan_flicker_does_not_move_the_lift(self):
    # the plan's far end flickering on a straight road, up to the drop band
    ctl = self.settled()
    lifts = []
    for i in range(100):
      dip = 0.99 * -c.GAIN_BP[1] * c.HORIZON if (i // 5) % 2 else 0.
      lifts.append(run(ctl, 1, build_sm(V_EGO, plan_v=plan_ramp(V_EGO, dip))))
    self.assertEqual(np.ptp(lifts), 0.)
    self.assertEqual(ctl.plan_fade, 1.)

  def test_plan_drop_fades_the_lift(self):
    # a gentle coast (inside the gain's band) toward a stop or a light: the lift lets it coast
    for drop, plan_fade in ((0., 1.), (1., 1.), (2., 0.5), (3., 0.), (8., 0.)):
      with self.subTest(drop=drop):
        ctl = new_controller()
        a_model = -0.05
        run(ctl, SETTLE_FRAMES, build_sm(V_EGO, plan_v=plan_ramp(V_EGO, drop)), a_model=a_model)
        self.assertAlmostEqual(ctl.plan_fade, plan_fade, places=6)
        self.assertAlmostEqual(ctl.gain, plan_fade, places=6)
        self.assertAlmostEqual(ctl.lift, plan_fade * (A_CRUISE - a_model), places=6)

  def test_coast_toward_a_stop_lets_go_of_the_lift(self):
    # lifted on an open road, then the plan starts ending at a stop: the lift goes, never below the model
    ctl = self.settled()
    drops = np.linspace(0., 6., 60)
    out = [run(ctl, 1, build_sm(V_EGO, plan_v=plan_ramp(V_EGO, d)), a_model=-0.05) for d in drops]
    self.assertGreaterEqual(min(out), -0.05)
    self.assertTrue(all(o == -0.05 for o, d in zip(out, drops, strict=True) if d >= c.HORIZON * -c.GAIN_BP[0]))
    self.assertEqual(ctl.lift, 0.)

  def test_closing_lead_fades_the_lift(self):
    for lead, plan_fade in (
      ((60., 0.), 1.),     # steady lead
      ((60., -0.9), 1.),   # barely closing
      ((30., -3.), 0.),    # closing hard, 10 s to contact
      ((60., -3.), 0.75),  # closing hard, 20 s to contact
      ((150., -3.), 1.),   # 50 s to contact
      ((20., -2.), 0.5),   # closing gently, 10 s to contact
      ((60., 2.), 1.),     # pulling away
    ):
      with self.subTest(lead=lead):
        ctl = new_controller()
        run(ctl, SETTLE_FRAMES, build_sm(V_EGO, lead=lead))
        self.assertAlmostEqual(ctl.plan_fade, plan_fade, places=6)
        self.assertAlmostEqual(ctl.lift, plan_fade * A_CRUISE, places=6)

  def test_lead_gate_fades_the_lift_for_a_braking_lead(self):
    # Accel Boost's lead gate (Bosch-A Honda): a braking lead inside 4 s headway takes the lift out
    # over 0.5 s, and it comes back over 2 s once the lead stops braking. Without the gate, no change.
    def lead_sm(a_lead):
      sm = build_sm(V_EGO)
      rs = messaging.new_message('radarState')
      rs.radarState.leadOne.present = True
      rs.radarState.leadOne.dRel = 40.  # 2 s headway at V_EGO
      rs.radarState.leadOne.vRel = 0.   # not closing: the plan fade stays 1
      rs.radarState.leadOne.aLeadK = a_lead
      return {**sm, 'radarState': rs.radarState.as_reader()}
    braking, steady = lead_sm(-1.), lead_sm(0.)
    out_s = c.LEAD_GATE_FADE_OUT_S + 0.5  # the fade, then the lift's own fall at LIFT_FALL
    for gate in (False, True):
      with self.subTest(lead_gate=gate):
        ctl = self.settled(lead_gate=gate)
        out = [run(ctl, 1, braking, lead_gate=gate) for _ in range(round(out_s / DT))]
        self.assertGreaterEqual(min(out), 0.)
        if gate:
          self.assertEqual(ctl.lead_scale, 0.)
          self.assertEqual(ctl.lift, 0.)
          run(ctl, round(c.LEAD_GATE_FADE_IN_S / DT) + SETTLE_FRAMES, steady, lead_gate=gate)
          self.assertEqual(ctl.lead_scale, 1.)
          self.assertAlmostEqual(ctl.lift, A_CRUISE, places=6)
        else:
          self.assertEqual(ctl.lead_scale, 1.)
          self.assertAlmostEqual(ctl.lift, A_CRUISE, places=6)

  def test_closing_lead_fade_is_smooth(self):
    ctl = new_controller()
    fades = []
    for d in np.linspace(120., 20., 101):  # closing at 3 m/s from 40 s to 7 s out
      run(ctl, 1, build_sm(V_EGO, lead=(d, -3.)))
      fades.append(ctl.plan_fade)
    self.assertEqual((fades[0], fades[-1]), (1., 0.))
    self.assertLessEqual(max(np.abs(np.diff(fades))), 0.05 + 1e-9)  # 1 m of 100 per step

  def test_a_bend_ahead_fades_the_lift(self):
    lo, hi = c.FADE_LAT_BP
    for lat, fade in ((0.5 * lo, 1.), ((lo + hi) / 2, 0.5), (1.5 * hi, 0.)):
      with self.subTest(lat=lat):
        ctl = new_controller()
        run(ctl, SETTLE_FRAMES, build_sm(V_EGO, yaw_rate=bend_ahead(lat)))
        self.assertAlmostEqual(ctl.fade, fade, places=6)
        self.assertAlmostEqual(ctl.lift, fade * A_CRUISE, places=6)

  def test_bend_flicker_moves_the_lift_on_the_jerk_budget(self):
    # the path's bend over 10 s flickering frame to frame across the fade's band: the lift follows on
    # the fade's budget, not at the frame rate
    for a_cruise in (0.5, 1.5):
      with self.subTest(a_cruise=a_cruise):
        ctl = self.settled(a_cruise=a_cruise)
        lifts = [ctl.lift]
        for i in range(200):
          lat = c.FADE_LAT_BP[0] + (0.75 if i % 2 else 0.25) * (c.FADE_LAT_BP[1] - c.FADE_LAT_BP[0])
          lifts.append(run(ctl, 1, build_sm(V_EGO, yaw_rate=bend_ahead(lat)), a_cruise=a_cruise))
        self.assertLessEqual(max(np.abs(np.diff(lifts))), c.FADE_JERK * DT + 1e-9)
        self.assertTrue(0.25 * a_cruise - 1e-9 <= ctl.lift <= 0.75 * a_cruise + 1e-9)  # inside the flicker's fades

  def test_bend_ahead_eases_the_lift_off_on_the_jerk_budget(self):
    ctl = self.settled(a_cruise=1.5)
    lifts = [run(ctl, 1, build_sm(V_EGO, yaw_rate=bend_ahead(1.5 * c.FADE_LAT_BP[1])), a_cruise=1.5) for _ in range(SETTLE_FRAMES)]
    self.assertAlmostEqual(lifts[0], 1.5 - c.FADE_JERK * DT, places=6)
    self.assertEqual(lifts[-1], 0.)

  def test_lane_change_drops_the_lift(self):
    ctl = self.settled()
    run(ctl, 1, build_sm(V_EGO, lane_change=True))
    self.assertEqual(ctl.inhibit, Inhibit.laneChange)
    self.assertAlmostEqual(ctl.lift, ctl.floor - c.LIFT_FALL * DT, places=6)

  def test_invalid_model_passes_through(self):
    ctl = self.settled()
    sm = build_sm(V_EGO, plan_v=_plan(lambda t: float('nan') if t > 5. else V_EGO))
    self.assertEqual(run(ctl, 1, sm, a_model=0.05), 0.05)
    self.assertEqual((ctl.inhibit, ctl.lift), (Inhibit.invalid, 0.))

    md = messaging.new_message('modelV2')
    md.modelV2.velocity.x = [V_EGO] * 10
    md.modelV2.orientationRate.z = [0.] * 10
    sm = {**build_sm(V_EGO), 'modelV2': md.modelV2.as_reader()}
    self.assertEqual(run(ctl, 1, sm, a_model=0.05), 0.05)
    self.assertEqual(ctl.inhibit, Inhibit.invalid)

    self.assertEqual(run(ctl, 1, build_sm(float('nan')), a_model=0.05), 0.05)
    self.assertEqual(ctl.inhibit, Inhibit.invalid)


# --- lead launch: a lead the Bosch-A XCP radar and the model both see driving off, below walking pace
V_LOW = 3.  # m/s, under MIN_SPEED
TRACK = 7
LAUNCHING = {'vLead': V_LOW + 1.5, 'aLeadK': 0., 'modelProb': 0.9, 'radar': True, 'radarTrackId': TRACK}  # leadOne fields; XCP agrees below
XCP_OK = (True, 0.05, TRACK)  # starpilotRadarState.xcpLeadAccel.leadOne: valid, aLeadXcp, the track it belongs to
LEAD = (V_LOW + 9., 1.5)  # dRel (6 m beyond 1 s of travel), vRel


def launch_sm(v=V_LOW, lead=LEAD, fields=None, xcp=XCP_OK, **kwargs):
  if lead is None:
    return build_sm(v, xcp=xcp, **kwargs)
  return build_sm(v, lead=lead, lead_fields={**LAUNCHING, 'vLead': v + lead[1], **(fields or {})}, xcp=xcp, **kwargs)


def lead_of(sm):
  return sm['radarState'].leadOne


class TestLeadLaunch(unittest.TestCase):
  def launch(self, v=V_LOW, lead=LEAD, fields=None, a_xcp=XCP_OK[1]):
    return lead_launch(lead_of(launch_sm(v, lead, fields)), v, a_xcp)

  def test_confirmed_lead_pulling_away_launches(self):
    self.assertEqual(self.launch(), 1.)

  def test_not_confirmed_is_zero(self):
    # radar=True is only "from the camera object list" on this car: without the XCP confirmation there is no launch
    self.assertEqual(self.launch(a_xcp=None), 0.)
    self.assertEqual(self.launch(fields={'radar': True}, a_xcp=None), 0.)

  def test_model_must_see_it_too(self):
    self.assertEqual(self.launch(fields={'modelProb': 0.49}), 0.)
    self.assertEqual(self.launch(fields={'modelProb': c.LAUNCH_PROB}), 1.)

  def test_a_braking_lead_does_not_launch(self):
    self.assertEqual(self.launch(fields={'aLeadK': c.LAUNCH_A_LEAD_BP[0]}), 0.)
    # the radar's own acceleration counts too: aLeadK reading steady does not outvote XCP seeing it slow
    self.assertEqual(self.launch(a_xcp=c.LAUNCH_A_LEAD_BP[0]), 0.)
    self.assertAlmostEqual(self.launch(a_xcp=-0.15), 0.5, places=6)
    self.assertEqual(self.launch(a_xcp=0.5), 1.)  # a faster radar read never lowers an aLeadK that says slowing
    self.assertEqual(self.launch(fields={'aLeadK': -0.3}, a_xcp=0.5), 0.)

  def test_a_short_gap_does_not_launch(self):
    lo, hi = c.LAUNCH_GAP_BP
    for gap, expected in ((lo - 1., 0.), (lo, 0.), ((lo + hi) / 2, 0.5), (hi, 1.)):
      with self.subTest(gap=gap):
        self.assertAlmostEqual(self.launch(lead=(V_LOW + gap, 1.5)), expected, places=6)

  def test_must_be_under_way_and_pulling_away(self):
    self.assertEqual(self.launch(fields={'vLead': c.LAUNCH_V_LEAD_BP[0]}), 0.)
    self.assertAlmostEqual(self.launch(lead=(LEAD[0], c.LAUNCH_V_REL_BP[0]), fields={'vLead': 3.}), 0., places=6)
    self.assertEqual(self.launch(lead=(LEAD[0], -0.5), fields={'vLead': 3.}), 0.)

  def test_bad_numbers_do_not_launch(self):
    self.assertEqual(self.launch(fields={'aLeadK': float('nan')}), 0.)
    self.assertEqual(self.launch(a_xcp=None), 0.)
    sm = build_sm(V_LOW)  # no lead
    self.assertEqual(lead_launch(lead_of(sm), V_LOW, XCP_OK[1]), 0.)


class TestXcpConfirmation(unittest.TestCase):
  def confirmed(self, sm):
    return xcp_confirmed_a_lead(sm, lead_of(sm))

  def test_valid_slot_for_this_track_confirms(self):
    self.assertEqual(self.confirmed(launch_sm(xcp=(True, 0.25, TRACK))), np.float32(0.25))

  def test_everything_else_does_not(self):
    self.assertIsNone(self.confirmed(launch_sm(xcp=(False, 0.05, TRACK))))      # not valid: gated, stale or unpaired
    self.assertIsNone(self.confirmed(launch_sm(xcp=(True, 0.05, TRACK + 1))))   # another radar track
    self.assertIsNone(self.confirmed(launch_sm(xcp=None)))                      # service not published / not subscribed
    self.assertIsNone(self.confirmed(launch_sm(fields={'radar': False})))        # a vision lead
    self.assertIsNone(self.confirmed(launch_sm(xcp=(True, float('nan'), TRACK))))
    self.assertIsNone(self.confirmed({**launch_sm(), 'starpilotRadarState': None}))
    sm = build_sm(V_LOW)  # no lead at all
    self.assertIsNone(xcp_confirmed_a_lead({**sm, 'starpilotRadarState': launch_sm()['starpilotRadarState']}, lead_of(sm)))

  def test_a_dead_service_does_not_confirm(self):
    class Alive(dict):
      alive = {'starpilotRadarState': False}
    sm = Alive(launch_sm())
    self.assertIsNone(self.confirmed(sm))
    sm.alive = {'starpilotRadarState': True}
    self.assertIsNotNone(self.confirmed(sm))


class TestLaunchInTheController(unittest.TestCase):
  def launching(self, **kwargs):
    ctl = new_controller()
    sm = launch_sm(**kwargs.pop('sm', {}))
    run(ctl, kwargs.pop('n', 1), sm, a_cruise=1.5, lead_gate=kwargs.pop('lead_gate', True), **kwargs)
    return ctl, sm

  def test_launch_brings_the_lift_in_below_walking_pace(self):
    ctl, _ = self.launching(n=60)
    self.assertEqual(ctl.launch, 1.)
    self.assertEqual(ctl.gain, 1.)
    self.assertGreater(ctl.lift, 0.)
    # without the lead the same speed stays the model's
    ctl = new_controller()
    run(ctl, 60, build_sm(V_LOW), a_cruise=1.5, lead_gate=True)
    self.assertEqual((ctl.launch, ctl.gain, ctl.lift), (0., 0., 0.))

  def test_no_launch_without_the_xcp_confirmation(self):
    # the lead's `radar` flag alone, a stale or invalid slot, or another track's
    for xcp in (None, (False, 0.05, TRACK), (True, 0.05, TRACK + 1)):
      with self.subTest(xcp=xcp):
        ctl, _ = self.launching(n=60, sm={'xcp': xcp})
        self.assertEqual((ctl.launch, ctl.gain, ctl.lift), (0., 0., 0.))

  def test_launch_is_for_the_honda_gate_only(self):
    ctl, _ = self.launching(n=60, lead_gate=False)
    self.assertEqual((ctl.launch, ctl.lift), (0., 0.))

  def test_launch_fades_with_speed_and_ends_at_speed(self):
    mid = (c.MIN_SPEED + c.FULL_SPEED) / 2
    ctl, _ = self.launching(sm={'v': mid})
    self.assertAlmostEqual(ctl.launch, 0.5, places=6)
    self.assertAlmostEqual(ctl.gain, 1., places=6)  # 0.5 from the speed, 0.5 from the launch
    ctl, _ = self.launching(sm={'v': c.FULL_SPEED})
    self.assertEqual((ctl.launch, ctl.gain), (0., 1.))

  def test_held_by_a_stop_request_and_by_a_blinker(self):
    for kwargs in ({'should_stop': True}, {'left_blinker': True}, {'right_blinker': True}):
      with self.subTest(kwargs):
        ctl, _ = self.launching(n=60, sm=kwargs)
        self.assertEqual((ctl.launch, ctl.gain, ctl.lift), (0., 0., 0.))
    ctl, _ = self.launching(n=60)
    self.assertGreater(ctl.lift, 0.)
    run(ctl, 1, launch_sm(should_stop=True), a_cruise=1.5, lead_gate=True)  # the model asks for a stop: out in one frame
    self.assertEqual((ctl.launch, ctl.lift), (0., 0.))

  def test_launch_rises_on_the_launch_jerk(self):
    ctl = new_controller()
    sm = launch_sm()
    cands = [run(ctl, 1, sm, a_cruise=1.5, lead_gate=True) for _ in range(200)]
    steps = np.diff(cands)
    self.assertLessEqual(max(steps), c.LAUNCH_RISE_JERK * DT + 1e-9)
    self.assertAlmostEqual(max(steps), c.LAUNCH_RISE_JERK * DT, places=9)  # faster than RISE_JERK
    self.assertGreater(c.LAUNCH_RISE_JERK, c.RISE_JERK)
    # half a launch rises at the mean of the two jerks
    ctl = new_controller()
    sm = launch_sm(fields={'aLeadK': -0.15}, xcp=(True, -0.15, TRACK))
    cands = [run(ctl, 1, sm, a_cruise=1.5, lead_gate=True) for _ in range(100)]
    self.assertAlmostEqual(ctl.launch, 0.5, places=6)
    self.assertAlmostEqual(max(np.diff(cands)), (c.RISE_JERK + c.LAUNCH_RISE_JERK) / 2 * DT, places=9)

  def test_the_model_braking_drops_the_lift_in_one_frame(self):
    for kwargs in ({}, {'sm': {'v': V_EGO, 'lead': None, 'xcp': None}}):  # in a launch, and at speed
      with self.subTest(kwargs):
        ctl = new_controller()
        sm = launch_sm(**kwargs.get('sm', {}))
        run(ctl, 250, sm, a_cruise=1.5, lead_gate=True)
        self.assertGreater(ctl.lift, 0.5)
        self.assertEqual(run(ctl, 1, sm, a_model=-0.5, a_cruise=1.5, lead_gate=True), -0.5)
        self.assertEqual(ctl.lift, 0.)

  def test_lead_slowing_still_zeroes_the_lift_in_a_launch(self):
    gated = {'lead_gate': True, 'a_cruise': 1.5}
    # (a) leadOne starts braking: no launch, the lift is gone in one frame
    ctl = new_controller()
    run(ctl, 250, launch_sm(), **gated)
    self.assertGreater(ctl.lift, 0.5)
    run(ctl, 1, launch_sm(fields={'aLeadK': -1.}, xcp=(True, -1., TRACK)), **gated)
    self.assertEqual((ctl.launch, ctl.lift), (0., 0.))
    # (b) the launch lead still looks fine but leadTwo is slowing inside the headway: lead_slowing says no
    two = {'dRel': 10., 'vRel': -1.5, 'aLeadK': 0.}
    ctl = new_controller()
    run(ctl, 250, launch_sm(), **gated)
    self.assertGreater(ctl.lift, 0.5)
    run(ctl, 1, launch_sm(lead_two=two), **gated)
    self.assertEqual((ctl.launch, ctl.lift), (0., 0.))
    self.assertLess(ctl.lead_scale, 1.)
    # (c) and a launch never starts under it
    ctl = new_controller()
    out = [run(ctl, 1, launch_sm(lead_two=two), **gated) for _ in range(200)]
    self.assertEqual((ctl.launch, ctl.lift, max(out)), (0., 0., 0.))
    self.assertEqual(ctl.lead_scale, 0.)

  def test_launch_lift_does_not_pass_the_floor(self):
    # the floor is chill's answer (lead MPC and cruise): a lead that drives off is never chased past it
    ctl = new_controller()
    out = run(ctl, 400, launch_sm(), a_model=0.1, a_cruise=0.6, lead_gate=True)
    self.assertAlmostEqual(out, 0.6, places=6)


class TestParamRead(unittest.TestCase):
  def test_reads_every_period_and_not_every_frame(self):
    params = FakeParams(SetSpeedAssist=False)
    ctl = SetSpeedAssistController(params=params, dt=DT)
    self.assertEqual(ctl.params_frames, round(1. / DT))
    run(ctl, 1, build_sm(V_EGO))
    self.assertFalse(ctl.enabled)
    params.values['SetSpeedAssist'] = True
    run(ctl, ctl.params_frames - 1, build_sm(V_EGO))
    self.assertFalse(ctl.enabled)
    run(ctl, 1, build_sm(V_EGO))
    self.assertTrue(ctl.enabled)

  def test_a_params_library_without_the_key_reads_off(self):
    class Unknown:
      def get_bool(self, key):
        raise RuntimeError("UnknownKeyName")
    ctl = SetSpeedAssistController(params=Unknown(), dt=DT)
    self.assertEqual(run(ctl, 5, build_sm(V_EGO), a_model=0.1), 0.1)
    self.assertFalse(ctl.enabled)
    self.assertFalse(ctl.engaged)

  def test_poll_then_update_is_one_frame(self):
    ctl = new_controller()
    self.assertTrue(ctl.poll())
    ctl.update(build_sm(V_EGO), 0., A_CRUISE, **ENGAGED)
    self.assertEqual(ctl.frame, 0)
    ctl.update(build_sm(V_EGO), 0., A_CRUISE, **ENGAGED)
    self.assertEqual(ctl.frame, 1)


class TestApproach(unittest.TestCase):
  def test_approach_closes_small_gaps_gently(self):
    # the floor's pace, up to the speed's ceiling
    for v, ceiling in zip(approach.APPROACH_BP, approach.APPROACH_V, strict=True):
      self.assertAlmostEqual(approach.approach_accel(v, v + FAR, STANDARD), ceiling, places=6)
    self.assertLess(approach.approach_accel(V_EGO, V_EGO + 1., STANDARD), 0.42)  # a CX-5 5>4 kickdown at highway speed

  def test_approach_is_continuous_at_the_target(self):
    # no step where the car reaches the target: the pace falls smoothly through 0
    step = 1e-3
    gaps = np.linspace(-1., 10., 11001)
    for v in (5., 15., 25.):
      with self.subTest(v=v):
        paces = np.array([approach.approach_accel(v - g, v, STANDARD) for g in gaps])
        self.assertTrue(all(np.diff(paces) >= 0.))
        self.assertLessEqual(max(np.diff(paces)), np.sqrt(2 * approach.APPROACH_JERK * step) + 1e-9)
        self.assertEqual(approach.approach_accel(v, v, STANDARD), 0.)

  def test_approach_settles_on_the_gap_near_the_target(self):
    # inside 2 * jerk the pace is the gap at 1 /s, under the root, so the floor eases in by itself
    for gap in (0.01, 0.1):
      for v in approach.APPROACH_BP:
        self.assertAlmostEqual(approach.approach_accel(v - gap, v, STANDARD), gap, places=6)
    self.assertAlmostEqual(approach.approach_accel(V_EGO - 0.2, V_EGO, STANDARD), np.sqrt(2 * approach.APPROACH_JERK * 0.2), places=6)

  def test_approach_pulls_back_over_the_target(self):
    # over the target the pace is the gap, pulling back toward it however the cruise candidate lags
    for over in (0., 0.5, 5.):
      for personality in (log.LongitudinalPersonality.relaxed, STANDARD, log.LongitudinalPersonality.aggressive):
        for v in approach.APPROACH_BP:
          self.assertAlmostEqual(approach.approach_accel(v + over, v, personality), -over, places=6)

  def test_approach_follows_the_personality(self):
    # Standard is the ceiling; Relaxed and Aggressive sit a 0.15 step either side of it at a full
    # shortfall. Read from a message as the planner does.
    def personality(name):
      msg = messaging.new_message('selfdriveState')
      msg.selfdriveState.personality = name
      return msg.as_reader().selfdriveState.personality.raw
    relaxed_p, standard_p, aggressive_p = (personality(n) for n in ('relaxed', 'standard', 'aggressive'))
    for v in approach.APPROACH_BP:
      relaxed, standard, aggressive = (approach.approach_accel(v, v + FAR, p) for p in (relaxed_p, standard_p, aggressive_p))
      self.assertAlmostEqual(relaxed, standard - 0.15, places=6)
      self.assertAlmostEqual(aggressive, standard + 0.15, places=6)

  def test_jerk_table_is_the_planners(self):
    from openpilot.selfdrive.controls.lib.longitudinal_planner import A_CRUISE_MAX_BP, J_CRUISE_VALS
    self.assertEqual(c._OP_LONG_J_BP, list(A_CRUISE_MAX_BP))
    self.assertEqual(c._OP_LONG_J_VALS, list(J_CRUISE_VALS))
    self.assertTrue(near(op_long_cruise_jerk(5.), 1.4))


if __name__ == "__main__":
  unittest.main()
