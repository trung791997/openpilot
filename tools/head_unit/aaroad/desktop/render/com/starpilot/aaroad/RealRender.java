package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.ViewGroup;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;
import org.json.JSONArray;
import org.json.JSONObject;

// Desktop render of the dash map on REAL tiles (desktop/fetch_real_tiles.py output), software path, the app's own MapView.onDraw.
//
//   RealRender <tiles dir (x_y.bin + index.json)> <module.zip> <out dir> [name filter] [crossings per point, default 2]
//
// For each point of index.json: the point's tiles go through Feed's own 'm' datagram handler (as the UDP pump does), the tiles'
// bridge lines are intersected with the lines below them (the same test CloseUp.overpasses uses: a lower line crossing at
// 20 degrees or more), and for the nearest crossings the car is driven along the road UNDER the deck and along the DECK, at
// cruise zoom and at close-up zoom, writing three frames each (before / at / after the crossing).
//
// How the close-up range is reached: no route, so the view's zoom is FreeView.range(speed) = clamp(speed * 12 s, 120, 300) m
// (MapView.zoomTarget); the close-up gate is CloseUp.ROAD_SHOW 220 m (fully on by ROAD_HIDE 260 m's complement). Cruise drives at
// 25 m/s (range 300 m, flat map); close drives at 8 m/s (range 120 m, close-up decks on). Both are plain 'p' speeds.
//
// In the app's package for the package-private classes; nothing under src/ changes. Not the Tegra GPU (MapView.GPU off).
public final class RealRender {
  static final int W = 584, H = 215;
  static final long STEP_MS = 100;
  static final double CRUISE_MPS = 25.0, CLOSE_MPS = 8.0;
  static final int SETTLE_STEPS = 70;                       // 7 s of driving before the first frame, for zoom, tilt and scene
  static final double[] OFFSETS = {-70, 0, 40};             // m along the road from the crossing
  static final String[] OFFSET_NAMES = {"before", "at", "after"};
  // RR_ROUTE=1: send a route (the yellow carpet) along the whole driven road; RR_ENDS=1: also drive to each deck end (see main)
  static final boolean ROUTE = "1".equals(System.getenv("RR_ROUTE")), ENDS = "1".equals(System.getenv("RR_ENDS"));
  static final double[] END_OFFSETS_S = {-55, -35, -20, 10}, END_OFFSETS_E = {-30, -8, 8, 25};
  static final String[] END_NAMES_S = {"m55", "m35", "m20", "p10"}, END_NAMES_E = {"m30", "m8", "p8", "p25"};
  static final double MIN_ANGLE_DEG = 20, CROSS_APART_M = 120, BEFORE_M = 600, AFTER_M = 250;

  static final class Line {
    int tileX, tileY, cls, idx, layer;
    boolean bridge, oneway;
    double[] x, y, cum;   // world metres (east, south), arc length
  }

  static final class Cross {
    Line deck, ground;
    double px, py, sDeck, sGround, angle, dist;
  }

  public static void main(String[] a) throws Exception {
    // RR_CENTRE=before|after: the car-centring scenarios (see centre()); the switch is read by MapView at class load
    String centreMode = System.getenv("RR_CENTRE");
    if (centreMode != null) System.setProperty("aaroad.centre", centreMode.equals("before") ? "0" : "1");
    File dir = new File(a[0]), outDir = new File(a[2]);
    String filter = a.length > 3 ? a[3] : "";
    int perPoint = a.length > 4 ? Integer.parseInt(a[4]) : 2;
    ModPath.modulePath = a[1];
    MapView.GPU = false;
    outDir.mkdirs();

    JSONArray index = new JSONObject("{\"p\":" + new String(Files.readAllBytes(new File(dir, "index.json").toPath()), "UTF-8") + "}").getJSONArray("p");
    Method handle = Feed.class.getDeclaredMethod("handle", JSONObject.class);
    handle.setAccessible(true);
    int frames = 0;
    if (centreMode != null) {
      String want = System.getenv("RR_POINT") != null ? System.getenv("RR_POINT") : "Mockingbird";
      for (int p = 0; p < index.length(); p++) {
        JSONObject pt = index.optJSONObject(p);
        if (!pt.getString("name").contains(want)) continue;
        Feed.tiles.clear();
        Feed.tilesVersion++;
        JSONArray keys = pt.getJSONArray("tiles");
        for (int k = 0; k < keys.length(); k++) {
          String key = String.valueOf(keys.opt(k));
          File f = new File(dir, key.replace('/', '_') + ".bin");
          if (!f.isFile()) continue;
          byte[] raw = Files.readAllBytes(f.toPath());
          int parts = Math.max(1, (raw.length + 999) / 1000);
          for (int i = 0; i < parts; i++) {
            byte[] c = Arrays.copyOfRange(raw, i * 1000, Math.min(raw.length, (i + 1) * 1000));
            send(handle, new JSONObject().put("v", 1).put("t", "m").put("k", key).put("i", i).put("n", parts)
                .put("b", Base64.getEncoder().encodeToString(c)));
          }
        }
        System.err.println("centre mode " + centreMode + " at " + pt.getString("name"));
        frames += centre(handle, pt.getDouble("lat"), pt.getDouble("lon"), outDir);
        break;
      }
      System.err.println("RealRender centre: " + frames + " frames written to " + outDir);
      System.exit(0);
    }
    for (int p = 0; p < index.length(); p++) {
      JSONObject pt = index.optJSONObject(p);
      String name = pt.getString("name");
      if (!filter.isEmpty() && !name.toLowerCase().contains(filter.toLowerCase())) continue;
      double lat = pt.getDouble("lat"), lon = pt.getDouble("lon");
      Feed.tiles.clear();
      Feed.tilesVersion++;
      JSONArray keys = pt.getJSONArray("tiles");
      int loaded = 0;
      for (int k = 0; k < keys.length(); k++) {
        String key = String.valueOf(keys.opt(k));
        File f = new File(dir, key.replace('/', '_') + ".bin");
        if (!f.isFile()) { System.err.println("  missing tile " + key); continue; }
        byte[] raw = Files.readAllBytes(f.toPath());
        int parts = Math.max(1, (raw.length + 999) / 1000);   // hu_feed.TILE_CHUNK = 1000
        for (int i = 0; i < parts; i++) {
          byte[] c = Arrays.copyOfRange(raw, i * 1000, Math.min(raw.length, (i + 1) * 1000));
          send(handle, new JSONObject().put("v", 1).put("t", "m").put("k", key).put("i", i).put("n", parts)
              .put("b", Base64.getEncoder().encodeToString(c)));
        }
        loaded++;
      }
      System.err.println(name + ": " + loaded + "/" + keys.length() + " tiles loaded, " + Feed.tiles.size() + " decoded");
      List<Cross> crosses = findCrossings(lat, lon, perPoint);
      System.err.println("  " + crosses.size() + " overpass crossing(s) found");
      String slug = name.replaceAll("[^A-Za-z0-9]+", "_").replaceAll("^_|_$", "");
      for (int c = 0; c < crosses.size(); c++) {
        Cross x = crosses.get(c);
        System.err.println(String.format("  crossing %d: %.0f m from the point, %.0f deg, deck layer %d class %d over layer %d class %d",
            c, x.dist, x.angle, x.deck.layer, x.deck.cls, x.ground.layer, x.ground.cls));
        for (int onDeck = 0; onDeck < 2; onDeck++) {
          for (int close = 0; close < 2; close++) {
            Line road = chain(onDeck == 1 ? x.deck : x.ground);   // the bridge or street plus the lines that continue it
            double sCross = project(road, x.px, x.py);
            String base = slug + "_x" + c + "_" + (onDeck == 1 ? "deck" : "under") + "_" + (close == 1 ? "close" : "cruise");
            frames += drive(handle, road, sCross, close == 1 ? CLOSE_MPS : CRUISE_MPS, new File(outDir, base), lat, OFFSETS, OFFSET_NAMES);
            if (ENDS && onDeck == 1) {   // RR_ENDS=1: also the frames at the deck's own two ends, car 55 m before to 25 m past each
              double s0 = project(road, x.deck.x[0], x.deck.y[0]), s1 = project(road, x.deck.x[x.deck.x.length - 1], x.deck.y[x.deck.y.length - 1]);
              frames += drive(handle, road, s0, close == 1 ? CLOSE_MPS : CRUISE_MPS, new File(outDir, base + "_bstart"), lat, END_OFFSETS_S, END_NAMES_S);
              frames += drive(handle, road, s1, close == 1 ? CLOSE_MPS : CRUISE_MPS, new File(outDir, base + "_bend"), lat, END_OFFSETS_E, END_NAMES_E);
            }
          }
        }
      }
    }
    System.err.println("RealRender: " + frames + " frames written to " + outDir);
    System.exit(0);
  }

  // ---- crossings

  static List<Line> lines(double mpt) {
    List<Line> out = new ArrayList<Line>();
    for (Feed.Tile t : Feed.tiles.values()) {
      for (int c = 0; c < 5; c++) {
        if (t.pts[c] == null || t.starts[c] == null) continue;
        for (int l = 0; l + 1 < t.starts[c].length; l++) {
          int s0 = t.starts[c][l], s1 = t.starts[c][l + 1], n = s1 - s0;
          if (n < 2) continue;
          Line ln = new Line();
          ln.tileX = t.x; ln.tileY = t.y; ln.cls = c; ln.idx = l;
          ln.bridge = t.bridge[c] != null && t.bridge[c][l];
          ln.oneway = t.oneway[c] != null && l < t.oneway[c].length && t.oneway[c][l];
          ln.layer = t.layer[c] != null ? t.layer[c][l] : 0;
          ln.x = new double[n]; ln.y = new double[n]; ln.cum = new double[n];
          for (int i = 0; i < n; i++) {
            ln.x[i] = (t.x + t.pts[c][2 * (s0 + i)] / 4096.0) * mpt;
            ln.y[i] = (t.y + t.pts[c][2 * (s0 + i) + 1] / 4096.0) * mpt;
            if (i > 0) ln.cum[i] = ln.cum[i - 1] + Math.hypot(ln.x[i] - ln.x[i - 1], ln.y[i] - ln.y[i - 1]);
          }
          out.add(ln);
        }
      }
    }
    return out;
  }

  static List<Cross> findCrossings(double lat, double lon, int max) {
    double mpt = Feed.metersPerTile(lat);
    double[] w = Feed.world(lat, lon);
    double cx = w[0] * mpt, cy = w[1] * mpt;
    List<Line> all = lines(mpt);
    allLines = all;
    List<Cross> found = new ArrayList<Cross>();
    for (Line d : all) {
      if (!d.bridge) continue;
      for (Line g : all) {
        if (g == d || (g.bridge && g.layer >= d.layer)) continue;   // the deck must be above the line it crosses
        for (int i = 0; i + 1 < d.x.length; i++) {
          for (int j = 0; j + 1 < g.x.length; j++) {
            double r = d.x[i + 1] - d.x[i], s = d.y[i + 1] - d.y[i], u = g.x[j + 1] - g.x[j], v = g.y[j + 1] - g.y[j];
            double den = r * v - s * u;
            if (Math.abs(den) < 1e-9) continue;
            double qx = g.x[j] - d.x[i], qy = g.y[j] - d.y[i];
            double ta = (qx * v - qy * u) / den, tb = (qx * s - qy * r) / den;
            if (ta < 0 || ta > 1 || tb < 0 || tb > 1) continue;
            double ang = Math.toDegrees(Math.acos(Math.min(1, Math.abs(r * u + s * v) / (Math.hypot(r, s) * Math.hypot(u, v)))));
            if (ang < MIN_ANGLE_DEG) continue;
            Cross x = new Cross();
            x.deck = d; x.ground = g; x.angle = ang;
            x.px = d.x[i] + r * ta; x.py = d.y[i] + s * ta;
            x.sDeck = d.cum[i] + Math.hypot(r, s) * ta;
            x.sGround = g.cum[j] + Math.hypot(u, v) * tb;
            x.dist = Math.hypot(x.px - cx, x.py - cy);
            found.add(x);
          }
        }
      }
    }
    found.sort((p, q) -> Double.compare(p.dist, q.dist));
    List<Cross> out = new ArrayList<Cross>();
    for (Cross x : found) {
      boolean near = false;
      for (Cross o : out) if (Math.hypot(o.px - x.px, o.py - x.py) < CROSS_APART_M) near = true;
      if (!near) out.add(x);
      if (out.size() >= max) break;
    }
    return out;
  }

  // ---- driving

  static List<Line> allLines = new ArrayList<Line>();
  static final double JOIN_M = 4, JOIN_DEG = 35, CHAIN_M = 900;

  // base extended at both ends with the lines that continue it (an end within JOIN_M, direction within JOIN_DEG), up to
  // CHAIN_M each way: a bridge line is only the deck, the drive needs road before and after it too.
  static Line chain(Line base) {
    List<double[]> pts = new ArrayList<double[]>();
    for (int i = 0; i < base.x.length; i++) pts.add(new double[] {base.x[i], base.y[i]});
    List<Line> used = new ArrayList<Line>();
    used.add(base);
    for (int dir = 0; dir < 2; dir++) {   // 0: extend the tail, 1: extend the head
      double added = 0;
      while (added < CHAIN_M) {
        int n = pts.size();
        double[] e = dir == 0 ? pts.get(n - 1) : pts.get(0), p = dir == 0 ? pts.get(n - 2) : pts.get(1);
        double dx = e[0] - p[0], dy = e[1] - p[1];
        Line best = null;
        boolean bestFromStart = false;
        double bestAng = JOIN_DEG;
        for (Line l : allLines) {
          if (used.contains(l)) continue;
          for (int side = 0; side < 2; side++) {
            int a = side == 0 ? 0 : l.x.length - 1, b = side == 0 ? 1 : l.x.length - 2;
            if (Math.hypot(l.x[a] - e[0], l.y[a] - e[1]) > JOIN_M) continue;
            double ux = l.x[b] - l.x[a], uy = l.y[b] - l.y[a];
            double ang = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, (dx * ux + dy * uy) / (Math.hypot(dx, dy) * Math.hypot(ux, uy) + 1e-9)))));
            if (ang < bestAng) { bestAng = ang; best = l; bestFromStart = side == 0; }
          }
        }
        if (best == null) break;
        used.add(best);
        added += best.cum[best.cum.length - 1];
        int m = best.x.length;
        for (int k = 1; k < m; k++) {
          int i = bestFromStart ? k : m - 1 - k;
          double[] q = {best.x[i], best.y[i]};
          if (dir == 0) pts.add(q); else pts.add(0, q);
        }
      }
    }
    Line out = new Line();
    out.x = new double[pts.size()]; out.y = new double[pts.size()]; out.cum = new double[pts.size()];
    for (int i = 0; i < pts.size(); i++) {
      out.x[i] = pts.get(i)[0]; out.y[i] = pts.get(i)[1];
      if (i > 0) out.cum[i] = out.cum[i - 1] + Math.hypot(out.x[i] - out.x[i - 1], out.y[i] - out.y[i - 1]);
    }
    return out;
  }

  // arc length of the point on r nearest to (px, py)
  static double project(Line r, double px, double py) {
    double best = Double.MAX_VALUE, bs = 0;
    for (int i = 0; i + 1 < r.x.length; i++) {
      double sx = r.x[i + 1] - r.x[i], sy = r.y[i + 1] - r.y[i], l2 = sx * sx + sy * sy;
      double t = l2 <= 0 ? 0 : Math.max(0, Math.min(1, ((px - r.x[i]) * sx + (py - r.y[i]) * sy) / l2));
      double d = Math.hypot(r.x[i] + sx * t - px, r.y[i] + sy * t - py);
      if (d < best) { best = d; bs = r.cum[i] + Math.sqrt(l2) * t; }
    }
    return bs;
  }

  // Drives road (a line, forward) past sCross at mps with no route (a free drive); writes <base>_<before|at|after>.png.
  static int drive(Method handle, Line road, double sCross, double mps, File base, double refLat, double[] OFFSETS, String[] OFFSET_NAMES) throws Exception {
    double[] pos = new double[3];
    double step = mps * STEP_MS / 1000.0;
    double s = Math.max(0, sCross + OFFSETS[0] - SETTLE_STEPS * step);
    double end = Math.min(road.cum[road.cum.length - 1], sCross + AFTER_M);
    if (end < sCross + OFFSETS[OFFSETS.length - 1]) { System.err.println("    " + base.getName() + ": line ends too soon after the crossing, skipped"); return 0; }
    Context ctx = new Context(Files.createTempDirectory("aaroad-real").toFile());
    MapView view = new MapView(ctx, new ViewGroup(ctx), "com.example.meter");
    view.shimSize(W, H);
    Field tickF = MapView.class.getDeclaredField("tick");
    tickF.setAccessible(true);
    Runnable tick = (Runnable) tickF.get(view);
    Field sceneF = MapView.class.getDeclaredField("scene");
    sceneF.setAccessible(true);
    Bitmap frame = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(frame);
    double mpt = Feed.metersPerTile(refLat);
    int next = 0, wrote = 0, waited = 0;
    send(handle, new JSONObject().put("v", 1).put("t", "s").put("mode", "exp").put("metric", false).put("limit", 17.9));
    if (ROUTE) {   // a route along the driven road from the start to the end, so the carpet draws
      JSONArray rp = new JSONArray();
      double[] q = new double[3];
      for (double ss = Math.max(0, s); ss <= end; ss += 8) {
        at(road, ss, mpt, q);
        rp.put(new JSONArray().put(q[0]).put(q[1]));
      }
      send(handle, new JSONObject().put("v", 1).put("t", "r").put("id", 77L).put("i", 0).put("n", 1).put("pts", rp));
    }
    while (next < OFFSETS.length && s <= end) {
      SystemClock.advance(STEP_MS);
      at(road, s, mpt, pos);
      send(handle, new JSONObject().put("v", 1).put("t", "p").put("lat", pos[0]).put("lon", pos[1]).put("hdg", pos[2]).put("spd", mps).put("age", 0.0));
      tick.run();
      if (sceneF.get(view) == null) {   // the scene builds on its own thread; let it, without driving on
        if (++waited > 600) throw new IllegalStateException("scene never built");
        Thread.sleep(50);
        continue;
      }
      frame.eraseColor(0xff000000);
      canvas.save();
      view.onDraw(canvas);
      canvas.restore();
      if (s >= sCross + OFFSETS[next] - step / 2) {
        File png = new File(base.getPath() + "_" + OFFSET_NAMES[next] + ".png");
        ImageIO.write(frame.img, "png", png);
        wrote++;
        next++;
      }
      s += step;
    }
    return wrote;
  }

  // lat, lon, compass heading at arc length s along the line (world metres east/south)
  static void at(Line r, double s, double mpt, double[] out) {
    int n = r.cum.length, i = 0;
    while (i < n - 2 && r.cum[i + 1] < s) i++;
    double seg = r.cum[i + 1] - r.cum[i], t = seg <= 0 ? 0 : Math.max(0, Math.min(1, (s - r.cum[i]) / seg));
    double wx = (r.x[i] + (r.x[i + 1] - r.x[i]) * t) / mpt, wy = (r.y[i] + (r.y[i + 1] - r.y[i]) * t) / mpt;
    double nT = 1 << 14;
    out[1] = wx / nT * 360 - 180;
    out[0] = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * wy / nT))));
    out[2] = (Math.toDegrees(Math.atan2(r.x[i + 1] - r.x[i], -(r.y[i + 1] - r.y[i]))) + 360) % 360;
  }

  static void send(Method handle, JSONObject m) throws Exception {
    handle.invoke(null, new JSONObject(m.toString()));   // through the text, as the pump parses a datagram
  }

  // ---- car centring scenarios (RR_CENTRE): a pose deliberately OFF_M right of the road centreline (GPS-like error)

  static final double OFF_M = System.getenv("RR_OFF") != null ? Double.parseDouble(System.getenv("RR_OFF")) : 3.0;

  static double heading(Line r, double s) {
    int i = 0, n = r.cum.length;
    while (i < n - 2 && r.cum[i + 1] < s) i++;
    return Math.atan2(r.x[i + 1] - r.x[i], -(r.y[i + 1] - r.y[i]));
  }

  // total absolute heading change (deg) of r between arc lengths s0 and s1
  static double turned(Line r, double s0, double s1) {
    double tot = 0, prev = Double.NaN;
    for (double s = s0; s <= s1; s += 10) {
      double h = heading(r, s);
      if (!Double.isNaN(prev)) tot += Math.abs(Math.toDegrees(Math.IEEEremainder(h - prev, 2 * Math.PI)));
      prev = h;
    }
    return tot;
  }

  static Line build(List<double[]> pts) {
    Line out = new Line();
    out.x = new double[pts.size()]; out.y = new double[pts.size()]; out.cum = new double[pts.size()];
    for (int i = 0; i < pts.size(); i++) {
      out.x[i] = pts.get(i)[0]; out.y[i] = pts.get(i)[1];
      if (i > 0) out.cum[i] = out.cum[i - 1] + Math.hypot(out.x[i] - out.x[i - 1], out.y[i] - out.y[i - 1]);
    }
    return out;
  }

  static double len(Line l) { return l.cum[l.cum.length - 1]; }

  // lat, lon, heading at s along r with the point moved off m to the right of the direction of travel
  static void atOff(Line r, double s, double mpt, double off, double[] out) {
    int n = r.cum.length, i = 0;
    while (i < n - 2 && r.cum[i + 1] < s) i++;
    double dx = r.x[i + 1] - r.x[i], dy = r.y[i + 1] - r.y[i], l = Math.hypot(dx, dy);
    double seg = r.cum[i + 1] - r.cum[i], t = seg <= 0 ? 0 : Math.max(0, Math.min(1, (s - r.cum[i]) / seg));
    double wx = (r.x[i] + dx * t - dy / l * off) / mpt, wy = (r.y[i] + dy * t + dx / l * off) / mpt;  // right of (dx, dy south-down) is (-dy, dx)
    double nT = 1 << 14;
    out[1] = wx / nT * 360 - 180;
    out[0] = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * wy / nT))));
    out[2] = (Math.toDegrees(Math.atan2(dx, -dy)) + 360) % 360;
  }

  // A turn: along a street to a vertex, then onto a side street at 60..120 degrees; side +1 right, -1 left. null if none.
  static Line findTurn(int side, double[] turnAt) {
    List<Line> st = new ArrayList<Line>();
    for (Line l : allLines) if (!l.bridge && l.cls >= 1 && l.cls <= 3 && len(l) >= 40) st.add(l);
    Line best = null;
    double bestLen = 0;
    for (Line a : st) {
      if (len(a) < 150) continue;
      for (int i = 3; i < a.x.length - 1; i++) {
        if (a.cum[i] < 150) continue;
        double ix = a.x[i] - a.x[i - 1], iy = a.y[i] - a.y[i - 1];
        for (Line b : st) {
          if (b == a) continue;
          for (int j = 0; j < b.x.length; j++) {
            if (Math.hypot(b.x[j] - a.x[i], b.y[j] - a.y[i]) > 3) continue;
            for (int dir = 0; dir < 2; dir++) {
              int e = dir == 0 ? b.x.length - 1 : 0;
              if (Math.abs(e - j) < 1) continue;
              int nx = dir == 0 ? j + 1 : j - 1;
              double ox = b.x[nx] - b.x[j], oy = b.y[nx] - b.y[j];
              double ang = Math.toDegrees(Math.atan2(ix * oy - iy * ox, ix * ox + iy * oy));  // + = clockwise on the (x east, y south) map = right
              if (Math.abs(ang) < 65 || Math.abs(ang) > 115 || (ang > 0 ? 1 : -1) != side) continue;
              double outLen = dir == 0 ? b.cum[b.x.length - 1] - b.cum[j] : b.cum[j];
              if (outLen < 100) continue;
              if (outLen + a.cum[i] <= bestLen) continue;
              List<double[]> pts = new ArrayList<double[]>();
              for (int q = 0; q <= i; q++) pts.add(new double[] {a.x[q], a.y[q]});
              if (dir == 0) for (int q = j + 1; q < b.x.length; q++) pts.add(new double[] {b.x[q], b.y[q]});
              else for (int q = j - 1; q >= 0; q--) pts.add(new double[] {b.x[q], b.y[q]});
              best = build(pts);
              turnAt[0] = a.cum[i];
              bestLen = outLen + a.cum[i];
            }
          }
        }
      }
    }
    return best;
  }

  static int centre(Method handle, double refLat, double refLon, File out) throws Exception {
    double mpt = Feed.metersPerTile(refLat);
    allLines = lines(mpt);
    int frames = 0;
    // candidates: longest chained street lines
    List<Line> base = new ArrayList<Line>();
    for (Line l : allLines) if (!l.bridge && len(l) >= 60) base.add(l);
    base.sort((p, q) -> Double.compare(len(q), len(p)));
    Line straight = null, curve = null, divided = null;
    double curveScore = 0, divLen = 0, strLen = 0;
    for (int i = 0; i < Math.min(60, base.size()); i++) {
      Line l = base.get(i);
      Line c = chain(l);
      double L = len(c);
      double maxTurn = 0, bestWin = 0;
      double sharp = 0;  // the sharpest 20 m: a real curve is smooth, a junction corner is not
      for (double s = 0; s + 150 < L; s += 25) {
        double t = turned(c, s, s + 150);
        if (t >= 20 && t <= 70) for (double q = s; q + 20 < s + 150; q += 10) sharp = Math.max(sharp, turned(c, q, q + 20));
        if (t >= 20 && t <= 70) bestWin = Math.max(bestWin, t);
      }
      if (sharp > 14) bestWin = 0;
      maxTurn = turned(c, 0, L);
      if (l.oneway && l.cls <= 1 && L > divLen) { divided = c; divLen = L; }
      if (l.cls >= 1 && l.cls <= 3 && !l.oneway && maxTurn < 6 && L > strLen) { straight = c; strLen = L; }
      if (l.cls >= 1 && l.cls <= 3 && bestWin >= 20 && bestWin <= 70 && L > 350 && bestWin > curveScore) { curve = c; curveScore = bestWin; }
    }
    System.err.println("  straight " + (straight == null ? "none" : (int) len(straight) + " m") + ", curve " + (curve == null ? "none" : (int) len(curve) + " m, " + (int) curveScore + " deg/150m")
        + ", divided " + (divided == null ? "none" : (int) len(divided) + " m"));
    // each: name, road, speed, route?, capture arc positions
    if (straight != null) {
      double L = len(straight);
      for (double v : new double[] {5, 15, 30}) {
        double cap = Math.min(L - 40, 30 + v * 12);
        frames += driveCentre(handle, straight, mpt, v, false, null, 0, new double[] {cap}, new String[] {"s"}, new File(out, "straight_v" + (int) v));
      }
      frames += driveCentre(handle, straight, mpt, 15, true, null, 0, new double[] {Math.min(L - 40, 200)}, new String[] {"s"}, new File(out, "straight_route_v15"));
    }
    if (curve != null) {
      double L = len(curve), mid = 0, bw = 0;
      for (double s = 0; s + 150 < L; s += 25) { double t = turned(curve, s, s + 150); if (t > bw) { bw = t; mid = s + 75; } }
      for (double v : new double[] {5, 15, 30}) {
        frames += driveCentre(handle, curve, mpt, v, false, null, 0, new double[] {mid - 20, mid + 20}, new String[] {"a", "b"}, new File(out, "curve_v" + (int) v));
      }
      frames += driveCentre(handle, curve, mpt, 15, true, null, 0, new double[] {mid - 20, mid + 20}, new String[] {"a", "b"}, new File(out, "curve_route_v15"));
    }
    if (divided != null) {
      double L = len(divided);
      frames += driveCentre(handle, divided, mpt, 30, false, null, 0, new double[] {Math.min(L - 40, 300)}, new String[] {"s"}, new File(out, "divided_v30"));
      frames += driveCentre(handle, divided, mpt, 15, true, null, 0, new double[] {Math.min(L - 40, 250)}, new String[] {"s"}, new File(out, "divided_route_v15"));
    }
    for (int side = 1; side >= -1; side -= 2) {
      double[] ta = new double[1];
      Line t = findTurn(side, ta);
      String nm = side > 0 ? "turnR" : "turnL";
      if (t == null) { System.err.println("  no " + nm + " found"); continue; }
      System.err.println("  " + nm + ": road " + (int) len(t) + " m, turn at " + (int) ta[0] + " m");
      frames += driveCentre(handle, t, mpt, 8, true, side > 0 ? "right" : "left", ta[0],
          new double[] {ta[0] - 120, ta[0] - 70, ta[0] - 40, ta[0] - 15, ta[0] + 20}, new String[] {"m120", "m70", "m40", "m15", "p20"}, new File(out, nm));
    }
    return frames;
  }

  // Drives road at mps with the pose OFF_M right of the centreline, optionally with a route (and, with turn "left" /
  // "right", the nav step for the turn at arc length turnAt), writing <base>_<name>.png at each arc position in caps.
  static int driveCentre(Method handle, Line road, double mpt, double mps, boolean route, String turn, double turnAt,
                         double[] caps, String[] names, File base) throws Exception {
    double[] pos = new double[3];
    double step = mps * STEP_MS / 1000.0;
    double s = Math.max(0, caps[0] - SETTLE_STEPS * step);
    double end = Math.min(len(road) - 1, caps[caps.length - 1] + 1);
    if (caps[0] < 0 || end < caps[caps.length - 1]) { System.err.println("    " + base.getName() + ": road too short, skipped"); return 0; }
    Context ctx = new Context(Files.createTempDirectory("aaroad-centre").toFile());
    MapView view = new MapView(ctx, new ViewGroup(ctx), "com.example.meter");
    view.shimSize(W, H);
    Field tickF = MapView.class.getDeclaredField("tick");
    tickF.setAccessible(true);
    Runnable tick = (Runnable) tickF.get(view);
    Field sceneF = MapView.class.getDeclaredField("scene");
    sceneF.setAccessible(true);
    Bitmap frame = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(frame);
    long id = 100 + (long) (Math.random() * 1e6);
    if (route) {
      JSONArray rp = new JSONArray();
      double[] q = new double[3];
      for (double ss = Math.max(0, s - 20); ss <= len(road); ss += 6) {
        at(road, ss, mpt, q);
        rp.put(new JSONArray().put(q[0]).put(q[1]));
      }
      send(handle, new JSONObject().put("v", 1).put("t", "r").put("id", id).put("i", 0).put("n", 1).put("pts", rp));
    }
    int next = 0, wrote = 0, waited = 0;
    while (next < caps.length && s <= end) {
      SystemClock.advance(STEP_MS);
      JSONObject st = new JSONObject().put("v", 1).put("t", "s").put("mode", "exp").put("metric", false).put("limit", 17.9);
      if (route) {
        JSONObject nav = new JSONObject().put("type", turn != null ? "turn" : "continue").put("modifier", turn != null ? turn : "straight")
            .put("text", turn != null ? "Turn " + turn : "Continue").put("road", "Test St")
            .put("distance", turn != null ? Math.max(0, turnAt - s) : 5000).put("duration", 600).put("remaining", 5000);
        st.put("nav", nav);
      }
      send(handle, st);
      atOff(road, s, mpt, OFF_M, pos);
      send(handle, new JSONObject().put("v", 1).put("t", "p").put("lat", pos[0]).put("lon", pos[1]).put("hdg", pos[2]).put("spd", mps).put("age", 0.0));
      tick.run();
      if (sceneF.get(view) == null) {
        if (++waited > 600) throw new IllegalStateException("scene never built");
        Thread.sleep(50);
        continue;
      }
      frame.eraseColor(0xff000000);
      canvas.save();
      view.onDraw(canvas);
      canvas.restore();
      if (s >= caps[next] - step / 2) {
        ImageIO.write(frame.img, "png", new File(base.getPath() + "_" + names[next] + ".png"));
        System.err.println(String.format("    %s_%s: car %+.2f m from the centreline (+ = right of travel); raw pose %+.1f m", base.getName(), names[next],
            carOffset(view, road, mpt, s), OFF_M));
        wrote++;
        next++;
      }
      s += step;
    }
    return wrote;
  }

  // Where MapView drew the car (its Frame.ce/cn, the camera and car point) relative to road's centreline, metres, + = right of travel.
  static double carOffset(MapView view, Line road, double mptRef, double sAt) throws Exception {
    Field lf = MapView.class.getDeclaredField("latest");
    lf.setAccessible(true);
    Object fr = lf.get(view);
    Class<?> fc = fr.getClass();
    Field ce = fc.getDeclaredField("ce"), cn = fc.getDeclaredField("cn"), sf = fc.getDeclaredField("s");
    ce.setAccessible(true); cn.setAccessible(true); sf.setAccessible(true);
    Object sc = sf.get(fr);
    Class<?> scc = sc.getClass();
    Field ax = scc.getDeclaredField("ax"), ay = scc.getDeclaredField("ay"), mp = scc.getDeclaredField("mpt");
    ax.setAccessible(true); ay.setAccessible(true); mp.setAccessible(true);
    double m = mp.getDouble(sc);
    double x = (ax.getDouble(sc) + ce.getFloat(fr) / m) * mptRef, y = (ay.getDouble(sc) - cn.getFloat(fr) / m) * mptRef;  // world metres east, south (the lines' frame)
    double best = Double.MAX_VALUE, lat = 0;
    for (int i = 0; i + 1 < road.x.length; i++) {
      double dx = road.x[i + 1] - road.x[i], dy = road.y[i + 1] - road.y[i], l2 = dx * dx + dy * dy;
      if (l2 <= 0 || road.cum[i + 1] < sAt - 60 || road.cum[i] > sAt + 60) continue;  // only the stretch being driven: a loop must not match its other arm
      double t = Math.max(0, Math.min(1, ((x - road.x[i]) * dx + (y - road.y[i]) * dy) / l2));
      double fx = road.x[i] + dx * t, fy = road.y[i] + dy * t, d = Math.hypot(x - fx, y - fy);
      if (d < best) { best = d; lat = ((x - fx) * -dy + (y - fy) * dx) / Math.sqrt(l2); }
    }
    return lat;
  }
}
