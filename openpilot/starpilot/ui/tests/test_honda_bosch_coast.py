"""Vehicle-section toggle for Coast Before Braking on Honda Bosch-A longitudinal (HondaBoschCoast)."""

import tempfile
import unittest
from unittest import mock
from dataclasses import replace

from openpilot.common.params import Params
from openpilot.starpilot.ui.feature_settings_owner import FeatureSettingsOwner
from openpilot.starpilot.ui.feature_settings_state import row_change


def honda_params(identity, alpha_long):
  from opendbc.car import gen_empty_fingerprint
  from opendbc.car.honda.interface import CarInterface
  return CarInterface.get_params(identity, gen_empty_fingerprint(), [], alpha_long, False, False)


class HondaBoschCoastTests(unittest.TestCase):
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
    return next(row for row in self._rows() if row.key == "HondaBoschCoast")

  def test_bosch_a_cars_with_longitudinal_show_the_toggle_off_by_default(self):
    from opendbc.car.honda.values import CAR
    for identity in (CAR.HONDA_CIVIC_BOSCH, CAR.HONDA_ACCORD, CAR.HONDA_CRV_5G):
      cp = self._use(identity)
      self.assertTrue(cp.openpilotLongitudinalControl)
      row = self._row()
      self.assertEqual((row.label, row.value, row.available), ("Coast Before Braking", "Off", True), identity)
      self.assertIn("Experimental: tested only in replay.", row.reason)

  def test_hidden_without_longitudinal_or_car_params_or_off_harness(self):
    from opendbc.car.honda.values import CAR
    self._use(CAR.HONDA_CIVIC_BOSCH, alpha_long=False)
    self.assertNotIn("HondaBoschCoast", [row.key for row in self._rows()])
    self.owner.vehicle_params = lambda: None
    self.assertNotIn("HondaBoschCoast", [row.key for row in self._rows()])
    self._use(CAR.HONDA_CIVIC_2022)  # radarless: not the Bosch-A harness
    self.assertNotIn("HondaBoschCoast", [row.key for row in self._rows()])

  def test_default_is_off_and_the_switch_can_turn_it_on_and_back_off(self):
    from opendbc.car.honda.values import CAR
    self.assertIs(self.params.get_default_value("HondaBoschCoast"), False)
    self._use(CAR.HONDA_CIVIC_BOSCH)
    row = self._row()
    self.assertEqual(row.value, "Off")
    request = row_change(row)
    assert request is not None
    self.assertFalse(self.owner.apply(request))  # needs the confirmation
    self.assertTrue(self.owner.apply(replace(request, confirmation=True)))
    self.assertTrue(self.params.get_bool("HondaBoschCoast"))
    self.assertEqual(self._row().value, "On")
    again = row_change(self._row())
    assert again is not None
    self.assertTrue(self.owner.apply(replace(again, confirmation=True)))
    self.assertFalse(self.params.get_bool("HondaBoschCoast"))

  def test_the_planner_coast_switches_are_on_the_longitudinal_page_and_change_while_driving(self):
    from opendbc.car.honda.values import CAR
    self._use(CAR.HONDA_CIVIC_BOSCH)
    self.owner.authority = lambda group: group != "parked_preferences"  # driving
    labels = {"HondaCoastToSetSpeed": "Coast to Set Speed", "HondaLeadCoast": "Coast Behind Far Cars"}

    def rows(page='profiles'):
      snapshot = self.owner.snapshot(page, parked=False, system_long=True, lateral_context=True, metric=False)
      return {row.key: row for row in snapshot.rows if row.key in labels}

    self.assertEqual({key: (row.label, row.value, row.available) for key, row in rows().items()},
                     {key: (label, "Off", True) for key, label in labels.items()})
    self.assertEqual(rows('vehicle'), {})
    for key, other in (("HondaCoastToSetSpeed", "HondaLeadCoast"), ("HondaLeadCoast", "HondaCoastToSetSpeed")):
      for value in ("On", "Off"):
        request = row_change(rows()[key])
        assert request is not None
        self.assertTrue(self.owner.apply(request))  # no confirmation, not parked
        self.assertEqual((rows()[key].value, rows()[other].value), (value, "Off"))
        self.assertEqual((self.params.get_bool(key), self.params.get_bool(other)), (value == "On", False))
    self._use(CAR.HONDA_CIVIC_BOSCH, alpha_long=False)
    self.assertEqual(rows(), {})

  def test_the_main_page_opens_on_a_car_without_vehicle_settings(self):
    self.owner.vehicle_params = lambda: None  # every capability check runs, down to the last one
    self.assertTrue(self.owner.snapshot('hub', parked=True, system_long=True, lateral_context=True, metric=False).rows)


class BoschCoastPreferenceTests(unittest.TestCase):
  def test_configure_applies_the_saved_toggle_to_the_controller(self):
    from opendbc.car.honda.values import CAR
    from opendbc.car.honda.interface import CarInterface
    from opendbc.car import gen_empty_fingerprint
    from openpilot.starpilot.controller_extensions import configure_controller
    # Without a saved learner-version file (CI) BoschLearningParams starts a non-blocking Params write into the
    # temp dir, which races the directory cleanup. This test is about the coast toggle, so skip that reset.
    with mock.patch("openpilot.starpilot.car.honda.longitudinal._meta_matches", return_value=True), \
         tempfile.TemporaryDirectory() as temp:
      params = Params(temp)

      def configured():
        cp = CarInterface.get_params(CAR.HONDA_CIVIC_BOSCH, gen_empty_fingerprint(), [], True, False, False)
        ci = CarInterface(cp)
        configure_controller(ci, params)
        return ci.CC.bosch_longitudinal

      self.assertFalse(configured().coast_enabled)  # default off
      params.put_bool("HondaBoschCoast", True, block=True)
      self.assertTrue(configured().coast_enabled)
      params.put_bool("HondaBoschCoast", False, block=True)
      self.assertFalse(configured().coast_enabled)


if __name__ == "__main__":
  unittest.main()
