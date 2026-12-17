"""Speed Limit Controller on the OP ("upstream") planner: the port, its wiring in plannerd, and the ceiling it feeds."""
import os
import tempfile
import unittest
from collections import defaultdict, deque
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR
from openpilot.cereal import messaging
from openpilot.common.params import Params
from openpilot.selfdrive.controls.lib.longitudinal_planner import LongitudinalPlanner as StarPilotPlanner
from openpilot.starpilot.longitudinal.cruise_ceiling import CruiseCeiling
from openpilot.starpilot.longitudinal.tests.test_cruise_ceiling import ACTIVE, V_EGO, messages
from openpilot.starpilot.longitudinal.upstream import plannerd, slc_port
from openpilot.starpilot.longitudinal.upstream.planner import LongitudinalPlanner as UpstreamPlanner
from openpilot.starpilot.speed_limits.planner_host import SavedSlcLifecycle

LIMIT_PLUS_OFFSET = 60.0 / 3.6  # a 60 km/h limit; the driver's set speed in messages() is 100 km/h


def cruise_event(kind, *, valid=True):
  event = messaging.new_message('slcCruiseEvent', valid=valid)
  event.slcCruiseEvent.kind = kind
  return event


def action(kind):
  event = messaging.new_message('slcAction', valid=True)
  event.slcAction.kind = kind
  return event


class FakeLifecycle:
  def __init__(self, params, cp, environment, icbm=False):
    self.icbm = icbm
    self.refreshes, self.steps = [], []
    self.output = None

  def source_services(self):
    return ['slcDashboardObservation', 'slcVisionObservation', 'mapdOut']

  def refresh(self, now_ns, *, pending_actions=None, pending_cruise=None):
    self.refreshes.append((now_ns, pending_actions, pending_cruise))

  def step(self, sm, now_ns, pending_actions, pending_cruise, *, drive_changed, wheel_override_blocked=False):
    self.steps.append((now_ns, list(pending_actions), list(pending_cruise), drive_changed, wheel_override_blocked))
    return self.output


class TestSlcCeilingReachesUpstreamPlanner(unittest.TestCase):
  """The OP planner's use of the ceiling is the StarPilot planner's: select_cruise_ceiling, then v_cruise."""

  def setUp(self):
    self.cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)

  def run_planner(self, implementation, ceiling):
    planner = implementation(self.cp, init_v=V_EGO)
    sm, _ = messages()
    for _ in range(5):
      planner.update(sm, cruise_ceiling=ceiling)
    return planner

  def test_limit_below_set_speed_becomes_the_cruise_target(self):
    planner = self.run_planner(UpstreamPlanner, CruiseCeiling(LIMIT_PLUS_OFFSET, ACTIVE))
    self.assertAlmostEqual(planner.planner_cruise_speed, LIMIT_PLUS_OFFSET, places=4)
    self.assertLess(planner.a_cruise, 0.)  # 20 m/s toward a 16.7 m/s limit

  def test_no_limit_or_limit_above_set_speed_leaves_the_driver_speed(self):
    set_speed = 100.0 / 3.6
    for ceiling in (None, CruiseCeiling(40.0, ACTIVE)):
      with self.subTest(ceiling=ceiling):
        planner = self.run_planner(UpstreamPlanner, ceiling)
        self.assertAlmostEqual(planner.planner_cruise_speed, set_speed, places=4)

  def test_without_a_ceiling_the_upstream_planner_is_unchanged(self):
    default, explicit = UpstreamPlanner(self.cp, init_v=V_EGO), UpstreamPlanner(self.cp, init_v=V_EGO)
    for _ in range(10):
      left, _ = messages()
      right, _ = messages()
      default.update(left)
      explicit.update(right, cruise_ceiling=None)
      self.assertEqual((default.output_a_target, default.a_cruise), (explicit.output_a_target, explicit.a_cruise))

  def test_both_planners_qualify_the_same_ceiling_the_same_way(self):
    for ceiling, status in ((CruiseCeiling(LIMIT_PLUS_OFFSET, ACTIVE), 'applied'), (CruiseCeiling(40.0, ACTIVE), 'above_driver'),
                            (None, 'absent')):
      with self.subTest(status=status):
        starpilot = self.run_planner(StarPilotPlanner, ceiling)
        self.assertEqual(starpilot.last_cruise_ceiling_status, status)
        expected = LIMIT_PLUS_OFFSET if status == 'applied' else 100.0 / 3.6
        self.assertAlmostEqual(self.run_planner(UpstreamPlanner, ceiling).planner_cruise_speed, expected, places=4)


class TestSlcPort(unittest.TestCase):
  def make(self):
    with patch.object(slc_port, 'SavedSlcLifecycle', FakeLifecycle), patch.object(messaging, 'sub_sock', side_effect=lambda name, **kw: name):
      return slc_port.SlcPort(MagicMock(), SimpleNamespace(), {})

  def feed(self, **queues):
    """recv_one_or_none answers from per-service queues (the port's sockets are the service names here)."""
    def recv(sock, *args):
      return queues[sock].popleft() if queues.get(sock) else None
    return patch.object(messaging, 'recv_one_or_none', side_effect=recv)

  def test_create_is_none_without_slc_transport(self):
    cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)
    with patch.object(slc_port, 'slc_transport_capable', return_value=False), patch.object(slc_port, 'SlcPort') as port:
      self.assertIsNone(slc_port.create(MagicMock(), cp, {}))
      port.assert_not_called()
    with patch.object(slc_port, 'slc_transport_capable', return_value=True), patch.object(slc_port, 'SlcPort') as port:
      self.assertIs(slc_port.create(MagicMock(), cp, {}, icbm=True), port.return_value)
      self.assertTrue(port.call_args.kwargs['icbm'])

  def test_services_are_the_lifecycle_sources_plus_drive_id_and_navigation(self):
    port = self.make()
    self.assertEqual(port.services(), ['slcDashboardObservation', 'slcVisionObservation', 'mapdOut', 'deviceState', 'starpilotNavigation'])

  def test_saved_settings_off_gives_no_ceiling_and_no_status(self):
    port = self.make()
    with self.feed():
      self.assertEqual(port.sample(MagicMock(), 100, 1), (None, None))
    self.assertEqual(port.lifecycle.steps[0][4], False)  # no StarPilot-only owner can block a wheel override here

  def test_ceiling_and_status_come_from_the_lifecycle_step(self):
    port = self.make()
    ceiling, message = CruiseCeiling(LIMIT_PLUS_OFFSET, ACTIVE), object()
    port.lifecycle.output = SimpleNamespace(result=SimpleNamespace(ceiling=ceiling), message=message)
    with self.feed():
      self.assertEqual(port.sample(MagicMock(), 100, 1), (ceiling, message))

  def test_events_are_routed_as_the_starpilot_plannerd_routes_them(self):
    port = self.make()
    wheel, accept = cruise_event('wheelAction'), cruise_event('confirmationAccept')
    switchback, conditional = cruise_event('switchbackMode'), cruise_event('conditionalMode')
    invalid = cruise_event('confirmationReject', valid=False)
    with self.feed(slcCruiseEvent=deque([wheel, switchback, conditional, invalid, accept]),
                   slcAction=deque([action('accept'), action('conditionalModeCycle'), action('adopt')])):
      port.sample(MagicMock(), 100, 1)
    _, pending_actions, pending_cruise, _, _ = port.lifecycle.steps[0]
    self.assertEqual([item.kind for item in pending_cruise], ['confirmationAccept'])
    self.assertEqual([item[1].kind for item in pending_actions], ['accept', 'adopt'])

  def test_drive_change_drops_queued_cruise_events_after_receiving(self):
    port = self.make()
    with self.feed():
      port.sample(MagicMock(), 100, 7)  # first drive id seen: not a change
      self.assertFalse(port.lifecycle.steps[-1][3])
      port.sample(MagicMock(), 200, 0)  # no id (deviceState missing): not a change
      self.assertFalse(port.lifecycle.steps[-1][3])
    with self.feed(slcCruiseEvent=deque([cruise_event('confirmationAccept')])):
      port.sample(MagicMock(), 300, 8)
    self.assertTrue(port.lifecycle.steps[-1][3])
    self.assertEqual(port.lifecycle.steps[-1][2], [])  # the event seen on the changing frame belongs to the old drive


class TestPlannerdWiring(unittest.TestCase):
  def run_main(self, slc, *, services=None, wheel=None):
    calls = []
    cp = SimpleNamespace(brand='honda', openpilotLongitudinalControl=True)

    class SM:
      def __init__(self):
        self.updated = {'modelV2': True}
        self.logMonoTime = defaultdict(int)
        self.valid = defaultdict(bool)
        self.alive = defaultdict(bool)
        self.frame = 0
        self.ticks = 0

      def update(self):
        self.ticks += 1
        if self.ticks > 2:
          raise InterruptedError('bounded end of mocked loop')

      def all_checks(self, *args):
        return True

      def __getitem__(self, name):
        return MagicMock()

    sm = SM()

    def planner(cp, *, developer_tuning, **kw):
      mock = MagicMock()
      mock.update.side_effect = lambda *a, **k: calls.append(('update', k.get('cruise_ceiling'), k.get('wheel_coast')))
      return mock

    fake_params = MagicMock()
    fake_params.get.return_value = b'CP'
    pub = MagicMock()
    with patch.dict(os.environ, {}, clear=True), patch.object(plannerd, 'config_realtime_process'), \
         patch.object(plannerd, 'Params', return_value=fake_params), \
         patch.object(plannerd.messaging, 'log_from_bytes', return_value=cp), \
         patch.object(plannerd, 'LongitudinalPlanner', side_effect=planner), \
         patch.object(plannerd, 'LaneDepartureWarning', return_value=SimpleNamespace(update=lambda *a: None, left=False, right=False)), \
         patch.object(plannerd, 'read_surplus', create=True, return_value=0.), \
         patch.object(plannerd.slc_port, 'create', return_value=slc), \
         patch.object(plannerd.wheel_coast_port, 'create', return_value=wheel), \
         patch.object(plannerd.messaging, 'PubMaster', side_effect=lambda s: calls.append(('publish', list(s))) or pub), \
         patch.object(plannerd.messaging, 'SubMaster', side_effect=lambda s, **kw: calls.append(('subscribe', list(s))) or sm):
      with self.assertRaises(InterruptedError):
        plannerd.main()
    return calls, pub

  def test_port_off_is_the_stock_loop(self):
    calls, pub = self.run_main(None)
    self.assertEqual([c for c in calls if c[0] == 'publish'], [('publish', ['longitudinalPlan', 'driverAssistance'])])
    self.assertEqual([c[1] for c in calls if c[0] == 'update'], [None, None])
    self.assertNotIn('slcState', [c.args[0] for c in pub.send.call_args_list])

  def test_port_on_subscribes_publishes_and_feeds_the_ceiling_to_the_planner(self):
    ceiling = CruiseCeiling(LIMIT_PLUS_OFFSET, ACTIVE)
    slc = MagicMock()
    slc.services.return_value = ['slcDashboardObservation', 'deviceState', 'starpilotNavigation']
    status = object()
    slc.sample.return_value = (ceiling, status)
    calls, pub = self.run_main(slc)
    self.assertIn(('publish', ['longitudinalPlan', 'driverAssistance', 'slcState']), calls)
    subscribed = next(c[1] for c in calls if c[0] == 'subscribe')
    self.assertEqual(subscribed.count('deviceState'), 1)
    self.assertIn('slcDashboardObservation', subscribed)
    self.assertIn('starpilotNavigation', subscribed)
    self.assertEqual([c[1] for c in calls if c[0] == 'update'], [ceiling, ceiling])
    sent = [c.args for c in pub.send.call_args_list if c.args[0] == 'slcState']
    self.assertEqual(sent, [('slcState', status)] * 2)
    slc.refresh.assert_called()  # live loop: settings refreshed before each sm.update()

  def test_port_on_with_slc_off_in_saved_settings_publishes_no_slc_state(self):
    slc = MagicMock()
    slc.services.return_value = []
    slc.sample.return_value = (None, None)
    calls, pub = self.run_main(slc)
    self.assertEqual([c[1] for c in calls if c[0] == 'update'], [None, None])
    self.assertNotIn('slcState', [c.args[0] for c in pub.send.call_args_list])


class TestRealLifecycleSwitch(unittest.TestCase):
  """What the saved settings do to the real lifecycle the port hosts (no fake)."""

  def lifecycle(self, **saved):
    params = Params(self.enterContext(tempfile.TemporaryDirectory()))
    for key, value in saved.items():
      params.put_bool(key, value, block=True)
    cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC_BOSCH)
    lifecycle = SavedSlcLifecycle(params, cp, {})
    lifecycle.refresh(0)
    return lifecycle

  def test_default_on_a_capable_car_is_display_only_and_has_a_runtime(self):
    self.assertIsNotNone(self.lifecycle().runtime)  # so slcState is published, not silence

  def test_control_off_and_display_off_has_no_runtime_and_step_returns_none(self):
    lifecycle = self.lifecycle(SpeedLimitController=False, ShowSpeedLimits=False)
    self.assertIsNone(lifecycle.runtime)
    self.assertIsNone(lifecycle.step(MagicMock(), 100, deque(), deque(), drive_changed=False))


if __name__ == '__main__':
  unittest.main()
