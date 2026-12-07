"""Diagnostics-only Honda retention logging: names the failing clause and never changes a control result."""
from dataclasses import replace
from types import SimpleNamespace

import pytest

from opendbc.car import structs
from openpilot.cereal import messaging
from openpilot.starpilot.aol import honda_long_withdrawal, honda_retention_diag as diag
from openpilot.starpilot.aol.honda_long_withdrawal import brake_or_cancel_retained, long_withdrawal_lateral_current
from openpilot.starpilot.aol.tests.test_honda_brake_intent_health import NOW, Peers, fixture

SOURCE = NOW - 1000
GEAR = structs.CarState.GearShifter


def axis_of(sm, **over):
  a = sm['aolAxisState']
  fields = ('sessionId', 'faultReason', 'desiredLateral', 'lateralActive', 'nativeAcknowledged', 'desiredLongitudinal',
            'longitudinalActive', 'sourceCarStateMonoTime', 'observedMonoTime')
  return SimpleNamespace(**{k: getattr(a, k) for k in fields} | over)


def kwargs(**over):
  return dict(latched=True, source_ns=SOURCE, started=False, require_long_request=True) | over


def clause(feedback, sm, cp, cs, axis=None, now=NOW, native=None, **over):
  return diag.first_failing_clause(feedback, sm, cp, cs, axis or axis_of(sm), now, native=native, **kwargs(**over))


def events_sm(sm, *, immediate=False, seen=True):
  if immediate:
    event = messaging.new_message('onroadEvents', 1, valid=True, logMonoTime=NOW - 1000)
    event.onroadEvents[0].name = 'controlsMismatch'
    event.onroadEvents[0].immediateDisable = True
    sm = Peers([*(m for n, m in sm.messages.items() if n != 'onroadEvents'), event.as_reader()])
  if not seen:
    sm.seen = {**sm.seen, 'onroadEvents': False}
  return sm


def snapshot(feedback):
  return {k: repr(v) for k, v in vars(feedback).items()}


def capture(monkeypatch):
  events = []
  monkeypatch.setattr(diag, '_log_event', lambda **fields: events.append(fields))
  return events


def test_ok_matches_real_function_and_skips_native_without_one():
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  assert long_withdrawal_lateral_current(feedback, sm, cp, cs, sm['aolAxisState'], NOW, **kwargs()) == native
  assert clause(feedback, sm, cp, cs, native=native) == 'ok'
  assert clause(feedback, sm, cp, cs) .startswith('native_unchecked:')


NON_NATIVE = [
  ('not_latched', dict(latched=False), None, None),
  ('failed', None, lambda f, cs: setattr(f, 'failed', True), None),
  ('paused', None, lambda f, cs: setattr(f, 'paused', True), None),
  ('pending_event', None, lambda f, cs: setattr(f, 'pending_event', True), None),
  ('no_session', None, lambda f, cs: setattr(f, 'session', ''), None),
  ('session_mismatch', None, None, dict(sessionId='other')),
  ('no_healthy_feedback', None, lambda f, cs: setattr(f, 'healthy_feedback_ns', 0), None),
  ('feedback_stale', None, lambda f, cs: setattr(f, 'healthy_feedback_ns', NOW - 30_000_001), None),
  ('source_unset', dict(source_ns=0), None, None),
  ('source_future', dict(source_ns=NOW + 1), None, None),
  ('source_too_old', dict(source_ns=NOW - 200_000_001, started=True), None, None),
  ('source_unstarted_age', dict(source_ns=NOW - 30_000_001), None, None),
  ('acc_faulted', None, lambda f, cs: setattr(cs, 'accFaulted', True), None),
  ('seatbelt', None, lambda f, cs: setattr(cs, 'seatbeltUnlatched', True), None),
  ('gear', None, lambda f, cs: setattr(cs, 'gearShifter', GEAR.reverse), None),
  ('axis_fault', None, None, dict(faultReason='critical')),
  ('axis_not_desired_lat', None, None, dict(desiredLateral=False)),
  ('axis_not_lat_active', None, None, dict(lateralActive=False)),
  ('axis_unacked_long', None, None, dict(nativeAcknowledged=False, desiredLongitudinal=True)),
  ('axis_source_order', None, None, dict(sourceCarStateMonoTime=0)),
  ('axis_source_age', None, None, dict(sourceCarStateMonoTime=1)),
]


@pytest.mark.parametrize('name,kw,mutate_feedback_cs,axis_over', NON_NATIVE, ids=[c[0] for c in NON_NATIVE])
def test_first_failing_clause_names_each_non_native_clause(name, kw, mutate_feedback_cs, axis_over):
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  if mutate_feedback_cs:
    mutate_feedback_cs(feedback, cs)
  axis = axis_of(sm, **(axis_over or {}))
  assert clause(feedback, sm, cp, cs, axis, native=native, **(kw or {})) == name
  # The real function agrees that this frame is not retained.
  assert long_withdrawal_lateral_current(feedback, sm, cp, cs, axis, NOW, **kwargs(**(kw or {}))) is None


def test_not_qualified():
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  cp.alternativeExperience = 0
  assert clause(feedback, sm, cp, cs, native=native) == 'not_qualified'


@pytest.mark.parametrize('name', ['events_unavailable', 'events_age', 'events_disable'])
def test_event_clauses(name):
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  now = NOW
  if name == 'events_unavailable':
    sm = events_sm(sm, seen=False)
  elif name == 'events_disable':
    sm = events_sm(sm, immediate=True)
  else:
    now = NOW - 1_000_000 + 1_500_000_001
    feedback.healthy_feedback_ns = now - 1_000_000
  assert clause(feedback, sm, cp, cs, now=now, source_ns=now - 1000, native=native) == name
  assert long_withdrawal_lateral_current(feedback, sm, cp, cs, sm['aolAxisState'], now,
                                         **kwargs(source_ns=now - 1000)) is None


def test_native_clauses_use_only_the_native_passed_in():
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  assert clause(feedback, sm, cp, cs, native=replace(native, requestedLateral=False)) == 'native_no_req_lat'
  assert clause(feedback, sm, cp, cs, native=replace(native, lateralAllowed=False)) == 'native_lat_not_allowed'
  assert clause(feedback, sm, cp, cs, native=replace(native, requestedLongitudinal=False)) == 'native_no_req_long'
  assert clause(feedback, sm, cp, cs, native=replace(native, requestedLongitudinal=False),
                require_long_request=False) == 'ok'
  feedback.healthy_native_ns = native.observedMonoTime + 1
  assert clause(feedback, sm, cp, cs, native=native) == 'native_older_than_healthy'
  feedback.healthy_native_ns = native.observedMonoTime
  feedback.healthy_inventory = ('elsewhere', ())
  assert clause(feedback, sm, cp, cs, native=native) == 'inventory_mismatch'


def test_diag_error_when_inputs_are_broken():
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  assert diag.first_failing_clause(feedback, sm, cp, cs, None, NOW, **kwargs()) == 'diag_error'


def test_first_failing_clause_does_not_mutate_anything():
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  axis = axis_of(sm)
  before = (snapshot(feedback), repr(vars(axis)), repr(vars(sm)), repr(cs))
  for kw in (dict(), dict(latched=False), dict(source_ns=0)):
    for n in (None, native):
      clause(feedback, sm, cp, cs, axis, native=n, **kw)
  assert (snapshot(feedback), repr(vars(axis)), repr(vars(sm)), repr(cs)) == before


def test_emitter_rate_limits_to_one_per_second(monkeypatch):
  events = capture(monkeypatch)
  owner = SimpleNamespace()
  assert diag.emit(owner, 5_000_000_000, clause='a')
  assert not diag.emit(owner, 5_999_999_999, clause='b')
  assert diag.emit(owner, 6_000_000_000, clause='c')
  assert [e['clause'] for e in events] == ['a', 'c']
  assert events[1]['suppressed'] == 1 and events[1]['emitted'] == 2


def test_emitter_caps_events(monkeypatch):
  events = capture(monkeypatch)
  owner = SimpleNamespace()
  sent = sum(diag.emit(owner, 1_000_000_000 * (i + 1), clause='x') for i in range(200))
  assert sent == len(events) == diag.MAX_EVENTS == 64


def test_emitter_never_raises_and_disables_itself(monkeypatch):
  def boom(**fields):
    raise RuntimeError('log down')
  monkeypatch.setattr(diag, '_log_event', boom)
  owner = SimpleNamespace()
  assert diag.emit(owner, 1_000_000_000, clause='x') is False
  assert getattr(owner, diag.FEEDBACK_ATTR).disabled
  events = capture(monkeypatch)
  assert diag.emit(owner, 9_000_000_000, clause='x') is False and not events

  class Slotted:
    __slots__ = ()
  assert diag.emit(Slotted(), 1, clause='x') is False
  assert diag.emit(None, 'not-an-int', clause='x') is False


def test_retained_frame_names_the_failing_clause_and_only_on_a_trigger(monkeypatch):
  events = capture(monkeypatch)
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  feedback.failed = True
  axis = sm['aolAxisState']
  assert brake_or_cancel_retained(feedback, sm, cp, cs, axis, NOW, NOW, latched=True, signature=(1,),
                                  brake_source_ns=SOURCE, cancel_source_ns=0) is False
  assert len(events) == 1
  assert (events[0]['clause'], events[0]['brake'], events[0]['cancel_clause']) == ('retention', 'failed', 'failed')
  assert events[0]['brakePressed'] and not events[0]['cancelPressed'] and events[0]['failed']
  assert events[0]['brakeSourceAgeMs'] == 0.001 and events[0]['healthyFeedbackAgeMs'] == 10.0
  # An ordinary frame (no brake, no cancel, no native-first) is not a trigger.
  cs.brakePressed = False
  assert brake_or_cancel_retained(feedback, sm, cp, cs, axis, NOW, NOW + 2_000_000_000, latched=True, signature=(1,),
                                  brake_source_ns=0, cancel_source_ns=0) is False
  assert len(events) == 1


def test_native_first_is_reported(monkeypatch):
  events = capture(monkeypatch)
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False, brake=False)
  feedback.honda_native_first_ns = native.observedMonoTime
  feedback.paused = True
  assert brake_or_cancel_retained(feedback, sm, cp, cs, sm['aolAxisState'], NOW, NOW, latched=True, signature=(1,),
                                  brake_source_ns=0, cancel_source_ns=0) is False
  assert events[0]['nativeFirst'] is True and events[0]['brake'] == 'paused' and events[0]['paused']


def test_precondition_miss_reports_current_and_continuity_booleans(monkeypatch):
  events = capture(monkeypatch)
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  late = NOW + 30_000_001   # the axis stamp is now stale, so `current` is False
  assert feedback.observe(sm, cp, cs, late, latched=True, brake_source_ns=late - 1000, cancel_source_ns=0) is not None
  pre = [e for e in events if e['clause'] == 'precondition']
  assert len(pre) == 1 and 'axis_stale' in pre[0]['currentFailed'] and pre[0]['brakePressed']
  assert pre[0]['continuityFailed'] == ''
  # No brake/CANCEL trigger: nothing is emitted.
  events.clear()
  feedback2 = fixture(coherent=True, long_allowed=False, brake=False)[4]
  cs2 = fixture(coherent=True, long_allowed=False, brake=False)[1]
  feedback2.observe(sm, cp, cs2, late, latched=True, brake_source_ns=0, cancel_source_ns=0)
  assert not [e for e in events if e['clause'] == 'precondition']


def run_retention(*, mutate=None, now=NOW, cancel=False):
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False, cancel=cancel)
  if mutate:
    mutate(feedback, cs)
  axis = sm['aolAxisState']
  result = brake_or_cancel_retained(feedback, sm, cp, cs, axis, now, now, latched=True, signature=(1,),
                                    brake_source_ns=0 if cancel else SOURCE, cancel_source_ns=SOURCE if cancel else 0)
  state = {k: repr(v) for k, v in vars(feedback).items() if k not in (diag.WHY_ATTR, diag.FEEDBACK_ATTR)}
  return result, state


SCENARIOS = [None,
  lambda f, cs: setattr(f, 'failed', True),
  lambda f, cs: setattr(f, 'paused', True),
  lambda f, cs: setattr(cs, 'accFaulted', True),
  lambda f, cs: setattr(f, 'healthy_feedback_ns', 0)]


@pytest.mark.parametrize('cancel', [False, True])
@pytest.mark.parametrize('scenario', range(len(SCENARIOS)))
def test_return_value_and_state_identical_with_diag_disabled_or_raising(monkeypatch, scenario, cancel):
  mutate = SCENARIOS[scenario]
  with_diag = run_retention(mutate=mutate, cancel=cancel)

  inert = SimpleNamespace(begin=lambda *a, **k: None, note=lambda *a, **k: None, miss=lambda *a, **k: None)
  monkeypatch.setattr(honda_long_withdrawal, 'diag', inert)
  assert run_retention(mutate=mutate, cancel=cancel) == with_diag
  monkeypatch.undo()

  def boom(*a, **k):
    raise RuntimeError('diag broke')
  monkeypatch.setattr(diag, 'first_failing_clause', boom)
  monkeypatch.setattr(diag, '_log_event', boom)
  monkeypatch.setattr(diag, 'precondition_failures', boom)
  assert run_retention(mutate=mutate, cancel=cancel) == with_diag
  assert with_diag[0] is (scenario == 0)


def test_raw_native_hint_names_lateral_not_allowed():
  from openpilot.starpilot.aol.wire import encode_safety
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False)
  assert diag._raw_native_hint(sm, NOW) == 'other'
  denied = replace(native, requestedLateral=True, lateralAllowed=False)
  safety = messaging.new_message('aolSafetyWire', 0, valid=True, logMonoTime=native.observedMonoTime)
  safety.aolSafetyWire = encode_safety(denied)
  sm2 = Peers([safety.as_reader(), *(sm.messages[n] for n in ('pandaStates', 'aolAxisState', 'onroadEvents'))])
  before = repr(vars(sm2))
  assert diag._raw_native_hint(sm2, NOW) == 'lat_not_allowed'
  assert clause(feedback, sm2, cp, cs) == 'native_unchecked:lat_not_allowed'
  assert repr(vars(sm2)) == before
