import bz2
import csv
import json

import pytest

import analyze_rlog as ar

from openpilot.starpilot.spot_monitor.policy import WarningPolicy

DELAYS = [0.1, 0.2, 0.3]


def synthetic_scores() -> list[float]:
  """10 Hz: quiet, a 1-frame 0.98 spike, quiet, a 0.5 s (5 frame) run of 0.98, quiet decay."""
  return [0.0] * 10 + [0.98] + [0.0] * 30 + [0.98] * 5 + [0.0] * 40


def write_csv(path, scores, side="left"):
  with open(path, "w", newline="") as f:
    w = csv.writer(f)
    w.writerow(["t", "side", "score"])
    for i, s in enumerate(scores):
      w.writerow([round(100.0 + i * 0.1, 6), side, s])
      w.writerow([round(100.0 + i * 0.1, 6), "right", 0.0])


def direct_activations(scores, delay) -> int:
  """Reference: drive the real WarningPolicy directly on the same 10 Hz stream."""
  policy, was, count = WarningPolicy(threshold=0.85, smooth_seconds=delay), False, 0
  for i, s in enumerate(scores):
    policy.update("left", [1.0 - s, s], now=100.0 + i * 0.1, dt=0.05 if i == 0 else 0.1)
    count += policy.active["left"] and not was
    was = policy.active["left"]
  return count


def test_csv_sweep(tmp_path):
  scores = synthetic_scores()
  path = tmp_path / "s.csv"
  write_csv(path, scores)
  report = ar.analyze(ar.load_csv(str(path)), DELAYS)
  left = {d: report[f"{d:g}"]["left"] for d in DELAYS}

  for d in DELAYS:
    assert left[d]["activations"] == direct_activations(scores, d)
    assert left[d]["frames"] == len(scores)
    assert report[f"{d:g}"]["right"]["activations"] == 0
  assert left[0.1]["activations"] >= left[0.3]["activations"]
  assert all(left[d]["activations"] >= 1 for d in DELAYS)  # the 0.5 s run fires every delay
  assert left[0.3]["extra_activations"] == 0
  assert all(left[d]["extra_activations"] <= left[d]["activations"] for d in DELAYS)
  assert left[0.3]["active_seconds"] > 0
  assert left[0.1]["active_seconds"] >= left[0.3]["active_seconds"]
  assert left[0.3]["short_activations"] <= left[0.3]["activations"]


def test_cli_json_and_table(tmp_path, capsys):
  path = tmp_path / "s.csv"
  write_csv(path, synthetic_scores())
  assert ar.main(["--csv", str(path), "--json", "--delays", "0.1", "0.3"]) == 0
  data = json.loads(capsys.readouterr().out)
  assert set(data) == {"0.1", "0.3"} and set(data["0.1"]) == {"left", "right"}
  assert ar.main(["--csv", str(path)]) == 0
  assert "extra" in capsys.readouterr().out


def test_gap_resets_and_duplicates():
  s = ar.SideStream()
  for t in (1.0, 1.0, 1.1, 3.0, 3.1):  # duplicate skipped, 1.9 s gap -> reset
    s.add(t, 0.5)
  kinds = [x.kind for x in s.steps]
  assert kinds == [ar.FRAME, ar.FRAME, ar.RESET, ar.FRAME, ar.FRAME]
  assert s.steps[0].dt == ar.FIRST_DT and s.steps[3].dt == ar.FIRST_DT
  assert s.steps[1].dt == pytest.approx(0.1)


def test_rlog_roundtrip(tmp_path):
  pytest.importorskip("capnp")
  try:
    from openpilot.cereal import log
  except Exception as e:  # cereal not importable on this machine
    pytest.skip(f"cereal unavailable: {e}")

  def event(i, sha, session="a", valid=True, status="warning"):
    ev = log.Event.new_message(valid=valid, logMonoTime=i)
    obs = ev.init("spotMonitorState").init("observation")
    obs.modelSha256, obs.producerSessionId = sha, session
    for side in ("left", "right"):
      wire = getattr(obs, side)
      wire.status = status
      wire.confidence = 0.98 if side == "left" and 10 <= i < 15 else 0.0
      wire.sourceObservedMonoTime = int((100.0 + i * 0.1) * 1e9)
    return ev.to_bytes()

  good = b"".join(event(i, ar.DSP_MODEL_SHA256, status="clear") for i in range(60))
  other = b"".join(event(i, "0" * 64) for i in range(60, 80))  # non-DSP model ignored
  data = good + other
  d = tmp_path / "route" / "0"
  d.mkdir(parents=True)
  (d / "rlog.bz2").write_bytes(bz2.compress(data))
  assert ar.read_bytes(str(d / "rlog.bz2")) == data
  try:
    import zstandard
    (tmp_path / "route" / "rlog.zst").write_bytes(zstandard.ZstdCompressor().compress(data))
  except ImportError:
    pass

  streams = ar.load_rlogs([str(d / "rlog.bz2")])
  assert sum(x.kind == ar.FRAME for x in streams["left"].steps) == 60
  report = ar.analyze(streams, DELAYS)
  assert report["0.3"]["left"]["activations"] == 1
  assert report["0.3"]["right"]["activations"] == 0
  assert len(ar.find_rlogs([str(tmp_path / "route")])) >= 1
