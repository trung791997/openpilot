"""Diagnostics-only: which clause makes Honda brake/CANCEL lateral retention fail.

Nothing here is an authority input. No function in this module assigns to a control object, an axis, a
SubMaster or a CarState, and every entry point swallows its own errors. The only state written is the
emitter's own counter object (FEEDBACK_ATTR) and the diag-only note (WHY_ATTR) that the emitter reads back.
"""
from openpilot.starpilot.aol.runtime import AXIS_MAX_AGE_NS, SAFETY_MAX_AGE_NS

EVENT_NAME = "aol.hondaRetentionMiss"
FEEDBACK_ATTR = '_honda_retention_diag'
WHY_ATTR = '_honda_retention_why'
MAX_EVENTS = 64
MIN_EVENT_INTERVAL_NS = 1_000_000_000
EVENTS_MAX_AGE_NS = 1_500_000_000  # mirrors honda_long_withdrawal.long_withdrawal_lateral_current


def first_failing_clause(self, sm, cp, cs, axis, now_ns, *, latched, source_ns, started, require_long_request,
                         native=None):
  """Name of the first clause of long_withdrawal_lateral_current that makes it return None; 'ok' if none.

  Same order as the real function. PURE. The real function calls independent_lateral_health, which reaches
  runtime.current_native, which writes sm._aol_native_admission (a cache). Calling it again here would be a
  second write to a live object, so the native clauses are skipped ('native_unchecked') unless the caller
  already holds a native state and passes it as `native=` (then they are evaluated on that object alone).
  """
  try:
    from opendbc.car.honda.stock_aol import qualified
    from opendbc.car.structs import car

    if not qualified(cp, marked_only=True):
      return 'not_qualified'
    if not latched:
      return 'not_latched'
    if self.failed:
      return 'failed'
    if self.paused:
      return 'paused'
    if self.pending_event:
      return 'pending_event'
    if not self.session:
      return 'no_session'
    if str(axis.sessionId) != self.session:
      return 'session_mismatch'
    if not self.healthy_feedback_ns:
      return 'no_healthy_feedback'
    if not 0 <= now_ns - self.healthy_feedback_ns <= AXIS_MAX_AGE_NS:
      return 'feedback_stale'
    if not source_ns:
      return 'source_unset'
    if not 0 < source_ns <= now_ns:
      return 'source_future'
    if now_ns - source_ns > SAFETY_MAX_AGE_NS:
      return 'source_too_old'
    if not started and now_ns - source_ns > AXIS_MAX_AGE_NS:
      return 'source_unstarted_age'
    if cs.accFaulted:
      return 'acc_faulted'
    if cs.seatbeltUnlatched:
      return 'seatbelt'
    shifter = car.CarState.GearShifter
    if cs.gearShifter not in (shifter.drive, shifter.sport, shifter.low, shifter.brake):
      return 'gear'
    if str(axis.faultReason) != 'none':
      return 'axis_fault'
    if not axis.desiredLateral:
      return 'axis_not_desired_lat'
    if not axis.lateralActive:
      return 'axis_not_lat_active'
    if not axis.nativeAcknowledged and (axis.desiredLongitudinal or axis.longitudinalActive):
      return 'axis_unacked_long'
    if not 0 < axis.sourceCarStateMonoTime <= axis.observedMonoTime:
      return 'axis_source_order'
    if axis.observedMonoTime - axis.sourceCarStateMonoTime > AXIS_MAX_AGE_NS:
      return 'axis_source_age'
    event_ns = int(sm.logMonoTime['onroadEvents'])
    if not sm.seen['onroadEvents'] or not sm.valid['onroadEvents'] or not sm.alive['onroadEvents']:
      return 'events_unavailable'
    if not 0 < event_ns <= now_ns or now_ns - event_ns > EVENTS_MAX_AGE_NS:
      return 'events_age'
    if any(e.immediateDisable or e.softDisable for e in sm['onroadEvents']):
      return 'events_disable'
    if native is None:
      return 'native_unchecked:' + _raw_native_hint(sm, now_ns)
    if not native.requestedLateral:
      return 'native_no_req_lat'
    if not native.lateralAllowed:
      return 'native_lat_not_allowed'
    if require_long_request and not native.requestedLongitudinal:
      return 'native_no_req_long'
    if native.observedMonoTime < self.healthy_native_ns:
      return 'native_older_than_healthy'
    if (native.pandaSerial, tuple(p.hardwareSerial for p in native.pandaInventory)) != self.healthy_inventory:
      return 'inventory_mismatch'
    return 'ok'
  except Exception:
    return 'diag_error'


def _raw_native_hint(sm, now_ns):
  """Read-only look at the raw safety wire (no admission cache write): the most likely native-group reason.

  Not the full independent_lateral_health check (admission/inventory are not re-run); a hint for the log only.
  """
  try:
    from openpilot.starpilot.aol.wire import SAFETY_SERVICE, decode_safety
    if not (sm.seen[SAFETY_SERVICE] and sm.valid[SAFETY_SERVICE] and sm.alive[SAFETY_SERVICE]):
      return 'wire_unavailable'
    raw = sm[SAFETY_SERVICE]
    state = decode_safety(bytes(raw) if isinstance(raw, (bytes, bytearray, memoryview)) else raw)
    if state is None:
      return 'wire_undecodable'
    if now_ns - int(sm.logMonoTime[SAFETY_SERVICE]) > SAFETY_MAX_AGE_NS or now_ns > int(state.validUntilMonoTime):
      return 'wire_stale'
    if not state.requestedLateral:
      return 'no_req_lat'
    if not state.lateralAllowed:
      return 'lat_not_allowed'
    return 'other'
  except Exception:
    return 'hint_error'


def _log_event(**fields):
  from openpilot.common.swaglog import cloudlog
  cloudlog.event(EVENT_NAME, **fields)


class _State:
  def __init__(self):
    self.disabled = False
    self.emitted = 0
    self.suppressed = 0
    self.last_ns = 0


def emit(owner, now_ns, **fields):
  """Rate-limited (1 s monotonic, 64 total) cloudlog event; never raises. True when an event was sent."""
  state = None
  try:
    state = getattr(owner, FEEDBACK_ATTR, None)
    if state is None:
      state = _State()
      setattr(owner, FEEDBACK_ATTR, state)
    if state.disabled or state.emitted >= MAX_EVENTS:
      return False
    now_ns = int(now_ns)
    if state.last_ns and 0 <= now_ns - state.last_ns < MIN_EVENT_INTERVAL_NS:
      state.suppressed += 1
      return False
    state.last_ns = now_ns
    state.emitted += 1
    _log_event(emitted=state.emitted, suppressed=state.suppressed, **fields)
    return True
  except Exception:
    try:
      if state is not None:
        state.disabled = True
    except Exception:
      pass
    return False


def _age_ms(now_ns, stamp):
  return round((now_ns - stamp) / 1e6, 3) if stamp else -1


def _cancel_pressed(cs):
  from opendbc.car.structs import car
  return any(e.type == car.CarState.ButtonEvent.Type.cancel and e.pressed for e in cs.buttonEvents)


def begin(owner):
  """Forget the previous frame's clause notes (diag-only attribute)."""
  try:
    setattr(owner, WHY_ATTR, {})
  except Exception:
    pass


def note(owner, kind, sm, cp, cs, axis, now_ns, *, latched, source_ns, started, require_long_request, **extra):
  """Record why `kind` ('brake' or 'cancel') returned None this frame."""
  try:
    if not (source_ns or cs.brakePressed or owner.honda_native_first_ns or _cancel_pressed(cs)):
      return  # no brake/CANCEL trigger: skip the per-frame work
    why = getattr(owner, WHY_ATTR, None)
    if why is None:
      why = {}
      setattr(owner, WHY_ATTR, why)
    why[kind] = first_failing_clause(owner, sm, cp, cs, axis, now_ns, latched=latched, source_ns=source_ns,
                                     started=started, require_long_request=require_long_request)
    why[kind + '_source_ns'] = int(source_ns)
    why.update(extra)
  except Exception:
    pass


def miss(owner, cs, now_ns, *, brake_source_ns, cancel_source_ns):
  """Retention returned False. Emit only when a brake/CANCEL trigger existed."""
  try:
    why = getattr(owner, WHY_ATTR, None) or {}
    cancel = _cancel_pressed(cs)
    if not (brake_source_ns or cancel_source_ns or cancel or cs.brakePressed or owner.honda_native_first_ns):
      return False
    return emit(owner, now_ns, clause='retention',
      brake=why.get('brake', 'unset'), cancel_clause=why.get('cancel', 'unset'),
      nativeFirst=bool(why.get('native_first', owner.honda_native_first_ns)),
      nativeFirstNs=int(owner.honda_native_first_ns), brakePressed=bool(cs.brakePressed), cancelPressed=cancel,
      brakeSourceAgeMs=_age_ms(now_ns, brake_source_ns), cancelSourceAgeMs=_age_ms(now_ns, cancel_source_ns),
      healthyFeedbackAgeMs=_age_ms(now_ns, owner.healthy_feedback_ns),
      failed=bool(owner.failed), paused=bool(owner.paused), pendingEvent=bool(owner.pending_event))
  except Exception:
    return False


def precondition_failures(owner, sm, cp, axis, stamp, now_ns, signature):
  """Read-only recompute of the booleans behind `current` and `continuity` in TransportPauseFeedback.observe."""
  from openpilot.starpilot.aol.transport_pause import cp_identity
  seen, valid, alive = bool(sm.seen['aolAxisState']), bool(sm.valid['aolAxisState']), bool(sm.alive['aolAxisState'])
  current = {
    'axis_unseen': not seen, 'axis_invalid': not valid, 'axis_not_alive': not alive,
    'axis_unqualified': not axis.qualified, 'axis_no_session': not axis.sessionId, 'axis_seq_zero': not axis.sequence > 0,
    'stamp_ne_observed': stamp != axis.observedMonoTime, 'stamp_unset': not 0 < stamp,
    'stamp_future': not stamp <= now_ns, 'axis_expired': not now_ns <= axis.validUntilMonoTime,
    'axis_stale': not now_ns - stamp <= AXIS_MAX_AGE_NS,
    'axis_deadline_span': not axis.validUntilMonoTime - stamp <= AXIS_MAX_AGE_NS,
    'fault_session_mismatch': axis.faultSessionId != axis.sessionId, 'cp_changed': cp_identity(cp) != owner.cp,
  }
  seq_ok = axis.sequence > owner.sequence or axis.sequence == owner.sequence and signature == owner.signature
  continuity = {
    'session_changed': bool(owner.session) and axis.sessionId != owner.session,
    'sequence_regressed': bool(owner.session) and axis.sessionId == owner.session and not seq_ok,
  }
  return [k for k, v in current.items() if v], [k for k, v in continuity.items() if v]


def precondition_miss(owner, sm, cp, cs, axis, stamp, now_ns, signature, brake_source_ns, cancel_source_ns):
  """`current and continuity` was False. Emit only for a Honda frame with a brake/CANCEL trigger."""
  try:
    if cp.brand != 'honda':
      return False
    cancel = _cancel_pressed(cs)
    if not (brake_source_ns or cancel_source_ns or cancel or cs.brakePressed):
      return False
    current_failed, continuity_failed = precondition_failures(owner, sm, cp, axis, stamp, now_ns, signature)
    return emit(owner, now_ns, clause='precondition', currentFailed=','.join(current_failed),
      continuityFailed=','.join(continuity_failed), brakePressed=bool(cs.brakePressed), cancelPressed=cancel,
      brakeSourceAgeMs=_age_ms(now_ns, brake_source_ns), cancelSourceAgeMs=_age_ms(now_ns, cancel_source_ns),
      axisStampAgeMs=_age_ms(now_ns, stamp), axisSequence=int(axis.sequence), ownerSequence=int(owner.sequence),
      failed=bool(owner.failed), paused=bool(owner.paused), pendingEvent=bool(owner.pending_event))
  except Exception:
    return False
