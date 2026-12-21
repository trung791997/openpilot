#!/usr/bin/env python3
"""
Unified Mac mock HU control bridge (:5289) for ClusterCast / WaaTune / Google DHU testing.

Matches waa_bridge's WaaService.java HTTP control contract on :5289:
  GET  /health                              -> full HU health key=value report
  GET  /cluster                             -> mode=map|cielo|cast|stock + bar=bubbles|bar|off
  POST /cluster?mode=...&bar=...            -> updates cluster mode (optionally pushes to emulator)
  GET  /tune                                -> fps, dpi, vtime
  POST /tune?dpi=<0..999>&fps=<30|60>&vtime=<0|1> -> updates DHU .ini (+ optional restart)
  GET  /switch                              -> switch status
  POST /switch?to=phone|starport            -> simulated source switch response

Use --emu-serial emulator-5554 to also mirror /cluster changes into the emulator's
/data/local/tmp/cluster_mode.properties file.
"""

import argparse
import configparser
import os
import subprocess
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

DEFAULT_INI = "/tmp/aa_18_3/civic_800x480.ini"
DEFAULT_RUN_SCRIPT = "/tmp/aa_18_3/run_dhu.command"
DEFAULT_ADB = os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")
DEFAULT_SERIAL = "RFCN90QFDEX"
STOCK_DPI = 160
VALID_MODES = ("map", "cielo", "cast", "stock")
VALID_BARS = ("bubbles", "bar", "off")


def read_config(ini_path, vtime=1):
  cfg = configparser.ConfigParser()
  cfg.optionxform = str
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
      "vtime": vtime,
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


def push_cluster_props(adb_bin, emu_serial, mode, bar):
  if not emu_serial:
    return
  cmd = f"printf 'mode={mode}\\nbar={bar}\\n' > /data/local/tmp/cluster_mode.properties"
  subprocess.run([adb_bin, "-s", emu_serial, "shell", cmd],
                 check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def restart_dhu(adb_bin, serial, run_script):
  subprocess.run([adb_bin, "-s", serial, "forward", "tcp:5277", "tcp:5277"],
                 check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
  subprocess.run(["pkill", "-f", "desktop-head-unit"],
                 check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
  time.sleep(0.5)
  if os.path.isfile(run_script):
    subprocess.Popen(["open", "-a", "Terminal", run_script],
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def make_handler(ini_path, adb_bin, serial, run_script, no_restart, emu_serial):
  state = {
      "vtime": int(os.environ.get("WAA_TUNE_VTIME", "1")),
      "mode": "map",
      "bar": "bar",
      "active_source": "phone",
  }

  class HuBridgeHandler(BaseHTTPRequestHandler):
    def _send(self, code, body):
      data = body.encode("utf-8")
      self.send_response(code)
      self.send_header("Content-Type", "text/plain; charset=utf-8")
      self.send_header("Content-Length", str(len(data)))
      self.send_header("Connection", "close")
      self.end_headers()
      self.wfile.write(data)

    def _format_tune(self, vals):
      return (
          f"# DHU tune bridge ({ini_path})\n"
          f"fps={vals['fps']}\n"
          f"dpi={vals['dpi']}\n"
          f"vtime={state['vtime']}\n"
      )

    def _format_cluster(self):
      return (
          "# Mock HU cluster mode\n"
          f"mode={state['mode']}\n"
          f"bar={state['bar']}\n"
      )

    def _format_health(self):
      vals = read_config(ini_path, state["vtime"])
      return (
          "ap_ip=10.0.2.2\n"
          "ap_up=1\n"
          "bt_adapter=ON\n"
          "bluetoothd_pid=1234\n"
          "rfcomm_registered=1\n"
          "bonded_count=1\n"
          "aa_tcp_listening=1\n"
          "aa_tcp_client=1\n"
          "waa_gal_sock=1\n"
          "waa_state_sock=1\n"
          "climate_sock=1\n"
          "climate_conn=1\n"
          "cstream_sock=1\n"
          f"cluster_mode={state['mode']}\n"
          f"bar_mode={state['bar']}\n"
          f"fps={vals['fps']}\n"
          f"dpi={vals['dpi']}\n"
          f"vtime={state['vtime']}\n"
          "switch_kill=0\n"
          "comma_ip=none\n"
      )

    def do_GET(self):
      path = urlparse(self.path).path
      if path == "/tune":
        self._send(200, self._format_tune(read_config(ini_path, state["vtime"])))
      elif path == "/cluster":
        self._send(200, self._format_cluster())
      elif path == "/health":
        self._send(200, self._format_health())
      elif path == "/switch":
        self._send(200, "ok=1\nkill=0\nphone=..:EM:U1\ncomma_ip=none\nbusy=0\n"
                   f"active={state['active_source']}\n")
      else:
        self._send(404, "not found\n")

    def do_POST(self):
      parsed = urlparse(self.path)
      qs = parse_qs(parsed.query)
      if parsed.path == "/tune":
        vals = read_config(ini_path, state["vtime"])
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
        print(f"[hu-bridge] /tune dpi={effective_dpi} (req={vals['dpi']}) fps={vals['fps']} vtime={state['vtime']}", flush=True)
        if not no_restart:
          restart_dhu(adb_bin, serial, run_script)
        self._send(200, self._format_tune(vals))
      elif parsed.path == "/cluster":
        if "mode" in qs:
          m = qs["mode"][0].strip().lower()
          if m in VALID_MODES:
            state["mode"] = m
        if "bar" in qs:
          b = qs["bar"][0].strip().lower()
          if b in VALID_BARS:
            state["bar"] = b
        push_cluster_props(adb_bin, emu_serial, state["mode"], state["bar"])
        print(f"[hu-bridge] /cluster mode={state['mode']} bar={state['bar']}", flush=True)
        self._send(200, self._format_cluster())
      elif parsed.path == "/switch":
        to = qs.get("to", [""])[0].strip().lower()
        if to not in ("phone", "starport"):
          self._send(400, "usage: POST /switch?to=phone|starport\n")
          return
        state["active_source"] = to
        print(f"[hu-bridge] /switch -> {to}", flush=True)
        msg = "Phone: ok (mock DHU)" if to == "phone" else "StarPort: started (mock DHU)"
        self._send(200, msg + "\n")
      else:
        self._send(404, "not found\n")

    def log_message(self, fmt, *args):
      print(f"[hu-bridge] {self.address_string()} {fmt % args}", flush=True)

  return HuBridgeHandler


def main():
  p = argparse.ArgumentParser(description="Mock HU Control Bridge (:5289) for ClusterCast & Google DHU")
  p.add_argument("--bind", default="0.0.0.0")
  p.add_argument("--port", type=int, default=5289)
  p.add_argument("--ini", default=DEFAULT_INI)
  p.add_argument("--adb", default=DEFAULT_ADB)
  p.add_argument("--serial", default=DEFAULT_SERIAL)
  p.add_argument("--emu-serial", default="", help="Optional emulator-* serial to sync cluster_mode.properties")
  p.add_argument("--run-script", default=DEFAULT_RUN_SCRIPT)
  p.add_argument("--no-restart", action="store_true", help="Update .ini only without restarting DHU")
  args = p.parse_args()

  server = ThreadingHTTPServer(
      (args.bind, args.port),
      make_handler(args.ini, args.adb, args.serial, args.run_script, args.no_restart, args.emu_serial))
  print(f"[hu-bridge] listening on {args.bind}:{args.port} -> {args.ini}", flush=True)
  print("[hu-bridge] endpoints: /health /cluster /tune /switch (emulator host: 10.0.2.2:5289)", flush=True)
  server.serve_forever()


if __name__ == "__main__":
  main()
