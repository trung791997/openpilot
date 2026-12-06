"""Bosch-A 0x0E4 radar sideband gating and startup preparation."""

import numpy as np

from opendbc.car import rate_limit, structs
from opendbc.car.honda.values import HondaFlags, HondaSafetyFlags, MODIFIED_RADAR_FW

ACCEL_MIN = -3.5  # m/s^2 (-112 * 0.03125)
ACCEL_MAX = 0.0   # strict decel-only; >= 0.0 preserves stock ACC accel
MAX_JERK = 2.5    # m/s^3 rate limit on sideband accel

_NON_CLASSIC_BOSCH_FLAGS = HondaFlags.BOSCH_RADARLESS | HondaFlags.BOSCH_CANFD | HondaFlags.BOSCH_ALT_RADAR
_ANGLE_PARAM_MASK = int(HondaSafetyFlags.MEPS_ANGLE) | 0xE000
_SafetyModel = structs.CarParams.SafetyModel
_TransmissionType = structs.CarParams.TransmissionType


def radar_fw_detected(candidate, car_fw) -> bool:
  allowed = MODIFIED_RADAR_FW.get(candidate, ())
  if not allowed or not car_fw:
    return False
  radar_observations = [fw for fw in car_fw if fw.ecu == "fwdRadar" and not fw.logging]
  return bool(radar_observations) and all(
    fw.address == 0x18DAB0F1 and fw.subAddress == 0 and fw.fwVersion in allowed
    for fw in radar_observations
  )


def _base_bosch_hook_ok(cp) -> bool:
  if cp is None:
    return False
  flags = int(getattr(cp, "flags", 0))
  safety_configs = getattr(cp, "safetyConfigs", ())
  return bool(
    getattr(cp, "brand", None) == "honda"
    and not getattr(cp, "passive", False)
    and not getattr(cp, "dashcamOnly", False)
    and not getattr(cp, "notCar", False)
    and getattr(cp, "transmissionType", None) != _TransmissionType.manual
    and bool(flags & HondaFlags.BOSCH)
    and not bool(flags & _NON_CLASSIC_BOSCH_FLAGS)
    and bool(flags & HondaFlags.BOSCH_RADAR_HOOK)
    and len(safety_configs) == 1
    and safety_configs[0].safetyModel == _SafetyModel.hondaBosch
  )


def active(cp) -> bool:
  if not _base_bosch_hook_ok(cp):
    return False
  expected_param = int(bool(int(getattr(cp, "flags", 0)) & HondaFlags.BOSCH_ALT_BRAKE)) | int(HondaSafetyFlags.BOSCH_RADAR_HOOK)
  param = int(cp.safetyConfigs[0].safetyParam) & ~_ANGLE_PARAM_MASK
  return (
    bool(getattr(cp, "openpilotLongitudinalControl", False))
    and bool(getattr(cp, "pcmCruise", False))
    and param == expected_param
  )


def eligible(cp) -> bool:
  if not _base_bosch_hook_ok(cp) or not cp.pcmCruise:
    return False
  param = int(cp.safetyConfigs[0].safetyParam) & ~_ANGLE_PARAM_MASK
  if param & int(HondaSafetyFlags.BOSCH_LONG):
    return False
  alt_brake_param = int(bool(cp.flags & HondaFlags.BOSCH_ALT_BRAKE))
  off_state = (not cp.openpilotLongitudinalControl) and (param == alt_brake_param)
  return off_state or active(cp)


def prepare(cp, enabled: bool):
  if cp is None:
    return cp
  if not enabled:
    if active(cp):
      cp.openpilotLongitudinalControl = False
      cp.pcmCruise = True
      cp.safetyConfigs[0].safetyParam &= ~int(HondaSafetyFlags.BOSCH_RADAR_HOOK)
    return cp
  if eligible(cp):
    cp.openpilotLongitudinalControl = True
    cp.pcmCruise = True
    cp.safetyConfigs[0].safetyParam |= int(bool(cp.flags & HondaFlags.BOSCH_ALT_BRAKE)) | int(HondaSafetyFlags.BOSCH_RADAR_HOOK)
  return cp


def shape_sideband_command(
  *,
  accel: float,
  prev_accel: float,
  long_active: bool,
  cruise_enabled: bool,
  brake_pressed: bool,
  gas_pressed: bool,
  stock_aeb: bool,
  stopping: bool,
  standstill: bool,
  cruise_standstill: bool,
  radar_standstill: bool,
  resume_requested: bool,
  lead_visible: bool = False,
  radar_hud_lead: bool = False,
  hook_alive: bool = True,
  dt: float,
) -> tuple[bool, bool, float]:
  """Computes (op_long_active, op_long_resume_ok, op_long_accel) for the 0x0E4 sideband."""
  allow_shaping = bool(hook_alive and long_active and cruise_enabled and not brake_pressed and not gas_pressed and not stock_aeb)
  if not allow_shaping:
    return False, False, 0.0

  in_radar_standstill = bool(cruise_standstill or radar_standstill)
  resume_clear = bool(
    in_radar_standstill and resume_requested and not stopping and accel >= 0.0 and not lead_visible and not radar_hud_lead
  )
  hold_standstill = bool(stopping or in_radar_standstill or (standstill and accel <= 0.0 and not resume_clear))
  if not (accel < 0.0 or prev_accel < 0.0 or hold_standstill or resume_clear):
    return False, False, 0.0

  max_delta = MAX_JERK * dt
  if resume_clear:
    limited_accel = float(np.clip(rate_limit(0.0, prev_accel, -max_delta, max_delta), ACCEL_MIN, ACCEL_MAX))
    if limited_accel >= -1e-6:
      return True, True, 0.0
    return True, False, limited_accel

  target_accel = float(np.clip(accel, ACCEL_MIN, ACCEL_MAX))
  limited_accel = float(np.clip(rate_limit(target_accel, prev_accel, -max_delta, max_delta), ACCEL_MIN, ACCEL_MAX))
  if not hold_standstill and accel >= 0.0 and limited_accel >= -1e-6:
    return False, False, 0.0
  return True, False, limited_accel
