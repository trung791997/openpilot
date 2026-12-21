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

// Drops the HU's wlan0 hotspot client while a wireless AA session is live (so the non-DBS Wi-Fi chip
// does not time-slice away from ap0), and reconnects wlan0 once AA ends or the comma leaves ap0.
final class HotspotGuard {
  private static final String KEEP_HOTSPOT_FILE = "/data/local/tmp/waa_keep_hotspot";
  private static final String WPA_CLI = "wpa_cli -p /dev/socket -i wpa_wlan0 ";
  private static final long HS_POLL_MS = 2000L;
  private static final long HS_LIVE_MIN_MS = 5000L;
  private static final long HS_IDLE_MIN_MS = 10000L;
  private static final long HS_COMMA_CACHE_MS = 30000L;
  private static final long HS_SU_TIMEOUT_MS = 5000L;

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
      long deadline = SystemClock.elapsedRealtime() + HS_SU_TIMEOUT_MS;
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

  private void reconnect(String why) {
    runSuTimeout(WPA_CLI + "reconnect");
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

  private void runLoop() {
    try {
      if ("DISCONNECTED".equals(wpaState())) {
        WaaService.logI("waa: hotspot client DISCONNECTED at start; reconnecting");
        reconnect("startup");
      }
    } catch (Throwable e) {
      WaaService.logW("waa: hotspot startup check failed: " + e);
    }
    long liveSince = 0;
    long idleSince = 0;
    while (running) {
      try {
        long now = SystemClock.elapsedRealtime();
        boolean live = aaLive();
        if (live) {
          if (liveSince == 0) liveSince = now;
          idleSince = 0;
        } else {
          if (idleSince == 0) idleSince = now;
          liveSince = 0;
        }
        boolean keep = new File(KEEP_HOTSPOT_FILE).exists();
        if (!dropped) {
          if (live && now - liveSince >= HS_LIVE_MIN_MS && !keep && commaOnAp()) {
            runSuTimeout(WPA_CLI + "disconnect");
            dropped = true;
            WaaService.logI("waa: hotspot client off (AA live)");
          }
        } else if (keep) {
          reconnect("keep file");
        } else if (!live && now - idleSince >= HS_IDLE_MIN_MS) {
          reconnect("AA ended");
        } else if (!commaOnAp()) {
          reconnect("comma not on HU AP");
        }
      } catch (Throwable e) {
        WaaService.logW("waa: hotspot loop error: " + e);
      }
      if (!sleep(HS_POLL_MS)) return;
    }
  }
}
