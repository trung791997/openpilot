"""Galaxy shows Testing Mode (DmSilentMode) on Developer, reads unset as On and saves it through the gateway."""

from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from openpilot.common.params import Params, ParamKeyType
from openpilot.selfdrive.monitoring import silent_mode
from openpilot.selfdrive.monitoring.policy import monitoring_settings_for
from openpilot.starpilot.galaxy.setting_descriptions import description
from openpilot.starpilot.galaxy.settings import AuthorityContext, SettingsChanged, SettingsGateway, _onroad_preference
from openpilot.starpilot.ui.feature_settings_state import FeatureRow

KEY, LABEL = "DmSilentMode", "Testing Mode"


@pytest.fixture
def setup(tmp_path):
  params = Params(str(tmp_path))
  context = SimpleNamespace(value=AuthorityContext(True, None, None))
  context.sample = lambda: context.value
  return params, context, SettingsGateway(params, Mock(wraps=context), clock=lambda: 10.0)


def _long_timing(params):
  return monitoring_settings_for(params)._VISION_POLICY_ALERT_3_TIMEOUT == 86400.  # the 24 h timing is Testing Mode on


def developer_row(gateway):
  page = gateway.page("developer", "session", b"generation")
  index = next(index for index, row in enumerate(page["rows"]) if row["label"] == LABEL)
  return page, index, page["rows"][index]


def save(gateway, value):
  page, index, _ = developer_row(gateway)
  intent = gateway.preview(page["view"], index, 0, "session", b"generation", value=value)
  assert gateway.confirm(intent["intent"], "session", b"generation")


def test_testing_mode_appears_on_developer_and_unset_reads_on(setup):
  params, _, gateway = setup
  assert silent_mode.KEY == KEY
  assert params.get_type(KEY) == ParamKeyType.BOOL and params.get_default_value(KEY) is True
  assert not Path(params.get_param_path(KEY)).exists()
  _, _, row = developer_row(gateway)
  assert row["value"] == row["defaultValue"] == "On"  # an unset key is On, as policy.monitoring_settings_for reads it
  assert row["available"] and row["choices"] == ["Off", "On"]
  assert _long_timing(params)
  assert not Path(params.get_param_path(KEY)).exists()  # reading never writes the default


def test_testing_mode_uses_existing_description_and_applies_note():
  row = FeatureRow(KEY, LABEL, "On", reason=silent_mode.DESCRIPTION)
  assert description(row).startswith(silent_mode.DESCRIPTION)
  assert silent_mode.APPLIES in description(row)


@pytest.mark.parametrize("start", (None, b"1", b"0"))
def test_set_off_and_on_writes_param_through_gateway(setup, start):
  params, _, gateway = setup
  path = Path(params.get_param_path(KEY))
  if start is not None:
    path.write_bytes(start)
  save(gateway, "Off")
  assert path.read_bytes() == b"0" and developer_row(gateway)[2]["value"] == "Off"
  assert not _long_timing(params)
  save(gateway, "On")
  assert path.read_bytes() == b"1" and developer_row(gateway)[2]["value"] == "On"
  assert _long_timing(params)


def test_reset_to_default_saves_on(setup):
  params, _, gateway = setup
  params.put_bool(KEY, False, block=True)
  page, index, row = developer_row(gateway)
  assert row["value"] == "Off" and row["defaultValue"] == "On"
  intent = gateway.preview(page["view"], index, 0, "session", b"generation", reset_default=True)["intent"]
  assert gateway.confirm(intent, "session", b"generation")
  assert Path(params.get_param_path(KEY)).read_bytes() == b"1"


def test_native_change_is_visible_and_onroad_or_invalid_is_not_editable(setup):
  params, context, gateway = setup
  assert not _onroad_preference("developer", KEY)
  params.put_bool(KEY, False, block=True)
  assert developer_row(gateway)[2]["value"] == "Off"
  page, index, _ = developer_row(gateway)
  intent = gateway.preview(page["view"], index, 0, "session", b"generation", value="On")["intent"]
  context.value = replace(context.value, parked=False)
  with pytest.raises(SettingsChanged):
    gateway.confirm(intent, "session", b"generation")
  assert not developer_row(gateway)[2]["available"]
  assert Path(params.get_param_path(KEY)).read_bytes() == b"0"
  context.value = replace(context.value, parked=True)
  Path(params.get_param_path(KEY)).write_bytes(b"invalid")
  _, _, row = developer_row(gateway)
  assert not row["available"] and not row["choices"]
