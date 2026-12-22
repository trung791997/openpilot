package com.starpilot.aaroad;

// One change the factory shows in the top bar of the MY16ADA head unit, decoded from the
// com.mitsubishielectric.ada.header.UPDATE broadcast sent to SystemUI (no sender permission).
// Pure Java (no Android runtime dependency in parse) so desktop JVM tests run directly.
//
// Observed on MY16ADA (dataFunc, dataPartsString):
//   [2, 10] [13, level]                fan speed
//   [2, 11] [0, passenger, 1, driver]  temperatures as text ("70", "LO", "HI")
//   [2, 27] [12, volume, 32, null]     volume (0..40)
//   [1, 0]  [0, passenger, 1, driver]  resting temperatures (also sent after each change)
final class HeaderEvent {
  static final String ACTION = "com.mitsubishielectric.ada.header.UPDATE";
  static final String EXTRA_FUNCTION = "dataFunc";
  static final String EXTRA_PARTS = "dataPartsString";
  static final int VOLUME_MAX = 40;

  static final int FAN = 1;
  static final int TEMPS = 2;
  static final int VOLUME = 3;

  private static final int FUNCTION_SHOW = 1;
  private static final int FUNCTION_INTERRUPT = 2;
  private static final int LAYOUT_RESTING = 0;
  private static final int LAYOUT_FAN = 10;
  private static final int LAYOUT_TEMPS = 11;
  private static final int LAYOUT_VOLUME = 27;

  final int kind;
  final boolean interrupt;
  final String passenger;
  final String driver;
  final int level;

  private HeaderEvent(int kind, boolean interrupt, String passenger, String driver, int level) {
    this.kind = kind;
    this.interrupt = interrupt;
    this.passenger = passenger;
    this.driver = driver;
    this.level = level;
  }

  static HeaderEvent parse(int[] function, String[] parts) {
    if (function == null || function.length < 2 || parts == null) return null;
    int how = function[0];
    int layout = function[1];
    if (how == FUNCTION_INTERRUPT) {
      if (layout == LAYOUT_FAN && is(parts, 0, "13")) {
        int level = number(parts, 1);
        return (level < 0 || level > 20) ? null : new HeaderEvent(FAN, true, null, null, level);
      }
      if (layout == LAYOUT_VOLUME && is(parts, 0, "12")) {
        int level = number(parts, 1);
        if (level < 0 || level > 60) return null;
        return new HeaderEvent(VOLUME, true, null, null, Math.min(VOLUME_MAX, level));
      }
      if (layout == LAYOUT_TEMPS) return temperatures(parts, true);
    } else if (how == FUNCTION_SHOW && layout == LAYOUT_RESTING) {
      return temperatures(parts, false);
    }
    return null;
  }

  private static HeaderEvent temperatures(String[] parts, boolean interrupt) {
    String passenger = "";
    String driver = "";
    for (int i = 0; i + 1 < parts.length; i += 2) {
      String val = parts[i + 1] == null ? "" : parts[i + 1].trim();
      if (val.length() == 0) continue;
      if ("0".equals(parts[i])) passenger = val;
      else if ("1".equals(parts[i])) driver = val;
    }
    if (passenger.length() == 0 && driver.length() == 0) return null;
    if (driver.length() == 0) driver = passenger;
    if (passenger.length() == 0) passenger = driver;
    return new HeaderEvent(TEMPS, interrupt, passenger, driver, 0);
  }

  private static boolean is(String[] parts, int at, String value) {
    return parts.length > at && value.equals(parts[at]);
  }

  private static int number(String[] parts, int at) {
    if (parts.length <= at || parts[at] == null) return -1;
    String text = parts[at].trim();
    if (text.length() == 0 || text.length() > 3) return -1;
    int value = 0;
    for (int i = 0; i < text.length(); i++) {
      int digit = text.charAt(i) - '0';
      if (digit < 0 || digit > 9) return -1;
      value = value * 10 + digit;
    }
    return value;
  }

  static float degrees(String text) {
    if (text == null) return Float.NaN;
    try {
      return Float.parseFloat(text.trim());
    } catch (NumberFormatException ignored) {
      return Float.NaN;
    }
  }
}
