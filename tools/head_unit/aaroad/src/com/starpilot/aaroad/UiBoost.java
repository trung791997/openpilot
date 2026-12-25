package com.starpilot.aaroad;

import android.util.Log;
import android.view.View;
import android.view.animation.Animation;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.util.WeakHashMap;

// Speeds up the stock Honda DaLauncher (com.mitsubishielectric.ada.app.dalauncher):
//   - Cuts hardcoded 550-750 ms PagedView page-snap durations to crisp 90-220 ms snaps.
//   - Skips 60x/sec Workspace wallpaper offset Binder IPC (static 800x480 wallpaper).
//   - Shortens Launcher.startAnimationLayout view animation durations & startOffsets.
//   - Keeps CellLayout / PagedViewCellLayout hardware FBO layers warm between swipes
//     (eliminates 150-460 ms Draw/Process stalls on every onPageBeginMoving/EndMoving).
//   - Skips per-frame Workspace.setFadeForOverScroll alpha blending overdraw.
// Kill switch: touch /data/local/tmp/waa_no_uiboost
final class UiBoost {
  private static final String LAUNCHER_PKG = "com.mitsubishielectric.ada.app.dalauncher";
  private static final String KILL_FILE = "/data/local/tmp/waa_no_uiboost";
  private static final WeakHashMap<Object, Boolean> builtLayers = new WeakHashMap<Object, Boolean>();
  private static final WeakHashMap<Object, Boolean> wallpaperInit = new WeakHashMap<Object, Boolean>();
  private static boolean installed;

  static int snapDuration(int orig) {
    if (orig <= 90) return orig;
    int d = (orig * 40) / 100;
    return Math.max(90, Math.min(220, d));
  }

  static long animDuration(long orig) {
    if (orig <= 80L) return orig;
    long d = (orig * 40L) / 100L;
    return Math.max(80L, Math.min(orig, d));
  }

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !LAUNCHER_PKG.equals(pkg)) return;
    if (new File(KILL_FILE).exists()) return;
    installed = true;

    int hooked = 0;

    // 1. PagedView.snapToPage(int whichPage, int delta, int duration)
    // Single funnel for snapToPage(1), snapToPage(2), and snapToPageWithVelocity(2);
    // avoids double-scaling 550ms -> 220ms -> 90ms.
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".PagedView", cl, "snapToPage",
          int.class, int.class, int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              if (param.args[2] instanceof Integer) {
                param.args[2] = snapDuration(((Integer) param.args[2]).intValue());
              }
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost snapToPage(3) skipped: " + t);
    }

    // 2. Workspace.syncWallpaperOffsetWithScroll() — avoid 60x/s Binder IPC for static wallpaper
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Workspace", cl,
          "syncWallpaperOffsetWithScroll", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              param.setResult(null);
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost syncWallpaperOffsetWithScroll skipped: " + t);
    }

    // 3. Launcher.startAnimationLayout(View, Animation[], boolean) — shorten transition animations
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Launcher", cl, "startAnimationLayout",
          View.class, Animation[].class, boolean.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              if (!(param.args[1] instanceof Animation[])) return;
              Animation[] anims = (Animation[]) param.args[1];
              for (int i = 0; i < anims.length; i++) {
                Animation a = anims[i];
                if (a == null) continue;
                a.setDuration(animDuration(a.getDuration()));
                long off = a.getStartOffset();
                if (off > 0L) {
                  a.setStartOffset(off / 3L);
                }
              }
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost startAnimationLayout skipped: " + t);
    }

    // 4. Keep CellLayout hardware layers warm (stops 150-460 ms FBO rebuild on every swipe)
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".CellLayout", cl,
          "disableHardwareLayers", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              param.setResult(null);
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost disableHardwareLayers skipped: " + t);
    }

    // 5. Keep Workspace child layers enabled when scrolling stops (args[0] == false)
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Workspace", cl,
          "updateChildrenLayersEnabled", boolean.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              if (Boolean.FALSE.equals(param.args[0])) {
                param.setResult(null);
              }
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost updateChildrenLayersEnabled skipped: " + t);
    }

    // 6. Keep AllApps PagedViewCellLayout hardware layers warm
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".PagedViewCellLayout", cl,
          "destroyHardwareLayers", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              param.setResult(null);
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost destroyHardwareLayers skipped: " + t);
    }

    // 7. Skip per-frame edge overscroll alpha fade (avoids full-page alpha blending)
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Workspace", cl,
          "setFadeForOverScroll", float.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              param.setResult(null);
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost setFadeForOverScroll skipped: " + t);
    }

    // 8. Build each CellLayout hardware layer only once; skip redundant synchronous rebuilds per swipe
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".CellLayout", cl,
          "buildHardwareLayer", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              if (builtLayers.containsKey(param.thisObject)) {
                param.setResult(null);
              }
            }
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
              if (!param.hasThrowable()) {
                builtLayers.put(param.thisObject, Boolean.TRUE);
              }
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost buildHardwareLayer skipped: " + t);
    }

    // 9. Workspace.updateWallpaperOffsets() — allow first call per Workspace, skip per-frame Binder IPC
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Workspace", cl,
          "updateWallpaperOffsets", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              if (wallpaperInit.containsKey(param.thisObject)) {
                param.setResult(null);
              }
            }
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
              if (!param.hasThrowable()) {
                wallpaperInit.put(param.thisObject, Boolean.TRUE);
              }
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost updateWallpaperOffsets skipped: " + t);
    }

    // 10. Workspace.updatePageAlphaValues(int) — avoid full-screen alpha blending overdraw on swipes
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Workspace", cl,
          "updatePageAlphaValues", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              param.setResult(null);
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost updatePageAlphaValues skipped: " + t);
    }

    // 11. PagedView.showScrollingIndicator(boolean) — skip ValueAnimator + postDelayed invalidations
    try {
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".PagedView", cl,
          "showScrollingIndicator", boolean.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              param.setResult(null);
            }
          });
      hooked++;
    } catch (Throwable t) {
      Xlog.log("aaroad: uiboost showScrollingIndicator skipped: " + t);
    }

    if (hooked > 0) {
      String msg = "uiboost hooked dalauncher (" + hooked + "/11 hooks: snap/wallpaper/anim/layers/overscroll/buildonce/wpoff/alpha/scrollind)";
      Log.i("UiBoost", msg);
      Xlog.log("aaroad: " + msg);
    }
  }

  private UiBoost() {}
}
