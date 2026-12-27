from types import SimpleNamespace

import numpy as np
import pytest

from openpilot.selfdrive.controls.lib.longitudinal_mpc_lib.long_mpc import LEAD_T_IDXS_MODEL, LongitudinalMpc, T_IDXS
from openpilot.selfdrive.controls.radard import RADAR_TO_CAMERA
from openpilot.starpilot.longitudinal.human_following import build_trajectory

V_EGO, V_LEAD, D_REL = 15.0, 12.0, 30.0


def path(a_lead, model_accel, a_lead_tau=0.3):
  t = np.asarray(LEAD_T_IDXS_MODEL)
  v = V_LEAD + model_accel * t
  model = SimpleNamespace(prob=0.99, t=t, x=D_REL + RADAR_TO_CAMERA + V_LEAD * t + model_accel * t**2 / 2, y=np.zeros_like(t), v=v)
  lead = SimpleNamespace(present=True, modelProb=0.99, radar=True, radarTrackId=3, dRel=D_REL, yRel=0.0, vLead=V_LEAD,
                         vRel=V_LEAD - V_EGO, aLeadK=a_lead, aLeadTau=a_lead_tau)
  result = build_trajectory(model, lead, V_EGO, V_EGO)
  assert result is not None
  return result


def test_braking_lead_is_not_planned_as_speeding_up():
  bounded, model_only = path(-1.95, 0.5), path(0.0, 0.5)
  assert np.all(bounded <= model_only)
  assert bounded[np.searchsorted(T_IDXS, 4.0), 1] < V_LEAD - 2.0 < V_LEAD < model_only[np.searchsorted(T_IDXS, 4.0), 1]
  np.testing.assert_allclose(bounded, LongitudinalMpc.extrapolate_lead(D_REL, V_LEAD, -1.45, 0.3))


def test_accel_spike_is_limited():
  np.testing.assert_array_equal(path(-4.4, 0.5), path(-2.0, 0.5))


@pytest.mark.parametrize("a_lead", (1.0, 0.0, -0.5))
def test_mild_lead_accel_keeps_the_model_path(a_lead):
  np.testing.assert_array_equal(path(a_lead, 0.5), path(0.0, 0.5))


def test_model_that_already_brakes_harder_is_kept():
  np.testing.assert_array_equal(path(-1.95, -2.0), path(0.0, -2.0))
