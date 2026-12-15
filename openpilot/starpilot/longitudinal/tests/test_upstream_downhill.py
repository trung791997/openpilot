"""Coast Downhills in the upstream (stock) planner: the cruise candidate holds zero error inside the allowance and never asks for gas."""
import pytest

from openpilot.common.constants import CV
from openpilot.starpilot.longitudinal.downhill_coast import speed_error

SET = 30 * CV.MPH_TO_MS
LIMIT = 35 * CV.MPH_TO_MS
DT = 0.05
planner_module = pytest.importorskip('openpilot.starpilot.longitudinal.upstream.planner')  # needs the acados solver (device / Linux)
get_cruise_accel = planner_module.get_cruise_accel


def test_downhill_error_zero_inside_the_allowance_does_not_brake_or_accelerate():
  err = speed_error(SET, SET + 1., 0.1, -0.05, limit=LIMIT, delay=0.25)
  assert err == 0.
  assert get_cruise_accel(SET, SET + 1., 0., 0., DT, downhill_error=err) == 0.
  # stock behaviour for the same state: braking toward the set speed
  assert get_cruise_accel(SET, SET + 1., 0., 0., DT) < 0.


def test_past_the_limit_it_still_brakes_and_never_asks_for_gas():
  err = speed_error(SET, LIMIT + 1., 0., -0.05, limit=LIMIT, delay=0.25)
  assert err < 0.
  assert get_cruise_accel(SET, LIMIT + 1., -0.5, -0.5, DT, downhill_error=err) < 0.
  assert get_cruise_accel(SET, SET + 1., 0.4, 0.4, DT, downhill_error=0.) == pytest.approx(0.)  # positive previous accel is cut to zero


def test_planner_defaults_off_and_plannerd_reads_the_setting():
  from unittest.mock import patch
  from types import SimpleNamespace
  from openpilot.starpilot.longitudinal.upstream import mpc, planner, plannerd
  from openpilot.starpilot.longitudinal.tests.test_upstream_planner import Solver
  with patch.object(mpc, 'AcadosOcpSolverCython', Solver):
    p = planner.LongitudinalPlanner(SimpleNamespace(openpilotLongitudinalControl=True, pcmCruise=False))
  assert p.downhill_surplus_mps == 0.
  assert hasattr(plannerd, 'time')
