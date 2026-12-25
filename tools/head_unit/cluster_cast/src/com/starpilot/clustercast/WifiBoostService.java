package com.starpilot.clustercast;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;

// Holds WifiManager.WIFI_MODE_FULL_LOW_LATENCY (zero 802.11 PS-Poll sleep) while toggled on or
// auto-started by Civic HandsFreeLink Bluetooth, and automatically releases + stops when the Civic
// HU Wi-Fi (192.168.77.*) or HandsFreeLink disconnects so normal Wi-Fi power saving resumes.
public final class WifiBoostService extends Service {
  public static final String ACTION_START = "com.starpilot.clustercast.WIFI_BOOST_START";
  public static final String ACTION_AUTO_START = "com.starpilot.clustercast.WIFI_BOOST_AUTO_START";
  public static final String ACTION_STOP = "com.starpilot.clustercast.WIFI_BOOST_STOP";
  private static final String CH_ID = "clustercast_wifi_boost";
  private static final int NOTIF_ID = 2;
  private static final long AUTO_BIND_TIMEOUT_MS = 180_000L;

  public static volatile boolean running = false;
  public static volatile boolean carWifiBound = false;

  private WifiManager.WifiLock wifiLock;
  private ConnectivityManager cm;
  private ConnectivityManager.NetworkCallback netCb;
  private volatile Network carNet;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private final Runnable autoBindTimeout = new Runnable() {
    @Override
    public void run() {
      if (!carWifiBound) {
        stopSelf();
      }
    }
  };

  public static void startAuto(Context ctx) {
    Intent i = new Intent(ctx, WifiBoostService.class);
    i.setAction(ACTION_AUTO_START);
    if (Build.VERSION.SDK_INT >= 26) {
      ctx.startForegroundService(i);
    } else {
      ctx.startService(i);
    }
  }

  public static void setEnabled(Context ctx, boolean enable) {
    Intent i = new Intent(ctx, WifiBoostService.class);
    i.setAction(enable ? ACTION_START : ACTION_STOP);
    if (enable) {
      if (Build.VERSION.SDK_INT >= 26) {
        ctx.startForegroundService(i);
      } else {
        ctx.startService(i);
      }
    } else {
      ctx.stopService(i);
    }
  }

  @Override public IBinder onBind(Intent intent) { return null; }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    String action = (intent != null) ? intent.getAction() : null;
    if (ACTION_STOP.equals(action)) {
      stopSelf();
      return START_NOT_STICKY;
    }
    startFg();
    acquireLock();
    registerCarDisconnectWatch();
    mainHandler.removeCallbacks(autoBindTimeout);
    if (ACTION_AUTO_START.equals(action) && !carWifiBound) {
      mainHandler.postDelayed(autoBindTimeout, AUTO_BIND_TIMEOUT_MS);
    }
    running = true;
    return START_NOT_STICKY;
  }

  private void startFg() {
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (Build.VERSION.SDK_INT >= 26 && nm != null) {
      NotificationChannel ch = new NotificationChannel(
          CH_ID, "Wi-Fi Low-Latency Boost", NotificationManager.IMPORTANCE_LOW);
      ch.setShowBadge(false);
      nm.createNotificationChannel(ch);
    }
    Intent stopIntent = new Intent(this, WifiBoostService.class);
    stopIntent.setAction(ACTION_STOP);
    int piFlags = Build.VERSION.SDK_INT >= 23
        ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
        : PendingIntent.FLAG_UPDATE_CURRENT;
    PendingIntent stopPi = PendingIntent.getService(this, 102, stopIntent, piFlags);

    Intent openIntent = new Intent(this, MainActivity.class);
    PendingIntent openPi = PendingIntent.getActivity(this, 103, openIntent, piFlags);

    Notification.Builder nb = Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(this, CH_ID)
        : new Notification.Builder(this);
    Notification n = nb
        .setContentTitle("Wi-Fi Low-Latency Boost ON")
        .setContentText("Max Wi-Fi speed for AA · auto-off when car disconnects")
        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
        .setOngoing(true)
        .setContentIntent(openPi)
        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Turn Off", stopPi)
        .build();
    if (Build.VERSION.SDK_INT >= 34) {
      boolean hasBt = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
          == PackageManager.PERMISSION_GRANTED;
      int fgType = hasBt
          ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
          : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
      startForeground(NOTIF_ID, n, fgType);
    } else {
      startForeground(NOTIF_ID, n);
    }
  }

  private void acquireLock() {
    if (wifiLock != null && wifiLock.isHeld()) return;
    try {
      WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
      if (wm == null) return;
      int mode = Build.VERSION.SDK_INT >= 29
          ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
          : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
      wifiLock = wm.createWifiLock(mode, "ClusterCast:LowLatencyAA");
      wifiLock.setReferenceCounted(false);
      wifiLock.acquire();
    } catch (Throwable ignored) {
    }
  }

  private void registerCarDisconnectWatch() {
    if (netCb != null) return;
    try {
      cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
      if (cm == null) return;
      // Check if already connected to the Civic HU Wi-Fi subnet (192.168.77.*).
      Network[] existing = cm.getAllNetworks();
      if (existing != null) {
        for (Network net : existing) {
          if (isCivicHuWifi(cm, net)) {
            carNet = net;
            carWifiBound = true;
            break;
          }
        }
      }
      NetworkRequest req = new NetworkRequest.Builder()
          .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
          .build();
      netCb = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
          if (hasCivicHuIp(lp)) {
            carNet = network;
            carWifiBound = true;
            mainHandler.removeCallbacks(autoBindTimeout);
          }
        }

        @Override
        public void onLost(Network network) {
          if (network != null && network.equals(carNet)) {
            carNet = null;
            carWifiBound = false;
            stopSelf();
          }
        }
      };
      cm.registerNetworkCallback(req, netCb);
    } catch (Throwable ignored) {
    }
  }

  private static boolean isCivicHuWifi(ConnectivityManager cm, Network net) {
    try {
      NetworkCapabilities caps = cm.getNetworkCapabilities(net);
      if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false;
      return hasCivicHuIp(cm.getLinkProperties(net));
    } catch (Throwable ignored) {
      return false;
    }
  }

  static boolean hasCivicHuIp(LinkProperties lp) {
    if (lp == null) return false;
    List<LinkAddress> addrs = lp.getLinkAddresses();
    if (addrs == null) return false;
    for (int i = 0; i < addrs.size(); i++) {
      InetAddress addr = addrs.get(i).getAddress();
      if (addr instanceof Inet4Address) {
        String ip = addr.getHostAddress();
        if (ip != null && ip.startsWith("192.168.77.")) return true;
      }
    }
    return false;
  }

  @Override
  public void onDestroy() {
    mainHandler.removeCallbacks(autoBindTimeout);
    running = false;
    carWifiBound = false;
    carNet = null;
    try {
      if (cm != null && netCb != null) cm.unregisterNetworkCallback(netCb);
    } catch (Throwable ignored) {
    } finally {
      netCb = null;
    }
    try {
      if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    } catch (Throwable ignored) {
    } finally {
      wifiLock = null;
    }
    super.onDestroy();
  }
}
