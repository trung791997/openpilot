"""aLeadXcp: log-only XCP ax + aEgo (clamp [-6, 3], 15 m/s^3 rate limit), kept in BoschALeadPolicy.alead_xcp_out and logged in
starpilotRadarState.xcpLeadAccel. The lead dicts (and so radarState) must be untouched. Nothing may read it."""
from __future__ import annotations

import math
from types import SimpleNamespace

import pytest

from openpilot.common.realtime import DT_MDL
from openpilot.starpilot.car.honda import radar as radar_mod
from openpilot.starpilot.car.honda.radar import BoschALeadPolicy

V_EGO = 20.0
T0 = 10_000_000_000
STEP_NS = 50_000_000


class KalmanParams:
  def __init__(self, dt):
    self.A = [[1.0, dt], [0.0, 1.0]]
    self.C = [1.0, 0.0]
    self.K = [[0.1988689], [0.28555364]]


def model_lead(x, v):
  return SimpleNamespace(x=[x], y=[0.0], v=[v], a=[0.0], xStd=[1.0], yStd=[0.5], vStd=[1.0], prob=0.99)


def target(ax=-3.0, *, trust=True, kin_age=20.0, rtid=403, slot=33, v_rel=-2.0, d_rel=28.0):
  return {"slot": slot, "rtid": rtid, "age": 40, "stage": "measured", "ghost": False, "flags": 0xE0C0, "dRel_m": d_rel,
          "yRel_m": 0.0, "vRel_mps": v_rel, "ax_mps2": ax, "kin_age_ms": kin_age, "lat_valid": True, "trust_accel": trust,
          "op_track_id": 22}


class Rig:
  def __init__(self, *, xcp_assist=True, feature=True):
    self.policy = BoschALeadPolicy(xcp_assist=xcp_assist, xcp_path=None)
    self.radar = SimpleNamespace(ready=True, v_ego=V_EGO, tracks={}, kalman_params=KalmanParams(DT_MDL), v_ego_hist=[V_EGO],
                                 lead_prob_filters=[SimpleNamespace(x=0.5), SimpleNamespace(x=0.0)])
    self.frame = 0
    self.feature = feature

  def val(self):
    return self.policy.alead_xcp_out[0].get('aLeadXcp', math.nan)

  def step(self, tgt, *, a_ego=0.0, d_rel=28.0, v_rel=-2.0):
    self.frame += 1
    ts = T0 + self.frame * STEP_NS
    point = SimpleNamespace(trackId=22, dRel=d_rel, yRel=0.0, vRel=v_rel, deprecated=SimpleNamespace(measured=True))
    sm = {'carState': SimpleNamespace(standstill=False, aEgo=a_ego),
          'modelV2': SimpleNamespace(leadsV3=[model_lead(d_rel + radar_mod.RADAR_TO_CAMERA, V_EGO + v_rel), model_lead(300.0, V_EGO)])}
    sm = _SM(sm, ts, self.frame)
    if tgt is not None:
      self.policy.set_xcp_snapshot({"mono_ns": ts, "tracks_by_op_id": {"22": tgt}, "targets": [tgt]})
    else:
      self.policy.set_xcp_snapshot(None)
    self.policy.update_tracks(sm, SimpleNamespace(points=[point]), self.radar)
    old = radar_mod.XCP_ALEAD_LOG
    radar_mod.XCP_ALEAD_LOG = self.feature
    try:
      return self.policy.leads(sm, self.radar, V_EGO)[0]
    finally:
      radar_mod.XCP_ALEAD_LOG = old


class _SM(dict):
  def __init__(self, d, ts, frame):
    super().__init__(d)
    self.recv_frame = {'radarTracks': frame}
    self.logMonoTime = {'radarTracks': ts, 'modelV2': ts}


def test_matched_trusted_value_is_clamped_ax_plus_aego():
  rig = Rig()
  out = rig.step(target(-3.0), a_ego=0.5)
  assert out['radar'] and out['radarTrackId'] == 22
  assert rig.val() == pytest.approx(-2.5)
  rig2 = Rig()
  rig2.step(target(-9.0), a_ego=0.5)
  assert rig2.val() == pytest.approx(-6.0)
  rig3 = Rig()
  rig3.step(target(5.0), a_ego=0.5)
  assert rig3.val() == pytest.approx(3.0)


def test_rate_limit_holds_step_to_15_mps3():
  rig = Rig()
  rig.step(target(0.0), a_ego=0.0)
  assert rig.val() == pytest.approx(0.0)
  rig.step(target(-6.0), a_ego=0.0)
  assert rig.val() == pytest.approx(-0.75)
  rig.step(target(-6.0), a_ego=0.0)
  assert rig.val() == pytest.approx(-1.5)


def test_rate_limit_resets_on_target_change_and_match_loss():
  rig = Rig()
  rig.step(target(0.0))
  # different XCP slot/rtid: state reset, raw clamped value published without rate limiting
  rig.step(target(-6.0, slot=34, rtid=404))
  assert rig.val() == pytest.approx(-6.0)
  rig2 = Rig()
  rig2.step(target(0.0))
  rig2.step(None)
  assert math.isnan(rig2.val()) and rig2.policy.alead_xcp_out[0] == {}
  rig2.step(target(-6.0))
  assert rig2.val() == pytest.approx(-6.0)


@pytest.mark.parametrize("name,kw", [("untrusted", {"trust": False}), ("stale_kin", {"kin_age": 250.0})])
def test_untrusted_or_stale_is_nan(name, kw):
  rig = Rig()
  out = rig.step(target(-3.0, **kw))
  assert out['present'] and math.isnan(rig.val())


def test_unmatched_and_toggle_off_are_nan():
  assert math.isnan((lambda r: (r.step(None), r.val())[1])(Rig()))
  off = Rig(xcp_assist=False)
  off.step(target(-3.0))
  assert math.isnan(off.val())


def test_lead_dicts_bit_identical_with_and_without_feature():
  seq = [(0.0, 0.0), (-6.0, 0.3), (-4.0, 0.3), (1.0, -0.2), (-6.0, 0.0)]
  on, off = Rig(feature=True), Rig(feature=False)
  for i, (ax, a_ego) in enumerate(seq):
    kw = {"a_ego": a_ego, "d_rel": 28.0 - 0.1 * i, "v_rel": -2.0 - 0.1 * i}
    a = on.step(target(ax, v_rel=kw['v_rel'], d_rel=kw['d_rel']), **kw)
    b = off.step(target(ax, v_rel=kw['v_rel'], d_rel=kw['d_rel']), **kw)
    assert 'aLeadXcp' not in a and a == b
    assert a['aLeadK'].hex() == b['aLeadK'].hex() and a['dRel'].hex() == b['dRel'].hex()
    assert not math.isnan(on.val()) and math.isnan(off.val())


def test_slot_out_carries_track_ids_and_leadtwo_empty():
  rig = Rig()
  rig.step(target(-3.0), a_ego=0.5)
  assert rig.policy.alead_xcp_out[0] == {'aLeadXcp': pytest.approx(-2.5), 'radarTrackId': 22, 'xcpRtid': 403}
  assert rig.policy.alead_xcp_out[1] == {}


def test_custom_capnp_message_roundtrip_and_defaults():
  from openpilot.cereal import log, messaging
  msg = messaging.new_message('starpilotRadarState')
  x = msg.starpilotRadarState.xcpLeadAccel
  x.version = 1
  x.leadOne.valid = True
  x.leadOne.aLeadXcp = -2.5
  x.leadOne.radarTrackId = 22
  x.leadOne.xcpRtid = 403
  with log.Event.from_bytes(msg.to_bytes()) as ev:
    got = ev.starpilotRadarState.xcpLeadAccel
    assert got.version == 1 and got.leadOne.valid and got.leadOne.aLeadXcp == -2.5 and got.leadOne.xcpRtid == 403
    assert not got.leadTwo.valid and got.leadTwo.aLeadXcp == 0.0 and got.leadTwo.radarTrackId == -1 and got.leadTwo.xcpRtid == -1
