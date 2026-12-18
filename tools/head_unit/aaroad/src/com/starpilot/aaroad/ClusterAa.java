package com.starpilot.aaroad;

import android.os.Handler;
import android.os.Looper;
import android.util.SparseIntArray;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

// Dash cluster shows "Apps" instead of the Android Auto icon during wireless AA (inside externaldisplay).
// Stock builds the cluster source list from AudioContentsManager.sSmartPhoneState.get(2)==7 (type 2 = AA, state 7 =
// connected) and RaspUtil drops AA/Apps entries unless SmartPhoneAudioStateController.sState==CONNECTED_EXISTS_DATA.
// Wireless AA never produces that state, so while the bridge session is live and the current source is 45 this
// fakes both and calls RaspAudioSourceState.SourceList.update(). Undone (saved previous values) when the bridge drops.
// Kill switch: /data/local/tmp/waa_no_cluster.
final class ClusterAa {
  private static final String BASE = KeyFix.PKG + ".";
  private static final String KILL_FILE = "/data/local/tmp/waa_no_cluster";
  private static final int SRC_AA = 45;
  private static final long PERIOD_MS = 5000;

  private static boolean installed;
  private static Class<?> mgr, ctl, stateEnum, sourceList;
  private static Handler handler;
  private static boolean faked;
  private static int prevVal;          // previous sSmartPhoneState.get(2, -1) before our fake
  private static Object prevState;     // previous controller sState before our fake
  private static String lastLog = "";

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !KeyFix.PKG.equals(pkg)) return;
    installed = true;
    try {
      mgr = XposedHelpers.findClass(BASE + "contents.audio.AudioContentsManager", cl);
      ctl = XposedHelpers.findClass(BASE + "contents.audio.AudioContentsManager$SmartPhoneAudioStateController", cl);
      stateEnum = XposedHelpers.findClass(BASE + "contents.audio.AudioContentsManager$SmartPhoneAudioState", cl);
      sourceList = XposedHelpers.findClass(BASE + "rasp.RaspAudioSourceState$SourceList", cl);
      handler = new Handler(Looper.getMainLooper());
      XC_MethodHook h = new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          handler.post(CHECK);
        }
      };
      XposedHelpers.findAndHookMethod(mgr, "updateSmartPhoneState", h);
      XposedHelpers.findAndHookMethod(mgr, "onNotifySmartPhoneState", int.class, int.class, int.class, h);
      handler.postDelayed(CHECK, PERIOD_MS);
      Xlog.log("waa: cluster installed");
    } catch (Throwable t) {
      Xlog.log("waa: cluster install failed: " + android.util.Log.getStackTraceString(t));
    }
  }

  private static final Runnable CHECK = new Runnable() {
    @Override
    public void run() {
      try {
        check();
      } catch (Throwable t) {
        log("check error " + t);
      } finally {
        handler.removeCallbacks(this);
        handler.postDelayed(this, PERIOD_MS);
      }
    }
  };

  private static void log(String s) {
    if (s.equals(lastLog)) return;
    lastLog = s;
    Xlog.log("waa: cluster " + s);
  }

  private static SparseIntArray states() throws Exception {
    Field f = mgr.getDeclaredField("sSmartPhoneState");
    f.setAccessible(true);
    return (SparseIntArray) f.get(null);
  }

  private static Object getState() throws Exception {
    Field f = ctl.getDeclaredField("sState");
    f.setAccessible(true);
    return f.get(null);
  }

  private static void setState(Object st) throws Exception {
    Method m = ctl.getDeclaredMethod("setState", stateEnum);
    m.setAccessible(true);
    m.invoke(null, st);
  }

  private static void refreshList() throws Exception {
    Method m = sourceList.getDeclaredMethod("update");
    m.setAccessible(true);
    m.invoke(null);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Object enumConst(String name) {
    return Enum.valueOf((Class) stateEnum, name);
  }

  private static int currentSource() throws Exception {
    Method m = mgr.getMethod("getCurrentAudioSource");
    Object r = m.invoke(null);
    return r instanceof Integer ? (Integer) r : -1;
  }

  private static synchronized void check() throws Exception {
    boolean killed = new File(KILL_FILE).exists();
    boolean live = !killed && KeyFix.bridgeLive();
    SparseIntArray st = states();
    int cur = st.get(2, -1);
    if (faked) {
      if (!live) {
        // undo only what we still own
        if (cur == 7) {
          if (prevVal == -1) st.delete(2); else st.put(2, prevVal);
        }
        Object now = getState();
        if (prevState != null && now == enumConst("CONNECTED_EXISTS_DATA")) setState(prevState);
        faked = false;
        refreshList();
        log("undo prevVal=" + prevVal + " prevState=" + prevState + " bridge=" + (killed ? "killed" : "down"));
        return;
      }
      if (cur != 7) {
        st.append(2, 7);
        refreshList();
        log("reapply (stock overwrote get(2)=" + cur + ")");
      }
      return;
    }
    if (!live || cur == 7) return;
    if (currentSource() != SRC_AA) return;
    prevVal = cur;
    prevState = getState();
    st.append(2, 7);
    setState(enumConst("CONNECTED_EXISTS_DATA"));
    faked = true;
    refreshList();
    log("apply get(2) " + cur + "->7 prevState=" + prevState);
  }
}
