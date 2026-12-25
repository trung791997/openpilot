"""Coast to Set Speed and Coast Behind Far Cars in the upstream (stock) planner: off is identical, each rule only lets its own
candidate coast, everything else still brakes. Scripted planner frames (static / unit test), not road evidence. The MPC result is
set by hand, so only the planner code after the solver runs for real."""

import numpy as np
import pytest
from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR

from openpilot.common.constants import CV
from openpilot.starpilot.longitudinal.tests.test_conditional_handoff import DRIVE
from openpilot.starpilot.longitudinal.tests.test_encouragement import frame

planner_module = pytest.importorskip('openpilot.starpilot.longitudinal.upstream.planner')  # needs the acados solver (device / Linux)
Source = planner_module.LongitudinalPlanSource
SPEED = 30.
FALLBACK = 0.3  # no learned fit in these tests


def run(*, to_set=False, lead_coast=False, car=CAR.HONDA_CIVIC_BOSCH, set_mps=36., lead=None, mpc_a=1.5, model_a=1.5, a_ego=-0.3,
        force_decel=False, ceiling=None, crash_cnt=0, frames=60, switch_at=None):
  cp = CarInterface.get_non_essential_params(car)
  cp.openpilotLongitudinalControl = True
  p = planner_module.LongitudinalPlanner(cp, init_v=SPEED)
  if switch_at is None:
    p.set_coast_switches(to_set, lead_coast)

  def solved(*_, **__):
    p.mpc.a_solution = np.full_like(p.mpc.a_solution, mpc_a)
    p.mpc.v_solution = np.maximum(SPEED + mpc_a * np.array(planner_module.T_IDXS_MPC), 0.)
    p.mpc.j_solution = np.zeros_like(p.mpc.j_solution)
    p.mpc.source = Source.lead0
    p.mpc.crash_cnt = crash_cnt
    p.mpc.solution_status = 0
  p.mpc.update = solved
  out = []
  for tick in range(frames):
    if tick == switch_at:
      p.set_coast_switches(to_set, lead_coast)
    sm, now = frame(tick)
    sm['carState'].vEgo, sm['carState'].aEgo, sm['carState'].vCruise = SPEED, a_ego, set_mps * CV.MS_TO_KPH
    sm['controlsState'].forceDecel = force_decel
    sm['selfdriveState'].enabled = True
    sm['carControl'].longActive = True
    sm['modelV2'].action.desiredAcceleration = model_a
    if lead is not None:
      one = sm['radarState'].leadOne
      one.present, one.dRel, one.vRel, one.vLead, one.aLeadK = True, lead[0], lead[1], SPEED + lead[1], lead[2]
    p.update(sm, now_ns=now, drive_id=DRIVE, cruise_ceiling=ceiling)
    out.append((float(p.output_a_target), float(p.a_cruise), str(p.mpc.source), bool(p.output_should_stop)))
  return out


FAR = (90., -3., 0.)  # 90 m ahead, 3 m/s slower: a 0.3 coast settles at 75 m, over the 32 m floor


def test_coast_to_set_speed_limits_the_cruise_brake_to_the_coast():
  stock, coast = run(set_mps=26.), run(set_mps=26., to_set=True)
  assert stock[-1][0] == pytest.approx(-0.5, abs=.02)  # stock: A_CRUISE_MIN
  assert coast[-1][0] == pytest.approx(-FALLBACK, abs=.02)


def test_coast_behind_far_cars_limits_the_lead_brake_to_the_coast():
  stock, coast = run(lead=FAR, mpc_a=-0.8), run(lead=FAR, mpc_a=-0.8, lead_coast=True)
  assert stock[-1][0] < -0.55
  assert coast[-1][0] == pytest.approx(-FALLBACK, abs=.02)


def test_a_switch_applies_while_driving():
  live, stock = run(set_mps=26., to_set=True, switch_at=30), run(set_mps=26.)
  assert live[:30] == stock[:30]
  assert live[-1][0] == pytest.approx(-FALLBACK, abs=.02)


@pytest.mark.parametrize('case', [
  {'set_mps': 26., 'mpc_a': 1.5, 'model_a': -1.2},               # the driving model brakes
  {'set_mps': 26., 'mpc_a': -1.2},                            # the lead plan brakes, Coast to Set Speed only
  {'set_mps': 26., 'force_decel': True},                      # driver unresponsive
  {'set_mps': 26., 'crash_cnt': 5},                           # forward collision warning
  {'set_mps': 26., 'a_ego': 0.1, 'frames': 120},                 # downhill: coasting does not slow the car
])
def test_coast_to_set_speed_never_weakens_other_braking(case):
  assert run(to_set=True, **case)[-1][0] == pytest.approx(run(**case)[-1][0], abs=1e-6)


@pytest.mark.parametrize('case', [
  {'lead': (45., -10., 0.), 'mpc_a': -1.5},                   # closing fast: a coast would reach the lead
  {'lead': (90., -3., -1.0), 'mpc_a': -0.8},                  # the lead is braking
  {'lead': FAR, 'mpc_a': -0.8, 'crash_cnt': 5},                  # forward collision warning
  {'lead': FAR, 'mpc_a': -0.8, 'model_a': -1.2},                 # the driving model brakes harder
])
def test_coast_behind_far_cars_never_weakens_other_braking(case):
  assert run(lead_coast=True, **case)[-1][0] == pytest.approx(run(**case)[-1][0], abs=1e-6)


@pytest.mark.parametrize('case', [{'set_mps': 26.}, {'lead': FAR, 'mpc_a': -0.8}])
def test_other_cars_are_unchanged(case):
  assert run(to_set=True, lead_coast=True, car=CAR.HONDA_CIVIC, **case) == run(car=CAR.HONDA_CIVIC, **case)


def test_the_follow_gate_sees_the_lead_plan_before_the_coast():
  seen = []
  original = planner_module.FollowGate.update
  try:
    planner_module.FollowGate.update = lambda self, sm, **kw: seen.append(kw['a_mpc'])
    run(lead=FAR, mpc_a=-0.8, lead_coast=True)
  finally:
    planner_module.FollowGate.update = original
  assert seen[-1] < -0.55


def test_built_without_init_both_rules_are_off():
  p = planner_module.LongitudinalPlanner.__new__(planner_module.LongitudinalPlanner)
  assert not p.coast_to_set and not p.lead_coast
