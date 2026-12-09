package com.starpilot.aaroad;

// Lateral centring of the car on its road (Peter 2026-12-07: "make the car centered on the road ... the 3d car is
// centered right off the road when it's moving"). GPS puts the car a few metres off the road's centreline and Snap only
// clamps it to the road's drawn edge, so the car sat anywhere inside the road, often visibly to the right of the route.
// This finds the nearest segment of the route (or the roads) whose direction matches the heading, and returns the
// offset ACROSS that segment only (along-track position is left alone) plus the unit vector to the car's right.
//
// Pure Java (no Android types), tested by test/LateralTest.java. Positions metres east (e) and north (n) in the scene's
// frame; headings compass radians (0 north, east = +). Allocates nothing.
final class Lateral {
  private Lateral() {}

  // out[0], out[1]: offset (east, north) from (e, n) to the segment's centreline, perpendicular to the segment;
  // out[2], out[3]: unit vector to the right of travel (the segment's direction oriented to the heading); out[4]: the
  // distance to the line (m). Returns false when no segment within maxM has a direction within acos(minCos) of the
  // heading (a one-way line only in its digitised direction, else either way; one may be null: all two-way). hw (may be
  // null): a run with hw <= 0 is not drawn and is skipped.
  static boolean offset(float[][] lines, float[][] box, boolean[] one, float[] hw, double e, double n, double h, double maxM,
                        double minCos, float[] out) {
    if (lines == null) return false;
    double hx = Math.sin(h), hy = Math.cos(h), bestD2 = maxM * maxM;
    boolean any = false;
    for (int r = 0; r < lines.length; r++) {
      if (box != null) {
        float[] b = box[r];
        if (e < b[0] - maxM || e > b[2] + maxM || n < b[1] - maxM || n > b[3] + maxM) continue;
      }
      if (hw != null && r < hw.length && hw[r] <= 0) continue;
      boolean oneWay = one != null && r < one.length && one[r];
      float[] p = lines[r];
      for (int i = 0; i + 3 < p.length; i += 2) {
        double ax = p[i], ay = p[i + 1], dx = p[i + 2] - ax, dy = p[i + 3] - ay, len2 = dx * dx + dy * dy;
        if (len2 <= 0) continue;
        double len = Math.sqrt(len2), cosd = (dx * hx + dy * hy) / len;
        if (oneWay ? cosd < minCos : Math.abs(cosd) < minCos) continue;
        double t = ((e - ax) * dx + (n - ay) * dy) / len2;
        t = t < 0 ? 0 : t > 1 ? 1 : t;
        double fx = ax + t * dx, fy = ay + t * dy, ex = e - fx, ey = n - fy, d2 = ex * ex + ey * ey;
        if (d2 >= bestD2) continue;
        bestD2 = d2;
        any = true;
        // the segment's direction as the car travels it, its right-hand normal, and the offset across the segment only
        double ux = dx / len, uy = dy / len;
        if (cosd < 0) {
          ux = -ux;
          uy = -uy;
        }
        double rx = uy, ry = -ux;  // right of (ux, uy) in (east, north)
        double across = (fx - e) * rx + (fy - n) * ry;  // signed: + when the line lies to the car's right
        out[0] = (float) (rx * across);
        out[1] = (float) (ry * across);
        out[2] = (float) rx;
        out[3] = (float) ry;
        out[4] = (float) Math.sqrt(d2);
      }
    }
    return any;
  }

  // The side to drive on for the next maneuver's modifier: +1 right, -1 left, 0 none (straight, slight, empty).
  static int side(String modifier) {
    if (modifier == null) return 0;
    String m = modifier.toLowerCase(java.util.Locale.US);
    if (m.startsWith("slight") || m.length() == 0) return 0;
    if (m.equals("uturn")) return -1;  // US: the U-turn is made from the leftmost lane
    return m.endsWith("left") ? -1 : m.endsWith("right") ? 1 : 0;
  }

  // 0 at m >= far, 1 at m <= near, smooth between: how far into the lane shift a turn m metres ahead puts the car.
  static double ramp(double m, double near, double far) {
    if (m < 0 || m >= far) return 0;
    if (m <= near) return 1;
    double t = (far - m) / (far - near);
    return t * t * (3 - 2 * t);
  }
}
