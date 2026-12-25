package com.starpilot.waabridge;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;

// Manages HU wlan0 client state for two explicit modes:
//   - Driving mode (default, no waa_keep_hotspot): keeps wlan0 client disconnected via wpa_cli
//     so the non-DBS Wi-Fi chip dedicates 100% airtime to ap0 (Wireless AA). NEVER calls svc wifi disable.
//   - Debug mode (waa_keep_hotspot present): reconnects wlan0 client and ensures SSH/Tailscale run.
final class HotspotGuard {
  static final String KEEP_HOTSPOT_FILE = "/data/local/tmp/waa_keep_hotspot";
  static final int ACTION_NONE = 0;
  static final int ACTION_DISCONNECT = 1;
  static final int ACTION_RECONNECT = 2;
  private static final String WPA_CLI = "wpa_cli -p /dev/socket -i wpa_wlan0 ";
  private static final String COMMA_GW = "192.168.77.11";
  private static final String AP_SCRIPT = "/data/local/tmp/waa_ap.sh";
  private static final String HOSTAPD_PID_FILE = "/data/local/tmp/waaap/hostapd.pid";
  private static final String UDHCPD_PID_FILE = "/data/local/tmp/waaap/udhcpd.pid";
  private static final long HS_POLL_MS = 2000L;
  static final long WPA_SAFETY_POLL_MS = 30000L;
  private static final long AP_CHECK_INTERVAL_MS = 10000L;
  static final long AP_RESTART_COOLDOWN_MS = 45000L;
  static final int AP_FAIL_THRESHOLD = 2;
  private static final long HS_COMMA_CACHE_MS = 30000L;
  private static final long HS_SU_TIMEOUT_MS = 5000L;
  private static final long AP_RESTART_TIMEOUT_MS = 12000L;

  private volatile boolean running;
  private volatile Thread thread;
  private boolean dropped;
  private boolean commaOnAp;
  private boolean commaKnown;
  private long commaAt;

  void start() {
    running = true;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        try {
          runLoop();
        } catch (Throwable e) {
          WaaService.logW("waa: hotspot loop died: " + e);
        }
      }
    }, "waa-hotspot");
    t.setDaemon(true);
    thread = t;
    t.start();
  }

  void stop() {
    running = false;
    Thread t = thread;
    if (t != null) t.interrupt();
  }

  private boolean sleep(long ms) {
    try {
      Thread.sleep(ms);
      return running;
    } catch (InterruptedException e) {
      return false;
    }
  }

  private static String runSuTimeout(String cmd) {
    return runSuTimeout(cmd, HS_SU_TIMEOUT_MS);
  }

  private static String runSuTimeout(String cmd, long timeoutMs) {
    try {
      Process p = Runtime.getRuntime().exec(new String[] {"su", "-c", cmd});
      try {
        p.getOutputStream().close();
      } catch (IOException ignored) {
      }
      WaaService.LineCollector so = new WaaService.LineCollector(p.getInputStream());
      WaaService.LineCollector se = new WaaService.LineCollector(p.getErrorStream());
      Thread t1 = new Thread(so, "waa-hs-out");
      Thread t2 = new Thread(se, "waa-hs-err");
      t1.setDaemon(true);
      t2.setDaemon(true);
      t1.start();
      t2.start();
      long deadline = SystemClock.elapsedRealtime() + timeoutMs;
      boolean done = false;
      while (!done) {
        try {
          p.exitValue();
          done = true;
        } catch (IllegalThreadStateException e) {
          if (SystemClock.elapsedRealtime() >= deadline) break;
          try {
            Thread.sleep(100);
          } catch (InterruptedException ie) {
            break;
          }
        }
      }
      if (!done) {
        WaaService.logW("waa: hotspot su command timed out; destroying it");
        p.destroy();
      }
      try {
        t1.join(300);
      } catch (InterruptedException ignored) {
      }
      return so.all();
    } catch (Throwable e) {
      WaaService.logW("waa: hotspot su failed: " + e);
      return "";
    }
  }

  private static String readSysfs(String path) {
    BufferedReader r = null;
    try {
      r = new BufferedReader(new InputStreamReader(new FileInputStream(path)));
      String line = r.readLine();
      return line == null ? "" : line.trim().toLowerCase();
    } catch (Throwable ignored) {
      return "";
    } finally {
      if (r != null) {
        try { r.close(); } catch (IOException ignored) {}
      }
    }
  }

  private static String readWlanOperstate() {
    return readSysfs("/sys/class/net/wlan0/operstate");
  }

  private static boolean cmdlineMatches(String pid, String expectedCmd) {
    FileInputStream in = null;
    try {
      in = new FileInputStream("/proc/" + pid + "/cmdline");
      byte[] buf = new byte[512];
      int n = in.read(buf);
      if (n <= 0) return false;
      // Extract argv[0] and argv[1] (NUL-delimited) to avoid matching shell wrappers like "su -c ...".
      int firstEnd = 0;
      while (firstEnd < n && buf[firstEnd] != 0) firstEnd++;
      String argv0 = new String(buf, 0, firstEnd);
      if (argv0.equals(expectedCmd) || argv0.endsWith("/" + expectedCmd)) {
        return true;
      }
      if ((argv0.equals("busybox") || argv0.endsWith("/busybox")) && firstEnd + 1 < n) {
        int secondStart = firstEnd + 1;
        int secondEnd = secondStart;
        while (secondEnd < n && buf[secondEnd] != 0) secondEnd++;
        String argv1 = new String(buf, secondStart, secondEnd - secondStart);
        if (argv1.equals(expectedCmd) || argv1.endsWith("/" + expectedCmd)) {
          return true;
        }
      }
      return false;
    } catch (Throwable ignored) {
      return false;
    } finally {
      if (in != null) {
        try { in.close(); } catch (IOException ignored) {}
      }
    }
  }

  private static boolean isAllDigits(String s) {
    if (s == null || s.length() == 0) return false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') return false;
    }
    return true;
  }

  private static boolean isAnyProcessAliveWithCmd(String expectedCmd) {
    try {
      File proc = new File("/proc");
      String[] entries = proc.list();
      if (entries == null) return false;
      for (int i = 0; i < entries.length; i++) {
        String name = entries[i];
        if (isAllDigits(name) && cmdlineMatches(name, expectedCmd)) {
          return true;
        }
      }
    } catch (Throwable ignored) {
    }
    return false;
  }

  private static boolean isPidAliveWithCmd(String pidFilePath, String expectedCmd) {
    String pid = readSysfs(pidFilePath);
    if (isAllDigits(pid) && cmdlineMatches(pid, expectedCmd)) {
      return true;
    }
    // Fallback: hostapd creates hostapd.pid as 0600 (wifi:wifi), unreadable by app UID.
    // Scan /proc/<pid>/cmdline (0444) so we never false-negative and kill a live ap0.
    return isAnyProcessAliveWithCmd(expectedCmd);
  }

  // Pure decision helpers for sleep/wake hostapd + udhcpd watchdog (unit-tested in WaaAuditTest).
  static boolean isApHealthy(boolean hostapdAlive, boolean udhcpdAlive, String apOperstate) {
    String op = (apOperstate == null) ? "" : apOperstate.trim().toLowerCase();
    return hostapdAlive && udhcpdAlive && "up".equals(op);
  }

  static boolean shouldRestartAp(boolean scriptExists, boolean wlanExists, boolean apHealthy,
      int consecutiveUnhealthy, long elapsedSinceRestartMs) {
    if (!scriptExists || !wlanExists || apHealthy) return false;
    if (consecutiveUnhealthy < AP_FAIL_THRESHOLD) return false;
    return elapsedSinceRestartMs >= AP_RESTART_COOLDOWN_MS;
  }

  private static void restartAp(String reason) {
    WaaService.logW("waa: ap0 watchdog restarting waa_ap.sh (" + reason + ")");
    String out = runSuTimeout(
        "sh " + AP_SCRIPT + " stop 2>/dev/null; busybox sleep 1; sh " + AP_SCRIPT
            + "; chmod 644 " + HOSTAPD_PID_FILE + " 2>/dev/null || true",
        AP_RESTART_TIMEOUT_MS);
    WaaService.logI("waa: ap0 watchdog restart done: " + out.replace('\n', ' ').trim());
  }

  // Zero-fork guard for runLoop(): only spawn su -c wpa_cli when mode changed, safety timer elapsed,
  // operstate is missing/unknown, or operstate disagrees with the expected steady state.
  static boolean needsWpaPoll(boolean debugMode, boolean dropped, String operstate,
      boolean modeChanged, long elapsedSinceWpaMs) {
    if (modeChanged || elapsedSinceWpaMs >= WPA_SAFETY_POLL_MS) return true;
    String op = (operstate == null) ? "" : operstate.trim().toLowerCase();
    if (op.length() == 0 || "unknown".equals(op)) return true;
    if (!debugMode) {
      return !(dropped && !"up".equals(op));
    }
    return !(!dropped && "up".equals(op));
  }

  private static String wpaState() {
    String out = runSuTimeout(WPA_CLI + "status | grep wpa_state");
    int i = out.indexOf("wpa_state=");
    if (i < 0) return "UNKNOWN";
    int j = out.indexOf('\n', i);
    return (j < 0 ? out.substring(i + 10) : out.substring(i + 10, j)).trim();
  }

  private static boolean aaLive() {
    LocalSocket s = new LocalSocket();
    try {
      s.connect(new LocalSocketAddress("waa_state", LocalSocketAddress.Namespace.ABSTRACT));
      s.setSoTimeout(1000);
      return s.getInputStream().read() == '1';
    } catch (Throwable e) {
      return false;
    } finally {
      try { s.close(); } catch (IOException ignored) {}
    }
  }

  // IP of the first neighbour on the HU AP (ap0) that answers on port 22 (the comma), or null.
  static String commaIpOnAp() {
    ArrayList<String> ips = new ArrayList<String>();
    BufferedReader r = null;
    try {
      r = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/net/arp")));
      r.readLine();
      String line;
      while ((line = r.readLine()) != null) {
        String[] f = line.trim().split("\\s+");
        if (f.length >= 6 && "ap0".equals(f[5]) && "0x2".equals(f[2])) ips.add(f[0]);
      }
    } catch (Throwable ignored) {
    } finally {
      if (r != null) {
        try { r.close(); } catch (IOException ignored) {}
      }
    }
    for (int i = 0; i < ips.size(); i++) {
      Socket s = new Socket();
      try {
        s.connect(new InetSocketAddress(ips.get(i), 22), 1500);
        return ips.get(i);
      } catch (Throwable ignored) {
      } finally {
        try { s.close(); } catch (IOException ignored) {}
      }
    }
    return null;
  }

  private boolean commaOnAp() {
    long now = SystemClock.elapsedRealtime();
    if (!commaKnown || now - commaAt >= HS_COMMA_CACHE_MS) {
      boolean v = commaIpOnAp() != null;
      commaAt = SystemClock.elapsedRealtime();
      if (!commaKnown || v != commaOnAp) {
        WaaService.logI("waa: comma on HU AP=" + v);
      }
      commaOnAp = v;
      commaKnown = true;
    }
    return commaOnAp;
  }

  private static void disconnectToDrivingMode() {
    // ONLY disconnect wlan0 client (never disable Wi-Fi so ap0 stays up for Wireless AA).
    // Do NOT send disable_network / set ap_scan 0 / driver SCAN-PASSIVE — on the single-radio
    // bcmdhd chip those commands kill or wedge ap0 (hostapd).
    // Clear stale wlan0 default route so HU internet/Tailscale/SSH fail over to Comma 4 LTE on ap0.
    runSuTimeout(WPA_CLI + "disconnect; "
        + "busybox ip route del default dev wlan0 2>/dev/null; "
        + "busybox ip route add default via " + COMMA_GW + " dev ap0 metric 50 2>/dev/null"
        + " || busybox route add default gw " + COMMA_GW + " metric 50 dev ap0 2>/dev/null; "
        + "setprop net.dns1 1.1.1.1; setprop net.dns2 8.8.8.8");
  }

  private static void reconnectToDebugMode() {
    runSuTimeout(WPA_CLI + "reconnect");
  }

  private void reconnect(String why) {
    reconnectToDebugMode();
    String st = "UNKNOWN";
    for (int tries = 0; tries <= 3; tries++) {
      if (!sleep(10000L)) break;
      st = wpaState();
      if ("COMPLETED".equals(st) || tries == 3) break;
      runSuTimeout(WPA_CLI + "reassociate");
    }
    dropped = false;
    WaaService.logI("waa: hotspot client on (" + why + ") state=" + st);
  }

  // Pure decision helper for WaaAuditTest.
  static int desiredAction(boolean debugMode, boolean dropped, String wpaState) {
    String st = (wpaState == null) ? "" : wpaState.trim().toUpperCase();
    if (!debugMode) {
      if (!dropped
          || "SCANNING".equals(st)
          || "COMPLETED".equals(st)
          || "ASSOCIATING".equals(st)
          || "ASSOCIATED".equals(st)
          || "4WAY_HANDSHAKE".equals(st)
          || "GROUP_HANDSHAKE".equals(st)
          || "AUTHENTICATING".equals(st)) {
        return ACTION_DISCONNECT;
      }
      return ACTION_NONE;
    }
    if (dropped || "DISCONNECTED".equals(st) || "INACTIVE".equals(st)) {
      return ACTION_RECONNECT;
    }
    return ACTION_NONE;
  }

  static boolean isDebugWifiMode() {
    return new File(KEEP_HOTSPOT_FILE).exists();
  }

  static boolean setDebugWifiMode(boolean debug) {
    File f = new File(KEEP_HOTSPOT_FILE);
    boolean hasSu = new File("/system/xbin/su").exists();
    if (debug) {
      boolean ok = false;
      try { ok = f.exists() || f.createNewFile(); } catch (Throwable ignored) {}
      if (!ok && hasSu) {
        runSuTimeout("touch " + KEEP_HOTSPOT_FILE + " && chmod 666 " + KEEP_HOTSPOT_FILE);
      }
    } else {
      boolean ok = false;
      try { ok = !f.exists() || f.delete(); } catch (Throwable ignored) {}
      if (!ok && hasSu) {
        runSuTimeout("rm -f " + KEEP_HOTSPOT_FILE);
      }
    }
    if (hasSu) {
      applyWifiModeAsync(debug);
    }
    return isDebugWifiMode() == debug;
  }

  static void applyWifiModeAsync(final boolean debug) {
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        try {
          if (debug) {
            reconnectToDebugMode();
            try { Thread.sleep(2500L); } catch (InterruptedException ignored) {}
            String st = wpaState();
            if (!"COMPLETED".equals(st)) {
              runSuTimeout(WPA_CLI + "reassociate");
            }
            runSuTimeout(
                "[ -x /data/local/tmp/ssh/start_ssh.sh ] && sh /data/local/tmp/ssh/start_ssh.sh; "
                + "[ -x /data/local/tmp/ts/start_tailscale.sh ] && sh /data/local/tmp/ts/start_tailscale.sh");
            WaaService.logI("waa: debug mode -> wlan0 client on + SSH/Tailscale ensured (state=" + st + ")");
          } else {
            disconnectToDrivingMode();
            WaaService.logI("waa: driving mode -> wlan0 client off");
          }
        } catch (Throwable e) {
          WaaService.logW("waa: applyWifiModeAsync failed: " + e);
        }
      }
    }, "waa-wifi-mode");
    t.setDaemon(true);
    t.start();
  }

  private void runLoop() {
    boolean lastDebugMode = isDebugWifiMode();
    long lastWpaPollMs = 0L;
    long lastApCheckMs = 0L;
    long lastApRestartMs = 0L;
    boolean apEverRestarted = false;
    int apUnhealthyCount = 0;
    try {
      String st = wpaState();
      lastWpaPollMs = SystemClock.elapsedRealtime();
      if (lastDebugMode && ("DISCONNECTED".equals(st) || "INACTIVE".equals(st))) {
        WaaService.logI("waa: debug startup -> reconnecting wlan0 client");
        reconnect("debug startup");
      } else if (!lastDebugMode) {
        disconnectToDrivingMode();
        dropped = true;
        WaaService.logI("waa: driving mode -> wlan0 client off");
      }
    } catch (Throwable e) {
      WaaService.logW("waa: hotspot startup check failed: " + e);
    }
    while (running) {
      try {
        boolean debug = isDebugWifiMode();
        boolean modeChanged = (debug != lastDebugMode);
        long now = SystemClock.elapsedRealtime();
        String oper = readWlanOperstate();
        if (needsWpaPoll(debug, dropped, oper, modeChanged, now - lastWpaPollMs)) {
          String st = wpaState();
          lastWpaPollMs = SystemClock.elapsedRealtime();
          int act = desiredAction(debug, dropped, st);
          if (act == ACTION_DISCONNECT) {
            disconnectToDrivingMode();
            dropped = true;
            WaaService.logI("waa: driving mode -> wlan0 client off");
          } else if (act == ACTION_RECONNECT) {
            reconnect("debug mode");
          }
        }
        lastDebugMode = debug;

        if (now - lastApCheckMs >= AP_CHECK_INTERVAL_MS) {
          lastApCheckMs = now;
          boolean scriptExists = new File(AP_SCRIPT).isFile();
          boolean wlanExists = new File("/sys/class/net/wlan0").isDirectory();
          if (!scriptExists || !wlanExists) {
            apUnhealthyCount = 0;
          } else {
            boolean hostapdAlive = isPidAliveWithCmd(HOSTAPD_PID_FILE, "hostapd");
            boolean udhcpdAlive = isPidAliveWithCmd(UDHCPD_PID_FILE, "udhcpd");
            String apOper = readSysfs("/sys/class/net/ap0/operstate");
            boolean healthy = isApHealthy(hostapdAlive, udhcpdAlive, apOper);
            if (!healthy && "up".equals(apOper) && aaLive()) {
              // Never tear down ap0 while an active Wireless AA session is streaming over it.
              healthy = true;
            }
            if (healthy) {
              apUnhealthyCount = 0;
            } else {
              apUnhealthyCount++;
              long sinceRestart = apEverRestarted ? (now - lastApRestartMs) : AP_RESTART_COOLDOWN_MS;
              if (shouldRestartAp(scriptExists, wlanExists, false, apUnhealthyCount, sinceRestart)) {
                restartAp("hostapd=" + hostapdAlive + " udhcpd=" + udhcpdAlive + " ap0=" + apOper);
                lastApRestartMs = SystemClock.elapsedRealtime();
                apEverRestarted = true;
                apUnhealthyCount = 0;
              }
            }
          }
        }
      } catch (Throwable e) {
        WaaService.logW("waa: hotspot loop error: " + e);
      }
      if (!sleep(HS_POLL_MS)) return;
    }
  }
}
