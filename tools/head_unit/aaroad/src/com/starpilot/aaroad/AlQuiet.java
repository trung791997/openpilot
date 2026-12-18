package com.starpilot.aaroad;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.lang.reflect.Method;

// Makes the head unit's AcuraLink service (com.mitsubishielectric.ada.appservice.acuralink) a no-op for GPS/vehicle
// location, VIN requests and TCU subscription packets, while the service itself still starts (the launcher and the native
// acuralinkcmnd daemon need it running). Each hook returns the success code (Integer 0) or null (void) without running
// the original. Not hooked on purpose: requestUSBreflash*, JniWrapper, the AIDL stub, onStartCommand.
// Kill switch: /data/local/tmp/waa_no_alquiet (checked at install).
final class AlQuiet {
  private static final String PKG = "com.mitsubishielectric.ada.appservice.acuralink";
  private static final String BASE = PKG + ".core.";
  private static final String KILL_FILE = "/data/local/tmp/waa_no_alquiet";

  private static boolean installed;

  static synchronized void install(String pkg, ClassLoader cl) {
    if (!PKG.equals(pkg) || installed) return;
    installed = true;
    if (new File(KILL_FILE).exists()) {
      Xlog.log("waa: alquiet disabled by kill file");
      return;
    }
    hook("gps.initLocationManager", cl, "AcuraLinkGpsService", "initLocationManager", Integer.valueOf(0));
    hook("loc.startNotifyVehicleLocation", cl, "AcuraLinkVehicleLocationManager", "startNotifyVehicleLocation", null);
    hook("loc.notifyVehicleLocation", cl, "AcuraLinkVehicleLocationManager", "notifyVehicleLocation", null);
    hook("vin.requestVinCode", cl, "AcuraLinkVinCodeInformationManager", "requestVinCode", Integer.valueOf(0));
    hook("vin.notifyVinCodeInformation", cl, "AcuraLinkVinCodeInformationManager", "notifyVinCodeInformation", null);
    hook("tcu.requestSubscriptionInfoSendPacketData", cl, "AcuraLinkTcuAccessor",
        "requestSubscriptionInfoSendPacketData", Integer.valueOf(0));
  }

  private static void hook(String name, ClassLoader cl, String cls, String method, final Object result) {
    try {
      Class<?> c = XposedHelpers.findClass(BASE + cls, cl);
      // Same as XposedBridge.hookAllMethods (declared methods by name); the compile-time stub lacks that method.
      XC_MethodHook cb = new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          param.setResult(result);
        }
      };
      int n = 0;
      for (Method m : c.getDeclaredMethods()) {
        if (m.getName().equals(method)) {
          XposedBridge.hookMethod(m, cb);
          n++;
        }
      }
      if (n == 0) Xlog.log("waa: alquiet hook " + name + " WARNING: 0 methods hooked");
      else Xlog.log("waa: alquiet hook " + name + " ok (" + n + " methods)");
    } catch (Throwable t) {
      Xlog.log("waa: alquiet hook " + name + " failed: " + t);
    }
  }
}
