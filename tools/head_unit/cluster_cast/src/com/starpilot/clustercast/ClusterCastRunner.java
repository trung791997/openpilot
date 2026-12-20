package com.starpilot.clustercast;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

// Headless VirtualDisplay streamer executed via Shizuku (shell UID 2000) using app_process:
//   CLASSPATH=<apk> app_process / com.starpilot.clustercast.ClusterCastRunner <host> <port> <fps> <quality> <component>
// Creates an independent 584x215 virtual display, launches the chosen app onto it via `am start --display`,
// and streams JPEG frames to the Civic HU even while the phone screen is off.
public final class ClusterCastRunner {
  private static final int W = 584;
  private static final int H = 215;
  private static final int DPI = 160;

  public static void main(String[] args) throws Exception {
    if (args.length < 5) {
      System.err.println("Usage: ClusterCastRunner <host> <port> <fps> <quality> <pkg/cls>");
      System.exit(1);
    }
    final String host = args[0];
    final int port = Integer.parseInt(args[1]);
    final int fps = Math.max(1, Math.min(30, Integer.parseInt(args[2])));
    final int quality = Math.max(30, Math.min(95, Integer.parseInt(args[3])));
    final String component = args[4];

    Looper.prepareMainLooper();
    // Bootstrap an ActivityThread context so DisplayManager is available in app_process
    Class<?> atCls = Class.forName("android.app.ActivityThread");
    Object at = atCls.getMethod("systemMain").invoke(null);
    android.content.Context sysCtx = (android.content.Context) atCls.getMethod("getSystemContext").invoke(at);
    android.content.Context ctx = sysCtx;
    try {
      ctx = sysCtx.createPackageContext("com.android.shell", 0);
    } catch (Throwable ignored) {}
    DisplayManager dm = (DisplayManager) ctx.getSystemService(android.content.Context.DISPLAY_SERVICE);

    ImageReader reader = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 2);
    // PUBLIC | OWN_CONTENT_ONLY | TRUSTED (1<<10) | SUPPORTS_TOUCH (1<<6) where allowed
    int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        | (1 << 10); // VIRTUAL_DISPLAY_FLAG_TRUSTED
    VirtualDisplay vd = null;
    try {
      vd = dm.createVirtualDisplay("ClusterCast", W, H, DPI, reader.getSurface(), flags);
    } catch (SecurityException e) {
      // Fall back without TRUSTED flag if shell lacks ADD_TRUSTED_DISPLAY
      vd = dm.createVirtualDisplay("ClusterCast", W, H, DPI, reader.getSurface(),
          DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
    }
    final int displayId = vd.getDisplay().getDisplayId();
    System.out.println("CLUSTERCAST_DISPLAY=" + displayId);
    System.out.flush();

    // Launch requested app onto the new virtual display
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
          int pad = rs - ps * W;
          Bitmap full = Bitmap.createBitmap(W + pad / ps, H, Bitmap.Config.ARGB_8888);
          full.copyPixelsFromBuffer(buf);
          Bitmap b = (pad == 0) ? full : Bitmap.createBitmap(full, 0, 0, W, H);
          if (b != full) full.recycle();
          synchronized (lock) {
            if (latest[0] != null) latest[0].recycle();
            latest[0] = b;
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
        while (true) {
          long s0 = System.currentTimeMillis();
          Bitmap b = null;
          synchronized (lock) {
            if (latest[0] != null) {
              b = latest[0];
              latest[0] = null;
            }
          }
          if (b != null) {
            int n = sender.send(b);
            b.recycle();
            if (n > 0) { sent++; bytes += n; }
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
