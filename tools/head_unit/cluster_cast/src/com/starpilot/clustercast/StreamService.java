package com.starpilot.clustercast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

// MediaProjection fallback streamer: captures a 584x215 center-cropped strip from the phone
// (or single app on Android 14+) and sends JPEG frames to 192.168.77.1:5290.
public final class StreamService extends Service {
  public static final String EXTRA_CODE = "code";
  public static final String EXTRA_DATA = "data";
  public static final String EXTRA_HOST = "host";
  public static final String EXTRA_PORT = "port";
  public static final String EXTRA_FPS = "fps";
  public static final String EXTRA_QUALITY = "quality";
  public static final String EXTRA_CROP_Y = "crop_y"; // 0..100 percent
  public static final String ACTION_STOP = "com.starpilot.clustercast.STOP";

  public static final int OUT_W = 584;
  public static final int OUT_H = 215;

  public static volatile boolean running;
  public static volatile String statusLine = "Idle";

  private static final String CH_ID = "clustercast";
  private MediaProjection projection;
  private VirtualDisplay vdisp;
  private ImageReader reader;
  private HandlerThread capThread;
  private Thread sendThread;
  private final AtomicBoolean active = new AtomicBoolean();
  private final Object frameLock = new Object();
  private Bitmap latestBmp;

  @Override
  public IBinder onBind(Intent intent) { return null; }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent == null || ACTION_STOP.equals(intent.getAction())) {
      stopSelf();
      return START_NOT_STICKY;
    }
    startForegroundNotif();
    int code = intent.getIntExtra(EXTRA_CODE, 0);
    Intent data = intent.getParcelableExtra(EXTRA_DATA);
    final String host = intent.getStringExtra(EXTRA_HOST);
    final int port = intent.getIntExtra(EXTRA_PORT, 5290);
    final int fps = Math.max(1, Math.min(30, intent.getIntExtra(EXTRA_FPS, 12)));
    final int quality = Math.max(30, Math.min(95, intent.getIntExtra(EXTRA_QUALITY, 72)));
    final int cropY = Math.max(0, Math.min(100, intent.getIntExtra(EXTRA_CROP_Y, 50)));

    if (data == null) {
      statusLine = "No MediaProjection token";
      stopSelf();
      return START_NOT_STICKY;
    }
    stopCapture();
    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
    projection = mpm.getMediaProjection(code, data);
    if (projection == null) {
      statusLine = "MediaProjection denied";
      stopSelf();
      return START_NOT_STICKY;
    }
    android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
    int capW = OUT_W;
    int capH = Math.max(OUT_H, Math.round((float) dm.heightPixels * capW / Math.max(1, dm.widthPixels)));
    // Round to even
    capH = (capH + 1) & ~1;

    capThread = new HandlerThread("cc-cap");
    capThread.start();
    Handler capHdl = new Handler(capThread.getLooper());
    reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
    final int fCapW = capW, fCapH = capH;
    reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
      @Override
      public void onImageAvailable(ImageReader r) {
        Image img = null;
        try {
          img = r.acquireLatestImage();
          if (img == null) return;
          Image.Plane plane = img.getPlanes()[0];
          ByteBuffer buf = plane.getBuffer();
          int pixelStride = plane.getPixelStride();
          int rowStride = plane.getRowStride();
          int rowPadding = rowStride - pixelStride * fCapW;
          Bitmap full = Bitmap.createBitmap(fCapW + rowPadding / pixelStride, fCapH, Bitmap.Config.ARGB_8888);
          full.copyPixelsFromBuffer(buf);
          int appH = OUT_H - 24;
          int maxTop = Math.max(0, fCapH - appH);
          int top = Math.round(maxTop * (cropY / 100f));
          Bitmap slice = Bitmap.createBitmap(full, 0, top, OUT_W, Math.min(appH, fCapH - top));
          full.recycle();
          Bitmap cropped = Bitmap.createBitmap(OUT_W, OUT_H, Bitmap.Config.ARGB_8888);
          Canvas cv = new Canvas(cropped);
          cv.drawColor(Color.BLACK);
          cv.drawBitmap(slice, 0f, 24f, null);
          slice.recycle();
          synchronized (frameLock) {
            if (latestBmp != null) latestBmp.recycle();
            latestBmp = cropped;
          }
        } catch (Throwable ignored) {
        } finally {
          if (img != null) img.close();
        }
      }
    }, capHdl);

    projection.registerCallback(new MediaProjection.Callback() {
      @Override public void onStop() {
        stopSelf();
      }
    }, capHdl);

    vdisp = projection.createVirtualDisplay("ClusterCast", capW, capH, dm.densityDpi,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, capHdl);

    active.set(true);
    running = true;
    statusLine = "Streaming MediaProjection -> " + host + ":" + port;
    sendThread = new Thread(new Runnable() {
      @Override
      public void run() {
        FrameSender sender = new FrameSender(host, port, quality);
        long intervalMs = 1000L / fps;
        long sent = 0, bytes = 0, t0 = System.currentTimeMillis();
        long lastSendMs = 0;
        Bitmap lastFrame = null;
        try {
          while (active.get()) {
            long start = System.currentTimeMillis();
            Bitmap fresh = null;
            synchronized (frameLock) {
              if (latestBmp != null) {
                fresh = latestBmp;
                latestBmp = null;
              }
            }
            if (fresh != null) {
              if (lastFrame != null) lastFrame.recycle();
              lastFrame = fresh;
              int n = sender.send(lastFrame);
              if (n > 0) { sent++; bytes += n; lastSendMs = start; }
            } else if (lastFrame != null && (start - lastSendMs) >= 1000) {
              int n = sender.send(lastFrame);
              if (n > 0) { sent++; bytes += n; lastSendMs = start; }
            }
            long now = System.currentTimeMillis();
            if (now - t0 >= 2000) {
              float actualFps = sent * 1000f / (now - t0);
              float kbps = (bytes / 1024f) * 1000f / (now - t0);
              statusLine = String.format("Streaming %.1f fps (%.0f KB/s) -> %s:%d", actualFps, kbps, host, port);
              sent = 0;
              bytes = 0;
              t0 = now;
            }
            long sleep = intervalMs - (System.currentTimeMillis() - start);
            if (sleep > 2) {
              try { Thread.sleep(sleep); } catch (InterruptedException ignored) {}
            }
          }
        } finally {
          if (lastFrame != null) lastFrame.recycle();
          sender.close();
        }
      }
    }, "cc-send");
    sendThread.setDaemon(true);
    sendThread.start();
    return START_STICKY;
  }

  private void startForegroundNotif() {
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    NotificationChannel ch = new NotificationChannel(CH_ID, "ClusterCast", NotificationManager.IMPORTANCE_LOW);
    nm.createNotificationChannel(ch);
    Notification n = new Notification.Builder(this, CH_ID)
        .setContentTitle("ClusterCast active")
        .setContentText("Streaming to Civic cluster")
        .setSmallIcon(android.R.drawable.ic_menu_compass)
        .build();
    if (Build.VERSION.SDK_INT >= 29) {
      startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
    } else {
      startForeground(1, n);
    }
  }

  private void stopCapture() {
    active.set(false);
    running = false;
    if (vdisp != null) { vdisp.release(); vdisp = null; }
    if (reader != null) { reader.close(); reader = null; }
    if (projection != null) { projection.stop(); projection = null; }
    if (capThread != null) { capThread.quitSafely(); capThread = null; }
    synchronized (frameLock) {
      if (latestBmp != null) { latestBmp.recycle(); latestBmp = null; }
    }
    statusLine = "Idle";
  }

  @Override
  public void onDestroy() {
    stopCapture();
    super.onDestroy();
  }
}
