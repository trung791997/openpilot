#!/usr/bin/env python3
"""Offline self-test fixture for RealRender: writes desktop/scene/scene.json's road tile as <x>_<y>.bin + index.json, the same
layout fetch_real_tiles.py writes on the comma. Needs only the stdlib (the tile bytes were encoded by road_tiles.encode_road_tile
when make_scene.py ran). Usage: tiles_from_scene.py [scene.json] OUTDIR"""
import base64, json, math, os, sys

scene = sys.argv[1] if len(sys.argv) > 2 else os.path.join(os.path.dirname(os.path.abspath(__file__)), "scene", "scene.json")
out = sys.argv[-1]
d = json.load(open(scene))
raw = {}
for m in (json.loads(s) for s in d["tiles"]):
  if m["t"] == "m":
    raw.setdefault(m["k"], {})[m["i"]] = base64.b64decode(m["b"])
os.makedirs(out, exist_ok=True)
index = []
for key, parts in raw.items():
  x, y = (int(v) for v in key.split("/"))
  data = b"".join(parts[i] for i in sorted(parts))
  open(os.path.join(out, f"{x}_{y}.bin"), "wb").write(data)
  n = 1 << 14   # tile centre as the point (the synthetic overpass is a few hundred metres south of it)
  lat = math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * (y + 0.5) / n))))
  index.append({"name": "Synthetic Ridge Road over Harbor Freeway", "lat": lat, "lon": (x + 0.5) / n * 360 - 180, "tiles": [key]})
  print(f"{key}: {len(data)} B")
json.dump(index[:1], open(os.path.join(out, "index.json"), "w"), indent=1)
