package com.starpilot.aaroad;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

// Relays custom phone-to-cluster JPEG frames (TCP 192.168.77.1:5290 -> LocalSocket "aaroad.cstream").
// Runs in cn.autohack.hondahack, which holds INTERNET permission; externaldisplay connects
// over the abstract local socket and renders frames in ClusterStreamView.
// Wire protocol (both hops): [u32 big-endian length][JPEG bytes], max 512 KB per frame.
// Kill switch: /data/local/tmp/waa_no_cstream.
final class ClusterStreamRelay {
  static final String SOCKET_NAME = "aaroad.cstream";
  static final String BIND_IP = "192.168.77.1";
  static final int TCP_PORT = 5290;
  static final int MAX_FRAME = 512 * 1024;
  static final String KILL_FILE = "/data/local/tmp/waa_no_cstream";

  private static boolean started;
  private static final Object clientLock = new Object();
  private static final Object phoneLock = new Object();
  private static final Object bufLock = new Object();
  private static final byte[] FRAME_BUF = new byte[MAX_FRAME];
  private static volatile DataOutputStream meterOut;
  private static volatile LocalSocket meterSock;
  private static volatile Socket activePhoneSock;

  static synchronized void install(String pkg, String process) {
    if (started || !Relay.PKG.equals(pkg) || !Relay.PKG.equals(process)) return;
    if (new File(KILL_FILE).exists()) return;
    started = true;

    Thread localAccept = new Thread(new Runnable() {
      @Override
      public void run() {
        LocalServerSocket srv;
        try {
          srv = new LocalServerSocket(SOCKET_NAME);
        } catch (Throwable e) {
          Xlog.log("aaroad: cstream local listen failed: " + e);
          return;
        }
        Xlog.log("aaroad: cstream relay listening on @" + SOCKET_NAME);
        while (true) {
          try {
            LocalSocket s = srv.accept();
            synchronized (clientLock) {
              closeQuietly(meterSock);
              meterSock = s;
              meterOut = new DataOutputStream(s.getOutputStream());
            }
            Xlog.log("aaroad: cstream meter connected");
          } catch (Throwable e) {
            Xlog.log("aaroad: cstream local accept error: " + e);
          }
        }
      }
    }, "cstream-local");
    localAccept.setDaemon(true);
    localAccept.start();

    Thread tcpAccept = new Thread(new Runnable() {
      @Override
      public void run() {
        while (true) {
          ServerSocket srv = null;
          try {
            srv = new ServerSocket();
            srv.setReuseAddress(true);
            srv.bind(new InetSocketAddress(InetAddress.getByName(BIND_IP), TCP_PORT));
            Xlog.log("aaroad: cstream tcp listening on " + BIND_IP + ":" + TCP_PORT);
            while (true) {
              final Socket c = srv.accept();
              c.setTcpNoDelay(true);
              c.setSoTimeout(8000);
              synchronized (phoneLock) {
                closeQuietly(activePhoneSock);
                activePhoneSock = c;
              }
              Xlog.log("aaroad: cstream phone connected " + c.getInetAddress().getHostAddress());
              Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                  try {
                    servePhone(c);
                  } catch (Throwable e) {
                    Xlog.log("aaroad: cstream phone ended: " + e);
                  } finally {
                    synchronized (phoneLock) {
                      if (activePhoneSock == c) activePhoneSock = null;
                    }
                    closeQuietly(c);
                  }
                }
              }, "cstream-phone");
              reader.setDaemon(true);
              reader.start();
            }
          } catch (Throwable e) {
            Xlog.log("aaroad: cstream tcp listen " + BIND_IP + ":" + TCP_PORT + " error: " + e);
          } finally {
            if (srv != null) try { srv.close(); } catch (Throwable ignored) {}
          }
          try { Thread.sleep(3000); } catch (InterruptedException ie) { return; }
        }
      }
    }, "cstream-tcp");
    tcpAccept.setDaemon(true);
    tcpAccept.start();
  }

  private static void servePhone(Socket c) throws Exception {
    DataInputStream in = new DataInputStream(c.getInputStream());
    long frames = 0;
    while (true) {
      int len = in.readInt();
      if (len <= 0 || len > MAX_FRAME) {
        throw new IllegalArgumentException("bad frame len=" + len);
      }
      synchronized (bufLock) {
        if (activePhoneSock != c) return;
        in.readFully(FRAME_BUF, 0, len);
        if (new File(KILL_FILE).exists()) continue;
        synchronized (clientLock) {
          if (activePhoneSock != c) return;
          DataOutputStream out = meterOut;
          if (out != null) {
            try {
              out.writeInt(len);
              out.write(FRAME_BUF, 0, len);
              out.flush();
            } catch (Throwable e) {
              closeQuietly(meterSock);
              meterSock = null;
              meterOut = null;
            }
          }
        }
      }
      frames++;
      if (frames == 1) Xlog.log("aaroad: cstream first frame forwarded (" + len + " B)");
    }
  }

  private static void closeQuietly(Socket s) {
    if (s != null) try { s.close(); } catch (Throwable ignored) {}
  }

  private static void closeQuietly(LocalSocket s) {
    if (s != null) try { s.close(); } catch (Throwable ignored) {}
  }

  private ClusterStreamRelay() {}
}
