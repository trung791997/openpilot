package com.starpilot.aaroad;

import android.opengl.GLES20;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

// The close-up look on the GPU layer (GlRoads): the scene's CloseUp detail in its own two buffers, drawn in
// CloseView.passes' order between the bridges and the carpet, as the view draws it in software.
//
// Each segment is a quad of 4 corners, 11 floats a corner: a.e, a.n, b.e, b.n; across (-1, 1), end (0, 1), metres
// along at a (mod the dash period); the heights at a and b; the shape codes at a and b (CloseUp.code: width scale and
// kerb alpha, read only while Pass.taper is on). The vertex shader turns the ends into the car's frame as
// GlRoads' does, then lifts each by its height: a point hd display metres up is drawn where the camera's ray through
// it meets the ground (CloseUp.lift), and the half width grows by the same factor. The fragment shader is GlRoads'
// without the carpet, plus dashes: a fragment more than ON past each PERIOD along is dropped.
//
// A new scene's detail is packed and sent on the GL thread PACK_SEGS segments a frame (147 KB) into the back buffer
// while the last one draws, its camera moved to the old anchor; then the buffers swap. Nothing allocates per frame.
final class GlClose implements CloseView.Pass {
  static final int FLOATS = CloseUp.CORNER, STRIDE = FLOATS * 4;
  static final int PACK_SEGS = 1024;
  private static final int MAX_QUADS = 16384;  // GlRoads': the index buffer's quads

  private static final String VS =
      "uniform mat4 uP; uniform vec4 uW; uniform vec4 uV; uniform vec4 uCam; uniform float uR; uniform vec4 uH; uniform vec4 uTp;\n"
      + "attribute vec4 aSeg; attribute vec3 aC; attribute vec2 aH; attribute vec2 aT;\n"
      // 4 varying rows (GLSL ES 1.00 guarantees 8; the old Tegra may not pack): vA = (vPA, vU), vB = (vL, vW, vNum, vAl),
      // vC = (vRs, vKs), vK. Declared mediump in both stages, as the fragment shader reads them.
      + "varying mediump vec4 vA; varying mediump vec4 vB; varying mediump vec4 vC; varying mediump float vK;\n"
      + "vec2 car(vec2 p) { return vec2(uW.x * p.x - uW.y * p.y + uW.z, uW.y * p.x + uW.x * p.y + uW.w); }\n"
      // uH: x display metres up per world metre of height (0 on the ground), y the camera's height, z its foot's z
      + "float up(float h) { return uH.y / max(uH.y - h * uH.x, 1.0); }\n"
      + "vec2 lift(vec2 p, float s) { return vec2(p.x * s, uH.z + (p.y - uH.z) * s); }\n"
      // uTp: x the base half-width source (display metres, 0 = shapes off), y the floor, z the added width, w 1 = kerb fade
      // a shape code is width * 32 * 16 + kerb * 15 (CloseUp.code); the flat looks' tapered ends and fading kerbs
      + "float shW(float c) { return floor(c / 16.0 + 0.001) / 32.0; }\n"
      + "float shK(float c) { return (c - floor(c / 16.0 + 0.001) * 16.0) / 15.0; }\n"
      + "void main() {\n"
      + "  float sa = up(aH.x), sb = up(aH.y);\n"
      + "  vec2 a = lift(car(aSeg.xy), sa), b = lift(car(aSeg.zw), sb), d = b - a;\n"
      + "  float l = length(d);\n"
      + "  vec2 u = l > 1e-5 ? d / l : vec2(1.0, 0.0);\n"
      + "  vec2 e = aC.y < 0.5 ? a : b;\n"
      + "  float w = abs(uCam.z * e.y + 1.0);\n"
      + "  float sm = max(sa, sb);\n"
      + "  float ra = uR, rb = uR, ka = 1.0, kb = 1.0, s0 = sm, s1 = sm;\n"
      + "  if (uTp.x > 0.0) {\n"
      + "    ra = (max(uTp.y, uTp.x * shW(aT.x)) + uTp.z) * 0.5; rb = (max(uTp.y, uTp.x * shW(aT.y)) + uTp.z) * 0.5;\n"
      + "    if (uTp.w > 0.5) { ka = shK(aT.x); kb = shK(aT.y); }\n"
      + "    s0 = sa; s1 = sb;\n"
      + "  }\n"
      + "  vec2 rs = vec2(ra * s0, rb * s1);\n"
      + "  float vR = max(rs.x, rs.y);\n"
      + "  float m = vR + 2.0 * (w / uCam.x + w * w * abs(uCam.w) * 2.0);\n"
      + "  vec2 p = e + u * (aC.y < 0.5 ? -m : m) + vec2(-u.y, u.x) * (aC.x * m);\n"
      + "  vA = vec4(p - a, u);\n"
      + "  vC = vec4(rs, ka, kb);\n"
      + "  vK = length(uW.xy) * 0.5 * (sa + sb);  // display metres per world metre here\n"
      + "  vec4 c = uP * vec4(p, 0.0, 1.0);\n"
      + "  vB = vec4(l, c.w, uV.x * p.x + uV.y * p.y + uV.z, aC.z);\n"
      + "  gl_Position = c;\n"
      + "}\n";

  private static final String FS =
      "precision mediump float;\n"
      + "uniform vec4 uColor; uniform vec4 uCamF; uniform vec2 uDash; uniform float uButt;\n"
      + "varying mediump vec4 vA; varying mediump vec4 vB; varying mediump vec4 vC; varying mediump float vK;\n"
      + "vec2 c2(float w, float num) { float dz = w * w * uCamF.w; return vec2((num / w * uCamF.z - uCamF.y) / uCamF.x * dz, dz); }\n"
      + "void main() {\n"
      + "  vec2 vPA = vA.xy, vU = vA.zw, vRs = vC.xy, vKs = vC.zw;\n"
      + "  float vL = vB.x, vW = vB.y, vNum = vB.z, vAl = vB.w;\n"
      + "  float t = dot(vPA, vU), tc = clamp(t, 0.0, vL);\n"
      // uDash: x the period, y the dash, in world metres; x 0 solid
      + "  if (uDash.x > 0.0 && (t < 0.0 || t > vL || mod(vAl + tc / vK, uDash.x) > uDash.y)) discard;\n"
      // uButt 1: a road line's first and last segments (vAl 1 / 2 / 3 = start / end / both, CloseUp's end flags) end square
      + "  if (uButt > 0.5 && ((mod(floor(vAl + 0.5), 2.0) > 0.5 && t < 0.0) || (vAl > 1.5 && t > vL))) discard;\n"
      + "  vec2 g = vPA - vU * tc;\n"
      + "  float d = length(g);\n"
      + "  vec2 n = g / max(d, 1e-3);\n"
      + "  float fp = length(vec2(n.x * vW / uCamF.x, dot(n, c2(vW, vNum))));\n"
      // the radius and the kerb alpha run linearly from a's to b's (equal at both ends unless Pass.taper is on)
      + "  float u = tc / max(vL, 1e-5);\n"
      + "  float r = mix(vRs.x, vRs.y, u);\n"
      + "  float a = clamp((r - d) / max(fp, 1e-3) + 0.5, 0.0, 1.0) * mix(vKs.x, vKs.y, u);\n"
      + "  if (a <= 0.0) discard;\n"
      + "  gl_FragColor = vec4(uColor.rgb, uColor.a * a);\n"
      + "}\n";

  private int prog, pP, pW, pV, pCam, pCamF, pR, pH, pColor, pDash, pButt, pTp, aSeg, aC, aH, aT;
  private int vbo, back;
  private int capV, capB;  // each buffer's store, bytes: a high-water mark, only ever grown
  private int ptrPage = -1;  // the 16384-quad page the attribute pointers are set for in this pass; -1 none
  private ByteBuffer buf;
  private FloatBuffer fb;
  private final float[] corner = new float[PACK_SEGS * 4 * FLOATS];

  // the detail on the GPU (shown, of scene shownScene) and the one being sent (into back, packAt segments so far)
  private CloseUp.Detail shown, packing;
  private MapView.Scene shownScene, packScene;
  private int packAt;
  private float ik;
  int uploads;  // for the log

  // On the GL thread with the context current: false if the program did not build (the close-up look stays off).
  boolean setup() {
    prog = build(VS, FS);
    if (prog == 0) return false;  // GlRoads then drops the close-up (close = null) and draws the flat map without it
    pP = GLES20.glGetUniformLocation(prog, "uP");
    pW = GLES20.glGetUniformLocation(prog, "uW");
    pV = GLES20.glGetUniformLocation(prog, "uV");
    pCam = GLES20.glGetUniformLocation(prog, "uCam");
    pCamF = GLES20.glGetUniformLocation(prog, "uCamF");
    pR = GLES20.glGetUniformLocation(prog, "uR");
    pH = GLES20.glGetUniformLocation(prog, "uH");
    pColor = GLES20.glGetUniformLocation(prog, "uColor");
    pDash = GLES20.glGetUniformLocation(prog, "uDash");
    pButt = GLES20.glGetUniformLocation(prog, "uButt");
    pTp = GLES20.glGetUniformLocation(prog, "uTp");
    aSeg = GLES20.glGetAttribLocation(prog, "aSeg");
    aC = GLES20.glGetAttribLocation(prog, "aC");
    aH = GLES20.glGetAttribLocation(prog, "aH");
    aT = GLES20.glGetAttribLocation(prog, "aT");
    if (aSeg < 0 || aC < 0 || aH < 0 || aT < 0) return false;
    int[] b = new int[2];
    GLES20.glGenBuffers(2, b, 0);
    vbo = b[0];
    capV = capB = 0;
    ptrPage = -1;
    back = b[1];
    buf = ByteBuffer.allocateDirect(PACK_SEGS * 4 * STRIDE).order(ByteOrder.nativeOrder());
    fb = buf.asFloatBuffer();
    return GLES20.glGetError() == GLES20.GL_NO_ERROR;
  }

  // GlProbe.program with the failure logged (GlProbe's returns 0 silently): the shader or link info log goes to Xlog.
  private static int build(String vs, String fs) {
    int v = shader(GLES20.GL_VERTEX_SHADER, vs), f = shader(GLES20.GL_FRAGMENT_SHADER, fs);
    if (v == 0 || f == 0) return 0;
    int p = GLES20.glCreateProgram();
    GLES20.glAttachShader(p, v);
    GLES20.glAttachShader(p, f);
    GLES20.glLinkProgram(p);
    int[] ok = new int[1];
    GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
    if (ok[0] == 0) {
      Xlog.log("aaroad: close-up program link failed: " + GLES20.glGetProgramInfoLog(p));
      GLES20.glDeleteProgram(p);
      return 0;
    }
    return p;
  }

  private static int shader(int type, String src) {
    int s = GLES20.glCreateShader(type);
    GLES20.glShaderSource(s, src);
    GLES20.glCompileShader(s);
    int[] ok = new int[1];
    GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
    if (ok[0] == 0) {
      Xlog.log("aaroad: close-up " + (type == GLES20.GL_VERTEX_SHADER ? "vertex" : "fragment") + " shader failed: "
          + GLES20.glGetShaderInfoLog(s));
      GLES20.glDeleteShader(s);
      return 0;
    }
    return s;
  }

  // Whether s's own detail is up (GlRoads fades the flat overpasses only then, so one is always drawn).
  boolean shows(MapView.Scene s) {
    return s != null && s == shownScene;
  }

  // Once a frame, before draw: sends the next slice of s's detail if it is not up yet.
  void step(MapView.Scene s) {
    if (s == null || s == shownScene) {
      packScene = null;
      return;
    }
    CloseUp.Detail d = s.close;
    if (d == null || d.count() == 0) {
      shown = null;
      shownScene = s;
      packScene = null;
      return;
    }
    if (packScene != s) {
      packScene = s;
      packing = d;
      packAt = 0;
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, back);
      int need = d.count() * 4 * STRIDE;
      if (need > capB) {  // grows only: a scene smaller than the high-water mark reuses the store (draws never read past count)
        capB = need + need / 4;
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, capB, null, GLES20.GL_STATIC_DRAW);
      }
    }
    int n = Math.min(PACK_SEGS, packing.count() - packAt);
    if (n > 0) {
      CloseUp.corners(packing, packAt, n, corner);
      fb.position(0);
      fb.put(corner, 0, n * 4 * FLOATS);
      buf.position(0);
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, back);
      GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, packAt * 4 * STRIDE, n * 4 * STRIDE, buf);
      packAt += n;
    }
    if (packAt < packing.count()) return;
    int was = vbo, wasCap = capV;
    vbo = back;
    capV = capB;
    back = was;
    capB = wasCap;  // the old buffer keeps its store as the next back buffer: no orphaning, no realloc
    shown = packing;
    shownScene = packScene;
    packing = null;
    packScene = null;
    uploads++;
  }

  // Draws the passes for frame f of scene s, gates gr (roads) and gw (walks). proj, v, qa as GlRoads' line program
  // has them. The index buffer is GlRoads', bound. Leaves its own program and buffer bound and its arrays disabled.
  void draw(MapView.Scene s, MapView.Frame f, float[] proj, float v0, float v1, float v2, float v7, float qa, float gr,
            float gw) {
    CloseUp.Detail d = shown;
    if (d == null || (gr <= 0 && gw <= 0)) return;
    begin(s, f, proj, v0, v1, v2, v7, qa);
    CloseView.passes(d, ik, gr, gw, this);
    end();
  }

  // The rail lines (CloseView.rails), as draw, before the roads.
  long statDraws, statQuads;  // draw calls and quads issued, ever (GlRoads' log window takes differences)

  void rails(MapView.Scene s, MapView.Frame f, float[] proj, float v0, float v1, float v2, float v7, float qa, float gr) {
    CloseUp.Detail d = shown;
    if (d == null || gr <= 0 || d.empty(CloseUp.RAIL)) return;
    begin(s, f, proj, v0, v1, v2, v7, qa);
    CloseView.rails(d, gr, this);
    end();
  }

  private void begin(MapView.Scene s, MapView.Frame f, float[] proj, float v0, float v1, float v2, float v7, float qa) {
    float ce = f.ce, cn = f.cn, ch = f.ch, sh = f.sh;
    MapView.Scene u = shownScene;
    if (u != s) {  // the detail on the GPU is the last scene's while the new one is sent: its anchor
      double x = s.ax + ce / s.mpt, y = s.ay - cn / s.mpt;
      ce = (float) ((x - u.ax) * u.mpt);
      cn = (float) (-(y - u.ay) * u.mpt);
    }
    ik = f.ik;
    ptrPage = -1;
    GLES20.glUseProgram(prog);
    GLES20.glUniform1f(pButt, 0);
    GLES20.glUniform4f(pTp, 0, 0, 0, 0);
    GLES20.glUniformMatrix4fv(pP, 1, false, proj, 0);
    GLES20.glUniform4f(pW, ch * ik, sh * ik, (-ce * ch + cn * sh) * ik, (-ce * sh - cn * ch) * ik);
    GLES20.glUniform4f(pV, v0, v1, v2, 0);
    GLES20.glUniform4f(pCam, v0, v1, v7, qa);
    GLES20.glUniform4f(pCamF, v0, v1, v7, qa);
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
    GLES20.glEnableVertexAttribArray(aSeg);
    GLES20.glEnableVertexAttribArray(aC);
    GLES20.glEnableVertexAttribArray(aH);
    GLES20.glEnableVertexAttribArray(aT);
  }

  private void end() {
    GLES20.glDisableVertexAttribArray(aSeg);
    GLES20.glDisableVertexAttribArray(aC);
    GLES20.glDisableVertexAttribArray(aH);
    GLES20.glDisableVertexAttribArray(aT);
  }

  @Override
  public void butt(boolean on) {
    GLES20.glUniform1f(pButt, on ? 1 : 0);
  }

  @Override
  public void taper(float base, float floor, float add, boolean kerb) {
    GLES20.glUniform4f(pTp, Math.max(0, base), floor, add, kerb ? 1 : 0);
  }

  @Override
  public void lines(int r, float hs, float width, int color, float alpha, float on, float period) {
    CloseUp.Detail d = shown;
    int from = d.from[r], left = d.from[r + 1] - from;
    if (left <= 0 || alpha <= 0) return;
    GLES20.glUniform1f(pR, width / 2);
    GLES20.glUniform4f(pH, hs * ik, CloseUp.CAM_H, CloseUp.CAM_ZC, 0);
    GLES20.glUniform2f(pDash, period, on);
    GLES20.glUniform4f(pColor, (color >> 16 & 0xff) / 255f, (color >> 8 & 0xff) / 255f, (color & 0xff) / 255f,
                       Math.min(1, alpha));
    for (int st = from; left > 0; ) {
      // GLES2 has no base vertex, so the pointers sit at the start of the 16384-quad page st is in (set once per page
      // per pass, not per run) and the draw starts (st - page start) quads into the index buffer
      int page = st / MAX_QUADS, base = page * MAX_QUADS;
      int q = Math.min(left, base + MAX_QUADS - st);
      if (page != ptrPage) {
        GLES20.glVertexAttribPointer(aSeg, 4, GLES20.GL_FLOAT, false, STRIDE, base * 4 * STRIDE);
        GLES20.glVertexAttribPointer(aC, 3, GLES20.GL_FLOAT, false, STRIDE, base * 4 * STRIDE + 16);
        GLES20.glVertexAttribPointer(aH, 2, GLES20.GL_FLOAT, false, STRIDE, base * 4 * STRIDE + 28);
        GLES20.glVertexAttribPointer(aT, 2, GLES20.GL_FLOAT, false, STRIDE, base * 4 * STRIDE + 36);
        ptrPage = page;
      }
      GLES20.glDrawElements(GLES20.GL_TRIANGLES, q * 6, GLES20.GL_UNSIGNED_SHORT, (st - base) * 12);
      statDraws++;  // diagnostics: GlRoads reads the difference around rails() and draw()
      statQuads += q;
      st += q;
      left -= q;
    }
  }
}
