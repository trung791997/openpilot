package com.starpilot.aaroad;

// Standalone host JVM assert test for HeaderEvent.parse (no Android runtime required).
public final class HeaderEventTest {
  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
  }

  public static void main(String[] args) {
    // Fan interrupt
    HeaderEvent fan = HeaderEvent.parse(new int[] {2, 10}, new String[] {"13", "5"});
    check(fan != null && fan.kind == HeaderEvent.FAN && fan.interrupt && fan.level == 5, "fan 5");
    check(HeaderEvent.parse(new int[] {2, 10}, new String[] {"13", "99"}) == null, "fan out of range");

    // Volume interrupt
    HeaderEvent vol = HeaderEvent.parse(new int[] {2, 27}, new String[] {"12", "22", "32", null});
    check(vol != null && vol.kind == HeaderEvent.VOLUME && vol.interrupt && vol.level == 22, "vol 22");
    HeaderEvent volClamp = HeaderEvent.parse(new int[] {2, 27}, new String[] {"12", "45"});
    check(volClamp != null && volClamp.level == 40, "vol clamped to 40");

    // Temps interrupt
    HeaderEvent temps = HeaderEvent.parse(new int[] {2, 11}, new String[] {"0", "68", "1", "72"});
    check(temps != null && temps.kind == HeaderEvent.TEMPS && temps.interrupt
        && "68".equals(temps.passenger) && "72".equals(temps.driver), "dual temps");

    // LO / HI temps
    HeaderEvent lohi = HeaderEvent.parse(new int[] {2, 11}, new String[] {"0", "LO", "1", "HI"});
    check(lohi != null && "LO".equals(lohi.passenger) && "HI".equals(lohi.driver), "LO/HI temps");
    check(Float.isNaN(HeaderEvent.degrees("LO")), "LO degrees NaN");
    check(HeaderEvent.degrees("21.5") == 21.5f, "celsius degrees");

    // Resting temps
    HeaderEvent rest = HeaderEvent.parse(new int[] {1, 0}, new String[] {"0", "70", "1", "71"});
    check(rest != null && rest.kind == HeaderEvent.TEMPS && !rest.interrupt, "resting temps");

    // Blank / invalid / null
    check(HeaderEvent.parse(new int[] {2, 11}, new String[] {"0", "", "1", "72"}) == null, "blank temp ignored");
    check(HeaderEvent.parse(null, null) == null, "null inputs");
    check(HeaderEvent.parse(new int[] {2}, new String[] {"12", "10"}) == null, "short func");
    check(HeaderEvent.parse(new int[] {2, 27}, new String[] {"12", "abc"}) == null, "non-numeric vol");

    System.out.println("HeaderEventTest: ALL PASSED");
  }
}
