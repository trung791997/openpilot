package com.starpilot.aaroad;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.IBinder;
import de.robv.android.xposed.XposedHelpers;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// Phone / StarPort source switcher, the Bluetooth half (inside the AA app, which holds VEHICLE_RW).
// waa_bridge's "AA Source" screen sends one line on the abstract socket "waa_switch":
//   CONNECT <phone address>   connect HFP (101) to that phone
//   DROP <phone address>      disconnect A2DP (2) then HFP (101) of that phone only; no address = error
// and gets one line back ("ok ..." or "error ..."). Only the bridge's uid (or root) may talk to it. The vendor
// service is bound the same way the AA app's own HftApServiceConnection does.
final class Switch {
  private static final String PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static final String BRIDGE_PKG = "com.starpilot.waabridge";
  private static final String SOCKET_NAME = "waa_switch";
  private static final String HFT_ACTION = "com.mitsubishielectric.ada.appservice.hft.IHftApService";
  private static final String HFT_STUB = HFT_ACTION + "$Stub";
  private static final int HFP = 101;
  private static final int A2DP = 2;

  private static boolean installed;
  private static ClassLoader appCl;
  private static Object svc;  // IHftApService proxy, bound lazily
  private static final String EXT_PKG = "com.mitsubishielectric.ada.app.externaldisplay";
  private static volatile Context ctxSeen;  // service context captured with InputStrgSw (currentApplication is null in this process, car log 2026-12-17)
  private static volatile Object strgSw;  // latest live InputStrgSw (constructed in AndroidAutoService)

  static synchronized void install(String pkg, String proc, ClassLoader cl) {
    if (installed || !PKG.equals(pkg) || !PKG.equals(proc)) return;
    installed = true;
    appCl = cl;
    try {
      Class<?> k = XposedHelpers.findClass(PKG + ".ui.InputStrgSw", cl);
      for (java.lang.reflect.Constructor<?> ctor : k.getDeclaredConstructors()) {
        de.robv.android.xposed.XposedBridge.hookMethod(ctor, new de.robv.android.xposed.XC_MethodHook() {
          @Override
          protected void afterHookedMethod(MethodHookParam param) {
            strgSw = param.thisObject;
            for (Object o : param.args) if (o instanceof Context) ctxSeen = ((Context) o).getApplicationContext() != null ? ((Context) o).getApplicationContext() : (Context) o;
            Xlog.log("waa: switch captured InputStrgSw");
          }
        });
      }
    } catch (Throwable e) {
      Xlog.log("waa: switch InputStrgSw hook failed: " + android.util.Log.getStackTraceString(e));
    }
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        LocalServerSocket server;
        try {
          server = new LocalServerSocket(SOCKET_NAME);
        } catch (Throwable e) {
          Xlog.log("waa: switch could not listen: " + e);
          return;
        }
        while (true) {
          LocalSocket c = null;
          try {
            c = server.accept();
            serve(c);
          } catch (Throwable e) {
            Xlog.log("waa: switch connection failed: " + e);
          } finally {
            try {
              if (c != null) c.close();
            } catch (Throwable ignored) {
            }
          }
        }
      }
    }, "aaroad-switch");
    t.setDaemon(true);
    t.start();
    Xlog.log("waa: switch listening on " + SOCKET_NAME);
  }

  private static void serve(LocalSocket c) throws Exception {
    String reply;
    try {
      c.setSoTimeout(5000);
      int uid = c.getPeerCredentials().getUid();
      Context ctx = context();
      int bridgeUid = ctx.getPackageManager().getApplicationInfo(BRIDGE_PKG, 0).uid;
      int extUid = -1;
      try {
        extUid = ctx.getPackageManager().getApplicationInfo(EXT_PKG, 0).uid;
      } catch (Throwable ignored) {
      }
      boolean full = uid == bridgeUid || uid == 0;
      if (!full && uid != extUid) {
        Xlog.log("waa: switch refused uid " + uid);
        reply = "error not allowed";
      } else {
        String line = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8")).readLine();
        line = line == null ? "" : line.trim();
        if (!full && !line.startsWith("KEY ")) {
          Xlog.log("waa: switch refused non-KEY from uid " + uid);
          reply = "error not allowed";
        } else {
          reply = handle(line);
        }
      }
    } catch (Throwable t) {
      Xlog.log("waa: switch error: " + t);
      reply = "error " + t;
    }
    OutputStream o = c.getOutputStream();
    o.write((reply + "\n").getBytes("UTF-8"));
    o.flush();
  }

  private static String handle(String line) {
    String[] p = line.split(" ", 2);
    String arg = p.length > 1 ? p[1].trim().toUpperCase(Locale.US) : "";
    boolean addrOk = arg.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}");
    Xlog.log("waa: switch command " + p[0] + " " + mask(arg));
    if ("CONNECT".equals(p[0])) {
      if (!addrOk) return "error bad address";
      Object s = service();
      if (s == null) return "error vendor Bluetooth service not available";
      return connectHfp(s, arg);
    }
    if ("KEY".equals(p[0])) return key(p.length > 1 ? p[1].trim() : "");
    if ("DROP".equals(p[0])) return drop(addrOk ? arg : null);
    return "error unknown command";
  }

  private static String connectHfp(Object s, String addr) {
    try {
      Object dev = XposedHelpers.callMethod(s, "getRemoteDevice", addr);
      if (dev == null) {
        Xlog.log("waa: switch connect: getRemoteDevice null for " + mask(addr));
        return "error phone not known to the unit";
      }
      Object ok = XposedHelpers.callMethod(s, "connectDevice", dev, HFP, HFP);
      Xlog.log("waa: switch connect HFP " + mask(addr) + " -> " + ok);
      return Boolean.TRUE.equals(ok) ? "ok connect requested" : "error connect refused";
    } catch (Throwable t) {
      Xlog.log("waa: switch connect failed: " + t);
      return "error " + t;
    }
  }

  private static String drop(String phone) {
    if (phone == null) return "error no phone address";
    Object s = service();
    if (s == null) return "error vendor Bluetooth service not available";
    int dropped = 0;
    int[] profiles = {A2DP, HFP};  // vendor order: A2DP first, then HFP
    for (int profile : profiles) {
      try {
        Object dev = XposedHelpers.callMethod(s, "getRemoteDevice", phone);
        if (dev == null) continue;
        Object ok = XposedHelpers.callMethod(s, "disconnectDevice", dev, profile, profile);
        Xlog.log("waa: switch disconnect " + mask(phone) + " profile " + profile + " -> " + ok);
        if (Boolean.TRUE.equals(ok)) dropped++;
      } catch (Throwable t) {
        Xlog.log("waa: switch drop profile " + profile + " failed: " + t);
      }
    }
    return "ok dropped " + dropped;
  }

  // KEY next|prev: the AA app's own steering path (InputStrgSw.onSteeringSwitchEvent: 0 -> keycode 87, 1 -> 88),
  // falling back to sendKeyEvent(keycode) which skips its auth and audio-focus checks.
  private static String key(String which) {
    int type;
    if ("next".equals(which)) type = 0;
    else if ("prev".equals(which)) type = 1;
    else return "error bad key";
    Object s = strgSw;
    if (s == null) return "error no InputStrgSw instance";
    String how;
    try {
      Object r = XposedHelpers.callMethod(s, "onSteeringSwitchEvent", type);
      Xlog.log("waa: switch key " + which + " onSteeringSwitchEvent(" + type + ") -> " + r);
      if (Boolean.TRUE.equals(r)) return "ok onSteeringSwitchEvent";
      how = "returned " + r;
    } catch (Throwable t) {
      Xlog.log("waa: switch key onSteeringSwitchEvent threw: " + android.util.Log.getStackTraceString(t));
      how = "threw " + t;
    }
    try {
      int code = type == 0 ? 87 : 88;
      XposedHelpers.callMethod(s, "sendKeyEvent", code);
      Xlog.log("waa: switch key " + which + " sendKeyEvent(" + code + ") sent (" + how + ")");
      return "ok sendKeyEvent(" + code + ") after " + how;
    } catch (Throwable t) {
      Xlog.log("waa: switch key sendKeyEvent threw: " + android.util.Log.getStackTraceString(t));
      return "error " + t;
    }
  }

  private static String mask(String a) {
    return a != null && a.length() >= 5 ? "..:" + a.substring(a.length() - 5) : "..";
  }

  private static Context context() throws Exception {
    Object app = Class.forName("android.app.AndroidAppHelper").getMethod("currentApplication").invoke(null);
    if (app == null) app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
    if (app == null) app = ctxSeen;
    if (app == null) throw new IllegalStateException("no application context");
    return (Context) app;
  }

  // Binds the vendor Bluetooth service the way HftApServiceConnection does (implicit intent, BIND_AUTO_CREATE).
  private static synchronized Object service() {
    try {
      if (svc != null) {
        Object binder = XposedHelpers.callMethod(svc, "asBinder");
        if (((IBinder) binder).isBinderAlive()) return svc;
        svc = null;
      }
      final CountDownLatch latch = new CountDownLatch(1);
      final Object[] got = new Object[1];
      ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder b) {
          try {
            got[0] = XposedHelpers.findClass(HFT_STUB, appCl)
                .getMethod("asInterface", IBinder.class).invoke(null, b);
          } catch (Throwable t) {
            Xlog.log("waa: switch asInterface failed: " + t);
          }
          latch.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
          synchronized (Switch.class) {
            svc = null;
          }
        }
      };
      boolean ok = context().bindService(new Intent(HFT_ACTION), conn, Context.BIND_AUTO_CREATE);
      Xlog.log("waa: switch bind vendor service -> " + ok);
      if (!ok || !latch.await(5, TimeUnit.SECONDS)) return null;
      svc = got[0];
      return svc;
    } catch (Throwable t) {
      Xlog.log("waa: switch bind failed: " + t);
      return null;
    }
  }

  private Switch() {}
}
