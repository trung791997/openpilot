package com.starpilot.clustercast;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Looper;
import android.os.PowerManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

// Headless VirtualDisplay hardware H.264 streamer executed via Shizuku (shell UID 2000):
//   CLASSPATH=<apk> app_process / com.starpilot.clustercast.ClusterCastRunner <host> <port> <fps> <quality> <target> [pkg]
// Connects VirtualDisplay(576x192, 100 dpi) directly to MediaCodec's zero-copy input Surface.
// Uses OWN_DISPLAY_GROUP + ALWAYS_UNLOCKED + TRUSTED + PARTIAL_WAKE_LOCK so apps like YouTube
// and Stremio keep rendering and streaming even when the phone's main screen is turned OFF / locked.
public final class ClusterCastRunner {
  // 100 dpi makes 576x192 report 921x307 dp, clearing Android's 220 dp minimum resizable task height
  // so apps like YouTube and Stremio render full landscape UI instead of refusing/blanking.
  private static final int DPI = 100;
  private static final String DISPLAY_ID_FILE = "/data/local/tmp/clustercast_display_id";

  // Hidden DisplayManager flags (AOSP Android 12–16):
  // Do NOT set VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT so portrait-locked apps cannot rotate 576x192.
  private static final int FLAG_PRESENTATION = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
  private static final int FLAG_SUPPORTS_TOUCH = 1 << 6;            // VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
  private static final int FLAG_DESTROY_CONTENT = 1 << 8;           // VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL
  private static final int FLAG_TRUSTED = 1 << 10;                  // VIRTUAL_DISPLAY_FLAG_TRUSTED
  private static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;        // VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP (independent power state)
  private static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;          // VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED (survives keyguard/lock)
  private static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;  // VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED
  private static final int FLAG_OWN_FOCUS = 1 << 14;                // VIRTUAL_DISPLAY_FLAG_OWN_FOCUS (independent focus when screen off)
  private static final long CMD_TIMEOUT_MS = 1500;

  public static void main(String[] args) throws Exception {
    if (args.length < 5) {
      System.err.println("Usage: ClusterCastRunner <host> <port> <fps> <quality> <pkg/cls|url|-> [pkg]");
      System.exit(1);
    }
    final String host = args[0];
    final int port = Integer.parseInt(args[1]);
    final int fps = Math.max(1, Math.min(60, Integer.parseInt(args[2])));
    final int quality = Math.max(30, Math.min(95, Integer.parseInt(args[3])));
    final String target = args[4];
    final String optPkg = (args.length >= 6 && args[5] != null && !"-".equals(args[5])) ? args[5] : null;
    final int bitrate = 800_000 + (quality - 30) * 40_000;

    Looper.prepareMainLooper();
    Class<?> atCls = Class.forName("android.app.ActivityThread");
    Object at = atCls.getMethod("systemMain").invoke(null);
    Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);
    Context ctx = sysCtx;
    try {
      ctx = sysCtx.createPackageContext("com.android.shell", 0);
    } catch (Throwable ignored) {}
    DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);

    // Hold PARTIAL_WAKE_LOCK so CPU + hardware H.264 encoder stay alive with screen off.
    PowerManager.WakeLock wlTmp = null;
    try {
      PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
      if (pm != null) {
        wlTmp = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClusterCast:Stream");
        wlTmp.acquire();
      }
    } catch (Throwable ignored) {}
    final PowerManager.WakeLock wakeLock = wlTmp;

    final H264StreamEncoder encoder = new H264StreamEncoder(host, port, fps, bitrate);

    int baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
    int[] flagCandidates = new int[] {
        baseFlags | FLAG_PRESENTATION | FLAG_SUPPORTS_TOUCH | FLAG_DESTROY_CONTENT
            | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED
            | FLAG_TOUCH_FEEDBACK_DISABLED | FLAG_OWN_FOCUS,
        baseFlags | FLAG_PRESENTATION | FLAG_SUPPORTS_TOUCH | FLAG_DESTROY_CONTENT
            | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED,
        baseFlags | FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED,
        baseFlags | FLAG_TRUSTED | FLAG_ALWAYS_UNLOCKED,
        baseFlags | FLAG_TRUSTED,
        baseFlags,
    };

    VirtualDisplay vdTmp = null;
    int usedFlags = 0;
    for (int f : flagCandidates) {
      try {
        vdTmp = dm.createVirtualDisplay("ClusterCast",
            H264StreamEncoder.WIDTH, H264StreamEncoder.HEIGHT,
            DPI, encoder.getInputSurface(), f);
        usedFlags = f;
        break;
      } catch (SecurityException ignored) {
      } catch (IllegalArgumentException ignored) {}
    }
    if (vdTmp == null) {
      throw new RuntimeException("Failed to create VirtualDisplay with any flag combination");
    }

    final VirtualDisplay vd = vdTmp;
    final int displayId = vd.getDisplay().getDisplayId();
    writeDisplayId(displayId);

    boolean trusted = (usedFlags & FLAG_TRUSTED) != 0;
    boolean ownGroup = (usedFlags & FLAG_OWN_DISPLAY_GROUP) != 0;
    boolean alwaysUnlocked = (usedFlags & FLAG_ALWAYS_UNLOCKED) != 0;
    boolean ownFocus = (usedFlags & FLAG_OWN_FOCUS) != 0;
    System.out.println("CLUSTERCAST_DISPLAY=" + displayId
        + " flags=0x" + Integer.toHexString(usedFlags)
        + " trusted=" + trusted
        + " ownGroup=" + ownGroup
        + " alwaysUnlocked=" + alwaysUnlocked
        + " ownFocus=" + ownFocus
        + " wakeLock=" + (wakeLock != null)
        + " H264 " + fps + "fps " + (bitrate / 1000) + "kbps target=" + target);
    System.out.flush();

    Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
      @Override public void run() {
        try { new File(DISPLAY_ID_FILE).delete(); } catch (Throwable ignored) {}
        try { encoder.stop(); } catch (Throwable ignored) {}
        try { vd.release(); } catch (Throwable ignored) {}
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
      }
    }));

    encoder.start();
    configureDisplay(displayId);
    launchTarget(displayId, target, optPkg);
    Looper.loop();
  }

  private static int runCmd(long timeoutMs, StringBuilder outBuf, String... args) {
    Process p = null;
    try {
      p = new ProcessBuilder(args).redirectErrorStream(true).start();
      InputStream in = p.getInputStream();
      ByteArrayOutputStream baos = new ByteArrayOutputStream();
      byte[] buf = new byte[512];
      long deadline = System.currentTimeMillis() + timeoutMs;
      while (true) {
        while (in.available() > 0) {
          int n = in.read(buf);
          if (n <= 0) break;
          if (baos.size() < 4096) baos.write(buf, 0, n);
        }
        if (p.waitFor(25, TimeUnit.MILLISECONDS)) {
          int n;
          while ((n = in.read(buf)) > 0) {
            if (baos.size() < 4096) baos.write(buf, 0, n);
          }
          if (outBuf != null) outBuf.append(baos.toString("UTF-8").trim());
          return p.exitValue();
        }
        if (System.currentTimeMillis() >= deadline) {
          p.destroyForcibly();
          break;
        }
      }
      if (outBuf != null) outBuf.append(baos.toString("UTF-8").trim());
      return -1;
    } catch (Throwable t) {
      if (outBuf != null) outBuf.append("err:").append(t.getMessage());
      return -1;
    } finally {
      if (p != null) {
        try { p.getInputStream().close(); } catch (Throwable ignored) {}
        try { p.getOutputStream().close(); } catch (Throwable ignored) {}
      }
    }
  }

  // Force fullscreen windowing, lock rotation to 0, and ignore portrait/fixed-aspect app
  // orientation requests strictly on this VirtualDisplay (-d <displayId>).
  private static void configureDisplay(int displayId) {
    if (displayId <= 0) return;
    String id = String.valueOf(displayId);
    runCmd(CMD_TIMEOUT_MS, null, "/system/bin/wm", "set-display-windowing-mode", "-d", id, "1");
    runCmd(CMD_TIMEOUT_MS, null, "/system/bin/wm", "fixed-to-user-rotation", "-d", id, "enabled");
    runCmd(CMD_TIMEOUT_MS, null, "/system/bin/wm", "user-rotation", "-d", id, "lock", "0");
    runCmd(CMD_TIMEOUT_MS, null, "/system/bin/wm", "set-ignore-orientation-request", "-d", id, "true");
  }

  private static void writeDisplayId(int displayId) {
    try {
      FileOutputStream fos = new FileOutputStream(DISPLAY_ID_FILE);
      fos.write((displayId + "\n").getBytes("UTF-8"));
      fos.close();
      new File(DISPLAY_ID_FILE).setReadable(true, false);
    } catch (Throwable ignored) {}
  }

  private static boolean isUrlTarget(String t) {
    return t.startsWith("http://") || t.startsWith("https://")
        || t.startsWith("stremio://") || t.startsWith("vnd.youtube:")
        || t.startsWith("magnet:");
  }

  private static String[] buildLaunchCmd(int displayId, String target, String optPkg, boolean withWindowingMode) {
    List<String> cmd = new ArrayList<String>();
    cmd.add("/system/bin/am");
    cmd.add("start");
    cmd.add("--display");
    cmd.add(String.valueOf(displayId));
    if (withWindowingMode) {
      cmd.add("--windowingMode");
      cmd.add("1");
    }
    cmd.add("-f");
    cmd.add("0x10000000");
    if (isUrlTarget(target)) {
      cmd.add("-a");
      cmd.add("android.intent.action.VIEW");
      cmd.add("-d");
      cmd.add(target);
      if (optPkg != null && !optPkg.isEmpty()) {
        cmd.add("-p");
        cmd.add(optPkg);
      }
    } else {
      // Exec am directly (no sh -c) so '$' in inner-class activity names like Shell$HomeActivity is preserved.
      cmd.add("-n");
      cmd.add(target);
    }
    return cmd.toArray(new String[0]);
  }

  private static void launchTarget(int displayId, String target, String optPkg) {
    if (target == null || target.isEmpty() || "-".equals(target)) return;
    StringBuilder out = new StringBuilder();
    int rc = runCmd(4000, out, buildLaunchCmd(displayId, target, optPkg, true));
    if (rc != 0 && out.toString().contains("Unknown option")) {
      out.setLength(0);
      runCmd(4000, out, buildLaunchCmd(displayId, target, optPkg, false));
    }
    if (out.length() > 0) {
      System.out.println("CLUSTERCAST_LAUNCH=" + out.toString().replace('\n', ' '));
      System.out.flush();
    }
  }
}
