"""Beta opt-in gate for fusing Bosch-A XCP Array B kinematics into radard."""

from openpilot.starpilot.saved_source import read_saved

KEY = "AlphaHondaXcpRadarAssist"
LABEL = "XCP Radar Assist (Bosch-A) (Beta)"
REASON = (
  "XCP is a diagnostic protocol the Bosch radar unit speaks. Through it we read the radar's own " +
  "tracking data at 20 Hz: Doppler-measured speed and acceleration of the car ahead. Normally " +
  "openpilot only sees the object list the camera publishes. " +
  "On: reads XCP in its own process and blends the radar's own speed and acceleration into " +
  "verified radar tracks. Off: no XCP reads at all. Applies on the next drive."
)


def capability(cp, params=None) -> tuple | None:
  """Return a stable vehicle capability binding when Beta XCP lag removal is supported, else None."""
  if cp is None:
    return None
  try:
    from opendbc.car.honda.bosch_a_radar import VERIFIED_BOSCH_A_CARS
    if (
      cp.brand != "honda"
      or cp.carFingerprint not in VERIFIED_BOSCH_A_CARS
      or cp.radarUnavailable
      or cp.notCar
      or cp.passive
      or cp.dashcamOnly
    ):
      return None
    if params is not None:
      release, readable = read_saved(params, "IsReleaseBranch", 8)
      if not readable or release not in (None, b"0"):
        return None
    return (
      str(cp.carFingerprint),
      str(cp.brand),
      int(cp.flags),
      int(cp.alternativeExperience),
      bool(cp.openpilotLongitudinalControl),
      bool(cp.pcmCruise),
      bool(cp.radarUnavailable),
    )
  except (AttributeError, KeyError, TypeError, ValueError, OverflowError):
    return None


def enabled(params, cp) -> bool:
  """Fail-closed runtime gate: True only on a supported non-release vehicle with an exact saved b'1'."""
  if params is None or capability(cp, params) is None:
    return False
  try:
    raw, readable = read_saved(params, KEY, 8)
  except (OSError, TypeError, ValueError):
    return False
  return bool(readable and raw == b"1")



# Lead policy (radar.py XCP_LEAD_POLICY: the R1-R6 speed rules, lead tweaks, Bosch hold, early confirm, lead vote). Alpha, on
# top of the assist above, with its own setting. Read file-level (read_saved, like the other StarPilot rows) so the key needs
# no native rebuild; it is not in params_keys.h yet. Missing or unreadable = off. radard reads it once at start-up.
LEAD_POLICY_KEY = "HondaXcpLeadPolicy"
LEAD_POLICY_LABEL = "XCP Lead Policy (Alpha)"
LEAD_POLICY_REASON = (
  "Needs XCP Radar Assist on. Adds the lead rules tuned on a 10th-gen Accord: the radar's speed for a paired lead only while fresh " +
  "and from a range that matches the camera's, a short hold when the pairing drops, keeping a dropped in-lane lead up to 2 s, an early " +
  "lead when the model sees it too, and a vote against a camera speed both the model and the radar contradict. Applies on the next drive."
)


def lead_policy_enabled(params) -> bool:
  """True only when the saved lead-policy setting is exactly b'1'."""
  if params is None:
    return False
  try:
    raw, readable = read_saved(params, LEAD_POLICY_KEY, 8)
  except (OSError, TypeError, ValueError, AttributeError):
    return False
  return bool(readable and raw == b"1")


# Anchor-only lead selection (radar.py XCP_ANCHOR_ONLY): Alpha, on top of XCP Radar Assist and XCP Lead Policy.
# Read file-level (read_saved) so the key needs no native rebuild. Missing or unreadable = off. radard reads it once at start-up.
ANCHOR_ONLY_KEY = "HondaXcpAnchorOnly"
ANCHOR_ONLY_LABEL = "XCP Anchor-Only Mode (Alpha)"
ANCHOR_ONLY_REASON = (
  "Needs XCP Radar Assist and XCP Lead Policy on. Limits radar lead selection to XCP-anchored tracks so unanchored camera-bank " +
  "tracks fall back to vision, with a 1 s kinematic hold bounded by camera speed when pairing drops. Applies on the next drive."
)


def anchor_only_enabled(params) -> bool:
  """True only when the saved anchor-only setting is exactly b'1'."""
  if params is None:
    return False
  try:
    raw, readable = read_saved(params, ANCHOR_ONLY_KEY, 8)
  except (OSError, TypeError, ValueError, AttributeError):
    return False
  return bool(readable and raw == b"1")
