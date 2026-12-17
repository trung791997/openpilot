package com.starpilot.waatablet;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public class WaaTabletService extends Service {
  private static final int PORT = 5288;
  private static final UUID WAA_UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66");
  private static final String CHANNEL = "waatablet";

  private volatile boolean running;
  private WifiManager.LocalOnlyHotspotReservation reservation;
  private ServerSocket tcpServer;
  private BluetoothServerSocket rfcommServer;
  private final Set<Closeable> open = Collections.synchronizedSet(new HashSet<Closeable>());

  private volatile String ssid, pass, bssid, hotspotIp;

  @Override public IBinder onBind(Intent i) { return null; }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (running) return START_NOT_STICKY;
    running = true;
    NotificationManager nm = getSystemService(NotificationManager.class);
    nm.createNotificationChannel(new NotificationChannel(CHANNEL, "WAA Tablet", NotificationManager.IMPORTANCE_LOW));
    Notification n = new Notification.Builder(this, CHANNEL)
        .setContentTitle("WAA Tablet running")
        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
        .build();
    startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
    Log.i("service start");
    startTcp();
    startHotspot();
    return START_NOT_STICKY;
  }

  @Override
  public void onDestroy() {
    running = false;
    Log.i("service stop");
    if (reservation != null) { try { reservation.close(); } catch (Exception e) { } reservation = null; }
    close(tcpServer);
    close(rfcommServer);
    synchronized (open) { for (Closeable c : open.toArray(new Closeable[0])) close(c); }
    super.onDestroy();
  }

  private static void close(Closeable c) { if (c != null) try { c.close(); } catch (Exception e) { } }

  // ---- hotspot ----
  private void startHotspot() {
    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
    try {
      wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
        @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
          if (!running) { r.close(); return; }
          reservation = r;
          SoftApConfiguration c = r.getSoftApConfiguration();
          ssid = c.getSsid();
          pass = c.getPassphrase();
          android.net.MacAddress mac = c.getBssid();
          bssid = mac == null ? null : mac.toString();
          Log.i("hotspot started ssid=" + ssid + " passLen=" + (pass == null ? -1 : pass.length())
              + " configBssid=" + bssid + " security=" + c.getSecurityType());
          new Thread(new Runnable() { public void run() { finishHotspot(); } }, "hotspot-ip").start();
        }
        @Override public void onStopped() { Log.i("hotspot stopped"); }
        @Override public void onFailed(int reason) { Log.i("hotspot FAILED reason=" + reason
            + " (1=NO_CHANNEL 2=GENERIC 3=INCOMPATIBLE_MODE 4=TETHERING_DISALLOWED)"); }
      }, new Handler(Looper.getMainLooper()));
    } catch (Exception e) {
      Log.e("startLocalOnlyHotspot", e);
    }
  }

  private void finishHotspot() {
    String ifName = null, hwMac = null;
    for (int attempt = 0; attempt < 20 && running && hotspotIp == null; attempt++) {
      try {
        Set<String> stationIps = new HashSet<String>();
        NetworkInterface wlan0 = NetworkInterface.getByName("wlan0");
        if (wlan0 != null) for (InetAddress a : Collections.list(wlan0.getInetAddresses()))
          if (a instanceof Inet4Address) stationIps.add(a.getHostAddress());
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
          if (!ni.isUp() || ni.isLoopback() || "wlan0".equals(ni.getName())) continue;
          for (InetAddress a : Collections.list(ni.getInetAddresses())) {
            if (!(a instanceof Inet4Address) || stationIps.contains(a.getHostAddress())) continue;
            String name = ni.getName();
            // Prefer AP-looking interfaces; otherwise take the first candidate.
            boolean apLike = name.startsWith("swlan") || name.startsWith("ap") || name.equals("wlan1");
            Log.i("candidate iface " + name + " ip=" + a.getHostAddress() + (apLike ? " (ap-like)" : ""));
            if (hotspotIp == null || apLike) {
              hotspotIp = a.getHostAddress(); ifName = name;
              byte[] hw = ni.getHardwareAddress();
              hwMac = hw == null ? null : fmtMac(hw);
            }
          }
        }
      } catch (Exception e) { Log.e("enumerate interfaces", e); }
      if (hotspotIp == null) try { Thread.sleep(500); } catch (InterruptedException e) { return; }
    }
    if (hotspotIp == null) { Log.i("could not find hotspot IPv4 interface; RFCOMM not started"); return; }
    Log.i("hotspot iface=" + ifName + " ip=" + hotspotIp);
    String src;
    if (bssid != null && !bssid.isEmpty()) src = "config";
    else if (hwMac != null) { bssid = hwMac; src = "interface-hwaddr"; }
    else { bssid = "00:00:00:00:00:00"; src = "zero-fallback"; }
    Log.i("bssid=" + bssid + " source=" + src);
    startRfcomm();
  }

  private static String fmtMac(byte[] b) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < b.length; i++) { if (i > 0) sb.append(':'); sb.append(String.format("%02x", b[i] & 0xff)); }
    return sb.toString();
  }

  // ---- TCP 5288 ----
  private void startTcp() {
    new Thread(new Runnable() { public void run() {
      try {
        tcpServer = new ServerSocket();
        tcpServer.setReuseAddress(true);
        tcpServer.bind(new InetSocketAddress("0.0.0.0", PORT));
        Log.i("TCP listening on 0.0.0.0:" + PORT);
        while (running) {
          final Socket s = tcpServer.accept();
          new Thread(new Runnable() { public void run() { handleTcp(s); } }, "tcp-client").start();
        }
      } catch (Exception e) { if (running) Log.e("tcp server", e); }
    } }, "tcp-accept").start();
  }

  private void handleTcp(Socket s) {
    open.add(s);
    try {
      Log.i("TCP accepted from " + s.getRemoteSocketAddress());
      s.setSoTimeout(10000);
      byte[] buf = new byte[64];
      int n;
      try { n = s.getInputStream().read(buf); } catch (java.net.SocketTimeoutException e) { n = -2; }
      if (n > 0) Log.i("TCP first " + n + " bytes: " + hex(buf, n));
      else Log.i("TCP no data (" + (n == -1 ? "EOF" : "timeout") + ")");
      Thread.sleep(30000);
    } catch (Exception e) {
      Log.e("tcp client", e);
    } finally { close(s); open.remove(s); Log.i("TCP closed"); }
  }

  private static String hex(byte[] b, int n) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < n; i++) sb.append(String.format("%02x", b[i] & 0xff));
    return sb.toString();
  }

  // ---- RFCOMM / WPP ----
  private void startRfcomm() {
    new Thread(new Runnable() { public void run() {
      try {
        BluetoothAdapter ad = getSystemService(BluetoothManager.class).getAdapter();
        if (ad == null || !ad.isEnabled()) { Log.i("Bluetooth unavailable or disabled"); return; }
        rfcommServer = ad.listenUsingRfcommWithServiceRecord("AndroidAutoWireless", WAA_UUID);
        Log.i("RFCOMM listening, uuid=" + WAA_UUID);
        while (running) {
          final BluetoothSocket s = rfcommServer.accept();
          new Thread(new Runnable() { public void run() { handleRfcomm(s); } }, "rfcomm-client").start();
        }
      } catch (Exception e) { if (running) Log.e("rfcomm server", e); }
    } }, "rfcomm-accept").start();
  }

  private void handleRfcomm(BluetoothSocket sock) {
    open.add(sock);
    try {
      Log.i("RFCOMM peer connected: " + sock.getRemoteDevice().getAddress());
      InputStream in = sock.getInputStream();
      OutputStream out = sock.getOutputStream();
      send(out, WppCodec.MSG_WIFI_START_REQUEST, WppCodec.encodeWifiStartRequest(hotspotIp, PORT));
      while (running) {
        WppCodec.Frame f = WppCodec.readFrame(in);
        if (f == null) { Log.i("RFCOMM peer closed"); break; }
        logFrame("RX", f.msgId, f.payload);
        if (f.msgId == WppCodec.MSG_WIFI_INFO_REQUEST) {
          send(out, WppCodec.MSG_WIFI_INFO_RESPONSE, WppCodec.encodeWifiInfoResponse(
              ssid, pass, bssid, WppCodec.DEFAULT_SECURITY_MODE, WppCodec.DEFAULT_ACCESS_POINT_TYPE));
        }
      }
    } catch (Exception e) {
      if (running) Log.e("rfcomm client", e);
    } finally { close(sock); open.remove(sock); }
  }

  private void send(OutputStream out, int id, byte[] payload) throws java.io.IOException {
    out.write(WppCodec.encodeFrame(id, payload));
    out.flush();
    logFrame("TX", id, payload);
  }

  private void logFrame(String dir, int id, byte[] p) {
    String d;
    try {
      switch (id) {
        case WppCodec.MSG_WIFI_START_REQUEST: {
          // Same field layout (1=ip, 2=port) as WifiStartResponse; status not present.
          WppCodec.WifiStartResponse r = WppCodec.decodeWifiStartResponse(p);
          d = "WifiStartRequest ip=" + r.ip + " port=" + r.port; break; }
        case WppCodec.MSG_WIFI_INFO_REQUEST:
          d = "WifiInfoRequest"; break;
        case WppCodec.MSG_WIFI_INFO_RESPONSE: {
          WppCodec.WifiInfoResponse r = WppCodec.decodeWifiInfoResponse(p);
          d = "WifiInfoResponse ssid=" + r.ssid + " keyLen=" + r.key.length() + " bssid=" + r.bssid
              + " security=" + r.securityMode + " apType=" + r.accessPointType; break; }
        case WppCodec.MSG_WIFI_START_RESPONSE: {
          WppCodec.WifiStartResponse r = WppCodec.decodeWifiStartResponse(p);
          d = "WifiStartResponse ip=" + r.ip + " port=" + r.port + " status=" + r.status; break; }
        case WppCodec.MSG_WIFI_CONNECT_STATUS:
          d = "WifiConnectStatus status=" + WppCodec.decodeWifiConnectStatus(p).status; break;
        default:
          d = "unknown payloadHex=" + hex(p, p.length);
      }
    } catch (Exception e) { d = "decode error " + e + " payloadHex=" + hex(p, p.length); }
    Log.i(dir + " id=" + id + " len=" + p.length + " " + d);
  }
}
