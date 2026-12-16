"""ICBM on a stock-ACC Honda: SLC and vision speed-limit settings are configurable and the runtime gives control."""

from pathlib import Path
from tempfile import TemporaryDirectory

from openpilot.starpilot.car.honda.icbm_planner import icbm_planner_active, planner_cp
from openpilot.starpilot.feature_runtime import slc_runtime_settings, vision_control_enabled
from openpilot.starpilot.galaxy.settings import AuthorityContext, _qualified
from openpilot.starpilot.tests.test_feature_runtime import Files, stock_cp


class IcbmParams(Files):
  def __init__(self, root: Path, icbm: bool):
    super().__init__(root)
    self.icbm = icbm

  def get_bool(self, key):
    assert key == 'ICBM'
    return self.icbm


def _ctx(cp):
  return AuthorityContext(True, cp, b'raw')


def test_galaxy_slc_group_follows_icbm():
  with TemporaryDirectory() as t:
    cp = stock_cp()
    on, off = IcbmParams(Path(t), True), IcbmParams(Path(t), False)
    assert icbm_planner_active(cp, on)
    assert _qualified(_ctx(cp), 'slc', params=on)
    assert not _qualified(_ctx(cp), 'slc', params=off)


def test_icbm_unlocks_cem_and_curve_only():
  with TemporaryDirectory() as t:
    cp = stock_cp()
    on, off = IcbmParams(Path(t), True), IcbmParams(Path(t), False)
    for group in ('conditional', 'conditional_wheel', 'curve'):
      assert _qualified(_ctx(cp), group, params=on), group
      assert not _qualified(_ctx(cp), group, params=off), group
    # personality, ForceStops, profiles (group "long") and long_output stay closed
    for group in ('long', 'long_output'):
      assert not _qualified(_ctx(cp), group, params=on), group


def test_icbm_guards_still_apply():
  with TemporaryDirectory() as t:
    on = IcbmParams(Path(t), True)
    cp = stock_cp()
    cp.dashcamOnly = True
    assert not _qualified(_ctx(cp), 'slc', params=on)


def test_runtime_gives_control_with_planner_cp_under_icbm_and_vision_selected():
  with TemporaryDirectory() as t:
    root = Path(t)
    params = IcbmParams(root, True)
    (root / 'SpeedLimitController').write_bytes(b'1')
    (root / 'SLCPriority1').write_bytes(b'Dashboard')
    (root / 'SLCPriority2').write_bytes(b'Vision')
    real = stock_cp().as_reader()
    planner = planner_cp(real)
    # The real CP (olc False) stays display-only; plannerd and card hand the ICBM planner CP to these gates.
    assert not slc_runtime_settings(params, real, {}).enabled
    assert not vision_control_enabled(params, real)
    settings = slc_runtime_settings(params, planner, {})
    assert settings.enabled and not settings.acceptance.display_only
    assert vision_control_enabled(params, planner)


def test_conditional_and_curve_runtime_gates_pass_with_planner_cp_only():
  from openpilot.starpilot.feature_runtime import enabled
  with TemporaryDirectory() as t:
    root = Path(t)
    params = IcbmParams(root, True)
    (root / 'CurveSpeedController').write_bytes(b'1')
    real = stock_cp().as_reader()
    planner = planner_cp(real)
    for feature in ('conditional', 'curve'):
      assert not enabled(params, real, feature, {}), feature
      assert enabled(params, planner, feature, {}), feature
