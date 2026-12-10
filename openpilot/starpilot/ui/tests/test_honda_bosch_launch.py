"""Vehicle-section toggle for Smooth Launch on Honda Bosch-A longitudinal (HondaBoschLaunch)."""

import tempfile
import unittest
from dataclasses import replace

from openpilot.common.params import Params
from openpilot.starpilot.ui.feature_settings_owner import FeatureSettingsOwner
from openpilot.starpilot.ui.feature_settings_state import row_change


def honda_params(identity, alpha_long):
  from opendbc.car import gen_empty_fingerprint
  from opendbc.car.honda.interface import CarInterface
  return CarInterface.get_params(identity, gen_empty_fingerprint(), [], alpha_long, False, False)


class HondaBoschLaunchTests(unittest.TestCase):
  def setUp(self):
    self.temp = tempfile.TemporaryDirectory()
    self.addCleanup(self.temp.cleanup)
    self.params = Params(self.temp.name)
    self.owner = FeatureSettingsOwner(self.params, lambda group: True, vehicle_fingerprint=lambda: "HONDA")

  def _use(self, identity, alpha_long=True):
    cp = honda_params(identity, alpha_long)
    self.owner.vehicle_params = lambda: cp
    self.owner.vehicle_fingerprint = lambda: cp.carFingerprint
    return cp

  def _rows(self):
    return self.owner.snapshot('vehicle', parked=True, system_long=True, lateral_context=True, metric=False).rows

  def _row(self):
    return next(row for row in self._rows() if row.key == "HondaBoschLaunch")

  def test_civic_bosch_with_longitudinal_shows_the_toggle_off_by_default(self):
    from opendbc.car.honda.values import CAR
    for identity in (CAR.HONDA_CIVIC_BOSCH,):
      cp = self._use(identity)
      self.assertTrue(cp.openpilotLongitudinalControl)
      row = self._row()
      self.assertEqual((row.label, row.value, row.available), ("Smooth Launch", "Off", True), identity)
      self.assertIn("Experimental: tested only in replay.", row.reason)

  def test_hidden_without_longitudinal_or_car_params_or_off_harness_or_other_bosch_a_cars(self):
    from opendbc.car.honda.values import CAR
    for identity in (CAR.HONDA_ACCORD, CAR.HONDA_CRV_5G):
      self._use(identity)
      self.assertNotIn("HondaBoschLaunch", [row.key for row in self._rows()])
    self._use(CAR.HONDA_CIVIC_BOSCH, alpha_long=False)
    self.assertNotIn("HondaBoschLaunch", [row.key for row in self._rows()])
    self.owner.vehicle_params = lambda: None
    self.assertNotIn("HondaBoschLaunch", [row.key for row in self._rows()])
    self._use(CAR.HONDA_CIVIC_2022)  # radarless: not the Bosch-A harness
    self.assertNotIn("HondaBoschLaunch", [row.key for row in self._rows()])

  def test_default_is_off_and_the_saved_preference_applies(self):
    from opendbc.car.honda.values import CAR
    self.assertIs(self.params.get_default_value("HondaBoschLaunch"), False)
    self._use(CAR.HONDA_CIVIC_BOSCH)
    row = self._row()
    request = row_change(row)
    assert request is not None
    self.assertFalse(self.owner.apply(request))  # needs the confirmation
    self.assertTrue(self.owner.apply(replace(request, confirmation=True)))
    self.assertTrue(self.params.get_bool("HondaBoschLaunch"))
    self.assertEqual(self._row().value, "On")


class BoschLaunchPreferenceTests(unittest.TestCase):
  def test_configure_applies_the_saved_toggle_to_the_controller(self):
    from opendbc.car.honda.values import CAR
    from opendbc.car.honda.interface import CarInterface
    from opendbc.car import gen_empty_fingerprint
    from openpilot.starpilot.controller_extensions import configure_controller
    with tempfile.TemporaryDirectory() as temp:
      params = Params(temp)

      def configured():
        cp = CarInterface.get_params(CAR.HONDA_CIVIC_BOSCH, gen_empty_fingerprint(), [], True, False, False)
        ci = CarInterface(cp)
        configure_controller(ci, params)
        return ci.CC.bosch_longitudinal

      self.assertFalse(configured().launch_enabled)
      params.put_bool("HondaBoschLaunch", True, block=True)
      self.assertTrue(configured().launch_enabled)
      params.put_bool("HondaBoschLaunch", False, block=True)
      self.assertFalse(configured().launch_enabled)


if __name__ == "__main__":
  unittest.main()
