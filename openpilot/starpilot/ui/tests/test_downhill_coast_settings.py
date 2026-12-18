from openpilot.common.params import Params
from openpilot.starpilot.longitudinal.downhill_coast import KEY, SURPLUS_KEY, read_surplus
from openpilot.starpilot.ui.feature_settings_owner import FeatureSettingsOwner
from openpilot.starpilot.ui.feature_settings_state import FeatureSettingsRequest, row_change


def test_downhill_toggle_and_slider_share_the_planner_settings(tmp_path):
  params = Params(str(tmp_path))
  owner = FeatureSettingsOwner(params, lambda group: group in ('long', 'long_plan', 'parked_preferences', 'preferences'),
                               vehicle_fingerprint=lambda: 'TEST_CAR')

  def rows():
    state = owner.snapshot('profiles', parked=True, system_long=True, lateral_context=False, metric=False)
    return {row.key: row for row in state.rows}

  initial = rows()
  assert initial[KEY].value == 'Off'
  assert SURPLUS_KEY not in initial
  enable = row_change(initial[KEY])
  assert enable is not None and owner.apply(enable)
  slider = rows()[SURPLUS_KEY]
  assert (float(slider.value), slider.minimum, slider.maximum, slider.step, slider.unit) == (0., 0., 25., 1., 'mph')
  assert read_surplus(params) == 0.
  assert not owner.apply(FeatureSettingsRequest(SURPLUS_KEY, slider.source, '26', vehicle_fingerprint='TEST_CAR'))
  assert owner.apply(FeatureSettingsRequest(SURPLUS_KEY, slider.source, '5', vehicle_fingerprint='TEST_CAR'))
  assert read_surplus(params) > 0.
  active = rows()
  disable = row_change(active[KEY])
  assert disable is not None and owner.apply(disable)
  assert SURPLUS_KEY not in rows()
  assert read_surplus(params) == 0.
  assert params.get(SURPLUS_KEY) == 5.


def test_downhill_stays_available_with_the_upstream_planner_while_sp_only_rows_grey(tmp_path):
  from openpilot.starpilot.longitudinal.sp_planner_only import NOTE
  params = Params(str(tmp_path))

  def rows(selected, system_long=True):
    params.put_bool('UseStarPilotLongitudinalPlanner', selected)
    owner = FeatureSettingsOwner(params, lambda group: True, vehicle_fingerprint=lambda: 'TEST_CAR')
    state = owner.snapshot('profiles', parked=True, system_long=system_long, lateral_context=False, metric=False)
    return owner, {row.key: row for row in state.rows}

  owner, upstream = rows(False)
  assert upstream[KEY].available and upstream[KEY].reason != NOTE
  # Add Extra Boost runs on the upstream planner too (upstream/extra_boost_port.py); Custom Personalities is still StarPilot-only
  assert upstream['ConvergeToSetSpeed'].available and upstream['ConvergeToSetSpeed'].reason != NOTE
  assert not upstream['CustomPersonalities'].available and upstream['CustomPersonalities'].reason == NOTE
  assert not owner.apply(FeatureSettingsRequest('CustomPersonalities', upstream['CustomPersonalities'].source, 'On',
                                                vehicle_fingerprint='TEST_CAR'))
  enable = row_change(upstream[KEY])
  assert enable is not None and owner.apply(enable)
  assert rows(False)[1][SURPLUS_KEY].available
  _, starpilot = rows(True)
  assert starpilot['ConvergeToSetSpeed'].available and starpilot['ConvergeToSetSpeed'].reason != NOTE
  assert starpilot['CustomPersonalities'].reason != NOTE
  # alpha-long greying combines independently: a factory-cruise car keeps its own alpha-long reason on ForceStops on either planner,
  # and the upstream planner still greys its StarPilot-only rows with the planner note
  for selected in (False, True):
    by_key = rows(selected, system_long=False)[1]
    assert 'factory cruise' in by_key['ForceStops'].reason and by_key['ForceStops'].reason != NOTE
    assert by_key['ConvergeToSetSpeed'].reason != NOTE
    if selected:
      assert by_key['CustomPersonalities'].reason != NOTE
    else:
      assert by_key['CustomPersonalities'].reason == NOTE
