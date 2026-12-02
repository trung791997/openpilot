"""D-118/D-121 radar pass hold: PassHold tests ported from iq-nav-on-pr10 test_vasm_assist.py (focus tests not
ported, the focus cadence is not), plus the inert-safe RadarPassHold adapter. Static only."""
import json
from types import SimpleNamespace

import pytest

from openpilot.starpilot.spot_monitor.policy import WarningState
from openpilot.starpilot.spot_monitor.radar_pass_hold import (
  LONG_VEHICLE_CLEAR_M, LONG_VEHICLE_MAX_S, PASS_BRIDGE_S, PASS_HOLD_MAX_S, PASS_HOLD_MIN_S, PARAM_KEY,
  AdjacentLead, PassHold, RadarPassHold, pass_hold_seconds,
)

MPH = 0.44704


def test_d118_hold_scales_with_how_fast_you_pass():
  assert pass_hold_seconds(0.0, 5 * MPH) == pytest.approx(12.0 / (5 * MPH))  # ~5.4 s
  assert pass_hold_seconds(0.0, 3 * MPH) == PASS_HOLD_MAX_S, "slow pass: capped"
  assert pass_hold_seconds(0.0, 10 * MPH) == pytest.approx(12.0 / (10 * MPH))  # ~2.7 s
  assert pass_hold_seconds(0.0, 30 * MPH) == PASS_HOLD_MIN_S, "fast pass: floor"
  assert pass_hold_seconds(5.0, 10 * MPH) > pass_hold_seconds(0.0, 10 * MPH), "last seen further ahead: longer"


def _passed_car(d_rel=3.0, v_rel=-10 * MPH, track_id=7):
  return AdjacentLead(True, d_rel, v_rel, track_id)


def test_d118_radar_losing_a_car_we_were_passing_holds_that_side():
  hold = PassHold()
  assert not hold.update("right", _passed_car(d_rel=8.0), 0.0)
  assert not hold.update("right", _passed_car(d_rel=3.0), 0.5)
  assert hold.update("right", None, 0.6), "radar lost it right beside us"
  expected_end = 0.5 + pass_hold_seconds(3.0, 10 * MPH)
  assert hold.update("right", None, expected_end - 0.05)
  assert not hold.update("right", None, expected_end + 0.05)
  assert not hold.update("left", None, 0.6), "only the side we passed on"


def test_d118_a_different_car_replacing_it_also_starts_the_hold():
  hold = PassHold()
  hold.update("left", _passed_car(track_id=7), 0.0)
  assert hold.update("left", AdjacentLead(True, 40.0, 0.0, 9), 0.1)


def test_d118_no_hold_without_a_close_recent_pass():
  far = PassHold()
  far.update("left", _passed_car(d_rel=30.0), 0.0)
  assert not far.update("left", None, 0.1), "last seen 30 m ahead: not about to be beside us"

  not_passing = PassHold()
  not_passing.update("left", _passed_car(v_rel=+1.0), 0.0)
  assert not not_passing.update("left", None, 0.1), "it was pulling away, not being passed"

  stale = PassHold()
  stale.update("left", _passed_car(), 0.0)
  stale.update("left", AdjacentLead(False, 0.0, 0.0), 0.1)  # lost, hold starts from the 0.0 sighting
  assert stale.update("left", None, 0.2)

  pulled_away = PassHold()
  pulled_away.update("left", _passed_car(), 0.0)
  pulled_away.update("left", _passed_car(v_rel=+2.0), 0.1)
  assert not pulled_away.update("left", None, 0.2), "same car sped up before radar lost it"


def test_d118_vision_only_leads_compare_by_distance():
  hold = PassHold()
  hold.update("left", AdjacentLead(True, 4.0, -3.0, -1), 0.0)
  assert not hold.update("left", AdjacentLead(True, 3.0, -3.0, -1), 0.1), "same car, closer"
  assert hold.update("left", AdjacentLead(True, 25.0, -3.0, -1), 0.2), "a jump means radar lost it"


def test_d118_reset_clears_holds():
  hold = PassHold()
  hold.update("left", _passed_car(), 0.0)
  assert hold.update("left", None, 0.1)
  hold.reset()
  assert not hold.update("left", None, 0.2)



def _drive(hold, t0, t1, v_ego, camera, side="right", dt=0.05):
  """Step the hold from t0 to t1 with no radar car; returns [(t, held)]."""
  out, t = [], t0
  while t < t1 - 1e-9:
    out.append((t, hold.update(side, None, t, v_ego, camera(t))))
    t += dt
  return out


def _handed_off(v_ego=32.0, v_rel=-4.0, d_rel=8.0):
  hold = PassHold()
  assert not hold.update("right", AdjacentLead(True, d_rel, v_rel, 44), 0.0, v_ego)
  return hold


def test_d121_without_v_ego_it_is_the_d118_hold():
  hold = PassHold()
  hold.update("right", _passed_car(d_rel=3.0), 0.0)
  assert hold.update("right", None, 0.1, None, True)
  end = pass_hold_seconds(3.0, 10 * MPH)
  assert hold.update("right", None, end - 0.05, None, True)
  assert not hold.update("right", None, end + 0.05, None, True), "camera alone adds nothing without v_ego"


def test_d121_car_pass_ends_with_the_camera_after_the_bridge():
  # route 324-style car pass: radar loses it at 8 m, camera sees ~2 s at 4 m/s (8 m), then clear
  hold = _handed_off()
  cam = lambda t: 2.0 <= t < 4.0  # noqa: E731
  held = dict(_drive(hold, 0.05, 8.0, 32.0, cam))
  assert all(h for t, h in held.items() if t < 4.0)
  assert all(h for t, h in held.items() if 4.0 <= t <= 4.0 + PASS_BRIDGE_S - 0.06)
  plain_end = pass_hold_seconds(8.0, 4.0)  # 5 s: the D-118 hold outlasts this camera pass and its bridge
  assert all(h for t, h in held.items() if t < plain_end - 0.06)
  assert not any(h for t, h in held.items() if t > plain_end + 0.06), "a car is not held like a truck"


def test_d121_bridges_a_short_drop_out_on_a_plain_trailer_side():
  # route 324 seg 108: 0.4 s drop-out mid-trailer after the plain hold had ended
  hold = _handed_off(v_rel=-4.6, d_rel=8.9)
  cam = lambda t: 2.2 <= t < 5.7 or 6.1 <= t < 8.0  # noqa: E731
  held = dict(_drive(hold, 0.05, 8.0, 32.4, cam))
  assert all(h for t, h in held.items() if 2.2 <= t < 8.0)


def test_d121_long_drop_out_is_not_bridged():
  hold = _handed_off(v_rel=-8.0, d_rel=2.0)  # D-118 hold ends at 1.75 s
  cam = lambda t: 1.0 <= t < 1.5 or t >= 3.5  # noqa: E731
  held = dict(_drive(hold, 0.05, 4.0, 32.0, cam))
  assert held[min(held, key=lambda t: abs(t - 2.0))], "inside the bridge"
  assert not held[min(held, key=lambda t: abs(t - 2.5))], "a 2 s gap is not bridged"


def test_d121_semi_is_held_until_its_front_is_well_behind():
  # route 324 seg 101: radar lost it at 8.7 m closing 3.0 m/s; we sped up 31.4 -> 33 m/s; camera on 3.2-10.4 s
  hold = _handed_off(v_ego=31.4, v_rel=-3.0, d_rel=8.7)
  v = lambda t: 31.4 + 1.6 * min(t / 10.4, 1.0)  # noqa: E731
  out, t = [], 0.05
  while t < 20.0:
    out.append((t, hold.update("right", None, t, v(t), 3.2 <= t < 10.4)))
    t += 0.05
  end = max(t for t, h in out if h)
  assert end > 10.4 + 1.0, "held past the camera losing the tractor"
  # dead-reckoned: rear at -LONG_VEHICLE_CLEAR_M when the integrated closing covers d_rel + 38 m
  d, t = 8.7, 0.0
  while d > -LONG_VEHICLE_CLEAR_M:
    d -= (v(t) - (31.4 - 3.0)) * 0.05
    t += 0.05
  assert end == pytest.approx(t, abs=0.15)


def test_d121_semi_hold_is_capped_when_the_gap_stops_closing():
  hold = _handed_off(v_ego=32.0, v_rel=-4.0)
  out = _drive(hold, 0.05, LONG_VEHICLE_MAX_S + 5, 32.0, lambda t: 1.0 <= t < 6.0)  # 20 m seen
  # then we slow to the truck's speed: it never slides back
  hold2 = _handed_off(v_ego=32.0, v_rel=-4.0)
  out = _drive(hold2, 0.05, 6.0, 32.0, lambda t: 1.0 <= t < 6.0)
  out += _drive(hold2, 6.0, LONG_VEHICLE_MAX_S + 5, 28.0, lambda t: False)
  assert dict(out)[min(dict(out), key=lambda t: abs(t - (LONG_VEHICLE_MAX_S - 1)))]
  assert not out[-1][1], "capped"


def test_d121_reset_drops_a_followed_vehicle():
  hold = _handed_off()
  _drive(hold, 0.05, 6.0, 32.0, lambda t: 1.0 <= t < 6.0)
  hold.reset()
  assert not hold.update("right", None, 6.05, 32.0, False)


# --- RadarPassHold adapter (this branch) ---

class FakeParams:
  def __init__(self, value=True, error=None):
    self.value, self.error, self.keys = value, error, []

  def get_bool(self, key):
    self.keys.append(key)
    if self.error is not None:
      raise self.error
    return self.value


def _lead(status=False, d_rel=0.0, v_rel=0.0, track_id=-1):
  return SimpleNamespace(status=status, dRel=d_rel, vRel=v_rel, radarTrackId=track_id)


class FakeSM:
  def __init__(self, left=None, right=None, v_ego=32.0, radar=True, car=True):
    self.data = {"starpilotRadarState": SimpleNamespace(leadLeft=left or _lead(), leadRight=right or _lead()),
                 "carState": SimpleNamespace(vEgo=v_ego)}
    self.seen = {"starpilotRadarState": radar, "carState": car}
    self.alive = dict(self.seen)
    self.valid = dict(self.seen)

  def __getitem__(self, name):
    return self.data[name]


NO_CAMERA = {"left": False, "right": False}


def _enabled():
  assist = RadarPassHold()
  assist.refresh(FakeParams(True))
  return assist


def _pass_and_lose(assist, side="right"):
  car = _lead(True, 3.0, -10 * MPH, 7)
  assist.step(FakeSM(**{side: car}), 0.0, NO_CAMERA)
  return assist.step(FakeSM(), 0.1, NO_CAMERA)


def test_adapter_holds_the_side_radar_lost_when_enabled():
  assist = _enabled()
  assert _pass_and_lose(assist) == {"left": False, "right": True}
  state = assist.apply(WarningState(False, False, 0.1, 0.2))
  assert (state.display_left, state.display_right) == (False, True)
  assert (state.display_left_confidence, state.display_right_confidence) == (0.1, 0.2), "confidences untouched"


def test_adapter_toggle_off_or_unregistered_key_is_stock():
  params = FakeParams(False)
  assist = RadarPassHold()
  assist.refresh(params)
  assert params.keys == [PARAM_KEY]
  assert _pass_and_lose(assist) == NO_CAMERA
  unknown = RadarPassHold()
  unknown.refresh(FakeParams(error=Exception("unknown key")))  # aarch64 params lib not rebuilt yet
  assert not unknown.enabled and _pass_and_lose(unknown) == NO_CAMERA


def test_adapter_turning_off_drops_a_running_hold():
  assist = _enabled()
  assert _pass_and_lose(assist)["right"]
  assist.refresh(FakeParams(False))
  assert assist.step(FakeSM(), 0.2, NO_CAMERA) == NO_CAMERA


def test_adapter_missing_stale_or_unpublished_radar_is_inert():
  for sm in (FakeSM(radar=False), SimpleNamespace(seen={}, alive={}, valid={})):
    assist = _enabled()
    assist.step(sm, 0.0, NO_CAMERA)
    assert assist.step(sm, 0.1, NO_CAMERA) == NO_CAMERA
  # this tree's radard leaves leadLeft/leadRight at defaults (status False): never a hold
  assist = _enabled()
  for t in (0.0, 0.1, 0.2):
    assert assist.step(FakeSM(), t, NO_CAMERA) == NO_CAMERA


def test_adapter_apply_never_clears_a_camera_warning():
  assist = _enabled()
  state = WarningState(True, True, 0.97, 0.98)
  assert assist.apply(state) is state
  _pass_and_lose(assist, "left")
  out = assist.apply(WarningState(False, True, 0.0, 0.98))
  assert (out.display_left, out.display_right) == (True, True)


def test_adapter_reset_clears_hold():
  assist = _enabled()
  assert _pass_and_lose(assist)["right"]
  assist.reset()
  assert assist.step(FakeSM(), 0.2, NO_CAMERA) == NO_CAMERA


# --- XCP assist snapshot as a second sighting source ---

T0 = 100.0  # injected monotonic clock, seconds


def _target(d=5.0, y=3.0, v=-4.0, **kw):
  t = {"stage": "measured", "ghost": False, "flags": 0, "age": 10, "dRel_m": d, "yRel_m": y, "vRel_mps": v,
       "kin_age_ms": 20.0, "lat_valid": True, "rtid": 3}
  t.update(kw)
  return {k: v_ for k, v_ in t.items() if v_ is not _DROP}


_DROP = object()


def _xcp_assist(tmp_path, *targets, now=T0, age_ms=10, raw=None):
  path = tmp_path / "xcp_radar_assist.json"
  if raw is not None:
    path.write_text(raw)
  elif targets is not None:
    path.write_text(json.dumps({"mono_ns": int(now * 1e9) - age_ms * 1_000_000, "targets": list(targets)}))
  assist = RadarPassHold(xcp_path=path)
  assist.refresh(FakeParams(True))
  return assist, path


def _write(path, *targets, now=T0, age_ms=10):
  path.write_text(json.dumps({"mono_ns": int(now * 1e9) - age_ms * 1_000_000, "targets": list(targets)}))


def _xcp_pass(tmp_path, target, v_ego=32.0, **kw):
  """XCP sees the target at T0; at T0+0.1 the file shows nothing: does the side hold?"""
  assist, path = _xcp_assist(tmp_path, target, **kw)
  first = assist.step(FakeSM(v_ego=v_ego), T0, NO_CAMERA)
  _write(path, now=T0 + 0.1)
  return first, assist.step(FakeSM(v_ego=v_ego), T0 + 0.1, NO_CAMERA)


def test_xcp_left_and_right_sightings_hold_their_side(tmp_path):
  assert _xcp_pass(tmp_path, _target(y=3.0))[1] == {"left": True, "right": False}
  assert _xcp_pass(tmp_path, _target(y=-3.0))[1] == {"left": False, "right": True}


def test_xcp_lateral_band_edges(tmp_path):
  for y in (1.0, 6.0, -1.0, -6.0, 0.0):
    assert _xcp_pass(tmp_path, _target(y=y))[1] == NO_CAMERA, y
  assert _xcp_pass(tmp_path, _target(y=1.8))[1]["left"]
  assert _xcp_pass(tmp_path, _target(y=-5.4))[1]["right"]


def test_xcp_range_window_is_22_m_raw(tmp_path):
  assert _xcp_pass(tmp_path, _target(d=21.0))[1]["left"]
  assert _xcp_pass(tmp_path, _target(d=23.0))[1] == NO_CAMERA
  assert _xcp_pass(tmp_path, _target(d=-0.5))[1] == NO_CAMERA


def test_xcp_must_be_closing(tmp_path):
  assert _xcp_pass(tmp_path, _target(v=-0.4))[1] == NO_CAMERA
  assert _xcp_pass(tmp_path, _target(v=+2.0))[1] == NO_CAMERA
  assert _xcp_pass(tmp_path, _target(v=-0.5))[1]["left"]


def test_xcp_hold_time_uses_raw_range(tmp_path):
  first, held = _xcp_pass(tmp_path, _target(d=10.0, v=-5.0))  # (10+12)/5 = 4.4 s from the sighting at T0
  assist, path = _xcp_assist(tmp_path, _target(d=10.0, v=-5.0))
  assist.step(FakeSM(), T0, NO_CAMERA)
  _write(path, now=T0 + 0.1)
  assert assist.step(FakeSM(), T0 + 0.1, NO_CAMERA)["left"]
  assert assist.step(FakeSM(), T0 + 4.3, NO_CAMERA)["left"]
  assert not assist.step(FakeSM(), T0 + 4.5, NO_CAMERA)["left"]


@pytest.mark.parametrize("bad", [
  {"ghost": True}, {"flags": 0x1000}, {"flags": 0x0020}, {"age": 4}, {"kin_age_ms": 250.0}, {"kin_age_ms": _DROP},
  {"stage": "tentative"}, {"lat_valid": False}, {"yRel_m": None}, {"dRel_m": "x"}, {"vRel_mps": float("nan")},
])
def test_xcp_unqualified_targets_are_rejected(tmp_path, bad):
  assert _xcp_pass(tmp_path, _target(**bad))[1] == NO_CAMERA


def test_xcp_other_flag_bits_and_boundary_values_qualify(tmp_path):
  assert _xcp_pass(tmp_path, _target(flags=0xE000, age=5, kin_age_ms=200.0))[1]["left"]


def test_xcp_stale_or_future_snapshot_is_ignored(tmp_path):
  assert _xcp_pass(tmp_path, _target(), age_ms=250)[1] == NO_CAMERA
  assert _xcp_pass(tmp_path, _target(), age_ms=-100)[1] == NO_CAMERA
  assert _xcp_pass(tmp_path, _target(), age_ms=200)[1]["left"]
  assert _xcp_pass(tmp_path, _target(), age_ms=-60)[1]["left"]


def test_xcp_malformed_or_missing_file_equals_camera_only(tmp_path):
  for raw in ("{not json", "[]", '{"mono_ns": "x", "targets": []}', '{"targets": [1, 2]}',
              json.dumps({"mono_ns": int(T0 * 1e9), "targets": [None, 5, {"stage": "measured"}]}), ""):
    assist, _ = _xcp_assist(tmp_path, raw=raw)
    assert assist.step(FakeSM(), T0, NO_CAMERA) == NO_CAMERA
    assert assist.step(FakeSM(), T0 + 0.1, NO_CAMERA) == NO_CAMERA
  missing = RadarPassHold(xcp_path=tmp_path / "nope.json")
  missing.refresh(FakeParams(True))
  assert missing.step(FakeSM(), T0, NO_CAMERA) == NO_CAMERA
  assert _pass_and_lose(missing) == {"left": False, "right": True}, "camera path still works"
  none_path = RadarPassHold(xcp_path=None)  # None selects the default; an unreadable path is the same fail-closed case
  none_path.refresh(FakeParams(True))
  none_path.step(FakeSM(), T0, NO_CAMERA)


def test_xcp_never_clears_a_camera_held_side(tmp_path):
  assist, path = _xcp_assist(tmp_path, _target(y=-3.0))  # XCP says only the right side is busy
  car = _lead(True, 3.0, -10 * MPH, 7)
  assist.step(FakeSM(left=car), T0, NO_CAMERA)
  _write(path, now=T0 + 0.1)  # XCP now shows nothing, nothing contradicts
  assert assist.step(FakeSM(), T0 + 0.1, NO_CAMERA) == {"left": True, "right": True}
  _write(path, _target(y=-3.0, v=+5.0), now=T0 + 0.2)  # XCP shows a car pulling away on the left side: still held
  _write(path, _target(y=3.0, v=+5.0), now=T0 + 0.2)
  assert assist.step(FakeSM(), T0 + 0.2, NO_CAMERA)["left"]


def test_xcp_toggle_off_has_no_effect(tmp_path):
  assist, path = _xcp_assist(tmp_path, _target())
  assist.refresh(FakeParams(False))
  assist.step(FakeSM(), T0, NO_CAMERA)
  _write(path, now=T0 + 0.1)
  assert assist.step(FakeSM(), T0 + 0.1, NO_CAMERA) == NO_CAMERA
  assist.refresh(FakeParams(True))
  assert assist.step(FakeSM(), T0 + 0.2, NO_CAMERA) == NO_CAMERA, "nothing remembered from while it was off"


def test_xcp_and_camera_same_side_hold_is_the_later_deadline(tmp_path):
  # camera sighting: d=3, closing 10 mph -> hold 3.35 s... XCP sighting: d=10, v=-2 -> (10+12)/2 = 11 -> capped 6 s
  assist, path = _xcp_assist(tmp_path, _target(d=10.0, v=-2.0))
  car = _lead(True, 3.0, -10 * MPH, 7)
  assist.step(FakeSM(left=car), T0, NO_CAMERA)
  _write(path, now=T0 + 0.1)
  assert assist.step(FakeSM(), T0 + 0.1, NO_CAMERA)["left"]
  camera_end = T0 + pass_hold_seconds(3.0, 10 * MPH)
  assert pass_hold_seconds(10.0, 2.0) == PASS_HOLD_MAX_S and camera_end < T0 + PASS_HOLD_MAX_S
  assert assist.step(FakeSM(), camera_end + 0.5, NO_CAMERA)["left"], "XCP deadline outlasts the camera's"
  assert not assist.step(FakeSM(), T0 + PASS_HOLD_MAX_S + 0.2, NO_CAMERA)["left"]


def test_xcp_stale_sighting_proves_nothing(tmp_path):
  assist, path = _xcp_assist(tmp_path, _target())
  assist.step(FakeSM(), T0, NO_CAMERA)
  _write(path, now=T0 + 0.7)
  assert assist.step(FakeSM(), T0 + 0.7, NO_CAMERA) == NO_CAMERA, "0.7 s since the last sighting: older than 0.5 s"


def _long_vehicle_run(xcp_path_hold_cls_kwargs, tmp_path):
  assist, path = _xcp_assist(tmp_path, _target(d=8.0, v=-4.0))
  assist.xcp_hold = PassHold(**xcp_path_hold_cls_kwargs)
  sm = FakeSM(v_ego=32.0)
  assist.step(sm, T0, NO_CAMERA)
  _write(path, now=T0 + 0.1)
  t = T0 + 0.1
  while t < T0 + 5.0:  # camera follows it for 4 m/s * 4.9 s ~ 19 m of relative travel: longer than any car
    assist.step(sm, t, {"left": True, "right": False})
    _write(path, now=t)
    t += 0.05
  off_at = t
  while t < off_at + 1.0:  # camera lets go
    out = assist.step(sm, t, NO_CAMERA)
    t += 0.05
  return out["left"]


def test_xcp_long_vehicle_rule_is_not_applied(tmp_path):
  assert not _long_vehicle_run({"handoff_dist": 22.0, "allow_long": False}, tmp_path), "bridge 0.6 s then released"
  # control: the same run with the rule on holds a long vehicle, so the test can tell the difference
  assert _long_vehicle_run({"handoff_dist": 22.0, "allow_long": True}, tmp_path)


def test_xcp_prefers_closing_target_and_nearest(tmp_path):
  assist, path = _xcp_assist(tmp_path, _target(d=2.0, v=+3.0, rtid=1), _target(d=9.0, v=-4.0, rtid=2),
                             _target(d=6.0, v=-4.0, rtid=4))
  assist.step(FakeSM(), T0, NO_CAMERA)
  _write(path, now=T0 + 0.1)
  assert assist.step(FakeSM(), T0 + 0.1, NO_CAMERA)["left"], "the closing car, not the pulling-away one, was remembered"


# --- ground-speed gate: only vehicles moving our way (vEgo + vRel >= 1.5 m/s) ---

def test_xcp_static_target_is_ignored(tmp_path):
  # at 20 m/s a parked car / pole closes at exactly vEgo: ground speed 0
  assert _xcp_pass(tmp_path, _target(v=-20.0), v_ego=20.0)[1] == NO_CAMERA
  assert _xcp_pass(tmp_path, _target(v=-19.0), v_ego=20.0)[1] == NO_CAMERA  # ground speed 1.0 < 1.5


def test_xcp_oncoming_target_is_ignored(tmp_path):
  assert _xcp_pass(tmp_path, _target(v=-35.0), v_ego=20.0)[1] == NO_CAMERA  # ground speed -15


def test_xcp_same_direction_mover_holds(tmp_path):
  assert _xcp_pass(tmp_path, _target(v=-18.5), v_ego=20.0)[1]["left"]  # ground speed exactly 1.5
  assert _xcp_pass(tmp_path, _target(v=-3.0), v_ego=20.0)[1]["left"]  # ground speed 17


@pytest.mark.parametrize("v_ego", [None, float("nan"), float("inf")])
def test_xcp_without_vego_adds_nothing(tmp_path, v_ego):
  assist, _ = _xcp_assist(tmp_path, _target())
  assert assist.xcp.read(int(T0 * 1e9), v_ego) == {"left": None, "right": None}


def test_xcp_mover_behind_closer_static_target_is_chosen(tmp_path):
  assist, _ = _xcp_assist(tmp_path, _target(d=3.0, v=-20.0, rtid=1), _target(d=12.0, v=-4.0, rtid=2))
  lead = assist.xcp.read(int(T0 * 1e9), 20.0)["left"]
  assert lead is not None and lead.d_rel == 12.0 and lead.track_id == 2


def test_xcp_side_sightings_reads_xcp_radar_capnp_from_sm(tmp_path, monkeypatch):
  from openpilot.starpilot.car.honda.xcp_radar_logger import XcpRadarLogger

  unused_path = tmp_path / "unused_assist.json"
  assist = RadarPassHold(xcp_path=unused_path)
  assist.refresh(FakeParams(True))
  monkeypatch.setattr(assist.xcp, "_snapshot", lambda _ns: (_ for _ in ()).throw(AssertionError("should not read disk JSON")))

  def _make_capnp(mono_ns: int, *entries):
    def _slot(slot, d=10.0, y=3.0, v=-4.0, *, ghost=False, flags=0xE0C0, age=15,
              kin_age_ms=20.0, stage="measured", lat_ns=None, rtid=9):
      return {
        "slot": slot, "radar_track_id": rtid, "dRel_m": d, "vRel_mps": v, "yRel_m": y,
        "vyRel_mps": 0.0, "ax_mps2": 0.0, "flags": flags, "subflags": 0x0400, "age": age,
        "qual": 25, "cls_conf": 85, "stage": stage, "fw_stage": stage,
        "measured": stage == "measured", "conf_band": "high", "ghost": ghost,
        "in_path": abs(y) < 1.8, "trust_accel": True, "kin_age_ms": kin_age_ms,
        "op_track_id": None, "op_dRel": None, "op_match_dist_m": None,
        "kin_updated_ns": mono_ns, "kin_changed_ns": mono_ns, "kin_value_changes": 3,
        "lat_updated_ns": mono_ns if lat_ns is None else lat_ns,
        "age_updated_ns": mono_ns, "flags_updated_ns": mono_ns, "updated_ns": mono_ns,
        "last_rtt_ms": 10.0,
      }
    msg = XcpRadarLogger._build_xcp_radar_msg({
      "mono_ns": mono_ns, "v_ego": 32.0,
      "targets": [_slot(*e[0], **e[1]) for e in entries],
      "op_tracks": [],
      "consecutive_f4_timeouts": 0, "f4_timeouts": 0, "wayb_timeouts": 0,
      "handshake_timeouts": 0, "drain_discards": 0,
    })
    return msg.xcpRadar

  def _sm_with(frame: int, xcp_radar):
    sm = FakeSM(v_ego=32.0)
    sm.seen["xcpRadar"] = frame > 0
    sm.alive["xcpRadar"] = frame > 0
    sm.valid["xcpRadar"] = frame > 0
    sm.recv_frame = {"xcpRadar": frame}
    sm.data["xcpRadar"] = xcp_radar
    return sm

  t0_ns = int(T0 * 1e9)
  # Unseen (recv_frame == 0) fails closed without touching unused_path.
  assert assist.step(_sm_with(0, _make_capnp(t0_ns, ((1,), {}))), T0, NO_CAMERA) == NO_CAMERA

  # Record left + right closing sightings at T0 (while ghost / latUpdatedNs==0 / bad-flags / age<5 are filtered out),
  # then clear targets at T0 + 0.1 so both sides enter hold without touching unused_path.
  xcp_ok = _make_capnp(
    t0_ns - 10_000_000,
    ((1,), {"d": 9.0, "y": 3.0, "v": -4.0, "rtid": 101}),
    ((2,), {"d": 11.0, "y": -3.2, "v": -3.0, "rtid": 102}),
    ((3,), {"d": 4.0, "y": 2.5, "v": -5.0, "ghost": True}),
    ((4,), {"d": 4.0, "y": -2.5, "v": -5.0, "lat_ns": 0}),
    ((5,), {"d": 4.0, "y": 2.5, "v": -5.0, "flags": 0x1000}),
    ((6,), {"d": 4.0, "y": 2.5, "v": -5.0, "age": 4}),
  )
  assert assist.step(_sm_with(1, xcp_ok), T0, NO_CAMERA) == NO_CAMERA

  xcp_empty = _make_capnp(int((T0 + 0.1) * 1e9))
  assert assist.step(_sm_with(2, xcp_empty), T0 + 0.1, NO_CAMERA) == {"left": True, "right": True}

  # Reset, verify filtered-out targets alone never trigger a hold, and stale/future/disqualified fail closed.
  assist.reset()
  xcp_only_bad = _make_capnp(
    t0_ns - 10_000_000,
    ((3,), {"d": 4.0, "y": 2.5, "v": -5.0, "ghost": True}),
    ((4,), {"d": 4.0, "y": -2.5, "v": -5.0, "lat_ns": 0}),
    ((5,), {"d": 4.0, "y": 2.5, "v": -5.0, "flags": 0x1000}),
    ((6,), {"d": 4.0, "y": 2.5, "v": -5.0, "age": 4}),
    ((7,), {"d": 4.0, "y": 2.5, "v": -5.0, "kin_age_ms": 250.0}),
  )
  assist.step(_sm_with(3, xcp_only_bad), T0, NO_CAMERA)
  assert assist.step(_sm_with(4, xcp_empty), T0 + 0.1, NO_CAMERA) == NO_CAMERA
  assist.step(_sm_with(5, _make_capnp(t0_ns - 250_000_000, ((1,), {}))), T0, NO_CAMERA)
  assert assist.step(_sm_with(6, xcp_empty), T0 + 0.1, NO_CAMERA) == NO_CAMERA
  assist.step(_sm_with(7, _make_capnp(t0_ns + 100_000_000, ((1,), {}))), T0, NO_CAMERA)
  assert assist.step(_sm_with(8, xcp_empty), T0 + 0.1, NO_CAMERA) == NO_CAMERA
