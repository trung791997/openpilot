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

    System.out.println("WaaAuditTest: ALL PASSED");
  }
}
