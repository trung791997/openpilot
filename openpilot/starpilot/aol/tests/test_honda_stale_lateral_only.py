"""Honda LAT-only with stock ACC off: one late frame is not a controls mismatch (real FW/parser/Card/Controls/native).

chooey's CR-V, route 0000005e--8e1710e613: cruiseDisabled is a USER_DISABLE event on every frame of this mode, and
pedalPressed on every frame the brake is held. Both stale-source graces refused any USER_DISABLE, so a single late
carState (segment 89, gas held) or a single late SelfdriveD step (segment 80, brake held) became TAKE CONTROL
IMMEDIATELY and Card cleared the AOL latch.

Route 0000006a--f4e5868a42 segment 193: the driver pressed cancel while SelfdriveD took 37 ms for one step. The cancel
was a new USER_DISABLE, so the source grace refused it and the stale source became controlsMismatch, although a
cancel leaves lateral on the AOL latch.
"""
from types import SimpleNamespace
from typing import Any
from unittest.mock import patch

from opendbc.car.honda.values import CAR
from openpilot.selfdrive.selfdrived.events import EventName
from openpilot.selfdrive.selfdrived.selfdrived import SelfdriveD
from openpilot.starpilot.aol.tests import test_honda_recovery_lifecycle as lifecycle


class TestHondaStaleLateralOnly(lifecycle.TestHondaCurrentCaller):
  def crv(self, **kwargs):
    self.run_current_caller(candidate=CAR.HONDA_CRV_5G, word=1, cancel=True, **kwargs)

  # carState 40 ms late, 100 ms / 200 ms / 30 ms after the LAT-only owner was established.
  def test_late_car_state_cruise_off(self):
    self.crv(stale_grace_tick=60)

  def test_late_car_state_cruise_off_old_baseline(self):
    self.crv(stale_grace_tick=70)

  def test_late_car_state_after_recovery(self):
    self.crv(stale_grace_tick=135)

  def test_late_car_state_gas_held(self):   # segment 89
    self.crv(held_pedal='gas', stale_grace_tick=70)

  def test_late_car_state_brake_held(self):
    self.crv(held_pedal='brake', stale_grace_tick=70)

  # Past 100 ms the pause is still announced, pedal or not.
  def test_long_stale_car_state_gas_held_still_alerts(self):
    self.crv(held_pedal='gas', stale_grace_tick=62, stale_len=12)

  def test_long_stale_car_state_brake_held_still_alerts(self):
    self.crv(held_pedal='brake', stale_grace_tick=62, stale_len=12)

  # SelfdriveD alone 40 ms late with a fresh carState waiting.
  def test_late_selfdrived_cruise_off(self):
    self.crv(sd_stall_tick=70)

  def test_late_selfdrived_brake_held(self):   # segment 80
    self.crv(held_pedal='brake', sd_stall_tick=70)

  def test_late_selfdrived_gas_held(self):
    self.crv(held_pedal='gas', sd_stall_tick=70)

  def test_late_selfdrived_cruise_engaged(self):
    self.crv(sd_stall_tick=40)

  # The pedal held through the whole LAT-only stretch, no late frame: unchanged.
  def test_gas_held_no_late_frame(self):
    self.crv(held_pedal='gas')

  def test_brake_held_no_late_frame(self):
    self.crv(held_pedal='brake')

  # Cancel inside the late SelfdriveD step: the cruise-off it causes arrives as a new edge.
  def test_late_selfdrived_cancel_press(self):   # route 0000006a segment 193
    for tick in (46, 47, 48, 49):
      with self.subTest(stall_tick=tick):
        self.crv(sd_stall_tick=tick)


  # openpilot longitudinal (no stock ACC role): brake held, SelfdriveD 40 ms late, carState fresh.
  def test_late_selfdrived_brake_held_openpilot_longitudinal(self):   # route 000001d8 segment 0
    self.run_current_caller(candidate=CAR.HONDA_CIVIC_2022, word=10, alpha=True, hybrid=True, cancel=True,
                            held_pedal='brake', sd_stall_tick=70)

  # The brake first goes down (tick 56) inside the late step: a new press, so the alert stays.
  def test_late_selfdrived_new_brake_press_openpilot_longitudinal_still_alerts(self):
    with self.assertRaisesRegex(AssertionError, "'critical' != 'none'"):
      self.run_current_caller(candidate=CAR.HONDA_CIVIC_2022, word=10, alpha=True, hybrid=True, cancel=True,
                              held_pedal='brake', sd_stall_tick=54)


def standing_users(*events, brand='honda', cruise=False, was_enabled=False, active=False, previous=None, **flags):
  users = [SimpleNamespace(name=name, userDisable=True, softDisable=flags.get('soft', False),
                           immediateDisable=flags.get('immediate', False)) for name in events]
  owner: Any = SimpleNamespace(CP=SimpleNamespace(brand=brand), active=active, events_prev=flags.get('prev', []),
                          events=SimpleNamespace(to_msg=lambda: users),
                          CS_prev=SimpleNamespace(cruiseState=SimpleNamespace(enabled=cruise),
                                                  brakePressed=False, regenBraking=False))
  previous = previous or SimpleNamespace(longitudinal_active=False, desired_longitudinal=False, lateral_active=True,
                                         desired_lateral=True, native_acknowledged=True)
  cs: Any = SimpleNamespace(cruiseState=SimpleNamespace(enabled=cruise), brakePressed=False, regenBraking=False)
  with patch('openpilot.starpilot.aol.transport_pause.stock_lateral_user_event', return_value=EventName.cruiseDisabled):
    return SelfdriveD.standing_lateral_only_users(owner, cs, previous, was_enabled)


class TestStandingLateralOnlyUsers:
  def test_cancel_with_cruise_still_on(self):   # segment 193: ACC still reports enabled and OP is engaged
    assert standing_users(EventName.buttonCancel, cruise=True, was_enabled=True)

  def test_cancel_and_the_cruise_off_it_causes(self):
    assert standing_users(EventName.buttonCancel, EventName.cruiseDisabled)

  def test_cruise_off_edge(self):
    assert standing_users(EventName.cruiseDisabled)

  def test_cancel_needs_an_established_lateral_owner(self):
    previous = SimpleNamespace(longitudinal_active=False, desired_longitudinal=False, lateral_active=False,
                               desired_lateral=False, native_acknowledged=False)
    assert not standing_users(EventName.buttonCancel, previous=previous)

  def test_cancel_with_openpilot_longitudinal_still_alerts(self):
    previous = SimpleNamespace(longitudinal_active=True, desired_longitudinal=True, lateral_active=True,
                               desired_lateral=True, native_acknowledged=True)
    assert not standing_users(EventName.buttonCancel, previous=previous)

  def test_cancel_with_another_user_event_still_alerts(self):
    assert not standing_users(EventName.buttonCancel, EventName.doorOpen)

  def test_soft_or_immediate_cancel_still_alerts(self):
    assert not standing_users(EventName.buttonCancel, soft=True)
    assert not standing_users(EventName.buttonCancel, immediate=True)

  def test_other_brands_unchanged(self):
    assert not standing_users(EventName.buttonCancel, brand='toyota')

  def test_cruise_off_edge_with_cruise_on_is_not_standing(self):
    assert not standing_users(EventName.cruiseDisabled, cruise=True)

  def test_pedal_edge_still_blocks(self):
    assert not standing_users(EventName.pedalPressed)


def held_brake_users(*events, overrun_ns=3_200_000, prev=(EventName.pedalPressed,), brake=(True, True), gas=False, cruise=False,
                     brand='honda', pcm=False, op_long=True, enabled=False, soft=False, **axis):
  """Defaults are route 000001d8 segment 0: AOL steering, brake held 1.6 s, the lease 3.2 ms over."""
  rows = [SimpleNamespace(name=name, userDisable=True, softDisable=soft, immediateDisable=False) for name in events or (EventName.pedalPressed,)]
  owner: Any = SimpleNamespace(CP=SimpleNamespace(brand=brand, pcmCruise=pcm, openpilotLongitudinalControl=op_long),
                               enabled=enabled, active=enabled, events_prev=list(prev), events=SimpleNamespace(to_msg=lambda: rows),
                               CS_prev=SimpleNamespace(brakePressed=brake[0]))
  cs: Any = SimpleNamespace(brakePressed=brake[1], gasPressed=gas, cruiseState=SimpleNamespace(enabled=cruise))
  previous = SimpleNamespace(**({'lateral_active': True, 'longitudinal_active': False, 'desired_longitudinal': False} | axis))
  return SelfdriveD.held_brake_lateral_only(owner, cs, previous, overrun_ns)


class TestHeldBrakeOpenpilotLongitudinal:
  def test_held_brake_a_few_ms_late(self):
    assert held_brake_users()
    assert held_brake_users(overrun_ns=15_000_000)

  def test_past_the_tolerance_still_alerts(self):
    assert not held_brake_users(overrun_ns=15_000_001)

  def test_a_new_brake_press_still_alerts(self):
    assert not held_brake_users(prev=())
    assert not held_brake_users(brake=(False, True))
    assert not held_brake_users(brake=(True, False))

  def test_any_other_driver_request_still_alerts(self):
    assert not held_brake_users(EventName.pedalPressed, EventName.buttonCancel)
    assert not held_brake_users(EventName.pedalPressed, EventName.steerDisengage, prev=(EventName.pedalPressed, EventName.steerDisengage))
    assert not held_brake_users(gas=True)
    assert not held_brake_users(soft=True)

  def test_engaged_or_longitudinal_still_alerts(self):
    assert not held_brake_users(enabled=True)
    assert not held_brake_users(cruise=True)
    assert not held_brake_users(longitudinal_active=True)
    assert not held_brake_users(desired_longitudinal=True)
    assert not held_brake_users(lateral_active=False)

  def test_other_cars_are_unchanged(self):
    assert not held_brake_users(brand='toyota')
    assert not held_brake_users(pcm=True)
    assert not held_brake_users(op_long=False)
