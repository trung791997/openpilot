package com.starpilot.aaroad;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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
// 42px Cielo Bar, or Off directly from ClusterCast. Holds back Honda's factory top banner via
// BarBan while AA is resumed and bubbles/bar mode is active.
final class CieloUltraHost {
  private static final String PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static final String PROPS_PATH = "/data/local/tmp/cielo_ultra.properties";
  private static final int DEFAULT_BAR_H = 42;
  private static boolean installed;
  private static volatile boolean aaResumed;
  private static volatile BarBan barBan;
  private static volatile String activeBarMode = "bubbles";

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !PKG.equals(pkg)) return;
    installed = true;
    try {
      XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          Activity act = (Activity) param.thisObject;
          if (!isAaMain(act)) return;
          aaResumed = true;
          attachBar(act);
          syncBarBan();
        }
      });
      XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          Activity act = (Activity) param.thisObject;
          if (!isAaMain(act)) return;
          aaResumed = false;
          BarBan bb = barBan;
          if (bb != null) bb.release();
        }
      });
      XposedHelpers.findAndHookMethod(Activity.class, "onDestroy", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          Activity act = (Activity) param.thisObject;
          if (!isAaMain(act)) return;
          aaResumed = false;
          BarBan bb = barBan;
          if (bb != null) bb.release();
        }
      });
      Xlog.log("aaroad: cielo ultra host hooked Activity lifecycle");
    } catch (Throwable t) {
      Xlog.log("aaroad: cielo ultra host failed: " + t);
    }
  }

  private static boolean isAaMain(Activity act) {
    return act != null
        && PKG.equals(act.getPackageName())
        && !act.isFinishing()
        && act.getClass().getName().endsWith(".MainActivity");
  }

  private static void syncBarBan() {
    BarBan bb = barBan;
    if (bb == null) return;
    if (aaResumed && ("bubbles".equals(activeBarMode) || "bar".equals(activeBarMode))) {
      bb.hold(SystemClock.uptimeMillis());
    } else {
      bb.release();
    }
  }

  private static void attachBar(Activity act) {
    if (barBan == null) {
      barBan = new BarBan(act);
      barBan.recover();
    }
    Properties props = loadProps(PROPS_PATH);
    if ("false".equalsIgnoreCase(props.getProperty("enabled", "true"))) {
      activeBarMode = "off";
      barBan.release();
      return;
    }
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
    boolean dualZone = "true".equalsIgnoreCase(props.getProperty("dual_zone", "false"));

    final CieloClimateBar bar = new CieloClimateBar(act);
    bar.setLightMode(light);
    bar.setSingleZone(!dualZone);
    bar.setBubbleMode(true);
    final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, 72, Gravity.BOTTOM);
    root.addView(bar, lp);

    watchBarMode(act, bar, lp, barH);
    Xlog.log("aaroad: cielo ultra climate bar attached (bubbles default, barH=" + barH + "px, light=" + light + ")");
  }

  private static void setAaBottomInset(Activity act, int bottomPx) {
    try {
      View content = act.findViewById(android.R.id.content);
      if (content == null) return;
      ViewGroup.LayoutParams clp = content.getLayoutParams();
      if (clp instanceof ViewGroup.MarginLayoutParams) {
        ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) clp;
        if (mlp.bottomMargin != bottomPx) {
          mlp.bottomMargin = bottomPx;
          content.setLayoutParams(mlp);
          content.requestLayout();
        }
      }
    } catch (Throwable t) {
      Xlog.log("aaroad: cielo inset failed: " + t);
    }
  }

  private static void watchBarMode(final Activity act, final CieloClimateBar bar, final FrameLayout.LayoutParams lp, final int normalBarH) {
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
          String mode = p.getProperty("bar", "bubbles").trim().toLowerCase();
          if (!mode.equals(lastMode[0])) {
            lastMode[0] = mode;
            activeBarMode = mode;
            if ("off".equals(mode)) {
              bar.setVisibility(View.GONE);
              setAaBottomInset(act, 0);
            } else if ("bubbles".equals(mode)) {
              lp.height = 72;
              bar.setLayoutParams(lp);
              bar.setVisibility(View.VISIBLE);
              bar.setBubbleMode(true);
              setAaBottomInset(act, 0);
            } else {
              lp.height = normalBarH;
              bar.setLayoutParams(lp);
              bar.setVisibility(View.VISIBLE);
              bar.setBubbleMode(false);
              setAaBottomInset(act, normalBarH);
            }
            Xlog.log("aaroad: cielo bar mode -> " + mode);
          }
        }
        syncBarBan();
        ui.postDelayed(this, 1000L);
      }
    };
    bar.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
      @Override public void onViewAttachedToWindow(View v) {}
      @Override public void onViewDetachedFromWindow(View v) {
        alive[0] = false;
        ui.removeCallbacks(tick);
        setAaBottomInset(act, 0);
        BarBan bb = barBan;
        if (bb != null) bb.release();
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
