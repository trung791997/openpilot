package com.starpilot.aaroad;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.io.FileInputStream;
import java.util.Properties;

// Android Auto Ultra (Cielo Design) host inside com.mitsubishielectric.ada.app.androidauto.
// Injects CieloClimateBar along the bottom of the 800x480 Android Auto screen (56 px tall, collapsible to
// a compact floating corner pill). Configurable via /data/local/tmp/cielo_ultra.properties:
//   enabled=true|false (default true)
//   bar_height=56      (px)
//   theme=dark|light   (default dark)
final class CieloUltraHost {
  private static final String PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static final String PROPS_PATH = "/data/local/tmp/cielo_ultra.properties";
  private static final int DEFAULT_BAR_H = 42;
  private static boolean installed;

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !PKG.equals(pkg)) return;
    installed = true;
    try {
      XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          Activity act = (Activity) param.thisObject;
          if (!PKG.equals(act.getPackageName())) return;
          if (act.isFinishing() || !act.getClass().getName().endsWith(".MainActivity")) return;
          attachBar(act);
        }
      });
      Xlog.log("aaroad: cielo ultra host hooked Activity.onResume");
    } catch (Throwable t) {
      Xlog.log("aaroad: cielo ultra host failed: " + t);
    }
  }

  private static void attachBar(Activity act) {
    Properties props = loadProps();
    if ("false".equalsIgnoreCase(props.getProperty("enabled", "true"))) return;
    View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
    if (!(decor instanceof ViewGroup)) return;
    ViewGroup root = (ViewGroup) decor;
    for (int i = 0; i < root.getChildCount(); i++) {
      if (root.getChildAt(i) instanceof CieloClimateBar) return;
    }
    int barH = DEFAULT_BAR_H;
    try { barH = Integer.parseInt(props.getProperty("bar_height", String.valueOf(DEFAULT_BAR_H))); }
    catch (Throwable ignored) {}
    boolean light = "light".equalsIgnoreCase(props.getProperty("theme", "dark"));

    CieloClimateBar bar = new CieloClimateBar(act);
    bar.setLightMode(light);
    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, barH, Gravity.BOTTOM);
    root.addView(bar, lp);
    Xlog.log("aaroad: cielo ultra climate bar attached (" + barH + "px, light=" + light + ")");
  }

  private static Properties loadProps() {
    Properties p = new Properties();
    File f = new File(PROPS_PATH);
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
