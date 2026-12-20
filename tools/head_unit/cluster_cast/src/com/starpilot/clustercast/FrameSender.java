package com.starpilot.clustercast;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

// Streams [u32 big-endian length][JPEG bytes] over TCP to the HU's ClusterStreamRelay (:5290).
public final class FrameSender {
  private final String host;
  private final int port;
  private final int quality;
  private Socket sock;
  private DataOutputStream out;
  private final ByteArrayOutputStream baos = new ByteArrayOutputStream(32768);
  private long lastConnectAttempt;

  public FrameSender(String host, int port, int quality) {
    this.host = host;
    this.port = port;
    this.quality = quality;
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
    try {
      Socket s = new Socket();
      s.connect(new InetSocketAddress(host, port), 3000);
      s.setTcpNoDelay(true);
      s.setSoTimeout(5000);
      sock = s;
      out = new DataOutputStream(s.getOutputStream());
      return true;
    } catch (Throwable t) {
      close();
      return false;
    }
  }

  public void close() {
    if (out != null) try { out.close(); } catch (Throwable ignored) {}
    if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
    out = null;
    sock = null;
  }
}
