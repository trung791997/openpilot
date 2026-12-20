package com.starpilot.clustercast;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import java.nio.ByteBuffer;

// Headless VirtualDisplay streamer executed via Shizuku (shell UID 2000) using app_process:
//   CLASSPATH=<apk> app_process / com.starpilot.clustercast.ClusterCastRunner <host> <port> <fps> <quality> <component>
// Renders app at 584x191 shifted down 24px inside 584x215 so the Civic speedometer digits never overlap app UI,
// and sends a 1 Hz keepalive frame when static so the HU's 4s idle timeout never drops back to dash map.
public final class ClusterCastRunner {
  private static final int OUT_W = 584;
  private static final int OUT_H = 215;
  private static final int TOP_PAD = 24;
  private static final int APP_H = OUT_H - TOP_PAD; // 191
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

    Looper.prepareMainLooper();
    Class<?> atCls = Class.forName("android.app.ActivityThread");
    Object at = atCls.getMethod("systemMain").invoke(null);
    android.content.Context sysCtx = (android.content.Context) atCls.getMethod("getSystemContext").invoke(at);
    android.content.Context ctx = sysCtx;
    try {
      ctx = sysCtx.createPackageContext("com.android.shell", 0);
    } catch (Throwable ignored) {}
    DisplayManager dm = (DisplayManager) ctx.getSystemService(android.content.Context.DISPLAY_SERVICE);

    ImageReader reader = ImageReader.newInstance(OUT_W, APP_H, PixelFormat.RGBA_8888, 3);
    int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        | (1 << 10); // VIRTUAL_DISPLAY_FLAG_TRUSTED
    VirtualDisplay vd;
    try {
      vd = dm.createVirtualDisplay("ClusterCast", OUT_W, APP_H, DPI, reader.getSurface(), flags);
    } catch (SecurityException e) {
      vd = dm.createVirtualDisplay("ClusterCast", OUT_W, APP_H, DPI, reader.getSurface(),
          DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
    }
    final int displayId = vd.getDisplay().getDisplayId();
    System.out.println("CLUSTERCAST_DISPLAY=" + displayId);
    System.out.flush();

    if (component != null && component.length() > 0 && !"-".equals(component)) {
      String cmd = "am start --display " + displayId + " -n " + component;
      Runtime.getRuntime().exec(new String[] {"sh", "-c", cmd});
    }

    final Object lock = new Object();
    final Bitmap[] latest = new Bitmap[1];
    reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
      @Override
      public void onImageAvailable(ImageReader r) {
        Image img = null;
        try {
          img = r.acquireLatestImage();
          if (img == null) return;
          Image.Plane plane = img.getPlanes()[0];
          ByteBuffer buf = plane.getBuffer();
          int ps = plane.getPixelStride();
          int rs = plane.getRowStride();
          int pad = rs - ps * OUT_W;
          Bitmap full = Bitmap.createBitmap(OUT_W + pad / ps, APP_H, Bitmap.Config.ARGB_8888);
          full.copyPixelsFromBuffer(buf);
          Bitmap appBmp = (pad == 0) ? full : Bitmap.createBitmap(full, 0, 0, OUT_W, APP_H);
          if (appBmp != full) full.recycle();
          Bitmap framed = Bitmap.createBitmap(OUT_W, OUT_H, Bitmap.Config.ARGB_8888);
          Canvas c = new Canvas(framed);
          c.drawColor(Color.BLACK);
          c.drawBitmap(appBmp, 0f, (float) TOP_PAD, null);
          appBmp.recycle();
          synchronized (lock) {
            if (latest[0] != null) latest[0].recycle();
            latest[0] = framed;
          }
        } catch (Throwable ignored) {
        } finally {
          if (img != null) img.close();
        }
      }
    }, new Handler(Looper.getMainLooper()));

    Thread senderThread = new Thread(new Runnable() {
      @Override
      public void run() {
        FrameSender sender = new FrameSender(host, port, quality);
        long interval = 1000L / fps;
        long sent = 0, bytes = 0, t0 = System.currentTimeMillis();
        long lastSendMs = 0;
        Bitmap lastFrame = null;
        while (true) {
          long s0 = System.currentTimeMillis();
          Bitmap fresh = null;
          synchronized (lock) {
            if (latest[0] != null) {
              fresh = latest[0];
              latest[0] = null;
            }
          }
          if (fresh != null) {
            if (lastFrame != null) lastFrame.recycle();
            lastFrame = fresh;
            int n = sender.send(lastFrame);
            if (n > 0) { sent++; bytes += n; lastSendMs = s0; }
          } else if (lastFrame != null && (s0 - lastSendMs) >= 1000) {
            // Keepalive re-send when static so HU 4s idle timer stays awake
            int n = sender.send(lastFrame);
            if (n > 0) { sent++; bytes += n; lastSendMs = s0; }
          }
          long now = System.currentTimeMillis();
          if (now - t0 >= 2000) {
            System.out.printf("CLUSTERCAST_STATS=%.1f fps, %.0f KB/s%n",
                sent * 1000f / (now - t0), (bytes / 1024f) * 1000f / (now - t0));
            System.out.flush();
            sent = 0; bytes = 0; t0 = now;
          }
          long sl = interval - (System.currentTimeMillis() - s0);
          if (sl > 2) try { Thread.sleep(sl); } catch (InterruptedException ignored) {}
        }
      }
    }, "cc-runner-send");
    senderThread.setDaemon(true);
    senderThread.start();

    Looper.loop();
  }
}
