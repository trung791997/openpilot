"""Planner tests in this directory build LongitudinalPlanner without a params store. Its Set Speed Assist controller then reads the
device's real SetSpeedAssist setting, so a device with Set Speed Assist saved on silently turned every Add Extra Boost / Encouragement
expectation off (Set Speed Assist wins). Default that read to a store with nothing saved; a test that passes its own params is unaffected."""
import pytest

from openpilot.starpilot.longitudinal.set_speed_assist import controller


class _NothingSaved:
  def get_bool(self, key):
    return False


@pytest.fixture(autouse=True)
def _no_saved_set_speed_assist(monkeypatch):
  monkeypatch.setattr(controller, 'Params', _NothingSaved)
