#!/usr/bin/env python3
"""Fetch real zoom-14 road tiles around named points, ON THE COMMA, for the desktop overpass renders.

Why on the comma: the Mapbox token lives only there (navigation owner document). This uses the comma's own code path:
  token   = NavigationOwner().read()['token']                      (as navtilesd._environment does)
  fetch   = navtilesd.Fetcher.fetch(TileKey, token)                (GET api.mapbox.com/v4/...vector.pbf?access_token=...;
                                                                    decode_mvt_road_detail(...).encode(), or the empty
                                                                    encode_road_tile({}) on 204/404, exactly as the daemon stores it)
so each <x>_<y>.bin is byte-for-byte what navtilesd would have saved, and what the head unit's Feed decodes.

Writes OUT/<x>_<y>.bin (zoom 14) and OUT/index.json: [{name, lat, lon, tiles: ["x/y", ...]}] (tile key as hu_feed sends it).

The token is never printed, logged or written. Only GET requests to api.mapbox.com are made (Fetcher's session.get). Each real
fetch counts toward the month's Mapbox usage (Fetcher is given the same Usage counter navtilesd uses). Tiles already in OUT
are skipped, so a rerun after an interruption costs nothing.

Run from the openpilot root on the comma (so `openpilot.` imports resolve):
  cd /data/openpilot && PYTHONPATH=/data/openpilot python3 tools/head_unit/aaroad/desktop/fetch_real_tiles.py --out /data/media/real_tiles --dry-run
  cd /data/openpilot && PYTHONPATH=/data/openpilot python3 tools/head_unit/aaroad/desktop/fetch_real_tiles.py --out /data/media/real_tiles
"""
import argparse
import json
import math
import os
import sys
import time

# Name, latitude, longitude. Approximate (street level, a few hundred metres at worst): the 3x3 tile block (~4.5 km square)
# around each still holds the interchange, and index.json records the tiles actually fetched. Check on a map if one looks off.
POINTS = [
  ("High Five US-75 / I-635", 32.9205, -96.7285),                 # 5-level stacked interchange, Dallas
  ("Dallas Mixmaster I-30 / I-35E", 32.7527, -96.8113),           # downtown, stacked ramps over freeway
  ("LBJ / Stemmons I-635 / I-35E", 32.9163, -96.8975),             # big cloverstack-style interchange
  ("Fort Worth Mixmaster I-30 / I-35W", 32.7418, -97.3235),       # downtown Fort Worth, ramps over freeway
  ("Mockingbird Ln over US-75", 32.8369, -96.7717),               # plain street-over-freeway crossing
  ("Walnut Hill Ln over US-75", 32.8826, -96.7720),               # plain street-over-freeway crossing
]
ZOOM = 14


def _tile_math():
  """world_xy(lat, lon) -> float tile x, y at ZOOM: the comma's road_tiles when importable, else the same Web Mercator formula."""
  try:
    from openpilot.starpilot.navigation.road_tiles import DATA_ZOOM, world_xy
    assert DATA_ZOOM == ZOOM
    return world_xy
  except Exception:
    def world_xy(lat, lon, zoom=ZOOM):
      n = 1 << zoom
      s = math.sin(math.radians(max(-85.0511, min(85.0511, lat))))
      return (lon + 180.0) / 360.0 * n, (0.5 - math.log((1 + s) / (1 - s)) / (4 * math.pi)) * n
    return world_xy


def tiles_around(world_xy, lat, lon, radius=1):
  x, y = world_xy(lat, lon)
  cx, cy = int(math.floor(x)), int(math.floor(y))
  wrap = 1 << ZOOM
  return [((cx + dx) % wrap, cy + dy) for dy in range(-radius, radius + 1) for dx in range(-radius, radius + 1) if 0 <= cy + dy < wrap]


def load_points(path):
  if not path:
    return POINTS
  with open(path) as f:
    return [(str(p["name"]), float(p["lat"]), float(p["lon"])) for p in json.load(f)]


def main():
  ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
  ap.add_argument("--out", required=True, help="output directory (created)")
  ap.add_argument("--points", help="JSON file [{name, lat, lon}, ...] instead of the built-in Dallas-Fort Worth list")
  ap.add_argument("--radius", type=int, default=1, help="tiles around the point's tile (1 = 3x3, the default)")
  ap.add_argument("--delay", type=float, default=0.25, help="seconds between requests")
  ap.add_argument("--dry-run", action="store_true", help="list the tiles, fetch nothing")
  a = ap.parse_args()

  points = load_points(a.points)
  world_xy = _tile_math()
  plan = [(name, lat, lon, tiles_around(world_xy, lat, lon, a.radius)) for name, lat, lon in points]
  unique = sorted({t for _, _, _, ts in plan for t in ts})
  for name, lat, lon, ts in plan:
    print(f"{name}  ({lat:.4f}, {lon:.4f})  tiles: " + " ".join(f"{x}/{y}" for x, y in ts))
  print(f"{len(unique)} unique zoom-{ZOOM} tiles, {len(plan)} points")
  if a.dry_run:
    print("dry run: nothing fetched")
    return 0

  from openpilot.starpilot.navigation.navtilesd import Fetcher
  from openpilot.starpilot.navigation.offline_roads import TileStore, Usage
  from openpilot.starpilot.navigation.owner import NavigationOwner
  from openpilot.starpilot.navigation.road_tiles import TileKey

  token = ""
  try:
    token = NavigationOwner().read()["token"]
  except Exception:
    pass
  if not token:
    print("no Mapbox token in the navigation settings on this device: add it in Galaxy first", file=sys.stderr)
    return 2

  try:
    usage = Usage(TileStore().root)   # the same monthly counter navtilesd uses, so these requests are counted and capped
  except Exception:
    usage = None
  fetcher = Fetcher(usage=usage)

  os.makedirs(a.out, exist_ok=True)
  fetched = skipped = failed = 0
  for x, y in unique:
    path = os.path.join(a.out, f"{x}_{y}.bin")
    if os.path.exists(path) and os.path.getsize(path) > 0:
      skipped += 1
      continue
    data = fetcher.fetch(TileKey(ZOOM, x, y), token)
    if data is None:
      failed += 1
      print(f"  {x}/{y}: failed ({fetcher.failure or 'bad tile'})")
      if fetcher.blocked:
        print(f"  stopping: fetcher backed off ({fetcher.failure}); rerun later, finished tiles are kept")
        break
    else:
      tmp = path + ".part"
      with open(tmp, "wb") as f:
        f.write(data)
      os.replace(tmp, path)
      fetched += 1
      print(f"  {x}/{y}: {len(data)} B")
    time.sleep(a.delay)

  index = [{"name": name, "lat": lat, "lon": lon, "tiles": [f"{x}/{y}" for x, y in ts]} for name, lat, lon, ts in plan]
  with open(os.path.join(a.out, "index.json"), "w") as f:
    json.dump(index, f, indent=1)
  print(f"fetched {fetched}, already had {skipped}, failed {failed}; index.json written to {a.out}")
  return 0 if failed == 0 else 1


if __name__ == "__main__":
  sys.exit(main())
