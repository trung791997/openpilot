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
  private static long lastAaT, lastSrcT;

  static synchronized void install(String pkg, String procName, ClassLoader cl) {
    Xlog.log("waa: keyfix install pkg=" + pkg + " process=" + procName);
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
                  long n = System.currentTimeMillis();
                  if (v == lastAaState && n - lastAaT < 1000) return;
                  lastAaState = v;
                  lastAaT = n;
                }
                Xlog.log("waa: keyfix androidAutoState=" + v);
              } catch (Throwable ignored) {
              }
            }
          });
    } catch (Throwable t) {
      Xlog.log("waa: keyfix state hook failed: " + android.util.Log.getStackTraceString(t));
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
                  long n = System.currentTimeMillis();
                  if (v == lastSource && n - lastSrcT < 1000) return;
                  lastSource = v;
                  lastSrcT = n;
                }
                Xlog.log("waa: keyfix currentAudioSource=" + v);
              } catch (Throwable ignored) {
              }
            }
          });
    } catch (Throwable t) {
      Xlog.log("waa: keyfix source hook failed: " + android.util.Log.getStackTraceString(t));
    }
    try {
      final Class<?> mgr = XposedHelpers.findClass(BASE + "contents.audio.AudioContentsManager", cl);
      XposedHelpers.findAndHookMethod(BASE + "contents.audio.ContentsAudioAndroidAuto", cl,
          "rcvKeyAudioCurrentTrack", int.class, int.class, int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
              String why = "";
              try {
                int key = (Integer) param.args[0];
                int status = (Integer) param.args[1];
                int pressType = (Integer) param.args[2];
                int src = (Integer) mgr.getMethod("getCurrentAudioSource").invoke(null);
                boolean kill = new File(KILL_FILE).exists();
                boolean live = bridgeLive();
                String act = "none";
                if (key != 5 && key != 6) why = "key not 5/6";
                else if (status != 0) why = "not a release";
                else if (src == SRC_CARPLAY) why = "source " + src;
                // Stock acts only on pressType 0 with source 45. On this car every short press arrives as
                // 1 -> 2 -> 0, so checkPressStatus maps the release to 3 and stock drops it (car log 2026-12-17).
                else if (pressType == 0 && src == SRC_AA) why = "stock handles";
                else if (pressType != 0 && pressType != 3) why = "pressType " + pressType;
                else if (kill) why = "kill file";
                else if (!live) why = "bridge not live";
                else {
                  act = "KEY " + (key == 6 ? "next" : "prev") + " queued";
                  sendKey(key == 6 ? "next" : "prev");
                }
                Xlog.log("waa: keyfix rcv key=" + key + " status=" + status + " press=" + pressType
                    + " src=" + src + " live=" + live + " kill=" + kill + " skip=[" + why + "] act=" + act);
              } catch (Throwable t) {
                Xlog.log("waa: keyfix key handler failed: " + android.util.Log.getStackTraceString(t));
              }
            }
          });
    } catch (Throwable t) {
      Xlog.log("waa: keyfix key hook failed: " + android.util.Log.getStackTraceString(t));
    }
    Xlog.log("waa: keyfix hooks installed");
  }

  // Off the binder thread: ask the AA app (Switch, socket waa_switch) to send the key to the phone.
  private static void sendKey(final String which) {
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        android.net.LocalSocket c = new android.net.LocalSocket();
        try {
          c.connect(new android.net.LocalSocketAddress("waa_switch"));
          c.setSoTimeout(500);
          c.getOutputStream().write(("KEY " + which + "\n").getBytes("UTF-8"));
          c.getOutputStream().flush();
          String r = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(), "UTF-8")).readLine();
          Xlog.log("waa: keyfix KEY " + which + " reply=" + r);
        } catch (Throwable e) {
          Xlog.log("waa: keyfix KEY " + which + " failed: " + e);
        } finally {
          try {
            c.close();
          } catch (Throwable ignored) {
          }
        }
      }
    }, "aaroad-keyfix-send");
    t.setDaemon(true);
    t.start();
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
