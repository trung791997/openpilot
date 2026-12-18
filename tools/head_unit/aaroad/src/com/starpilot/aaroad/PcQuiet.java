package com.starpilot.aaroad;

import android.util.SparseArray;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.lang.reflect.Field;

// Quiets the head unit's PhoneCoordination app (com.mitsubishielectric.ada.appservice.phonecoordination), which burns
// ~10-13% CPU on dalvik GC: CommonData.getCrmLogSetting() is hard-coded true (about 1900 debug string builds), and for every
// DTC/freeze CAN event SupplementaryInfomationData.getCanData() logs "can't supplement" and NaviEcuId.buildAsByteArray()
// rebuilds a "cached:" log string. Each hook returns exactly what the original returns; only the logging is skipped.
// Kill switch: /data/local/tmp/waa_no_pcquiet (checked at install).
final class PcQuiet {
  private static final String PKG = "com.mitsubishielectric.ada.appservice.phonecoordination";
  private static final String BASE = PKG + ".data.";
  private static final String KILL_FILE = "/data/local/tmp/waa_no_pcquiet";

  private static boolean installed;
  private static Field canArrayField;
  private static Field cacheField;

  static synchronized void install(String pkg, ClassLoader cl) {
    if (!PKG.equals(pkg) || installed) return;
    installed = true;
    if (new File(KILL_FILE).exists()) {
      Xlog.log("waa: pcquiet disabled by kill file");
      return;
    }
    try {
      XposedHelpers.findAndHookMethod(BASE + "CommonData", cl, "getCrmLogSetting",
          new XC_MethodReplacement() {
        @Override
        protected Object replaceHookedMethod(MethodHookParam param) {
          return Boolean.FALSE;
        }
      });
      Xlog.log("waa: pcquiet hook 1 ok");
    } catch (Throwable t) {
      Xlog.log("waa: pcquiet hook 1 failed: " + t);
    }
    try {
      XposedHelpers.findAndHookMethod(BASE + "SupplementaryInfomationData", cl, "getCanData", int.class,
          new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          try {
            if (canArrayField == null) {
              Field f = param.thisObject.getClass().getDeclaredField("mCanDataArray");
              f.setAccessible(true);
              canArrayField = f;
            }
            SparseArray<?> arr = (SparseArray<?>) canArrayField.get(param.thisObject);
            if (arr == null) return;
            param.setResult(arr.get((Integer) param.args[0]));
          } catch (Throwable t) {
            // let the original run
          }
        }
      });
      Xlog.log("waa: pcquiet hook 2 ok");
    } catch (Throwable t) {
      Xlog.log("waa: pcquiet hook 2 failed: " + t);
    }
    try {
      XposedHelpers.findAndHookMethod(BASE + "NaviEcuId", cl, "buildAsByteArray", String.class, int.class,
          new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          try {
            if (cacheField == null) {
              Field f = param.method.getDeclaringClass().getDeclaredField("sCacheAsByteArray");
              f.setAccessible(true);
              cacheField = f;
            }
            Object v = cacheField.get(null);
            if (v != null) param.setResult(v);
          } catch (Throwable t) {
            // let the original run
          }
        }
      });
      Xlog.log("waa: pcquiet hook 3 ok");
    } catch (Throwable t) {
      Xlog.log("waa: pcquiet hook 3 failed: " + t);
    }
  }
}
