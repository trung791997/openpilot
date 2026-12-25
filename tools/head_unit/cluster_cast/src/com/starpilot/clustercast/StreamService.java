package com.starpilot.clustercast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

// Foreground MediaProjection fallback using zero-copy hardware H.264 (576x192 @ up to 60 fps).
public final class StreamService extends Service {
  public static final String ACTION_START = "com.starpilot.clustercast.START";
  public static final String ACTION_STOP = "com.starpilot.clustercast.STOP";
  public static final String EXTRA_CODE = "result_code";
  public static final String EXTRA_DATA = "result_data";
  public static final String EXTRA_HOST = "host";
  public static final String EXTRA_PORT = "port";
  public static final String EXTRA_FPS = "fps";
  public static final String EXTRA_QUALITY = "quality";
  public static final String EXTRA_CROP_Y = "crop_y";
  public static volatile boolean running = false;
  public static volatile String statusLine = "Idle";

  private MediaProjection projection;
  private VirtualDisplay vdisp;
  private H264StreamEncoder encoder;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Runnable statusSync = new Runnable() {
    @Override public void run() {
      H264StreamEncoder e = encoder;
      if (running && e != null) {
        statusLine = e.statusLine;
        ui.postDelayed(this, 1000);
      }
    }
  };

  @Override public IBinder onBind(Intent i) { return null; }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    WifiNet.init(this);
    if (intent == null || ACTION_STOP.equals(intent.getAction())) {
      stopSelf();
      return START_NOT_STICKY;
    }
    releaseSession();
    startFg();

    final String host = intent.getStringExtra("host");
    final int port = intent.getIntExtra("port", 5290);
    final int fps = Math.max(1, Math.min(60, intent.getIntExtra("fps", 60)));
    final int quality = Math.max(30, Math.min(95, intent.getIntExtra("quality", 60)));
    final int resultCode = intent.getIntExtra("result_code", 0);
    final Intent data = intent.getParcelableExtra("result_data");
    final int bitrate = 800_000 + (quality - 30) * 40_000;

    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
    projection = mpm.getMediaProjection(resultCode, data);
    if (projection == null) {
      statusLine = "MediaProjection denied";
      stopSelf();
      return START_NOT_STICKY;
    }

    try {
      encoder = new H264StreamEncoder(host, port, fps, bitrate);
    } catch (Throwable t) {
      statusLine = "H.264 init failed: " + t.getMessage();
      stopSelf();
      return START_NOT_STICKY;
    }

    DisplayMetrics dm = new DisplayMetrics();
    ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);

    projection.registerCallback(new MediaProjection.Callback() {
      @Override public void onStop() { stopSelf(); }
    }, ui);

    vdisp = projection.createVirtualDisplay("ClusterCast",
        H264StreamEncoder.WIDTH, H264StreamEncoder.HEIGHT, dm.densityDpi,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.getInputSurface(), null, ui);

    encoder.start();
    running = true;
    statusLine = "H.264 casting -> " + host + ":" + port;
    ui.postDelayed(statusSync, 1000);
    return START_NOT_STICKY;
  }

  private void startFg() {
    String ch = "clustercast";
    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
    if (Build.VERSION.SDK_INT >= 26) {
      nm.createNotificationChannel(new NotificationChannel(ch, "ClusterCast", NotificationManager.IMPORTANCE_LOW));
    }
    Notification.Builder nb = (Build.VERSION.SDK_INT >= 26)
        ? new Notification.Builder(this, ch)
        : new Notification.Builder(this);
    Notification n = nb.setContentTitle("ClusterCast H.264")
        .setContentText("Hardware H.264 streaming to Civic cluster")
        .setSmallIcon(android.R.drawable.ic_menu_compass)
        .build();
    if (Build.VERSION.SDK_INT >= 29) {
      startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
    } else {
      startForeground(1, n);
    }
  }

  private void releaseSession() {
    running = false;
    ui.removeCallbacks(statusSync);
    if (vdisp != null) { vdisp.release(); vdisp = null; }
    if (encoder != null) { encoder.stop(); encoder = null; }
    if (projection != null) { projection.stop(); projection = null; }
  }

  @Override
  public void onDestroy() {
    releaseSession();
    statusLine = "Idle";
    super.onDestroy();
  }
}
