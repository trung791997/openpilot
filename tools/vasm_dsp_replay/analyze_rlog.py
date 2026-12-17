#!/usr/bin/env python3
"""Offline sweep of the V-ASM DSP spot-monitor warning delay (WarningPolicy.smooth_seconds).

Replays logged per-frame DSP scores (rlog spotMonitorState, or a CSV with columns t,side,score) through
WarningPolicy at several delays, calling update() the way spot_monitor/runtime.py does for the DSP model.

Usage:
  PYTHONPATH=$PWD/openpilot:$PWD python tools/vasm_dsp_replay/analyze_rlog.py ROUTE_DIR_OR_RLOG... [--delays 0.1 0.2 0.3] [--json]
  PYTHONPATH=$PWD/openpilot:$PWD python tools/vasm_dsp_replay/analyze_rlog.py --csv scores.csv
"""
from __future__ import annotations

import argparse
import bz2
import csv
import json
import math
import os
import re
import sys
from collections.abc import Iterable
from dataclasses import dataclass, field

from openpilot.starpilot.spot_monitor.policy import WarningPolicy

DSP_MODEL_SHA256 = "fcbf99ef60017ca6bfff0632638daf815343d0a3148dcc4688f9f91078d848f5"
THRESHOLD = 0.85  # DSP_THRESHOLD in runtime.py
BASELINE_DELAY = 0.3
DEFAULT_DELAYS = (0.1, 0.2, 0.3)
SIDES = ("left", "right")
FIRST_DT = 0.05  # runtime.py's dt for a side's first frame
MAX_GAP_SECONDS = 1.0
SHORT_SECONDS = 1.0

RESET = "reset"
FRAME = "frame"


@dataclass(frozen=True)
class Step:
  """One stream step for one side: a reset marker, or a frame (t seconds, dt seconds, score)."""
  kind: str
  t: float = 0.0
  dt: float = FIRST_DT
  score: float = 0.0


class SideStream:
  """Turns raw per-side samples into reset/frame steps (gap, session, validity and duplicate handling)."""

  def __init__(self) -> None:
    self.prev_t: float | None = None
    self.session: str | None = None
    self.steps: list[Step] = []

  def reset(self) -> None:
    self.prev_t = None
    self.session = None
    if self.steps and self.steps[-1].kind != RESET:
      self.steps.append(Step(RESET))

  def add(self, t: float, score: float, session: str | None = None) -> None:
    if not (math.isfinite(t) and math.isfinite(score)) or t <= 0 or not 0.0 <= score <= 1.0:
      self.reset()
      return
    if self.prev_t is not None:
      if t == self.prev_t:
        return  # same source frame observed again
      if t < self.prev_t or t - self.prev_t > MAX_GAP_SECONDS or \
         (session is not None and self.session is not None and session != self.session):
        self.reset()
    self.session = session if session is not None else self.session
    dt = FIRST_DT if self.prev_t is None else t - self.prev_t
    self.steps.append(Step(FRAME, t, dt, score))
    self.prev_t = t


# ---------------------------------------------------------------- input

def _natural_key(path: str) -> list[object]:
  return [int(p) if p.isdigit() else p for p in re.split(r"(\d+)", path)]


def find_rlogs(paths: Iterable[str]) -> list[str]:
  found: list[str] = []
  for path in paths:
    if os.path.isdir(path):
      for root, _, files in os.walk(path):
        found.extend(os.path.join(root, f) for f in files if f.startswith("rlog"))
    elif os.path.isfile(path):
      found.append(path)
    else:
      raise FileNotFoundError(path)
  return sorted(set(found), key=_natural_key)


def read_bytes(path: str) -> bytes:
  with open(path, "rb") as f:
    data = f.read()
  if path.endswith(".zst"):
    import zstandard
    with zstandard.ZstdDecompressor().stream_reader(data, read_across_frames=True) as reader:
      chunks = []
      try:
        while chunk := reader.read(1 << 20):
          chunks.append(chunk)
      except zstandard.ZstdError as e:  # truncated/partial rlog: keep what decoded
        print(f"warning: {path}: {e}", file=sys.stderr)
      return b"".join(chunks)
  if path.endswith(".bz2"):
    return bz2.BZ2Decompressor().decompress(data)
  return data


def load_rlogs(paths: Iterable[str]) -> dict[str, SideStream]:
  from openpilot.cereal import log  # lazy: needs pycapnp; CSV mode must work without it

  streams = {side: SideStream() for side in SIDES}
  for path in find_rlogs(paths):
    try:
      events = list(log.Event.read_multiple_bytes(read_bytes(path)))
    except Exception as e:
      print(f"warning: {path}: {e}", file=sys.stderr)
      continue
    for event in events:
      if event.which() != "spotMonitorState":
        continue
      obs = event.spotMonitorState.observation
      if obs.modelSha256 != DSP_MODEL_SHA256:
        continue
      for side in SIDES:
        wire = getattr(obs, side)
        stream = streams[side]
        if not event.valid or wire.status == "unknown":
          stream.reset()
          continue
        stream.add(wire.sourceObservedMonoTime / 1e9, float(wire.confidence), obs.producerSessionId)
  return streams


def load_csv(path: str) -> dict[str, SideStream]:
  streams = {side: SideStream() for side in SIDES}
  with open(path, newline="") as f:
    for row in csv.DictReader(f):
      side = row["side"].strip().lower()
      if side not in streams:
        raise ValueError(f"unknown side {row['side']!r}")
      streams[side].add(float(row["t"]), float(row["score"]))
  return streams


# ---------------------------------------------------------------- replay

@dataclass
class Result:
  frames: int = 0
  seconds: float = 0.0
  intervals: list[tuple[float, float]] = field(default_factory=list)


def replay(steps: list[Step], side: str, delay: float) -> Result:
  """Run WarningPolicy over a side's steps exactly as runtime.py does (scores=[1-s, s], now=t, dt)."""
  result = Result()
  policy = WarningPolicy(threshold=THRESHOLD, smooth_seconds=delay)
  start: float | None = None
  last_t = 0.0

  def close(end: float) -> None:
    nonlocal start
    if start is not None:
      result.intervals.append((start, end))
      start = None

  for step in steps:
    if step.kind == RESET:
      close(last_t)
      policy = WarningPolicy(threshold=THRESHOLD, smooth_seconds=delay)
      continue
    policy.update(side, [1.0 - step.score, step.score], now=step.t, dt=step.dt)
    result.frames += 1
    result.seconds += step.dt
    last_t = step.t
    active = policy.active[side]
    if active and start is None:
      start = step.t
    elif not active:
      close(step.t)
  close(last_t)
  return result


def _overlaps(interval: tuple[float, float], others: list[tuple[float, float]]) -> bool:
  return any(interval[0] <= end and start <= interval[1] for start, end in others)


def analyze(streams: dict[str, SideStream], delays: Iterable[float]) -> dict[str, dict[str, dict[str, float | int]]]:
  delays = list(dict.fromkeys(float(d) for d in delays))
  report: dict[str, dict[str, dict[str, float | int]]] = {}
  baselines = {side: replay(streams[side].steps, side, BASELINE_DELAY).intervals for side in SIDES}
  for delay in delays:
    per_side = report[f"{delay:g}"] = {}
    for side in SIDES:
      res = replay(streams[side].steps, side, delay)
      hours = res.seconds / 3600.0
      n = len(res.intervals)
      per_side[side] = {
        "frames": res.frames,
        "hours": hours,
        "activations": n,
        "activations_per_hour": n / hours if hours > 0 else 0.0,
        "active_seconds": sum(e - s for s, e in res.intervals),
        "short_activations": sum(1 for s, e in res.intervals if e - s < SHORT_SECONDS),
        "extra_activations": sum(1 for iv in res.intervals if not _overlaps(iv, baselines[side])),
      }
  return report


def format_table(report: dict[str, dict[str, dict[str, float | int]]]) -> str:
  head = f"{'delay':>6} {'side':<5} {'frames':>8} {'hours':>8} {'act':>5} {'act/h':>8} {'active_s':>9} {'<1s':>4} {'extra':>5}"
  lines = [head, "-" * len(head)]
  for delay, sides in report.items():
    for side, m in sides.items():
      row = (delay, side, m["frames"], m["hours"], m["activations"], m["activations_per_hour"],
             m["active_seconds"], m["short_activations"], m["extra_activations"])
      lines.append("{:>6} {:<5} {:>8d} {:>8.4f} {:>5d} {:>8.2f} {:>9.2f} {:>4d} {:>5d}".format(*row))
  lines.append(f"(extra = active intervals overlapping no active interval of the {BASELINE_DELAY:g} s run)")
  return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
  parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
  parser.add_argument("paths", nargs="*", help="rlog files (.zst/.bz2/plain) or directories searched recursively for rlog*")
  parser.add_argument("--csv", help="CSV with columns t,side,score (t in seconds) instead of rlogs")
  parser.add_argument("--delays", nargs="+", type=float, default=list(DEFAULT_DELAYS))
  parser.add_argument("--json", action="store_true", help="print JSON instead of the table")
  args = parser.parse_args(argv)
  if bool(args.csv) == bool(args.paths):
    parser.error("give either rlog paths or --csv")

  streams = load_csv(args.csv) if args.csv else load_rlogs(args.paths)
  report = analyze(streams, args.delays)
  print(json.dumps(report, indent=2) if args.json else format_table(report))
  return 0


if __name__ == "__main__":
  sys.exit(main())
