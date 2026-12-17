package com.starpilot.aaroad;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

// Steering-wheel next/previous track during wireless Android Auto (inside com.mitsubishielectric.ada.app.externaldisplay).
// Stock ContentsAudioAndroidAuto.rcvKeyAudioCurrentTrack(key, status, pressType) only forwards the key to the audio
// service when AudioContentsManager.getCurrentAudioSource() == 45; with our bridge the source is not 45, so the key
// is dropped. When the bridge session is live (ESTABLISHED TCP with local port 5288) and the source is not 45, this
// makes the same call stock makes for source 45, mIfAudio.playListControl(45, control, 2, op):
//   key 6 (next):     playListControl(45, 2, 2, 6)
//   key 5 (previous): playListControl(45, 3, 2, 8)      (both only for pressType == 0)
// and lets the original method run on (it does nothing more for a non-45 source, so no double handling).
// Kill switch: /data/local/tmp/waa_no_keyfix. The two log-only hooks report changes of the AA state and audio source.
final class KeyFix {
  static final String PKG = "com.mitsubishielectric.ada.app.externaldisplay";
  private static final String BASE = PKG + ".";
  private static final String KILL_FILE = "/data/local/tmp/waa_no_keyfix";
  private static final int SRC_AA = 45;
  private static final int SRC_CARPLAY = 44;

  private static boolean installed;
  private static int lastAaState = Integer.MIN_VALUE;
  private static int lastSource = Integer.MIN_VALUE;

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !PKG.equals(pkg)) return;
    installed = true;
    try {
      XposedHelpers.findAndHookMethod(BASE + "interfaces.InterfacePhoneCoordination", cl, "getAndroidAutoState",
          new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
              try {
                Object r = param.getResult();
                if (!(r instanceof Integer)) return;
                int v = (Integer) r;
                synchronized (KeyFix.class) {
                  if (v == lastAaState) return;
                  lastAaState = v;
                }
                Xlog.log("waa: keyfix androidAutoState=" + v);
              } catch (Throwable ignored) {
              }
            }
          });
    } catch (Throwable t) {
      Xlog.log("waa: keyfix state hook failed: " + t);
    }
    try {
      XposedHelpers.findAndHookMethod(BASE + "contents.audio.AudioContentsManager", cl, "getCurrentAudioSource",
          new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
              try {
                Object r = param.getResult();
                if (!(r instanceof Integer)) return;
                int v = (Integer) r;
                synchronized (KeyFix.class) {
                  if (v == lastSource) return;
                  lastSource = v;
                }
                Xlog.log("waa: keyfix currentAudioSource=" + v);
              } catch (Throwable ignored) {
              }
            }
          });
    } catch (Throwable t) {
      Xlog.log("waa: keyfix source hook failed: " + t);
    }
    try {
      final Class<?> mgr = XposedHelpers.findClass(BASE + "contents.audio.AudioContentsManager", cl);
      XposedHelpers.findAndHookMethod(BASE + "contents.audio.ContentsAudioAndroidAuto", cl,
          "rcvKeyAudioCurrentTrack", int.class, int.class, int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              try {
                int key = (Integer) param.args[0];
                int pressType = (Integer) param.args[2];
                if ((key != 5 && key != 6) || pressType != 0) return;
                int src = (Integer) mgr.getMethod("getCurrentAudioSource").invoke(null);
                if (src == SRC_AA || src == SRC_CARPLAY) return;
                if (new File(KILL_FILE).exists()) return;
                if (!bridgeLive()) return;
                Object audio = XposedHelpers.getObjectField(param.thisObject, "mIfAudio");
                int control = key == 6 ? 2 : 3;
                int op = key == 6 ? 6 : 8;
                Object ok = XposedHelpers.callMethod(audio, "playListControl", SRC_AA, control, 2, op);
                Xlog.log("waa: keyfix key=" + key + " source=" + src + " -> playListControl(45," + control
                    + ",2," + op + ") = " + ok);
              } catch (Throwable t) {
                Xlog.log("waa: keyfix key handler failed: " + t);
              }
            }
          });
    } catch (Throwable t) {
      Xlog.log("waa: keyfix key hook failed: " + t);
    }
    Xlog.log("waa: keyfix installed");
  }

  // True when /proc/net/tcp or tcp6 has an ESTABLISHED (st 01) entry whose local port is 5288 (0x14A8).
  private static boolean bridgeLive() {
    return established("/proc/net/tcp") || established("/proc/net/tcp6");
  }

  private static boolean established(String path) {
    BufferedReader r = null;
    try {
      r = new BufferedReader(new FileReader(path));
      r.readLine();
      String line;
      while ((line = r.readLine()) != null) {
        String[] f = line.trim().split("\\s+");
        if (f.length > 3 && "01".equals(f[3]) && f[1].endsWith(":14A8")) return true;
      }
    } catch (Throwable ignored) {
    } finally {
      try {
        if (r != null) r.close();
      } catch (Throwable ignored) {
      }
    }
    return false;
  }

  private KeyFix() {}
}
