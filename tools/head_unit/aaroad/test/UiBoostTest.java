package com.starpilot.aaroad;

public class UiBoostTest {
  private static void checkEq(long got, long want, String label) {
    if (got != want) {
      throw new AssertionError(label + ": got=" + got + " want=" + want);
    }
  }

  public static void main(String[] args) {
    // snapDuration: <= 90 unchanged; > 90 scaled to 40%, clamped to [90, 220]
    checkEq(UiBoost.snapDuration(-1), -1, "snap neg");
    checkEq(UiBoost.snapDuration(0), 0, "snap 0");
    checkEq(UiBoost.snapDuration(50), 50, "snap 50");
    checkEq(UiBoost.snapDuration(80), 80, "snap 80");
    checkEq(UiBoost.snapDuration(90), 90, "snap 90");
    checkEq(UiBoost.snapDuration(200), 90, "snap 200");
    checkEq(UiBoost.snapDuration(550), 220, "snap 550");
    checkEq(UiBoost.snapDuration(750), 220, "snap 750");
    checkEq(UiBoost.snapDuration(1000), 220, "snap 1000");

    // animDuration: <= 80 unchanged; > 80 scaled to 40%, clamped to [80, orig]
    checkEq(UiBoost.animDuration(-1L), -1L, "anim neg");
    checkEq(UiBoost.animDuration(0L), 0L, "anim 0");
    checkEq(UiBoost.animDuration(50L), 50L, "anim 50");
    checkEq(UiBoost.animDuration(80L), 80L, "anim 80");
    checkEq(UiBoost.animDuration(90L), 80L, "anim 90");
    checkEq(UiBoost.animDuration(200L), 80L, "anim 200");
    checkEq(UiBoost.animDuration(550L), 220L, "anim 550");
    checkEq(UiBoost.animDuration(750L), 300L, "anim 750");
    checkEq(UiBoost.animDuration(1000L), 400L, "anim 1000");

    System.out.println("UiBoostTest: ALL PASSED");
  }
}
