"""One saved planner preference, latched for the manager-owned drive process."""
from dataclasses import dataclass
from importlib import import_module

from openpilot.starpilot.saved_source import read_saved
from openpilot.starpilot.saved_document import commit_exact

KEY = 'UseStarPilotLongitudinalPlanner'


@dataclass(frozen=True)
class PlannerSelection:
  starpilot: bool
  valid: bool
  raw: bytes | None


def read_selection(params):
  raw, readable = read_saved(params, KEY, 8)
  valid = readable and raw in (None, b'0', b'1')
  # Invalid/unreadable preference preserves the default planner. Only an exact
  # saved Off selects upstream; no malformed prefix silently changes a drive.
  return PlannerSelection(raw != b'0' or not readable, valid, raw)


def _blocking_car_params(params):
  from opendbc.car.structs import car
  import openpilot.cereal.messaging as messaging
  return messaging.log_from_bytes(params.get("CarParams", block=True), car.CarParams)


def _saved_car_params(params):
  """Non-blocking read for presentation code; None when CarParams is not published yet."""
  try:
    from opendbc.car.structs import car
    import openpilot.cereal.messaging as messaging
    raw = params.get("CarParams")
    return messaging.log_from_bytes(raw, car.CarParams) if raw else None
  except Exception:
    return None


def icbm_forces_starpilot(params, car_params) -> bool:
  """ICBM active (requested and eligible, the same test plannerd/card use) always plans with the StarPilot planner.
  Computed at runtime; the saved preference is never written. car_params is a CarParams or a zero-argument loader
  that is only called when ICBM is requested."""
  from openpilot.starpilot.car.honda.icbm_caller import requested
  if not requested(params):
    return False
  from openpilot.starpilot.car.honda.icbm_planner import icbm_planner_active
  cp = car_params() if callable(car_params) else car_params
  return cp is not None and icbm_planner_active(cp, params)


def effective_starpilot(params, car_params=None) -> bool:
  """Planner that actually runs: ICBM forces StarPilot, otherwise the saved preference. Presentation callers pass no
  car_params and get a non-blocking CarParams read."""
  if read_selection(params).starpilot:
    return True
  return icbm_forces_starpilot(params, car_params if car_params is not None else (lambda: _saved_car_params(params)))


def run_selected(params, starpilot_main, *, importer=import_module, car_params=None):
  if effective_starpilot(params, car_params if car_params is not None else (lambda: _blocking_car_params(params))):
    return starpilot_main()
  return importer('openpilot.starpilot.longitudinal.upstream.plannerd').main()


def save_selection(params, value, expected, *, authorized):
  if value not in ("Off", "On"):
    return False
  result = commit_exact(params, key=KEY, max_bytes=8, raw=b"1" if value == "On" else b"0",
                        expected=expected, authorized=authorized, temp_prefix=".planner-selection-")
  return result.committed and result.verified
