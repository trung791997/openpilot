package com.starpilot.clustercast;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Looper;

// Headless VirtualDisplay hardware H.264 streamer executed via Shizuku (shell UID 2000):
//   CLASSPATH=<apk> app_process / com.starpilot.clustercast.ClusterCastRunner <host> <port> <fps> <quality> <component>
// Connects VirtualDisplay(576x192, 160 dpi) directly to MediaCodec's zero-copy input Surface.
public final class ClusterCastRunner {
  private static final int DPI = 160;

  public static void main(String[] args) throws Exception {
    if (args.length < 5) {
      System.err.println("Usage: ClusterCastRunner <host> <port> <fps> <quality> <pkg/cls>");
      System.exit(1);
    }
    final String host = args[0];
    final int port = Integer.parseInt(args[1]);
    final int fps = Math.max(1, Math.min(60, Integer.parseInt(args[2])));
    final int quality = Math.max(30, Math.min(95, Integer.parseInt(args[3])));
    final String component = args[4];
    final int bitrate = 800_000 + (quality - 30) * 40_000;

    Looper.prepareMainLooper();
    Class<?> atCls = Class.forName("android.app.ActivityThread");
    Object at = atCls.getMethod("systemMain").invoke(null);
    android.content.Context sysCtx = (android.content.Context) atCls.getMethod("getSystemContext").invoke(at);
    android.content.Context ctx = sysCtx;
    try {
      ctx = sysCtx.createPackageContext("com.android.shell", 0);
    } catch (Throwable ignored) {}
    DisplayManager dm = (DisplayManager) ctx.getSystemService(android.content.Context.DISPLAY_SERVICE);

    H264StreamEncoder encoder = new H264StreamEncoder(host, port, fps, bitrate);
    int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        | (1 << 10); // VIRTUAL_DISPLAY_FLAG_TRUSTED
    VirtualDisplay vd;
    try {
      vd = dm.createVirtualDisplay("ClusterCast", H264StreamEncoder.WIDTH, H264StreamEncoder.HEIGHT,
          DPI, encoder.getInputSurface(), flags);
    } catch (SecurityException e) {
      vd = dm.createVirtualDisplay("ClusterCast", H264StreamEncoder.WIDTH, H264StreamEncoder.HEIGHT,
          DPI, encoder.getInputSurface(),
          DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
    }
    final int displayId = vd.getDisplay().getDisplayId();
    System.out.println("CLUSTERCAST_DISPLAY=" + displayId + " H264 " + fps + "fps " + (bitrate / 1000) + "kbps");
    System.out.flush();

    encoder.start();

    if (component != null && component.length() > 0 && !"-".equals(component)) {
      String cmd = "am start --display " + displayId + " -n " + component;
      Runtime.getRuntime().exec(new String[] {"sh", "-c", cmd});
    }

    Looper.loop();
  }
}
