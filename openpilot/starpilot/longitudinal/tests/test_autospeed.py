"""comma 1.0 Autospeed on the stock planner only: the e2e candidate is in the min() whatever experimentalMode says.

Runs the real planners' update() with a fake native solver (a flat zero MPC plan), so the MPC candidate is 0 and the
cruise candidate is positive (set speed far above v_ego); the model's desiredAcceleration is the only thing that can win
with a negative value. Scripted unit tests (static), not road evidence.
"""
import unittest
from unittest.mock import patch

import numpy as np

from openpilot.cereal import log
from openpilot.selfdrive.controls.lib import longitudinal_planner as starpilot_planner
from openpilot.selfdrive.controls.lib.longitudinal_mpc_lib import long_mpc
from openpilot.starpilot.longitudinal.set_speed_assist.tests.test_planner_hook import BOTH_CARS, CARS, V_EGO, car_params, make_frame
from openpilot.starpilot.longitudinal.upstream import mpc as upstream_mpc
from openpilot.starpilot.longitudinal.upstream import planner as upstream_planner

E2E = log.LongitudinalPlan.LongitudinalPlanSource.e2e
MODEL_BRAKE = -1.0  # model asks for braking nothing else wants: only the e2e candidate can produce it


class FlatSolver:
  """Stands in for the compiled acados solver: always converged, an all-zero plan."""
  def __init__(self, *_):
    pass
  def reset(self):
    pass
  def cost_set(self, *_):
    pass
  def set(self, *_):
    pass
  def constraints_set(self, *_):
    pass
  def solve(self):
    return 0
  def get_stats(self, _):
    return [0.]
  def get(self, _stage, key):
    return np.zeros(3 if key == 'x' else 1)


def run(kind, cp, experimental, *, ticks=40):
  """Plan `ticks` frames with the model braking; returns the planner after the last one."""
  module, mpc_module = (upstream_planner, upstream_mpc) if kind == 'upstream' else (starpilot_planner, long_mpc)
  with patch.object(mpc_module, 'AcadosOcpSolverCython', FlatSolver):
    planner = module.LongitudinalPlanner(cp, init_v=V_EGO)
  for tick in range(ticks):
    sm, now = make_frame(tick, a_desired=MODEL_BRAKE)
    sm['selfdriveState'].experimentalMode = experimental
    sm['carState'].vCruise = 120.  # km/h, well above V_EGO: the cruise candidate is never the brake
    sm['carState'].gasPressed = False
    sm['carState'].brakePressed = False
    if kind == 'starpilot':
      planner.update(sm, now_ns=now)
    else:
      planner.update(sm)
  return planner


class TestAutospeed(unittest.TestCase):
  def test_stock_planner_considers_e2e_with_experimental_mode_off(self):
    for car in BOTH_CARS:
      with self.subTest(car=car):
        planner = run('upstream', car_params(*CARS[car]), experimental=False)
        self.assertEqual(planner.mpc.source, E2E)
        self.assertLess(planner.output_a_target, -0.3)  # the model's braking reached the output

  def test_stock_planner_is_the_same_in_either_experimental_mode(self):
    cp = car_params(*CARS['civic'])
    chill, experimental = run('upstream', cp, experimental=False), run('upstream', cp, experimental=True)
    self.assertEqual(chill.output_a_target, experimental.output_a_target)
    self.assertEqual(chill.mpc.source, experimental.mpc.source)

  def test_starpilot_planner_still_gates_e2e_on_experimental_mode(self):
    for car in BOTH_CARS:
      with self.subTest(car=car):
        chill = run('starpilot', car_params(*CARS[car]), experimental=False)
        self.assertNotEqual(chill.mpc.source, E2E)
        self.assertGreater(chill.output_a_target, MODEL_BRAKE / 2)  # the model's braking never reached the output
        experimental = run('starpilot', car_params(*CARS[car]), experimental=True)
        self.assertEqual(experimental.mpc.source, E2E)


if __name__ == '__main__':
  unittest.main()
