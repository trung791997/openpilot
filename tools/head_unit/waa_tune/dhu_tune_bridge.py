#!/usr/bin/env python3
"""
Local Mac bridge so WaaTunePhone (inside Android emulator at 10.0.2.2:5299
or on a phone via Mac LAN/Tailscale IP:5299) can adjust Google's Android Auto
Desktop Head Unit (DHU) settings live.

Contract matches tools/head_unit/waa_tune/TuneServer.java:
  GET  /tune
  POST /tune?dpi=<0..999>&fps=<30|60>&vtime=<0|1>

Updates /tmp/aa_18_3/civic_800x480.ini (dpi=0 -> 160 stock), refreshes
`adb -s RFCN90QFDEX forward tcp:5277 tcp:5277`, and restarts desktop-head-unit.
"""

import argparse
import configparser
import os
import subprocess
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlparse

DEFAULT_INI = "/tmp/aa_18_3/civic_800x480.ini"
DEFAULT_RUN_SCRIPT = "/tmp/aa_18_3/run_dhu.command"
DEFAULT_ADB = "/opt/homebrew/bin/adb"
DEFAULT_SERIAL = "RFCN90QFDEX"
STOCK_DPI = 160


def read_config(ini_path):
  cfg = configparser.ConfigParser()
  cfg.optionxform = str  # preserve case
  if os.path.isfile(ini_path):
    cfg.read(ini_path)
  if "general" not in cfg:
    cfg["general"] = {}
  raw_dpi = int(cfg["general"].get("dpi", str(STOCK_DPI)).strip() or STOCK_DPI)
  fps = int(cfg["general"].get("framerate", "60").strip() or "60")
  if fps not in (30, 60):
    fps = 60
  return {
      "fps": fps,
      "dpi": 0 if raw_dpi == STOCK_DPI else raw_dpi,
      "vtime": int(os.environ.get("WAA_TUNE_VTIME", "1")),
  }


def write_ini(ini_path, fps, dpi):
  cfg = configparser.ConfigParser()
  cfg.optionxform = str
  if os.path.isfile(ini_path):
    cfg.read(ini_path)
  if "general" not in cfg:
    cfg["general"] = {}
  effective_dpi = STOCK_DPI if dpi == 0 else dpi
  cfg["general"]["dpi"] = str(effective_dpi)
  cfg["general"]["framerate"] = str(fps)
  os.makedirs(os.path.dirname(ini_path) or ".", exist_ok=True)
  tmp = ini_path + ".tmp"
  with open(tmp, "w", encoding="utf-8") as f:
    cfg.write(f)
  os.replace(tmp, ini_path)
  return effective_dpi


def restart_dhu(adb_bin, serial, run_script):
  subprocess.run([adb_bin, "-s", serial, "forward", "tcp:5277", "tcp:5277"],
                 check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
  subprocess.run(["pkill", "-f", "desktop-head-unit"],
                 check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
  time.sleep(0.5)
  if os.path.isfile(run_script):
    subprocess.Popen(["open", "-a", "Terminal", run_script],
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def make_handler(ini_path, adb_bin, serial, run_script, no_restart):
  state = {"vtime": 1}

  class TuneHandler(BaseHTTPRequestHandler):
    def _send(self, code, body):
      data = body.encode("utf-8")
      self.send_response(code)
      self.send_header("Content-Type", "text/plain; charset=utf-8")
      self.send_header("Content-Length", str(len(data)))
      self.send_header("Connection", "close")
      self.end_headers()
      self.wfile.write(data)

    def _format(self, vals):
      return (
          "# DHU tune bridge (" + ini_path + ")\n"
          f"fps={vals['fps']}\n"
          f"dpi={vals['dpi']}\n"
          f"vtime={state['vtime']}\n"
      )

    def do_GET(self):
      if urlparse(self.path).path != "/tune":
        self._send(404, "not found\n")
        return
      vals = read_config(ini_path)
      self._send(200, self._format(vals))

    def do_POST(self):
      parsed = urlparse(self.path)
      if parsed.path != "/tune":
        self._send(404, "not found\n")
        return
      qs = parse_qs(parsed.query)
      vals = read_config(ini_path)
      try:
        if "dpi" in qs:
          d = int(qs["dpi"][0].strip())
          if 0 <= d < 1000:
            vals["dpi"] = d
        if "fps" in qs:
          f = int(qs["fps"][0].strip())
          if f in (30, 60):
            vals["fps"] = f
        if "vtime" in qs:
          state["vtime"] = 0 if qs["vtime"][0].strip() == "0" else 1
      except ValueError as e:
        self._send(400, f"error={e}\n")
        return

      effective_dpi = write_ini(ini_path, vals["fps"], vals["dpi"])
      print(f"[dhu-bridge] updated {ini_path}: dpi={effective_dpi} (req={vals['dpi']}), fps={vals['fps']}, vtime={state['vtime']}", flush=True)
      if not no_restart:
        restart_dhu(adb_bin, serial, run_script)
      self._send(200, self._format(vals))

    def log_message(self, fmt, *args):
      print(f"[dhu-bridge] {self.address_string()} {fmt % args}", flush=True)

  return TuneHandler


def main():
  p = argparse.ArgumentParser(description="Bridge WaaTunePhone HTTP API (:5299) to Google DHU")
  p.add_argument("--bind", default="0.0.0.0")
  p.add_argument("--port", type=int, default=5299)
  p.add_argument("--ini", default=DEFAULT_INI)
  p.add_argument("--adb", default=DEFAULT_ADB)
  p.add_argument("--serial", default=DEFAULT_SERIAL)
  p.add_argument("--run-script", default=DEFAULT_RUN_SCRIPT)
  p.add_argument("--no-restart", action="store_true", help="Update .ini only without restarting DHU")
  args = p.parse_args()

  server = HTTPServer((args.bind, args.port),
                      make_handler(args.ini, args.adb, args.serial, args.run_script, args.no_restart))
  print(f"[dhu-bridge] listening on {args.bind}:{args.port} -> {args.ini}", flush=True)
  print("[dhu-bridge] from Android emulator use host 10.0.2.2:5299", flush=True)
  server.serve_forever()


if __name__ == "__main__":
  main()
