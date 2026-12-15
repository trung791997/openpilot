"""Default-on gate for the lead-handoff blend (LEAD_STAB_KIN_BLEND + LEAD_STAB_XCP_LINK_KEEP incl. its agreement gate) in radar.py.

Default ON when XCP Radar Assist is enabled (`b"0"` turns it off). It needs the XCP assist (LINK_KEEP is an XCP match
feature and KIN_BLEND lives in the XCP range authority), so it is only offered where XCP Radar Assist is. radard reads it
once at start, like the XCP assist.
"""

from openpilot.starpilot.car.honda.xcp_radar_assist import capability as _assist_capability, enabled as _assist_enabled
from openpilot.starpilot.saved_source import read_saved

KEY = "LeadHandoffBlend"
LABEL = "Lead handoff blend (experimental)"
REASON = (
  "Smooths speed/accel across radar/vision lead handoffs and keeps a locked XCP target through brief track-link gaps " +
  "when it agrees with vision. Replay-tested only, not road tested."
)


def capability(cp, params=None) -> tuple | None:
  """Same vehicle set as XCP Radar Assist; the toggle only does something while that is on."""
  return _assist_capability(cp, params)


def enabled(params, cp) -> bool:
  """Fail-closed runtime gate: XCP assist on for this vehicle AND unset (default "1") or exact saved b'1'."""
  if params is None or not _assist_enabled(params, cp):
    return False
  try:
    raw, readable = read_saved(params, KEY, 8)
  except (OSError, TypeError, ValueError):
    return False
  return bool(readable and raw in (None, b"1"))
