"""Adjacent-lane width dips pause the auto-lane-change countdown; edge/blindspot/etc. still reset it."""

import pytest

from openpilot.cereal import log
from openpilot.common.realtime import DT_MDL
from openpilot.selfdrive.controls.lib.desire_helper import AUTO_WIDTH_DIP_GRACE_S, DesireHelper
from openpilot.starpilot.lateral.auto_lane_change import auto_evidence, auto_evidence_detail
from openpilot.starpilot.lateral.lane_change_preferences import LaneChangePolicy
from openpilot.starpilot.lateral.tests.test_auto_lane_change import line, model, submaster

NOW, BOOT, MIN_W = 1_000_000_000, 10_050_000_000, 3.0
DELAY = 0.5
DELAY_FRAMES = round(DELAY / DT_MDL)
GRACE_FRAMES = round(AUTO_WIDTH_DIP_GRACE_S / DT_MDL)
State = log.LaneChangeState


def frame_for(kind):
  frame = model()
  if kind == "narrow":
    frame.laneLines[3] = line(4.3)  # right adjacent width 2.5 m < 3.0 m, road edge still far away
  elif kind == "edge":
    frame.roadEdges[1] = line(3.0)  # shoulder inside the adjacent lane
  return frame


def evidence(kind, **sm_overrides):
  sm = submaster(NOW)
  for key, value in sm_overrides.items():
    setattr(sm.values["carControl" if key == "latActive" else "carState"], key, value)
  return auto_evidence_detail(sm, frame_for(kind), 1, MIN_W, now_mono_ns=NOW, now_boot_ns=BOOT,
                              model_valid=True, vehicle_capable=True)


def make():
  helper = DesireHelper(LaneChangePolicy(auto_lane_change=True, auto_delay_s=DELAY))
  car = submaster(NOW).values["carState"]
  car.vEgo, car.leftBlinker, car.rightBlinker = 15., False, True
  car.steeringPressed, car.steeringTorque = False, 0.
  car.leftBlindspot = car.rightBlindspot = False
  return helper, car


def step(helper, car, kind, engaged=True):
  ok, dip = evidence(kind)
  helper.update(car, True, 1., auto_evidence=ok, width_only_dip=dip, engaged=engaged)
  return ok


def run(helper, car, kinds):
  """Feed frames until the change starts; returns the 1-based frame index it started on (or None)."""
  for i, kind in enumerate(kinds, 1):
    step(helper, car, kind)
    if helper.lane_change_state == State.laneChangeStarting:
      return i
  return None


def baseline_frames():
  """Good frames after entry until the change starts with no dips (float accumulation can make this DELAY_FRAMES + 1)."""
  helper, car = make()
  step(helper, car, "ok")
  return run(helper, car, ["ok"] * (DELAY_FRAMES + 5))


def test_evidence_detail_classifies_failures():
  assert evidence("ok") == (True, False)
  assert evidence("narrow") == (False, True)
  assert evidence("edge") == (False, False)
  assert evidence("ok", latActive=False) == (False, False)
  assert evidence("ok", canValid=False) == (False, False)
  assert evidence("ok", canTimeout=True) == (False, False)
  # a narrow lane with lat inactive / CAN bad is not a "width-only" dip
  assert evidence("narrow", latActive=False) == (False, False)
  assert evidence("narrow", canTimeout=True) == (False, False)
  sm = submaster(NOW)
  assert auto_evidence(sm, frame_for("ok"), 1, MIN_W, now_mono_ns=NOW, now_boot_ns=BOOT, model_valid=True, vehicle_capable=True)


@pytest.mark.parametrize("dip_frames", [1, 3, GRACE_FRAMES])
def test_short_width_dip_pauses_and_change_still_fires(dip_frames):
  helper, car = make()
  step(helper, car, "ok")  # signal on: enters preLaneChange (timer 0)
  assert helper.lane_change_state == State.preLaneChange
  kinds = ["ok"] * 3 + ["narrow"] * dip_frames + ["ok"] * (DELAY_FRAMES + 5)
  started = run(helper, car, kinds)
  # timer pauses: fires after DELAY_FRAMES good frames plus the dip frames (+1 setup frame is the entry frame, no increment)
  assert started == baseline_frames() + dip_frames
  assert started is not None


def test_no_dip_baseline_frame():
  helper, car = make()
  step(helper, car, "ok")
  assert run(helper, car, ["ok"] * (DELAY_FRAMES + 5)) == baseline_frames()


def test_sustained_narrow_lane_resets():
  helper, car = make()
  step(helper, car, "ok")
  run(helper, car, ["ok"] * (baseline_frames() - 3))
  assert helper.pre_lane_change_timer > 0
  for _ in range(GRACE_FRAMES + 1):
    step(helper, car, "narrow")
  assert helper.pre_lane_change_timer == 0.0
  assert helper.auto_status == "laneUnavailable"
  # after the reset the full delay is needed again
  assert run(helper, car, ["ok"] * (DELAY_FRAMES + 5)) == baseline_frames()


def test_dip_budget_is_consecutive_not_cumulative():
  helper, car = make()
  step(helper, car, "ok")
  kinds = (["ok"] * 2 + ["narrow"] * GRACE_FRAMES) * 3 + ["ok"] * (DELAY_FRAMES + 5)
  started = run(helper, car, kinds)
  assert started == baseline_frames() + 3 * GRACE_FRAMES


@pytest.mark.parametrize("hard", ["edge", "blindspot", "signal_blocked", "disengaged", "latinactive", "cantimeout"])
def test_hard_failures_reset_immediately(hard):
  helper, car = make()
  step(helper, car, "ok")
  run(helper, car, ["ok"] * (baseline_frames() - 3))
  assert helper.pre_lane_change_timer > 0
  if hard == "edge":
    step(helper, car, "edge")
  elif hard == "blindspot":
    car.rightBlindspot = True
    step(helper, car, "narrow")  # even with a width dip, a blindspot resets and is reported
    assert helper.auto_status == "blindspotBlocked"
  elif hard == "signal_blocked":
    helper.auto_signal_blocked = True
    step(helper, car, "narrow")
  elif hard == "disengaged":
    step(helper, car, "narrow", engaged=False)
  elif hard == "latinactive":
    ok, dip = evidence("narrow", latActive=False)
    helper.update(car, True, 1., auto_evidence=ok, width_only_dip=dip, engaged=True)
  else:
    ok, dip = evidence("narrow", canTimeout=True)
    helper.update(car, True, 1., auto_evidence=ok, width_only_dip=dip, engaged=True)
  assert helper.pre_lane_change_timer == 0.0
  assert helper.width_dip_s == 0.0


def test_edge_after_dip_resets_and_dip_budget_cleared():
  helper, car = make()
  step(helper, car, "ok")
  run(helper, car, ["ok"] * 5 + ["narrow"] * 2)
  assert helper.pre_lane_change_timer > 0 and helper.width_dip_s > 0
  step(helper, car, "edge")
  assert helper.pre_lane_change_timer == 0.0 and helper.width_dip_s == 0.0


def test_never_fires_on_a_narrow_frame():
  helper, car = make()
  step(helper, car, "ok")
  run(helper, car, ["ok"] * (baseline_frames() - 2))
  assert helper.lane_change_state == State.preLaneChange
  # delay has now been satisfied by timer accounting; a narrow frame must still not start the change
  helper.pre_lane_change_timer = DELAY + DT_MDL
  step(helper, car, "narrow")
  assert helper.lane_change_state == State.preLaneChange
  step(helper, car, "ok")
  assert helper.lane_change_state == State.laneChangeStarting


def test_status_stays_waiting_during_grace_then_lane_unavailable():
  helper, car = make()
  step(helper, car, "ok")
  step(helper, car, "ok")
  assert helper.auto_status == "waitingForDelay"
  for _ in range(GRACE_FRAMES):
    step(helper, car, "narrow")
    assert helper.auto_status == "waitingForDelay"
  step(helper, car, "narrow")
  assert helper.auto_status == "laneUnavailable"
  step(helper, car, "ok")
  assert helper.auto_status == "waitingForDelay"


def test_default_keyword_preserves_old_behaviour():
  helper, car = make()
  helper.update(car, True, 1., auto_evidence=True, engaged=True)
  helper.update(car, True, 1., auto_evidence=True, engaged=True)
  assert helper.pre_lane_change_timer > 0
  helper.update(car, True, 1., auto_evidence=False, engaged=True)
  assert helper.pre_lane_change_timer == 0.0
