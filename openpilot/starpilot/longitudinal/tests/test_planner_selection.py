"""Real saved-source/CAS selection; upstream algorithm imports qualify separately."""
import ast
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest

from openpilot.starpilot.longitudinal.planner_selection import KEY, read_selection, run_selected, save_selection


class Params:
  def __init__(self, root):
    self.root = Path(root)
    (self.root / 'd').mkdir()

  def get_param_path(self, key):
    return str(self.root / 'd' / key)


class IcbmParams(Params):
  def __init__(self, root, icbm):
    super().__init__(root)
    self.icbm = icbm

  def get_bool(self, key):
    assert key == 'ICBM'
    return self.icbm


def honda_bosch_stock_acc():
  from opendbc.car.honda.values import HondaFlags
  return SimpleNamespace(brand='honda', flags=int(HondaFlags.BOSCH), pcmCruise=True, openpilotLongitudinalControl=False,
                         passive=False, dashcamOnly=False, notCar=False)


class TestIcbmForcesStarpilot(unittest.TestCase):
  def run_with(self, icbm, saved, cp=None):
    with tempfile.TemporaryDirectory() as root:
      params = IcbmParams(root, icbm)
      if saved is not None:
        Path(params.get_param_path(KEY)).write_bytes(saved)
      calls = []
      def importer(name):
        calls.append(name)
        return SimpleNamespace(main=lambda: calls.append('upstream_loop'))
      cp = honda_bosch_stock_acc() if cp is None else cp
      result = run_selected(params, lambda: 'starpilot', importer=importer, car_params=lambda: cp)
      return result, calls, Path(params.get_param_path(KEY)).read_bytes() if saved is not None else None

  def test_icbm_on_with_saved_off_runs_starpilot_and_leaves_param(self):
    result, calls, saved = self.run_with(True, b'0')
    self.assertEqual((result, calls, saved), ('starpilot', [], b'0'))

  def test_icbm_off_with_saved_off_runs_upstream(self):
    _, calls, saved = self.run_with(False, b'0')
    self.assertEqual((calls, saved), (['openpilot.starpilot.longitudinal.upstream.plannerd', 'upstream_loop'], b'0'))

  def test_icbm_off_with_saved_on_runs_starpilot(self):
    result, calls, _ = self.run_with(False, b'1')
    self.assertEqual((result, calls), ('starpilot', []))

  def test_icbm_requested_on_ineligible_car_keeps_saved_off(self):
    cp = honda_bosch_stock_acc()
    cp.openpilotLongitudinalControl = True  # alpha long: ICBM does not apply
    _, calls, _ = self.run_with(True, b'0', cp)
    self.assertEqual(calls[-1], 'upstream_loop')

  def test_car_params_not_read_unless_icbm_requested_or_saved_on(self):
    def loader():
      raise AssertionError('CarParams read')
    with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as root2:
      Path(IcbmParams(root, False).get_param_path(KEY)).write_bytes(b'0')
      run_selected(IcbmParams(root2, False), lambda: None, importer=lambda _: self.fail('upstream'), car_params=loader)  # saved default On, ICBM off

  def test_card_stock_planner_follows_effective_planner(self):
    from openpilot.starpilot.car.card_hooks import init_late
    for icbm, saved, stock in ((True, b'0', False), (False, b'0', True), (False, b'1', False), (True, b'1', False)):
      with tempfile.TemporaryDirectory() as root:
        params = IcbmParams(root, icbm)
        Path(params.get_param_path(KEY)).write_bytes(saved)
        card = SimpleNamespace(params=params, CP=honda_bosch_stock_acc(), icbm_requested=icbm)
        init_late(card)
        self.assertEqual(card.stock_planner, stock, (icbm, saved))

  def test_card_and_planner_switch_share_one_predicate(self):
    from openpilot.starpilot.car.card_hooks import init_late
    from openpilot.starpilot.car.honda.icbm_planner import icbm_planner_active
    for flag in (None, 'passive', 'dashcamOnly', 'notCar'):
      with tempfile.TemporaryDirectory() as root:
        params = IcbmParams(root, True)
        Path(params.get_param_path(KEY)).write_bytes(b'0')
        cp = honda_bosch_stock_acc()
        if flag:
          setattr(cp, flag, True)
        card = SimpleNamespace(params=params, CP=cp, icbm_requested=True)
        init_late(card)
        self.assertEqual(card.icbm_on, icbm_planner_active(cp, params), flag)
        self.assertEqual(card.icbm_on, flag is None, flag)
        self.assertEqual(card.stock_planner, flag is not None, flag)  # passive-type car: ICBM off, saved Off applies


class TestPlannerSelection(unittest.TestCase):
  def setUp(self):
    temporary = tempfile.TemporaryDirectory()
    self.addCleanup(temporary.cleanup)
    self.params = Params(temporary.name)
    self.path = Path(self.params.get_param_path(KEY))

  def test_default_on_exact_off_and_invalid_sources(self):
    self.assertEqual((read_selection(self.params).starpilot, read_selection(self.params).valid), (True, True))
    for raw, starpilot, valid in ((b'0', False, True), (b'1', True, True), (b'0\n', True, False),
                                 (b'', True, False), (b'garbage', True, False), (b'0' * 9, True, False)):
      self.path.write_bytes(raw)
      value = read_selection(self.params)
      self.assertEqual((value.starpilot, value.valid), (starpilot, valid))
    self.path.unlink()
    self.path.symlink_to(self.params.root / 'missing')
    self.assertTrue(read_selection(self.params).starpilot)
    self.assertFalse(read_selection(self.params).valid)

  def test_off_calls_only_separate_upstream_entrypoint(self):
    self.path.write_bytes(b'0')
    calls = []
    def importer(name):
      calls.append(name)
      return SimpleNamespace(main=lambda: calls.append('upstream_loop'))
    run_selected(self.params, lambda: self.fail('StarPilot host executed while Off'), importer=importer)
    self.assertEqual(calls, ['openpilot.starpilot.longitudinal.upstream.plannerd', 'upstream_loop'])

  def test_on_never_imports_upstream_and_latches_during_loop(self):
    def starpilot():
      self.assertTrue(save_selection(self.params, 'Off', None, authorized=lambda: True))
      # Existing selected process is not swapped by a preference write.
      return 'same_starpilot_session'
    self.assertEqual(run_selected(self.params, starpilot, importer=lambda _: self.fail('Upstream imported while On')),
                     'same_starpilot_session')
    self.assertFalse(read_selection(self.params).starpilot)

  def test_persistent_selection_cas_and_authority(self):
    self.assertFalse(save_selection(self.params, 'Off', None, authorized=lambda: False))
    self.assertFalse(self.path.exists())
    self.assertTrue(save_selection(self.params, 'Off', None, authorized=lambda: True))
    self.assertEqual(self.path.read_bytes(), b'0')
    self.assertFalse(save_selection(self.params, 'On', None, authorized=lambda: True))
    self.assertFalse(save_selection(self.params, 'invalid', b'0', authorized=lambda: True))
    self.assertTrue(save_selection(self.params, 'On', b'0', authorized=lambda: True))
    self.assertTrue(read_selection(self.params).starpilot)

  def test_authority_loss_during_commit_preserves_source(self):
    self.path.write_bytes(b'1')
    calls = 0
    def authorized():
      nonlocal calls
      calls += 1
      return calls < 3
    self.assertFalse(save_selection(self.params, 'Off', b'1', authorized=authorized))
    self.assertEqual(self.path.read_bytes(), b'1')

  def test_pinned_upstream_files_and_isolated_mpc_imports(self):
    upstream = Path(__file__).parents[1] / 'upstream'
    manifest = json.loads((upstream / 'provenance.json').read_bytes())
    self.assertEqual(manifest['upstream_commit'], '521db4c825d37eb5f29acf955daa88da003e4433')
    for filename, entry in manifest['files'].items():
      self.assertEqual(hashlib.sha256((upstream / filename).read_bytes()).hexdigest(), entry['adapted_sha256'])
    planner = ast.parse((upstream / 'planner.py').read_text())
    imports = [node.module for node in planner.body if isinstance(node, ast.ImportFrom)]
    self.assertIn('openpilot.starpilot.longitudinal.upstream.mpc', imports)
    self.assertNotIn('openpilot.selfdrive.controls.lib.longitudinal_mpc_lib.long_mpc', imports)
    self.assertEqual({value for value in imports if value and value.startswith('openpilot.starpilot.')}, {
      'openpilot.starpilot.longitudinal.upstream.mpc', 'openpilot.starpilot.longitudinal.cruise_ceiling',
      'openpilot.starpilot.longitudinal.set_speed_assist.controller', 'openpilot.starpilot.longitudinal.set_speed_assist.hook',
      'openpilot.starpilot.longitudinal.upstream',  # force_stop_port (alpha, flag file)
      'openpilot.starpilot.longitudinal.lead_takeoff_op',  # Faster Lead Takeoff port
      'openpilot.starpilot.longitudinal.lane_change_gap',  # Close lane-change gap port
      'openpilot.starpilot.longitudinal.lead_approach',  # Approaching lead buffer port
      'openpilot.starpilot.longitudinal.downhill_coast',  # Coast Downhills
      'openpilot.starpilot.longitudinal.follow_gate',  # Follow Distance From Planner
      'openpilot.starpilot.longitudinal.honda_coast',  # Coast to Set Speed, Coast Behind Far Cars
    })


if __name__ == '__main__':
  unittest.main()
