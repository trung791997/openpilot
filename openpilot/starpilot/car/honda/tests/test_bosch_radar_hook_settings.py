from dataclasses import replace
from opendbc.car import gen_empty_fingerprint, structs
from opendbc.car.honda import bosch_radar_hook
from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR, HondaFlags, HondaSafetyFlags
from openpilot.common.params import Params
from openpilot.starpilot.ui.feature_settings_owner import FeatureSettingsOwner
from openpilot.starpilot.ui.feature_settings_state import FeaturePage, row_change
from openpilot.starpilot.ui.vehicle_bool import VEHICLE_BOOL_KEYS, confirmation_question
from openpilot.starpilot.vehicle_preferences import VehicleStartupPreferences

Ecu = structs.CarParams.Ecu


def _civic_cp(*, modified_radar: bool, alpha_long: bool = False):
  fp = gen_empty_fingerprint()
  fp[1][0x1A3] = 8
  ver = b'36802-TBA-A160\x00\x00' if modified_radar else b'36802-TBA-A150\x00\x00'
  fw = [structs.CarParams.CarFw(ecu=Ecu.fwdRadar, fwVersion=ver, address=0x18DAB0F1, subAddress=0, logging=False)]
  return CarInterface.get_params(CAR.HONDA_CIVIC_BOSCH, fp, fw, alpha_long, False, False)


def test_unsupported_radar_hides_bosch_radar_hook_row(tmp_path):
  params = Params(str(tmp_path))
  cp = _civic_cp(modified_radar=False)
  owner = FeatureSettingsOwner(params, lambda group: True, vehicle_fingerprint=lambda: cp.carFingerprint,
                               vehicle_params=lambda: cp, configuration_vehicle=lambda: True)
  rows = owner.snapshot('vehicle', parked=True, system_long=False, lateral_context=True, metric=True).rows
  assert not any(row.key == 'HondaBoschRadarHook' for row in rows)


def test_a160_parked_row_confirmation_and_authority(tmp_path):
  assert 'HondaBoschRadarHook' in VEHICLE_BOOL_KEYS
  params = Params(str(tmp_path))
  cp = _civic_cp(modified_radar=True)
  assert cp.flags & HondaFlags.BOSCH_RADAR_HOOK
  permitted = [True]
  owner = FeatureSettingsOwner(params, lambda group: permitted[0], vehicle_fingerprint=lambda: cp.carFingerprint,
                               vehicle_params=lambda: cp, configuration_vehicle=lambda: True)

  assert any(row.page == FeaturePage.VEHICLE
             for row in owner.snapshot(FeaturePage.HUB, parked=True, system_long=False, lateral_context=True, metric=True).rows)
  row = next(row for row in owner.snapshot('vehicle', parked=True, system_long=False, lateral_context=True, metric=True).rows
             if row.key == 'HondaBoschRadarHook')
  assert row.available and row.value == 'Off'
  request = row_change(row)
  assert request is not None
  assert '36802-TBA-A160' in confirmation_question(request)
  assert '-3.5 m/s^2' in confirmation_question(request)

  # Requires confirmation, authority, and parked state
  assert not owner.apply(request)
  permitted[0] = False
  assert not owner.apply(replace(request, confirmation=True))
  permitted[0] = True
  unparked_row = next(r for r in owner.snapshot('vehicle', parked=False, system_long=False, lateral_context=True, metric=True).rows
                      if r.key == 'HondaBoschRadarHook')
  assert not unparked_row.available
  assert owner.apply(replace(request, confirmation=True))
  assert params.get_bool('HondaBoschRadarHook')
  # Stale expected byte fails after commit
  assert not owner.apply(replace(request, confirmation=True))

  # Remains visible in On state too
  cp_on = _civic_cp(modified_radar=True)
  bosch_radar_hook.prepare(cp_on, True)
  owner_on = FeatureSettingsOwner(params, lambda group: True, vehicle_fingerprint=lambda: cp_on.carFingerprint,
                                  vehicle_params=lambda: cp_on, configuration_vehicle=lambda: True)
  row_on = next(r for r in owner_on.snapshot('vehicle', parked=True, system_long=False, lateral_context=True, metric=True).rows
                if r.key == 'HondaBoschRadarHook')
  assert row_on.available and row_on.value == 'On'


def test_vehicle_startup_preferences_gate_bosch_radar_hook(tmp_path):
  params = Params(str(tmp_path))
  params.put_bool('HondaBoschRadarHook', True, block=True)

  # Disabled or SafeMode leaves BOSCH_RADAR_HOOK inactive
  cp_disabled = _civic_cp(modified_radar=True)
  VehicleStartupPreferences.read(params, enabled=False).prepare(cp_disabled)
  assert not bosch_radar_hook.active(cp_disabled)
  assert cp_disabled.safetyConfigs[0].safetyParam == 0

  params.put_bool('SafeMode', True, block=True)
  cp_safe = _civic_cp(modified_radar=True)
  VehicleStartupPreferences.read(params, enabled=True).prepare(cp_safe)
  assert not bosch_radar_hook.active(cp_safe)
  params.put_bool('SafeMode', False, block=True)

  # A150 stays untouched even when param is True
  cp_stock = _civic_cp(modified_radar=False)
  VehicleStartupPreferences.read(params, enabled=True).prepare(cp_stock)
  assert not cp_stock.openpilotLongitudinalControl
  assert cp_stock.safetyConfigs[0].safetyParam == 0

  # Modified A160 radar + enabled + SafeMode off activates radar hook
  cp_on = _civic_cp(modified_radar=True)
  prefs = VehicleStartupPreferences.read(params, enabled=True)
  prefs.prepare(cp_on)
  assert bosch_radar_hook.active(cp_on)
  assert cp_on.safetyConfigs[0].safetyParam == int(HondaSafetyFlags.BOSCH_RADAR_HOOK)
  prefs.finalize(cp_on)
  assert bosch_radar_hook.active(cp_on)
