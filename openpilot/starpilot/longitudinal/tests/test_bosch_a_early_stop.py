"""Static tests for the early stop floor in HondaBoschALongEnhancement.lead. Not road evidence."""
import math
from types import SimpleNamespace

import numpy as np
import pytest

from openpilot.starpilot.longitudinal import honda_bosch_a_long as hbl
from openpilot.starpilot.longitudinal.honda_bosch_a_long import HondaBoschALongEnhancement, early_stop_need
from openpilot.starpilot.longitudinal.tests.test_bosch_a_toggles import upstream
from openpilot.starpilot.longitudinal.tests.test_cruise_ceiling import V_EGO as PLAN_V, messages

BOSCH_A = SimpleNamespace(brand="honda", carFingerprint="HONDA_CIVIC_BOSCH", openpilotLongitudinalControl=True,
                          radarUnavailable=False)
NONE = SimpleNamespace(present=False, dRel=0.0, vRel=0.0, aLeadK=0.0, vLead=0.0)
DT = 0.05
V_EGO = 10.0


def target_step(target):
  return float(np.interp(-target, hbl.STOCK_FEEL_JERK_TARGET_BP, hbl.STOCK_FEEL_JERK_NEED_V)) * DT


FAST_STEP = hbl.STOCK_FEEL_JERK_OUTSIDE * DT


def lead(d, a, v_lead=V_EGO):
  return SimpleNamespace(present=True, dRel=d, vRel=v_lead - V_EGO, aLeadK=a, vLead=v_lead)


def make():
  return HondaBoschALongEnhancement(BOSCH_A, DT)


def shape(enh, l1, prev, target=0.5, **kw):
  args = dict(lead_one=l1, lead_two=NONE, target=target, v_ego=V_EGO, stopping=False, standstill=False,
              reset_state=False, fcw=False, floor=False, prev=prev) | kw
  return enh.lead(**args)


def test_hard_braking_close_lead_brakes_before_the_gap_closes():
  enh, prev = make(), 0.0
  for i in range(4):
    prev = shape(enh, lead(12.0, -2.5), prev)
    assert prev == pytest.approx(-FAST_STEP * (i + 1))


def test_gas_eases_off_at_the_same_rate_as_the_brake_builds():
  enh, prev = make(), 0.4
  for i in range(4):
    prev = shape(enh, lead(12.0, -2.5), prev)
    assert prev == pytest.approx(0.4 - FAST_STEP * (i + 1))


@pytest.mark.parametrize("lead_one, target, expected", (
  (NONE, -0.5, 0.4 - hbl.STOCK_FEEL_GAS_EASE_JERK * DT),
  (lead(25.0, -0.6), -0.5, 0.4 - hbl.STOCK_FEEL_GAS_EASE_JERK * DT),
  (lead(25.0, -0.6), 0.6, 0.6),
  (lead(25.0, 0.0, v_lead=V_EGO - 1.0), -0.5, None),   # closing: the gas cuts at once
  (lead(25.0, -2.0), -0.5, None),                      # lead braking hard: the same
  (NONE, -2.5, None),                                  # hard brake wanted: the same
))
def test_gas_eases_off_only_while_nothing_calls_for_a_brake(lead_one, target, expected):
  out = make().step(lead_one=lead_one, lead_two=NONE, prev=0.4, target=target, v_ego=V_EGO, stopping=False,
                    standstill=False, reset_state=False, fcw=False)
  assert out < 0.0 if expected is None else out == pytest.approx(expected)


@pytest.mark.parametrize("leads, target, expected", (
  ((NONE,), -0.5, 2.0),
  ((NONE,), -3.0, 5.0),
  ((lead(60.0, -2.0, v_lead=5.0),), -0.5, None),   # closing with time left, little braking needed: the table
  ((lead(15.0, -1.8, v_lead=6.0),), -0.5, 2.0 + 3.0 * (50 / 21 - 1.5) / 1.5),  # by the decel needed, whatever the target
  ((lead(60.0, -1.95),), -0.5, 5.0),               # lead braking hard, not closing yet
  ((lead(3.0, 0.0, v_lead=8.0),), -0.5, 5.0),      # TTC under the floor
))
def test_build_rate_outside_the_law(leads, target, expected):
  jerk = hbl.stock_feel_jerk(leads, V_EGO, target=target)
  if expected is None:
    assert jerk < 2.0
  else:
    assert jerk == pytest.approx(expected)


def test_milder_lead_brake_builds_at_the_stock_ramp():
  out = shape(make(), lead(12.0, -1.8), 0.0)
  assert -FAST_STEP < out < 0.0
  assert early_stop_need((lead(12.0, -1.8),), V_EGO)[1] <= hbl.STOCK_FEEL_JERK_V[0]


@pytest.mark.parametrize("l1", (NONE, lead(31.0, -2.5), lead(12.0, -0.9)))
def test_no_lead_far_lead_or_gentle_lead_leaves_a_positive_target_alone(l1):
  assert shape(make(), l1, 0.0) == pytest.approx(shape(make(), l1, None))
  assert shape(make(), l1, 0.0) > 0.0


def test_floor_never_runs_ahead_of_the_published_target():
  enh = make()
  for _ in range(20):
    assert shape(enh, lead(12.0, -2.5), -0.3) >= -0.3 - FAST_STEP - 1e-9


def test_brake_holds_when_it_opens_the_gap_past_the_entry_headway():
  enh = make()
  shape(enh, lead(29.0, -2.0), 0.0)
  assert shape(enh, lead(31.0, -2.0), -0.5) < -0.5


def test_release_is_gradual():
  enh = make()
  shape(enh, lead(12.0, -2.5), -1.0)
  held = enh.early_floor
  shape(enh, NONE, held)
  assert enh.early_floor == pytest.approx(held + hbl.EARLY_STOP_RELEASE_JERK * DT)


def test_release_eases_up_to_the_plan_without_a_step():
  enh = make()
  prev = shape(enh, lead(12.0, -2.5), -0.3)
  outs = [prev := shape(enh, NONE, prev) for _ in range(20)]
  assert outs[-1] == pytest.approx(0.5)
  assert max(b - a for a, b in zip(outs, outs[1:], strict=False)) <= hbl.EARLY_STOP_RELEASE_JERK * DT + 1e-9


@pytest.mark.parametrize("kw", (dict(prev=None), dict(driver_override=True), dict(stopping=True), dict(reset_state=True)))
def test_floor_clears(kw):
  enh = make()
  shape(enh, lead(12.0, -2.5), -1.0)
  assert enh.early_floor < 0.0
  shape(enh, NONE, **({"prev": -1.0} | kw))
  assert enh.early_floor == math.inf


def camera(x=13.5, v=V_EGO, a=-1.2, prob=0.99):
  return SimpleNamespace(prob=prob, x=[x], v=[v], a=[a])


CAMERA_STEP = hbl.EARLY_STOP_CAMERA_JERK * DT


def test_camera_and_radar_agreeing_on_a_braking_lead_start_the_build():
  assert shape(make(), lead(12.0, -0.6), 0.0) > 0.0
  assert shape(make(), lead(12.0, -0.6), 0.0, model_lead=camera()) == pytest.approx(-CAMERA_STEP)


@pytest.mark.parametrize("l1, cam", (
  (lead(12.0, -0.6), None),
  (lead(12.0, -0.6), SimpleNamespace(prob=0.99, x=[], v=[], a=[])),
  (lead(12.0, -0.6), camera(prob=0.8)),
  (lead(12.0, -0.6), camera(x=20.0)),
  (lead(12.0, -0.6), camera(v=V_EGO - 4.0)),
  (lead(12.0, -0.6), camera(a=-0.9)),
  (lead(12.0, -0.3), camera(a=-3.0)),
  (NONE, camera()),
))
def test_camera_brake_is_ignored_unless_it_agrees_with_the_radar_lead(l1, cam):
  assert shape(make(), l1, 0.0, model_lead=cam) == pytest.approx(shape(make(), l1, None))


def test_camera_never_slows_the_fast_build():
  assert shape(make(), lead(12.0, -2.5), 0.0, model_lead=camera()) == pytest.approx(-FAST_STEP)


@pytest.mark.parametrize("d, cam, fast", (
  (12.0, camera(a=0.0), False),                 # the camera sees that lead keep its speed: a radar speed dip
  (12.0, camera(v=V_EGO + 4.0, a=0.0), False),  # also when the dip makes the two speeds disagree
  (8.0, camera(x=9.5, a=0.0), True),            # too little room to wait for the camera
  (12.0, camera(a=-0.8), True),                 # the camera sees some braking
  (12.0, camera(v=V_EGO - 4.0), True),          # hard braking, another speed
  (12.0, camera(x=25.0, a=0.0), True),          # another car
  (12.0, camera(prob=0.8, a=0.0), True),
  (12.0, None, True),
))
def test_fast_build_waits_only_while_the_camera_sees_the_lead_not_braking(d, cam, fast):
  out = shape(make(), lead(d, -2.5), 0.0, model_lead=cam)
  assert out == pytest.approx(-FAST_STEP) if fast else -CAMERA_STEP < out < 0.0


def test_a_calm_camera_lead_never_slows_the_build_for_the_second_lead():
  assert early_stop_need((lead(12.0, 0.0), lead(12.0, -2.5)), V_EGO, model_lead=camera(a=0.0))[1] == hbl.STOCK_FEEL_JERK_OUTSIDE


FAR_V = 19.0
FAR_LEAD = SimpleNamespace(present=True, dRel=90.0, vRel=-5.0, aLeadK=-2.2, vLead=14.0)
FAR_CAM = camera(x=91.5, v=14.0, a=-1.1)


def far_shape(enh, l1, cam, prev=-0.5, v_ego=FAR_V):
  return shape(enh, l1, prev, v_ego=v_ego, model_lead=cam)


def test_far_hard_braking_lead_is_remembered_after_it_disappears():
  enh = make()
  assert far_shape(enh, FAR_LEAD, FAR_CAM) == pytest.approx(-0.5 - hbl.EARLY_STOP_FAR_JERK * DT)
  room = enh.far_room
  assert room == pytest.approx(90.0 + 14.0**2 / 3.3 - hbl.STOCK_FEEL_LEAD_STOP_GAP)
  far_shape(enh, NONE, None)
  assert enh.far_room == pytest.approx(room - FAR_V * DT)
  for _ in range(int(hbl.EARLY_STOP_FAR_HOLD_S / DT)):
    far_shape(enh, NONE, None)
  assert enh.far_room is None


def test_far_memory_lasts_three_seconds():
  enh = make()
  far_shape(enh, FAR_LEAD, FAR_CAM)
  for _ in range(58):  # 2.9 s
    far_shape(enh, NONE, None)
  assert enh.far_room is not None
  for _ in range(4):  # 3.1 s
    far_shape(enh, NONE, None)
  assert enh.far_room is None


@pytest.mark.parametrize("change,cam,v_ego", (
  ({"aLeadK": -1.5}, FAR_CAM, FAR_V),
  ({}, None, FAR_V),
  ({}, camera(x=91.5, v=14.0, a=-0.6), FAR_V),
  ({}, camera(x=91.5, v=14.0, a=0.0), FAR_V),
  ({"dRel": 110.0}, camera(x=111.5, v=14.0, a=-1.1), FAR_V),
  ({"dRel": 40.0, "vLead": 6.0}, camera(x=41.5, v=6.0, a=-1.1), 9.0),
))
def test_far_memory_needs_radar_camera_range_and_speed(change, cam, v_ego):
  enh = make()
  far_shape(enh, SimpleNamespace(**(vars(FAR_LEAD) | change)), cam, v_ego=v_ego)
  assert enh.far_room is None


@pytest.mark.parametrize("after", (
  SimpleNamespace(present=True, dRel=40.0, vRel=-3.0, aLeadK=0.0, vLead=16.0),
  SimpleNamespace(present=True, dRel=90.0, vRel=1.0, aLeadK=0.0, vLead=20.0),
))
def test_far_memory_drops_for_a_near_or_faster_lead(after):
  enh = make()
  far_shape(enh, FAR_LEAD, FAR_CAM)
  far_shape(enh, after, None)
  assert enh.far_room is None


def test_far_memory_clears_on_driver_override():
  enh = make()
  far_shape(enh, FAR_LEAD, FAR_CAM)
  shape(enh, NONE, -0.5, driver_override=True)
  assert enh.far_room is None


def plan(aLeadK, frames, camera_a=None, gas_frame=None):
  """Lowest target the real upstream planner publishes for a lead at ego speed that starts reading `aLeadK`."""
  p, low = upstream(SimpleNamespace(**vars(BOSCH_A), longitudinalActuatorDelay=0.25)), 0.0
  for i in range(60 + frames):
    sm, _ = messages(lead=True)
    sm["carState"].gasPressed = i == gas_frame
    braking = i >= 60
    for l in (sm["radarState"].leadOne, sm["radarState"].leadTwo):
      l.dRel, l.vLead, l.vLeadK, l.vRel, l.radarTrackId = 40.0, PLAN_V, PLAN_V, 0.0, 7
      l.aLeadK = aLeadK if braking else 0.0
    if camera_a is not None and braking:
      cam = sm["modelV2"].init("leadsV3", 1)[0]
      cam.prob, cam.x, cam.v, cam.a = 0.99, [41.5] * 6, [PLAN_V] * 6, [camera_a] * 6
    p.update(sm)
    if braking:
      low = min(low, float(p.output_a_target))
  return low


def test_planner_brakes_early_for_a_known_track():
  assert plan(-2.5, 6) < -0.9
  assert plan(-2.5, 6, gas_frame=59) < -0.9


def test_planner_passes_the_camera_lead():
  assert plan(-0.6, 6, camera_a=-1.5) < plan(-0.6, 6) - 0.3


def test_final_stop_uses_the_space_left():
  assert early_stop_need((lead(3.0, -1.5, v_lead=0.0), NONE), 2.0)[0] < 1.5
  assert early_stop_need((lead(0.5, -1.5, v_lead=0.0), NONE), 2.0)[0] == 3.5
  assert early_stop_need((lead(20.0, -1.5, v_lead=0.0), NONE), 8.0)[0] == pytest.approx(2.0)  # still aims for the full gap


FAR_CLOSING = lead(43.0, 0.0, V_EGO - 1.4)  # closing slowly: the gentle Stock Brake Feel law applies


def after_law(l1, l2, target=-2.0):
  """The lead candidate and the final target one cycle after a -0.1 brake (no early stop floor)."""
  enh = make()
  enh.lead_prev = -0.1
  out = shape(enh, l1, None, target=target, lead_two=l2)
  return out, enh.step(lead_one=l1, lead_two=l2, prev=-0.1, target=target, v_ego=V_EGO, stopping=False, standstill=False,
                       reset_state=False, fcw=False)


def test_a_far_second_lead_never_softens_braking_for_a_braking_leadone():
  braking = lead(25.0, -1.3)  # braking, not closing yet
  alone, both = after_law(braking, NONE), after_law(braking, FAR_CLOSING)
  assert both == pytest.approx(alone)
  assert alone[1] == pytest.approx(-0.1 - target_step(-2.0))


def test_a_far_second_lead_stays_gentle_when_leadone_is_not_braking():
  capped, rate = after_law(lead(25.0, 0.0), FAR_CLOSING)
  assert capped > -2.0
  assert rate > -0.1 - FAST_STEP


def test_a_far_second_lead_does_not_start_the_soft_exit_for_leadone():
  enh = make()
  for _ in range(3):
    shape(enh, lead(25.0, 0.0), None, target=-0.1, lead_two=FAR_CLOSING)
  assert not enh.law_recent
  out = enh.step(lead_one=lead(25.0, -0.6), lead_two=FAR_CLOSING, prev=-0.1, target=-2.0, v_ego=V_EGO, stopping=False,
                 standstill=False, reset_state=False, fcw=False)
  assert out == pytest.approx(-0.1 - target_step(-2.0))


def test_a_second_lead_alone_still_gets_the_soft_exit():
  enh = make()
  for _ in range(3):
    shape(enh, NONE, None, target=-0.1, lead_two=FAR_CLOSING)
  assert enh.law_recent
