"""Coast Behind Far Cars (HondaLeadCoast): direct tests of the planner rule.

The rule lives in LongitudinalPlanner._lead_coast_step (returns the coast decel while ACTIVE, else None) and in
update()'s cap of the lead candidate (lead_a = max(lead_a, -c)). These tests call the step function and the cap
expression directly; they never run the acados solver. On Windows the Linux-only acados extension and casadi are stubbed out
before the planner import, so the full LongitudinalPlanner constructor runs against a dummy solver.
"""
import os
import sys
import types
from pathlib import Path
from types import SimpleNamespace

import pytest

# Make the file self-contained so it runs both under the run_honda_tests.py runner and under a bare
# `python -m pytest` from the repo's openpilot/ directory: put the repo root (openpilot package) and
# opendbc_repo on sys.path, then install the same Linux-only stubs the runner uses.
_REPO_ROOT = Path(__file__).resolve().parents[5]
for _p in (_REPO_ROOT, _REPO_ROOT / "opendbc_repo"):
  _s = str(_p)
  if _s not in sys.path:
    sys.path.insert(0, _s)


def _install_windows_stubs():
  if "fcntl" not in sys.modules:
    try:
      import fcntl  # noqa: F401
    except ImportError:
      m = types.ModuleType("fcntl")
      m.flock = lambda *a, **k: None
      m.LOCK_EX, m.LOCK_NB, m.LOCK_UN = 2, 4, 0
      sys.modules["fcntl"] = m
  for _attr in ("O_NONBLOCK", "O_DIRECTORY", "O_NOFOLLOW"):
    if not hasattr(os, _attr):
      setattr(os, _attr, 0)
  try:
    import setproctitle  # noqa: F401
  except ImportError:
    m = types.ModuleType("setproctitle")
    m.setproctitle = lambda *a, **k: None
    m.getproctitle = lambda: "pytest"
    sys.modules["setproctitle"] = m
  try:
    import msgq  # noqa: F401
  except ImportError:
    m = types.ModuleType("msgq")
    for name in ("fake_event_handle", "drain_sock_raw", "MultiplePublishersError", "IpcError", "Poller",
                 "SubSocket", "PubSocket", "SocketEventHandle", "toggle_fake_events", "set_fake_prefix",
                 "get_fake_prefix", "delete_fake_prefix", "wait_for_one_event"):
      setattr(m, name, type(name, (), {}))
    m.pub_sock = lambda *a, **k: None
    m.sub_sock = lambda *a, **k: None
    sys.modules["msgq"] = m
  if "openpilot.common.params" not in sys.modules:
    try:
      import openpilot.common.params  # noqa: F401
    except Exception:
      m = types.ModuleType("openpilot.common.params")

      class Params:
        def __init__(self, d: str = ""):
          self.d = d
          self._kv = {}

        def get(self, key: str, block: bool = False, return_default: bool = False):
          v = self._kv.get(key)
          if v is None:
            return b"" if return_default else None
          return v

        def put(self, key: str, val, block: bool = False):
          self._kv[key] = val

        def put_bool(self, key: str, val: bool, block: bool = False):
          self._kv[key] = val

        def get_bool(self, key: str, block: bool = False, return_default: bool = False) -> bool:
          return bool(self._kv.get(key, return_default))

      m.Params = Params
      sys.modules["openpilot.common.params"] = m
  import socket
  if not hasattr(socket, "AF_UNIX"):
    import openpilot.common.swaglog as swaglog
    swaglog.UnixDomainSocketHandler.connect = lambda self: None
    swaglog.UnixDomainSocketHandler.emit = lambda self, record: None
  acados_name = "openpilot.selfdrive.controls.lib.longitudinal_mpc_lib.c_generated_code.acados_ocp_solver_pyx"
  try:
    __import__(acados_name)
  except Exception:
    pass
  mod = sys.modules.get(acados_name)
  if mod is None:
    class _Solver:
      def __init__(self, *a, **k):
        pass

      def __getattr__(self, name):
        return lambda *a, **k: None

    mod = types.ModuleType(acados_name)
    mod.AcadosOcpSolverCython = _Solver
    sys.modules[acados_name] = mod
  try:
    import casadi  # noqa: F401
  except Exception:
    c = types.ModuleType("casadi")
    c.SX = type("SX", (), {})
    c.vertcat = lambda *a, **k: None
    sys.modules["casadi"] = c


_install_windows_stubs()

from openpilot.selfdrive.controls.lib.longitudinal_planner import LongitudinalPlanner
from openpilot.starpilot.longitudinal.honda_coast import COAST_TO_SET_DECEL_FALLBACK
from openpilot.selfdrive.controls.lib.longitudinal_mpc_lib import long_mpc
from openpilot.selfdrive.controls.lib.longitudinal_mpc_lib.long_mpc import LongitudinalPlanSource

# The test runner's plain acados stub has no `reset`; LongitudinalMpc.__init__ calls it. Upgrade the name bound
# in long_mpc (works regardless of which test file imported long_mpc first); the real solver keeps its `reset`.
if not hasattr(long_mpc.AcadosOcpSolverCython, "reset"):
  class _RichSolver:
    def __init__(self, *a, **k):
      pass

    def __getattr__(self, name):
      return lambda *a, **k: None

  long_mpc.AcadosOcpSolverCython = _RichSolver  # ty: ignore[invalid-assignment]  # test stand-in for the native solver

DT = 0.05
V_EGO = 29.0
C = COAST_TO_SET_DECEL_FALLBACK  # fresh car: the learner is not trusted, the 0.3 fallback applies


def make_cp(brand="honda", fp="HONDA_ACCORD", op_long=True):
  return SimpleNamespace(brand=brand, carFingerprint=fp, fingerprint=fp, openpilotLongitudinalControl=op_long,
                         radarUnavailable=False, flags=0, steerRatio=15.0, wheelbase=2.7, longitudinalActuatorDelay=0.1)


def make_planner(lead_coast=True, coast_to_set=False, cp=None):
  return LongitudinalPlanner(cp if cp is not None else make_cp(), coast_to_set_speed=coast_to_set, lead_coast=lead_coast)


def lead(present, dRel, vRel, aLeadK=0.0):
  return SimpleNamespace(present=present, dRel=dRel, vRel=vRel, aLeadK=aLeadK)


def radar_state(l1=None, l2=None):
  return SimpleNamespace(leadOne=l1 if l1 is not None else lead(False, 0.0, 0.0),
                         leadTwo=l2 if l2 is not None else lead(False, 0.0, 0.0))


def make_sm(v_x=()):
  return {'carState': SimpleNamespace(standstill=False, vEgo=V_EGO),
          'modelV2': SimpleNamespace(velocity=SimpleNamespace(x=list(v_x)))}


def step(p, v_ego=V_EGO, rs=None, reset=False, standstill=False, stopping=False, source=None):
  return p._lead_coast_step(v_ego, rs if rs is not None else radar_state(), reset, standstill=standstill,
                            stopping=stopping, source=source)


def cap_lead_a(p, lead_a, v_ego=V_EGO, rs=None, standstill=False, stopping=False):
  """The candidate cap exactly as update() applies it: the step is only consulted when the toggle+gate is on."""
  floor = step(p, v_ego=v_ego, rs=rs, standstill=standstill, stopping=stopping) if p.lead_coast else None
  return lead_a if floor is None else max(lead_a, -floor)


FAR_LEAD = lead(True, 52.0, -1.65)  # far, slow-closing: the rule's ACTIVE case


class TestCarGate:
  def test_non_honda_is_inert(self):
    p = make_planner(cp=make_cp(brand="toyota", fp="TOYOTA_SIENNA_4TH_GEN"))
    assert not p.coast_gate
    assert not p.lead_coast
    assert p.coast_to_set_learner is None

  def test_honda_without_op_longitudinal_is_inert(self):
    p = make_planner(cp=make_cp(op_long=False))
    assert not p.lead_coast
    assert p.coast_to_set_learner is None

  def test_flag_off_is_inert(self):
    p = make_planner(lead_coast=False)
    assert p.coast_gate  # the gate is the car, not the toggle
    assert not p.lead_coast
    assert p.coast_to_set_learner is None

  def test_honda_bosch_with_op_longitudinal_is_active(self):
    p = make_planner()
    assert p.coast_gate
    assert p.lead_coast
    assert p.coast_to_set_learner is not None

  def test_switches_change_while_driving(self):
    p = make_planner(lead_coast=False)
    p.set_coast_switches(True, True)
    assert p.coast_to_set and p.lead_coast
    learner = p.coast_to_set_learner
    assert learner is not None
    p.coast_to_set_not_slowing, p.coast_to_set_not_slowing_s = True, 1.0
    p.set_coast_switches(True, True)  # the 1 Hz read with no change keeps the state
    assert p.coast_to_set_not_slowing and p.coast_to_set_learner is learner
    p.set_coast_switches(False, False)
    assert not (p.coast_to_set or p.lead_coast or p.coast_to_set_not_slowing or p.coast_to_set_not_slowing_s)
    other = make_planner(lead_coast=False, cp=make_cp(op_long=False))
    other.set_coast_switches(True, True)
    assert not (other.coast_to_set or other.lead_coast) and other.coast_to_set_learner is None

  def test_learner_shared_with_coast_to_set(self):
    # the same car gate, learner and decel as Coast to Set Speed
    assert make_planner(lead_coast=True, coast_to_set=True).coast_to_set


class TestStep:
  def test_far_slow_closing_lead_is_active(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=FAR_LEAD)) == C

  def test_active_caps_the_lead_candidate(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    rs = radar_state(l1=FAR_LEAD)
    for lead_a in (-2.0, -1.0, -C, -0.1, 0.5):
      assert cap_lead_a(p, lead_a, rs=rs) >= -C  # the cap only lifts, never brakes harder
    assert cap_lead_a(p, -2.0, rs=rs) == pytest.approx(-C)
    assert cap_lead_a(p, -0.1, rs=rs) == pytest.approx(-0.1)  # gentler candidates pass through

  def test_flag_off_never_caps(self):
    # OFF: the output is identical to the base for every candidate value
    p = make_planner(lead_coast=False)
    p.mpc.source = LongitudinalPlanSource.lead0
    rs = radar_state(l1=FAR_LEAD)
    for lead_a in (-2.0, -1.0, -C, -0.1, 0.5):
      assert cap_lead_a(p, lead_a, rs=rs) == lead_a

  def test_lead_two_is_capped_too(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead1
    assert step(p, rs=radar_state(l2=FAR_LEAD)) == C

  def test_lead_braking_releases_same_cycle(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=lead(True, 52.0, -1.65, aLeadK=-1.0))) is None

  def test_pred_min_gap_below_floor_releases(self):
    # v_ego 29, dRel 30, vRel -6: a coast at -0.3 would close to 30 - 36/0.6 = -30 m, below the 1.2 s / 20 m floor
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=lead(True, 30.0, -6.0))) is None

  def test_below_the_chosen_follow_distance_releases(self):
    # 1.45 s behind a lead at 27.35 m/s follows at 45.7 m; coasting from 52 m at -1.65 m/s ends at 47.5 m, from 48 m at 43.5 m
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    p.mpc.params[0, 4] = 1.45
    assert step(p, rs=radar_state(l1=FAR_LEAD)) == C
    assert step(p, rs=radar_state(l1=lead(True, 48.0, -1.65))) is None

  def test_a_slowing_lead_shrinks_the_predicted_gap(self):
    # a coast at 0.3 behind a lead slowing at 0.25 closes at 0.05: 52 - 1.65**2 / 0.1 = 24.8 m, under the 29 m floor
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=lead(True, 52.0, -1.65, aLeadK=-0.25))) is None

  def test_inside_min_gap_releases(self):
    # under 1 s behind the lead
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=lead(True, 25.0, -1.0))) is None

  def test_opening_lead_is_active(self):
    # vRel >= 0: pred_min_gap = dRel
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=lead(True, 52.0, 0.5))) == C

  def test_non_lead_sources_never_capped(self):
    for source in (LongitudinalPlanSource.cruise, LongitudinalPlanSource.e2e, LongitudinalPlanSource.lead2):
      p = make_planner()
      p.mpc.source = source
      assert step(p, rs=radar_state(l1=FAR_LEAD)) is None
      assert cap_lead_a(p, -2.0, rs=radar_state(l1=FAR_LEAD)) == -2.0

  def test_no_lead_releases(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p) is None  # leadOne absent

  def test_low_speed_releases(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, v_ego=4.0, rs=radar_state(l1=lead(True, 52.0, -1.65))) is None
    assert step(p, v_ego=6.0, rs=radar_state(l1=lead(True, 52.0, -1.65))) == C

  def test_fcw_releases(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    p.fcw = True
    assert step(p, rs=radar_state(l1=FAR_LEAD)) is None

  def test_standstill_and_stopping_release(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=FAR_LEAD), standstill=True) is None
    assert step(p, rs=radar_state(l1=FAR_LEAD), stopping=True) is None

  def test_force_stop_releases(self):
    from dataclasses import replace
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    p.force_stop_plan = replace(p.force_stop_plan, forcing=True)
    assert step(p, rs=radar_state(l1=FAR_LEAD)) is None

  def test_reset_state_releases(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    assert step(p, rs=radar_state(l1=FAR_LEAD), reset=True) is None

  def test_trusted_learner_is_used(self):
    p = make_planner()
    p.mpc.source = LongitudinalPlanSource.lead0
    p.coast_to_set_learner.load(0.30, 0.0, 200)  # flat 0.30: inside the band, used as-is
    assert step(p, rs=radar_state(l1=FAR_LEAD)) == pytest.approx(0.30)
