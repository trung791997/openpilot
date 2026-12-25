package com.starpilot.clustercast;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

// Streams [u32 big-endian length][payload] over TCP to the HU's ClusterStreamRelay (:5290).
// Supports both H.264 Annex-B NAL packets (sendRaw) and legacy JPEG frames (send),
// with automatic failover between direct HU (192.168.77.1) and comma Tailscale relay (100.112.167.48).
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
  private boolean needCsd;

  public FrameSender(String hostSpec, int port, int quality) {
    List<String> list = new ArrayList<String>();
    if (hostSpec != null) {
      for (String part : hostSpec.split(",")) {
        String h = part.trim();
        if (!h.isEmpty() && !list.contains(h)) list.add(h);
      }
    }
    if (list.isEmpty()) list.add(DIRECT_HU);
    if (list.contains(DIRECT_HU) && !list.contains(COMMA_TS)) list.add(COMMA_TS);
    if (list.contains(COMMA_TS) && !list.contains(DIRECT_HU)) list.add(DIRECT_HU);
    this.hosts = list.toArray(new String[0]);
    this.port = port;
    this.quality = quality;
  }

  public String getActiveHost() {
    return activeHost;
  }

  public synchronized int sendRaw(byte[] data, int off, int len, byte[] csd) {
    if (data == null || len <= 0 || len > 512 * 1024) return -1;
    if (!ensureConnected()) return -1;
    try {
      if (needCsd && csd != null && csd.length > 0) {
        out.writeInt(csd.length);
        out.write(csd, 0, csd.length);
        needCsd = false;
      }
      out.writeInt(len);
      out.write(data, off, len);
      out.flush();
      return len;
    } catch (Throwable t) {
      close();
      return -1;
    }
  }

  public synchronized int send(Bitmap bmp) {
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
    if (now - lastConnectAttempt < 1200) return false;
    lastConnectAttempt = now;
    for (String h : hosts) {
      int timeoutMs = h.startsWith("192.168.") ? 700 : 2500;
      try {
        Socket s = WifiNet.createSocket(h);
        s.connect(new InetSocketAddress(h, port), timeoutMs);
        s.setTcpNoDelay(true);
        s.setSoTimeout(5000);
        sock = s;
        out = new DataOutputStream(s.getOutputStream());
        activeHost = h;
        needCsd = true;
        return true;
      } catch (Throwable ignored) {
        close();
      }
    }
    return false;
  }

  public synchronized void close() {
    if (out != null) try { out.close(); } catch (Throwable ignored) {}
    if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
    out = null;
    sock = null;
    activeHost = null;
    needCsd = true;
  }
}
