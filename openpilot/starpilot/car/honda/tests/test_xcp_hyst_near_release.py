"""LEAD_STAB_XCP_HYST exit thresholds must not hold a locked XCP target that is >5 m farther than the camera point."""
from types import SimpleNamespace

import pytest

from openpilot.starpilot.car.honda import radar as R


def _t(xd):
  return {"stage": "measured", "lat_valid": True, "lat_updated_ns": 1, "kin_age_ms": 50.0, "flags": 0, "age": 20,
          "dRel_m": xd, "yRel_m": 0.2, "vRel_mps": 0.0, "slot": 3, "rtid": 7}


def _pt(pd):
  return SimpleNamespace(dRel=pd, yRel=0.2, vRel=0.0, trackId=1)


@pytest.fixture
def hyst(monkeypatch):
  monkeypatch.setattr(R, "LEAD_STAB_XCP_HYST", True)


def test_locked_far_xcp_released_when_camera_nearer(hyst):
  # B route t=1313: XCP 76.6 m, camera bank 64 m. Old exit band (0.18*64=11.5 m) held the far XCP.
  ok, _ = R._xcp_target_qualifies(_t(76.6), _pt(64.0), 20.0, locked_slot_key=(3, 7))
  assert not ok


def test_locked_nearer_xcp_keeps_hysteresis(hyst):
  # XCP nearer than camera: exit band still applies (entry band 5.1 m would reject dd=6 m).
  ok, _ = R._xcp_target_qualifies(_t(58.0), _pt(64.0), 20.0, locked_slot_key=(3, 7))
  assert ok
  ok_unlocked, _ = R._xcp_target_qualifies(_t(58.0), _pt(64.0), 20.0, locked_slot_key=None)
  assert not ok_unlocked
