package com.starpilot.aaroad;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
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
// Injects CieloClimateBar along the bottom of the 800x480 Android Auto screen and watches
// /data/local/tmp/cluster_mode.properties (bar=bubbles|bar|off, written by waa_bridge :5289)
// so the user can live-switch between auto-fading Cielo Bubbles (full-screen AA), persistent
// 42px Cielo Bar, or Off directly from ClusterCast.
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
    Properties props = loadProps(PROPS_PATH);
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

    final CieloClimateBar bar = new CieloClimateBar(act);
    bar.setLightMode(light);
    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, barH, Gravity.BOTTOM);
    root.addView(bar, lp);

    watchBarMode(bar);
    Xlog.log("aaroad: cielo ultra climate bar attached (" + barH + "px, light=" + light + ")");
  }

  private static void watchBarMode(final CieloClimateBar bar) {
    final Handler ui = new Handler(Looper.getMainLooper());
    final long[] lastMtime = new long[] {-1L};
    final String[] lastMode = new String[] {""};
    final boolean[] alive = new boolean[] {true};
    final Runnable tick = new Runnable() {
      @Override public void run() {
        if (!alive[0]) return;
        File f = new File(Meter.CLUSTER_MODE_PATH);
        long mt = f.isFile() ? f.lastModified() : 0L;
        if (mt != lastMtime[0]) {
          lastMtime[0] = mt;
          Properties p = loadProps(Meter.CLUSTER_MODE_PATH);
          String mode = p.getProperty("bar", "bar").trim().toLowerCase();
          if (!mode.equals(lastMode[0])) {
            lastMode[0] = mode;
            if ("off".equals(mode)) {
              bar.setVisibility(View.GONE);
            } else if ("bubbles".equals(mode)) {
              bar.setVisibility(View.VISIBLE);
              bar.setBubbleMode(true);
            } else {
              bar.setVisibility(View.VISIBLE);
              bar.setBubbleMode(false);
            }
            Xlog.log("aaroad: cielo bar mode -> " + mode);
          }
        }
        ui.postDelayed(this, 1000L);
      }
    };
    bar.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
      @Override public void onViewAttachedToWindow(View v) {}
      @Override public void onViewDetachedFromWindow(View v) {
        alive[0] = false;
        ui.removeCallbacks(tick);
      }
    });
    ui.post(tick);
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
