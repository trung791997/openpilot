package com.starpilot.aaroad;

import android.app.Service;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

// Xposed bridge inside Honda's MY16ADA climate service (VehicleCoordinationService).
// Exposes read-only HVAC state and safe whitelisted control commands on abstract socket @"aaroad.climate"
// so CieloClimateBar (running inside Android Auto) can control climate without a separate odex bind-mount.
// Protocol (line-oriented, compatible with JamesL787's @rg_climate):
//   state      -> ok conn=1 fan=3 temp=46 pass=46 mode=5 ac=2 defrost=0 auto=0 sync=1 recirc=0 step=0 silent=0
//   cmd N      -> ok rc=0   (whitelisted MY16ADA command IDs only)
//   input N    -> ok rc=0   (climate-screen input IDs 0..12 only)
//   silent 0|1 -> ok rc=0
final class ClimateBridge {
  static final String PKG = "com.mitsubishielectric.ada.appservice.vehiclecoordination";
  static final String SVC = PKG + ".VehicleCoordinationService";
  static final String SOCKET = "aaroad.climate";
  private static final String AA_PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static final String AIRCON_PKG = "com.mitsubishielectric.ada.app.aircon";
  private static final String EXT_PKG = "com.mitsubishielectric.ada.app.externaldisplay";
  private static final String BRIDGE_PKG = "com.starpilot.waabridge";
  private static final String EMU_PKG = "com.starpilot.aaroad.emu";
  private static final int ACCESS_NONE = 0;
  private static final int ACCESS_READ_ONLY = 1;
  private static final int ACCESS_READ_WRITE = 2;

  private static boolean installed;
  private static volatile Service svc;
  private static long lastSendMs;

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !PKG.equals(pkg)) return;
    installed = true;
    try {
      XposedHelpers.findAndHookMethod(SVC, cl, "onCreate", new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          if (param.thisObject instanceof Service) {
            startServer((Service) param.thisObject);
          }
        }
      });
      Xlog.log("aaroad: climate bridge hooked " + SVC);
    } catch (Throwable t) {
      Xlog.log("aaroad: climate bridge hook failed: " + t);
    }
  }

  private static synchronized void startServer(Service s) {
    if (svc != null) {
      svc = s;
      return;
    }
    svc = s;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        LocalServerSocket server;
        try {
          server = new LocalServerSocket(SOCKET);
        } catch (Throwable t) {
          Xlog.log("aaroad: climate socket failed: " + t);
          return;
        }
        Xlog.log("aaroad: climate bridge listening on @" + SOCKET);
        while (true) {
          LocalSocket c = null;
          try {
            c = server.accept();
            int access = peerAccess(c);
            if (access == ACCESS_NONE) {
              c.close();
              continue;
            }
            serve(c, access);
          } catch (Throwable ignored) {
          } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
          }
        }
      }
    }, "aaroad-climate");
    t.setDaemon(true);
    t.start();
  }

  private static int peerAccess(LocalSocket c) {
    try {
      Credentials who = c.getPeerCredentials();
      int uid = who.getUid();
      if (uid == 0 || uid == 2000) return ACCESS_READ_WRITE;
      Service s = svc;
      if (s == null) return ACCESS_NONE;
      String[] pkgs = s.getPackageManager().getPackagesForUid(uid);
      if (pkgs != null) {
        boolean readOnly = false;
        for (String p : pkgs) {
          if (AA_PKG.equals(p) || AIRCON_PKG.equals(p) || EMU_PKG.equals(p)) return ACCESS_READ_WRITE;
          if (EXT_PKG.equals(p) || BRIDGE_PKG.equals(p)) readOnly = true;
        }
        if (readOnly) return ACCESS_READ_ONLY;
      }
      Xlog.log("aaroad: climate refused uid=" + uid);
    } catch (Throwable ignored) {
    }
    return ACCESS_NONE;
  }

  private static void serve(LocalSocket c, int access) throws Exception {
    c.setSoTimeout(5000);
    BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
    OutputStream out = c.getOutputStream();
    String line;
    while ((line = in.readLine()) != null) {
      String reply;
      try {
        reply = handle(line.trim(), access);
      } catch (Throwable t) {
        reply = "err " + t;
      }
      out.write((reply + "\n").getBytes("UTF-8"));
      out.flush();
    }
  }

  static boolean allowedCmd(int n) {
    // 1=AUTO, 2=POWER, 3=MAX_COLD, 8=AC_TOGGLE, 9..12=AIRFLOW, 15..21=FAN 1..7,
    // 22..23=TEMP UP/DOWN, 24..58=C 15.0..32.0, 59..89=F 57..87, 92=FRONT_DEFROST
    return n == 1 || n == 2 || n == 3 || n == 8
        || (n >= 9 && n <= 12) || (n >= 15 && n <= 89) || n == 92;
  }

  private static String handle(String line, int access) throws Exception {
    if (line.isEmpty()) return "err empty";
    String[] p = line.split(" +");
    if ("state".equals(p[0])) return "ok " + readState();
    if (access < ACCESS_READ_WRITE) return "err read-only";
    if (p.length != 2) return "err usage";
    int n = Integer.parseInt(p[1]);
    if ("cmd".equals(p[0])) {
      if (!allowedCmd(n)) return "err cmd " + n + " not allowed";
      return send("sendControlCommand", n);
    }
    if ("input".equals(p[0])) {
      if (n < 0 || n > 12) return "err input " + n + " not allowed";
      return send("sendAirConditionerInputCommand", n);
    }
    if ("silent".equals(p[0])) {
      if (n != 0 && n != 1) return "err silent 0|1";
      Service s = svc;
      if (s == null) return "err no service";
      Object stub = getField(s, "mIAirConditionerManagerStub");
      Method m = stub.getClass().getMethod("requestSilentMode", boolean.class);
      m.setAccessible(true);
      return "ok rc=" + m.invoke(stub, n == 1);
    }
    return "err unknown " + p[0];
  }

  private static synchronized String send(String method, int n) throws Exception {
    Service s = svc;
    if (s == null) return "err no service";
    long wait = lastSendMs + 150 - System.currentTimeMillis();
    if (wait > 0) Thread.sleep(wait);
    Object stub = getField(s, "mIAirConditionerManagerStub");
    Method m = stub.getClass().getMethod(method, int.class);
    m.setAccessible(true);
    Object rc = m.invoke(stub, n);
    lastSendMs = System.currentTimeMillis();
    return "ok rc=" + rc;
  }

  private static String readState() throws Exception {
    Service s = svc;
    if (s == null) return "conn=0";
    Object air = getField(s, "mVehicleCoordinationAirData");
    Object raw = getField(s, "mVehicleCoordinationCanRawData");
    if (air == null) return "conn=0";
    boolean conn = num(air, "mAirConditioner") != 0
        && num(air, "mAirConditionerEcu") != 0
        && num(air, "mConnectionStatusAcstate") != 0;
    return "conn=" + (conn ? 1 : 0)
        + " fan=" + num(air, "mAirFrontFanVolume")
        + " temp=" + num(air, "mAirDriverTemperature")
        + " pass=" + num(air, "mAirAssistantTemperature")
        + " mode=" + num(air, "mAirDrModeAc")
        + " ac=" + num(air, "mAirFrontAcOnOff")
        + " defrost=" + num(air, "mAirFrontDefrost")
        + " auto=" + num(raw, "mAcStateFrFullAutoAc")
        + " sync=" + num(raw, "mAcStateSyncAc")
        + " recirc=" + num(raw, "mAcStateRecfreAc")
        + " step=" + num(air, "mTempStep")
        + " silent=" + num(air, "mSilentMode");
  }

  private static Object getField(Object o, String name) throws Exception {
    for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
      try {
        Field f = k.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
      } catch (NoSuchFieldException ignored) {
      }
    }
    throw new NoSuchFieldException(name);
  }

  private static int num(Object o, String name) {
    if (o == null) return -1;
    try {
      Object v = getField(o, name);
      if (v instanceof Boolean) return ((Boolean) v) ? 1 : 0;
      return ((Number) v).intValue();
    } catch (Throwable ignored) {
      return -1;
    }
  }
}
