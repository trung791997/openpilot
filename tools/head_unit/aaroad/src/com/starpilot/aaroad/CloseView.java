package com.starpilot.aaroad;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

// The close-up look (CloseUp) for the view: the scene's detail found in the tiles, and drawn in software when the GPU
// layer is not up (and in the desktop harness). GlClose draws the same passes in the same order on the GPU.
final class CloseView {
  static final int WALK_C = 0xffa4a8ae, CROSS_C = 0xffc4c8ce, LANE_C = 0xffdedede, YELLOW_C = 0xffd8ae3a;
  static final int WALL_C = 0xff1e1d1a, SHADOW_C = 0xff000000;
  // on screen at the car: a sidewalk 1.2 px, a crossing's stripes 3 px, a lane line 1.2 px; the shadow reaches
  // SHADOW_PX past a deck's casing, in two steps
  static final float WALK_PX = 1.2f, CROSS_PX = 3, LANE_PX = 1.2f, SHADOW_PX = 5;
  static final float WALK_A = 0.55f, CROSS_A = 0.7f, LANE_A = 0.8f, SHADOW_A = 0.22f;
  // Peter 2026-11-08, Apple-style 3D: a third, wider and fainter shadow stroke so the two hard-edged steps above
  // read as a soft falloff instead of a double outline. Drawn widest/faintest first, same as the two steps already
  // there. *static*: picked by eye in the desktop harness, not measured on the head unit.
  static final float SHADOW_PX3 = 9, SHADOW_A3 = 0.10f;
  // the deck's side wall: the deck drawn dark at these fractions of its height under it (a quarter apart, so a thin
  // link ramp two layers up still shows one wall, not stripes)
  static final float[] WALL_AT = {0, 0.25f, 0.5f, 0.75f};
  // Peter 2026-11-08, Apple-style 3D: baked directional shading, one fixed light implied from above/the deck top -
  // WALL_AT is ordered bottom (0, nearest the ground, darkest) to top (0.75, nearest the deck, lightest), so a
  // per-band brightness scalar here reads as a lit gradient down the wall at zero extra fragment cost (same strokes,
  // same draw calls, just a baked uColor.rgb multiplier instead of per-pixel lighting). *static*: a visual choice,
  // not measured.
  static final float[] WALL_SHADE = {0.65f, 0.78f, 0.9f, 1.0f};
  // a rail line: a thin dark grey line with thin cross ties (CloseUp.TIE_M), as a printed map draws one, darker than
  // any road so it reads as under them
  static final int RAIL_C = 0xff707479, TIE_C = 0xff5c6065;
  static final float RAIL_PX = 1.3f, TIE_PX = 1.1f;
  // an overpass (CloseUp.overpasses) as a structure: its deck's fascia, a concrete band under the parapet drawn at
  // these fractions of its height (the lowest the dark soffit), a light parapet for the casing, and concrete piers
  // PIER_PX wide down to its shadow
  static final float[] FASCIA_AT = {0.8f, 0.87f, 0.94f};
  static final int UNDER_C = 0xff2b2a27, FASCIA_C = 0xff6e6b64, PARAPET_C = 0xff8c8981, PIER_C = 0xff5f5c56;
  static final float PIER_PX = 3;
  // Peter 2026-11-08, Apple-style 3D: FASCIA_AT is ordered soffit (darkest, unlit) to top band (lightest, nearest
  // the lit deck top); PIER_SHADE darkens the piers below even the darkest wall band, so the stack reads
  // top-lightest to pier-darkest. *static*: a visual choice, not measured.
  static final float[] FASCIA_SHADE = {0.85f, 0.92f, 1.05f};
  static final float PIER_SHADE = 0.55f;
  // Peter 2026-11-08, Apple-style 3D: the deck's own top surface (the road colour drawn on the lifted deck range)
  // lightened a little versus the same class's ground-level colour, so the deck top reads as the lit face next to
  // the darker wall/fascia bands below it. *static*: a visual choice, not measured.
  static final float DECK_TOP_SHADE = 1.12f;

  // 2026-12-07 (Peter: a bridge must read as one continuous ribbon). With MapView.DECK_CONTINUOUS the close-up draws every
  // raised group (ramps and decks) FLAT on the ground, in the road's own colour and width: kerb (the two long edge
  // lines) under the surface, then the lane lines, and no shadow, pier, wall, fascia or parapet, so nothing closes
  // across a deck's ends and its top meets the approach with no seam. Chosen over raised-with-ramps because the deck
  // ends are the road's own ramp ends: lifting them leaves a visible end face wherever a ramp is short or cut at a tile
  // edge, which is what read as a slab. False = the old raised structure, untouched.
  static final boolean FLAT = MapView.DECK_CONTINUOUS;

  // Peter 2026-11-08, Apple-style 3D: scales color's rgb by f (clamping each channel to 255), alpha unchanged.
  // Called only while building the shaded colour tables below (class init, not per frame or per segment).
  private static int shade(int color, float f) {
    int r = Math.min(255, Math.round(((color >> 16) & 0xff) * f));
    int g = Math.min(255, Math.round(((color >> 8) & 0xff) * f));
    int b = Math.min(255, Math.round((color & 0xff) * f));
    return (color & 0xff000000) | (r << 16) | (g << 8) | b;
  }

  // Peter 2026-11-08, Apple-style 3D: baked once, not per frame - WALL_C/FASCIA_C/UNDER_C shaded per band above,
  // and the deck-top (lightened) road/kerb colours by class, so passes() below just looks the right one up.
  private static final int[] WALL_SHADED = new int[WALL_AT.length];
  private static final int[] FASCIA_SHADED = new int[FASCIA_AT.length];
  private static final int UNDER_SHADED = shade(UNDER_C, FASCIA_SHADE[0]);
  private static final int PIER_SHADED = shade(PIER_C, PIER_SHADE);
  static final int[] DECK_ROADS /* package-private: the flat bridge passes (GlRoads, MapView) reuse them, MapView.DECK_LIGHT */ = new int[MapView.ROADS.length];
  static final int[] DECK_KERBS = new int[MapView.KERBS.length];
  static {
    for (int i = 0; i < WALL_AT.length; i++) WALL_SHADED[i] = shade(WALL_C, WALL_SHADE[i]);
    for (int i = 0; i < FASCIA_AT.length; i++) FASCIA_SHADED[i] = shade(FASCIA_C, FASCIA_SHADE[i]);
    for (int i = 0; i < MapView.ROADS.length; i++) DECK_ROADS[i] = MapView.DECK_CONTINUOUS ? MapView.ROADS[i] : shade(MapView.ROADS[i], DECK_TOP_SHADE);  // P7: deck top = ground colour
    for (int i = 0; i < MapView.KERBS.length; i++) DECK_KERBS[i] = MapView.DECK_CONTINUOUS ? MapView.KERBS[i] : shade(MapView.KERBS[i], DECK_TOP_SHADE);
  }

  // One pass: range r of the detail at hs of its height, dashed (on, period world m) or solid (period 0).
  interface Pass {
    void lines(int r, float hs, float width, int color, float alpha, float on, float period);

    // From now on the road lines' two ends are cut square (true) or rounded (false, the start of every frame). With FLAT only
    // a run's true ends (CloseUp's end flags) are square; every other end, where one deck meets another, is round.
    void butt(boolean on);

    // From now on (until base <= 0) a road line's width follows its segments' shape codes (CloseUp.code: the width scale and,
    // when kerb is true, the kerb alpha at each end of a segment): half width max(floor, base * scale) + add, over TAPER_M
    // at a run's end that meets a narrower road, so no square shoulder shows; base and floor display metres (ROAD_M * ik).
    void taper(float base, float floor, float add, boolean kerb);
  }

  // The passes, in order, for a frame with gate gr (roads, bridges, lanes) and gw (walks): the walks, the ground's
  // lane lines, the shadows of every raised road, the overpasses' piers, then each layer group from the lowest: its
  // ramps' walls, its overpass decks' fascia, then casing (parapet on a deck), kerb, surface and lanes of both.
  static void passes(CloseUp.Detail d, float ik, float gr, float gw, Pass p) {
    float lane = MapView.dm(LANE_PX), floor = MapView.dm(MapView.MIN_ROAD_PX), kerb = MapView.dm(2 * MapView.KERB_PX);
    float casing = MapView.dm(2 * MapView.KERB_PX + 2 * MapView.CASING_PX);
    if (gw > 0) {
      p.lines(CloseUp.WALK, 0, MapView.dm(WALK_PX), WALK_C, WALK_A * gw, 0, 0);
      p.lines(CloseUp.CROSS, 0, MapView.dm(CROSS_PX), CROSS_C, CROSS_A * gw, CloseUp.CROSS_ON_M, CloseUp.CROSS_PERIOD_M);
    }
    if (gr <= 0) return;
    lanes(0, 0, lane, gr, p);
    if (FLAT) {
      for (int g = 1; g < CloseUp.LAYERS; g++) {
        for (int c : MapView.DRAW_ORDER) {
          float base = MapView.ROAD_M[c] * ik, w = Math.max(floor, base) + kerb;
          p.butt(true);  // only a run's true ends are square (the approach's own edge line carries on past them); joints are round
          p.taper(base, floor, kerb, true);  // a deck wider than its approach narrows to it; a kerb with no road beyond fades out
          p.lines(CloseUp.range(g, c), 0, w, MapView.KERBS[c], 1, 0, 0);
          p.lines(CloseUp.deck(g, c), 0, w, MapView.KERBS[c], 1, 0, 0);
          p.butt(false);
        }
        p.butt(true);  // the surface too: no rounded end bulging past the approach, which carries on in the same colour and width
        for (int c : MapView.DRAW_ORDER) {
          float base = MapView.ROAD_M[c] * ik, w = Math.max(floor, base);
          p.taper(base, floor, 0, false);
          p.lines(CloseUp.range(g, c), 0, w, MapView.ROADS[c], 1, 0, 0);
          p.lines(CloseUp.deck(g, c), 0, w, MapView.ROADS[c], 1, 0, 0);
        }
        p.butt(false);
        p.taper(0, 0, 0, false);
        lanes(g, 0, lane, gr, p);
      }
      return;
    }
    for (int g = 1; g < CloseUp.LAYERS; g++) {
      for (int c : MapView.DRAW_ORDER) {
        float w = Math.max(floor, MapView.ROAD_M[c] * ik) + casing;
        for (int pass = 0; pass < 2; pass++) {  // range, then deck: no array per call
          int r = pass == 0 ? CloseUp.range(g, c) : CloseUp.deck(g, c);
          // widest/faintest first (phase 2's soft-falloff step), then the two existing hard-edged steps
          p.lines(r, 0, w + MapView.dm(SHADOW_PX3), SHADOW_C, SHADOW_A3 * gr, 0, 0);
          p.lines(r, 0, w + 2 * MapView.dm(SHADOW_PX), SHADOW_C, SHADOW_A * gr, 0, 0);
          p.lines(r, 0, w + MapView.dm(SHADOW_PX), SHADOW_C, SHADOW_A * gr, 0, 0);
        }
      }
    }
    // piers stand on the ground, so under every deck: each a column from 0 to the deck (zero plan length)
    for (int g = 1; g < CloseUp.LAYERS; g++) p.lines(CloseUp.pier(g), gr, MapView.dm(PIER_PX), PIER_SHADED, gr, 0, 0);
    for (int g = 1; g < CloseUp.LAYERS; g++) {
      for (int a = 0; a < WALL_AT.length; a++) {
        for (int c : MapView.DRAW_ORDER) {
          p.lines(CloseUp.range(g, c), WALL_AT[a] * gr, Math.max(floor, MapView.ROAD_M[c] * ik) + casing,
                  WALL_SHADED[a], gr, 0, 0);
        }
      }
      for (int f = 0; f < FASCIA_AT.length; f++) {
        for (int c : MapView.DRAW_ORDER) {
          p.lines(CloseUp.deck(g, c), FASCIA_AT[f] * gr, Math.max(floor, MapView.ROAD_M[c] * ik) + casing,
                  f == 0 ? UNDER_SHADED : FASCIA_SHADED[f], gr, 0, 0);
        }
      }
      for (int c : MapView.DRAW_ORDER) {
        float w = Math.max(floor, MapView.ROAD_M[c] * ik) + casing;
        p.lines(CloseUp.range(g, c), gr, w, MapView.CASING_C, gr, 0, 0);
        p.lines(CloseUp.deck(g, c), gr, w, PARAPET_C, gr, 0, 0);
      }
      for (int c : MapView.DRAW_ORDER) {
        float w = Math.max(floor, MapView.ROAD_M[c] * ik) + kerb;
        p.lines(CloseUp.range(g, c), gr, w, MapView.KERBS[c], 1, 0, 0);
        p.lines(CloseUp.deck(g, c), gr, w, DECK_KERBS[c], 1, 0, 0);
      }
      for (int c : MapView.DRAW_ORDER) {
        float w = Math.max(floor, MapView.ROAD_M[c] * ik);
        p.lines(CloseUp.range(g, c), gr, w, MapView.ROADS[c], 1, 0, 0);
        p.lines(CloseUp.deck(g, c), gr, w, DECK_ROADS[c], 1, 0, 0);
      }
      lanes(g, gr, lane, gr, p);
    }
  }

  // The rail lines, under the roads (MapView and GlRoads draw this before the roads), with the roads' gate gr: the
  // ties, then the line over them.
  static void rails(CloseUp.Detail d, float gr, Pass p) {
    if (gr <= 0) return;
    p.lines(CloseUp.TIE, 0, MapView.dm(TIE_PX), TIE_C, gr, 0, 0);
    p.lines(CloseUp.RAIL, 0, MapView.dm(RAIL_PX), RAIL_C, gr, 0, 0);
  }

  private static void lanes(int g, float hs, float lane, float gr, Pass p) {
    p.lines(CloseUp.range(g, CloseUp.DASH), hs, lane, LANE_C, LANE_A * gr, CloseUp.DASH_ON_M, CloseUp.DASH_PERIOD_M);
    p.lines(CloseUp.range(g, CloseUp.EDGE), hs, lane, LANE_C, LANE_A * gr, 0, 0);
    p.lines(CloseUp.range(g, CloseUp.YELLOW), hs, lane, YELLOW_C, LANE_A * gr, 0, 0);
  }

  // The scene's detail: the roads and walks of the tiles in metres from the anchor (ax, ay tile units, mpt metres per
  // tile unit), as MapView.free() places them. route: the route's runs in the same metres (empty in free drive, when
  // the car's own road along h, its heading in radians from north, stands in for it; see CloseUp.overpasses). raised,
  // when not null, gets per tile, class and line whether a tile bridge in the detail is drawn raised (2) or flat (1),
  // for the base layer (MapView.build); 0, a tile bridge out of reach, keeps its old look. streets: links() of the
  // same tiles, the link roads drawn as streets.
  static CloseUp.Detail detail(Iterable<Feed.Tile> tiles, double ax, double ay, double mpt, float[][] route, double h,
                               java.util.Map<Feed.Tile, byte[][]> raised, java.util.Map<Feed.Tile, boolean[]> streets) {
    CloseUp.Lines in = new CloseUp.Lines();
    java.util.List<Object[]> from = new java.util.ArrayList<Object[]>();  // per road of in: tile, class, line
    double reach = Math.max(CloseUp.ROAD_R, CloseUp.WALK_R) / mpt;
    for (Feed.Tile tile : tiles) {
      double dx = Math.max(0, Math.max(tile.x - ax, ax - (tile.x + 1))), dy = Math.max(0, Math.max(tile.y - ay, ay - (tile.y + 1)));
      if (dx * dx + dy * dy > reach * reach) continue;
      for (int c = 0; c < 5; c++) {
        float[] pts = tile.pts[c];
        int[] starts = tile.starts[c];
        if (pts == null || starts == null) continue;
        boolean[] bridge = tile.bridge[c], oneway = tile.oneway[c];
        byte[] layer = tile.layer[c], lanes = tile.lanes[c];
        for (int l = 0; l + 1 < starts.length; l++) {
          boolean br = bridge != null && l < bridge.length && bridge[l];
          // every line: a bridge, a motorway (lanes), what may meet a bridge (its ramps) or pass under it, the car's road
          int before = in.pts.size();
          in.road(metres(tile, pts, starts[l], starts[l + 1], ax, ay, mpt), drawn(streets, tile, c, l), br,
                  layer != null && l < layer.length ? layer[l] : 0, lanes != null && l < lanes.length ? lanes[l] & 0xff : 0,
                  oneway != null && l < oneway.length && oneway[l]);
          if (in.pts.size() > before) from.add(new Object[] {tile, c, l});
        }
      }
      int[] ws = tile.walkStarts;
      for (int l = 0; l + 1 < ws.length; l++) {
        in.walk(metres(tile, tile.walkPts, ws[l], ws[l + 1], ax, ay, mpt), l < tile.walkKind.length ? tile.walkKind[l] : 0);
      }
      int[] rs = tile.railStarts;
      for (int l = 0; l + 1 < rs.length; l++) in.rail(metres(tile, tile.railPts, rs[l], rs[l + 1], ax, ay, mpt));
    }
    float[][] path = route != null && route.length > 0 ? route : CloseUp.carRoad(in, (float) Math.sin(h), (float) Math.cos(h));
    in.over = CloseUp.overpasses(in, path);
    if (raised != null) {
      for (int i = 0; i < from.size(); i++) {
        if (in.attr.get(i)[1] == 0) continue;
        Object[] t = from.get(i);
        Feed.Tile tile = (Feed.Tile) t[0];
        int c = (Integer) t[1], l = (Integer) t[2];
        byte[][] r = raised.get(tile);
        if (r == null) raised.put(tile, r = new byte[5][]);
        if (r[c] == null) r[c] = new byte[tile.starts[c].length];
        r[c][l] = (byte) (in.over[i] ? 2 : 1);
      }
    }
    CloseUp.Detail d = CloseUp.build(in);
    // free drive: an overpass held down as the car's road stays down only while the car is on that road
    if ((route == null || route.length == 0) && in.held) d.heldOn = path;
    return d;
  }

  // The link roads (tile class 3) that are not highway ramps (CloseUp.ramps), per tile: true for a line drawn as a
  // street. Once per scene (MapView.build), over every tile, so a ramp cut at a tile edge is judged whole; the base
  // map (MapView.build) and the close-up (detail) both draw a line's class through drawn(), so the GPU and software
  // paths, zoomed in or not, agree.
  static java.util.Map<Feed.Tile, boolean[]> links(Iterable<Feed.Tile> tiles, double ax, double ay, double mpt) {
    java.util.List<float[]> links = new java.util.ArrayList<float[]>(), highways = new java.util.ArrayList<float[]>();
    java.util.List<Feed.Tile> of = new java.util.ArrayList<Feed.Tile>();
    for (Feed.Tile tile : tiles) {
      int[] ls = tile.starts[CloseUp.LINK];
      if (tile.pts[CloseUp.LINK] == null || ls == null) continue;
      for (int l = 0; l + 1 < ls.length; l++) {
        links.add(metres(tile, tile.pts[CloseUp.LINK], ls[l], ls[l + 1], ax, ay, mpt));
        of.add(tile);
      }
    }
    java.util.IdentityHashMap<Feed.Tile, boolean[]> out = new java.util.IdentityHashMap<Feed.Tile, boolean[]>();
    if (links.isEmpty()) return out;
    for (Feed.Tile tile : tiles) {
      int[] hs = tile.starts[CloseUp.MOTORWAY];
      if (tile.pts[CloseUp.MOTORWAY] == null || hs == null) continue;
      for (int l = 0; l + 1 < hs.length; l++) highways.add(metres(tile, tile.pts[CloseUp.MOTORWAY], hs[l], hs[l + 1], ax, ay, mpt));
    }
    boolean[] ramp = CloseUp.ramps(links, highways);
    int i = 0;
    while (i < of.size()) {
      Feed.Tile tile = of.get(i);
      boolean[] street = new boolean[tile.starts[CloseUp.LINK].length - 1];
      for (int l = 0; l < street.length; l++, i++) street[l] = !ramp[i];
      out.put(tile, street);
    }
    return out;
  }

  // the class tile line (c, l) is drawn as: a link that is not a highway ramp as a street, else its tile class
  static int drawn(java.util.Map<Feed.Tile, boolean[]> streets, Feed.Tile tile, int c, int l) {
    if (c != CloseUp.LINK || streets == null) return c;
    boolean[] st = streets.get(tile);
    return st != null && l < st.length && st[l] ? CloseUp.STREET : c;
  }

  private static float[] metres(Feed.Tile tile, float[] pts, int from, int to, double ax, double ay, double mpt) {
    float[] out = new float[2 * Math.max(0, to - from)];
    for (int i = from; i < to; i++) {
      out[2 * (i - from)] = (float) (((tile.x + pts[2 * i] / Feed.EXTENT) - ax) * mpt);
      out[2 * (i - from) + 1] = (float) (-((tile.y + pts[2 * i + 1] / Feed.EXTENT) - ay) * mpt);
    }
    return out;
  }

  // ---- software drawing

  private final Path path = new Path();
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private float t0, t1;
  int segsDrawn;  // the last frame's, for the harness

  CloseView() {
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeJoin(Paint.Join.ROUND);
    paint.setStrokeCap(Paint.Cap.ROUND);
  }

  // Into the canvas, which has the camera on it: each pass a path in the car's frame.
  void draw(final Canvas canvas, final CloseUp.Detail d, final float ce, final float cn, final float ch, final float sh,
            final float ik, float gr, float gw) {
    segsDrawn = 0;
    if (d == null || d.count() == 0 || (gr <= 0 && gw <= 0)) return;
    passes(d, ik, gr, gw, pass(canvas, d, ce, cn, ch, sh, ik));
  }

  // The rail lines (rails()), before the roads.
  void rails(Canvas canvas, CloseUp.Detail d, float ce, float cn, float ch, float sh, float ik, float gr) {
    if (d == null || d.count() == 0 || gr <= 0) return;
    rails(d, gr, pass(canvas, d, ce, cn, ch, sh, ik));
  }

  private Pass pass(final Canvas canvas, final CloseUp.Detail d, final float ce, final float cn, final float ch,
                    final float sh, final float ik) {
    paint.setStrokeCap(Paint.Cap.ROUND);
    buttOn = false;
    tOn = false;
    return new Pass() {
      @Override
      public void butt(boolean on) {
        buttOn = on;
        paint.setStrokeCap(on ? Paint.Cap.BUTT : Paint.Cap.ROUND);
      }

      @Override
      public void taper(float base, float floor, float add, boolean kerb) {
        tOn = base > 0;
        tBase = base;
        tFloor = floor;
        tAdd = add;
        tKerb = kerb;
      }

      @Override
      public void lines(int r, float hs, float width, int color, float alpha, float on, float period) {
        if (d.empty(r) || alpha <= 0) return;
        circN = 0;
        shpN = 0;
        float s = build(d, r, hs, on, period, ce, cn, ch, sh, ik);
        if (path.isEmpty() && circN == 0 && shpN == 0) return;
        paint.setColor(color);
        paint.setAlpha(Math.round(255 * Math.min(1, alpha)));
        paint.setStrokeWidth(width * s);
        if (!path.isEmpty()) canvas.drawPath(path, paint);
        if (circN == 0 && shpN == 0) return;
        // the flat look's round joints and shaped (tapered or fading) segments: filled, so the stroke state is put back after
        paint.setStyle(Paint.Style.FILL);
        for (int k = 0; k < circN; k += 3) canvas.drawCircle(circ[k], circ[k + 1], circ[k + 2] > 0 ? circ[k + 2] : width / 2, paint);
        for (int k = 0; k < shpN; k += SHP) shaped(canvas, shp, k, width, alpha);
        paint.setStyle(Paint.Style.STROKE);
      }
    };
  }

  // ---- the flat look's joints and shaped segments (CloseView.FLAT, Pass.butt and Pass.taper)
  private boolean buttOn, tOn, tKerb;
  private float tBase, tFloor, tAdd;
  private float[] circ = new float[3 * 64];  // x, z, radius (0: the line's own half width) of the round joints to fill
  private int circN;
  private static final int SHP = 7;  // per shaped segment: ax, az, bx, bz, end flags, shape code at a, at b
  private float[] shp = new float[SHP * 64];
  private int shpN;
  private static final int SLICES = 6;  // a fading kerb steps in this many alpha bands per segment, as MapView.strokeCT's bands

  private void circle(float x, float z, float r) {
    if (circN + 3 > circ.length) circ = java.util.Arrays.copyOf(circ, circ.length * 2);
    circ[circN++] = x;
    circ[circN++] = z;
    circ[circN++] = r;
  }

  // A segment whose ends have shape codes (CloseUp.code) as a polygon: half width at each end from its width scale, alpha
  // from its kerb alpha (stepped in SLICES bands), a round joint at each end that is not a true one (and is opaque there).
  private void shaped(Canvas canvas, float[] q, int o, float fullWidth, float alpha) {
    float ax = q[o], az = q[o + 1], bx = q[o + 2], bz = q[o + 3], dx = bx - ax, dz = bz - az, l = (float) Math.hypot(dx, dz);
    int fl = (int) (q[o + 4] + 0.5f);
    float wa = CloseUp.codeW(q[o + 5]), wb = CloseUp.codeW(q[o + 6]);
    float ka = tKerb ? CloseUp.codeK(q[o + 5]) : 1, kb = tKerb ? CloseUp.codeK(q[o + 6]) : 1;
    float ra = (Math.max(tFloor, tBase * wa) + tAdd) / 2, rb = (Math.max(tFloor, tBase * wb) + tAdd) / 2;
    if (l <= 1e-5f) return;
    float nx = -dz / l, nz = dx / l;
    int sl = ka < 1 || kb < 1 ? SLICES : 1;
    int a0 = paint.getAlpha();
    for (int k = 0; k < sl; k++) {
      float u0 = (float) k / sl, u1 = (float) (k + 1) / sl, um = (u0 + u1) / 2;
      float r0 = ra + (rb - ra) * u0, r1 = ra + (rb - ra) * u1;
      float x0 = ax + dx * u0, z0 = az + dz * u0, x1 = ax + dx * u1, z1 = az + dz * u1;
      path.rewind();
      path.moveTo(x0 + nx * r0, z0 + nz * r0);
      path.lineTo(x1 + nx * r1, z1 + nz * r1);
      path.lineTo(x1 - nx * r1, z1 - nz * r1);
      path.lineTo(x0 - nx * r0, z0 - nz * r0);
      path.close();
      paint.setAlpha(Math.round(a0 * (ka + (kb - ka) * um)));
      canvas.drawPath(path, paint);
    }
    paint.setAlpha(a0);
    if ((fl & 1) == 0 && ka >= 1) canvas.drawCircle(ax, az, ra, paint);
    if ((fl & 2) == 0 && kb >= 1) canvas.drawCircle(bx, bz, rb, paint);
  }

  // Range r into path, each point lifted by hs of its height; returns the width factor at the highest point.
  private float build(CloseUp.Detail d, int r, float hs, float on, float period, float ce, float cn, float ch, float sh,
                      float ik) {
    path.rewind();
    float[] v = d.seg;
    float top = 1, lx = Float.NaN, lz = Float.NaN;
    float pex = Float.NaN, pez = 0;  // a subpath's end that is not a true run end, to be given a round joint
    for (int i = d.from[r]; i < d.from[r + 1]; i++) {
      int o = i * CloseUp.SEG;
      float de = v[o] - ce, dn = v[o + 1] - cn;
      float ax = (de * ch - dn * sh) * ik, az = (de * sh + dn * ch) * ik;
      de = v[o + 2] - ce;
      dn = v[o + 3] - cn;
      float bx = (de * ch - dn * sh) * ik, bz = (de * sh + dn * ch) * ik;
      if (hs > 0) {
        float sa = CloseUp.lift(v[o + 4] * hs * ik), sb = CloseUp.lift(v[o + 5] * hs * ik);
        top = Math.max(top, Math.max(sa, sb));
        ax *= sa;
        az = CloseUp.CAM_ZC + (az - CloseUp.CAM_ZC) * sa;
        bx *= sb;
        bz = CloseUp.CAM_ZC + (bz - CloseUp.CAM_ZC) * sb;
      }
      if ((ax < MapView.BOX_X0 && bx < MapView.BOX_X0) || (ax > MapView.BOX_X1 && bx > MapView.BOX_X1)
          || (az < MapView.BOX_Z0 && bz < MapView.BOX_Z0) || (az > MapView.BOX_Z1 && bz > MapView.BOX_Z1)) {
        lx = Float.NaN;
        continue;
      }
      segsDrawn++;
      if (period <= 0) {
        int fl = buttOn ? (int) (v[o + 6] + 0.5f) : 3;
        if (buttOn && tOn && (v[o + 7] != CloseUp.CODE_ONE || v[o + 8] != CloseUp.CODE_ONE)) {  // shaped: a polygon, not in the path
          if (shpN + SHP > shp.length) shp = java.util.Arrays.copyOf(shp, shp.length * 2);
          shp[shpN] = ax; shp[shpN + 1] = az; shp[shpN + 2] = bx; shp[shpN + 3] = bz;
          shp[shpN + 4] = fl; shp[shpN + 5] = v[o + 7]; shp[shpN + 6] = v[o + 8];
          shpN += SHP;
          lx = Float.NaN;
          continue;
        }
        boolean joined = ax == lx && az == lz;
        if (clip(ax, az, bx, bz)) {
          float dx = bx - ax, dz = bz - az;
          if (!joined || t0 > 0) {
            if (buttOn && pex == pex) circle(pex, pez, 0);
            pex = Float.NaN;
            if (buttOn && (fl & 1) == 0 && t0 <= 0) circle(ax, az, 0);  // a deck joining another here: round, not a stub
            path.moveTo(ax + t0 * dx, az + t0 * dz);
          }
          path.lineTo(ax + t1 * dx, az + t1 * dz);
          if (buttOn && (fl & 2) == 0 && t1 >= 1) {
            pex = bx;
            pez = bz;
          } else {
            pex = Float.NaN;
          }
          lx = t1 >= 1 ? bx : Float.NaN;
          lz = bz;
        } else {
          lx = Float.NaN;
        }
        continue;
      }
      // the dashes: [k period, k period + on] along the line, over this segment's [at, at + len]
      float at = v[o + 6], len = (float) Math.hypot(v[o + 2] - v[o], v[o + 3] - v[o + 1]);
      if (len <= 0) continue;
      for (float k = (float) Math.floor(at / period) * period; k < at + len; k += period) {
        float u0 = Math.max(0, (k - at) / len), u1 = Math.min(1, (k + on - at) / len);
        if (u1 <= u0) continue;
        float x0 = ax + (bx - ax) * u0, z0 = az + (bz - az) * u0, x1 = ax + (bx - ax) * u1, z1 = az + (bz - az) * u1;
        if (!clip(x0, z0, x1, z1)) continue;
        path.moveTo(x0 + t0 * (x1 - x0), z0 + t0 * (z1 - z0));
        path.lineTo(x0 + t1 * (x1 - x0), z0 + t1 * (z1 - z0));
      }
    }
    if (buttOn && pex == pex) circle(pex, pez, 0);
    return top;
  }

  // Liang-Barsky against the view's box, as MapView.segment: t0, t1 the part inside
  private boolean clip(float x0, float z0, float x1, float z1) {
    float dx = x1 - x0, dz = z1 - z0;
    t0 = 0;
    t1 = 1;
    return edge(-dx, x0 - MapView.BOX_X0) && edge(dx, MapView.BOX_X1 - x0) && edge(-dz, z0 - MapView.BOX_Z0)
        && edge(dz, MapView.BOX_Z1 - z0);
  }

  private boolean edge(float p, float q) {
    if (p == 0) return q >= 0;
    float r = q / p;
    if (p < 0) {
      if (r > t1) return false;
      if (r > t0) t0 = r;
    } else {
      if (r < t0) return false;
      if (r < t1) t1 = r;
    }
    return true;
  }
}
