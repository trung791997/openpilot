"""radard publishes starpilotRadarState for aLeadXcp even with Conditional/V-ASM off (owner 2026-12-11)."""
from types import SimpleNamespace

from openpilot.cereal import log
from openpilot.selfdrive.controls.radard import RadarD


class _PM:
  def __init__(self):
    self.sent = []

  def send(self, name, msg):
    self.sent.append((name, msg))


def _radard(xcp_alead_log, track=7):
  rd = RadarD(0.0, adjacent_enabled=False, xcp_alead_log=xcp_alead_log)
  rd.radar_state = log.RadarState.new_message()
  rd.radar_state.leadOne.present = True
  rd.radar_state.leadOne.radar = True
  rd.radar_state.leadOne.radarTrackId = track
  rd.honda_bosch_a = SimpleNamespace(alead_xcp_out=[{'aLeadXcp': -1.5, 'radarTrackId': 7, 'xcpRtid': 3}, None])
  return rd


def test_off_sends_only_radar_state():
  pm = _PM()
  _radard(False).publish(pm)
  assert [n for n, _ in pm.sent] == ['radarState']


def test_on_logs_alead_with_inert_adjacent_status():
  pm = _PM()
  _radard(True).publish(pm)
  assert [n for n, _ in pm.sent] == ['radarState', 'starpilotRadarState']
  sp = pm.sent[1][1]
  assert sp.valid is False
  assert str(sp.starpilotRadarState.qualifiedAdjacent.status) == 'unknown'
  one = sp.starpilotRadarState.xcpLeadAccel.leadOne
  assert one.valid and abs(one.aLeadXcp + 1.5) < 1e-6 and one.radarTrackId == 7 and one.xcpRtid == 3
  assert not sp.starpilotRadarState.xcpLeadAccel.leadTwo.valid


def test_slot_invalid_when_published_lead_is_another_track():
  pm = _PM()
  _radard(True, track=9).publish(pm)
  assert not pm.sent[1][1].starpilotRadarState.xcpLeadAccel.leadOne.valid
