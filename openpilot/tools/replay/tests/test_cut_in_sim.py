from dataclasses import replace
from types import SimpleNamespace

import numpy as np
import pytest

from openpilot.tools.replay.cut_in_sim import DT, RADAR_TO_CAMERA, Frame, Simulation, cut_in_spans, find_cut_ins, simulate, window
from openpilot.starpilot.car.honda.xcp_cut_in import Target

SOLVER = "openpilot.starpilot.longitudinal.upstream.c_generated_code.acados_ocp_solver_pyx"


@pytest.fixture
def solver():
  pytest.importorskip(SOLVER, reason="the upstream planner's solver is not built", exc_type=ImportError)


def merging_car(seconds=12.0, side=-1.5, **change) -> list[Frame]:
  """Following a lead 25 m ahead at a steady 13 m/s. After 6 s a slower car is 12 m ahead and the camera's lead moves to it."""
  out = []
  lead = SimpleNamespace(present=True, dRel=25.0, yRel=0.0, vRel=0.0, vLead=13.0, vLeadK=13.0, aLeadK=0.0, aLeadTau=0.3, modelProb=0.0, radar=True,
                         radarTrackId=1)
  other = SimpleNamespace(**(vars(lead) | {"present": False}))
  for i in range(int(seconds / DT)):
    t = i * DT
    camera = 25.0 - min(max(t - 5.0, 0.0) / 1.5, 1.0) * 13.0 + RADAR_TO_CAMERA
    camera_lead = SimpleNamespace(prob=0.99, x=[camera] * 6, y=[0.0] * 6, v=[13.0] * 6, a=[0.0] * 6, t=[0.0, 2.0, 4.0, 6.0, 8.0, 10.0])
    model = SimpleNamespace(leadsV3=[camera_lead] * 2, velocity=SimpleNamespace(x=[13.0]), e2e=2.0, px=np.array([0.0, 100.0]), py=np.zeros(2))
    xcp = (100.0 + t, [Target(3, 12.0, -1.0, side, 0.0, 7)] if t >= 6.0 else [])
    out.append(replace(Frame(100.0 + t, 13.0, False, False, True, "standard", 0.0, (lead, other), model, xcp, 0.25), **change))
  return out


def test_without_the_merging_car_the_recording_is_reproduced(solver):
  _, speed = Simulation(merging_car(), 0.25, 0.4).run(None)
  assert speed == pytest.approx([13.0] * len(speed))


def test_a_merging_car_is_braked_for(solver):
  frames = merging_car()
  events = cut_in_spans(find_cut_ins(frames))
  assert len(events) == 1 and 6.0 <= events[0][0] * DT < 6.5
  result = simulate((frames, events[0][0]), 0.25, 0.4)
  assert result["merging car"]["hardest"] < result["as it is"]["hardest"] - 0.3
  assert result["merging car"]["distance"] < result["as it is"]["distance"]


def test_a_car_in_the_next_lane_is_not():
  assert cut_in_spans(find_cut_ins(merging_car(side=-3.5))) == []


def test_the_drivers_gas_overrides_it(solver):
  frames = merging_car(gas=True)
  _, speed = Simulation(frames, 0.25, 0.4).run(find_cut_ins(frames))
  assert speed == pytest.approx([13.0] * len(speed))


def test_window_needs_openpilot_to_be_driving():
  frames = merging_car()
  assert window(frames, 100) == (0, len(frames))
  assert window(frames, 20) is None  # only 1 s
  frames[100].pedal = True
  assert window(frames, 100) is None
