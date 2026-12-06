import time
from collections import deque

from openpilot.starpilot.system.starport.session import ProjectionSession


def _session():
  s = object.__new__(ProjectionSession)
  s.pending, s.acked, s.frames_sent = deque(), 0, 0
  s.first_ack_seconds = s.last_ack_seconds = s.focus_requested_at = s.focus_granted_at = None
  return s


def test_diag_empty_attempt():
  d = _session().diag()
  assert d["ack_ms"] is None and d["first_ack_ms"] is None and d["last_ack_ms"] is None and d["focus_ms"] is None
  assert d["frames_sent"] == 0 and d["frames_acked"] == 0


def test_diag_reports_oldest_pending_and_focus():
  s = _session()
  now = time.monotonic()
  s.pending.append(now - 3.0)
  s.frames_sent, s.acked = 5, 4
  s.first_ack_seconds, s.last_ack_seconds = 0.2, 0.05
  s.focus_requested_at, s.focus_granted_at = now - 10.0, now - 8.5
  d = s.diag()
  assert 2900 <= d["ack_ms"] <= 3200
  assert (d["first_ack_ms"], d["last_ack_ms"], d["focus_ms"]) == (200, 50, 1500)
  assert (d["frames_sent"], d["frames_acked"]) == (5, 4)


def test_diag_never_raises():
  assert ProjectionSession.diag(object.__new__(ProjectionSession)) == {}
