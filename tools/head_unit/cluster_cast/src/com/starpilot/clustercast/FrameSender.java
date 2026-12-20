package com.starpilot.clustercast;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

// Streams [u32 big-endian length][JPEG bytes] over TCP to the HU's ClusterStreamRelay (:5290).
// Supports comma-separated host failover and auto-fallback between direct HU (192.168.77.1)
// and comma Tailscale relay (100.112.167.48), working both with and without Tailscale.
public final class FrameSender {
  private static final String DIRECT_HU = "192.168.77.1";
  private static final String COMMA_TS = "100.112.167.48";

  private final String[] hosts;
  private final int port;
  private final int quality;
  private Socket sock;
  private DataOutputStream out;
  private volatile String activeHost;
  private final ByteArrayOutputStream baos = new ByteArrayOutputStream(32768);
  private long lastConnectAttempt;

  public FrameSender(String hostSpec, int port, int quality) {
    List<String> list = new ArrayList<String>();
    if (hostSpec != null) {
      for (String part : hostSpec.split(",")) {
        String h = part.trim();
        if (!h.isEmpty() && !list.contains(h)) list.add(h);
      }
    }
    if (list.isEmpty()) list.add(DIRECT_HU);
    // Auto-pair direct HU and comma Tailscale relay so both paths work seamlessly
    if (list.contains(DIRECT_HU) && !list.contains(COMMA_TS)) list.add(COMMA_TS);
    if (list.contains(COMMA_TS) && !list.contains(DIRECT_HU)) list.add(DIRECT_HU);
    this.hosts = list.toArray(new String[0]);
    this.port = port;
    this.quality = quality;
  }

  public String getActiveHost() {
    return activeHost;
  }

  public int send(Bitmap bmp) {
    if (bmp == null) return -1;
    if (!ensureConnected()) return -1;
    try {
      baos.reset();
      bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos);
      int len = baos.size();
      if (len <= 0 || len > 512 * 1024) return -1;
      out.writeInt(len);
      baos.writeTo(out);
      out.flush();
      return len;
    } catch (Throwable t) {
      close();
      return -1;
    }
  }

  private boolean ensureConnected() {
    if (sock != null && !sock.isClosed() && out != null) return true;
    long now = System.currentTimeMillis();
    if (now - lastConnectAttempt < 1500) return false;
    lastConnectAttempt = now;
    for (String h : hosts) {
      int timeoutMs = h.startsWith("192.168.") ? 800 : 2500;
      try {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(h, port), timeoutMs);
        s.setTcpNoDelay(true);
        s.setSoTimeout(5000);
        sock = s;
        out = new DataOutputStream(s.getOutputStream());
        activeHost = h;
        return true;
      } catch (Throwable ignored) {
        close();
      }
    }
    return false;
  }

  public void close() {
    if (out != null) try { out.close(); } catch (Throwable ignored) {}
    if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
    out = null;
    sock = null;
    activeHost = null;
  }
}
