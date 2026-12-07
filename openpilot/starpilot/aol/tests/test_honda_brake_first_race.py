"""Honda: pandad drops controlsAllowed 5.6-9.1 ms before Card parses the CAN brake/CANCEL (replay evidence only).

Frame 1 is the native-first read (no brake, no cancel yet); frame 2 is the first Card frame that sees the brake or
CANCEL, where Card's parsed-edge source can still be 0 (`aol_honda_brake_source`). The bridge `honda_native_first_ns`
set on frame 1 must carry frame 2 as a clean longitudinal withdrawal, not a transport hard-fail (fault_active).
Unit tests only; nothing here is road or on-device evidence.
"""
import pytest

from opendbc.car import structs
from openpilot.starpilot.aol.tests.test_honda_brake_intent_health import fixture

CANCEL = structs.CarState.ButtonEvent.Type.cancel


def first_frame(**kwargs):
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False, brake=False, **kwargs)
  now = native.observedMonoTime + 20_000_000
  assert not feedback.observe(sm, cp, cs, now, latched=True)   # native-first bridge
  assert feedback.honda_native_first_ns == native.observedMonoTime
  assert not feedback.failed
  return cp, cs, sm, native, feedback, now


def press(cs, kind):
  if kind == 'brake':
    cs.brakePressed = True
  else:
    cs.buttonEvents = [structs.CarState.ButtonEvent(type=CANCEL, pressed=True)]


@pytest.mark.parametrize('kind', ['brake', 'cancel'])
@pytest.mark.parametrize('gap_ms', [1, 6, 9])
def test_unparsed_first_brake_or_cancel_frame_is_a_clean_withdrawal(kind, gap_ms):
  cp, cs, sm, native, feedback, now = first_frame()
  press(cs, kind)
  # Card's parsed-edge source is still 0 on this first frame.
  assert not feedback.observe(sm, cp, cs, now + gap_ms * 1_000_000, latched=True, brake_source_ns=0, cancel_source_ns=0)
  assert not feedback.failed and not feedback.paused


@pytest.mark.parametrize('kind', ['brake', 'cancel'])
def test_parsed_edge_after_the_unparsed_frame_still_retained(kind):
  cp, cs, sm, native, feedback, now = first_frame()
  press(cs, kind)
  assert not feedback.observe(sm, cp, cs, now + 5_000_000, latched=True)
  edge = now + 6_000_000
  assert not feedback.observe(sm, cp, cs, edge, latched=True,
                              brake_source_ns=edge if kind == 'brake' else 0, cancel_source_ns=edge if kind == 'cancel' else 0)
  assert not feedback.failed


@pytest.mark.parametrize('kind', ['brake', 'cancel'])
def test_negative_control_no_withdrawal_in_window_still_faults(kind):
  """controlsAllowed dropped and nothing arrives within the 30 ms freshness window: a real fault."""
  cp, cs, sm, native, feedback, now = first_frame()
  press(cs, kind)
  late = native.observedMonoTime + 30_000_001
  feedback.healthy_feedback_ns = late - 10_000_000
  assert feedback.observe(sm, cp, cs, late, latched=True, brake_source_ns=0, cancel_source_ns=0)
  assert feedback.failed


def test_negative_control_brake_without_any_native_first_read_still_faults():
  cp, cs, sm, native, feedback = fixture(coherent=True, long_allowed=False, brake=True)
  assert feedback.observe(sm, cp, cs, native.observedMonoTime + 20_000_000, latched=True, brake_source_ns=0)
  assert feedback.failed


def test_negative_control_no_withdrawal_at_all_still_faults():
  cp, cs, sm, native, feedback, now = first_frame()
  late = native.observedMonoTime + 30_000_001
  feedback.healthy_feedback_ns = late - 10_000_000
  assert feedback.observe(sm, cp, cs, late, latched=True)
  assert feedback.failed
