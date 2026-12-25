package com.starpilot.clustercast;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.util.List;

// Binds LAN sockets and HTTP connections to the matching Wi-Fi Network so Android 10+ keeps
// traffic on a local-only HU AP (HUTEST5, 192.168.77.0/24) instead of routing it out 5G/LTE.
final class WifiNet {
  private static volatile Context appCtx;

  private WifiNet() {}

  static void init(Context ctx) {
    if (ctx != null) appCtx = ctx.getApplicationContext();
  }

  // Pure RFC1918 IPv4 check (excludes Tailscale 100.64.0.0/10, loopback, hostnames, public IPs).
  static boolean isLanIpv4(String host) {
    if (host == null || host.length() == 0) return false;
    String[] parts = host.trim().split("\\.");
    if (parts.length != 4) return false;
    try {
      int a = Integer.parseInt(parts[0]);
      int b = Integer.parseInt(parts[1]);
      int c = Integer.parseInt(parts[2]);
      int d = Integer.parseInt(parts[3]);
      if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) {
        return false;
      }
      return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168);
    } catch (NumberFormatException ignored) {
      return false;
    }
  }

  private static String prefix24(String ip) {
    if (ip == null) return null;
    int lastDot = ip.lastIndexOf('.');
    return lastDot > 0 ? ip.substring(0, lastDot + 1) : null;
  }

  private static Network findWifiNetwork(String targetHost) {
    Context ctx = appCtx;
    if (ctx == null) return null;
    ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
    if (cm == null) return null;
    String wantPrefix = prefix24(targetHost);
    Network unvalidatedWifi = null;
    try {
      Network[] nets = cm.getAllNetworks();
      for (int i = 0; i < nets.length; i++) {
        Network n = nets[i];
        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            && unvalidatedWifi == null) {
          unvalidatedWifi = n;
        }
        if (wantPrefix != null) {
          LinkProperties lp = cm.getLinkProperties(n);
          if (lp != null) {
            List<LinkAddress> addrs = lp.getLinkAddresses();
            for (int j = 0; j < addrs.size(); j++) {
              InetAddress ia = addrs.get(j).getAddress();
              if (ia instanceof Inet4Address && wantPrefix.equals(prefix24(ia.getHostAddress()))) {
                return n;
              }
            }
          }
        }
      }
    } catch (Throwable ignored) {
    }
    return unvalidatedWifi;
  }

  static Socket createSocket(String host) throws IOException {
    if (isLanIpv4(host)) {
      Network n = findWifiNetwork(host);
      if (n != null) return n.getSocketFactory().createSocket();
    }
    return new Socket();
  }

  static HttpURLConnection openHttp(URL url) throws IOException {
    String host = url.getHost();
    if (isLanIpv4(host)) {
      Network n = findWifiNetwork(host);
      if (n != null) return (HttpURLConnection) n.openConnection(url);
    }
    return (HttpURLConnection) url.openConnection();
  }
}
