package com.starpilot.aaroad;

import android.app.Service;
import android.content.pm.PackageManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.Looper;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicBoolean;

// Wireless Android Auto transport bridge hook inside com.mitsubishielectric.ada.app.androidauto.
// Listens on abstract LocalServerSocket("waa_gal") for connections from waa_bridge, wraps the
// accepted LocalSocket in LocalBackedSocket (avoiding real INET socket creation because the stock
// AA app lacks INTERNET permission), and feeds a TcpConnection into startConnectionEstablishing.
public final class Waa {
  private static final String PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static final String BRIDGE_PKG = "com.starpilot.waabridge";
  private static final String SOCKET_NAME = "waa_gal";
  private static final String SERVICE_CLASS = PKG + ".AndroidAutoService";
  private static final String TCP_CONN_CLASS = "com.google.android.projection.transport.net.TcpConnection";
  private static final String TCP_TRANSPORT_CLASS = "com.google.android.projection.transport.net.TcpTransport";
  private static final String WAA_SOCKET_FIELD = "waaSocket";
  private static final int DEFAULT_PORT = 5288;

  private static boolean installed;
  private static boolean serverStarted;
  private static volatile Service activeService;
  private static volatile ClassLoader appCl;
  // Our stand-in for PhoneCoordination's IAndroidAutoControlCallback (set only when stock one is null).
  private static volatile Object ourCallback;
  private static final AtomicBoolean launched = new AtomicBoolean();
  private static final AtomicBoolean polling = new AtomicBoolean();
  private static volatile int cbGen = 0;
  private static final android.os.Binder CB_BINDER = new android.os.Binder();

  public static synchronized void install(String pkg, String proc, ClassLoader cl) {
    if (installed || !PKG.equals(pkg) || !PKG.equals(proc)) return;

    appCl = cl;
    final Class<?> serviceCls = XposedHelpers.findClass(SERVICE_CLASS, cl);
    final Class<?> tcpConnCls = XposedHelpers.findClass(TCP_CONN_CLASS, cl);
    final Class<?> tcpTransportCls = XposedHelpers.findClass(TCP_TRANSPORT_CLASS, cl);
    installed = true;

    XposedHelpers.findAndHookMethod(serviceCls, "onCreate", new XC_MethodHook() {
      @Override
      protected void afterHookedMethod(MethodHookParam param) {
        activeService = (Service) param.thisObject;
        Xlog.log("waa: AndroidAutoService created");
        ensureServerStarted(tcpConnCls);
      }
    });

    XposedHelpers.findAndHookMethod(tcpConnCls, "onStart", new XC_MethodReplacement() {
      @Override
      protected Object replaceHookedMethod(MethodHookParam param) throws Throwable {
        final Object conn = param.thisObject;
        final Object sockObj = XposedHelpers.getAdditionalInstanceField(conn, WAA_SOCKET_FIELD);
        if (sockObj == null) {
          return XposedBridge.invokeOriginalMethod(param.method, conn, param.args);
        }
        final Socket sock = (Socket) sockObj;
        Thread t = new Thread(new Runnable() {
          @Override
          public void run() {
            Object cb = null;
            try {
              cb = XposedHelpers.getObjectField(conn, "mCallback");
              Object transport = XposedHelpers.newInstance(tcpTransportCls, sock);
              Xlog.log("waa: TcpTransport created " + transport);
              if (cb != null) {
                // onConnected -> initializeServices -> ServiceManager.init creates mLatch only AFTER it has
                // started the binds; onServiceConnected (main thread) then calls finish() -> mLatch.countDown().
                // Running init on this worker thread lets finish() race ahead of mLatch and NPE, so run
                // onConnected on the main looper, where the callbacks queue behind init.
                final Object fcb = cb;
                final Object ftransport = transport;
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                  @Override
                  public void run() {
                    try {
                      XposedHelpers.callMethod(fcb, "onConnected", ftransport);
                      Xlog.log("waa: TcpTransport connected (onConnected on main thread)");
                    } catch (Throwable e) {
                      Xlog.log("waa: onConnected failed: " + e);
                      closeQuietly(sock);
                    }
                  }
                });
              } else {
                Xlog.log("waa: mCallback null on TcpConnection");
                closeQuietly(sock);
              }
            } catch (Throwable t) {
              Xlog.log("waa: TcpTransport start failed: " + t);
              closeQuietly(sock);
              if (cb != null) {
                try {
                  XposedHelpers.callMethod(cb, "onDisconnected");
                } catch (Throwable cbErr) {
                  Xlog.log("waa: onDisconnected failed: " + cbErr);
                }
              }
            }
          }
        }, "waa-tcp-start");
        t.setDaemon(true);
        t.start();
        return null;
      }
    });

    installDiagnostics(serviceCls, cl);

    Xlog.log("waa: hooks installed");
  }

  private static final String TRANSPORT_CLASS = "com.google.android.projection.protocol.Transport";
  // The stock path (onConnected -> initializeServices -> $18 -> startGAL) only reaches startGAL after
  // all service binds succeed and the Bluetooth branch is skipped. If startGAL has not run this long
  // after a wireless onConnected, the watchdog calls it directly (the HU never speaks first otherwise).
  private static final long START_GAL_WATCHDOG_MS = 300;
  private static final long SERVICES_BIND_TIMEOUT_MS = 6000;
  private static volatile long connectedMs;
  private static volatile long servicesBoundMs;
  private static volatile long lastStartGalMs;
  // Set when startGAL has been entered for the current connection (stock or watchdog); reset in onConnected.
  private static final AtomicBoolean galStarted = new AtomicBoolean();
  private static final ThreadLocal<Boolean> directCallTl = new ThreadLocal<Boolean>();
  private static final DirectFlag directCall = new DirectFlag();

  private static final class DirectFlag {
    boolean get() {
      return Boolean.TRUE.equals(directCallTl.get());
    }

    void set(boolean v) {
      directCallTl.set(v);
    }
  }

  // No-video watchdog. After startGAL(UsbHostTransport) returns, wait WD_MS; if the decoder-input hook
  // (hookVtime: ProjectionRenderer.decodeBuffer, same process and class loader as the startGAL hook) has seen no
  // frame since, kill this process; the head unit respawns the AA app, which is what fixes the stuck state by hand.
  // Limits survive the kill in a file: at most 1 kill per 90 s and 3 per 30 min. Kill switch: waa_no_watchdog.
  private static final String NO_WATCHDOG = "/data/local/tmp/waa_no_watchdog";
  private static final long WD_MS = 12000, WD_TCP_MS = 20000, WD_MIN_GAP_MS = 90000, WD_WIN_MS = 30 * 60000L;
  private static final int WD_MAX_IN_WIN = 3;
  private static volatile long vidFrames = 0;  // decoder-input frames since process start; counted even if vtime is off
  private static volatile int wdGen = 0;

  private static void wdCancel() {
    wdGen++;
  }

  private static void wdArm(final Object svc, final long waitMs, final String kind) {
    try {
      final int gen = ++wdGen;
      final long base = vidFrames;
      Thread t = new Thread(new Runnable() {
        @Override
        public void run() {
          try {
            Thread.sleep(waitMs);
            if (gen != wdGen || vidFrames != base) return;
            if (new java.io.File(NO_WATCHDOG).exists()) return;
            Object gal = null;
            try {
              gal = XposedHelpers.getObjectField(svc, "mGal");
            } catch (Throwable ignored) {
            }
            long secs = waitMs / 1000L;
            if (!wdAllowKill()) {
              Xlog.log("waa: watchdog: no video " + secs + " s after " + kind + " startGAL, kill limit reached, doing nothing");
              return;
            }
            Xlog.log("waa: watchdog: no video " + secs + " s after " + kind + " startGAL, restarting AA process (mGal=" + gal + ")");
            android.os.Process.killProcess(android.os.Process.myPid());
          } catch (Throwable e) {
            try {
              Xlog.log("waa: watchdog error: " + e);
            } catch (Throwable ignored) {
            }
          }
        }
      }, "waa-watchdog");
      t.setDaemon(true);
      t.start();
    } catch (Throwable e) {
      Xlog.log("waa: watchdog arm failed: " + e);
    }
  }

  // Reads kill timestamps (ms since epoch, one per line), applies the limits, and records this kill.
  // Own data dir first (the AA uid owns it); /data/local/tmp is shell-owned 0771 so the uid cannot create files
  // there, it is used only if a writable file already exists. Any I/O failure -> no kill (fail safe).
  private static synchronized boolean wdAllowKill() {
    try {
      java.io.File f = new java.io.File("/data/data/" + PKG + "/waa_wd_kills.txt");
      java.io.File alt = new java.io.File("/data/local/tmp/waa_wd_kills.txt");
      if (!f.exists() && alt.exists() && alt.canWrite()) f = alt;
      long now = System.currentTimeMillis();
      java.util.ArrayList<Long> keep = new java.util.ArrayList<Long>();
      if (f.exists()) {
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
        try {
          String line;
          while ((line = r.readLine()) != null) {
            try {
              long v = Long.parseLong(line.trim());
              if (v <= now && now - v < WD_WIN_MS) keep.add(v);
            } catch (NumberFormatException ignored) {
            }
          }
        } finally {
          r.close();
        }
      }
      if (keep.size() >= WD_MAX_IN_WIN) return false;
      for (long v : keep) if (now - v < WD_MIN_GAP_MS) return false;
      keep.add(now);
      java.io.FileWriter w = new java.io.FileWriter(f, false);
      try {
        for (long v : keep) w.write(v + "\n");
      } finally {
        w.close();
      }
      return true;
    } catch (Throwable e) {
      Xlog.log("waa: watchdog: rate-limit file error, not killing: " + e);
      return false;
    }
  }

  // USB takeover: a live wireless session leaves mGal set, so startGAL(UsbHostTransport) returns at once and
  // finishGAL CONNECT_ERROR repeats. End the stale session with the app's own teardown (mFinishRunnable =
  // AndroidAutoService$5: "finish Gal", then under mGalLock mGal.stop(); mGal = null), then let startGAL run.
  // startGAL and mFinishRunnable both run on the main looper (mHandler = new Handler() in onCreate), so on the
  // main thread the runnable is run inline (posting it and polling would wait for ourselves).
  private static final String NO_USBTAKEOVER = "/data/local/tmp/waa_no_usbtakeover";
  // Transport class of the startGAL call that set the current mGal; takeover only ends a non-USB (wireless) session.
  private static volatile String galTransport = null;
  private static volatile Object galRecorded = null;

  private static void usbTakeover(XC_MethodHook.MethodHookParam param) {
    try {
      if (new java.io.File(NO_USBTAKEOVER).exists()) return;
      Object transport = param.args[0];
      if (transport == null) return;
      String tName = transport.getClass().getName();
      boolean isUsb = tName.contains("UsbHostTransport");
      boolean isTcp = tName.contains("TcpTransport");
      if (!isUsb && !isTcp) return;
      final Object svc = param.thisObject;
      Object gal = XposedHelpers.getObjectField(svc, "mGal");
      if (gal == null) return;
      String old = galTransport;
      String tag = isUsb ? "usb takeover" : "waa takeover";
      if (isUsb && (old == null || old.contains("UsbHostTransport"))) {
        Xlog.log("waa: " + tag + ": skip, current session transport=" + old);
        return;
      }
      Xlog.log("waa: " + tag + ": ending stale session (old gal=" + gal + ", old transport=" + old + ", new transport=" + transport + ")");
      final Runnable fin = (Runnable) XposedHelpers.getObjectField(svc, "mFinishRunnable");
      final Object cb = XposedHelpers.getObjectField(svc, "mAndroidAutoControlCallback");
      long t0 = System.currentTimeMillis();
      boolean onMain = Looper.myLooper() == Looper.getMainLooper();
      if (onMain) {
        fin.run();
      } else {
        Handler h = (Handler) XposedHelpers.getObjectField(svc, "mHandler");
        h.post(fin);
        while (XposedHelpers.getObjectField(svc, "mGal") != null && System.currentTimeMillis() - t0 < 3000) {
          Thread.sleep(50);
        }
      }
      long dt = System.currentTimeMillis() - t0;
      if (XposedHelpers.getObjectField(svc, "mGal") != null) {
        try {
          Object lock = XposedHelpers.getObjectField(svc, "mGalLock");
          synchronized (lock) {
            Object stale = XposedHelpers.getObjectField(svc, "mGal");
            if (stale != null) {
              try { XposedHelpers.callMethod(stale, "stop"); } catch (Throwable ignored) {}
              XposedHelpers.setObjectField(svc, "mVideoFocus", -1);
              XposedHelpers.setObjectField(svc, "mGal", null);
            }
          }
          Xlog.log("waa: " + tag + ": force-cleared mGal after " + dt + " ms");
        } catch (Throwable ft) {
          Xlog.log("waa: " + tag + ": force-clear failed: " + ft);
        }
      } else {
        Xlog.log("waa: " + tag + ": cleared after " + dt + " ms");
      }
      // mFinishRunnable nulls the UI control callback; keep it for the new session.
      if (cb != null && XposedHelpers.getObjectField(svc, "mAndroidAutoControlCallback") == null) {
        XposedHelpers.setObjectField(svc, "mAndroidAutoControlCallback", cb);
        Xlog.log("waa: " + tag + ": control callback restored");
      }
    } catch (Throwable t) {
      Xlog.log("waa: session takeover failed: " + t);
    }
  }

  private static void installDiagnostics(Class<?> serviceCls, ClassLoader cl) {
    final Class<?> transportCls;
    try {
      transportCls = XposedHelpers.findClass(TRANSPORT_CLASS, cl);
    } catch (Throwable t) {
      Xlog.log("waa: Transport class not found: " + t);
      return;
    }
    try {
      XposedHelpers.findAndHookMethod(serviceCls, "onConnected", transportCls, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          final long t0 = System.currentTimeMillis();
          connectedMs = t0;
          servicesBoundMs = 0;
          galStarted.set(false);
          Xlog.log("waa: AndroidAutoService.onConnected transport=" + param.args[0]);
          new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
              if (connectedMs == t0 && servicesBoundMs == 0 && !galStarted.get()) {
                Xlog.log("waa: services never bound (no onDone/onFail " + SERVICES_BIND_TIMEOUT_MS
                    + " ms after onConnected); not calling startGAL");
              }
            }
          }, SERVICES_BIND_TIMEOUT_MS);
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: onConnected hook failed: " + t);
    }
    try {
      Class<?> resultCls = XposedHelpers.findClass(PKG + ".AndroidAutoService$6", cl);
      XposedHelpers.findAndHookMethod(resultCls, "onDone", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          final long t0 = connectedMs;
          servicesBoundMs = System.currentTimeMillis();
          Xlog.log("waa: services bound (onDone) " + (servicesBoundMs - t0) + " ms after onConnected");
          final Object svc;
          final Object transport;
          try {
            svc = XposedHelpers.getObjectField(param.thisObject, "this$0");
            transport = XposedHelpers.getObjectField(svc, "mTransport");
          } catch (Throwable t) {
            Xlog.log("waa: onDone: cannot read service/transport: " + t);
            return;
          }
          new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
              if (connectedMs != t0 || galStarted.get()) return;
              Xlog.log("waa: startGAL not reached " + START_GAL_WATCHDOG_MS
                  + " ms after services bound; calling it directly");
              // The stock startGAL hook lets the first caller through; our CAS marks this one as started.
              if (!galStarted.compareAndSet(false, true)) return;
              try {
                directCall.set(true);
                XposedHelpers.callMethod(svc, "startGAL", transport);
              } catch (Throwable t) {
                Xlog.log("waa: direct startGAL failed: " + t);
              } finally {
                directCall.set(false);
              }
            }
          }, START_GAL_WATCHDOG_MS);
        }
      });
      XposedHelpers.findAndHookMethod(resultCls, "onFail", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          servicesBoundMs = -1;
          Xlog.log("waa: services bind FAILED");
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: onDone/onFail hook failed: " + t);
    }
    try {
      XposedHelpers.findAndHookMethod(serviceCls, "startGAL", transportCls, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          wdCancel();
          usbTakeover(param);
          // Our own direct call (watchdog) already holds the flag and passes via this thread-local-free
          // check: a second entry while the flag is set and no direct call is in flight is skipped.
          if (directCall.get()) {
            lastStartGalMs = System.currentTimeMillis();
          } else if (!galStarted.compareAndSet(false, true)) {
            Xlog.log("waa: startGAL skipped (already started)");
            param.setResult(null);
            return;
          } else {
            lastStartGalMs = System.currentTimeMillis();
          }
          Xlog.log("waa: startGAL begin transport=" + param.args[0]);
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          Xlog.log("waa: startGAL returned" + (param.getThrowable() != null ? " throwable=" + param.getThrowable() : ""));
          try {
            if (param.args[0] != null) {
              String tn = param.args[0].getClass().getName();
              if (tn.contains("UsbHostTransport")) wdArm(param.thisObject, WD_MS, "USB");
              else if (tn.contains("TcpTransport")) wdArm(param.thisObject, WD_TCP_MS, "wireless");
            }
          } catch (Throwable ignored) {
          }
          try {
            // Record only when this call created a new mGal; a call turned away (mGal already set) must not
            // relabel the running session with its own transport.
            Object g = XposedHelpers.getObjectField(param.thisObject, "mGal");
            if (g != null && g != galRecorded && param.args[0] != null) {
              galRecorded = g;
              galTransport = param.args[0].getClass().getName();
            }
          } catch (Throwable ignored) {
          }
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: startGAL hook failed: " + t);
    }
    try {
      Class<?> bindCls = XposedHelpers.findClass(PKG + ".service.ServiceManager$ServiceConnectionBind", cl);
      XposedHelpers.findAndHookMethod(bindCls, "finish", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          Object mgr = null;
          Object latch = null;
          try {
            mgr = XposedHelpers.getObjectField(param.thisObject, "this$0");
            latch = XposedHelpers.getObjectField(mgr, "mLatch");
          } catch (Throwable t) {
            Xlog.log("waa: finish: could not read mLatch: " + t);
          }
          Xlog.log("waa: ServiceConnectionBind.finish thread=" + Thread.currentThread().getName()
              + " mLatch=" + latch);
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: finish hook failed: " + t);
    }
    try {
      XposedHelpers.findAndHookMethod(serviceCls, "initializeServices", Runnable.class, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          Xlog.log("waa: initializeServices begin (binding HU services)");
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: initializeServices hook failed: " + t);
    }
    try {
      XposedHelpers.findAndHookMethod(serviceCls, "finishGAL",
          XposedHelpers.findClass(PKG + ".StateManager$Error", cl), new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          Xlog.log("waa: finishGAL error=" + param.args[0]);
        }
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          clearOurCallback(param.thisObject);
          VendorTunnel.publishAaVideo(-1);  // GAL gone: the map goes back to its normal frame cap
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: finishGAL hook failed: " + t);
    }
    hookVideoFocus(cl);
    hookTune(cl);
    hookVtime(cl);
    hookDecoderPriority(cl);
    hookSkipBluetooth(cl);
  }

  // Answers the launcher's Smartphone-tile hook (Tile.java): one byte, '1' when a GAL session exists.
  private static void startStateServer() {
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        LocalServerSocket srv;
        try {
          srv = new LocalServerSocket(Tile.STATE_SOCKET);
        } catch (Throwable e) {
          Xlog.log("waa: state socket bind failed: " + e);
          return;
        }
        while (true) {
          LocalSocket c = null;
          try {
            c = srv.accept();
            OutputStream o = c.getOutputStream();
            o.write(VendorTunnel.aaSessionLive() ? '1' : '0');
            o.flush();
          } catch (Throwable e) {
            // keep serving
          } finally {
            closeQuietly(c);
          }
        }
      }
    }, "waa-state");
    t.setDaemon(true);
    t.start();
  }

  // --- Video tuning (Peter-approved test): 60 fps and an optional DPI override, read from
  // /data/local/tmp/aa_tune.properties at every startGAL (Settings.getFps runs once per startGAL, before
  // VideoSink.nearestVideoConfiguration). Keys: fps (30|60, default 60), dpi (int, 0/missing = stock).
  // Any error -> fps 60, dpi stock; the file is never created.
  private static volatile int tuneFps = 60;
  private static volatile int tuneDpi = 0;
  private static volatile int tuneVtime = 1;  // aa_tune.properties vtime: 1 (default) = frame-timing log, 0 = off

  private static void loadTune() {
    int fps = 60, dpi = 0, vt = 1;
    java.io.FileInputStream in = null;
    try {
      java.io.File f = new java.io.File("/data/local/tmp/aa_tune.properties");
      if (f.isFile()) {
        java.util.Properties p = new java.util.Properties();
        in = new java.io.FileInputStream(f);
        p.load(in);
        try {
          int v = Integer.parseInt(p.getProperty("fps", "60").trim());
          if (v == 30 || v == 60) fps = v;
        } catch (Throwable ignored) {
        }
        try {
          int v = Integer.parseInt(p.getProperty("dpi", "0").trim());
          if (v > 0 && v < 1000) dpi = v;
        } catch (Throwable ignored) {
        }
        try {
          vt = Integer.parseInt(p.getProperty("vtime", "1").trim()) == 0 ? 0 : 1;
        } catch (Throwable ignored) {
        }
      }
    } catch (Throwable ignored) {
    } finally {
      if (in != null) {
        try {
          in.close();
        } catch (Throwable ignored) {
        }
      }
    }
    tuneFps = fps;
    tuneDpi = dpi;
    tuneVtime = vt;
  }

  private static int fpsEnumNumber(ClassLoader cl, String name) throws Throwable {
    Class<?> e = XposedHelpers.findClass("com.google.android.projection.proto.Protos$VideoFrameRateType", cl);
    Object v = Enum.valueOf((Class) e, name);
    return (Integer) e.getMethod("getNumber").invoke(v);
  }

  // --- Frame-timing diagnostic (Peter-approved). ARRIVAL = ProjectionRenderer.decodeBuffer(VideoFrame), where the
  // GAL video sink hands an encoded frame to the app (before the decoder). DECODED = MediaCodec.releaseOutputBuffer
  // (int,boolean), called by ProjectionRenderer$DecodeOutputThread for each decoded frame; filtered to the
  // renderer's own mCodec instance. One log line per 5 s while frames flow. Fixed arrays, no per-frame allocation.
  // Any exception turns it off for the session (logged once). Gate: aa_tune.properties vtime=0.
  private static final int VT_N = 1024;  // ring size (power of two); >= 5 s of 60 fps
  private static final Object vtLock = new Object();
  private static final long[] vtInTs = new long[VT_N];     // arrival nanoTime by global in index
  private static final int[] vtInGap = new int[VT_N];      // us, this window
  private static final int[] vtOutGap = new int[VT_N];     // us, this window
  private static final int[] vtLag = new int[VT_N];        // us, arrival->decoded (FIFO by count), this window
  private static long vtInTotal, vtOutTotal, vtLastIn, vtLastOut, vtWinStart, vtBytes, vtInW, vtOutW;
  private static int vtInN, vtOutN, vtLagN;  // entries used in this window's arrays
  private static volatile boolean vtOff;
  private static volatile boolean decPrioLogged;
  private static volatile int lastBoostedCodecTid = -1;
  private static volatile Object vtCodec;
  private static java.lang.reflect.Field vtCodecField, vtDataField;

  private static void logAsync(final String line) {
    if (line == null) return;
    AsyncLog.post(new Runnable() {
      @Override
      public void run() {
        Xlog.log(line);
      }
    });
  }

  private static void vtFail(Throwable t) {
    if (!vtOff) {
      vtOff = true;
      Xlog.log("waa: vtime disabled: " + t);
    }
  }

  private static void vtResetLocked(long now) {
    vtInTotal = 0; vtOutTotal = 0; vtLastIn = 0; vtLastOut = 0; vtBytes = 0;
    vtInN = 0; vtOutN = 0; vtLagN = 0; vtInW = 0; vtOutW = 0; vtWinStart = now;
  }

  private static int vtPct(int[] a, int n, int pct) {
    return n == 0 ? 0 : a[Math.min(n - 1, (int) ((long) n * pct / 100))];
  }

  private static String vtReportLocked(long now) {
    long el = now - vtWinStart;
    if (el < 5000000000L) return null;
    int[] ig = java.util.Arrays.copyOf(vtInGap, vtInN), og = java.util.Arrays.copyOf(vtOutGap, vtOutN),
        lg = java.util.Arrays.copyOf(vtLag, vtLagN);
    java.util.Arrays.sort(ig); java.util.Arrays.sort(og); java.util.Arrays.sort(lg);
    int ik = 0, ok = 0;
    for (int v : ig) if (v > 50000) ik++;
    for (int v : og) if (v > 50000) ok++;
    double sec = el / 1e9;
    String line = String.format(java.util.Locale.US,
        "waa: vtime in=%d inFps=%.1f inGapP50/P90/max=%.1f/%.1f/%.1fms inGaps>50=%d out=%d outGapP50/P90/max=%.1f/%.1f/%.1fms"
        + " outGaps>50=%d queueLagP50/P90=%.1f/%.1f (arrival->decoded, matched FIFO by count) bytes=%dKB",
        vtInW, vtInW / sec,
        vtPct(ig, ig.length, 50) / 1000.0, vtPct(ig, ig.length, 90) / 1000.0, vtPct(ig, ig.length, 100) / 1000.0, ik,
        vtOutW,
        vtPct(og, og.length, 50) / 1000.0, vtPct(og, og.length, 90) / 1000.0, vtPct(og, og.length, 100) / 1000.0, ok,
        vtPct(lg, lg.length, 50) / 1000.0, vtPct(lg, lg.length, 90) / 1000.0, vtBytes / 1024);
    vtInN = 0; vtOutN = 0; vtLagN = 0; vtInW = 0; vtOutW = 0; vtBytes = 0; vtWinStart = now;
    return line;
  }

  // Idle > 3 s (session restart, codec reset) -> restart the FIFO counters so in/out stay aligned.
  private static void vtIdleCheckLocked(long now) {
    long last = Math.max(vtLastIn, vtLastOut);
    if (last != 0 && now - last > 3000000000L) vtResetLocked(now);
    if (vtWinStart == 0) vtWinStart = now;
  }

  private static void vtOnIn(Object renderer, Object frame) {
    long now = System.nanoTime();
    int bytes = 0;
    try {
      if (vtCodecField == null) {
        java.lang.reflect.Field f = renderer.getClass().getDeclaredField("mCodec");
        f.setAccessible(true);
        vtCodecField = f;
      }
      vtCodec = vtCodecField.get(renderer);
      if (vtDataField == null) {
        java.lang.reflect.Field f = frame.getClass().getField("data");
        vtDataField = f;
      }
      java.nio.ByteBuffer b = (java.nio.ByteBuffer) vtDataField.get(frame);
      if (b != null) bytes = b.remaining();
    } catch (Throwable t) {
      vtFail(t);
      return;
    }
    String report;
    synchronized (vtLock) {
      vtIdleCheckLocked(now);
      if (vtLastIn != 0 && vtInN < VT_N) vtInGap[vtInN++] = (int) Math.min(Integer.MAX_VALUE, (now - vtLastIn) / 1000);
      vtInTs[(int) (vtInTotal & (VT_N - 1))] = now;
      vtInTotal++; vtInW++;
      vtLastIn = now;
      vtBytes += bytes;
      report = vtReportLocked(now);
    }
    logAsync(report);
  }

  private static void vtOnOut(Object codec) {
    Object mine = vtCodec;
    if (mine == null || codec != mine) return;
    long now = System.nanoTime();
    String report;
    synchronized (vtLock) {
      vtIdleCheckLocked(now);
      if (vtLastOut != 0 && vtOutN < VT_N) vtOutGap[vtOutN++] = (int) Math.min(Integer.MAX_VALUE, (now - vtLastOut) / 1000);
      long k = vtOutTotal;
      if (k < vtInTotal && vtInTotal - k <= VT_N && vtLagN < VT_N) {
        vtLag[vtLagN++] = (int) Math.min(Integer.MAX_VALUE, (now - vtInTs[(int) (k & (VT_N - 1))]) / 1000);
      }
      vtOutTotal++; vtOutW++;
      vtLastOut = now;
      report = vtReportLocked(now);
    }
    logAsync(report);
  }

  private static void boostMediaCodecLooper() {
    try {
      java.io.File[] dirs = new java.io.File("/proc/self/task").listFiles();
      if (dirs == null) return;
      for (java.io.File d : dirs) {
        try {
          java.io.File cf = new java.io.File(d, "comm");
          if (!cf.canRead()) continue;
          String name;
          java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(cf));
          try {
            name = r.readLine();
          } finally {
            r.close();
          }
          if (name != null && name.trim().startsWith("MediaCodec_loop")) {
            int tid = Integer.parseInt(d.getName());
            android.os.Process.setThreadPriority(tid, android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
            if (tid != lastBoostedCodecTid) {
              lastBoostedCodecTid = tid;
              logAsync("waa: boosted MediaCodec_loop tid=" + tid + " to URGENT_DISPLAY (-8)");
            }
          }
        } catch (Throwable ignored) {
          // Sibling thread may exit between listFiles() and reading comm.
        }
      }
    } catch (Throwable t) {
      logAsync("waa: MediaCodec_loop priority boost failed: " + t);
    }
  }

  private static void hookDecoderPriority(final ClassLoader cl) {
    XC_MethodHook prioHook = new XC_MethodHook() {
      @Override
      protected void beforeHookedMethod(MethodHookParam param) {
        if (new java.io.File("/data/local/tmp/waa_no_uiboost").exists()) return;
        try {
          android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
          if (!decPrioLogged) {
            decPrioLogged = true;
            logAsync("waa: boosted ProjectionRenderer decode threads to URGENT_DISPLAY (-8)");
          }
          if (param.thisObject != null
              && param.thisObject.getClass().getName().endsWith("$DecodeInputThread")) {
            boostMediaCodecLooper();
          }
        } catch (Throwable t) {
          logAsync("waa: decode thread priority boost failed: " + t);
        }
      }
    };
    String[] classes = {
        PKG + ".video.ProjectionRenderer$DecodeInputThread",
        PKG + ".video.ProjectionRenderer$DecodeOutputThread"
    };
    for (String name : classes) {
      try {
        XposedHelpers.findAndHookMethod(name, cl, "run", prioHook);
      } catch (Throwable t) {
        Xlog.log("waa: decode priority hook failed (" + name + "): " + t);
      }
    }
  }

  private static void hookVtime(final ClassLoader cl) {
    try {
      XposedHelpers.findAndHookMethod(PKG + ".video.ProjectionRenderer", cl, "decodeBuffer",
          "com.google.android.projection.protocol.VideoFrame", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          vidFrames++;
          if (vtOff || tuneVtime == 0) return;
          try {
            vtOnIn(param.thisObject, param.args[0]);
          } catch (Throwable t) {
            vtFail(t);
          }
        }
      });
      XposedHelpers.findAndHookMethod("android.media.MediaCodec", cl, "releaseOutputBuffer", int.class, boolean.class,
          new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          if (vtOff || tuneVtime == 0) return;
          try {
            vtOnOut(param.thisObject);
          } catch (Throwable t) {
            vtFail(t);
          }
        }
      });
      Xlog.log("waa: vtime hooks installed");
    } catch (Throwable t) {
      Xlog.log("waa: vtime hooks failed, off: " + t);
    }
  }

  private static void hookTune(final ClassLoader cl) {
    try {
      // Settings.getFps(int): returns a Protos$VideoFrameRateType number; startGAL treats FPS_30 as 30, else 60.
      XposedHelpers.findAndHookMethod(PKG + ".settings.Settings", cl, "getFps", int.class, new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          try {
            loadTune();
            int stock = (Integer) param.getResult();
            int now = fpsEnumNumber(cl, tuneFps == 30 ? "VIDEO_FPS_30" : "VIDEO_FPS_60");
            param.setResult(now);
            Xlog.log("waa: tune fps stock=" + stock + " -> " + now + " (" + tuneFps + ")");
          } catch (Throwable t) {
            Xlog.log("waa: tune fps failed, stock: " + t);
          }
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: Settings.getFps hook failed: " + t);
    }
    try {
      // VideoSink.nearestVideoConfiguration(width, height, dpi, fps, decoderAdditionalDepth): arg index 2 = dpi.
      XposedHelpers.findAndHookMethod("com.google.android.projection.protocol.VideoSink", cl,
          "nearestVideoConfiguration", int.class, int.class, int.class, int.class, int.class, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          try {
            int d = tuneDpi;
            if (d > 0) {
              int stock = (Integer) param.args[2];
              param.args[2] = d;
              Xlog.log("waa: tune dpi stock=" + stock + " -> " + d);
            }
          } catch (Throwable t) {
            Xlog.log("waa: tune dpi failed, stock: " + t);
          }
        }
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          try {
            Xlog.log("waa: video config " + param.args[0] + "x" + param.args[1] + " req dpi=" + param.args[2]
                + " fps=" + param.args[3] + " -> " + param.getResult());
          } catch (Throwable ignored) {
          }
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: VideoSink.nearestVideoConfiguration hook failed: " + t);
    }
  }

  // GAL tells the HU whether the phone's projection is on its screen (focusMode 1) or not (2). Test-only signal
  // for throttling the cluster map while AA video runs; published to the map process by VendorTunnel.
  private static void hookVideoFocus(ClassLoader cl) {
    try {
      XposedHelpers.findAndHookMethod(PKG + ".AndroidAutoService$17", cl, "onVideoFocusModeChange",
          int.class, int.class, new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          try {
            VendorTunnel.publishAaVideo((Integer) param.args[0]);
          } catch (Throwable ignored) {
          }
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: onVideoFocusModeChange hook failed: " + t);
    }
  }

  private static void installCallbackIfMissing(final Service svc) {
    try {
      Object cur = XposedHelpers.getObjectField(svc, "mAndroidAutoControlCallback");
      if (cur != null) {
        Xlog.log("waa: mAndroidAutoControlCallback already set (" + cur.getClass().getName() + "); leaving it");
        return;
      }
      Class<?> cbCls = XposedHelpers.findClass(PKG + ".IAndroidAutoControlCallback", appCl);
      final Handler main = new Handler(Looper.getMainLooper());
      InvocationHandler h = new InvocationHandler() {
        @Override
        public Object invoke(Object proxy, Method m, Object[] args) {
          String n = m.getName();
          if (m.getDeclaringClass() == Object.class) {
            if ("equals".equals(n)) return proxy == args[0];
            if ("hashCode".equals(n)) return System.identityHashCode(proxy);
            return "waa-cb";
          }
          if ("asBinder".equals(n)) return CB_BINDER;
          StringBuilder a = new StringBuilder();
          if (args != null) for (int i = 0; i < args.length; i++) a.append(i > 0 ? "," : "").append(args[i]);
          Xlog.log("waa: cb." + n + "(" + a + ")");
          if ("onViewCaution".equals(n)) {
            main.postDelayed(new Runnable() {
              @Override
              public void run() {
                try {
                  Object binder = XposedHelpers.getObjectField(svc, "mAndroidAutoControlBinder");
                  XposedHelpers.callMethod(binder, "startBluetoothConnect");
                  Xlog.log("waa: auto-answered caution via startBluetoothConnect()");
                  attemptLaunch(svc, "after-caution");
                  startPoll(svc, main);
                } catch (Throwable t) {
                  Xlog.log("waa: auto-answer failed: " + t);
                }
              }
            }, 500);
          }
          if ("onChangeState".equals(n) || "onConnectionTelop".equals(n) || "onPairingRequest".equals(n)) {
            final String why = "cb." + n;
            main.postDelayed(new Runnable() {
              @Override
              public void run() {
                attemptLaunch(svc, why);
              }
            }, 300);
          }
          Class<?> rt = m.getReturnType();
          if (rt == boolean.class) return Boolean.FALSE;
          if (rt == int.class) return 0;
          return null;
        }
      };
      Object proxy = Proxy.newProxyInstance(appCl, new Class<?>[] { cbCls }, h);
      ourCallback = proxy;
      XposedHelpers.setObjectField(svc, "mAndroidAutoControlCallback", proxy);
      Xlog.log("waa: installed our IAndroidAutoControlCallback");
    } catch (Throwable t) {
      Xlog.log("waa: installCallbackIfMissing failed: " + t);
    }
  }

  private static String stateName() {
    try {
      java.lang.reflect.Method gi = XposedHelpers.findClass(PKG + ".StateManager", appCl).getDeclaredMethod("getInstance");
      gi.setAccessible(true);
      Object sm = gi.invoke(null);
      return String.valueOf(XposedHelpers.callMethod(sm, "getState"));
    } catch (Throwable t) {
      return "err:" + t;
    }
  }

  private static synchronized void attemptLaunch(Service svc, String reason) {
    if (launched.get()) return;
    Object binder;
    try {
      binder = XposedHelpers.getObjectField(svc, "mAndroidAutoControlBinder");
    } catch (Throwable t) {
      Xlog.log("waa: attemptLaunch(" + reason + ") no binder: " + t);
      return;
    }
    Object cs;
    try { cs = XposedHelpers.callMethod(binder, "canStartAndroidAutoApplication"); } catch (Throwable t) { cs = "err:" + t; }
    Xlog.log("waa: state=" + stateName() + " canStart=" + cs + " (" + reason + ")");
    if (!Boolean.TRUE.equals(cs)) return;
    if (!launched.compareAndSet(false, true)) return;
    try {
      Object r = XposedHelpers.callMethod(binder, "startAndroidAutoApplication");
      Xlog.log("waa: startAndroidAutoApplication -> " + r);
    } catch (Throwable t) {
      Xlog.log("waa: startAndroidAutoApplication failed: " + t);
    }
  }

  private static void startPoll(final Service svc, final Handler main) {
    if (!polling.compareAndSet(false, true)) return;
    final int gen = cbGen;
    Xlog.log("waa: poll start (1 s x 30)");
    main.postDelayed(new Runnable() {
      int n = 0;
      @Override
      public void run() {
        if (gen != cbGen || launched.get()) {
          Xlog.log("waa: poll stop (" + (launched.get() ? "launched" : "finishGAL") + ")");
          return;
        }
        attemptLaunch(svc, "poll" + (++n));
        if (n >= 30) {
          Xlog.log("waa: poll gave up after 30 s, state=" + stateName());
          return;
        }
        main.postDelayed(this, 1000);
      }
    }, 1000);
  }

  // Stock skip-Bluetooth path: AndroidAutoService$16 (mSkipBluetooth, posted 8 s after
  // startConnectionEstablishing when mIsBluetoothSkip). With a callback registered it only sends
  // onPairingRequest + onViewCaution; with callback==null and state==AUTHENTICATION it runs the
  // stock changeState(AUTHENTICATED). We run the stock code with our proxy detached.
  private static void hookSkipBluetooth(ClassLoader cl) {
    try {
      Class<?> c = XposedHelpers.findClass(PKG + ".AndroidAutoService$16", cl);
      XposedHelpers.findAndHookMethod(c, "run", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          try {
            Object svc = XposedHelpers.getObjectField(param.thisObject, "this$0");
            String st = stateName();
            Object cur = XposedHelpers.getObjectField(svc, "mAndroidAutoControlCallback");
            Xlog.log("waa: skipBluetooth runnable: state=" + st + " ourCb=" + (cur != null && cur == ourCallback));
            if ("AUTHENTICATION".equals(st) && cur != null && cur == ourCallback) {
              XposedHelpers.setObjectField(svc, "mAndroidAutoControlCallback", null);
              param.setObjectExtra("waaSvc", svc);
              Xlog.log("waa: skipBluetooth: callback detached so stock path runs changeState(AUTHENTICATED)");
            }
          } catch (Throwable t) {
            Xlog.log("waa: skipBluetooth before failed: " + t);
          }
        }
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          Object svc = param.getObjectExtra("waaSvc");
          if (svc == null) return;
          try {
            if (ourCallback != null && XposedHelpers.getObjectField(svc, "mAndroidAutoControlCallback") == null) {
              XposedHelpers.setObjectField(svc, "mAndroidAutoControlCallback", ourCallback);
            }
            Xlog.log("waa: skipBluetooth: callback restored, state=" + stateName());
          } catch (Throwable t) {
            Xlog.log("waa: skipBluetooth after failed: " + t);
          }
        }
      });
    } catch (Throwable t) {
      Xlog.log("waa: skipBluetooth hook failed: " + t);
    }
  }

  private static void clearOurCallback(Object svc) {
    launched.set(false);
    polling.set(false);
    cbGen++;
    try {
      Object ours = ourCallback;
      if (ours != null && XposedHelpers.getObjectField(svc, "mAndroidAutoControlCallback") == ours) {
        XposedHelpers.setObjectField(svc, "mAndroidAutoControlCallback", null);
        ourCallback = null;
        Xlog.log("waa: cleared our callback on finishGAL");
      }
    } catch (Throwable t) {
      Xlog.log("waa: clearOurCallback failed: " + t);
    }
  }

  private static synchronized void ensureServerStarted(final Class<?> tcpConnCls) {
    if (serverStarted) return;
    serverStarted = true;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        runAcceptLoop(tcpConnCls);
      }
    }, "waa-gal");
    t.setDaemon(true);
    t.start();
    startStateServer();
  }

  private static void runAcceptLoop(Class<?> tcpConnCls) {
    LocalServerSocket server;
    try {
      server = new LocalServerSocket(SOCKET_NAME);
    } catch (Throwable t) {
      Xlog.log("waa: LocalServerSocket(" + SOCKET_NAME + ") bind failed: " + t);
      return;
    }
    Xlog.log("waa: listening on localabstract:" + SOCKET_NAME);
    final Handler mainHandler = new Handler(Looper.getMainLooper());
    while (true) {
      LocalSocket client = null;
      try {
        client = server.accept();
        Xlog.log("waa: accepted bridge connection on " + SOCKET_NAME);
        final Service svc = activeService;
        if (svc == null) {
          Xlog.log("waa: no active AndroidAutoService; closing client");
          closeQuietly(client);
          continue;
        }
        int peerUid = client.getPeerCredentials().getUid();
        int bridgeUid = resolveBridgeUid(svc);
        if (peerUid != 0 && (bridgeUid < 0 || peerUid != bridgeUid)) {
          Xlog.log("waa: rejected peer uid=" + peerUid);
          closeQuietly(client);
          continue;
        }

        Xlog.log("waa: peer uid=" + peerUid + " accepted (bridge uid=" + bridgeUid + ")");
        try {
          client.setReceiveBufferSize(512 * 1024);
          client.setSendBufferSize(256 * 1024);
        } catch (Throwable ignored) {
        }
        final LocalBackedSocket sock = new LocalBackedSocket(client);
        final Object conn = XposedHelpers.newInstance(tcpConnCls, DEFAULT_PORT);
        XposedHelpers.setAdditionalInstanceField(conn, WAA_SOCKET_FIELD, sock);

        mainHandler.post(new Runnable() {
          @Override
          public void run() {
            try {
              XposedHelpers.setBooleanField(svc, "mIsBluetoothSkip", true);
              installCallbackIfMissing(svc);
              XposedHelpers.callMethod(svc, "startConnectionEstablishing", conn);
              Xlog.log("waa: startConnectionEstablishing dispatched");
            } catch (Throwable t) {
              Xlog.log("waa: startConnectionEstablishing failed: " + t);
              closeQuietly(sock);
            }
          }
        });
      } catch (Throwable t) {
        Xlog.log("waa: accept loop error: " + t);
        closeQuietly(client);
      }
    }
  }

  private static int resolveBridgeUid(Service svc) {
    try {
      PackageManager pm = svc.getPackageManager();
      return pm.getApplicationInfo(BRIDGE_PKG, 0).uid;
    } catch (Throwable t) {
      return -1;
    }
  }

  private static void closeQuietly(LocalSocket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (Throwable ignored) {
    }
  }

  private static void closeQuietly(Socket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (Throwable ignored) {
    }
  }

  // Adapts an already-connected Android LocalSocket to java.net.Socket for TcpTransport.
  //
  // TcpTransport.java calls only Socket.getInputStream(), Socket.getOutputStream(), and
  // Socket.close(); additional Socket methods are overridden here for null/fd-safety.
  public static final class LocalBackedSocket extends Socket {
    private static final InetAddress LOOPBACK_ADDR;

    static {
      InetAddress addr = null;
      try {
        addr = InetAddress.getByAddress("127.0.0.1", new byte[] {127, 0, 0, 1});
      } catch (UnknownHostException ignored) {
      }
      LOOPBACK_ADDR = addr;
    }

    private final LocalSocket local;

    public LocalBackedSocket(LocalSocket local) {
      // Uses the public no-arg java.net.Socket() constructor (NOT protected Socket(SocketImpl)).
      // On Android API 17 / Java, Socket() leaves the SocketImpl uncreated (no socket() syscall,
      // no real network file descriptor, and no INTERNET permission required).
      super();
      if (local == null) throw new IllegalArgumentException("local == null");
      this.local = local;
    }

    @Override
    public InputStream getInputStream() throws IOException {
      final InputStream in = local.getInputStream();
      return new InputStream() {
        private boolean first = true;
        private long total;

        @Override
        public int read() throws IOException {
          int b = in.read();
          if (b >= 0) logRead(1);
          else Xlog.log("waa: read EOF after " + total + " bytes");
          return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
          int n = in.read(buf, off, len);
          if (n > 0) logRead(n);
          else Xlog.log("waa: read returned " + n + " after " + total + " bytes");
          return n;
        }

        private void logRead(int n) {
          total += n;
          if (first) {
            first = false;
            Xlog.log("waa: first bytes read from phone: " + n);
          }
        }

        @Override
        public int available() throws IOException {
          return in.available();
        }

        @Override
        public void close() throws IOException {
          in.close();
        }
      };
    }

    @Override
    public OutputStream getOutputStream() throws IOException {
      final OutputStream out = local.getOutputStream();
      return new OutputStream() {
        private boolean first = true;

        @Override
        public void write(int b) throws IOException {
          logWrite(1);
          out.write(b);
        }

        @Override
        public void write(byte[] buf, int off, int len) throws IOException {
          logWrite(len);
          out.write(buf, off, len);
        }

        private void logWrite(int n) {
          if (first) {
            first = false;
            Xlog.log("waa: first bytes written to phone: " + n);
          }
        }

        @Override
        public void flush() throws IOException {
          out.flush();
        }

        @Override
        public void close() throws IOException {
          out.close();
        }
      };
    }

    @Override
    public synchronized void close() throws IOException {
      local.close();
    }

    @Override
    public boolean isConnected() {
      return local.isConnected();
    }

    @Override
    public boolean isBound() {
      return local.isBound();
    }

    @Override
    public boolean isClosed() {
      return local.isClosed();
    }

    @Override
    public void shutdownInput() throws IOException {
      local.shutdownInput();
    }

    @Override
    public void shutdownOutput() throws IOException {
      local.shutdownOutput();
    }

    @Override
    public boolean isInputShutdown() {
      return local.isInputShutdown();
    }

    @Override
    public boolean isOutputShutdown() {
      return local.isOutputShutdown();
    }

    @Override
    public void setTcpNoDelay(boolean on) throws SocketException {
      // No-op: AF_UNIX stream socket has no Nagle algorithm.
    }

    @Override
    public boolean getTcpNoDelay() throws SocketException {
      return true;
    }

    @Override
    public void setKeepAlive(boolean on) throws SocketException {
      // No-op: not applicable to AF_UNIX LocalSocket.
    }

    @Override
    public boolean getKeepAlive() throws SocketException {
      return false;
    }

    @Override
    public synchronized void setSoTimeout(int timeout) throws SocketException {
      try {
        local.setSoTimeout(timeout);
      } catch (IOException e) {
        throw toSocketException(e);
      }
    }

    @Override
    public synchronized int getSoTimeout() throws SocketException {
      try {
        return local.getSoTimeout();
      } catch (IOException e) {
        throw toSocketException(e);
      }
    }

    @Override
    public synchronized void setSendBufferSize(int size) throws SocketException {
      try {
        local.setSendBufferSize(size);
      } catch (IOException e) {
        throw toSocketException(e);
      }
    }

    @Override
    public synchronized int getSendBufferSize() throws SocketException {
      try {
        return local.getSendBufferSize();
      } catch (IOException e) {
        throw toSocketException(e);
      }
    }

    @Override
    public synchronized void setReceiveBufferSize(int size) throws SocketException {
      try {
        local.setReceiveBufferSize(size);
      } catch (IOException e) {
        throw toSocketException(e);
      }
    }

    @Override
    public synchronized int getReceiveBufferSize() throws SocketException {
      try {
        return local.getReceiveBufferSize();
      } catch (IOException e) {
        throw toSocketException(e);
      }
    }

    @Override
    public InetAddress getInetAddress() {
      return LOOPBACK_ADDR;
    }

    @Override
    public InetAddress getLocalAddress() {
      return LOOPBACK_ADDR;
    }

    @Override
    public int getPort() {
      return DEFAULT_PORT;
    }

    @Override
    public int getLocalPort() {
      return DEFAULT_PORT;
    }

    @Override
    public SocketAddress getRemoteSocketAddress() {
      return LOOPBACK_ADDR != null ? new InetSocketAddress(LOOPBACK_ADDR, DEFAULT_PORT) : null;
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
      return LOOPBACK_ADDR != null ? new InetSocketAddress(LOOPBACK_ADDR, DEFAULT_PORT) : null;
    }

    @Override
    public String toString() {
      return "LocalBackedSocket[" + local + "]";
    }

    private static SocketException toSocketException(IOException e) {
      if (e instanceof SocketException) return (SocketException) e;
      SocketException se = new SocketException(e.getMessage());
      se.initCause(e);
      return se;
    }
  }

  private Waa() {}
}
