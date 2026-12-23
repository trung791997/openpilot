"""Coast to Set Speed (HondaCoastToSetSpeed): direct tests of the planner rule.

The rule lives in LongitudinalPlanner._coast_to_set_step (returns the coast decel while active, else None)
and in get_cruise_accel's coast_floor kwarg (caps the cruise plan's lower accel limit). These tests call both
directly; they never run the acados solver. On Windows the Linux-only acados extension and casadi are stubbed
out before the planner import, so the full LongitudinalPlanner constructor runs against a dummy solver.
"""
import sys
import types
from dataclasses import replace
from types import SimpleNamespace

import pytest


def _install_windows_stubs():
  acados_name = "openpilot.selfdrive.controls.lib.longitudinal_mpc_lib.c_generated_code.acados_ocp_solver_pyx"
  try:
    __import__(acados_name)
  except Exception:
    class _Solver:
      def __init__(self, *a, **k):
        pass

      def __getattr__(self, name):
        return lambda *a, **k: None

    m = types.ModuleType(acados_name)
    m.AcadosOcpSolverCython = _Solver
    sys.modules[acados_name] = m
  try:
    import casadi  # noqa: F401
  except Exception:
    c = types.ModuleType("casadi")
    c.SX = type("SX", (), {})
    c.vertcat = lambda *a, **k: None
    sys.modules["casadi"] = c


_install_windows_stubs()

from openpilot.selfdrive.controls.lib.longitudinal_planner import (COAST_TO_SET_DECEL_FALLBACK, COAST_TO_SET_DECEL_MAX,
                                                                   COAST_TO_SET_DECEL_MIN, LongitudinalPlanner, get_cruise_accel)
from openpilot.selfdrive.controls.lib.longitudinal_mpc_lib.long_mpc import LongitudinalPlanSource

DT = 0.05
V_CRUISE = 30.0
V_EGO = 33.0  # above v_cruise + 0.3 margin


def make_cp(brand="honda", fp="HONDA_ACCORD", op_long=True):
  return SimpleNamespace(brand=brand, carFingerprint=fp, fingerprint=fp, openpilotLongitudinalControl=op_long,
                         radarUnavailable=False, flags=0, steerRatio=15.0, wheelbase=2.7, longitudinalActuatorDelay=0.1)


def make_planner(coast=True, cp=None):
  return LongitudinalPlanner(cp if cp is not None else make_cp(), coast_to_set_speed=coast)


def lead(present, dRel, vRel):
  return SimpleNamespace(present=present, dRel=dRel, vRel=vRel)


def radar_state(l1=None, l2=None):
  return SimpleNamespace(leadOne=l1 if l1 is not None else lead(False, 0.0, 0.0),
                         leadTwo=l2 if l2 is not None else lead(False, 0.0, 0.0))


def step(p, v_ego=V_EGO, v_cruise=V_CRUISE, selected=None, a_ego=-0.2, rs=None, reset=False):
  return p._coast_to_set_step(v_ego, v_cruise, v_cruise if selected is None else selected, a_ego,
                              rs if rs is not None else radar_state(), reset)


def cruise_accel(p, coast_floor=None, jerk_limit=False, v_ego=V_EGO, v_cruise=V_CRUISE):
  return get_cruise_accel(False, v_cruise, v_ego, 0.0, 0.0, p.CP, DT, -0.3, True,
                          jerk_limit=jerk_limit, coast_floor=coast_floor)


class TestGetCruiseAccelFloor:
  def test_off_is_identical_to_baseline(self):
    # The feature off: get_cruise_accel with coast_floor=None is exactly the pre-change output.
    p = make_planner(coast=False)
    for e2e, a_prev, jerk in ((False, 0.0, True), (False, -1.0, True), (True, 0.5, True), (False, 0.0, False), (True, -0.8, False)):
      base = get_cruise_accel(e2e, V_CRUISE, V_EGO, a_prev, 0.0, p.CP, DT, -0.3, True, jerk_limit=jerk)
      assert get_cruise_accel(e2e, V_CRUISE, V_EGO, a_prev, 0.0, p.CP, DT, -0.3, True, jerk_limit=jerk,
                              coast_floor=None) == base

  def test_floor_caps_cruise_min(self):
    p = make_planner()
    floor = step(p)
    assert floor == COAST_TO_SET_DECEL_FALLBACK  # fresh car: the learner is not trusted, the 0.3 fallback applies
    a = cruise_accel(p, coast_floor=floor)
    assert a == pytest.approx(-floor)
    assert a >= -floor
    assert cruise_accel(p) < a  # the floor lifted the lower limit (-0.5 -> -0.3)

  def test_floor_does_not_affect_acceleration(self):
    p = make_planner()
    # speeding up: the floor only raises the lower limit, the positive target is untouched
    assert cruise_accel(p, coast_floor=0.3, v_ego=28.0) == cruise_accel(p, v_ego=28.0)


class TestCoastToSetStep:
  def test_on_no_lead_returns_floor(self):
    p = make_planner()
    assert p.coast_to_set
    assert step(p) == COAST_TO_SET_DECEL_FALLBACK

  def test_lead_in_gate_releases_same_cycle(self):
    p = make_planner()
    assert step(p, rs=radar_state(l1=lead(True, 20.0, 0.0))) is None   # closing within the gate
    assert step(p, rs=radar_state(l2=lead(True, 50.0, -0.5))) is None  # far lead, closing at the opening limit

  def test_opening_lead_stays_active(self):
    p = make_planner()
    assert step(p, rs=radar_state(l1=lead(True, 20.0, 0.6))) == COAST_TO_SET_DECEL_FALLBACK

  def test_lead_gate_uses_speed_scales(self):
    p = make_planner()
    # gate = max(3 v, 40 m): at 33 m/s a 90 m gap is inside, at 12 m/s a 45 m gap is outside
    assert step(p, rs=radar_state(l1=lead(True, 90.0, 0.0))) is None
    assert step(p, v_ego=12.0, v_cruise=9.0, rs=radar_state(l1=lead(True, 45.0, 0.0))) == COAST_TO_SET_DECEL_FALLBACK

  def test_mpc_source_does_not_block(self):
    # update() runs mpc.update() first, which sets the source to lead0/lead1 every cycle even with no lead on the road
    for source in (LongitudinalPlanSource.lead0, LongitudinalPlanSource.lead1, LongitudinalPlanSource.e2e):
      p = make_planner()
      p.mpc.source = source
      assert step(p) == COAST_TO_SET_DECEL_FALLBACK

  def test_ceiling_releases(self):
    # v_cruise (the raw set speed) != the selected speed: a ceiling owns the limit, the rule stands down
    p = make_planner()
    assert step(p, selected=V_CRUISE - 5.0) is None

  def test_at_or_below_margin_releases(self):
    p = make_planner()
    assert step(p, v_ego=V_CRUISE + 0.3) is None
    assert step(p, v_ego=V_CRUISE) is None

  def test_fcw_and_force_stop_release(self):
    p = make_planner()
    p.fcw = True
    assert step(p) is None
    p.fcw = False
    p.force_stop_plan = replace(p.force_stop_plan, forcing=True)
    assert step(p) is None

  def test_downhill_deactivation(self):
    p = make_planner()
    for _ in range(39):  # a_ego > -0.05 for 39 cycles: still active
      assert step(p, a_ego=0.0) == COAST_TO_SET_DECEL_FALLBACK
    assert step(p, a_ego=0.0) is None  # the 40th cycle (2.0 s) latches the not-slowing deactivation
    for _ in range(10):  # deactivated: coasting above the set speed does not slow the car
      assert step(p, a_ego=-0.5) is None
    assert step(p, v_ego=V_CRUISE + 0.1, a_ego=-0.5) is None  # at the set speed: release and re-arm
    assert step(p, a_ego=-0.5) == COAST_TO_SET_DECEL_FALLBACK  # active again above the margin while slowing

  def test_reset_state_clears_latches(self):
    p = make_planner()
    for _ in range(40):
      step(p, a_ego=0.0)
    assert step(p, reset=True) is None
    assert step(p, a_ego=-0.5) == COAST_TO_SET_DECEL_FALLBACK  # the not-slowing latch was cleared

  def test_trusted_learner_is_used_and_clipped(self):
    p = make_planner()
    p.coast_to_set_learner.load(0.2975, 2.25e-4, 200)  # T(32 m/s) = 0.528: above the 0.5 cap
    assert step(p) == COAST_TO_SET_DECEL_MAX
    p.coast_to_set_learner.load(0.12, 0.0, 200)  # flat 0.12: below the 0.15 floor
    assert step(p) == COAST_TO_SET_DECEL_MIN
    p.coast_to_set_learner.load(0.30, 0.0, 200)  # flat 0.30: inside the band, used as-is
    assert step(p) == pytest.approx(0.30)


class TestCarGate:
  def test_non_honda_is_inert(self):
    p = make_planner(coast=True, cp=make_cp(brand="toyota", fp="TOYOTA_SIENNA_4TH_GEN"))
    assert not p.coast_to_set
    assert p.coast_to_set_learner is None

  def test_honda_without_op_longitudinal_is_inert(self):
    p = make_planner(coast=True, cp=make_cp(op_long=False))
    assert not p.coast_to_set
    assert p.coast_to_set_learner is None

  def test_flag_off_is_inert(self):
    p = make_planner(coast=False)
    assert not p.coast_to_set
    assert p.coast_to_set_learner is None

  def test_honda_bosch_with_op_longitudinal_is_active(self):
    p = make_planner(coast=True)
    assert p.coast_to_set
    assert p.coast_to_set_learner is not None
