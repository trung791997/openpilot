package com.starpilot.aaroad;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;

// Dash cluster shows "Apps" (BCAN code 128) instead of "Android Auto" (BCAN code 130) during wireless AA.
// Unlike the earlier approach that mutated sSmartPhoneState/SmartPhoneAudioStateController globally (which
// triggered a blank stock turn popup on 2026-12-17), this leaves global smartphone state untouched and hooks
// only the three AudioContentsManager display/list helpers when the wireless AA bridge is live:
//   1. exchangeSourceTypeForFB(int[]): map source 45 -> 130 (Android Auto) instead of 128 (Apps).
//   2. getSourceIconId(int, boolean): return the stock Android Auto icon resource IDs for source 45.
//   3. getSourceList(int, boolean): keep source 45 in the cluster audio-source list while WAA is live.
// Kill switch: /data/local/tmp/waa_no_cluster.
final class ClusterAa {
  private static final String BASE = KeyFix.PKG + ".";
  private static final String KILL_FILE = "/data/local/tmp/waa_no_cluster";
  private static final int SRC_AA = 45;
  private static final int FB_APPS = 128;
  private static final int FB_AA = 130;
  private static final int ICON_AA_LIST = 2130837969;
  private static final int ICON_AA_TRNA = 2130837988;
  private static final int ICON_AA_STD = 2130837987;

  private static boolean installed;
  private static Method isTrna;
  private static String lastLog = "";

  private static boolean active() {
    return !new File(KILL_FILE).exists() && KeyFix.bridgeLive();
  }

  private static void logOnce(String s) {
    if (s.equals(lastLog)) return;
    lastLog = s;
    Xlog.log("waa: cluster " + s);
  }

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !KeyFix.PKG.equals(pkg)) return;
    installed = true;
    try {
      Class<?> mgr = XposedHelpers.findClass(BASE + "contents.audio.AudioContentsManager", cl);
      try {
        Class<?> utils = XposedHelpers.findClass(BASE + "util.ExternalDisplayOutUtils", cl);
        isTrna = utils.getMethod("isTrnaLayoutEnabled");
      } catch (Throwable ignored) {
        isTrna = null;
      }

      XposedHelpers.findAndHookMethod(mgr, "exchangeSourceTypeForFB", int[].class, new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          if (!active()) return;
          int[] in = (int[]) param.args[0];
          int[] out = (int[]) param.getResult();
          if (in == null || out == null) return;
          int n = Math.min(in.length, out.length);
          boolean changed = false;
          for (int i = 0; i < n; i++) {
            if (in[i] == SRC_AA && out[i] == FB_APPS) {
              out[i] = FB_AA;
              changed = true;
            }
          }
          if (changed) logOnce("exchangeSourceTypeForFB: 45 -> 130 (Android Auto)");
        }
      });

      XposedHelpers.findAndHookMethod(mgr, "getSourceIconId", int.class, boolean.class, new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          if (!active()) return;
          if ((Integer) param.args[0] != SRC_AA) return;
          Object r = param.getResult();
          if (r instanceof Integer && (Integer) r != -1) return;
          boolean listIcon = (Boolean) param.args[1];
          int id;
          if (listIcon) {
            id = ICON_AA_LIST;
          } else {
            boolean trna = false;
            if (isTrna != null) {
              try {
                Object v = isTrna.invoke(null);
                trna = v instanceof Boolean && (Boolean) v;
              } catch (Throwable ignored) {
              }
            }
            id = trna ? ICON_AA_TRNA : ICON_AA_STD;
          }
          param.setResult(id);
          logOnce("getSourceIconId(45, " + listIcon + ") -> " + id);
        }
      });

      XposedHelpers.findAndHookMethod(mgr, "getSourceList", int.class, boolean.class, new XC_MethodHook() {
        @Override
        @SuppressWarnings("unchecked")
        protected void afterHookedMethod(MethodHookParam param) {
          if (!active()) return;
          Object r = param.getResult();
          if (!(r instanceof ArrayList)) return;
          ArrayList<Integer> list = (ArrayList<Integer>) r;
          if (list.contains(SRC_AA)) return;
          int insertAt = -1;
          for (int anchor : new int[] {44, 27, 19}) {
            int idx = list.indexOf(anchor);
            if (idx >= 0) {
              insertAt = idx + 1;
              break;
            }
          }
          if (insertAt >= 0 && insertAt <= list.size()) list.add(insertAt, SRC_AA);
          else list.add(SRC_AA);
          logOnce("getSourceList: injected 45 at " + (insertAt >= 0 ? insertAt : list.size() - 1));
        }
      });

      Xlog.log("waa: cluster surgical hooks installed");
    } catch (Throwable t) {
      Xlog.log("waa: cluster install failed: " + android.util.Log.getStackTraceString(t));
    }
  }

  private ClusterAa() {}
}
