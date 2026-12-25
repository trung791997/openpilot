package com.starpilot.aaroad;

import android.content.Context;
import android.content.Intent;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.Map;

// Launcher process (com.mitsubishielectric.ada.app.dalauncher): tapping the "Smartphone connection" home tile
// while a wireless AA session is live brings the existing AA task to the front (stock would beep / run its
// USB-phone gate). The AA process answers on the abstract socket STATE_SOCKET with one byte: '1' = a GAL
// session exists (VendorTunnel.aaSessionLive). Any failure -> stock behaviour.
// hookfix11: plus the hookfix8 icon swap (checkSmartPhoneSW after-hook + "waa-tile-poll" poller), made boot-safe:
// hookfix8 froze the launcher at boot (EarlyRVC retry storm). Every icon hook body is a no-op until ARMED:
// >= ARM_DELAY_MS since this class loaded in the launcher AND property earlyrvc.previewstatus is "2" or empty,
// and no kill file KILL_FILE. The arming/polling thread is a plain daemon thread, never the main looper.
// Any Throwable in the icon feature logs and disables it for good.
public final class Tile {
  static final String LAUNCHER_PKG = "com.mitsubishielectric.ada.app.dalauncher";
  static final String STATE_SOCKET = "waa_state";
  private static final String AA_PKG = "com.mitsubishielectric.ada.app.androidauto";
  private static final String TITLE = LAUNCHER_PKG + ".BubbleLinearLayout.SmartPhone";
  private static final String AA_TITLE = LAUNCHER_PKG + ".BubbleLinearLayout.AndroidAuto";
  private static final long ARM_DELAY_MS = 90000;
  private static final long POLL_MS = 3000;
  private static final String KILL_FILE = "/data/local/tmp/waa_no_tile";
  private static final long LOAD_MS = SystemClock.elapsedRealtime();
  private static volatile boolean armed;     // hook bodies do nothing until true
  private static volatile boolean disabled;  // permanent off switch for the icon feature
  private static volatile boolean live;      // last poll result
  private static volatile WeakReference<Object> launcher;
  private static boolean installed;

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed || !LAUNCHER_PKG.equals(pkg)) return;
    installed = true;
    // Launcher.onShortcutClick(Object daShortcutInfo, int, boolean, boolean): the tile dispatcher.
    XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Launcher", cl, "onShortcutClick",
        Object.class, int.class, boolean.class, boolean.class, new XC_MethodHook() {
      @Override
      protected void beforeHookedMethod(MethodHookParam param) {
        try {
          Object title = XposedHelpers.getObjectField(param.args[0], "title");
          String ts = title == null ? null : title.toString();
          if (!TITLE.equals(ts) && !AA_TITLE.equals(ts)) return;
          if (sessionLive()) {
            Xlog.log("waa: smartphone tile (" + ts + ") -> AA front (session live)");
            Intent i = new Intent().setClassName(AA_PKG, AA_PKG + ".ui.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ((Context) param.thisObject).startActivity(i);
            param.setResult(null);
          } else {
            Xlog.log("waa: smartphone tile -> stock (no session)");
          }
        } catch (Throwable t) {
          Xlog.log("waa: smartphone tile hook failed, stock: " + t);
        }
      }
    });
    Xlog.log("waa: smartphone tile hook installed");
    try {
      // Launcher.checkSmartPhoneSW(SmartPhoneInfo) & checkSmartPhoneSW(): the tile-title chooser (null = no phone = SmartPhone tile).
      XC_MethodHook titleHook = new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          if (!armed || disabled) return;
          try {
            if (param.thisObject != null) launcher = new WeakReference<Object>(param.thisObject);
            if (param.getResult() == null && live) param.setResult(AA_TITLE);
          } catch (Throwable t) {
            disable("title hook", t);
          }
        }
      };
      Class<?> infoCls = XposedHelpers.findClass(
          "com.mitsubishielectric.ada.appservice.phonecoordination.SmartPhoneInfo", cl);
      XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Launcher", cl, "checkSmartPhoneSW", infoCls, titleHook);
      try {
        XposedHelpers.findAndHookMethod(LAUNCHER_PKG + ".Launcher", cl, "checkSmartPhoneSW", titleHook);
        Xlog.log("waa: tile title hooks installed (SmartPhoneInfo + 0-arg)");
      } catch (Throwable t) {
        Xlog.log("waa: tile title 0-arg hook skipped: " + t);
      }
      Thread a = new Thread("waa-tile-poll") {
        @Override
        public void run() {
          pollLoop();
        }
      };
      a.setDaemon(true);
      a.start();
    } catch (Throwable t) {
      Xlog.log("waa: tile title hook not installed, tap only: " + t);
    }
  }

  private static void disable(String what, Throwable t) {
    disabled = true;
    armed = false;
    Xlog.log("waa: tile icon disabled (" + what + "): " + t);
  }

  private static String previewStatus() {
    try {
      Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class)
          .invoke(null, "earlyrvc.previewstatus", "");
      return v == null ? "" : v.toString();
    } catch (Throwable t) {
      return "";
    }
  }

  // The running Launcher activity, read off ActivityThread (no UI access); null if not found.
  private static Object findLauncher() {
    try {
      Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
      Object acts = XposedHelpers.getObjectField(at, "mActivities");
      for (Object rec : ((Map<?, ?>) acts).values()) {
        Object act = XposedHelpers.getObjectField(rec, "activity");
        if (act != null && (LAUNCHER_PKG + ".Launcher").equals(act.getClass().getName())) return act;
      }
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static void pollLoop() {
    try {
      long nowRt = SystemClock.elapsedRealtime();
      long wait = Math.max(ARM_DELAY_MS - nowRt, 3000L - (nowRt - LOAD_MS));
      if (wait > 0) Thread.sleep(wait);
      String st;
      while (true) {
        st = previewStatus();
        if (st.length() == 0 || "2".equals(st)) break;
        Thread.sleep(POLL_MS);
      }
      if (new File(KILL_FILE).exists()) {
        disabled = true;
        Xlog.log("waa: tile icon disabled (kill file)");
        return;
      }
      armed = true;
      Xlog.log("waa: tile icon armed status=" + st);
      final Handler main = new Handler(Looper.getMainLooper());
      boolean last = false;
      boolean pending = false;
      while (!disabled) {
        boolean now = sessionLive();
        live = now;
        if (now != last || pending) {
          if (launcher == null || launcher.get() == null) {
            Object l = findLauncher();
            if (l != null) launcher = new WeakReference<Object>(l);
          }
          WeakReference<Object> r = launcher;
          if (r != null && r.get() != null) {
            if (now != last) Xlog.log("waa: tile session " + (now ? "live" : "ended") + " -> refresh");
            last = now;
            pending = false;
            main.post(new Runnable() {
              @Override
              public void run() {
                if (disabled) return;
                try {
                  WeakReference<Object> rr = launcher;
                  Object l = rr == null ? null : rr.get();
                  if (l != null) XposedHelpers.callMethod(l, "updateSmartPhone");
                } catch (Throwable t) {
                  disable("refresh", t);
                }
              }
            });
          } else {
            pending = true;  // no Launcher instance yet: retry next poll
          }
        }
        Thread.sleep(POLL_MS);
      }
    } catch (InterruptedException e) {
      // process teardown
    } catch (Throwable t) {
      disable("poll thread", t);
    }
  }

  private static boolean sessionLive() {
    LocalSocket s = new LocalSocket();
    try {
      s.connect(new LocalSocketAddress(STATE_SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
      s.setSoTimeout(300);
      InputStream in = s.getInputStream();
      return in.read() == '1';
    } catch (Throwable t) {
      return false;
    } finally {
      try {
        s.close();
      } catch (Throwable ignored) {
      }
    }
  }
}
