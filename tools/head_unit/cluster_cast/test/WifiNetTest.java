package com.starpilot.clustercast;

// Standalone host JVM assert tests for WifiNet.isLanIpv4.
public class WifiNetTest {
  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
  }

  public static void main(String[] args) {
    check(WifiNet.isLanIpv4("192.168.77.1"), "192.168.77.1 is LAN");
    check(WifiNet.isLanIpv4("10.194.62.25"), "10.194.62.25 is LAN");
    check(WifiNet.isLanIpv4("172.16.0.1"), "172.16.0.1 is LAN");
    check(WifiNet.isLanIpv4("172.31.255.254"), "172.31.255.254 is LAN");
    check(!WifiNet.isLanIpv4("172.15.0.1"), "172.15.0.1 not LAN");
    check(!WifiNet.isLanIpv4("172.32.0.1"), "172.32.0.1 not LAN");
    check(!WifiNet.isLanIpv4("100.79.53.19"), "Tailscale CGNAT not LAN");
    check(!WifiNet.isLanIpv4("127.0.0.1"), "loopback not LAN");
    check(!WifiNet.isLanIpv4("8.8.8.8"), "public IP not LAN");
    check(!WifiNet.isLanIpv4("civic-hu"), "hostname not LAN");
    check(!WifiNet.isLanIpv4(""), "empty not LAN");
    check(!WifiNet.isLanIpv4(null), "null not LAN");
    System.out.println("WifiNetTest: ALL PASSED");
  }
}
