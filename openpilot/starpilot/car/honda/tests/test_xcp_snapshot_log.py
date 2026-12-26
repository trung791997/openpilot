"""_read_xcp_snapshot says why it returned None: one rate-limited cloudlog.warning, never a log line per call."""
import openpilot.starpilot.car.honda.radar as radar_mod
from openpilot.common.swaglog import cloudlog
from openpilot.starpilot.car.honda.radar import BoschALeadPolicy


def _warnings(monkeypatch):
  lines = []
  monkeypatch.setattr(cloudlog, "warning", lambda msg, *a, **k: lines.append(msg))
  return lines


def test_stale_snapshot_logs_once_per_5s_and_still_returns_none(monkeypatch):
  lines = _warnings(monkeypatch)
  clock = [100.0]
  monkeypatch.setattr(radar_mod.time, "monotonic", lambda: clock[0])
  pol = BoschALeadPolicy(xcp_assist=True, xcp_path=None)
  pol._replay_xcp_snapshot = {"mono_ns": 1, "tracks_by_op_id": {}, "targets": []}
  now_ns = 10_000_000_000  # far past the 200 ms snapshot age limit
  assert all(pol._read_xcp_snapshot(now_ns) is None for _ in range(50))
  assert len(lines) == 1 and "stale" in lines[0]
  clock[0] += 4.9
  assert pol._read_xcp_snapshot(now_ns) is None and len(lines) == 1
  clock[0] += 0.2
  assert pol._read_xcp_snapshot(now_ns) is None and len(lines) == 2


def test_no_message_ever_is_logged_once_not_forever(monkeypatch):
  lines = _warnings(monkeypatch)
  clock = [0.0]
  monkeypatch.setattr(radar_mod.time, "monotonic", lambda: clock[0])
  pol = BoschALeadPolicy(xcp_assist=True, xcp_path=None)
  for _ in range(5):
    clock[0] += 10.0
    assert pol._read_xcp_snapshot(1) is None
  assert len(lines) == 1


def test_a_logging_failure_never_changes_the_result(monkeypatch):
  def boom(*a, **k):
    raise RuntimeError("log broken")
  monkeypatch.setattr(cloudlog, "warning", boom)
  pol = BoschALeadPolicy(xcp_assist=True, xcp_path=None)
  assert pol._read_xcp_snapshot(1) is None
