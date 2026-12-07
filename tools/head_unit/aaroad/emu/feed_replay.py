#!/usr/bin/env python3
"""The comma side of the aaroad UDP feed (hu_feed.py's wire format, README.md), replaying a scripted drive over REAL road tiles.
Stdlib only. The app (emulator) is the head unit: it hears our beacon, answers with hellos, and gets state (1 Hz), route, pose
(20 Hz) and the road tiles it lacks in the 'm' chunk format.

Wiring for the Android emulator (run.sh does this):
  adb -s emulator-NNNN emu redir add udp:47313:47312   # host 127.0.0.1:47313 -> the guest's port 47312 (the app's Feed socket)
  The app's hellos go to the address of the last beacon it saw (the emulator shows the host as 10.0.2.2) port 47312, so we listen
  on host UDP 47312 and send everything from that socket to 127.0.0.1:47313.

  feed_replay.py --tiles real_tiles_dir --scenario cruise|overpass|right-turn|left-turn|gps-stale-brake [--scene NAME]
                 [--seconds 30] [--shot-at 20] [--send 127.0.0.1:47313] [--list] [--dry]
The path is built from the decoded tiles so the car drives on real roads; the interesting moment falls at --shot-at seconds.
"""
import argparse, base64, json, math, os, socket, struct, sys, time, zlib

PORT = 47312
Z = 1 << 14
TILE_CHUNK = 1000
ROUTE_CHUNK = 50
EARTH = 40075016.686


def mpt(lat):  # metres per zoom-14 tile
  return EARTH * math.cos(math.radians(lat)) / Z


def tile_to_ll(x, y):  # tile coordinates (fractional) -> lat, lon
  lon = x / Z * 360 - 180
  lat = math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y / Z))))
  return lat, lon


def ll_to_tile(lat, lon):
  x = (lon + 180) / 360 * Z
  y = (1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2 * Z
  return x, y


def decode_tile(x, y, raw):
  """road_tiles format 1..6 (Feed.decode), roads only: list of dicts cls, bridge, layer, oneway, name, pts (tile coords)."""
  assert raw[:4] == b'SPRT', 'not a road tile'
  version, classes = raw[4], raw[5]
  b = zlib.decompress(raw[6:])
  o = 0
  table = []
  if version >= 2:
    n, = struct.unpack_from('<H', b, o); o += 2
    for _ in range(n):
      ln = b[o]; o += 1
      table.append(b[o:o + ln].decode('utf-8', 'replace')); o += ln
  lines = []
  for _ in range(classes):
    cls = b[o]; o += 1
    nl, total = struct.unpack_from('<II', b, o); o += 8
    lens = struct.unpack_from('<%dH' % nl, b, o); o += 2 * nl
    names = [None] * nl
    if version >= 2:
      ks = struct.unpack_from('<%dH' % nl, b, o); o += 2 * nl
      names = [table[k - 1] if k else None for k in ks]
    bridge = [False] * nl
    oneway = [False] * nl
    layer = [0] * nl
    if version >= 3:
      for i in range(nl):
        f = b[o]; o += 1
        bridge[i] = bool(f & 1)
        oneway[i] = bool(f & 4)
      if version >= 5:
        layer = list(struct.unpack_from('<%db' % nl, b, o)); o += nl
        o += nl  # lanes
    pts = []
    ax = ay = 0
    for _ in range(total):
      dx, dy = struct.unpack_from('<ii', b, o); o += 8
      ax += dx; ay += dy
      pts.append((x + ax / 4096.0, y + ay / 4096.0))
    k = 0
    for i in range(nl):
      lines.append({'cls': cls, 'bridge': bridge[i], 'layer': layer[i], 'oneway': oneway[i], 'name': names[i], 'pts': pts[k:k + lens[i]]})
      k += lens[i]
    # (signals, walks and rails follow in the file; not needed here)
  return lines


class World:
  def __init__(self, tiles_dir, scene):
    self.dir = tiles_dir
    self.index = json.load(open(os.path.join(tiles_dir, 'index.json')))
    self.scene = next((s for s in self.index if scene is None or scene.lower() in s['name'].lower()), self.index[0])
    self.raw = {}
    self.lines = []
    for key in self.scene['tiles']:
      x, y = (int(v) for v in key.split('/'))
      p = os.path.join(tiles_dir, '%d_%d.bin' % (x, y))
      if not os.path.exists(p):
        continue
      self.raw[key] = open(p, 'rb').read()
      self.lines += decode_tile(x, y, self.raw[key])
    self.lat0, self.lon0 = self.scene['lat'], self.scene['lon']
    self.m = mpt(self.lat0)
    for ln in self.lines:  # metres, x east, y south
      ln['xy'] = [(px * self.m, py * self.m) for px, py in ln['pts']]
      ln['len'] = sum(math.dist(ln['xy'][i], ln['xy'][i + 1]) for i in range(len(ln['xy']) - 1))

  def ll(self, x, y):
    return tile_to_ll(x / self.m, y / self.m)


def heading(p, q):  # compass degrees of p -> q (x east, y south)
  return math.degrees(math.atan2(q[0] - p[0], -(q[1] - p[1]))) % 360


def angdiff(a, b):  # signed b - a, degrees in -180..180 (+ = right turn)
  return (b - a + 180) % 360 - 180


def join_ok(pt, line_end, direction_vec, other_vec, join_m=4.0, join_deg=35.0):
  if math.dist(pt, line_end) > join_m:
    return False
  na, nb = math.hypot(*direction_vec), math.hypot(*other_vec)
  if na < 1e-9 or nb < 1e-9:
    return False
  c = (direction_vec[0] * other_vec[0] + direction_vec[1] * other_vec[1]) / (na * nb)
  return math.degrees(math.acos(max(-1, min(1, c)))) < join_deg


def extend(world, pts, tail, limit_m, used):
  """pts extended at the tail (or the head) with lines that continue it, up to limit_m of added length (RealRender.chain)."""
  pts = list(pts)
  added = 0.0
  while added < limit_m:
    e, p = (pts[-1], pts[-2]) if tail else (pts[0], pts[1])
    d = (e[0] - p[0], e[1] - p[1])
    best, best_ang, from_start = None, 35.0, True
    for ln in world.lines:
      if id(ln) in used or ln['cls'] > 3 or len(ln['xy']) < 2:
        continue
      for side in (0, 1):
        a = ln['xy'][0] if side == 0 else ln['xy'][-1]
        bb = ln['xy'][1] if side == 0 else ln['xy'][-2]
        if math.dist(a, e) > 4.0:
          continue
        u = (bb[0] - a[0], bb[1] - a[1])
        n = math.hypot(*d) * math.hypot(*u)
        if n < 1e-9:
          continue
        ang = math.degrees(math.acos(max(-1, min(1, (d[0] * u[0] + d[1] * u[1]) / n))))
        if ang < best_ang:
          best, best_ang, from_start = ln, ang, side == 0
    if best is None:
      break
    used.add(id(best))
    seq = best['xy'] if from_start else best['xy'][::-1]
    added += best['len']
    if tail:
      pts += seq[1:]
    else:
      pts = list(reversed(seq[1:])) + pts
  return pts


class Path:
  """A polyline in metres with arc-length lookups."""

  def __init__(self, pts):
    self.pts = pts
    self.cum = [0.0]
    for i in range(1, len(pts)):
      self.cum.append(self.cum[-1] + math.dist(pts[i - 1], pts[i]))
    self.length = self.cum[-1]

  def at(self, s):
    s = max(0.0, min(self.length, s))
    lo, hi = 0, len(self.pts) - 1
    while hi - lo > 1:
      mid = (lo + hi) // 2
      if self.cum[mid] <= s:
        lo = mid
      else:
        hi = mid
    seg = self.cum[hi] - self.cum[lo]
    t = 0 if seg <= 0 else (s - self.cum[lo]) / seg
    p = (self.pts[lo][0] + (self.pts[hi][0] - self.pts[lo][0]) * t, self.pts[lo][1] + (self.pts[hi][1] - self.pts[lo][1]) * t)
    # heading smoothed over 12 m ahead of the point (the segment's own bearing is steppy at vertices)
    q = self.pts[hi] if s + 12 >= self.length else self.at_xy(s + 12)
    return p, heading(p, q)

  def at_xy(self, s):
    s = min(self.length, s)
    lo, hi = 0, len(self.pts) - 1
    while hi - lo > 1:
      mid = (lo + hi) // 2
      if self.cum[mid] <= s:
        lo = mid
      else:
        hi = mid
    seg = self.cum[hi] - self.cum[lo]
    t = 0 if seg <= 0 else (s - self.cum[lo]) / seg
    return (self.pts[lo][0] + (self.pts[hi][0] - self.pts[lo][0]) * t, self.pts[lo][1] + (self.pts[hi][1] - self.pts[lo][1]) * t)

  def project(self, p):
    best, bs = 1e18, 0.0
    for i in range(len(self.pts) - 1):
      a, b = self.pts[i], self.pts[i + 1]
      sx, sy = b[0] - a[0], b[1] - a[1]
      l2 = sx * sx + sy * sy
      t = 0 if l2 <= 0 else max(0, min(1, ((p[0] - a[0]) * sx + (p[1] - a[1]) * sy) / l2))
      d = math.hypot(a[0] + sx * t - p[0], a[1] + sy * t - p[1])
      if d < best:
        best, bs = d, self.cum[i] + math.sqrt(l2) * t
    return bs


def find_cruise(world):
  best = None
  for ln in world.lines:
    if ln['cls'] <= 1 and len(ln['xy']) >= 2:
      pts = extend(world, extend(world, ln['xy'], True, 1500, {id(ln)}), False, 1500, {id(ln)})
      p = Path(pts)
      if best is None or p.length > best.length:
        best = p
  if best is None or best.length < 400:
    best = max((Path(extend(world, ln['xy'], True, 1500, {id(ln)})) for ln in world.lines if ln['cls'] <= 3), key=lambda p: p.length)
  return best


def seg_cross(a, b, c, d):
  r = (b[0] - a[0], b[1] - a[1]); s = (d[0] - c[0], d[1] - c[1])
  den = r[0] * s[1] - r[1] * s[0]
  if abs(den) < 1e-9:
    return None
  q = (c[0] - a[0], c[1] - a[1])
  ta = (q[0] * s[1] - q[1] * s[0]) / den
  tb = (q[0] * r[1] - q[1] * r[0]) / den
  if 0 <= ta <= 1 and 0 <= tb <= 1:
    return (a[0] + r[0] * ta, a[1] + r[1] * ta)
  return None


def find_overpass(world, on_deck):
  """A bridge line crossing a lower line at > 40 degrees; the path is the lower road (default) or the deck, through the crossing."""
  cx, cy = world.lat0, world.lon0
  centre = ll_to_tile(cx, cy)
  centre = (centre[0] * world.m, centre[1] * world.m)
  found = []
  for d in world.lines:
    if not d['bridge']:
      continue
    for g in world.lines:
      if g is d or (g['bridge'] and g['layer'] >= d['layer']):
        continue
      for i in range(len(d['xy']) - 1):
        for j in range(len(g['xy']) - 1):
          p = seg_cross(d['xy'][i], d['xy'][i + 1], g['xy'][j], g['xy'][j + 1])
          if p is None:
            continue
          a1 = heading(d['xy'][i], d['xy'][i + 1]); a2 = heading(g['xy'][j], g['xy'][j + 1])
          ang = abs(angdiff(a1, a2)); ang = min(ang, 180 - ang)
          if ang < 40:
            continue
          found.append((math.dist(p, centre), p, d, g))
  found.sort(key=lambda t: t[0])
  for _, p, d, g in found:
    base = d if on_deck else g
    pts = extend(world, extend(world, base['xy'], True, 600, {id(base)}), False, 600, {id(base)})
    path = Path(pts)
    s = path.project(p)
    if s > 150 and path.length - s > 120:
      return path, s, d, g
  raise SystemExit('no usable overpass crossing in scene %r' % world.scene['name'])


def find_turn(world, want_right):
  """A junction where a line (extended backwards to >= 300 m) ends and another starts, turning 70..110 degrees right/left."""
  best = None
  for a in world.lines:
    if a['cls'] < 2 or a['cls'] > 4 or a['len'] < 20:
      continue
    for a_dir in (0, 1):
      if a['oneway'] and a_dir == 1:
        continue
      axy = a['xy'] if a_dir == 0 else a['xy'][::-1]
      end = axy[-1]
      for b in world.lines:
        if b is a or b['cls'] < 2 or b['cls'] > 4:
          continue
        for b_dir in (0, 1):
          if b['oneway'] and b_dir == 1:
            continue
          bxy = b['xy'] if b_dir == 0 else b['xy'][::-1]
          if math.dist(end, bxy[0]) > 3:
            continue
          h1 = heading(axy[-2], axy[-1]); h2 = heading(bxy[0], bxy[1])
          turn = angdiff(h1, h2)
          if not (70 <= abs(turn) <= 110) or (turn > 0) != want_right:
            continue
          back = extend(world, axy, False, 400, {id(a), id(b)})
          fwd = extend(world, bxy, True, 400, {id(a), id(b)})
          pa, pb = Path(back), Path(fwd)
          if pa.length < 300 or pb.length < 150:
            continue
          score = pa.length + (50 if b['name'] else 0) + (50 if a['name'] else 0)
          if best is None or score > best[0]:
            best = (score, back, fwd, a, b, turn)
  if best is None:
    raise SystemExit('no %s turn junction in scene %r' % ('right' if want_right else 'left', world.scene['name']))
  return best


def b64chunks(kind, key, raw, n_extra=None):
  parts = [base64.b64encode(raw[i:i + TILE_CHUNK]).decode() for i in range(0, len(raw), TILE_CHUNK)]
  return [json.dumps({'v': 1, 't': kind, 'k': key, 'i': i, 'n': len(parts), 'b': p}, separators=(',', ':')).encode() for i, p in enumerate(parts)]


class Replay:
  def __init__(self, a):
    self.a = a
    self.world = World(a.tiles, a.scene)
    w = self.world
    self.route_pts = None
    self.nav = None
    self.flags = {}
    self.mode = 'exp'
    self.speed = 20.0
    sc = a.scenario
    shot = a.shot_at
    if sc == 'cruise':
      path = find_cruise(w)
      self.speed = 29.0
      self.s0 = 0.0
      self.path = path
      self.desc = 'cruise on %.0f m of class<=1 road' % path.length
      self.event = None
    elif sc == 'overpass':
      path, s, d, g = find_overpass(w, on_deck=a.deck)
      self.path = path
      self.speed = 20.0
      self.s0 = s - 70 - self.speed * shot  # at --shot-at the car is 70 m short of the crossing
      self.desc = 'overpass approach on the %s (deck %r layer %d over %r) crossing at s=%.0f of %.0f m' % (
          'deck' if a.deck else 'lower road', d['name'], d['layer'], g['name'], s, path.length)
      self.event = s
      if self.s0 < 0:
        self.speed = max(5.0, (s - 70) / shot); self.s0 = 0.0
    elif sc in ('right-turn', 'left-turn'):
      score, back, fwd, la, lb, turn = find_turn(w, sc == 'right-turn')
      pts = back + fwd[1:]
      self.path = Path(pts)
      self.junction = Path(back).length
      self.speed = 11.0
      self.s0 = self.junction - 70 - self.speed * shot  # 70 m short of the junction at --shot-at
      if self.s0 < 0:
        self.speed = max(4.0, (self.junction - 70) / shot); self.s0 = 0.0
      road = lb['name'] or 'the cross street'
      self.turn = {'type': 'turn', 'modifier': 'right' if turn > 0 else 'left', 'exit': 0, 'degrees': 0, 'left': False,
                   'text': 'Turn %s onto %s' % ('right' if turn > 0 else 'left', road), 'road': road, 'ref': ''}
      self.desc = '%s at s=%.0f of %.0f m: %r -> %r, %.0f degrees' % (sc, self.junction, self.path.length, la['name'], lb['name'], turn)
      self.event = self.junction
    elif sc == 'gps-stale-brake':
      path = find_cruise(w)
      self.path = path
      self.speed = 18.0
      self.s0 = 20.0
      self.desc = 'drives 12 s, then stands braking with a 1 s old fix (age 1.0, b=1), no new fix after'
      self.event = None
    else:
      raise SystemExit('unknown scenario ' + sc)
    # the route: a fixed id, the whole path from the car's start (turn scenarios and the overpass drive "to a destination")
    if sc != 'cruise' and sc != 'gps-stale-brake':
      self.route_ll = self.resample(self.path, 12.0)
    elif sc == 'gps-stale-brake':
      self.route_ll = self.resample(self.path, 12.0)
    else:
      self.route_ll = None
    self.sock = None

  def resample(self, path, step):
    n = max(2, int(path.length / step) + 1)
    n = min(n, 500)
    step = path.length / (n - 1)
    out = []
    for i in range(n):
      x, y = path.at_xy(i * step)
      lat, lon = self.world.ll(x, y)
      out.append([round(lat, 7), round(lon, 7)])
    return out

  def state(self, s):
    nav = None
    if self.a.scenario in ('right-turn', 'left-turn'):
      d = max(0.0, self.junction - s)
      nav = dict(self.turn, distance=round(d, 1), remaining=round(self.path.length - s), duration=round((self.path.length - s) / self.speed))
      nav['then'] = None
    elif self.route_ll is not None:
      nav = {'type': 'continue', 'modifier': 'straight', 'distance': round(max(0, self.path.length - s), 1), 'exit': 0, 'degrees': 0,
             'left': False, 'text': 'Continue', 'road': '', 'ref': '', 'remaining': round(self.path.length - s),
             'duration': round((self.path.length - s) / self.speed)}
    st = {'v': 1, 't': 's', 'mode': self.mode, 'metric': False, 'nav': nav, 'limit': 29.0 if self.a.scenario == 'cruise' else 20.1,
          'fl': 1}
    st.update(self.flags)
    return st

  def pose(self, s, age=0.0, brake=False):
    (x, y), hd = self.path.at(s)
    lat, lon = self.world.ll(x, y)
    spd = self.speed if not brake else 0.0
    m = {'v': 1, 't': 'p', 'lat': round(lat, 7), 'lon': round(lon, 7), 'hdg': round(hd, 1), 'spd': round(spd, 2), 'age': round(age, 3)}
    if brake:
      m['b'] = 1
    return m

  def route_msgs(self):
    pts = self.route_ll
    starts = list(range(0, len(pts), ROUTE_CHUNK))
    return [json.dumps({'v': 1, 't': 'r', 'id': 4242, 'i': k, 'n': len(starts), 'pts': pts[st:st + ROUTE_CHUNK]}, separators=(',', ':')).encode()
            for k, st in enumerate(starts)]

  def run(self):
    a = self.a
    host, port = a.send.split(':')
    dest = (host, int(port))
    rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    rx.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    rx.bind(('0.0.0.0', PORT))
    rx.setblocking(False)
    have = None
    tiles_sent = {}   # key -> time sent
    queue = []
    t0 = time.monotonic()
    last_b = last_s = last_r = -1e9
    n = 0
    hellos = 0
    print('scenario %s: %s; speed %.1f m/s, start s=%.0f, %.0f s' % (a.scenario, self.desc, self.speed, self.s0, a.seconds), flush=True)
    sent_state_key = None
    tick = 0
    while True:
      now = time.monotonic()
      t = now - t0
      if t > a.seconds:
        break
      try:
        while True:
          data, _ = rx.recvfrom(4096)
          try:
            m = json.loads(data)
          except ValueError:
            continue
          if m.get('t') == 'h':
            hellos += 1
            have = set(m.get('have', []))
        # no more datagrams
      except BlockingIOError:
        pass
      if now - last_b >= 1.0:
        self.sock_send(dest, json.dumps({'v': 1, 't': 'b', 'port': PORT}, separators=(',', ':')).encode()); last_b = now
      # which position: moving until the gps-stale event, then stopped braking
      if a.scenario == 'gps-stale-brake':
        stop_t = 12.0
        s = self.s0 + self.speed * min(t, stop_t)
        stale = t > stop_t
      else:
        s = self.s0 + self.speed * t
        stale = False
      if a.scenario == 'gps-stale-brake' and stale:
        self.flags = {'b': 1}
      st = self.state(s)
      key = json.dumps({k: v for k, v in st.items() if k != 'nav'}, sort_keys=True) + str(st['nav'] and (st['nav'].get('type'), st['nav'].get('modifier')))
      if now - last_s >= 1.0 or key != sent_state_key:
        self.sock_send(dest, json.dumps(st, separators=(',', ':')).encode()); last_s = now; sent_state_key = key
      if self.route_ll is not None and now - last_r >= 5.0:
        for m in self.route_msgs():
          self.sock_send(dest, m)
        last_r = now
      if have is not None:   # tiles the app lacks, resent after 3 s; 20 datagrams per 50 ms tick like hu_feed
        if not queue:
          for key2, raw in self.world.raw.items():
            if key2 not in have and now - tiles_sent.get(key2, -1e9) > 3.0:
              queue += b64chunks('m', key2, raw)
              tiles_sent[key2] = now
              break
        for m in queue[:20]:
          self.sock_send(dest, m)
        del queue[:20]
      if stale:
        # stopped, braking, the GPS fix as old as hu_feed's carry() lets it get (age 1.0 s): poses keep coming at 20 Hz
        self.sock_send(dest, json.dumps(self.pose(self.s0 + self.speed * 12.0, age=1.0, brake=True), separators=(',', ':')).encode())
      else:
        self.sock_send(dest, json.dumps(self.pose(s), separators=(',', ':')).encode())
      tick += 1
      n += 1
      time.sleep(max(0.0, t0 + tick * 0.05 - time.monotonic()))
    print('done: %d ticks, %d hellos heard, tiles sent %s' % (n, hellos, sorted(tiles_sent)), flush=True)

  def sock_send(self, dest, data):
    if self.a.dry:
      return
    if self.sock is None:
      self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    self.sock.sendto(data, dest)


def main():
  ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
  ap.add_argument('--tiles', required=True, help='dir with index.json and <x>_<y>.bin (desktop/fetch_real_tiles.py layout)')
  ap.add_argument('--scenario', default='cruise', choices=['cruise', 'overpass', 'right-turn', 'left-turn', 'gps-stale-brake'])
  ap.add_argument('--scene', default=None, help='substring of a name in index.json (default: the first scene that has the feature)')
  ap.add_argument('--seconds', type=float, default=30.0)
  ap.add_argument('--shot-at', type=float, default=20.0, help='when (s after start) the interesting moment is placed')
  ap.add_argument('--send', default='127.0.0.1:47313', help='host:port the guest port 47312 is redirected to')
  ap.add_argument('--deck', action='store_true', help='overpass: drive on the deck instead of the road under it')
  ap.add_argument('--dry', action='store_true', help='plan only, send nothing (still runs in real time for --seconds)')
  ap.add_argument('--list', action='store_true', help='list the scenes and exit')
  a = ap.parse_args()
  if a.list:
    for s in json.load(open(os.path.join(a.tiles, 'index.json'))):
      print(s['name'])
    return
  Replay(a).run()


if __name__ == '__main__':
  main()
