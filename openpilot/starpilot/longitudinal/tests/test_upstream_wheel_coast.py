"""Steering-wheel-button coast on the OP ("upstream") planner: the port, its wiring in plannerd, and the plan it feeds."""
import unittest
from collections import deque
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from opendbc.car.honda.interface import CarInterface
from opendbc.car.honda.values import CAR
from openpilot.cereal import messaging
from openpilot.starpilot.controllers.coast import CoastOwner, CoastPlan
from openpilot.starpilot.longitudinal.tests.test_cruise_ceiling import V_EGO, messages
from openpilot.starpilot.longitudinal.tests import test_upstream_slc
from openpilot.starpilot.longitudinal.upstream import wheel_coast_port
from openpilot.starpilot.longitudinal.upstream.planner import LongitudinalPlanner as UpstreamPlanner

SET_SPEED = 100.0 / 3.6


class FakeRuntime:
  """Stands in for CoastRuntime: events toggle a real CoastOwner, sample is the real owner's plan (admission is shared code)."""
  def __init__(self):
    self.owner = CoastOwner()
    self.traffic_toggles = 3
    self.received = []

  def receive(self, event, params, cp, sm, *, now_ns):
    self.received.append(now_ns)
    return self.owner.toggle(2, long_active=True)

  def sample(self, params, cp, sm, *, now_ns, target_mps, lead_relevant, stop_context):
    return self.owner.sample(admitted=True, active=True, gas=False, brake=False, speed_mps=float(sm['carState'].vEgo),
                             target_mps=target_mps, delta_mps=2.0, pitch=0.0, lead_relevant=lead_relevant, stop_context=stop_context)


class PlanRuntime:
  def __init__(self, plan):
    self.plan = plan

  def sample(self, *args, **kwargs):
    return self.plan


def wheel_event(*, car_state_ns=1, car_control_ns=1, valid_until=100):
  event = messaging.new_message('slcCruiseEvent', valid=True)
  event.slcCruiseEvent.kind = 'wheelAction'
  wire = event.slcCruiseEvent.wheelAction
  wire.sourceCarStateMonoTime, wire.sourceCarControlMonoTime, wire.validUntilMonoTime = car_state_ns, car_control_ns, valid_until
  return event


class TestPlannerUsesThePlan(unittest.TestCase):
  def setUp(self):
    self.cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)

  def run_planner(self, wheel_coast, frames=5):
    planner = UpstreamPlanner(self.cp, init_v=V_EGO)
    sm, _ = messages()
    for _ in range(frames):
      planner.update(sm, wheel_coast=wheel_coast)
    return planner

  def test_without_the_port_the_planner_is_unchanged(self):
    default, explicit = UpstreamPlanner(self.cp, init_v=V_EGO), UpstreamPlanner(self.cp, init_v=V_EGO)
    for _ in range(10):
      left, _ = messages()
      right, _ = messages()
      default.update(left)
      explicit.update(right, wheel_coast=None)
      self.assertEqual((default.output_a_target, default.a_cruise), (explicit.output_a_target, explicit.a_cruise))

  def test_an_idle_plan_changes_nothing(self):
    idle = self.run_planner((PlanRuntime(CoastPlan()), None))
    self.assertEqual((idle.output_a_target, idle.a_cruise), (self.run_planner(None).output_a_target, self.run_planner(None).a_cruise))

  def test_force_coast_zeroes_the_cruise_target_and_floors_braking(self):
    planner = self.run_planner((PlanRuntime(CoastPlan(force_decel=True, brake_floor=-0.6)), None))
    self.assertEqual(planner.planner_cruise_speed, 0.0)
    self.assertLess(planner.a_cruise, 0.)
    self.assertGreaterEqual(planner.a_cruise, -0.6)

  def test_pulse_glide_ceiling_lowers_the_target_and_glides_at_the_gentle_floor(self):
    ceiling = V_EGO - 2.0
    planner = self.run_planner((PlanRuntime(CoastPlan(speed_ceiling_mps=ceiling, brake_floor=-0.03, pulse_coasting=True)), None), frames=30)
    self.assertAlmostEqual(planner.planner_cruise_speed, ceiling, places=4)
    self.assertGreaterEqual(planner.a_cruise, -0.03 - 1e-6)  # never harder than the glide floor
    self.assertLess(planner.a_cruise, 0.)

  def test_a_ceiling_above_the_set_speed_does_not_raise_it(self):
    planner = self.run_planner((PlanRuntime(CoastPlan(speed_ceiling_mps=40.0)), None))
    self.assertAlmostEqual(planner.planner_cruise_speed, SET_SPEED, places=4)

  def test_lead_and_stop_context_reach_the_owner(self):
    seen = {}

    class Spy:
      def sample(self, params, cp, sm, **kwargs):
        seen.update(kwargs)
        return CoastPlan()
    planner = UpstreamPlanner(self.cp, init_v=V_EGO)
    sm, _ = messages(lead=True)
    planner.update(sm, wheel_coast=(Spy(), None))
    self.assertTrue(seen['lead_relevant'])  # a lead 36 m ahead, slower than the car
    self.assertFalse(seen['stop_context'])
    self.assertAlmostEqual(seen['target_mps'], SET_SPEED, places=4)


class TestWheelCoastPort(unittest.TestCase):
  def make(self, runtime=None):
    with patch.object(messaging, 'sub_sock', side_effect=lambda name, **kw: name):
      port = wheel_coast_port.WheelCoastPort('params', 'cp')
    if runtime is not None:
      port.runtime = runtime
    return port

  def feed(self, events):
    queue = deque(events)
    return patch.object(messaging, 'recv_one_or_none', side_effect=lambda sock, *a: queue.popleft() if queue else None)

  def sm(self, car_state_ns=5, car_control_ns=5):
    return SimpleNamespace(logMonoTime={'carState': car_state_ns, 'carControl': car_control_ns})

  def test_create_is_none_without_openpilot_long_or_on_icbm_or_an_ineligible_car(self):
    cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)
    with patch.object(messaging, 'sub_sock', return_value=None):
      self.assertIsNone(wheel_coast_port.create('p', cp, icbm=True))
      self.assertIsInstance(wheel_coast_port.create('p', SimpleNamespace(openpilotLongitudinalControl=True, notCar=False, passive=False,
                                                                       dashcamOnly=False, carFingerprint='X'), icbm=False),
                            wheel_coast_port.WheelCoastPort)
      self.assertIsNone(wheel_coast_port.create('p', SimpleNamespace(openpilotLongitudinalControl=False, notCar=False, passive=False,
                                                                     dashcamOnly=False, carFingerprint='X')))
      self.assertIsNone(wheel_coast_port.create('p', SimpleNamespace(openpilotLongitudinalControl=True, notCar=False, passive=True,
                                                                     dashcamOnly=False, carFingerprint='X')))

  def test_services_are_the_drive_id_source(self):
    self.assertEqual(self.make().services(), ['deviceState'])

  def test_a_wheel_action_reaches_the_runtime_and_other_kinds_do_not(self):
    runtime = FakeRuntime()
    port = self.make(runtime)
    other = messaging.new_message('slcCruiseEvent', valid=True)
    other.slcCruiseEvent.kind = 'conditionalMode'
    with self.feed([wheel_event(), other]):
      result = port.sample(self.sm(), 50, 7)
    self.assertEqual(runtime.received, [50])
    self.assertEqual(result, (runtime, 'params'))
    self.assertEqual(runtime.traffic_toggles, 0)  # Traffic is not hosted

  def test_an_invalid_wheel_action_is_ignored(self):
    runtime = FakeRuntime()
    port = self.make(runtime)
    event = wheel_event()
    event.valid = False
    with self.feed([event]):
      port.sample(self.sm(), 50, 7)
    self.assertEqual(runtime.received, [])

  def test_a_press_naming_a_newer_car_state_waits_and_then_arrives_or_expires(self):
    runtime = FakeRuntime()
    port = self.make(runtime)
    with self.feed([wheel_event(car_state_ns=9, valid_until=100)]):
      port.sample(self.sm(car_state_ns=5), 50, 7)
    self.assertEqual(runtime.received, [])
    with self.feed([]):
      port.sample(self.sm(car_state_ns=9), 60, 7)
    self.assertEqual(runtime.received, [60])
    port.pending.append(wheel_event(car_state_ns=99, valid_until=70))
    with self.feed([]):
      port.sample(self.sm(car_state_ns=9), 80, 7)  # past validUntil: handed on to be rejected by the consumer
    self.assertEqual(runtime.received, [60, 80])

  def test_a_drive_change_drops_queued_presses(self):
    runtime = FakeRuntime()
    port = self.make(runtime)
    with self.feed([wheel_event(car_state_ns=9, valid_until=10**9)]):
      port.sample(self.sm(car_state_ns=5), 50, 7)
    with self.feed([]):
      port.sample(self.sm(car_state_ns=9), 60, 8)
    self.assertEqual(runtime.received, [])

  def test_a_force_coast_press_makes_the_planner_coast(self):
    runtime = FakeRuntime()
    port = self.make(runtime)
    cp = CarInterface.get_non_essential_params(CAR.HONDA_CIVIC)
    planner = UpstreamPlanner(cp, init_v=V_EGO)
    sm, _ = messages()
    with self.feed([]):
      idle = port.sample(self.sm(), 50, 7)
    planner.update(sm, wheel_coast=idle)
    self.assertAlmostEqual(planner.planner_cruise_speed, SET_SPEED, places=4)
    with self.feed([wheel_event()]):
      wheel_coast = port.sample(self.sm(), 60, 7)
    for _ in range(5):
      planner.update(sm, wheel_coast=wheel_coast)
    self.assertTrue(runtime.owner.force_coast)
    self.assertEqual(planner.planner_cruise_speed, 0.0)
    self.assertLess(planner.a_cruise, 0.)


class TestPlannerdWheelWiring(unittest.TestCase):
  run_main = test_upstream_slc.TestPlannerdWiring.run_main  # the same mocked plannerd loop

  def test_port_off_passes_no_wheel_coast(self):
    calls, _ = self.run_main(None)
    self.assertEqual([c[2] for c in calls if c[0] == 'update'], [None, None])
    self.assertEqual(next(c[1] for c in calls if c[0] == 'subscribe').count('deviceState'), 1)  # the takeoff port already needs it

  def test_port_on_subscribes_device_state_once_and_feeds_the_runtime_to_the_planner(self):
    wheel = MagicMock()
    wheel.sample.return_value = ('runtime', 'params')
    calls, _ = self.run_main(None, wheel=wheel)
    self.assertEqual([c[2] for c in calls if c[0] == 'update'], [('runtime', 'params')] * 2)
    self.assertEqual(next(c[1] for c in calls if c[0] == 'subscribe').count('deviceState'), 1)
    self.assertEqual(wheel.sample.call_count, 2)
    self.assertNotIn(('publish', ['longitudinalPlan', 'driverAssistance', 'slcState']), calls)  # the wheel port publishes nothing


if __name__ == '__main__':
  unittest.main()
