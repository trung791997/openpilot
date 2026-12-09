package com.starpilot.aaroad;

// Lateral.offset / side / ramp: pure maths, run with: javac -d OUT src/.../Lateral.java test/LateralTest.java
public final class LateralTest {
  static int fails;

  static void check(boolean ok, String what) {
    if (!ok) { fails++; System.out.println("FAIL " + what); }
  }

  static boolean near(double a, double b) { return Math.abs(a - b) < 1e-3; }

  public static void main(String[] a) {
    float[] out = new float[5];
    // a road running north along e = 0; the car 3 m east (right of its direction of travel, heading north)
    float[][] road = {{0, -100, 0, 100}};
    check(Lateral.offset(road, null, null, null, 3, 0, 0, 12, 0.5, out), "found");
    check(near(out[0], -3) && near(out[1], 0), "offset west 3 m, got " + out[0] + "," + out[1]);
    check(near(out[2], 1) && near(out[3], 0) && near(out[4], 3), "right normal east, dist 3");
    // car 3 m west of the line, travelling north: the line lies to its right, offset +3
    Lateral.offset(road, null, null, null, -3, 0, 0, 12, 0.5, out);
    check(near(out[0], 3), "west of line, offset east 3");
    // along-track untouched: car at n = 50, the offset has no north part
    Lateral.offset(road, null, null, null, 3, 50, 0, 12, 0.5, out);
    check(near(out[1], 0), "no along-track move");
    // travelling south on a two-way line: the right normal flips to west
    Lateral.offset(road, null, null, null, 3, 0, Math.PI, 12, 0.5, out);
    check(near(out[2], -1) && near(out[0], -3), "southbound two-way: right is west, offset still toward the line");
    // a one-way line digitised north is not matched by a southbound car
    check(!Lateral.offset(road, null, new boolean[] {true}, null, 3, 0, Math.PI, 12, 0.5, out), "one-way, wrong way");
    // too far, or crossing road (heading east on a north-south road)
    check(!Lateral.offset(road, null, null, null, 30, 0, 0, 12, 0.5, out), "too far");
    check(!Lateral.offset(road, null, null, null, 3, 0, Math.PI / 2, 12, 0.5, out), "perpendicular heading");
    // hidden run (hw 0) is skipped; the nearer visible one wins
    float[][] two = {{0, -100, 0, 100}, {8, -100, 8, 100}};
    Lateral.offset(two, null, null, new float[] {0, 5}, 3, 0, 0, 12, 0.5, out);
    check(near(out[0], 5), "hidden run skipped");
    // a diagonal road NE: offset perpendicular to it, 45 degrees
    float[][] diag = {{-100, -100, 100, 100}};
    Lateral.offset(diag, null, null, null, 4, 0, Math.PI / 4, 12, 0.5, out);
    check(near(Math.hypot(out[0], out[1]), 4 / Math.sqrt(2)) && near(out[0] * out[2] + out[1] * out[3], 4 / Math.sqrt(2) * (out[0] > 0 ? 1 : -1)), "diagonal perpendicular");
    check(Lateral.side("right") == 1 && Lateral.side("left") == -1 && Lateral.side("slightLeft") == 0
        && Lateral.side("sharpRight") == 1 && Lateral.side("straight") == 0 && Lateral.side("uturn") == -1 && Lateral.side(null) == 0, "side");
    check(Lateral.ramp(100, 25, 80) == 0 && Lateral.ramp(10, 25, 80) == 1 && near(Lateral.ramp(52.5, 25, 80), 0.5) && Lateral.ramp(-1, 25, 80) == 0, "ramp");
    System.out.println(fails == 0 ? "LateralTest OK" : "LateralTest FAILED " + fails);
    if (fails != 0) System.exit(1);
  }
}
