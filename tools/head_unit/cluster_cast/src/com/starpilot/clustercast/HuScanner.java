package com.starpilot.clustercast;

import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Parallel LAN scanner that discovers the Civic Head Unit's waa_bridge HTTP service (:5289)
 * across the phone's active local IPv4 /24 subnets (Wi-Fi, hotspot, USB tether) when the
 * saved HU IP (e.g. 192.168.77.1) changes or stops responding.
 */
final class HuScanner {
  private static final int BRIDGE_PORT = 5289;
  private static final String COMMA_TS_IP = "100.112.167.48";
  private static final String HU_TS_IP = "100.79.53.19";
  private static final int TCP_TIMEOUT_MS = 280;
  private static final int HTTP_TIMEOUT_MS = 650;
  private static final int TS_TCP_TIMEOUT_MS = 1500;
  private static final int TS_HTTP_TIMEOUT_MS = 2000;
  private static final int MAX_SUBNETS = 4;
  private static final int THREADS = 32;

  interface Callback {
    void onProgress(String message);
    void onResult(String foundIp, String summary);
  }

  static final class Handle {
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile ExecutorService pool;

    void cancel() {
      cancelled.set(true);
      ExecutorService p = pool;
      if (p != null) p.shutdownNow();
    }

    boolean isCancelled() {
      return cancelled.get();
    }
  }

  private static final Handler UI = new Handler(Looper.getMainLooper());

  private HuScanner() {}

  static Handle scan(final String currentHost, final Callback cb) {
    final Handle handle = new Handle();
    Thread t = new Thread(new Runnable() {
      @Override public void run() {
        runScan(currentHost, handle, cb);
      }
    }, "cc-hu-scan");
    t.setDaemon(true);
    t.start();
    return handle;
  }

  private static void runScan(String currentHost, final Handle handle, final Callback cb) {
    final Set<String> candidates = new LinkedHashSet<String>();
    final List<String> scannedSubnets = new ArrayList<String>();
    final Set<String> selfIps = new LinkedHashSet<String>();

    String savedIp = extractHost(currentHost);
    if (isValidIpv4(savedIp)) candidates.add(savedIp);
    candidates.add("192.168.77.1");
    candidates.add(COMMA_TS_IP);
    candidates.add(HU_TS_IP);

    try {
      Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
      while (ifaces != null && ifaces.hasMoreElements() && scannedSubnets.size() < MAX_SUBNETS) {
        NetworkInterface nif = ifaces.nextElement();
        try {
          if (!nif.isUp() || nif.isLoopback()) continue;
        } catch (Throwable ignored) {
          continue;
        }
        List<InterfaceAddress> addrs = nif.getInterfaceAddresses();
        if (addrs == null) continue;
        for (int i = 0; i < addrs.size() && scannedSubnets.size() < MAX_SUBNETS; i++) {
          InterfaceAddress ia = addrs.get(i);
          if (ia == null) continue;
          InetAddress addr = ia.getAddress();
          if (!(addr instanceof Inet4Address)) continue;
          if (!addr.isSiteLocalAddress()) continue;
          String ip = addr.getHostAddress();
          if (!isValidIpv4(ip)) continue;
          selfIps.add(ip);
          int lastDot = ip.lastIndexOf('.');
          if (lastDot <= 0) continue;
          String prefix = ip.substring(0, lastDot + 1);
          String subnetLabel = prefix + "0/24";
          if (scannedSubnets.contains(subnetLabel)) continue;
          scannedSubnets.add(subnetLabel);

          // Probe common gateway / AP addresses first before sweeping the rest of the /24
          int[] priority = {1, 2, 254, 100, 101};
          for (int p : priority) {
            String h = prefix + p;
            if (!selfIps.contains(h)) candidates.add(h);
          }
          for (int host = 3; host <= 253; host++) {
            String h = prefix + host;
            if (!selfIps.contains(h)) candidates.add(h);
          }
        }
      }
    } catch (Throwable ignored) {}

    candidates.removeAll(selfIps);
    final List<String> list = new ArrayList<String>(candidates);
    final int total = list.size();
    if (total == 0) {
      postResult(cb, handle, null, "No local Wi-Fi or hotspot subnet found. Connect to the Civic HU network first.");
      return;
    }

    String subnetInfo = scannedSubnets.isEmpty()
        ? "saved/default IPs, Tailscale"
        : join(scannedSubnets, ", ") + ", Tailscale";
    postProgress(cb, handle, "Scanning " + total + " IPs (" + subnetInfo + ") on :5289...");

    final ExecutorService pool = Executors.newFixedThreadPool(Math.min(THREADS, total));
    handle.pool = pool;
    final AtomicReference<String> foundIp = new AtomicReference<String>(null);
    final AtomicReference<String> foundInfo = new AtomicReference<String>("");
    final AtomicInteger done = new AtomicInteger(0);
    final List<Future<?>> futures = new ArrayList<Future<?>>(total);

    for (int i = 0; i < total; i++) {
      final String ip = list.get(i);
      futures.add(pool.submit(new Runnable() {
        @Override public void run() {
          if (handle.isCancelled() || foundIp.get() != null) return;
          String info = probeHu(ip);
          if (info != null) {
            if (foundIp.compareAndSet(null, ip)) {
              foundInfo.set(info);
              pool.shutdownNow();
            }
            return;
          }
          int n = done.incrementAndGet();
          if (n % 40 == 0 && foundIp.get() == null && !handle.isCancelled()) {
            postProgress(cb, handle, "Scanning... " + n + "/" + total + " checked");
          }
        }
      }));
    }

    pool.shutdown();
    for (int i = 0; i < futures.size(); i++) {
      if (handle.isCancelled() || foundIp.get() != null) break;
      try {
        futures.get(i).get();
      } catch (Throwable ignored) {}
    }
    pool.shutdownNow();

    if (handle.isCancelled()) return;
    String hit = foundIp.get();
    if (hit != null) {
      postResult(cb, handle, hit, foundInfo.get());
    } else {
      postResult(cb, handle, null, "No Civic HU (:5289) found across " + subnetInfo + ".");
    }
  }

  private static String probeHu(String ip) {
    boolean isLan = WifiNet.isLanIpv4(ip);
    int tcpMs = isLan ? TCP_TIMEOUT_MS : TS_TCP_TIMEOUT_MS;
    Socket s = null;
    try {
      s = WifiNet.createSocket(ip);
      s.connect(new InetSocketAddress(ip, BRIDGE_PORT), tcpMs);
    } catch (Throwable ignored) {
      if (s != null) try { s.close(); } catch (Throwable closeErr) {}
      if (!isLan) return null;
      Socket fallback = new Socket();
      try {
        fallback.connect(new InetSocketAddress(ip, BRIDGE_PORT), tcpMs);
        s = fallback;
      } catch (Throwable ignored2) {
        try { fallback.close(); } catch (Throwable closeErr) {}
        return null;
      }
    } finally {
      if (s != null) try { s.close(); } catch (Throwable ignored) {}
    }

    String res = probeHttp(ip, "/switch");
    if (res != null) return res;
    res = probeHttp(ip, "/tune");
    if (res != null) return res;
    return probeHttp(ip, "/health");
  }

  private static String probeHttp(String ip, String path) {
    int httpMs = WifiNet.isLanIpv4(ip) ? HTTP_TIMEOUT_MS : TS_HTTP_TIMEOUT_MS;
    HttpURLConnection c = null;
    InputStream in = null;
    try {
      c = WifiNet.openHttp(new URL("http://" + ip + ":" + BRIDGE_PORT + path));
      c.setRequestMethod("GET");
      c.setConnectTimeout(httpMs);
      c.setReadTimeout(httpMs);
      int code = c.getResponseCode();
      if (code != 200) return null;
      in = c.getInputStream();
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      byte[] buf = new byte[512];
      int n;
      while ((n = in.read(buf)) > 0 && bos.size() < 1024) bos.write(buf, 0, n);
      String body = bos.toString("UTF-8").replace('\n', ' ').trim();
      String low = body.toLowerCase();
      if (low.contains("mode=") || low.contains("fps=") || low.contains("dpi=")
          || low.contains("starport") || low.contains("phone") || low.contains("ap_ip=")
          || low.contains("active=") || low.contains("ok")) {
        return body.isEmpty() ? "waa_bridge online" : body;
      }
      return null;
    } catch (Throwable ignored) {
      return null;
    } finally {
      if (in != null) try { in.close(); } catch (Throwable ignored) {}
      if (c != null) c.disconnect();
    }
  }

  private static void postProgress(final Callback cb, final Handle handle, final String msg) {
    if (cb == null || handle.isCancelled()) return;
    UI.post(new Runnable() {
      @Override public void run() {
        if (!handle.isCancelled()) cb.onProgress(msg);
      }
    });
  }

  private static void postResult(final Callback cb, final Handle handle, final String ip, final String info) {
    if (cb == null || handle.isCancelled()) return;
    UI.post(new Runnable() {
      @Override public void run() {
        if (!handle.isCancelled()) cb.onResult(ip, info);
      }
    });
  }

  static String extractHost(String raw) {
    if (raw == null) return "";
    String s = raw.trim();
    if (s.startsWith("http://")) s = s.substring(7);
    else if (s.startsWith("https://")) s = s.substring(8);
    int slash = s.indexOf('/');
    if (slash >= 0) s = s.substring(0, slash);
    int colon = s.indexOf(':');
    if (colon >= 0) s = s.substring(0, colon);
    return s.trim();
  }

  private static boolean isValidIpv4(String s) {
    if (s == null || s.isEmpty()) return false;
    String[] parts = s.split("\\.");
    if (parts.length != 4) return false;
    try {
      for (int i = 0; i < 4; i++) {
        int v = Integer.parseInt(parts[i]);
        if (v < 0 || v > 255) return false;
      }
      return true;
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static String join(List<String> items, String sep) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) sb.append(sep);
      sb.append(items.get(i));
    }
    return sb.toString();
  }
}
