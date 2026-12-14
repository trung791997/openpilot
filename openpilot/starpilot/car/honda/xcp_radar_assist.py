"""Beta opt-in gate for fusing Bosch-A XCP Array B kinematics into radard."""

from pathlib import Path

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


# Lead policy (radar.py XCP_LEAD_POLICY: the R1-R6 speed rules, lead tweaks, Bosch hold, early confirm, lead vote). Alpha, on top
# of the assist above: armed only by a flag file, read once at radard start-up, so the Beta toggle alone keeps the assist as it is.
#   touch /data/xcp_assist_enable          arms the lead policy (needs the XCP Radar Assist toggle on as well)
#   touch /data/xcp_lead_tweaks_disable    armed policy without the lead tweaks (T1 low-side gate, T2 list release)
#   touch /data/xcp_lead_vote_disable      armed policy without the lead vote
LEAD_POLICY_FLAG = Path("/data/xcp_assist_enable")
LEAD_TWEAKS_DISABLE_FLAG = Path("/data/xcp_lead_tweaks_disable")
LEAD_VOTE_DISABLE_FLAG = Path("/data/xcp_lead_vote_disable")


def lead_policy_armed(flag_path: Path | None = None) -> bool:
  """True only when the arming flag file is present."""
  return (Path(flag_path) if flag_path is not None else LEAD_POLICY_FLAG).is_file()


def lead_tweaks_enabled(flag_path: Path | None = None) -> bool:
  """True unless the opt-out flag file is present (present = the armed policy without the lead tweaks)."""
  return not (Path(flag_path) if flag_path is not None else LEAD_TWEAKS_DISABLE_FLAG).is_file()


def lead_vote_enabled(flag_path: Path | None = None) -> bool:
  """True unless the opt-out flag file is present (present = the armed policy without the lead vote)."""
  return not (Path(flag_path) if flag_path is not None else LEAD_VOTE_DISABLE_FLAG).is_file()
