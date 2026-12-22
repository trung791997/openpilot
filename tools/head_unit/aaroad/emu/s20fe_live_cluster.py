#!/usr/bin/env python3
"""Live Galaxy S20 FE -> aaroad Feed UDP bridge (port 47312, forwarded via 127.0.0.1:47313).

Reads live Now Playing metadata from `adb shell dumpsys media_session` and live
Google Maps turn-by-turn navigation from `adb shell dumpsys notification --noredact`,
optionally crops real album art from the live DHU 800x480 screenshot via ffmpeg,
and sends Feed v1 's' (state) + 'a' (cover) UDP datagrams at 2 Hz.
"""
import argparse
import base64
import json
import os
import re
import socket
import subprocess
import time
import zlib

DEFAULT_ADB = os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")
FFMPEG = "/opt/homebrew/bin/ffmpeg"
DIST_RE = re.compile(r"(\d+(?:\.\d+)?)\s*(ft|mi|m|km)\b", re.IGNORECASE)
MIN_RE = re.compile(r"(\d+)\s*min\b", re.IGNORECASE)
HR_MIN_RE = re.compile(r"(\d+)\s*hr?\s*(\d+)?\s*m(?:in)?\b", re.IGNORECASE)
REM_DIST_RE = re.compile(r"(\d+(?:\.\d+)?)\s*(mi|km)\b", re.IGNORECASE)
STR_VAL_RE = re.compile(r"(?:SpannableString|String)\s*\((.*)\)\s*$")
MANEUVER_PREFIX_RE = re.compile(
    r"^(?:turn\s+(?:slight\s+|sharp\s+)?(?:left|right)|"
    r"keep\s+(?:left|right)|bear\s+(?:left|right)|"
    r"merge(?:\s+(?:left|right))?|continue(?:\s+straight)?|"
    r"head\s+(?:north|south|east|west|northeast|northwest|southeast|southwest)|"
    r"take\s+(?:the\s+)?exit(?:\s+\w+)?|"
    r"exit(?:\s+(?:left|right))?|"
    r"make\s+a\s+u-?turn|go\s+straight)"
    r"\s*(?:onto|on|toward|towards|for)?\s*",
    re.IGNORECASE,
)


def adb_shell(adb_bin, serial, cmd):
  res = subprocess.run(
      [adb_bin, "-s", serial, "shell", cmd],
      capture_output=True,
      text=True,
      timeout=8,
      check=False,
  )
  return res.stdout or ""


def parse_media_session(text):
  """Return dict(title, artist, album, source, status, pos_ms) or None."""
  sessions = []
  cur = None
  for raw in text.splitlines():
    line = raw.strip()
    if line.startswith("package="):
      if cur:
        sessions.append(cur)
      cur = {
          "source": line.split("=", 1)[1].strip(),
          "active": False,
          "state": "",
          "pos_ms": 0,
          "title": "",
          "artist": "",
          "album": "",
      }
      continue
    if cur is None:
      continue
    if line == "active=true":
      cur["active"] = True
    elif line.startswith("state=PlaybackState"):
      sm = re.search(r"state=([A-Z_]+)\(", line)
      pm = re.search(r"position=(-?\d+)", line)
      if sm:
        cur["state"] = sm.group(1)
      if pm:
        cur["pos_ms"] = max(0, int(pm.group(1)))
    elif "description=" in line and line.startswith("metadata:"):
      desc = line.split("description=", 1)[1].strip()
      parts = [p.strip() for p in desc.split(",")]
      if parts and parts[0] and parts[0] != "null":
        cur["title"] = parts[0]
      if len(parts) > 1 and parts[1] != "null":
        cur["artist"] = parts[1]
      if len(parts) > 2 and parts[2] != "null":
        cur["album"] = parts[2]
  if cur:
    sessions.append(cur)

  def score(s):
    if not s["title"]:
      return -1
    sc = 0
    if s["state"] == "PLAYING":
      sc += 10
    elif s["state"] == "PAUSED":
      sc += 4
    if s["active"]:
      sc += 5
    if "spotify" in s["source"]:
      sc += 3
    return sc

  best = max(sessions, key=score) if sessions else None
  if not best or score(best) < 1:
    return None
  return {
      "title": best["title"],
      "artist": best["artist"],
      "album": best["album"],
      "source": best["source"],
      "status": "playing" if best["state"] == "PLAYING" else "paused",
      "pos_ms": best["pos_ms"],
  }


def unwrap_notif_val(val):
  v = val.strip()
  if v == "null":
    return ""
  m = STR_VAL_RE.match(v)
  return m.group(1).strip() if m else v


def to_meters(num, unit):
  u = unit.lower()
  if u == "mi":
    return num * 1609.344
  if u == "ft":
    return num / 3.28084
  if u == "km":
    return num * 1000.0
  return num


def map_maneuver(text):
  t = (text or "").lower()
  if "u-turn" in t or "uturn" in t:
    return ("turn", "uturn")
  if "roundabout" in t:
    return ("roundabout", "right")
  if "slight right" in t or "keep right" in t or "bear right" in t:
    return ("turn", "slight right")
  if "slight left" in t or "keep left" in t or "bear left" in t:
    return ("turn", "slight left")
  if "sharp right" in t:
    return ("turn", "sharp right")
  if "sharp left" in t:
    return ("turn", "sharp left")
  if "merge" in t:
    return ("merge", "slight right")
  if "exit" in t or "off ramp" in t:
    return ("off ramp", "slight right")
  if "right" in t:
    return ("turn", "right")
  if "left" in t:
    return ("turn", "left")
  return ("continue", "straight")


def parse_maps_notification(text):
  """Parse active Google Maps navigation notification from dumpsys notification."""
  records = []
  cur = None
  for raw in text.splitlines():
    if "NotificationRecord(" in raw:
      if cur:
        records.append(cur)
      cur = {"pkg": "", "category": "", "extras": {}}
      pm = re.search(r"pkg=([^\s]+)", raw)
      if pm:
        cur["pkg"] = pm.group(1)
      cm = re.search(r"category=([^\s\)]+)", raw)
      if cm:
        cur["category"] = cm.group(1)
      continue
    if cur is None:
      continue
    s = raw.strip()
    if "category=" in s and not cur["category"]:
      cm = re.search(r"category=([^\s\)]+)", s)
      if cm:
        cur["category"] = cm.group(1)
    for k in ("android.title=", "android.text=", "android.subText=", "android.bigText="):
      if s.startswith(k):
        cur["extras"][k[:-1]] = unwrap_notif_val(s[len(k):])

  if cur:
    records.append(cur)

  maps_recs = [r for r in records if r["pkg"] == "com.google.android.apps.maps"]
  # Prefer navigation category with meaningful title/text
  best = None
  for r in maps_recs:
    ex = r["extras"]
    title = ex.get("android.title", "")
    body = ex.get("android.bigText") or ex.get("android.text", "")
    if not title and not body:
      continue
    if r["category"] == "navigation" or DIST_RE.search(title) or DIST_RE.search(body):
      best = r
      break
  if not best:
    return None

  ex = best["extras"]
  title = ex.get("android.title", "")
  body = ex.get("android.bigText") or ex.get("android.text", "")
  sub = ex.get("android.subText", "")
  combined = " · ".join(p for p in (title, body, sub) if p)

  # Skip idle "Driving with Google Maps" with no distance/turn text
  if "driving with google maps" in title.lower() and not body and not sub:
    return None

  dist_m = -1.0
  dm = DIST_RE.search(title)
  if dm:
    dist_m = to_meters(float(dm.group(1)), dm.group(2))
  else:
    dm = DIST_RE.search(body)
    if dm:
      dist_m = to_meters(float(dm.group(1)), dm.group(2))

  man_src = body or title
  nav_type, nav_mod = map_maneuver(man_src + " " + title)
  road = MANEUVER_PREFIX_RE.sub("", body if body else title).strip(" -·,")
  if not road:
    road = body or title

  # Strip leading distance token from road if present
  if road:
    rm = DIST_RE.match(road)
    if rm and len(road) > rm.end():
      road = road[rm.end():].strip(" -·,")

  rem_sec = -1.0
  hm = HR_MIN_RE.search(sub) or HR_MIN_RE.search(combined)
  if hm:
    rem_sec = int(hm.group(1)) * 3600 + int(hm.group(2) or 0) * 60
  else:
    mm = MIN_RE.search(sub) or MIN_RE.search(combined)
    if mm:
      rem_sec = int(mm.group(1)) * 60

  rem_m = -1.0
  rdm = REM_DIST_RE.search(sub)
  if rdm:
    rem_m = to_meters(float(rdm.group(1)), rdm.group(2))

  if dist_m < 0 and rem_sec < 0 and not road:
    return None
  return {
      "type": nav_type,
      "modifier": nav_mod,
      "road": road,
      "text": body or title,
      "distance": dist_m if dist_m >= 0 else 0.0,
      "duration": rem_sec if rem_sec >= 0 else -1.0,
      "remaining": rem_m if rem_m >= 0 else -1.0,
      "raw_title": title,
      "raw_body": body,
      "raw_sub": sub,
  }


def crop_cover_jpeg(dhu_png, crop_expr="168:168:586:52"):
  if not dhu_png or not os.path.isfile(dhu_png):
    return None
  cmd = [
      FFMPEG, "-y", "-v", "error",
      "-i", dhu_png,
      "-vf", f"crop={crop_expr},scale=128:128",
      "-f", "image2", "-vcodec", "mjpeg", "-q:v", "3",
      "pipe:1",
  ]
  res = subprocess.run(cmd, capture_output=True, timeout=8, check=False)
  if res.returncode == 0 and res.stdout:
    return res.stdout
  return None


def send_cover_chunks(sock, addr, art_id, jpeg_bytes):
  b64 = base64.b64encode(jpeg_bytes).decode("ascii")
  chunk = 900
  parts = [b64[i:i + chunk] for i in range(0, len(b64), chunk)]
  n = len(parts)
  for i, p in enumerate(parts):
    msg = json.dumps({"v": 1, "t": "a", "id": art_id, "i": i, "n": n, "b": p}).encode("utf-8")
    sock.sendto(msg, addr)


def main():
  ap = argparse.ArgumentParser()
  ap.add_argument("--serial", default="RFCN90QFDEX")
  ap.add_argument("--udp-host", default="127.0.0.1")
  ap.add_argument("--udp-port", type=int, default=47313)
  ap.add_argument("--dhu-png", default="")
  ap.add_argument("--crop", default="168:168:586:52")
  ap.add_argument("--duration", type=float, default=6.0)
  ap.add_argument("--no-media", action="store_true")
  ap.add_argument("--limit-mph", type=float, default=0.0)
  ap.add_argument("--adb", default=DEFAULT_ADB)
  args = ap.parse_args()

  media_raw = adb_shell(args.adb, args.serial, "dumpsys media_session")
  notif_raw = adb_shell(args.adb, args.serial, "dumpsys notification --noredact")
  media = None if args.no_media else parse_media_session(media_raw)
  nav = parse_maps_notification(notif_raw)

  cover = None
  art_id = 0
  if media and args.dhu_png:
    cover = crop_cover_jpeg(args.dhu_png, args.crop)
    if cover:
      art_id = zlib.crc32(f"{media['title']}|{media['artist']}".encode("utf-8")) & 0x7FFFFFFF
      if art_id == 0:
        art_id = 1

  sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
  addr = (args.udp_host, args.udp_port)
  t0 = time.monotonic()
  sent = 0
  while True:
    elapsed = time.monotonic() - t0
    if elapsed >= args.duration:
      break
    payload = {"v": 1, "t": "s", "mode": "standby", "metric": False}
    if args.limit_mph > 0:
      payload["limit"] = round(args.limit_mph / 2.23694, 4)
    if nav:
      nav_obj = {
          "type": nav["type"],
          "modifier": nav["modifier"],
          "road": nav["road"],
          "text": nav["text"],
          "distance": round(nav["distance"], 1),
      }
      if nav["duration"] > 0:
        nav_obj["duration"] = round(nav["duration"], 1)
      if nav["remaining"] > 0:
        nav_obj["remaining"] = round(nav["remaining"], 1)
      payload["nav"] = nav_obj
    if media:
      payload["pos"] = int(media["pos_ms"] + elapsed * 1000)
      payload["media"] = {
          "title": media["title"],
          "artist": media["artist"],
          "source": media["source"],
          "status": media["status"],
          "art": art_id,
          "dur": 210000,
      }
    sock.sendto(json.dumps(payload).encode("utf-8"), addr)
    if cover and sent % 2 == 0:
      send_cover_chunks(sock, addr, art_id, cover)
    sent += 1
    time.sleep(0.5)

  print(json.dumps({
      "sent": sent,
      "cover_bytes": len(cover) if cover else 0,
      "art_id": art_id,
      "media": media,
      "nav": nav,
  }))


if __name__ == "__main__":
  main()
