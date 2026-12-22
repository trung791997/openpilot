package com.starpilot.aaroad;

import android.app.Activity;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.io.FileInputStream;
import java.util.Properties;

// Replaces Honda's stock MY16ADA AirconClimateActivity UI with CieloClimateScreen (single-zone Civic Cielo Design).
// Kill switch: /data/local/tmp/waa_no_cielo_climate.
final class CieloAirconHost {
  private static final String PKG = "com.mitsubishielectric.ada.app.aircon";
  private static final String ACT = PKG + ".AirconClimateActivity";
  private static final String KILL_FILE = "/data/local/tmp/waa_no_cielo_climate";
  private static final String PROPS_PATH = "/data/local/tmp/cielo_ultra.properties";

  private static boolean installed;
  private static volatile BarBan barBan;

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !PKG.equals(pkg)) return;
    installed = true;
    try {
      XposedHelpers.findAndHookMethod(ACT, cl, "onResume", new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          if (new File(KILL_FILE).exists()) return;
          if (!(param.thisObject instanceof Activity)) return;
          attach((Activity) param.thisObject);
        }
      });
      XposedHelpers.findAndHookMethod(ACT, cl, "onPause", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          BarBan bb = barBan;
          if (bb != null) bb.release();
        }
      });
      XposedHelpers.findAndHookMethod(ACT, cl, "onDestroy", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          BarBan bb = barBan;
          if (bb != null) bb.release();
        }
      });
      Xlog.log("aaroad: cielo aircon host hooked " + ACT);
    } catch (Throwable t) {
      Xlog.log("aaroad: cielo aircon host failed: " + t);
    }
  }

  private static void attach(Activity act) {
    if (act.getWindow() != null) {
      act.getWindow().addFlags(
          WindowManager.LayoutParams.FLAG_FULLSCREEN
              | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
    }
    if (barBan == null) {
      barBan = new BarBan(act);
      barBan.recover();
    }
    barBan.hold(SystemClock.uptimeMillis());
    View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
    if (!(decor instanceof ViewGroup)) return;
    ViewGroup root = (ViewGroup) decor;
    for (int i = 0; i < root.getChildCount(); i++) {
      if (root.getChildAt(i) instanceof CieloClimateScreen) return;
    }
    Properties props = loadProps(PROPS_PATH);
    boolean light = "light".equalsIgnoreCase(props.getProperty("theme", "dark"));
    CieloClimateScreen screen = new CieloClimateScreen(act);
    screen.setLightMode(light, false);
    root.addView(screen, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    Xlog.log("aaroad: cielo climate screen attached (light=" + light + ")");
  }

  private static Properties loadProps(String path) {
    Properties p = new Properties();
    File f = new File(path);
    if (!f.exists()) return p;
    FileInputStream in = null;
    try {
      in = new FileInputStream(f);
      p.load(in);
    } catch (Throwable ignored) {
    } finally {
      if (in != null) try { in.close(); } catch (Throwable ignored) {}
    }
    return p;
  }
}
