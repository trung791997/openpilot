package com.starpilot.waabridge;

// Standalone host JVM assert test for WaaService pure helpers (no Android runtime required).
public final class WaaAuditTest {
  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
  }

  public static void main(String[] args) {
    // queryParam
    check("phone".equals(WaaService.queryParam("to=phone", "to")), "single param");
    check("starport".equals(WaaService.queryParam("a=1&to=starport&b=2", "to")), "multi param");
    check(WaaService.queryParam("a=1&b=2", "to") == null, "missing param");
    check(WaaService.queryParam("", "to") == null, "empty query");
    check(WaaService.queryParam(null, "to") == null, "null query");

    // maskMac
    check("..:AB:CD".equals(WaaService.maskMac("11:22:33:44:AB:CD")), "normal mac");
    check("..:??:??".equals(WaaService.maskMac(null)), "null mac");
    check("..:??:??".equals(WaaService.maskMac("1234")), "short mac");

    // applyTuneQuery + formatTuneProps
    int[] cfg = new int[] {60, 0, 1}; // [fps, dpi, vtime]
    WaaService.applyTuneQuery(cfg, "dpi=110&fps=30&vtime=0");
    check(cfg[0] == 30 && cfg[1] == 110 && cfg[2] == 0, "valid tune query");

    // invalid values are ignored (keep previous valid values)
    WaaService.applyTuneQuery(cfg, "dpi=1200&fps=45&vtime=9");
    check(cfg[0] == 30 && cfg[1] == 110 && cfg[2] == 1, "invalid fps/dpi ignored, nonzero vtime=1");

    WaaService.applyTuneQuery(cfg, "dpi=-5&fps=notanint");
    check(cfg[0] == 30 && cfg[1] == 110, "negative dpi and bad int ignored");

    String text = WaaService.formatTuneProps(cfg);
    check(text.contains("fps=30\n"), "format fps");
    check(text.contains("dpi=110\n"), "format dpi");
    check(text.contains("vtime=1\n"), "format vtime");

    // applyClusterQuery + formatClusterProps
    String[] ccfg = new String[] {"map", "bubbles"};
    WaaService.applyClusterQuery(ccfg, "mode=cielo&bar=bar");
    check("cielo".equals(ccfg[0]) && "bar".equals(ccfg[1]), "valid cluster query");
    WaaService.applyClusterQuery(ccfg, "mode=bogus&bar=nope");
    check("cielo".equals(ccfg[0]) && "bar".equals(ccfg[1]), "invalid cluster query ignored");
    WaaService.applyClusterQuery(ccfg, "mode=stock&bar=off");
    check("stock".equals(ccfg[0]) && "off".equals(ccfg[1]), "stock and off accepted");
    String ctext = WaaService.formatClusterProps(ccfg);
    check(ctext.contains("mode=stock\n") && ctext.contains("bar=off\n"), "format cluster props");

    // unixSocketListed (non-destructive /proc/net/unix check)
    String procUnix =
        "Num       RefCount Protocol Flags    Type St Inode Path\n"
        + "00000000: 00000002 00000000 00010000 0001 01 12345 @aaroad.cstream\n"
        + "00000000: 00000002 00000000 00010000 0001 01 12346 @aaroad.climate\n"
        + "00000000: 00000002 00000000 00010000 0001 01 12347 @aaroad.cstream2\n";
    check(WaaService.unixSocketListed(procUnix, "aaroad.cstream"), "matches @aaroad.cstream");
    check(WaaService.unixSocketListed(procUnix, "aaroad.climate"), "matches @aaroad.climate");
    check(!WaaService.unixSocketListed(procUnix, "waa_gal"), "missing socket returns false");
    check(!WaaService.unixSocketListed(
        "00000000: 00000002 00000000 00010000 0001 01 12347 @aaroad.cstream2\n",
        "aaroad.cstream"), "prefix does not false-match");
    check(!WaaService.unixSocketListed(null, "aaroad.cstream"), "null proc text");
    check(!WaaService.unixSocketListed("", "aaroad.cstream"), "empty proc text");

    // parseWifiMode
    check("debug".equals(WaaService.parseWifiMode("mode=debug")), "wifi debug");
    check("debug".equals(WaaService.parseWifiMode("mode=on")), "wifi on");
    check("debug".equals(WaaService.parseWifiMode("mode=1")), "wifi 1");
    check("driving".equals(WaaService.parseWifiMode("mode=driving")), "wifi driving");
    check("driving".equals(WaaService.parseWifiMode("mode=off")), "wifi off");
    check("driving".equals(WaaService.parseWifiMode("mode=0")), "wifi 0");
    check(WaaService.parseWifiMode("mode=bogus") == null, "wifi bogus ignored");
    check(WaaService.parseWifiMode("") == null, "wifi empty ignored");

    // HotspotGuard.desiredAction (Driving vs Debug)
    check(HotspotGuard.desiredAction(false, false, "DISCONNECTED") == HotspotGuard.ACTION_DISCONNECT, "driving disconnects when not dropped");
    check(HotspotGuard.desiredAction(false, true, "COMPLETED") == HotspotGuard.ACTION_DISCONNECT, "driving disconnects if wpa reconnected");
    check(HotspotGuard.desiredAction(false, true, "ASSOCIATING") == HotspotGuard.ACTION_DISCONNECT, "driving disconnects if associating");
    check(HotspotGuard.desiredAction(false, true, "SCANNING") == HotspotGuard.ACTION_DISCONNECT, "driving silences wpa scanning");
    check(HotspotGuard.desiredAction(false, true, "DISCONNECTED") == HotspotGuard.ACTION_NONE, "driving stays disconnected");
    check(HotspotGuard.desiredAction(false, true, "INACTIVE") == HotspotGuard.ACTION_NONE, "driving stays inactive");
    check(HotspotGuard.desiredAction(true, true, "COMPLETED") == HotspotGuard.ACTION_RECONNECT, "debug clears dropped flag via reconnect");
    check(HotspotGuard.desiredAction(true, false, "DISCONNECTED") == HotspotGuard.ACTION_RECONNECT, "debug reconnects when disconnected");
    check(HotspotGuard.desiredAction(true, false, "INACTIVE") == HotspotGuard.ACTION_RECONNECT, "debug reconnects when inactive");
    check(HotspotGuard.desiredAction(true, false, "COMPLETED") == HotspotGuard.ACTION_NONE, "debug stays connected");

    // HotspotGuard.needsWpaPoll (zero-fork steady-state guard)
    check(!HotspotGuard.needsWpaPoll(false, true, "down", false, 5000L), "driving steady down skips wpa_cli");
    check(!HotspotGuard.needsWpaPoll(false, true, "dormant", false, 5000L), "driving steady dormant skips wpa_cli");
    check(HotspotGuard.needsWpaPoll(false, true, "up", false, 5000L), "driving wlan0 up triggers wpa_cli");
    check(HotspotGuard.needsWpaPoll(false, false, "down", false, 5000L), "driving not dropped triggers wpa_cli");
    check(HotspotGuard.needsWpaPoll(false, true, "down", true, 5000L), "mode change triggers wpa_cli");
    check(HotspotGuard.needsWpaPoll(false, true, "down", false, HotspotGuard.WPA_SAFETY_POLL_MS), "safety interval triggers wpa_cli");
    check(HotspotGuard.needsWpaPoll(false, true, "", false, 5000L), "empty operstate triggers wpa_cli");
    check(HotspotGuard.needsWpaPoll(false, true, "unknown", false, 5000L), "unknown operstate triggers wpa_cli");
    check(!HotspotGuard.needsWpaPoll(true, false, "up", false, 5000L), "debug steady up skips wpa_cli");
    check(HotspotGuard.needsWpaPoll(true, false, "down", false, 5000L), "debug wlan0 down triggers wpa_cli");
    check(HotspotGuard.needsWpaPoll(true, true, "up", false, 5000L), "debug dropped triggers wpa_cli");

    // HotspotGuard.isApHealthy & shouldRestartAp (sleep/wake hostapd watchdog)
    check(HotspotGuard.isApHealthy(true, true, "up"), "ap healthy when hostapd+udhcpd+up");
    check(!HotspotGuard.isApHealthy(false, true, "up"), "ap unhealthy when hostapd dead");
    check(!HotspotGuard.isApHealthy(true, false, "up"), "ap unhealthy when udhcpd dead");
    check(!HotspotGuard.isApHealthy(true, true, "down"), "ap unhealthy when ap0 down");
    check(!HotspotGuard.isApHealthy(true, true, ""), "ap unhealthy when ap0 missing");
    check(!HotspotGuard.shouldRestartAp(false, true, false, 2, HotspotGuard.AP_RESTART_COOLDOWN_MS), "skip restart if waa_ap.sh missing");
    check(!HotspotGuard.shouldRestartAp(true, false, false, 2, HotspotGuard.AP_RESTART_COOLDOWN_MS), "skip restart if wlan0 off");
    check(!HotspotGuard.shouldRestartAp(true, true, true, 2, HotspotGuard.AP_RESTART_COOLDOWN_MS), "skip restart when ap healthy");
    check(!HotspotGuard.shouldRestartAp(true, true, false, 1, HotspotGuard.AP_RESTART_COOLDOWN_MS), "debounce single unhealthy check");
    check(!HotspotGuard.shouldRestartAp(true, true, false, 2, 10000L), "respect restart cooldown");
    check(HotspotGuard.shouldRestartAp(true, true, false, 2, HotspotGuard.AP_RESTART_COOLDOWN_MS), "restart when unhealthy >= threshold and past cooldown");

    System.out.println("WaaAuditTest: ALL PASSED");
  }
}
