package com.starpilot.waabridge;

import android.app.Notification;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public class WaaService extends Service {
  private static final String TAG = "WaaBridge";
  private static final String CONFIG_FILE = "waa.properties";
  private static final String LOCAL_SOCKET_NAME = "waa_gal";
  private static final String RFCOMM_NAME = "AndroidAutoWireless";
  private static final UUID RFCOMM_UUID =
      UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66");
  private static final int DEFAULT_PORT = 5288;
  private static final int SWITCH_HTTP_PORT = 5289;
  private static final String TUNE_PATH = "/data/local/tmp/aa_tune.properties";
  private static final int PUMP_BUF_BYTES = 64 * 1024;
  private static final String BLUETOOTHD_CMDLINE_PREFIX = "/system/bin/bluetoothd";
  private static final long WATCHDOG_INTERVAL_MS = 2000L;
  private static final long BLUETOOTHD_RESPAWN_DELAY_MS = 1000L;
  private static final long BOND_RESUME_DELAY_MS = 3000L;
  private static final long ACCEPT_RETRY_DELAY_MS = 2000L;
  private static final int MAX_ACCEPT_RETRIES = 5;
  private static final long LOG_ROTATE_BYTES = 1024L * 1024L;
  private static final long AP_SCRIPT_TIMEOUT_MS = 30000L;
  private static final long BIND_RETRY_INTERVAL_MS = 3000L;
  private static final long BIND_RETRY_MAX_MS = 90000L;
  private static final long BIND_LOG_INTERVAL_MS = 15000L;
  private static final long HEARTBEAT_INTERVAL_MS = 30000L;
  private static final long RELAY_REPORT_INTERVAL_MS = 5000L;
  private static final int FG_NOTIFICATION_ID = 1001;
  private static final String SYSLOG_PATH = "/data/local/tmp/waa_sys.log";
  private static final String SYSLOG_MARKER = "waa_sys.log";

  // File log (getFilesDir()/waa.log, rotated to waa.log.1 at 1 MB).
  private static final Object fileLogLock = new Object();
  private static File logFile;
  private static SimpleDateFormat logTimeFormat;
  // Kept for the life of the process on purpose: logcat -f must outlive the service.
  private static Process syslogProcess;

  // Pause SDP during pairing (waa.properties pause_on_bond=true). Default off: the phone
  // reads our SDP record right after bonding, so pausing hides the service.
  private static volatile boolean pauseOnBond = false;
  private static volatile boolean remoteAdminBooted = false;

  private static final class Config {
    final String ssid;
    final String psk;
    final String bssid;
    final String ip;
    final int port;
    String apScript;
    boolean syslog;

    Config(String ssid, String psk, String bssid, String ip, int port) {
      this.ssid = ssid;
      this.psk = psk;
      this.bssid = bssid;
      this.ip = ip;
      this.port = port;
    }
  }

  private volatile boolean running;
  private boolean started;
  private volatile ServerSocket tcpServer;
  private final Object nativeRelayLock = new Object();
  private volatile long nativeRelayHandle;
  private volatile ServerSocket switchHttpServer;
  private volatile boolean switchHttpStarted;
  private volatile Socket activeTcpClient;
  private final HotspotGuard hotspotGuard = new HotspotGuard();
  private volatile String pendingBt;

  private final Object rfcommLock = new Object();
  private Config config;
  private Handler mainHandler;
  private boolean receiverRegistered;
  private boolean adapterOn;
  private final Set<String> bondingDevices = new HashSet<String>();
  private int rfcommGen;
  private boolean rfcommLoopRunning;
  private Thread rfcommThread;
  private BluetoothServerSocket rfcommServer;
  private BluetoothSocket rfcommClient;
  private int registeredBluetoothdPid = -1;
  private Runnable pendingStartRunnable;
  private volatile Thread watchdogThread;
  private volatile Thread heartbeatThread;

  private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
    @Override
    public void onReceive(Context context, Intent intent) {
      if (intent == null || !running) return;
      String action = intent.getAction();
      if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
        handleAdapterStateChanged(intent);
      } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
        handleBondStateChanged(intent);
      } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
        logI("waa: ACL connected " + deviceOf(intent));
      } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
        logI("waa: ACL disconnected " + deviceOf(intent));
      } else if (BluetoothDevice.ACTION_UUID.equals(action)) {
        logUuids(intent);
      }
    }
  };

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    SwitchActivity.clearIfComma(this);
    initFileLog();
    promoteForeground();
    startRemoteAdminIfInstalled();
    startIfConfigured();
    return START_STICKY;
  }

  private void promoteForeground() {
    try {
      Notification notif = new Notification.Builder(this)
          .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
          .setContentTitle("Civic Dash")
          .setContentText("Wireless AA Bridge")
          .setOngoing(true)
          .setPriority(Notification.PRIORITY_MIN)
          .build();
      startForeground(FG_NOTIFICATION_ID, notif);
    } catch (Throwable t) {
      logW("waa: startForeground failed: " + t);
    }
  }

  private static void boostRelayThreadPriority() {
    try {
      android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    } catch (Throwable ignored) {
    }
  }

  private void startRemoteAdminIfInstalled() {
    if (remoteAdminBooted) return;
    final boolean runSsh = new File("/data/local/tmp/ssh/start_ssh.sh").isFile()
        && !new File("/data/local/tmp/waa_no_ssh").exists();
    final boolean runTs = new File("/data/local/tmp/ts/start_tailscale.sh").isFile()
        && !new File("/data/local/tmp/waa_no_tailscale").exists();
    final boolean runUiBoost = new File("/data/local/tmp/ui_boost.sh").isFile()
        && !new File("/data/local/tmp/waa_no_uiboost").exists();
    if (!runSsh && !runTs && !runUiBoost) return;
    remoteAdminBooted = true;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        if (runSsh) {
          runRemoteAdminScript("/data/local/tmp/ssh/start_ssh.sh");
        }
        if (runTs) {
          runRemoteAdminScript("/data/local/tmp/ts/start_tailscale.sh");
        }
        if (runUiBoost) {
          runRemoteAdminScript("/data/local/tmp/ui_boost.sh");
        }
      }
    }, "waa-remote-admin");
    t.setDaemon(true);
    t.start();
  }

  private void runRemoteAdminScript(String script) {
    try {
      logI("waa: starting remote admin via su: " + script);
      Process p = Runtime.getRuntime().exec(new String[] {"su", "-c", "sh " + script});
      int rc = p.waitFor();
      logI("waa: remote admin exit=" + rc + " script=" + script);
    } catch (Throwable t) {
      logI("waa: remote admin failed (" + script + "): " + t.getMessage());
    }
  }

  @Override
  public void onDestroy() {
    running = false;
    if (receiverRegistered) {
      receiverRegistered = false;
      try {
        unregisterReceiver(btReceiver);
      } catch (IllegalArgumentException ignored) {
      }
    }
    stopRfcomm("service_destroy");
    Thread wd = watchdogThread;
    if (wd != null) {
      wd.interrupt();
    }
    Thread hb = heartbeatThread;
    if (hb != null) {
      hb.interrupt();
    }
    hotspotGuard.stop();
    logI("waa: service destroyed");
    closeQuietly(activeTcpClient);
    closeQuietly(tcpServer);
    stopNativeRelay();
    closeQuietly(switchHttpServer);
    super.onDestroy();
  }

  private synchronized void startIfConfigured() {
    if (started) return;
    final Config cfg = loadConfig();
    if (cfg == null) {
      logI("waa: no config");
      return;
    }
    started = true;
    running = true;
    logI("waa: service start ssid=" + cfg.ssid + " bssid=" + maskMac(cfg.bssid) + " ip=" + cfg.ip
        + ":" + cfg.port + " psk_len=" + cfg.psk.length() + " ap_script="
        + (cfg.apScript == null ? "none" : cfg.apScript) + " syslog=" + cfg.syslog
        + " pause_on_bond=" + pauseOnBond);
    if (cfg.syslog) {
      Thread st = new Thread(new Runnable() {
        @Override
        public void run() {
          startSyslogCapture();
        }
      }, "waa-syslog-start");
      st.setDaemon(true);
      st.start();
    }
    synchronized (rfcommLock) {
      config = cfg;
      mainHandler = new Handler(Looper.getMainLooper());
    }

    Thread tcpThread = new Thread(new Runnable() {
      @Override
      public void run() {
        runTcpLoop(cfg);
      }
    }, "waa-tcp-server");
    tcpThread.setDaemon(true);
    tcpThread.start();

    IntentFilter filter = new IntentFilter();
    filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
    filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
    filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
    filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
    filter.addAction(BluetoothDevice.ACTION_UUID);
    registerReceiver(btReceiver, filter);
    receiverRegistered = true;

    BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
    boolean isOn = (adapter != null && adapter.isEnabled());
    synchronized (rfcommLock) {
      adapterOn = isOn;
    }
    if (isOn) {
      startRfcomm("service_start");
    } else {
      logI("waa: Bluetooth adapter OFF at startup; waiting for STATE_ON");
    }

    Thread wd = new Thread(new Runnable() {
      @Override
      public void run() {
        runBluetoothdWatchdog();
      }
    }, "waa-bt-watchdog");
    wd.setDaemon(true);
    watchdogThread = wd;
    wd.start();

    Thread hb = new Thread(new Runnable() {
      @Override
      public void run() {
        runHeartbeat(cfg);
      }
    }, "waa-heartbeat");
    hb.setDaemon(true);
    heartbeatThread = hb;
    hb.start();
    hotspotGuard.start();
  }

  private Config loadConfig() {
    File f = new File(getFilesDir(), CONFIG_FILE);
    if (!f.isFile()) return null;
    Properties p = new Properties();
    FileInputStream in = null;
    try {
      in = new FileInputStream(f);
      p.load(in);
    } catch (IOException e) {
      logW("waa: failed to read config: " + e);
      return null;
    } finally {
      if (in != null) {
        try {
          in.close();
        } catch (IOException ignored) {
        }
      }
    }
    String ssid = trimOrNull(p.getProperty("ssid"));
    String psk = trimOrNull(p.getProperty("psk"));
    String bssid = trimOrNull(p.getProperty("bssid"));
    String ip = trimOrNull(p.getProperty("ip"));
    String portStr = trimOrNull(p.getProperty("port"));
    String apScript = trimOrNull(p.getProperty("ap_script"));
    String syslogStr = trimOrNull(p.getProperty("syslog"));
    pauseOnBond = "true".equalsIgnoreCase(trimOrNull(p.getProperty("pause_on_bond")));
    if (ssid == null || psk == null || bssid == null || ip == null) return null;
    int port = DEFAULT_PORT;
    if (portStr != null) {
      try {
        port = Integer.parseInt(portStr);
      } catch (NumberFormatException e) {
        return null;
      }
    }
    if (port <= 0 || port > 65535) return null;
    Config c = new Config(ssid, psk, bssid, ip, port);
    c.apScript = apScript;
    c.syslog = (syslogStr != null) ? "true".equalsIgnoreCase(syslogStr) : (apScript != null);
    return c;
  }

  private static String trimOrNull(String s) {
    if (s == null) return null;
    String t = s.trim();
    return t.length() == 0 ? null : t;
  }

  private boolean isNativeRelayListening() {
    synchronized (nativeRelayLock) {
      return nativeRelayHandle != 0L && WaaNativeRelay.isListening(nativeRelayHandle);
    }
  }

  private boolean readNativeRelayStats(long[] out5) {
    synchronized (nativeRelayLock) {
      if (nativeRelayHandle == 0L) return false;
      WaaNativeRelay.getStats(nativeRelayHandle, out5);
      return true;
    }
  }

  private void stopNativeRelay() {
    synchronized (nativeRelayLock) {
      if (nativeRelayHandle != 0L) WaaNativeRelay.stop(nativeRelayHandle);
    }
  }

  private void runNativeTcpLoop(final Config cfg) {
    boostRelayThreadPriority();
    long lastLogMs = 0L;
    while (running) {
      boolean haveIp = hasLocalIp(cfg.ip);
      if (!haveIp && cfg.apScript != null) {
        logI("waa: config ip " + cfg.ip + " absent; running ap_script");
        runApScript(cfg.apScript);
      }
      final long h = WaaNativeRelay.start(cfg.ip, cfg.port, LOCAL_SOCKET_NAME);
      if (h == 0L) {
        long now = SystemClock.elapsedRealtime();
        if (lastLogMs == 0L || now - lastLogMs >= BIND_LOG_INTERVAL_MS) {
          lastLogMs = now;
          logW("waa: native TCP bind failed on " + cfg.ip + ":" + cfg.port + ", retrying");
        }
        if (!sleepWatchdog(BIND_RETRY_INTERVAL_MS)) return;
        continue;
      }
      lastLogMs = 0L;
      synchronized (nativeRelayLock) {
        nativeRelayHandle = h;
      }
      startSwitchHttpServerOnce();
      logI("waa: native relay (" + WaaNativeRelay.backend() + ") listening on " + cfg.ip + ":" + cfg.port + " -> @" + LOCAL_SOCKET_NAME);
      final WaaNativeRelay.AcceptListener listener = new WaaNativeRelay.AcceptListener() {
        @Override
        public void onPeerAccepted(String peerIp) {
          try {
            String pb = pendingBt;
            if (pb != null) {
              SwitchActivity.classifyPeer(WaaService.this, pb, peerIp);
              pendingBt = null;
            }
          } catch (Throwable t) {
            logW("waa: switch peer check failed: " + t);
          }
          logI("waa: native relay accept from " + peerIp + " on " + cfg.port);
        }
      };
      Thread reporter = new Thread(new Runnable() {
        @Override
        public void run() {
          long[] st = new long[5];
          long lastUp = 0L;
          long lastDown = 0L;
          boolean wasActive = false;
          while (running) {
            try {
              Thread.sleep(RELAY_REPORT_INTERVAL_MS);
            } catch (InterruptedException e) {
              return;
            }
            synchronized (nativeRelayLock) {
              if (nativeRelayHandle != h) return;
              WaaNativeRelay.getStats(h, st);
            }
            boolean active = st[3] != 0L;
            if (active || st[0] != lastUp || st[1] != lastDown) {
              logI("waa: relay (native splice=" + st[4] + ") tcp->local " + st[0]
                  + " B (+" + (st[0] - lastUp) + "), local->tcp " + st[1]
                  + " B (+" + (st[1] - lastDown) + ") in last "
                  + (RELAY_REPORT_INTERVAL_MS / 1000) + "s");
              lastUp = st[0];
              lastDown = st[1];
            }
            if (wasActive && !active) {
              logI("waa: relay (native) closed total tcp->local " + st[0]
                  + " B, local->tcp " + st[1] + " B");
            }
            wasActive = active;
          }
        }
      }, "waa-native-report");
      reporter.setDaemon(true);
      reporter.start();

      try {
        while (running) {
          int rc = WaaNativeRelay.runOnce(h, listener);
          if (rc == 0) break;
          if (rc < 0) {
            logW("waa: native relay session error (localabstract:" + LOCAL_SOCKET_NAME + "?)");
            if (!sleepWatchdog(250)) break;
          }
        }
      } finally {
        reporter.interrupt();
        synchronized (nativeRelayLock) {
          if (nativeRelayHandle == h) nativeRelayHandle = 0L;
          WaaNativeRelay.destroy(h);
        }
      }
    }
  }

  private void runTcpLoop(Config cfg) {
    boostRelayThreadPriority();
    if (WaaNativeRelay.isAvailable()) {
      runNativeTcpLoop(cfg);
      return;
    }
    long lastLogMs = 0L;
    while (running) {
      ServerSocket ss = null;
      try {
        boolean haveIp = hasLocalIp(cfg.ip);
        if (!haveIp && cfg.apScript != null) {
          logI("waa: config ip " + cfg.ip + " absent; running ap_script");
          runApScript(cfg.apScript);
        }
        ServerSocket attempt = new ServerSocket();
        try {
          attempt.setReuseAddress(true);
          attempt.bind(new InetSocketAddress(InetAddress.getByName(cfg.ip), cfg.port));
          ss = attempt;
        } catch (IOException e) {
          closeQuietly(attempt);
          long now = SystemClock.elapsedRealtime();
          if (lastLogMs == 0L || now - lastLogMs >= BIND_LOG_INTERVAL_MS) {
            lastLogMs = now;
            logW("waa: TCP bind failed, retrying every " + BIND_RETRY_INTERVAL_MS + "ms: " + e);
          }
          if (!sleepWatchdog(BIND_RETRY_INTERVAL_MS)) return;
          continue;
        }
        lastLogMs = 0L;
        tcpServer = ss;
        startSwitchHttpServerOnce();
        logI("waa: TCP listening on " + cfg.ip + ":" + cfg.port);
        while (running) {
          final Socket tcp = ss.accept();
          try {
            String pb = pendingBt;
            if (pb != null) {
              SwitchActivity.classifyPeer(this, pb, tcp.getInetAddress().getHostAddress());
              pendingBt = null;
            }
          } catch (Throwable t) {
            logW("waa: switch peer check failed: " + t);
          }
          logI("waa: TCP accept from " + tcp.getInetAddress().getHostAddress() + ":"
              + tcp.getPort() + " on " + cfg.port);
          Socket prev = activeTcpClient;
          activeTcpClient = tcp;
          if (prev != null && prev != tcp) {
            logI("waa: closing previous AA TCP relay before starting new session");
            closeQuietly(prev);
          }
          Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
              handleTcpClient(tcp);
            }
          }, "waa-tcp-client");
          t.setDaemon(true);
          t.start();
        }
      } catch (IOException e) {
        if (running) {
          logW("waa: TCP server error, retrying in " + BIND_RETRY_INTERVAL_MS + "ms: " + e);
          if (!sleepWatchdog(BIND_RETRY_INTERVAL_MS)) return;
        }
      } finally {
        closeQuietly(ss);
        if (tcpServer == ss) tcpServer = null;
      }
    }
  }

  // ---- remote control HTTP endpoint (wildcard 0.0.0.0:5289 so AP + Tailscale + LAN work) ----
  // GET  /switch              -> status key=value lines
  // POST /switch?to=phone     -> full comma BT disconnect + HU HFP connect
  // POST /switch?to=starport  -> full HU BT drop + comma StarPort start
  // GET  /tune                -> aa_tune.properties text
  // POST /tune?dpi=..&fps=..&vtime=.. -> update aa_tune.properties atomically
  private synchronized void startSwitchHttpServerOnce() {
    if (switchHttpStarted) return;
    switchHttpStarted = true;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        while (running) {
          ServerSocket ss = null;
          try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(SWITCH_HTTP_PORT));
            switchHttpServer = ss;
            logI("waa: control HTTP listening on 0.0.0.0:" + SWITCH_HTTP_PORT);
            while (running) {
              final Socket client = ss.accept();
              Thread h = new Thread(new Runnable() {
                @Override
                public void run() {
                  handleSwitchHttpClient(client);
                }
              }, "waa-http-req");
              h.setDaemon(true);
              h.start();
            }
          } catch (IOException e) {
            if (running) logW("waa: control HTTP server error: " + e);
          } finally {
            closeQuietly(ss);
            if (switchHttpServer == ss) switchHttpServer = null;
          }
          if (!sleepWatchdog(BIND_RETRY_INTERVAL_MS)) return;
        }
      }
    }, "waa-control-http");
    t.setDaemon(true);
    t.start();
  }

  private void handleSwitchHttpClient(Socket sock) {
    try {
      sock.setSoTimeout(5000);
      BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), "UTF-8"));
      String reqLine = in.readLine();
      if (reqLine == null) return;
      String line;
      while ((line = in.readLine()) != null && line.length() > 0) {
        // drain headers
      }
      String[] parts = reqLine.split(" ");
      String method = parts.length > 0 ? parts[0] : "GET";
      String target = parts.length > 1 ? parts[1] : "/";
      String path = target;
      String query = "";
      int q = target.indexOf('?');
      if (q >= 0) {
        path = target.substring(0, q);
        query = target.substring(q + 1);
      }
      if ("/tune".equals(path)) {
        handleTuneHttp(sock, method, query);
        return;
      }
      if ("/cluster".equals(path)) {
        handleClusterHttp(sock, method, query);
        return;
      }
      if ("/wifi".equals(path)) {
        handleWifiHttp(sock, method, query);
        return;
      }
      if ("/health".equals(path)) {
        handleHealthHttp(sock, method);
        return;
      }
      if (!"/switch".equals(path)) {
        writeHttpResponse(sock, 404, "not found\n");
        return;
      }
      if ("GET".equalsIgnoreCase(method)) {
        writeHttpResponse(sock, 200, SwitchActivity.statusText(this));
        return;
      }
      if ("POST".equalsIgnoreCase(method)) {
        String to = queryParam(query, "to");
        if (!"phone".equals(to) && !"starport".equals(to)) {
          writeHttpResponse(sock, 400, "usage: POST /switch?to=phone|starport\n");
          return;
        }
        SwitchActivity.SwitchResult res = SwitchActivity.runSwitch(this, "phone".equals(to), null);
        writeHttpResponse(sock, res.httpCode, res.message + "\n");
        return;
      }
      writeHttpResponse(sock, 405, "method not allowed\n");
    } catch (Throwable t) {
      logW("waa: control HTTP request failed: " + t);
    } finally {
      closeQuietly(sock);
    }
  }

  private void handleTuneHttp(Socket sock, String method, String query) throws IOException {
    if (!"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method)) {
      writeHttpResponse(sock, 405, "method not allowed\n");
      return;
    }
    int[] cfg = loadTuneConfig();
    if ("POST".equalsIgnoreCase(method) && query.length() > 0) {
      applyTuneQuery(cfg, query);
      saveTuneConfig(cfg);
      logI("waa: tune updated via HTTP fps=" + cfg[0] + " dpi=" + cfg[1] + " vtime=" + cfg[2]);
    }
    writeHttpResponse(sock, 200, formatTuneProps(cfg));
  }

  private int[] loadTuneConfig() {
    int[] cfg = new int[] {60, 0, 1};
    File f = new File(TUNE_PATH);
    if (!f.isFile() || !f.canRead()) {
      File fb = new File(getFilesDir(), "aa_tune.properties");
      if (fb.isFile()) f = fb;
    }
    if (!f.isFile()) return cfg;
    FileInputStream in = null;
    try {
      Properties p = new Properties();
      in = new FileInputStream(f);
      p.load(in);
      try {
        int fps = Integer.parseInt(p.getProperty("fps", "60").trim());
        if (fps == 30 || fps == 60) cfg[0] = fps;
      } catch (Throwable ignored) {}
      try {
        int dpi = Integer.parseInt(p.getProperty("dpi", "0").trim());
        if (dpi >= 0 && dpi < 1000) cfg[1] = dpi;
      } catch (Throwable ignored) {}
      try {
        cfg[2] = Integer.parseInt(p.getProperty("vtime", "1").trim()) == 0 ? 0 : 1;
      } catch (Throwable ignored) {}
    } catch (Throwable ignored) {
    } finally {
      closeQuietly(in);
    }
    return cfg;
  }

  private void saveTuneConfig(int[] cfg) throws IOException {
    byte[] bytes = formatTuneProps(cfg).getBytes("UTF-8");
    File target = new File(TUNE_PATH);
    try {
      writeAtomically(target, bytes);
      try { target.setReadable(true, false); } catch (Throwable ignored) {}
    } catch (IOException e) {
      File fb = new File(getFilesDir(), "aa_tune.properties");
      writeAtomically(fb, bytes);
    }
  }

  private static void writeAtomically(File target, byte[] bytes) throws IOException {
    File tmp = new File(target.getAbsolutePath() + ".tmp");
    FileOutputStream out = null;
    try {
      out = new FileOutputStream(tmp, false);
      out.write(bytes);
      out.flush();
      out.getFD().sync();
    } finally {
      if (out != null) try { out.close(); } catch (IOException ignored) {}
    }
    if (!tmp.renameTo(target)) {
      FileOutputStream direct = null;
      try {
        direct = new FileOutputStream(target, false);
        direct.write(bytes);
        direct.flush();
      } finally {
        if (direct != null) try { direct.close(); } catch (IOException ignored) {}
        tmp.delete();
      }
    }
  }

  // Pure helpers (package-private for WaaAuditTest): cfg = [fps, dpi, vtime].
  static void applyTuneQuery(int[] cfg, String query) {
    if (query == null || query.length() == 0) return;
    String dpiStr = queryParam(query, "dpi");
    if (dpiStr != null) {
      try {
        int v = Integer.parseInt(dpiStr);
        if (v >= 0 && v < 1000) cfg[1] = v;
      } catch (NumberFormatException ignored) {}
    }
    String fpsStr = queryParam(query, "fps");
    if (fpsStr != null) {
      try {
        int v = Integer.parseInt(fpsStr);
        if (v == 30 || v == 60) cfg[0] = v;
      } catch (NumberFormatException ignored) {}
    }
    String vtStr = queryParam(query, "vtime");
    if (vtStr != null) {
      cfg[2] = "0".equals(vtStr) ? 0 : 1;
    }
  }

  static String formatTuneProps(int[] cfg) {
    return "# WAA video tuning (read by aaroad Waa.loadTune on startGAL)\n"
        + "fps=" + cfg[0] + "\n"
        + "dpi=" + cfg[1] + "\n"
        + "vtime=" + cfg[2] + "\n";
  }

  private static final String CLUSTER_MODE_PATH = "/data/local/tmp/cluster_mode.properties";
  static final String CIELO_PROPS_PATH = "/data/local/tmp/cielo_ultra.properties";
  static final String CIELO_CLIMATE_KILL = "/data/local/tmp/waa_no_cielo_climate";

  private void handleClusterHttp(Socket sock, String method, String query) throws IOException {
    if (!"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method)) {
      writeHttpResponse(sock, 405, "method not allowed\n");
      return;
    }
    String[] cfg = loadClusterConfig();
    if ("POST".equalsIgnoreCase(method) && query.length() > 0) {
      applyClusterQuery(cfg, query);
      saveClusterConfig(cfg);
      logI("waa: cluster updated via HTTP mode=" + cfg[0] + " bar=" + cfg[1]);
    }
    writeHttpResponse(sock, 200, formatClusterProps(cfg));
  }

  static String parseWifiMode(String query) {
    String m = queryParam(query, "mode");
    if (m == null) return null;
    m = m.trim().toLowerCase();
    if ("debug".equals(m) || "on".equals(m) || "1".equals(m)) return "debug";
    if ("driving".equals(m) || "off".equals(m) || "0".equals(m)) return "driving";
    return null;
  }

  private void handleWifiHttp(Socket sock, String method, String query) throws IOException {
    if (!"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method)) {
      writeHttpResponse(sock, 405, "method not allowed\n");
      return;
    }
    if ("POST".equalsIgnoreCase(method)) {
      String m = parseWifiMode(query);
      if (m == null) {
        writeHttpResponse(sock, 400, "usage: POST /wifi?mode=debug|driving\n");
        return;
      }
      HotspotGuard.setDebugWifiMode("debug".equals(m));
      logI("waa: wifi mode updated via HTTP wifi_mode=" + m);
    }
    writeHttpResponse(sock, 200, "wifi_mode=" + (HotspotGuard.isDebugWifiMode() ? "debug" : "driving") + "\n");
  }

  private void handleHealthHttp(Socket sock, String method) throws IOException {
    if (!"GET".equalsIgnoreCase(method)) {
      writeHttpResponse(sock, 405, "method not allowed\n");
      return;
    }
    String[] ccfg = loadClusterConfig();
    int[] tcfg = loadTuneConfig();
    Socket tcp = activeTcpClient;
    long[] nrStats = new long[5];
    boolean nativeActive = readNativeRelayStats(nrStats);
    boolean tcpUp = (tcp != null && !tcp.isClosed()) || (nrStats[3] != 0L);
    boolean tcpListening = (tcpServer != null && !tcpServer.isClosed())
        || isNativeRelayListening();
    boolean waaGalUp = hasAbstractSocket(LOCAL_SOCKET_NAME);
    boolean waaStateUp = hasAbstractSocket("waa_state");
    boolean climateUp = hasAbstractSocket("aaroad.climate");
    boolean climateConn = climateUp && probeClimateConn();
    // Strictly inspect /proc/net/unix for aaroad.cstream — connecting would kick ClusterStreamView off!
    boolean cstreamUp = hasAbstractSocket("aaroad.cstream");
    Config cfg = config;
    String apIp = (cfg != null && cfg.ip != null) ? cfg.ip : "192.168.77.1";
    boolean apUp = hasLocalIp(apIp);
    BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
    String btAdapter = "none";
    int bonded = -1;
    if (a != null) {
      btAdapter = adapterStateName(a.getState());
      try {
        Set<BluetoothDevice> b = a.getBondedDevices();
        bonded = (b == null) ? 0 : b.size();
      } catch (RuntimeException ignored) {
      }
    }
    boolean rfUp;
    synchronized (rfcommLock) {
      rfUp = rfcommServer != null;
    }
    String commaIp = HotspotGuard.commaIpOnAp();
    String body = "ap_ip=" + apIp + "\n"
        + "ap_up=" + (apUp ? "1" : "0") + "\n"
        + "bt_adapter=" + btAdapter + "\n"
        + "bluetoothd_pid=" + findBluetoothdPid() + "\n"
        + "rfcomm_registered=" + (rfUp ? "1" : "0") + "\n"
        + "bonded_count=" + bonded + "\n"
        + "aa_tcp_listening=" + (tcpListening ? "1" : "0") + "\n"
        + "aa_tcp_client=" + (tcpUp ? "1" : "0") + "\n"
        + "native_relay=" + (nativeActive ? "1" : "0") + "\n"
        + "native_relay_backend=" + (nativeActive ? WaaNativeRelay.backend() : "java") + "\n"
        + "native_relay_splice=" + (nrStats[4] != 0L ? "1" : "0") + "\n"
        + "waa_gal_sock=" + (waaGalUp ? "1" : "0") + "\n"
        + "waa_state_sock=" + (waaStateUp ? "1" : "0") + "\n"
        + "climate_sock=" + (climateUp ? "1" : "0") + "\n"
        + "climate_conn=" + (climateConn ? "1" : "0") + "\n"
        + "cstream_sock=" + (cstreamUp ? "1" : "0") + "\n"
        + "cluster_mode=" + ccfg[0] + "\n"
        + "bar_mode=" + ccfg[1] + "\n"
        + "fps=" + tcfg[0] + "\n"
        + "dpi=" + tcfg[1] + "\n"
        + "vtime=" + tcfg[2] + "\n"
        + "switch_kill=" + (new File(SwitchActivity.KILL_FILE).exists() ? "1" : "0") + "\n"
        + "wifi_mode=" + (HotspotGuard.isDebugWifiMode() ? "debug" : "driving") + "\n"
        + "comma_ip=" + (commaIp != null ? commaIp : "none") + "\n";
    writeHttpResponse(sock, 200, body);
  }

  // Package-private pure parser for WaaAuditTest: exact whitespace token match against "@<name>".
  static boolean unixSocketListed(String procNetUnix, String name) {
    if (procNetUnix == null || name == null || name.length() == 0) return false;
    String target = "@" + name;
    int len = procNetUnix.length();
    int i = 0;
    while (i < len) {
      while (i < len && procNetUnix.charAt(i) <= ' ') i++;
      int start = i;
      while (i < len && procNetUnix.charAt(i) > ' ') i++;
      if (i - start == target.length() && procNetUnix.regionMatches(start, target, 0, target.length())) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasAbstractSocket(String name) {
    BufferedReader r = null;
    try {
      r = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/net/unix"), "UTF-8"));
      String line;
      while ((line = r.readLine()) != null) {
        if (unixSocketListed(line, name)) return true;
      }
    } catch (Throwable ignored) {
    } finally {
      if (r != null) {
        try { r.close(); } catch (IOException ignored) {}
      }
    }
    return false;
  }

  private static boolean probeClimateConn() {
    LocalSocket s = new LocalSocket();
    try {
      s.connect(new LocalSocketAddress("aaroad.climate", LocalSocketAddress.Namespace.ABSTRACT));
      s.setSoTimeout(600);
      OutputStream out = s.getOutputStream();
      out.write("state\n".getBytes("UTF-8"));
      out.flush();
      BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
      String resp = in.readLine();
      return resp != null && resp.startsWith("ok ") && resp.contains("conn=1");
    } catch (Throwable ignored) {
      return false;
    } finally {
      try { s.close(); } catch (Throwable ignored) {}
    }
  }

  private String[] loadClusterConfig() {
    return loadClusterConfig(this);
  }

  private void saveClusterConfig(String[] c) throws IOException {
    saveClusterConfig(this, c);
  }

  static String[] loadClusterConfig(Context ctx) {
    String[] c = new String[] {"map", "bar"};
    File f = new File(CLUSTER_MODE_PATH);
    if (!f.isFile() || !f.canRead()) {
      File fb = new File(ctx.getFilesDir(), "cluster_mode.properties");
      if (fb.isFile()) f = fb;
    }
    if (!f.isFile()) return c;
    FileInputStream in = null;
    try {
      Properties p = new Properties();
      in = new FileInputStream(f);
      p.load(in);
      String m = p.getProperty("mode", "map").trim().toLowerCase();
      if ("map".equals(m) || "cielo".equals(m) || "cast".equals(m) || "stock".equals(m)) c[0] = m;
      String b = p.getProperty("bar", "bar").trim().toLowerCase();
      if ("bubbles".equals(b) || "bar".equals(b) || "off".equals(b)) c[1] = b;
    } catch (Throwable ignored) {
    } finally {
      closeQuietly(in);
    }
    return c;
  }

  static boolean writeSharedConfig(File target, byte[] bytes) {
    try {
      writeAtomically(target, bytes);
      try { target.setReadable(true, false); } catch (Throwable ignored) {}
      return true;
    } catch (Throwable ignored) {}
    FileOutputStream out = null;
    try {
      out = new FileOutputStream(target, false);
      out.write(bytes);
      out.flush();
      return true;
    } catch (Throwable ignored) {
    } finally {
      if (out != null) try { out.close(); } catch (Throwable ignored) {}
    }
    String abs = target.getAbsolutePath();
    if (abs.startsWith("/data/local/tmp/") && new File("/system/xbin/su").exists()) {
      Process p = null;
      try {
        p = Runtime.getRuntime().exec(new String[] {
            "/system/xbin/su", "-c", "cat > " + abs + " && chmod 666 " + abs
        });
        OutputStream sin = p.getOutputStream();
        sin.write(bytes);
        sin.flush();
        sin.close();
        return p.waitFor() == 0;
      } catch (Throwable ignored) {
      } finally {
        if (p != null) try { p.destroy(); } catch (Throwable ignored) {}
      }
    }
    return false;
  }

  static void saveClusterConfig(Context ctx, String[] c) throws IOException {
    byte[] bytes = formatClusterProps(c).getBytes("UTF-8");
    File target = new File(CLUSTER_MODE_PATH);
    File fb = new File(ctx.getFilesDir(), "cluster_mode.properties");
    if (writeSharedConfig(target, bytes)) {
      if (fb.exists()) fb.delete();
    } else {
      writeAtomically(fb, bytes);
    }
  }

  // Returns [theme ("dark"|"light"), dualZone ("false"|"true")].
  static String[] loadCieloUiConfig(Context ctx) {
    String[] cfg = new String[] {"dark", "false"};
    File f = new File(CIELO_PROPS_PATH);
    if (!f.isFile() || !f.canRead()) {
      File fb = new File(ctx.getFilesDir(), "cielo_ultra.properties");
      if (fb.isFile()) f = fb;
    }
    if (!f.isFile()) return cfg;
    FileInputStream in = null;
    try {
      Properties p = new Properties();
      in = new FileInputStream(f);
      p.load(in);
      String t = p.getProperty("theme", "dark").trim().toLowerCase();
      if ("light".equals(t) || "dark".equals(t)) cfg[0] = t;
      String dz = p.getProperty("dual_zone", "false").trim().toLowerCase();
      cfg[1] = "true".equals(dz) ? "true" : "false";
    } catch (Throwable ignored) {
    } finally {
      closeQuietly(in);
    }
    return cfg;
  }

  static void saveCieloUiConfig(Context ctx, String theme, boolean dualZone) throws IOException {
    String t = "light".equalsIgnoreCase(theme) ? "light" : "dark";
    String body = "# Cielo Ultra UI configuration\n"
        + "enabled=true\n"
        + "theme=" + t + "\n"
        + "dual_zone=" + (dualZone ? "true" : "false") + "\n";
    byte[] bytes = body.getBytes("UTF-8");
    File target = new File(CIELO_PROPS_PATH);
    File fb = new File(ctx.getFilesDir(), "cielo_ultra.properties");
    if (writeSharedConfig(target, bytes)) {
      if (fb.exists()) fb.delete();
    } else {
      writeAtomically(fb, bytes);
    }
  }

  static String quickHealthSummary(Context ctx) {
    boolean apUp = hasLocalIp("192.168.77.1");
    boolean waaGalUp = hasAbstractSocket(LOCAL_SOCKET_NAME);
    boolean climateUp = hasAbstractSocket("aaroad.climate");
    boolean climateConn = climateUp && probeClimateConn();
    boolean cstreamUp = hasAbstractSocket("aaroad.cstream");
    BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
    String btAdapter = a != null ? adapterStateName(a.getState()) : "none";
    boolean bridgeAlive = waaGalUp || apUp || new File("/data/local/tmp/waa_bridge.pid").exists();
    return "ap_up=" + (apUp ? "1" : "0")
        + " waa_gal=" + (waaGalUp ? "1" : "0")
        + " bt=" + btAdapter
        + " climate_sock=" + (climateUp ? "1" : "0")
        + " climate_conn=" + (climateConn ? "1" : "0")
        + " cstream_sock=" + (cstreamUp ? "1" : "0")
        + " bridge=" + (bridgeAlive ? "1" : "0")
        + " switch_kill=" + (new File(SwitchActivity.KILL_FILE).exists() ? "1" : "0");
  }

  // Pure helpers (package-private for WaaAuditTest): cfg = [mode, bar].
  static void applyClusterQuery(String[] cfg, String query) {
    if (query == null || query.length() == 0) return;
    String m = queryParam(query, "mode");
    if (m != null) {
      m = m.toLowerCase();
      if ("map".equals(m) || "cielo".equals(m) || "cast".equals(m) || "stock".equals(m)) cfg[0] = m;
    }
    String b = queryParam(query, "bar");
    if (b != null) {
      b = b.toLowerCase();
      if ("bubbles".equals(b) || "bar".equals(b) || "off".equals(b)) cfg[1] = b;
    }
  }

  static String formatClusterProps(String[] cfg) {
    return "# Civic cluster display & Cielo AA bar mode (read by aaroad Meter & CieloUltraHost)\n"
        + "mode=" + cfg[0] + "\n"
        + "bar=" + cfg[1] + "\n";
  }

  static String queryParam(String query, String key) {
    if (query == null || query.length() == 0) return null;
    String[] pairs = query.split("&");
    for (int i = 0; i < pairs.length; i++) {
      int eq = pairs[i].indexOf('=');
      if (eq > 0 && key.equals(pairs[i].substring(0, eq))) {
        return pairs[i].substring(eq + 1).trim();
      }
    }
    return null;
  }

  private static void writeHttpResponse(Socket sock, int code, String body) throws IOException {
    String reason = code == 200 ? "OK"
        : code == 400 ? "Bad Request"
        : code == 404 ? "Not Found"
        : code == 405 ? "Method Not Allowed"
        : code == 409 ? "Conflict"
        : code == 412 ? "Precondition Failed"
        : code == 502 ? "Bad Gateway"
        : code == 503 ? "Service Unavailable"
        : "Error";
    byte[] data = body.getBytes("UTF-8");
    String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
        + "Content-Type: text/plain; charset=utf-8\r\n"
        + "Content-Length: " + data.length + "\r\n"
        + "Connection: close\r\n\r\n";
    OutputStream out = sock.getOutputStream();
    out.write(hdr.getBytes("UTF-8"));
    out.write(data);
    out.flush();
  }

  private void handleTcpClient(final Socket tcp) {
    final LocalSocket local = new LocalSocket();
    try {
      tcp.setTcpNoDelay(true);
      local.connect(
          new LocalSocketAddress(LOCAL_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
      logI("waa: bridged TCP client to localabstract:" + LOCAL_SOCKET_NAME);
      final InputStream tcpIn = tcp.getInputStream();
      final OutputStream tcpOut = tcp.getOutputStream();
      final InputStream localIn = local.getInputStream();
      final OutputStream localOut = local.getOutputStream();

      final AtomicLong upBytes = new AtomicLong();
      final AtomicLong downBytes = new AtomicLong();
      Thread up = new Thread(new Runnable() {
        @Override
        public void run() {
          boostRelayThreadPriority();
          pump(tcpIn, localOut, tcp, local, upBytes);
        }
      }, "waa-pump-up");
      Thread down = new Thread(new Runnable() {
        @Override
        public void run() {
          boostRelayThreadPriority();
          pump(localIn, tcpOut, tcp, local, downBytes);
        }
      }, "waa-pump-down");
      Thread report = new Thread(new Runnable() {
        @Override
        public void run() {
          reportRelay(tcp, upBytes, downBytes);
        }
      }, "waa-relay-report");
      up.setDaemon(true);
      down.setDaemon(true);
      report.setDaemon(true);
      up.start();
      down.start();
      report.start();
    } catch (IOException e) {
      logW("waa: TCP->local bridge setup failed: " + e);
      closeQuietly(tcp);
      closeQuietly(local);
    }
  }

  private static void reportRelay(Socket tcp, AtomicLong upBytes, AtomicLong downBytes) {
    long lastUp = 0L;
    long lastDown = 0L;
    while (!tcp.isClosed()) {
      try {
        Thread.sleep(RELAY_REPORT_INTERVAL_MS);
      } catch (InterruptedException e) {
        return;
      }
      long u = upBytes.get();
      long d = downBytes.get();
      logI("waa: relay tcp->local " + u + " B (+" + (u - lastUp) + "), local->tcp " + d
          + " B (+" + (d - lastDown) + ") in last " + (RELAY_REPORT_INTERVAL_MS / 1000) + "s");
      lastUp = u;
      lastDown = d;
    }
    logI("waa: relay closed total tcp->local " + upBytes.get() + " B, local->tcp "
        + downBytes.get() + " B");
  }

  private static void pump(InputStream in, OutputStream out, Socket tcp, LocalSocket local,
      AtomicLong counter) {
    byte[] buf = new byte[PUMP_BUF_BYTES];
    try {
      int n;
      while ((n = in.read(buf)) >= 0) {
        if (n > 0) {
          out.write(buf, 0, n);
          out.flush();
          counter.addAndGet(n);
        }
      }
    } catch (IOException ignored) {
    } finally {
      closeQuietly(tcp);
      closeQuietly(local);
    }
  }

  private void handleAdapterStateChanged(Intent intent) {
    int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
    logI("waa: adapter state "
        + adapterStateName(intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE,
            BluetoothAdapter.ERROR)) + " -> " + adapterStateName(state));
    if (state == BluetoothAdapter.STATE_TURNING_OFF) {
      synchronized (rfcommLock) {
        adapterOn = false;
      }
      stopRfcomm("adapter_turning_off");
    } else if (state == BluetoothAdapter.STATE_OFF) {
      synchronized (rfcommLock) {
        adapterOn = false;
        bondingDevices.clear();
      }
      stopRfcomm("adapter_off");
    } else if (state == BluetoothAdapter.STATE_ON) {
      boolean paused;
      synchronized (rfcommLock) {
        adapterOn = true;
        paused = !bondingDevices.isEmpty();
      }
      if (paused) {
        logI("waa: Bluetooth STATE_ON while pairing in progress; RFCOMM stays paused");
      } else {
        startRfcomm("adapter_on");
      }
    }
  }

  private void handleBondStateChanged(Intent intent) {
    int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
    int prevState = intent.getIntExtra(
        BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);
    BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    String deviceKey = (device != null && device.getAddress() != null)
        ? device.getAddress()
        : "unknown";
    logI("waa: bond state " + bondName(prevState) + " -> " + bondName(bondState) + " device="
        + maskMac(device != null ? device.getAddress() : null) + " pauseOnBond=" + pauseOnBond);

    if (!pauseOnBond) {
      return;
    }
    if (bondState == BluetoothDevice.BOND_BONDING) {
      int count;
      synchronized (rfcommLock) {
        bondingDevices.add(deviceKey);
        count = bondingDevices.size();
      }
      logI("waa: bond state BOND_BONDING (bondingCount=" + count + "); pausing RFCOMM");
      stopRfcomm("bond_bonding");
    } else if (bondState == BluetoothDevice.BOND_BONDED
        || bondState == BluetoothDevice.BOND_NONE) {
      boolean shouldResume = false;
      int count;
      synchronized (rfcommLock) {
        boolean removed = bondingDevices.remove(deviceKey);
        count = bondingDevices.size();
        if ((removed || prevState == BluetoothDevice.BOND_BONDING) && count == 0 && adapterOn) {
          shouldResume = true;
        }
      }
      if (shouldResume) {
        String reason = (bondState == BluetoothDevice.BOND_BONDED) ? "bond_bonded" : "bond_none";
        logI("waa: pairing finished (" + reason + "); scheduling RFCOMM register in "
            + BOND_RESUME_DELAY_MS + "ms");
        scheduleRfcommStart(BOND_RESUME_DELAY_MS, reason);
      }
    }
  }

  private void runBluetoothdWatchdog() {
    while (running) {
      if (!sleepWatchdog(WATCHDOG_INTERVAL_MS)) {
        break;
      }
      int currentPid = findBluetoothdPid();
      if (currentPid <= 0) {
        continue;
      }
      onBluetoothdPidObserved(currentPid);
    }
  }

  private void onBluetoothdPidObserved(int currentPid) {
    BluetoothServerSocket serverToClose;
    BluetoothSocket clientToClose;
    Thread threadToInterrupt;
    String reason;
    int oldPid;
    synchronized (rfcommLock) {
      if (!running || !adapterOn || !bondingDevices.isEmpty()
          || registeredBluetoothdPid <= 0
          || currentPid == registeredBluetoothdPid) {
        return;
      }
      oldPid = registeredBluetoothdPid;
      reason = "bluetoothd_pid_changed(" + oldPid + "->" + currentPid + ")";
      cancelPendingStartLocked();
      rfcommGen++;
      registeredBluetoothdPid = -1;
      serverToClose = rfcommServer;
      rfcommServer = null;
      clientToClose = rfcommClient;
      rfcommClient = null;
      threadToInterrupt = rfcommThread;
      rfcommLock.notifyAll();
      if (mainHandler != null) {
        scheduleRfcommStartLocked(BLUETOOTHD_RESPAWN_DELAY_MS, reason);
      }
    }
    logW("waa: bluetoothd respawn detected pid " + oldPid + " -> " + currentPid
        + "; restarting RFCOMM after " + BLUETOOTHD_RESPAWN_DELAY_MS + "ms");
    if (serverToClose != null) {
      logRfcommUnregister(reason);
      closeQuietly(serverToClose);
    }
    if (clientToClose != null) {
      closeQuietly(clientToClose);
    }
    if (threadToInterrupt != null) {
      threadToInterrupt.interrupt();
    }
  }

  private void cancelPendingStartLocked() {
    if (pendingStartRunnable != null && mainHandler != null) {
      mainHandler.removeCallbacks(pendingStartRunnable);
    }
    pendingStartRunnable = null;
  }

  private void stopRfcomm(String reason) {
    BluetoothServerSocket serverToClose;
    BluetoothSocket clientToClose;
    Thread threadToInterrupt;
    synchronized (rfcommLock) {
      cancelPendingStartLocked();
      rfcommGen++;
      registeredBluetoothdPid = -1;
      serverToClose = rfcommServer;
      rfcommServer = null;
      clientToClose = rfcommClient;
      rfcommClient = null;
      threadToInterrupt = rfcommThread;
      rfcommLock.notifyAll();
    }
    if (serverToClose != null) {
      logRfcommUnregister(reason);
      closeQuietly(serverToClose);
    }
    if (clientToClose != null) {
      closeQuietly(clientToClose);
    }
    if (threadToInterrupt != null) {
      threadToInterrupt.interrupt();
    }
  }

  private void scheduleRfcommStart(final long delayMs, final String reason) {
    synchronized (rfcommLock) {
      cancelPendingStartLocked();
      if (!running || !adapterOn || !bondingDevices.isEmpty() || mainHandler == null) {
        return;
      }
      scheduleRfcommStartLocked(delayMs, reason);
    }
  }

  private void scheduleRfcommStartLocked(final long delayMs, final String reason) {
    final int scheduledGen = rfcommGen;
    Runnable r = new Runnable() {
      @Override
      public void run() {
        synchronized (rfcommLock) {
          if (pendingStartRunnable != this) return;
          pendingStartRunnable = null;
          if (!running || !adapterOn || !bondingDevices.isEmpty() || rfcommGen != scheduledGen) {
            return;
          }
        }
        startRfcomm(reason);
      }
    };
    pendingStartRunnable = r;
    mainHandler.postDelayed(r, delayMs);
  }

  private void startRfcomm(final String reason) {
    BluetoothServerSocket serverToClose;
    BluetoothSocket clientToClose;
    Thread prevThread;
    Thread newThread;
    synchronized (rfcommLock) {
      cancelPendingStartLocked();
      if (!running || config == null || !adapterOn || !bondingDevices.isEmpty()) {
        return;
      }
      final Config cfg = config;
      rfcommGen++;
      final int myGen = rfcommGen;
      registeredBluetoothdPid = -1;
      serverToClose = rfcommServer;
      rfcommServer = null;
      clientToClose = rfcommClient;
      rfcommClient = null;
      prevThread = rfcommThread;
      newThread = new Thread(new Runnable() {
        @Override
        public void run() {
          runRfcommLoop(cfg, myGen, reason);
        }
      }, "waa-rfcomm-server-" + myGen);
      newThread.setDaemon(true);
      rfcommThread = newThread;
      rfcommLock.notifyAll();
    }
    if (serverToClose != null) {
      logRfcommUnregister("restart:" + reason);
      closeQuietly(serverToClose);
    }
    if (clientToClose != null) {
      closeQuietly(clientToClose);
    }
    if (prevThread != null) {
      prevThread.interrupt();
    }
    newThread.start();
  }

  private boolean isGenActive(int myGen) {
    synchronized (rfcommLock) {
      return isGenActiveLocked(myGen);
    }
  }

  private boolean isGenActiveLocked(int myGen) {
    return running && rfcommGen == myGen;
  }

  private boolean isPaused() {
    synchronized (rfcommLock) {
      return !bondingDevices.isEmpty();
    }
  }

  private void runRfcommLoop(Config cfg, int myGen, String startReason) {
    synchronized (rfcommLock) {
      while (rfcommLoopRunning) {
        if (!isGenActiveLocked(myGen)) return;
        try {
          rfcommLock.wait(500);
        } catch (InterruptedException ignored) {
        }
      }
      if (!isGenActiveLocked(myGen)) return;
      rfcommLoopRunning = true;
    }

    int consecutiveErrors = 0;
    String currentReason = startReason;
    try {
      while (isGenActive(myGen)) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled() || isPaused()) {
          break;
        }
        BluetoothServerSocket server = null;
        BluetoothSocket client = null;
        try {
          int pid = findBluetoothdPid();
          synchronized (rfcommLock) {
            if (!isGenActiveLocked(myGen) || !adapterOn || !bondingDevices.isEmpty()) {
              break;
            }
            if (pid > 0) {
              registeredBluetoothdPid = pid;
            }
          }
          server = adapter.listenUsingRfcommWithServiceRecord(RFCOMM_NAME, RFCOMM_UUID);
          if (pid <= 0) {
            pid = findBluetoothdPid();
          }
          boolean keep = false;
          synchronized (rfcommLock) {
            if (isGenActiveLocked(myGen) && adapterOn && bondingDevices.isEmpty()) {
              rfcommServer = server;
              if (pid > 0 && registeredBluetoothdPid <= 0) {
                registeredBluetoothdPid = pid;
              }
              keep = true;
            }
          }
          if (!keep) {
            logRfcommUnregister("aborted_after_listen");
            closeQuietly(server);
            server = null;
            break;
          }
          logRfcommRegister(currentReason, pid);
          client = server.accept();
          logI("waa: RFCOMM accept from "
              + maskMac(client.getRemoteDevice() != null
                  ? client.getRemoteDevice().getAddress() : null));
          try {
            if (client.getRemoteDevice() != null && client.getRemoteDevice().getAddress() != null) {
              pendingBt = client.getRemoteDevice().getAddress();
            }
          } catch (Throwable t) {
            logW("waa: remember phone failed: " + t);
          }

          boolean serverWasRegistered;
          boolean activeAfterAccept;
          synchronized (rfcommLock) {
            serverWasRegistered = (rfcommServer == server);
            if (serverWasRegistered) {
              rfcommServer = null;
            }
            activeAfterAccept = isGenActiveLocked(myGen);
            if (activeAfterAccept) {
              rfcommClient = client;
            }
          }
          if (serverWasRegistered) {
            logRfcommUnregister("client_accepted");
          }
          closeQuietly(server);
          server = null;

          if (!activeAfterAccept) {
            closeQuietly(client);
            client = null;
            break;
          }

          consecutiveErrors = 0;
          try {
            handleRfcommClient(client, cfg);
          } catch (IOException e) {
            if (isGenActive(myGen)) {
              logW("waa: RFCOMM client error: " + e);
            }
          }
          currentReason = "client_done";
        } catch (IOException e) {
          boolean wasRegistered;
          synchronized (rfcommLock) {
            wasRegistered = (server != null && rfcommServer == server);
            if (wasRegistered) {
              rfcommServer = null;
            }
          }
          if (wasRegistered) {
            logRfcommUnregister("accept_io_error");
          }
          closeQuietly(server);
          server = null;

          if (!isGenActive(myGen)) {
            break;
          }
          BluetoothAdapter checkAdapter = BluetoothAdapter.getDefaultAdapter();
          if (checkAdapter == null || !checkAdapter.isEnabled() || isPaused()) {
            break;
          }

          consecutiveErrors++;
          logW("waa: RFCOMM accept/listen error (retry " + consecutiveErrors + "/"
              + MAX_ACCEPT_RETRIES + "): " + e);
          if (consecutiveErrors >= MAX_ACCEPT_RETRIES) {
            logE("waa: RFCOMM retry limit reached (" + MAX_ACCEPT_RETRIES
                + "); pausing retries until next BT event");
            break;
          }
          currentReason = "accept_error_retry_" + consecutiveErrors;
          if (!sleepInterruptible(ACCEPT_RETRY_DELAY_MS, myGen)) {
            break;
          }
        } finally {
          synchronized (rfcommLock) {
            if (client != null && rfcommClient == client) {
              rfcommClient = null;
            }
            if (server != null && rfcommServer == server) {
              rfcommServer = null;
            }
          }
          closeQuietly(client);
          closeQuietly(server);
        }
      }
    } finally {
      synchronized (rfcommLock) {
        rfcommLoopRunning = false;
        if (rfcommThread == Thread.currentThread()) {
          rfcommThread = null;
        }
        rfcommLock.notifyAll();
      }
    }
  }

  private void handleRfcommClient(BluetoothSocket sock, Config cfg) throws IOException {
    logI("waa: RFCOMM peer connected");
    InputStream in = sock.getInputStream();
    OutputStream out = sock.getOutputStream();

    byte[] startReq = WppCodec.encodeWifiStartRequestFrame(cfg.ip, cfg.port);
    out.write(startReq);
    out.flush();
    logI("waa: WPP out id=" + WppCodec.MSG_WIFI_START_REQUEST + " bytes=" + startReq.length);
    logI("waa: sent WifiStartRequest ip=" + cfg.ip + " port=" + cfg.port);

    while (running) {
      WppCodec.Frame frame = WppCodec.readFrame(in);
      if (frame == null) {
        logI("waa: RFCOMM peer closed");
        break;
      }
      logI("waa: WPP in id=" + frame.msgId + " len=" + frame.payload.length);
      if (frame.msgId == WppCodec.MSG_WIFI_INFO_REQUEST) {
        byte[] infoResp = WppCodec.encodeWifiInfoResponseFrame(cfg.ssid, cfg.psk, cfg.bssid);
        out.write(infoResp);
        out.flush();
        logI("waa: WPP out id=" + WppCodec.MSG_WIFI_INFO_RESPONSE + " bytes=" + infoResp.length
            + " psk_len=" + cfg.psk.length());
        logI("waa: sent WifiInfoResponse ssid=" + cfg.ssid
            + " bssid=" + maskMac(cfg.bssid));
      } else if (frame.msgId == WppCodec.MSG_WIFI_START_RESPONSE) {
        WppCodec.WifiStartResponse resp = WppCodec.decodeWifiStartResponse(frame.payload);
        logI("waa: WifiStartResponse status=" + resp.status
            + " ip=" + resp.ip + " port=" + resp.port);
      } else if (frame.msgId == WppCodec.MSG_WIFI_CONNECT_STATUS) {
        WppCodec.WifiConnectStatus cs = WppCodec.decodeWifiConnectStatus(frame.payload);
        logI("waa: WifiConnectStatus status=" + cs.status);
      } else {
        logI("waa: unknown WPP frame id=" + frame.msgId + " len=" + frame.payload.length);
      }
    }
  }

  private static void logRfcommRegister(String reason, int bluetoothdPid) {
    logI("waa: RFCOMM registered (" + RFCOMM_NAME + ") reason=" + reason
        + " bluetoothdPid=" + bluetoothdPid);
  }

  private static void logRfcommUnregister(String reason) {
    logI("waa: RFCOMM unregistered (" + RFCOMM_NAME + ") reason=" + reason);
  }

  // ---- file log ----

  private void initFileLog() {
    synchronized (fileLogLock) {
      if (logFile == null) {
        try {
          logFile = new File(getFilesDir(), "waa.log");
          logTimeFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        } catch (RuntimeException e) {
          logFile = null;
        }
      }
    }
  }

  private static void fileLog(char level, String msg) {
    try {
      synchronized (fileLogLock) {
        if (logFile == null) return;
        if (logFile.length() >= LOG_ROTATE_BYTES) {
          File old = new File(logFile.getPath() + ".1");
          if (old.exists()) old.delete();
          logFile.renameTo(old);
        }
        String line = logTimeFormat.format(new Date()) + " " + level + " " + msg + "\n";
        FileOutputStream out = new FileOutputStream(logFile, true);
        try {
          out.write(line.getBytes("UTF-8"));
        } finally {
          try {
            out.close();
          } catch (IOException ignored) {
          }
        }
      }
    } catch (Throwable ignored) {
    }
  }

  static void logI(String msg) {
    Log.i(TAG, msg);
    fileLog('I', msg);
  }

  static void logW(String msg) {
    Log.w(TAG, msg);
    fileLog('W', msg);
  }

  private static void logE(String msg) {
    Log.e(TAG, msg);
    fileLog('E', msg);
  }

  // ---- BT event helpers ----

  /** Last two bytes only, e.g. "..:AB:CD". */
  static String maskMac(String mac) {
    if (mac == null || mac.length() < 5) return "..:??:??";
    return ".." + mac.substring(mac.length() - 6);
  }

  private static String deviceOf(Intent intent) {
    BluetoothDevice d = (BluetoothDevice) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    return maskMac(d != null ? d.getAddress() : null);
  }

  private static void logUuids(Intent intent) {
    StringBuilder sb = new StringBuilder();
    android.os.Parcelable[] ps = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID);
    if (ps != null) {
      for (int i = 0; i < ps.length; i++) {
        if (i > 0) sb.append(',');
        sb.append(String.valueOf(ps[i]));
      }
    }
    logI("waa: ACTION_UUID " + deviceOf(intent) + " uuids=[" + sb + "]");
  }

  private static String bondName(int s) {
    switch (s) {
      case BluetoothDevice.BOND_NONE: return "BOND_NONE";
      case BluetoothDevice.BOND_BONDING: return "BOND_BONDING";
      case BluetoothDevice.BOND_BONDED: return "BOND_BONDED";
      default: return "bond(" + s + ")";
    }
  }

  private static String adapterStateName(int s) {
    switch (s) {
      case BluetoothAdapter.STATE_OFF: return "OFF";
      case BluetoothAdapter.STATE_TURNING_ON: return "TURNING_ON";
      case BluetoothAdapter.STATE_ON: return "ON";
      case BluetoothAdapter.STATE_TURNING_OFF: return "TURNING_OFF";
      default: return "state(" + s + ")";
    }
  }

  // ---- hotspot / syslog / heartbeat ----

  private static boolean hasLocalIp(String ip) {
    try {
      Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
      while (ifs != null && ifs.hasMoreElements()) {
        Enumeration<InetAddress> addrs = ifs.nextElement().getInetAddresses();
        while (addrs.hasMoreElements()) {
          if (ip.equals(addrs.nextElement().getHostAddress())) return true;
        }
      }
    } catch (Exception ignored) {
    }
    return false;
  }

  private static boolean safeScriptPath(String p) {
    for (int i = 0; i < p.length(); i++) {
      char c = p.charAt(i);
      boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
          || c == '/' || c == '.' || c == '_' || c == '-';
      if (!ok) return false;
    }
    return p.length() > 0;
  }

  static final class LineCollector implements Runnable {
    private final InputStream in;
    private final LinkedList<String> last = new LinkedList<String>();

    LineCollector(InputStream in) {
      this.in = in;
    }

    @Override
    public void run() {
      try {
        BufferedReader r = new BufferedReader(new InputStreamReader(in));
        String line;
        while ((line = r.readLine()) != null) {
          synchronized (last) {
            last.add(line);
            while (last.size() > 5) last.removeFirst();
          }
        }
      } catch (IOException ignored) {
      }
    }

    String all() {
      synchronized (last) {
        StringBuilder sb = new StringBuilder();
        for (String l : last) sb.append(l).append('\n');
        return sb.toString();
      }
    }

    String tail() {
      synchronized (last) {
        StringBuilder sb = new StringBuilder();
        for (String l : last) {
          if (sb.length() > 0) sb.append(" | ");
          sb.append(l);
        }
        return sb.toString();
      }
    }
  }

  private void runApScript(String script) {
    if (!safeScriptPath(script)) {
      logE("waa: ap_script rejected (unsafe characters): " + script);
      return;
    }
    logI("waa: running ap_script via su: " + script);
    try {
      Process p = Runtime.getRuntime().exec(new String[] {"su", "-c", "sh " + script});
      try {
        p.getOutputStream().close();
      } catch (IOException ignored) {
      }
      LineCollector so = new LineCollector(p.getInputStream());
      LineCollector se = new LineCollector(p.getErrorStream());
      Thread t1 = new Thread(so, "waa-ap-out");
      Thread t2 = new Thread(se, "waa-ap-err");
      t1.setDaemon(true);
      t2.setDaemon(true);
      t1.start();
      t2.start();
      long deadline = SystemClock.elapsedRealtime() + AP_SCRIPT_TIMEOUT_MS;
      Integer exit = null;
      while (exit == null) {
        try {
          exit = Integer.valueOf(p.exitValue());
        } catch (IllegalThreadStateException e) {
          if (SystemClock.elapsedRealtime() >= deadline) break;
          try {
            Thread.sleep(200);
          } catch (InterruptedException ie) {
            break;
          }
        }
      }
      if (exit == null) {
        logW("waa: ap_script timed out after " + AP_SCRIPT_TIMEOUT_MS + "ms; destroying it");
        p.destroy();
      }
      try {
        t1.join(500);
        t2.join(500);
      } catch (InterruptedException ignored) {
      }
      logI("waa: ap_script exit=" + (exit == null ? "timeout" : String.valueOf(exit))
          + " stdout_tail=[" + so.tail() + "] stderr_tail=[" + se.tail() + "]");
    } catch (IOException e) {
      logE("waa: ap_script exec failed: " + e);
    }
  }

  private static boolean syslogRunning() {
    String[] entries = new File("/proc").list();
    if (entries == null) return false;
    byte[] buf = new byte[1024];
    for (int i = 0; i < entries.length; i++) {
      if (!isAllDigits(entries[i])) continue;
      FileInputStream in = null;
      try {
        in = new FileInputStream("/proc/" + entries[i] + "/cmdline");
        int n = in.read(buf);
        if (n > 0) {
          String cmd = new String(buf, 0, n, "ISO-8859-1");
          int nul = cmd.indexOf('\0');
          String argv0 = nul >= 0 ? cmd.substring(0, nul) : cmd;
          // Only a real logcat process counts; su wrappers and shells also carry the marker in argv.
          if (argv0.endsWith("logcat") && cmd.indexOf(SYSLOG_MARKER) >= 0
              && new File(SYSLOG_PATH).exists()) {
            return true;
          }
        }
      } catch (IOException ignored) {
      } catch (SecurityException ignored) {
      } finally {
        closeQuietly(in);
      }
    }
    return false;
  }

  private static void startSyslogCapture() {
    try {
      if (syslogRunning()) {
        logI("waa: syslog capture already running (" + SYSLOG_PATH + ")");
        return;
      }
      Process p = Runtime.getRuntime().exec(new String[] {"su", "-c",
          "logcat -v time -f " + SYSLOG_PATH + " -r 4096 -n 4 *:V"});
      syslogProcess = p;
      try {
        p.getOutputStream().close();
      } catch (IOException ignored) {
      }
      // Drain pipes so the child never blocks; do not wait for it or destroy it.
      Thread d1 = new Thread(new LineCollector(p.getInputStream()), "waa-syslog-out");
      Thread d2 = new Thread(new LineCollector(p.getErrorStream()), "waa-syslog-err");
      d1.setDaemon(true);
      d2.setDaemon(true);
      d1.start();
      d2.start();
      logI("waa: syslog capture started -> " + SYSLOG_PATH);
    } catch (IOException e) {
      logE("waa: syslog capture failed to start: " + e);
    }
  }

  private void runHeartbeat(Config cfg) {
    while (running) {
      try {
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        boolean tcpUp = (tcpServer != null && !tcpServer.isClosed()) || isNativeRelayListening();
        boolean rfUp;
        synchronized (rfcommLock) {
          rfUp = rfcommServer != null;
        }
        int bonded = -1;
        String state = "none";
        if (a != null) {
          state = adapterStateName(a.getState());
          try {
            Set<BluetoothDevice> b = a.getBondedDevices();
            bonded = (b == null) ? 0 : b.size();
          } catch (RuntimeException ignored) {
          }
        }
        logI("waa: heartbeat ip_present=" + yn(hasLocalIp(cfg.ip)) + " tcp_listening="
            + yn(tcpUp) + " rfcomm_registered=" + yn(rfUp) + " bluetoothd_pid="
            + findBluetoothdPid() + " bonded=" + bonded + " adapter=" + state);
      } catch (RuntimeException e) {
        logW("waa: heartbeat error: " + e);
      }
      try {
        Thread.sleep(HEARTBEAT_INTERVAL_MS);
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  static String commaIpOnAp() {
    return HotspotGuard.commaIpOnAp();
  }

  private static String yn(boolean b) {
    return b ? "y" : "n";
  }

  private static int findBluetoothdPid() {
    File procDir = new File("/proc");
    String[] entries = procDir.list();
    if (entries == null) return -1;
    byte[] buf = new byte[64];
    int prefixLen = BLUETOOTHD_CMDLINE_PREFIX.length();
    for (int i = 0; i < entries.length; i++) {
      String name = entries[i];
      if (!isAllDigits(name)) continue;
      File cmdlineFile = new File("/proc/" + name + "/cmdline");
      FileInputStream in = null;
      try {
        in = new FileInputStream(cmdlineFile);
        int n = in.read(buf);
        if (n >= prefixLen && matchesBluetoothdCmdline(buf, n)) {
          return Integer.parseInt(name);
        }
      } catch (IOException ignored) {
      } catch (SecurityException ignored) {
      } catch (NumberFormatException ignored) {
      } finally {
        closeQuietly(in);
      }
    }
    return -1;
  }

  private static boolean matchesBluetoothdCmdline(byte[] buf, int len) {
    int prefixLen = BLUETOOTHD_CMDLINE_PREFIX.length();
    if (len < prefixLen) return false;
    for (int i = 0; i < prefixLen; i++) {
      if ((buf[i] & 0xFF) != BLUETOOTHD_CMDLINE_PREFIX.charAt(i)) {
        return false;
      }
    }
    return len == prefixLen || buf[prefixLen] == 0 || buf[prefixLen] == ' ';
  }

  private static boolean isAllDigits(String s) {
    if (s == null || s.length() == 0) return false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') return false;
    }
    return true;
  }

  private boolean sleepInterruptible(long ms, int myGen) {
    long deadline = SystemClock.elapsedRealtime() + ms;
    synchronized (rfcommLock) {
      while (isGenActiveLocked(myGen) && adapterOn && bondingDevices.isEmpty()) {
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0) {
          return true;
        }
        try {
          rfcommLock.wait(remaining);
        } catch (InterruptedException e) {
          return false;
        }
      }
      return false;
    }
  }

  private boolean sleepWatchdog(long ms) {
    try {
      Thread.sleep(ms);
      return running;
    } catch (InterruptedException e) {
      return false;
    }
  }

  private static void closeQuietly(InputStream s) {
    if (s == null) return;
    try {
      s.close();
    } catch (IOException ignored) {
    }
  }

  private static void closeQuietly(ServerSocket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (IOException ignored) {
    }
  }

  private static void closeQuietly(Socket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (IOException ignored) {
    }
  }

  private static void closeQuietly(LocalSocket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (IOException ignored) {
    }
  }

  private static void closeQuietly(BluetoothServerSocket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (IOException ignored) {
    }
  }

  private static void closeQuietly(BluetoothSocket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (IOException ignored) {
    }
  }
}
