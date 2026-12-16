"""Lead launch release: a moving-away lead releases the e2e shouldStop at standstill (Honda Bosch-A)."""

import unittest
from types import SimpleNamespace

from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR
from openpilot.selfdrive.controls.lib.longitudinal_planner import LongitudinalPlanner


def sm_with(present=True, d_rel=7.0, v_lead=1.5, track=7):
  lead = SimpleNamespace(present=present, dRel=d_rel, vLead=v_lead, radarTrackId=track)
  return {'radarState': SimpleNamespace(leadOne=lead)}


class LeadLaunchReleaseTest(unittest.TestCase):
  def setUp(self):
    self.planner = LongitudinalPlanner(CarInterface.get_non_essential_params(CAR.HONDA_CIVIC_BOSCH))
    self.planner.lead_launch_gate = True  # gate itself is covered by test_gate_follows_the_bosch_a_car_gate
    self.planner.mpc.solution_status = 0
    self.planner.allow_throttle, self.planner.fcw = True, False

  def release(self, sm, v_ego=0., a_mpc=0.5, stop_mpc=False, reset=False):
    return self.planner.lead_launch_release(sm, v_ego, a_mpc, stop_mpc, reset)

  def seed_then(self, **now):
    """Standstill behind a lead at 5.0 m (the minimum), then the lead is seen with `now` fields."""
    self.assertFalse(self.release(sm_with(d_rel=5.0, v_lead=0.0)))
    return self.release(sm_with(**now))

  def test_a_fires_when_lead_moves_away_and_range_grew(self):
    self.assertTrue(self.seed_then(d_rel=6.5, v_lead=1.0))

  def test_b_not_when_lead_is_stationary(self):
    self.assertFalse(self.seed_then(d_rel=7.0, v_lead=0.2))

  def test_c_not_when_range_is_6m_or_less(self):
    self.assertFalse(self.seed_then(d_rel=6.0, v_lead=1.0))

  def test_d_not_when_range_has_not_grown_0p3m(self):
    self.assertFalse(self.release(sm_with(d_rel=7.0, v_lead=1.0)))  # first sight: minimum == dRel
    self.assertFalse(self.release(sm_with(d_rel=7.2, v_lead=1.0)))  # +0.2 m, vLead noise
    self.assertTrue(self.release(sm_with(d_rel=7.31, v_lead=1.0)))  # +0.31 m

  def test_e_not_when_mpc_wants_to_stop_or_target_is_low(self):
    self.release(sm_with(d_rel=5.0, v_lead=0.0))
    self.assertFalse(self.release(sm_with(d_rel=7.0), stop_mpc=True))
    self.assertFalse(self.release(sm_with(d_rel=7.0), a_mpc=0.1))
    self.assertFalse(self.release(sm_with(d_rel=7.0), a_mpc=-0.2))
    self.assertTrue(self.release(sm_with(d_rel=7.0), a_mpc=0.11))

  def test_f_track_change_resets_the_minimum(self):
    self.release(sm_with(d_rel=5.0, v_lead=0.0, track=7))
    self.assertTrue(self.release(sm_with(d_rel=7.0, v_lead=1.0, track=7)))
    # a different track at 7.0 m: its own minimum is 7.0, so no growth yet
    self.assertFalse(self.release(sm_with(d_rel=7.0, v_lead=1.0, track=8)))
    self.assertTrue(self.release(sm_with(d_rel=7.4, v_lead=1.0, track=8)))

  def test_minimum_resets_when_moving_or_lead_lost(self):
    self.release(sm_with(d_rel=5.0, v_lead=0.0))
    self.assertFalse(self.release(sm_with(d_rel=7.0, v_lead=1.0), v_ego=1.0))  # moving
    self.assertFalse(self.release(sm_with(d_rel=7.0, v_lead=1.0)))  # minimum restarts at 7.0
    self.release(sm_with(present=False))
    self.assertFalse(self.release(sm_with(d_rel=7.0, v_lead=1.0)))

  def test_g_no_lead_never_fires_here(self):
    self.assertFalse(self.release(sm_with(present=False, d_rel=0., v_lead=0.)))

  def test_other_blockers(self):
    for name in ('throttle', 'fcw', 'reset', 'solution', 'forcing', 'should_stop'):
      with self.subTest(name):
        self.setUp()
        self.release(sm_with(d_rel=5.0, v_lead=0.0))
        if name == 'throttle': self.planner.allow_throttle = False
        if name == 'fcw': self.planner.fcw = True
        if name == 'solution': self.planner.mpc.solution_status = 1
        if name == 'forcing': self.planner.force_stop_plan = SimpleNamespace(forcing=True, should_stop=False)
        if name == 'should_stop': self.planner.force_stop_plan = SimpleNamespace(forcing=False, should_stop=True)
        self.assertFalse(self.release(sm_with(d_rel=7.0, v_lead=1.0), reset=(name == 'reset')))

  def test_gate_follows_the_bosch_a_car_gate(self):
    nidec = LongitudinalPlanner(CarInterface.get_non_essential_params(CAR.HONDA_CIVIC))
    self.assertFalse(nidec.lead_launch_gate)
    nidec.mpc.solution_status = 0
    nidec.lead_launch_release(sm_with(d_rel=5.0, v_lead=0.0), 0., 0.5, False, False)
    self.assertFalse(nidec.lead_launch_release(sm_with(d_rel=7.0, v_lead=1.0), 0., 0.5, False, False))


if __name__ == '__main__':
  unittest.main()
