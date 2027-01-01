"""A car squeezing in between us and the lead, as leadTwo (radar.py XCP_CUT_IN). Used by radard in the car and by tools/replay/cut_in_sim.py.

The radar lead is kept while the camera's lead is within 5 m of it. When a car merges in close ahead, the camera's distance slides from the old
lead towards the new car, and until it is 5 m off the old lead stays (0000003b 16:18, CR-V: for 2.3 s). CutInDetector looks for a radar target
(`xcpRadar`) nearer than the lead, at the edge of our lane or in it, while the camera's distance is leaving the lead towards it. leadOne is
never changed. Replay evidence only, not road tested.
"""
from __future__ import annotations

from collections import deque
from collections.abc import Iterable
from dataclasses import dataclass
from typing import Any

import numpy as np

MIN_SPEED = 2.0  # m/s, the car's own, to be picked; slower things beside us are signs, parked cars or a queue
MIN_DISTANCE, MIN_BEFORE_LEAD = 1.0, 4.0  # m, from us and nearer than the lead
ENTER_OFFSET, STAY_OFFSET = 2.2, 2.6  # m from the middle of our path; two cars side by side in their own lanes are about 3.5 m apart
CAMERA_PROB = 0.9
CAMERA_LEFT_LEAD, CAMERA_LEFT_LEAD_SHARE = 2.0, 0.15  # m, or this share of the lead's distance: the camera's lead is that much nearer
CAMERA_MOVED = 1.0  # m that difference has grown within CAMERA_WINDOW, so a constant camera error is not a merging car
CAMERA_WINDOW = 1.5  # s
MAX_READING_AGE = 0.3  # s
CONFIRM = 0.1  # s it has to look like a merging car
LOST_AFTER = 0.5  # s without the car
MAX_STEP = 0.3  # s, a longer gap between updates is a seek or a dropout


@dataclass(frozen=True)
class Lead:
  distance: float
  speed: float
  y: float  # left positive


@dataclass(frozen=True)
class Target:
  slot: int
  distance: float
  v_rel: float
  y: float  # left positive
  age: float  # s since the radar measured it
  track_id: int  # a slot is reused for other cars, this is not


@dataclass(frozen=True)
class CutIn:
  slot: int
  distance: float
  speed: float
  y: float
  track_id: int


def usable_targets(targets) -> list[Target]:
  """From xcpRadar.targets. `fwStage` is used because `stage` turns "stale" between two normal measurements."""
  return [Target(t.slot, t.dRelM, t.vRelMps, t.yRelM, t.kinAgeMs * 1e-3, t.radarTrackId) for t in targets
          if t.radarTrackId and str(t.fwStage) in ("measured", "coasting") and not t.ghost]


def snapshot_targets(snapshot: dict[str, Any] | None, now_ns: int) -> list[Target]:
  """The same from radard's XCP snapshot, which already left out ghosts and slots without a measured position."""
  if snapshot is None:
    return []
  late = max(0.0, (now_ns - int(snapshot["mono_ns"])) * 1e-9)
  return [Target(int(t["slot"]), float(t["dRel_m"]), float(t["vRel_mps"]), float(t["yRel_m"]), float(t["kin_age_ms"]) * 1e-3 + late, int(t["rtid"]))
          for t in snapshot.get("targets") or () if t.get("rtid") and t.get("kin_age_ms") is not None and not t.get("ghost", False)]


class CutInDetector:
  def __init__(self):
    self.reset()

  def reset(self) -> None:
    self.car: CutIn | None = None
    self._last: float | None = None
    self._seen = 0.0
    self._since: dict[int, float] = {}
    self._camera: deque[tuple[float, float]] = deque()  # (time, how much nearer than the lead the camera's lead is)
    self._lead_distance: float | None = None

  def _camera_leaves_lead(self, now: float, lead: Lead, camera_distance: float | None) -> bool:
    if self._lead_distance is not None and abs(lead.distance - self._lead_distance) > 3.0:
      self._camera.clear()  # a different lead
    self._lead_distance = lead.distance
    if camera_distance is None:
      self._camera.clear()
      return False
    nearer = lead.distance - camera_distance
    self._camera.append((now, nearer))
    while now - self._camera[0][0] > CAMERA_WINDOW:
      self._camera.popleft()
    return nearer > max(CAMERA_LEFT_LEAD, CAMERA_LEFT_LEAD_SHARE * lead.distance) and nearer - min(n for _, n in self._camera) > CAMERA_MOVED

  def step(self, now: float, v_ego: float, lead: Lead | None, targets: Iterable[Target], camera_distance: float | None, path_x, path_y) -> CutIn | None:
    """`targets`: with their age now. `camera_distance`: the camera's first lead measured like the radar's, None if it is not sure of one."""
    if self._last is not None and not 0.0 <= now - self._last <= MAX_STEP:
      self.reset()
    self._last = now
    if lead is None or not len(path_x):
      self.reset()
      return None
    leaving = self._camera_leaves_lead(now, lead, camera_distance)

    near = {}
    for t in targets:
      # The model path is right positive, radar left positive.
      offset = abs(t.y + float(np.interp(t.distance, path_x, path_y)))
      if (t.age < MAX_READING_AGE and MIN_DISTANCE < t.distance < lead.distance - MIN_BEFORE_LEAD and offset < STAY_OFFSET):
        near[t.track_id] = (t, offset)

    if self.car is not None:
      if self.car.track_id in near:
        self._seen = now
      elif now - self._seen > LOST_AFTER or lead.distance < self.car.distance + MIN_BEFORE_LEAD:
        self.car = None  # gone, or openpilot has made it the lead
    if self.car is None:
      ready = {i for i, (t, offset) in near.items() if leaving and offset < ENTER_OFFSET and v_ego + t.v_rel > MIN_SPEED}
      self._since = {i: self._since.get(i, now) for i in ready}
      confirmed = [near[i][0] for i, since in self._since.items() if now - since >= CONFIRM - 1e-6]
      if not confirmed:
        return None
      picked, self._seen, self._since = min(confirmed, key=lambda t: t.distance).track_id, now, {}
    else:
      picked = self.car.track_id
    if picked in near:
      t = near[picked][0]
      self.car = CutIn(t.slot, t.distance, v_ego + t.v_rel, t.y, picked)
    return self.car
