package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

// The map's grid, roads, route and carpet drawn with GLES2 (Peter 2026-10-30: the software canvas spent most of a
// frame stroking them on the Tegra), and the fades over them: the dark band behind the cards and the fog at the top.
// and the street labels over those. MapView keeps the cards, car, tag and sign, and leaves the road area clear when
// this layer has drawn. The view still chooses the labels; each name is written once, by the same text code and font
// as the view's, into a row of a texture, and every frame the row is laid on the map at whole pixels, so it reads as
// sharp as before.
//
// When it draws: on its own clock, every FRAME_MS (30 a second, Peter 2026-10-30; the view drew at most 15), taking
// the camera from MapView.frame() each time, so the map moves without the view redrawing. With the car standing and
// the zoom settled it draws every IDLE_MS, or at once when MapView pokes it (a new scene, anything else redrawn).
//
// Where it goes: a plain SurfaceView, under MapView in the meter's root and the same size. Its surface sits behind the
// cluster window; the view punches a clear hole in the window for it, so the map's masks and fog still blend over the
// roads. The meter window is drawn in software and has no TextureView; the only placement seen working on this unit
// so far is a SurfaceView over the window (GlProbe), and that would cover the cards.
//
// How it draws: every piece of every road is uploaded once per scene as one quad per segment carrying both end
// points. The quads are packed off the GL thread (aaroad-pack) and sent a slice a frame into a second buffer while the
// last scene goes on drawing; the new scene is drawn from the frame after its last slice (Peter's drive 2026-10-31:
// the upload in one frame stalled it 330-360 ms). The vertex shader turns them with the car's pose and the zoom and
// widens the quad by the half width; the fragment shader keeps what lies within the half width of the segment, so joins and caps come
// out round as Skia strokes them, smoothed over one screen pixel. A frame changes only a few uniforms: the camera is
// MapView's, as a projection whose near plane drops what lies behind the horizon. The carpet is the route's own
// quads, with each point's distance along the route: what lies before the car's place on it is dropped, with a round
// cap there. The grid is one quad over the box the view clips its grid to, with the lines found per pixel.
//
// If EGL or GL fails anywhere, the layer logs why, hides, and the view draws everything itself as before.
final class GlRoads extends SurfaceView implements SurfaceHolder.Callback, MapView.Roads, Runnable {
  private static final int MAX_QUADS = 16384;  // 4 corners each, under the 65536 a short index reaches
  private static final int STRIDE = GlCull.STRIDE;  // per corner: see GlCull.STRIDE
  private static final int SLICE = 256 * 1024;  // bytes of a new scene sent a frame, while the last one draws
  private static final float NEAR_W = 0.05f;  // the near plane, in the camera's w: 1 at the car, 0 at the horizon
  private static final int BG = 0xff050505, KERB = MapView.KERB_C, ROAD = MapView.ROAD_C, GRID = 0xff2a2a2a;
  // groups 0-4 the road classes, then their bridges by deck layer (class + MapView.BRIDGE * layer, layers 1 to
  // CloseUp.LAYERS - 1), then the same again past MapView.DIM_OFF for the dimmed half (Part B, Peter 2026-11-08,
  // MapView.Scene.stubsDim) -- a stub/road group with nothing in view costs no draw call, same as any other --
  // then the route by traffic: unknown or low, moderate, heavy, severe. ROUTE mirrors MapView's own doubled
  // stubWorld/stubPaths size (2 * MapView.DIM_OFF), so group indices line up the same way on both paths.
  // live traffic (TrafficLayer) takes TrafficLayer.GROUPS road groups after the class groups: TRAFFIC + (level, class)
  private static final int TRAFFIC = 2 * MapView.OW_OFF, ROUTE = TRAFFIC + TrafficLayer.GROUPS, LEVELS = 4;
  private static final long IDLE_MS = 500;  // the frame cap is Perf.Pace's (FAST_MS 33, SLOW_MS 42)
  private static final int ATLAS_W = 256, ATLAS_H = 128, ROW = 32, PAD = 4, BASE = 22;  // a label per row, its baseline at BASE
  private static boolean loggedOn;

  private static final String LINE_VS =
      "uniform mat4 uP; uniform vec4 uW; uniform vec4 uV; uniform vec4 uCam; uniform float uR; uniform vec4 uCut;\n"
      + "attribute vec4 aSeg; attribute vec3 aC; attribute vec2 aE;\n"
      + "varying vec2 vPA; varying vec2 vU; varying float vL; varying float vW; varying float vNum;\n"
      + "varying float vRel; varying vec2 vAC; varying vec2 vE;\n"
      + "vec2 car(vec2 p) { return vec2(uW.x * p.x - uW.y * p.y + uW.z, uW.y * p.x + uW.x * p.y + uW.w); }\n"
      + "void main() {\n"
      + "  vec2 a = car(aSeg.xy), b = car(aSeg.zw), d = b - a;\n"
      + "  float l = length(d);\n"
      + "  vec2 u = l > 1e-5 ? d / l : vec2(1.0, 0.0);\n"
      + "  vec2 e = aC.y < 0.5 ? a : b;\n"
      + "  float w = abs(uCam.z * e.y + 1.0);\n"
      // room for the smoothing: about two screen pixels in ground units there, each way
      + "  float m = uR + 2.0 * (w / uCam.x + w * w * abs(uCam.w) * 2.0);\n"
      + "  vec2 p = e + u * (aC.y < 0.5 ? -m : m) + vec2(-u.y, u.x) * (aC.x * m);\n"
      + "  vPA = p - a; vU = u; vL = l;\n"
      + "  vRel = (aC.z - uCut.x) * uCut.y; vAC = a - uCut.zw;\n"
      // P2: metres from the piece's start and to its end at this corner (linear in the ground, so it interpolates exactly)
      + "  float al = dot(p - a, u); vE = vec2(aE.x + al, aE.y - al);\n"
      + "  vec4 c = uP * vec4(p, 0.0, 1.0);\n"
      + "  vW = c.w; vNum = uV.x * p.x + uV.y * p.y + uV.z;\n"
      + "  gl_Position = c;\n"
      + "}\n";

  // ground units per screen pixel at the fragment: c1 across the screen, c2 down it (a step down also slides sideways)
  private static final String FOOT =
      "vec2 c2(float w, float num) { float dz = w * w * uCamF.w; return vec2((num / w * uCamF.z - uCamF.y) / uCamF.x * dz, dz); }\n";

  private static final String LINE_FS =
      "precision mediump float;\n"
      + "uniform vec4 uColor; uniform float uRF; uniform vec4 uCamF; uniform float uCarpet; uniform float uTpr;\n"
      + "varying vec2 vPA; varying vec2 vU; varying float vL; varying float vW; varying float vNum;\n"
      + "varying float vRel; varying vec2 vAC; varying vec2 vE;\n"
      + FOOT
      + "void main() {\n"
      + "  float t = dot(vPA, vU), tc = clamp(t, 0.0, vL);\n"
      + "  vec2 g;\n"
      + "  if (uCarpet > 0.5 && vRel + tc < 0.0) {\n"
      // behind the car's place on the route: only the segment it lies on draws, the round cap at that place
      + "    if (vRel > 0.0 || vRel + vL < 0.0) discard;\n"
      + "    g = vPA + vAC;\n"
      + "  } else {\n"
      + "    g = vPA - vU * tc;\n"
      + "  }\n"
      + "  float d = length(g);\n"
      + "  vec2 n = g / max(d, 1e-3);\n"
      + "  float fp = length(vec2(n.x * vW / uCamF.x, dot(n, c2(vW, vNum))));\n"
      + "  float a = clamp((uRF - d) / max(fp, 1e-3) + 0.5, 0.0, 1.0);\n"
      + "  if (a <= 0.0) discard;\n"
      // P2: uTpr > 0 fades the alpha to zero over 1 / uTpr metres at each end of the piece (casing and shadow only)
      + "  if (uTpr > 0.0) a *= clamp(min(vE.x, vE.y) * uTpr, 0.0, 1.0);\n"
      + "  gl_FragColor = vec4(uColor.rgb, uColor.a * a);\n"
      + "}\n";

  // Road fill, cheaper per fragment (ROAD_FAST; false = the LINE_VS/LINE_FS above, unchanged).
  // The vertex shader does the footprint's slow part once per corner: vS = c1, the sideways slide per pixel (the
  // old FOOT's first term, a divide by w), and vIn2, the squared radius inside which the fragment is surely
  // opaque (uR - bound, where bound >= the pixel footprint fp at that corner: fp <= sqrt(A^2 + dz^2 (c1^2 + 1))).
  // Fragments inside it skip the normalise, the footprint and the divide (alpha is exactly 1 there, as before).
  // vW stays as it was (clip w is linear in the ground position, so it interpolates exactly).
  private static final String FAST_VS =
      "uniform mat4 uP; uniform vec4 uW; uniform vec4 uV; uniform vec4 uCam; uniform float uR; uniform vec4 uCut;\n"
      + "attribute vec4 aSeg; attribute vec3 aC; attribute vec2 aE;\n"
      + "varying vec2 vPA; varying vec2 vU; varying float vL; varying float vW; varying float vS; varying float vIn2;\n"
      + "varying float vRel; varying vec2 vAC; varying vec2 vE;\n"
      + "vec2 car(vec2 p) { return vec2(uW.x * p.x - uW.y * p.y + uW.z, uW.y * p.x + uW.x * p.y + uW.w); }\n"
      + "void main() {\n"
      + "  vec2 a = car(aSeg.xy), b = car(aSeg.zw), d = b - a;\n"
      + "  float l = length(d);\n"
      + "  vec2 u = l > 1e-5 ? d / l : vec2(1.0, 0.0);\n"
      + "  vec2 e = aC.y < 0.5 ? a : b;\n"
      + "  float w = abs(uCam.z * e.y + 1.0);\n"
      + "  float m = uR + 2.0 * (w / uCam.x + w * w * abs(uCam.w) * 2.0);\n"
      + "  vec2 p = e + u * (aC.y < 0.5 ? -m : m) + vec2(-u.y, u.x) * (aC.x * m);\n"
      + "  vPA = p - a; vU = u; vL = l;\n"
      + "  vRel = (aC.z - uCut.x) * uCut.y; vAC = a - uCut.zw;\n"
      // P2: metres from the piece's start and to its end at this corner (linear in the ground, so it interpolates exactly)
      + "  float al = dot(p - a, u); vE = vec2(aE.x + al, aE.y - al);\n"
      + "  vec4 c = uP * vec4(p, 0.0, 1.0);\n"
      + "  float num = uV.x * p.x + uV.y * p.y + uV.z;\n"
      + "  float dz = c.w * c.w * uCam.w;\n"
      + "  float c1 = (num / c.w * uCam.z - uCam.y) / uCam.x;\n"
      + "  float fa = c.w / uCam.x;\n"
      + "  float bound = sqrt(fa * fa + dz * dz * (c1 * c1 + 1.0));\n"
      // twice the margin the exact test needs (uR - d >= fp / 2), against the bound's interpolation error
      + "  float ri = max(uR - bound, 0.0);\n"
      + "  vW = c.w; vS = c1; vIn2 = ri * ri;\n"
      + "  gl_Position = c;\n"
      + "}\n";

  private static final String FAST_FS =
      "precision mediump float;\n"
      + "uniform vec4 uColor; uniform float uRF; uniform vec4 uCamF; uniform float uCarpet; uniform float uTpr;\n"
      + "varying vec2 vPA; varying vec2 vU; varying float vL; varying float vW; varying float vS; varying float vIn2;\n"
      + "varying float vRel; varying vec2 vAC; varying vec2 vE;\n"
      + "void main() {\n"
      + "  float t = dot(vPA, vU), tc = clamp(t, 0.0, vL);\n"
      + "  vec2 g;\n"
      + "  if (uCarpet > 0.5 && vRel + tc < 0.0) {\n"
      + "    if (vRel > 0.0 || vRel + vL < 0.0) discard;\n"
      + "    g = vPA + vAC;\n"
      + "  } else {\n"
      + "    g = vPA - vU * tc;\n"
      + "  }\n"
      + "  float d2 = dot(g, g);\n"
      // P2: the end taper (uTpr > 0 only on the casing and shadow passes), as LINE_FS
      + "  float tp = uTpr > 0.0 ? clamp(min(vE.x, vE.y) * uTpr, 0.0, 1.0) : 1.0;\n"
      + "  if (d2 < vIn2) {\n"
      + "    gl_FragColor = tp < 1.0 ? vec4(uColor.rgb, uColor.a * tp) : uColor;\n"
      + "  } else {\n"
      // edge: fp = |(n.x A, n.c2)| with n = g / dd, so (uRF - d) / fp = (uRF - d) * dd / |(g.x A, g.c2)| (no normalise)
      + "    float d = sqrt(d2), dd = max(d, 1e-3);\n"
      + "    float dz = vW * vW * uCamF.w;\n"
      + "    float len = length(vec2(g.x * vW / uCamF.x, dot(g, vec2(vS * dz, dz))));\n"
      + "    float a = clamp((uRF - d) * dd / max(len, 1e-3 * dd) + 0.5, 0.0, 1.0);\n"
      + "    if (a <= 0.0) discard;\n"
      + "    gl_FragColor = vec4(uColor.rgb, uColor.a * a * tp);\n"
      + "  }\n"
      + "}\n";

  // Branchless plain-road variant of FAST_VS/FAST_FS (no uCarpet, no uTpr, no vRel/vAC/vE) for the ~85-90% of road
  // passes that draw plain kerbs, surfaces, bridges, or traffic without carpet cut or end taper.
  private static final String FAST_PLAIN_VS =
      "uniform mat4 uP; uniform vec4 uW; uniform vec4 uV; uniform vec4 uCam; uniform float uR;\n"
      + "attribute vec4 aSeg; attribute vec3 aC;\n"
      + "varying vec2 vPA; varying vec2 vU; varying float vL; varying float vW; varying float vS; varying float vIn2;\n"
      + "vec2 car(vec2 p) { return vec2(uW.x * p.x - uW.y * p.y + uW.z, uW.y * p.x + uW.x * p.y + uW.w); }\n"
      + "void main() {\n"
      + "  vec2 a = car(aSeg.xy), b = car(aSeg.zw), d = b - a;\n"
      + "  float l = length(d);\n"
      + "  vec2 u = l > 1e-5 ? d / l : vec2(1.0, 0.0);\n"
      + "  vec2 e = aC.y < 0.5 ? a : b;\n"
      + "  float w = abs(uCam.z * e.y + 1.0);\n"
      + "  float m = uR + 2.0 * (w / uCam.x + w * w * abs(uCam.w) * 2.0);\n"
      + "  vec2 p = e + u * (aC.y < 0.5 ? -m : m) + vec2(-u.y, u.x) * (aC.x * m);\n"
      + "  vPA = p - a; vU = u; vL = l;\n"
      + "  vec4 c = uP * vec4(p, 0.0, 1.0);\n"
      + "  float num = uV.x * p.x + uV.y * p.y + uV.z;\n"
      + "  float dz = c.w * c.w * uCam.w;\n"
      + "  float c1 = (num / c.w * uCam.z - uCam.y) / uCam.x;\n"
      + "  float fa = c.w / uCam.x;\n"
      + "  float bound = sqrt(fa * fa + dz * dz * (c1 * c1 + 1.0));\n"
      + "  float ri = max(uR - bound, 0.0);\n"
      + "  vW = c.w; vS = c1; vIn2 = ri * ri;\n"
      + "  gl_Position = c;\n"
      + "}\n";

  private static final String FAST_PLAIN_FS =
      "precision mediump float;\n"
      + "uniform vec4 uColor; uniform float uRF; uniform vec4 uCamF;\n"
      + "varying vec2 vPA; varying vec2 vU; varying float vL; varying float vW; varying float vS; varying float vIn2;\n"
      + "void main() {\n"
      + "  float tc = clamp(dot(vPA, vU), 0.0, vL);\n"
      + "  vec2 g = vPA - vU * tc;\n"
      + "  float d2 = dot(g, g);\n"
      + "  if (d2 < vIn2) {\n"
      + "    gl_FragColor = uColor;\n"
      + "  } else {\n"
      + "    float d = sqrt(d2), dd = max(d, 1e-3);\n"
      + "    float dz = vW * vW * uCamF.w;\n"
      + "    float len = length(vec2(g.x * vW / uCamF.x, dot(g, vec2(vS * dz, dz))));\n"
      + "    float a = clamp((uRF - d) * dd / max(len, 1e-3 * dd) + 0.5, 0.0, 1.0);\n"
      + "    if (a <= 0.0) discard;\n"
      + "    gl_FragColor = vec4(uColor.rgb, uColor.a * a);\n"
      + "  }\n"
      + "}\n";

  private static final boolean ROAD_FAST = true;

  private static final String GRID_VS =
      "uniform mat4 uP; uniform vec4 uV; uniform vec4 uRot;\n"
      + "attribute vec2 aP;\n"
      + "varying vec2 vG; varying float vW; varying float vNum;\n"
      + "void main() {\n"
      + "  vG = vec2(aP.x * uRot.x + aP.y * uRot.y + uRot.z, -aP.x * uRot.y + aP.y * uRot.x + uRot.w);\n"
      + "  vec4 c = uP * vec4(aP, 0.0, 1.0);\n"
      + "  vW = c.w; vNum = uV.x * aP.x + uV.y * aP.y + uV.z;\n"
      + "  gl_Position = c;\n"
      + "}\n";

  // a one-pixel line where the view's unsmoothed hairline grid falls: within half a pixel along the steeper axis
  private static final String GRID_FS =
      "precision mediump float;\n"
      + "uniform vec4 uColor; uniform vec4 uCamF; uniform vec4 uRotF; uniform float uStep;\n"
      + "varying vec2 vG; varying float vW; varying float vNum;\n"
      + FOOT
      + "float px(vec2 n, vec2 a, vec2 b) { return max(abs(dot(n, a)), abs(dot(n, b))); }\n"
      + "void main() {\n"
      + "  vec2 a = vec2(vW / uCamF.x, 0.0), b = c2(vW, vNum);\n"
      + "  float h = 0.5 * uStep;\n"
      + "  float de = abs(mod(vG.x + h, uStep) - h), dn = abs(mod(vG.y + h, uStep) - h);\n"
      + "  if (de >= 0.5 * px(vec2(uRotF.x, uRotF.y), a, b) && dn >= 0.5 * px(vec2(-uRotF.y, uRotF.x), a, b)) discard;\n"
      + "  gl_FragColor = uColor;\n"
      + "}\n";

  // the grid as GL_LINES: a constant colour, so fragment work is paid only on the lines' own pixels
  private static final String GRID_LN_VS =
      "uniform mat4 uP;\n"
      + "attribute vec2 aP;\n"
      + "void main() { gl_Position = uP * vec4(aP, 0.0, 1.0); }\n";

  private static final String GRID_LN_FS =
      "precision mediump float;\n"
      + "uniform vec4 uColor;\n"
      + "void main() { gl_FragColor = uColor; }\n";

  // true: the grid is drawn as 1 px GL_LINES built on the CPU each frame (GRID_MAX lines at most); false: the old
  // full-box quad with the per-pixel GRID_FS, kept for an A/B drive
  private static final boolean GRID_LINES = true;
  // far above what the box can hold: 50 display metres apart over a 670 x 230 box is 15 lines a way at worst
  private static final int GRID_MAX = 64;
  private final FloatBuffer gridBuf = ByteBuffer.allocateDirect(GRID_MAX * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
  private final float[] gridTmp = new float[GRID_MAX * 4];
  private int gridVbo;

  // a fade in screen pixels: the rectangle uRect, its alpha from uA.x to uA.y at uA.w and on to uA.z, across (uAxis 0)
  // or down (1), as the view's LinearGradient with three stops; the colour the same at all three
  private static final String FADE_VS =
      "uniform vec4 uRect; uniform vec2 uSize; uniform float uAxis;\n"
      + "attribute vec2 aP;\n"
      + "varying float vT;\n"
      + "void main() {\n"
      + "  vec2 p = mix(uRect.xy, uRect.zw, aP);\n"
      + "  vT = uAxis < 0.5 ? aP.x : aP.y;\n"
      + "  gl_Position = vec4(p.x / uSize.x * 2.0 - 1.0, 1.0 - p.y / uSize.y * 2.0, 0.0, 1.0);\n"
      + "}\n";

  private static final String FADE_FS =
      "precision mediump float;\n"
      + "uniform vec4 uA; uniform vec3 uRgb;\n"
      + "varying float vT;\n"
      + "void main() {\n"
      + "  float a = vT < uA.w ? mix(uA.x, uA.y, vT / uA.w) : mix(uA.y, uA.z, (vT - uA.w) / (1.0 - uA.w));\n"
      + "  gl_FragColor = vec4(uRgb, a);\n"
      + "}\n";

  private static final String TEXT_VS =
      "uniform vec4 uRect; uniform vec2 uSize; uniform vec4 uUV;\n"
      + "attribute vec2 aP;\n"
      + "varying vec2 vUV;\n"
      + "void main() {\n"
      + "  vec2 p = mix(uRect.xy, uRect.zw, aP);\n"
      + "  vUV = mix(uUV.xy, uUV.zw, aP);\n"
      + "  gl_Position = vec4(p.x / uSize.x * 2.0 - 1.0, 1.0 - p.y / uSize.y * 2.0, 0.0, 1.0);\n"
      + "}\n";

  private static final String TEXT_FS =
      "precision mediump float;\n"
      + "uniform sampler2D uTex;\n"
      + "varying vec2 vUV;\n"
      + "void main() {\n"
      + "  gl_FragColor = texture2D(uTex, vUV);\n"
      + "}\n";

  // Render scale (A/B): the GL buffer is SCALE x the view's size (SurfaceHolder.setFixedSize) and the compositor
  // stretches it to the view. 1f is today's behaviour exactly: no setFixedSize, no scaling below.
  private static final float SCALE = 0.75f;
  // Opaque surface (A/B): EGL config without alpha and holder format RGBX_8888 to save ~25% framebuffer bandwidth on
  // Tegra 3. The layer's alpha is always 1 (glBlendFuncSeparate ZERO/ONE keeps it), and initEgl/setSurface fall back
  // automatically to RGBA8888 when no RGBX config or window surface exists.
  private static final boolean OPAQUE = true;

  private final MapView map;
  private volatile int viewW, viewH;  // the view's size (UI thread writes, GL thread reads)
  private int fixedW, fixedH;  // the size last asked of setFixedSize, UI thread
  private boolean opaqueNow = OPAQUE;  // GL thread (and ctor), cleared by the fallback
  private final float[] v = MapView.cameraValues();  // the frame's camera (MapView.Frame.cam), GL thread
  private final Object lock = new Object();

  // handed over under lock: the surface and pokes from the UI thread
  private SurfaceHolder holder, glHolder;
  private boolean poked, threadStarted;
  private long glSum, glCount;
  // the time from one moving frame to the next, for the log: 1 ms buckets, the last one everything longer
  private final int[] gaps = new int[200];
  private long gapSum, gapCount, gapMax;

  private volatile boolean ready, failed, quit;

  // GL thread only
  private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
  private EGLConfig cfg;
  private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
  private EGLSurface surf = EGL14.EGL_NO_SURFACE;
  private int line, linePlain, grid, fade, text, vbo, ibo, quad, unit, tex;
  private int lP, lW, lV, lCamF, lRF, lCam, lR, lCut, lColor, lCarpet, lTpr, lSeg, lC, lE;
  private int lpP, lpW, lpV, lpCamF, lpRF, lpCam, lpR, lpColor, lpSeg, lpC;
  private boolean usePlain;
  private int gP, gV, gRot, gCam, gRotF, gCamF, gColor, gStep, gA;
  private int fRect, fSize, fAxis, fA, fRgb, fP;
  private int tRect, tSize, tUV, tTex, tP;
  private Bitmap atlas;
  private Canvas atlasCanvas;
  private TextPaint[] paints;
  private final String[] atlasText = new String[ATLAS_H / ROW];
  private final float[] lq = new float[2];
  // the traffic signal and stop icons: their sprites' texture, and this frame's choice and places (MapView.placeSignals)
  private int sigTex;
  private final Signals.Choice sigChoice = new Signals.Choice();
  private final float[] sigQ = new float[2], sigXY = new float[2 * Signals.MAX];
  private final int[] sigSprite = new int[Signals.MAX];
  private GlClose close;  // null when its program did not build
  private MapView.Scene glScene;  // the scene vbo holds, and the one drawn
  private GlCull cur;              // its pieces and their cull
  private GlCull pend;             // packed, being sent into back from byte pendOff
  private int back, pendOff;
  private MapView.Scene asked;     // the last scene the packer was asked for
  private final MapView.Frame glFrame = new MapView.Frame();
  // adaptive frame cap (Perf.Pace), the GC hint, and the band of road simplification the scene is packed at
  private final Perf.Pace pace = new Perf.Pace();
  private final Perf.GcWatch gcWatch = new Perf.GcWatch();
  private long lastCostNs, gcCount0 = -2, gcAlloc0;
  private volatile int dpBand;   // Perf.DpBand's state, GL thread writes, the packer reads when it starts a scene
  private long repackAt;
  private int repacks, askedBand;

  // The scene on screen packed again, at a different Douglas-Peucker band: the zoom has crossed a boundary (with
  // Perf.DpBand's margin), the last ask was at another band, and the last ask was MIN_REPACK_MS ago or more.
  private boolean bandRepack(MapView.Scene s) {
    return s == glScene && cur != null && askedBand != dpBand && SystemClock.uptimeMillis() - repackAt >= Perf.DpBand.MIN_REPACK_MS;
  }
  private final int[] surfSize = new int[2];
  // handed between the GL thread and the packer under packLock: the scene to pack, the result, and bytes, which is
  // the packer's from an ask until the GL thread has sent the last slice
  private final Object packLock = new Object();
  private MapView.Scene packAsk;
  private GlCull packDone;
  private boolean packBusy, packStarted;
  private ByteBuffer bytes;
  private boolean checkNext;
  private final float[] proj = new float[16];

  // Where a moving frame's time goes (Peter 2026-10-31: 32-43 ms a frame and 233-378 ms worst while driving, 10-12 ms
  // standing), logged every PARTS_MS. GL calls only queue work, so the GPU's own time shows up where the driver
  // blocks: mostly the swap. Each part() closes the stage since the last mark; primitives only, nothing allocated.
  private static final int P_LOCK = 0, P_CAMERA = 1, P_UPLOAD = 2, P_CLEAR = 3, P_GRID = 4, P_CULL = 5, P_ROADS = 6,
      P_CARPET = 7, P_FADE = 8, P_LABELS = 9, P_ATLAS = 10, P_SWAP = 11, P_SLEEP = 12, PARTS = 13;
  private static final String[] PART_NAMES = {"lock", "camera", "upload", "clear", "grid", "cull", "roads", "carpet",
                                              "fade", "labels", "atlas", "swap", "sleep"};
  private static final long PARTS_MS = 10000, SLOW_NS = 100000000L;
  private final long[] partNow = new long[PARTS], partSum = new long[PARTS], partMax = new long[PARTS];
  private final int[] slowTop = new int[PARTS];
  private long partMark, partsFrom;
  private int partFrames, slowFrames, atlasUploads, sceneUploads;

  GlRoads(Context context, MapView map) {
    super(context);
    this.map = map;
    NativeNeon.ensureLoaded(context);
    NativeFeedRs.ensureLoaded(context);
    if (NativeNeon.isAvailable() && GlCull.nativeOps == null) {
      GlCull.nativeOps = NativeNeon.glCullOps();
      Xlog.log("aaroad: GlCull NEON active (" + NativeNeon.getProbe() + ")");
    }
    if (NativeFeedRs.isAvailable() && FreeView.nativeOps == null) {
      FreeView.nativeOps = NativeFeedRs.simplifyOps();
      Xlog.log("aaroad: FreeView.simplify Rust active (" + NativeFeedRs.getProbe() + ")");
    }
    getHolder().setFormat(OPAQUE ? PixelFormat.RGBX_8888 : PixelFormat.RGBA_8888);
    getHolder().addCallback(this);
    setVisibility(INVISIBLE);  // shown with the map; INVISIBLE leaves no hole in the window
  }

  // ---- MapView.Roads, on the UI thread

  @Override
  public boolean ready() {
    return ready && !failed;
  }

  @Override
  public void poke() {
    synchronized (lock) {
      poked = true;
      lock.notifyAll();
    }
  }

  // GL ms a frame, and while moving the frame rate, the longest gap between frames and the 95th percentile one.
  @Override
  public String takeStats() {
    synchronized (lock) {
      String out = "gl " + (glCount > 0 ? Math.round(glSum / 1e6 / glCount) : -1) + " ms";
      if (gapCount > 0) {
        long p95 = 0;
        for (long n = 0; p95 < gaps.length - 1 && (n += gaps[(int) p95]) < 0.95 * gapCount; ) p95++;
        out += String.format(java.util.Locale.US, ", %.1f fps, worst %d ms, p95 %d ms", 1000.0 * gapCount / gapSum,
            gapMax, p95);
      } else {
        out += ", no moving frames";
      }
      glSum = 0;
      glCount = 0;
      java.util.Arrays.fill(gaps, 0);
      gapSum = 0;
      gapCount = 0;
      gapMax = 0;
      return out;
    }
  }

  @Override
  public void setShown(boolean on) {
    setVisibility(on && !failed ? VISIBLE : INVISIBLE);
  }

  // The meter page is re-created several times a day (Peter's drive 2026-11-06: 6 old aaroad-gl/aaroad-pack pairs
  // found still alive in the meter process); without this the old threads sit in their wait loops forever and keep
  // their EGL context alive.
  @Override
  protected void onDetachedFromWindow() {
    synchronized (lock) {
      quit = true;
      lock.notifyAll();
    }
    synchronized (packLock) {
      packLock.notifyAll();
    }
    super.onDetachedFromWindow();
  }

  // The same view can be attached again later. Lets the GL thread start fresh on the next surfaceCreated.
  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    synchronized (lock) {
      quit = false;
    }
  }

  // The buffer follows the view's size at SCALE. setFixedSize is asked only when the wanted size changes, so the
  // surfaceChanged it causes (which does not change the view's size) cannot start it again.
  @Override
  protected void onSizeChanged(int w, int h, int ow, int oh) {
    super.onSizeChanged(w, h, ow, oh);
    viewW = w;
    viewH = h;
    if (SCALE != 1f && w > 0 && h > 0) {
      int bw = Math.max(1, Math.round(w * SCALE)), bh = Math.max(1, Math.round(h * SCALE));
      if (bw != fixedW || bh != fixedH) {
        fixedW = bw;
        fixedH = bh;
        getHolder().setFixedSize(bw, bh);
      }
    }
  }

  // ---- the surface, on the UI thread

  @Override
  public void surfaceCreated(SurfaceHolder h) {
    synchronized (lock) {
      holder = h;
      if (!threadStarted && !failed) {
        threadStarted = true;
        Thread t = new Thread(this, "aaroad-gl");
        t.setDaemon(true);
        t.start();
      }
      lock.notifyAll();
    }
  }

  @Override
  public void surfaceChanged(SurfaceHolder h, int format, int w, int hgt) {
    poke();
  }

  // The surface may not outlive this call: wait for the GL thread to let go of it, a second at most.
  @Override
  public void surfaceDestroyed(SurfaceHolder h) {
    synchronized (lock) {
      holder = null;
      lock.notifyAll();
      long end = SystemClock.uptimeMillis() + 1000;
      try {
        for (long left; glHolder != null && !failed && (left = end - SystemClock.uptimeMillis()) > 0; ) lock.wait(left);
      } catch (InterruptedException ignored) {
      }
    }
  }

  // ---- the GL thread

  @Override
  public void run() {
    try {
      String why = initEgl();
      if (why != null) {
        fail(why);
        return;
      }
      long next = 0, last = 0;
      boolean idle = false;
      while (!failed && !quit) {
        SurfaceHolder h;
        java.util.Arrays.fill(partNow, 0);
        partMark = System.nanoTime();
        synchronized (lock) {
          part(P_LOCK);  // takeStats and surfaceDestroyed hold it on the UI thread
          // until the next frame is due, the surface changes, or, while idle, a poke
          while (holder == glHolder && !quit) {
            if (glHolder == null) {
              lock.wait();
              continue;
            }
            long left = next - SystemClock.uptimeMillis();
            if (left <= 0 || (idle && poked)) break;
            lock.wait(left);
          }
          h = holder;
          poked = false;
        }
        if (quit) break;
        part(P_SLEEP);
        if (h != glHolder) {
          why = setSurface(h);
          if (why != null) {
            fail(why);
            return;
          }
          next = 0;
          last = 0;
          continue;
        }
        long start = SystemClock.uptimeMillis();
        map.kickTick(start);
        map.rebuildTick(start);  // a UI stall must not stop the scene being rebuilt (MapView.rebuildTick)
        MapView.Scene newest = map.scene();
        if (newest == null) {
          idle = true;
          next = start + IDLE_MS;
          continue;
        }
        part(P_CAMERA);
        why = stepUpload(newest);
        if (why != null) {
          fail(why);
          return;
        }
        part(P_UPLOAD);
        MapView.Scene s = glScene;  // the scene on the GPU, until the newest is all there
        if (s == null) {
          // packing the first scene: the view draws the roads meanwhile; the packer pokes when done
          idle = true;
          next = start + IDLE_MS;
          continue;
        }
        MapView.Frame f = glFrame;
        // frame() is synchronized on the view, which onDraw also calls; taken here first so the wait is seen apart
        synchronized (map) {
          part(P_LOCK);
          map.frame(s, start, f);
        }
        part(P_CAMERA);
        why = drawFrame(s, f);
        if (why != null) {
          fail(why);
          return;
        }
        boolean counted = last > 0 && !idle;  // the frames the gaps count: after a frame's sleep, not an idle one
        if (counted) {
          long gap = start - last;
          synchronized (lock) {
            part(P_LOCK);
            gaps[(int) Math.min(gap, gaps.length - 1)]++;
            gapSum += gap;
            gapCount++;
            gapMax = Math.max(gapMax, gap);
          }
        }
        part(P_LOCK);
        if (counted) addParts();
        last = start;
        idle = !f.moving && f.settled && pend == null;
        dpBand = Perf.DpBand.next(dpBand, f.ik);
        Runtime rt = Runtime.getRuntime();
        gcWatch.sample(rt.totalMemory() - rt.freeMemory());
        // adaptive cap: the 1 s average of draw + swap decides 33 or 42 ms; a late frame is not followed at once but
        // MIN_GAP_MS later at least, so the UI thread gets CPU between frames
        if (idle) pace.rest();
        else pace.frame(SystemClock.uptimeMillis(), lastCostNs / 1e6);
        next = idle ? start + IDLE_MS : pace.next(start, SystemClock.uptimeMillis());
        logParts(start);  // after next is set, so its own time comes out of the coming sleep
      }
      if (!failed) quitExit();  // every fail() path returns, so only quit gets here; quit may already be cleared again
    } catch (Throwable t) {
      fail(String.valueOf(t));
    }
  }

  // Lets go of this context the same way fail() does, but without eglTerminate, failed, or map.gpu = null: the
  // view may be attached again and start a fresh GL thread. Everything the dead context built (programs, buffers,
  // textures, the cached scene) is cleared so a later run() rebuilds it rather than reusing stale ids.
  private void quitExit() {
    try {
      if (dpy != EGL14.EGL_NO_DISPLAY) {
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
        if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
        surf = EGL14.EGL_NO_SURFACE;
        ctx = EGL14.EGL_NO_CONTEXT;
      }
      line = linePlain = grid = fade = text = vbo = ibo = quad = unit = tex = sigTex = back = gridVbo = 0;
      close = null;
      if (cur != null) { cur.close(); cur = null; }
      if (pend != null) { pend.close(); pend = null; }
      pendOff = 0;
      glScene = null;
      asked = null;
      checkNext = false;
      if (atlas != null) {
        atlas.recycle();
        atlas = null;
      }
      atlasCanvas = null;
      paints = null;
      java.util.Arrays.fill(atlasText, null);
      synchronized (packLock) {
        packAsk = null;
        if (packDone != null) { packDone.close(); packDone = null; }
      }
      MapView.say("aaroad: gpu roads stopped: view detached");
    } finally {
      synchronized (lock) {
        glHolder = null;
        threadStarted = false;
        ready = false;
        // attached again and given a surface while this thread was on its way out: start the next one now
        if (!quit && holder != null && !failed) {
          threadStarted = true;
          Thread t = new Thread(this, "aaroad-gl");
          t.setDaemon(true);
          t.start();
        }
        lock.notifyAll();
      }
    }
  }

  private String initEgl() {
    dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    int[] ver = new int[2];
    if (dpy == null || dpy == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return "no EGL display";
    if (!chooseConfig(opaqueNow) && !(opaqueNow && fallBackToRgba() && chooseConfig(false))) return "no GLES2 RGBA8888 window config";
    ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
    if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) return "no GLES2 context, egl error 0x" + Integer.toHexString(EGL14.eglGetError());
    return null;
  }

  private boolean chooseConfig(boolean opaque) {
    int[] attrs = {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                   EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                   EGL14.EGL_ALPHA_SIZE, opaque ? 0 : 8, EGL14.EGL_NONE};
    EGLConfig[] c = new EGLConfig[1];
    int[] n = new int[1];
    if (!EGL14.eglChooseConfig(dpy, attrs, 0, c, 0, 1, n, 0) || n[0] < 1) return false;
    cfg = c[0];
    return true;
  }

  // The opaque request failed: back to RGBA8888, the holder's format too (asked from the UI thread).
  private boolean fallBackToRgba() {
    opaqueNow = false;
    MapView.say("aaroad: opaque GL surface unavailable, RGBA8888");
    post(new Runnable() {
      @Override
      public void run() {
        getHolder().setFormat(PixelFormat.RGBA_8888);
      }
    });
    return true;
  }

  // Lets go of the old surface (the context keeps the buffers and programs) and takes the new one, if any.
  private String setSurface(SurfaceHolder h) {
    if (ready) {
      ready = false;
      invalidateMap();  // the view draws the roads again until this layer has drawn on the new surface
    }
    if (surf != EGL14.EGL_NO_SURFACE) {
      EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
      EGL14.eglDestroySurface(dpy, surf);
      surf = EGL14.EGL_NO_SURFACE;
    }
    String why = null;
    if (h != null) {
      surf = EGL14.eglCreateWindowSurface(dpy, cfg, h, new int[] {EGL14.EGL_NONE}, 0);
      if ((surf == null || surf == EGL14.EGL_NO_SURFACE) && opaqueNow && line == 0) {
        // nothing built on this context yet: make an RGBA one and try the same holder again
        fallBackToRgba();
        EGL14.eglDestroyContext(dpy, ctx);
        if (chooseConfig(false)) {
          ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
              new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
          if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) surf = EGL14.eglCreateWindowSurface(dpy, cfg, h, new int[] {EGL14.EGL_NONE}, 0);
        }
      }
      if (surf == null || surf == EGL14.EGL_NO_SURFACE) {
        surf = EGL14.EGL_NO_SURFACE;
        why = "no window surface, egl error 0x" + Integer.toHexString(EGL14.eglGetError());
      } else if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
        why = "makeCurrent failed, egl error 0x" + Integer.toHexString(EGL14.eglGetError());
      } else if (line == 0) {
        why = setupGl();
      }
      checkNext = true;
    }
    synchronized (lock) {
      glHolder = why == null ? h : null;
      lock.notifyAll();
    }
    return why;
  }

  private String setupGl() {
    line = ROAD_FAST ? GlProbe.program(FAST_VS, FAST_FS) : GlProbe.program(LINE_VS, LINE_FS);
    linePlain = ROAD_FAST ? GlProbe.program(FAST_PLAIN_VS, FAST_PLAIN_FS) : 0;
    grid = GRID_LINES ? GlProbe.program(GRID_LN_VS, GRID_LN_FS) : GlProbe.program(GRID_VS, GRID_FS);
    fade = GlProbe.program(FADE_VS, FADE_FS);
    text = GlProbe.program(TEXT_VS, TEXT_FS);
    if (line == 0 || grid == 0 || fade == 0 || text == 0) return "shader compile failed";
    lP = GLES20.glGetUniformLocation(line, "uP");
    lW = GLES20.glGetUniformLocation(line, "uW");
    lV = GLES20.glGetUniformLocation(line, "uV");
    lCam = GLES20.glGetUniformLocation(line, "uCam");
    lR = GLES20.glGetUniformLocation(line, "uR");
    lCamF = GLES20.glGetUniformLocation(line, "uCamF");
    lRF = GLES20.glGetUniformLocation(line, "uRF");
    lCut = GLES20.glGetUniformLocation(line, "uCut");
    lColor = GLES20.glGetUniformLocation(line, "uColor");
    lCarpet = GLES20.glGetUniformLocation(line, "uCarpet");
    lTpr = GLES20.glGetUniformLocation(line, "uTpr");
    lSeg = GLES20.glGetAttribLocation(line, "aSeg");
    lC = GLES20.glGetAttribLocation(line, "aC");
    lE = GLES20.glGetAttribLocation(line, "aE");
    if (linePlain != 0) {
      lpP = GLES20.glGetUniformLocation(linePlain, "uP");
      lpW = GLES20.glGetUniformLocation(linePlain, "uW");
      lpV = GLES20.glGetUniformLocation(linePlain, "uV");
      lpCam = GLES20.glGetUniformLocation(linePlain, "uCam");
      lpR = GLES20.glGetUniformLocation(linePlain, "uR");
      lpCamF = GLES20.glGetUniformLocation(linePlain, "uCamF");
      lpRF = GLES20.glGetUniformLocation(linePlain, "uRF");
      lpColor = GLES20.glGetUniformLocation(linePlain, "uColor");
      lpSeg = GLES20.glGetAttribLocation(linePlain, "aSeg");
      lpC = GLES20.glGetAttribLocation(linePlain, "aC");
      if (lpSeg < 0 || lpC < 0) linePlain = 0;
    }
    gP = GLES20.glGetUniformLocation(grid, "uP");
    gV = GLES20.glGetUniformLocation(grid, "uV");
    gRot = GLES20.glGetUniformLocation(grid, "uRot");
    gCam = GLES20.glGetUniformLocation(grid, "uCam");
    gRotF = GLES20.glGetUniformLocation(grid, "uRotF");
    gCamF = GLES20.glGetUniformLocation(grid, "uCamF");
    gColor = GLES20.glGetUniformLocation(grid, "uColor");
    gStep = GLES20.glGetUniformLocation(grid, "uStep");
    gA = GLES20.glGetAttribLocation(grid, "aP");
    fRect = GLES20.glGetUniformLocation(fade, "uRect");
    fSize = GLES20.glGetUniformLocation(fade, "uSize");
    fAxis = GLES20.glGetUniformLocation(fade, "uAxis");
    fA = GLES20.glGetUniformLocation(fade, "uA");
    fRgb = GLES20.glGetUniformLocation(fade, "uRgb");
    fP = GLES20.glGetAttribLocation(fade, "aP");
    tRect = GLES20.glGetUniformLocation(text, "uRect");
    tSize = GLES20.glGetUniformLocation(text, "uSize");
    tUV = GLES20.glGetUniformLocation(text, "uUV");
    tTex = GLES20.glGetUniformLocation(text, "uTex");
    tP = GLES20.glGetAttribLocation(text, "aP");
    if (lSeg < 0 || lC < 0 || lE < 0 || gA < 0 || fP < 0 || tP < 0) return "shader attributes missing";
    // the labels' texture: texels laid one to one on screen pixels, so nearest. At a render scale below 1 the quad is
    // drawn at SCALE x its texel size, and nearest would drop texel rows and columns (the halo and the fill then
    // fall apart and a label looks drawn twice, 2026-12-07), so it is filtered linearly there.
    int[] t = new int[1];
    GLES20.glGenTextures(1, t, 0);
    tex = t[0];
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
    int labelFilter = SCALE != 1f ? GLES20.GL_LINEAR : GLES20.GL_NEAREST;
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, labelFilter);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, labelFilter);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    // the signal icons' sprites, drawn once by the view's own routine (SignalIcon.draw) and laid one texel to a pixel
    GLES20.glGenTextures(1, t, 0);
    sigTex = t[0];
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sigTex);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    Bitmap sprites = signalSprites();
    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, sprites, 0);
    sprites.recycle();
    int[] b = new int[6];
    GLES20.glGenBuffers(6, b, 0);
    gridVbo = b[5];
    ibo = b[0];
    quad = b[1];
    vbo = b[2];
    unit = b[3];
    back = b[4];
    // every quad's two triangles, the same for all: corners 0 1 2 and 2 1 3
    ByteBuffer ib = ByteBuffer.allocateDirect(MAX_QUADS * 12).order(ByteOrder.nativeOrder());
    for (int q = 0; q < MAX_QUADS; q++) {
      int i = 4 * q;
      ib.putShort((short) i).putShort((short) (i + 1)).putShort((short) (i + 2));
      ib.putShort((short) (i + 2)).putShort((short) (i + 1)).putShort((short) (i + 3));
    }
    ib.position(0);
    GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ibo);
    GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, MAX_QUADS * 12, ib, GLES20.GL_STATIC_DRAW);
    // the grid's quad: the box the view clips its grid to, in the car's frame
    float[] box = {MapView.BOX_X0, MapView.BOX_Z0, MapView.BOX_X1, MapView.BOX_Z0, MapView.BOX_X0, MapView.BOX_Z1,
                   MapView.BOX_X1, MapView.BOX_Z1};
    FloatBuffer fb = ByteBuffer.allocateDirect(box.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    fb.put(box).position(0);
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quad);
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, box.length * 4, fb, GLES20.GL_STATIC_DRAW);
    // the fades' quad: the unit square, stretched over each rectangle
    fb = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
    fb.put(new float[] {0, 0, 1, 0, 0, 1, 1, 1}).position(0);
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, unit);
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 32, fb, GLES20.GL_STATIC_DRAW);
    int err = GLES20.glGetError();
    if (err != GLES20.GL_NO_ERROR) return "gl error 0x" + Integer.toHexString(err) + " in setup";
    // the close-up look (GlClose): if its program does not build, the map draws without it rather than failing
    close = new GlClose();
    if (!close.setup()) {
      Xlog.log("aaroad: close-up program failed; drawing without it");
      close = null;
    }
    GLES20.glGetError();
    return null;
  }

  // A new scene's quads: asks the packer for them, then sends them into back a slice a frame (all at once while there
  // is nothing on screen to keep moving), then draws from back. The scene drawn until then stays glScene, so the frame
  // is made for it. s is the view's newest scene.
  private String stepUpload(MapView.Scene s) {
    if (pend == null) {
      synchronized (packLock) {
        if (packDone != null) {
          pend = packDone;
          packDone = null;
          pendOff = 0;
        } else if (s != null && ((s != glScene && s != asked) || bandRepack(s)) && !packBusy) {
          if (s == glScene) repacks++;
          asked = s;
          askedBand = dpBand;
          repackAt = SystemClock.uptimeMillis();
          packAsk = s;
          packBusy = true;
          if (!packStarted) {
            packStarted = true;
            Thread t = new Thread(new Runnable() {
              @Override
              public void run() {
                packLoop();
              }
            }, "aaroad-pack");
            t.setDaemon(true);
            t.start();
          }
          packLock.notifyAll();
        }
      }
      if (pend == null) return null;
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, back);
      GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, Math.max(pend.bytes(), 4), null, GLES20.GL_STATIC_DRAW);
    }
    int size = pend.bytes();
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, back);
    do {
      int n = Math.min(SLICE, size - pendOff);
      if (n > 0) {
        bytes.position(pendOff);
        GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, pendOff, n, bytes);
      }
      pendOff += n;
    } while (pendOff < size && cur == null);
    if (pendOff < size) return null;
    bytes.position(0);
    int err = GLES20.glGetError();
    if (err != GLES20.GL_NO_ERROR) return "gl error 0x" + Integer.toHexString(err) + " uploading " + pend.segs + " segments";
    int was = vbo;
    vbo = back;
    back = was;
    // the old scene's storage let go now, not at the next upload; the driver keeps it while a frame still reads it
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, back);
    GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 4, null, GLES20.GL_STATIC_DRAW);
    GlCull oldCur = cur;
    cur = pend;
    if (oldCur != null && oldCur != cur) oldCur.close();
    tickLog = 0;  // the new scene's cull counts start from zero
    forcedLog = framesLog = rebuildLog = 0;
    glScene = (MapView.Scene) pend.scene;
    pend = null;
    synchronized (packLock) {
      packBusy = false;  // bytes is the packer's again
    }
    sceneUploads++;
    checkNext = true;
    return null;
  }

  // The packer: each asked scene's pieces, in the order the view draws them, into bytes. With a route the view draws
  // the roads along it (stubs), without one the roads around the car.
  private void packLoop() {
    float[] tmp = new float[4096 / (4 * GlCull.FLOATS) * 4 * GlCull.FLOATS];
    while (!failed) {
      MapView.Scene s;
      ByteBuffer b;
      synchronized (packLock) {
        while (packAsk == null && !quit) {
          try {
            packLock.wait();
          } catch (InterruptedException e) {
            return;
          }
        }
        if (quit) {
          packStarted = false;
          packBusy = false;
          return;
        }
        s = packAsk;
        packAsk = null;
        b = bytes;
      }
      GlCull g = null;
      try {
        MapView.Chunks roads = s.route.length > 0 ? s.stubsChunks : s.roadsChunks;
        MapView.Chunks route = s.routeChunks;
        // a stub/road piece's own class, offset into the dimmed half (Part B, Peter 2026-11-08, MapView.Chunks.dim)
        // when it is the untaken branch of a split -- same offset trick as level below, mirroring pieces() on the
        // software path.
        int[] rcls = new int[roads.cls.length];
        for (int i = 0; i < rcls.length; i++) {
          rcls[i] = roads.cls[i] + (i < roads.dim.length && roads.dim[i] != 0 ? MapView.DIM_OFF : 0)
              + (i < roads.one.length && roads.one[i] != 0 ? MapView.OW_OFF : 0);  // one-way: its own group, ONEWAY_K of the width
        }
        // the roads (not the route) simplified for the zoom band the scene is packed at; the scene's own runs, which
        // Snap reads, are untouched -- only the copy GlCull packs. The boxes stay the originals (a superset).
        // the live traffic lines ride along as road pieces of their own groups (TRAFFIC + TrafficLayer group)
        MapView.Chunks tc = s.trafficChunks;
        int nr = roads.pts.length, nt = tc.pts.length;
        float[][] allPts = new float[nr + nt][], allBox = new float[nr + nt][];
        float[] allAt = new float[nr + nt];
        int[] allCls = new int[nr + nt];
        System.arraycopy(roads.pts, 0, allPts, 0, nr);
        System.arraycopy(roads.box, 0, allBox, 0, nr);
        System.arraycopy(roads.at, 0, allAt, 0, nr);
        System.arraycopy(rcls, 0, allCls, 0, nr);
        for (int i = 0; i < nt; i++) {
          allPts[nr + i] = tc.pts[i];
          allBox[nr + i] = tc.box[i];
          allAt[nr + i] = tc.at[i];
          allCls[nr + i] = TRAFFIC + tc.cls[i];
        }
        int band = dpBand;
        double tol = Perf.DpBand.tolerance(band);
        float[][] rpts = allPts;
        if (tol > 0) {
          rpts = new float[allPts.length][];
          for (int i = 0; i < rpts.length; i++) {
            float[] p = allPts[i];
            rpts[i] = p.length > 4 ? FreeView.simplify(p, p.length / 2, tol) : p;
          }
        }
        int[] level = new int[route.cls.length];  // a route piece's cls is its traffic, 0 to 4 (MapView.chunks)
        // group LEVELS..2*LEVELS-1 (Peter 2026-11-08) is the same traffic colour but under a higher deck
        // (MapView.Chunks.under); drawFrame draws that half before the bridges instead of after, Apple Maps style.
        for (int i = 0; i < level.length; i++) {
          level[i] = route.cls[i] < 2 ? 0 : Math.min(LEVELS - 1, route.cls[i] - 1);
          if (route.under[i] != 0) level[i] += LEVELS;
        }
        g = new GlCull(s, ROUTE, 2 * LEVELS, rpts, allBox, allCls, allAt, route.pts, route.box, level, route.at);
        g.band = band;
        int size = g.bytes();
        if (b == null || b.capacity() < size) b = ByteBuffer.allocateDirect(Math.max(size, 1 << 16)).order(ByteOrder.nativeOrder());
        b.position(0);
        g.pack(b, tmp);
        b.position(0);
      } catch (Throwable t) {
        Xlog.log("aaroad: scene pack failed: " + t);
        g = null;
      }
      synchronized (packLock) {
        bytes = b;
        if (g != null) {
          if (packDone != null && packDone != g) packDone.close();
          packDone = g;
        } else {
          packBusy = false;  // the GL thread asks again only for a newer scene
        }
      }
      if (g != null) poke();
    }
  }

  // P3: layer ly's deck shadow (MapView.deckShadow's twin): black, DECK_SHADOW_A * fade, wider than the casing by the
  // shadow reach each side; the same group/width calls as the casing pass, so empty groups cost nothing.
  private void deckShadow(int ly, float flatA, float floor, float ik) {
    acctBase = PS_BCASE * ACCT_B;
    float extra = MapView.dm(2 * MapView.KERB_PX + 2 * MapView.CASING_PX + 2 * (MapView.DECK_SHADOW_PX + (ly - 1) * MapView.DECK_SHADOW_LAYER_PX));
    taper(true);
    for (int c : MapView.DRAW_ORDER) lines2(MapView.BRIDGE * ly + c, c, floor, ik, extra, 0, MapView.DECK_SHADOW_A * flatA);
    taper(false);
  }

  // Switch between the branchless plain-road program (linePlain) and the full carpet/taper program (line).
  private void switchLine(boolean plain) {
    boolean wantPlain = plain && linePlain != 0;
    if (wantPlain == usePlain) return;
    disableLineAttribs();
    usePlain = wantPlain;
    if (usePlain) {
      GLES20.glUseProgram(linePlain);
      GLES20.glEnableVertexAttribArray(lpSeg);
      GLES20.glEnableVertexAttribArray(lpC);
    } else {
      GLES20.glUseProgram(line);
      GLES20.glEnableVertexAttribArray(lSeg);
      GLES20.glEnableVertexAttribArray(lC);
      GLES20.glEnableVertexAttribArray(lE);
    }
    ptrPage = -1;
  }

  private void disableLineAttribs() {
    if (usePlain) {
      GLES20.glDisableVertexAttribArray(lpSeg);
      GLES20.glDisableVertexAttribArray(lpC);
    } else {
      GLES20.glDisableVertexAttribArray(lSeg);
      GLES20.glDisableVertexAttribArray(lC);
      GLES20.glDisableVertexAttribArray(lE);
    }
  }

  // P2 (MapView.DECK_END_TAPER): on, the line program fades its alpha to zero over the last DECK_END_TAPER_M metres at each end of a
  // piece, so a bridge's casing and shadow have no round cap across the road; off (and for every other pass) uTpr is 0.
  private void taper(boolean on) {
    if (!MapView.DECK_END_TAPER) return;
    if (on) {
      switchLine(false);
      GLES20.glUniform1f(lTpr, 1 / MapView.DECK_END_TAPER_M);
    } else {
      if (!usePlain) GLES20.glUniform1f(lTpr, 0);
      switchLine(true);
    }
  }

  // Class c's group g at ROAD_M and its one-way group (g + OW_OFF) at MapView.ONEWAY_K of it, each plus extra (the
  // kerb or casing allowance, not scaled), both with the same floor; two runs lists, one GL call a run as before.
  private void lines2(int g, int c, float floor, float ik, float extra, int color, float alpha) {
    lines(g, Math.max(floor, MapView.ROAD_M[c] * ik) + extra, color, alpha);
    lines(g + MapView.OW_OFF, Math.max(floor, MapView.ROAD_M[c] * MapView.ONEWAY_K * ik) + extra, color, alpha);
  }

  private final int[] rsGlState = new int[4];

  private void lines(int g, float width, int color, float alpha) {
    int[] rFrom = cur.rFrom, rStart = cur.rStart, rLen = cur.rLen;
    int runFrom = rFrom[g], runTo = rFrom[g + 1];
    if (runFrom == runTo) return;
    if (minorA < 1 && g < ROUTE && (g % MapView.DIM_OFF) % MapView.BRIDGE == 4) {
      if (minorA <= 0) return;
      alpha *= minorA;
    }
    // diagnostics only: the bucket this group's draws are counted in (pass, one-way, dimmed, class or route level)
    int acct = acctBase + (g >= ROUTE ? g - ROUTE & 7 : (g / MapView.OW_OFF & 1) << 4 | (g % MapView.OW_OFF / MapView.DIM_OFF & 1) << 3 | g % MapView.BRIDGE);
    float halfW = width / 2;
    float cr = (color >> 16 & 0xff) / 255f, cg = (color >> 8 & 0xff) / 255f, cb = (color & 0xff) / 255f;
    int uR = usePlain ? lpR : lR, uRF = usePlain ? lpRF : lRF, uColor = usePlain ? lpColor : lColor;
    int aSeg = usePlain ? lpSeg : lSeg, aC = usePlain ? lpC : lC, aE = usePlain ? -1 : lE;
    if (NativeFeedRs.isAvailable()) {
      rsGlState[0] = ptrPage;
      if (NativeFeedRs.drawLineGroup(
          uR, uRF, uColor, aSeg, aC, aE, STRIDE, MAX_QUADS,
          halfW, cr, cg, cb, alpha, rStart, rLen, runFrom, runTo, rsGlState)) {
        ptrPage = rsGlState[0];
        int draws = rsGlState[1], ptrs = rsGlState[2], quads = rsGlState[3];
        statDraws += draws;
        statPtr += ptrs;
        statQuads += quads;
        acctD[acct] += draws;
        acctQ[acct] += quads;
        return;
      }
    }
    GLES20.glUniform1f(uR, halfW);
    GLES20.glUniform1f(uRF, halfW);
    GLES20.glUniform4f(uColor, cr, cg, cb, alpha);
    for (int r = runFrom; r < runTo; r++) {
      for (int st = rStart[r], left = rLen[r]; left > 0; ) {
        // the index buffer holds the quad pattern for one page of MAX_QUADS, so a run inside a page is drawn from an
        // offset into it and the attribute pointers, set once for the page, serve every run on it (the I-35 drive:
        // three GL calls a run, 300 to 500 runs a frame; now one call a run)
        int page = st / MAX_QUADS * MAX_QUADS;
        if (page != ptrPage) {
          GLES20.glVertexAttribPointer(aSeg, 4, GLES20.GL_FLOAT, false, STRIDE, page * 4 * STRIDE);
          GLES20.glVertexAttribPointer(aC, 3, GLES20.GL_FLOAT, false, STRIDE, page * 4 * STRIDE + 16);
          if (aE >= 0) GLES20.glVertexAttribPointer(aE, 2, GLES20.GL_FLOAT, false, STRIDE, page * 4 * STRIDE + 28);
          ptrPage = page;
          statPtr++;
        }
        int q = Math.min(left, page + MAX_QUADS - st);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, q * 6, GLES20.GL_UNSIGNED_SHORT, (st - page) * 12);
        statDraws++;
        statQuads += q;
        acctD[acct]++;
        acctQ[acct] += q;
        st += q;
        left -= q;
      }
    }
  }

  // The page of the scene buffer the line program's attribute pointers are on (-1: none), and the frame's counts.
  // LOD: zoomed out past LOD_IK the minor streets (class 4, the narrowest) are not drawn; they fade out between
  // LOD_FADE_IK and LOD_IK so the speed-driven zoom does not pop them. On the I-35 replay they are 63% of the quads
  // in the dense minutes (ik < 0.15). Peter 2026-11-08: hide them. The route is its own group and always draws.
  static final boolean LOD_MINOR = true;
  static final float LOD_IK = 0.15f, LOD_FADE_IK = 0.18f;
  private float minorA = 1, statKerbA = 1;
  private int ptrPage = -1;
  private int statDraws, statPtr, statQuads;
  // Diagnostics (2026-11-08, logging only): draw calls and quads per pass and per bucket inside a pass, summed over the
  // log window. A bucket is pass * ACCT_B + (one-way 16, dimmed 8, class 0-4) for a ground or bridge group, or pass *
  // ACCT_B + the traffic level 0-7 for a route group. Primitive arrays, bumped at the draw call sites.
  private static final int PS_KERB = 0, PS_SURF = 1, PS_DKERB = 2, PS_DSURF = 3, PS_RKERB = 4, PS_RSURF = 5,
      PS_CARPET_UNDER = 6, PS_BCASE = 7, PS_BKERB = 8, PS_BSURF = 9, PS_CARPET = 10, PS_CLOSE = 11, PS_RAILS = 12,
      PS_GRID = 13, PS_FADE = 14, PS_SIGNAL = 15, PS_LABEL = 16, ACCT_PASSES = 17, ACCT_B = 32;
  private static final String[] PASS_NAMES = {"kerb", "surf", "dkerb", "dsurf", "rkerb", "rsurf", "carpet-under", "bcase",
      "bkerb", "bsurf", "carpet", "close", "rails", "grid", "fade", "signal", "label"};
  private final long[] acctD = new long[ACCT_PASSES * ACCT_B], acctQ = new long[ACCT_PASSES * ACCT_B];
  private int acctBase;
  private long acctRouteFrames, acctCloseFrames, acctSnapFrames, acctRunsMaxSum;
  private int acctRunsMax;
  private double acctRunsMeanSum;
  private long sumDraws, sumPtr, sumQuads, sumCand, sumRuns, sumTicks;
  private int statRebuildsNow, statFramesNow, statForced;
  private float statIk;
  private long tickLog;
  private int forcedLog, framesLog, rebuildLog;

  // The grid's lines for the frame, into gridBuf as GL_LINES vertex pairs in the car's frame; returns the vertex count
  // (0: none, or more lines than GRID_MAX, when the grid is skipped). The lines are where the shader's rotated
  // coordinates vG.x = x*ch + y*sh + phE and vG.y = -x*sh + y*ch + phN are whole multiples of GRID_DM, each clipped to
  // the box. The spacing is GRID_DM display units whatever the zoom, so the count only depends on the box.
  private int gridLines(float ch, float sh, float phE, float phN) {
    float step = MapView.GRID_DM;
    float[] t = gridTmp;
    int n = 0;
    for (int axis = 0; axis < 2; axis++) {
      float nx = axis == 0 ? ch : -sh, ny = axis == 0 ? sh : ch, ph = axis == 0 ? phE : phN;
      float dx = -ny, dy = nx;
      float nn = nx * nx + ny * ny;
      if (!(nn > 0.5f)) return 0;
      float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
      for (int c = 0; c < 4; c++) {
        float p = ((c & 1) == 0 ? MapView.BOX_X0 : MapView.BOX_X1) * nx + ((c & 2) == 0 ? MapView.BOX_Z0 : MapView.BOX_Z1) * ny;
        lo = Math.min(lo, p);
        hi = Math.max(hi, p);
      }
      int i0 = (int) Math.ceil((lo + ph) / step), i1 = (int) Math.floor((hi + ph) / step);
      if (i1 - i0 + 1 + n / 4 > GRID_MAX) return 0;  // too many for the cap: no grid rather than a part grid
      for (int i = i0; i <= i1; i++) {
        float d = (i * step - ph) / nn;
        float bx = d * nx, by = d * ny;
        // clip bx + s*dx, by + s*dy to the box (Liang-Barsky)
        float s0 = -Float.MAX_VALUE, s1 = Float.MAX_VALUE;
        boolean ok = true;
        for (int e = 0; e < 4 && ok; e++) {
          float pp = e == 0 ? -dx : e == 1 ? dx : e == 2 ? -dy : dy;
          float qq = e == 0 ? bx - MapView.BOX_X0 : e == 1 ? MapView.BOX_X1 - bx : e == 2 ? by - MapView.BOX_Z0 : MapView.BOX_Z1 - by;
          if (Math.abs(pp) < 1e-9f) {
            if (qq < 0) ok = false;
          } else {
            float r = qq / pp;
            if (pp < 0) s0 = Math.max(s0, r); else s1 = Math.min(s1, r);
          }
        }
        if (!ok || s0 >= s1) continue;
        t[n++] = bx + s0 * dx;
        t[n++] = by + s0 * dy;
        t[n++] = bx + s1 * dx;
        t[n++] = by + s1 * dy;
      }
    }
    gridBuf.clear();
    gridBuf.put(t, 0, n).position(0);
    return n / 2;
  }

  private String drawFrame(MapView.Scene s, MapView.Frame f) {
    long t0 = System.nanoTime();
    float ce = f.ce, cn = f.cn, ch = f.ch, sh = f.sh, ik = f.ik, cut = f.cut, cutE = f.cutE, cutN = f.cutN;
    boolean free = f.free;
    int color = f.color;
    int[] q = surfSize;
    EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_WIDTH, q, 0);
    EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_HEIGHT, q, 1);
    int w = q[0], h = q[1];
    if (w <= 0 || h <= 0) return null;
    GLES20.glViewport(0, 0, w, h);
    GLES20.glClearColor((BG >> 16 & 0xff) / 255f, (BG >> 8 & 0xff) / 255f, (BG & 0xff) / 255f, 1);
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    GLES20.glEnable(GLES20.GL_BLEND);
    // the colours blend, the alpha stays 1: the window composites the masks over an opaque layer
    GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE);
    System.arraycopy(f.cam, 0, v, 0, 9);  // tilted with the zoom (CloseUp.pitch)
    // Render scale: lw x lh is the view's size, the one every pixel position here (camera, fades, labels, signals) is
    // in; w x h is the buffer's. The camera's two screen rows are scaled to buffer pixels, so the projection (clip
    // space) lands where it did and the footprint uniforms (uV, uCam, qa) are per buffer pixel.
    int lw = w, lh = h;
    float rx = 1, ry = 1;
    if (SCALE != 1f && viewW > 0 && viewH > 0 && (w != viewW || h != viewH)) {
      lw = viewW;
      lh = viewH;
      rx = w / (float) lw;
      ry = h / (float) lh;
      for (int i = 0; i < 3; i++) v[i] *= rx;
      for (int i = 3; i < 6; i++) v[i] *= ry;
    }
    projection(w, h, (free ? MapView.FREE_X - MapView.CAR_X : 0) * rx, f.lift * ry);
    float qa = 1 / (v[4] - v[5] * v[7]);
    part(P_CLEAR);

    // the grid, every GRID_DM display metres, fixed to the ground
    double k = 1.0 / ik, step = MapView.GRID_DM * k;
    double absE = s.ax * s.mpt + ce, absN = -s.ay * s.mpt + cn;
    float phE = (float) ((absE % step + step) % step / k), phN = (float) ((absN % step + step) % step / k);
    GLES20.glUseProgram(grid);
    GLES20.glUniformMatrix4fv(gP, 1, false, proj, 0);
    GLES20.glUniform4f(gColor, (GRID >> 16 & 0xff) / 255f, (GRID >> 8 & 0xff) / 255f, (GRID & 0xff) / 255f, 1);
    if (GRID_LINES) {
      int nv = gridLines(ch, sh, phE, phN);
      if (nv > 0) {
        GLES20.glLineWidth(1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, gridVbo);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, nv * 8, gridBuf, GLES20.GL_STREAM_DRAW);
        GLES20.glEnableVertexAttribArray(gA);
        GLES20.glVertexAttribPointer(gA, 2, GLES20.GL_FLOAT, false, 8, 0);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, nv);
        GLES20.glDisableVertexAttribArray(gA);
        acctD[PS_GRID * ACCT_B]++;
      }
    } else {
      GLES20.glUniform4f(gV, v[0], v[1], v[2], 0);
      GLES20.glUniform4f(gRot, ch, sh, phE, phN);
      GLES20.glUniform4f(gRotF, ch, sh, phE, phN);
      GLES20.glUniform4f(gCam, v[0], v[1], v[7], qa);
      GLES20.glUniform4f(gCamF, v[0], v[1], v[7], qa);
      GLES20.glUniform1f(gStep, MapView.GRID_DM);
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quad);
      GLES20.glEnableVertexAttribArray(gA);
      GLES20.glVertexAttribPointer(gA, 2, GLES20.GL_FLOAT, false, 8, 0);
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
      acctD[PS_GRID * ACCT_B]++;
      GLES20.glDisableVertexAttribArray(gA);
    }
    part(P_GRID);
    // zoomed in: the rail lines, under the roads (CloseView.rails)
    if (close != null) {
      GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ibo);
      long cd0 = close.statDraws, cq0 = close.statQuads;
      close.rails(s, f, proj, v[0], v[1], v[2], v[7], qa, CloseUp.gate(MapView.R0 / ik, CloseUp.ROAD_SHOW, CloseUp.ROAD_HIDE));
      acctD[PS_RAILS * ACCT_B] += close.statDraws - cd0;
      acctQ[PS_RAILS * ACCT_B] += close.statQuads - cq0;
    }

    // the roads: every kerb, then every surface, then the carpet, as the view strokes them
    cur.update(SystemClock.uptimeMillis(), ce, cn, ch, sh, ik, MapView.BOX_X0, MapView.BOX_X1, MapView.BOX_Z0, MapView.BOX_Z1);
    part(P_CULL);
    ptrPage = -1;
    minorA = LOD_MINOR ? Math.max(0, Math.min(1, (ik - LOD_IK) / (LOD_FADE_IK - LOD_IK))) : 1;
    statDraws = statPtr = statQuads = 0;
    float wx = ch * ik, wy = sh * ik, wz = (-ce * ch + cn * sh) * ik, ww = (-ce * sh - cn * ch) * ik;
    GLES20.glUseProgram(line);
    GLES20.glUniformMatrix4fv(lP, 1, false, proj, 0);
    GLES20.glUniform4f(lW, wx, wy, wz, ww);
    GLES20.glUniform4f(lV, v[0], v[1], v[2], 0);
    GLES20.glUniform4f(lCam, v[0], v[1], v[7], qa);
    GLES20.glUniform4f(lCamF, v[0], v[1], v[7], qa);
    float cx = ((cutE - ce) * ch - (cutN - cn) * sh) * ik, cz = ((cutE - ce) * sh + (cutN - cn) * ch) * ik;
    GLES20.glUniform4f(lCut, Float.isNaN(cut) ? 0 : cut, ik, cx, cz);
    GLES20.glUniform1f(lCarpet, 0);
    GLES20.glUniform1f(lTpr, 0);
    if (linePlain != 0) {
      GLES20.glUseProgram(linePlain);
      GLES20.glUniformMatrix4fv(lpP, 1, false, proj, 0);
      GLES20.glUniform4f(lpW, wx, wy, wz, ww);
      GLES20.glUniform4f(lpV, v[0], v[1], v[2], 0);
      GLES20.glUniform4f(lpCam, v[0], v[1], v[7], qa);
      GLES20.glUniform4f(lpCamF, v[0], v[1], v[7], qa);
      usePlain = true;
    } else {
      usePlain = false;
    }
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
    GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ibo);
    if (usePlain) {
      GLES20.glEnableVertexAttribArray(lpSeg);
      GLES20.glEnableVertexAttribArray(lpC);
    } else {
      GLES20.glEnableVertexAttribArray(lSeg);
      GLES20.glEnableVertexAttribArray(lC);
      GLES20.glEnableVertexAttribArray(lE);
    }
    float floor = MapView.dm(MapView.MIN_ROAD_PX), kerb = MapView.dm(2 * MapView.KERB_PX);
    float route = Math.max(floor, MapView.ROUTE_M * ik);
    // by class colour (MapView.KERBS/ROADS); the route's own grey road under the tile roads' surfaces
    // Zoomed out (ik < Perf.KerbLod.KERB_IK) the ground kerb passes are not drawn, on the plain ground and the dimmed
    // branches alike (not the route's, not the bridges' casing/kerb); they fade in over KERB_IK..KERB_FULL_IK, and
    // the surface is widened by the kerb's width times what is missing of their alpha, so the silhouette is the same.
    float kerbA = Perf.KerbLod.alpha(ik), surfX = Perf.KerbLod.surfaceExtra(kerb, kerbA);
    statKerbA = kerbA;
    acctBase = PS_KERB * ACCT_B;
    if (kerbA > 0) for (int c : MapView.DRAW_ORDER) lines2(c, c, floor, ik, kerb, MapView.KERBS[c], kerbA);
    // route groups LEVELS..2*LEVELS-1 are the under-a-higher-deck half (Peter 2026-11-08, packLoop); the grey
    // backdrop draws before bridges either way, so both halves go here together same as the over half did.
    acctBase = PS_RKERB * ACCT_B;
    for (int l = 0; l < 2 * LEVELS; l++) lines(ROUTE + l, route + kerb, KERB, 1);
    acctBase = PS_RSURF * ACCT_B;
    for (int l = 0; l < 2 * LEVELS; l++) lines(ROUTE + l, route, ROAD, 1);
    acctBase = PS_SURF * ACCT_B;
    for (int c : MapView.DRAW_ORDER) lines2(c, c, floor, ik, surfX, MapView.ROADS[c], 1);
    acctBase = PS_DKERB * ACCT_B;
    // Part B (Peter 2026-11-08): the untaken branch of a split, ground level, dimmed over the plain ground pass
    // above -- group c + MapView.DIM_OFF, MapView.dim()'s colours, same kerb-then-surface order and widths.
    if (kerbA > 0) for (int c : MapView.DRAW_ORDER) lines2(c + MapView.DIM_OFF, c, floor, ik, kerb, MapView.dim(MapView.KERBS[c]), kerbA);
    acctBase = PS_DSURF * ACCT_B;
    for (int c : MapView.DRAW_ORDER) lines2(c + MapView.DIM_OFF, c, floor, ik, surfX, MapView.dim(MapView.ROADS[c]), 1);
    float flatA = close != null && close.shows(s) && s.close != null ? 1 - CloseUp.gate(MapView.R0 / ik, CloseUp.ROAD_SHOW, CloseUp.ROAD_HIDE) : 1;
    // P3 (MapView.DECK_SHADOW): layer 1's soft shadow on the ground, before the carpet-under piece so it stays undarkened
    if (MapView.DECK_SHADOW && !MapView.DECK_CONTINUOUS && flatA > 0) deckShadow(1, flatA, floor, ik);
    // the carpet under a higher deck (Peter 2026-11-08, Apple Maps style): drawn before the bridges below so their
    // casing/kerb/surface paint over it; the rest of the carpet (ROUTE + 0..LEVELS-1) still draws last, over them.
    if (!Float.isNaN(cut)) {
      switchLine(false);
      GLES20.glUniform1f(lCarpet, 1);
      acctBase = PS_CARPET_UNDER * ACCT_B;
      float wide = Math.max(MapView.dm(MapView.LINE_MIN_PX), Math.min(MapView.dm(MapView.LINE_MAX_PX), MapView.LINE_M * ik));
      for (int l = 0; l < LEVELS; l++) lines(ROUTE + LEVELS + l, wide, l == 0 ? color : MapView.TRAFFIC[l - 1], 242 / 255f);
      GLES20.glUniform1f(lCarpet, 0);
      switchLine(true);
    }
    // the bridges (overpasses only) over all of that, as the view: casing, kerb, surface, fading out zoomed in as
    // the close-up draws them raised
    float casing = MapView.dm(2 * MapView.KERB_PX + 2 * MapView.CASING_PX);
    int b = MapView.BRIDGE;
    if (flatA > 0) {
      // a layer's casing, kerb and surface all before the next layer up, as the view draws them
      for (int ly = 1; ly < CloseUp.LAYERS; ly++) {
        int g = b * ly;
        if (MapView.DECK_SHADOW && !MapView.DECK_CONTINUOUS && ly > 1) deckShadow(ly, flatA, floor, ik);
        // P7 (MapView.DECK_CONTINUOUS): no closing casing, ground kerb/fill colours, the kerb alone butt-capped and tapered at the ends
        boolean cont = MapView.DECK_CONTINUOUS;
        boolean dl = MapView.DECK_LIGHT && !cont;
        acctBase = PS_BCASE * ACCT_B;
        taper(true);
        if (!cont) for (int c : MapView.DRAW_ORDER) lines2(g + c, c, floor, ik, casing, MapView.CASING_C, flatA);
        if (!cont) taper(false);
        acctBase = PS_BKERB * ACCT_B;
        for (int c : MapView.DRAW_ORDER) lines2(g + c, c, floor, ik, kerb, dl ? CloseView.DECK_KERBS[c] : MapView.KERBS[c], flatA);
        if (cont) taper(false);
        acctBase = PS_BSURF * ACCT_B;
        for (int c : MapView.DRAW_ORDER) lines2(g + c, c, floor, ik, 0, dl ? CloseView.DECK_ROADS[c] : MapView.ROADS[c], flatA);
        // Part B (Peter 2026-11-08): the untaken branch on this deck layer, same dim() treatment as the ground
        // pass above, same casing-then-kerb-then-surface order and the layer's own fade alpha.
        int gd = g + MapView.DIM_OFF;
        acctBase = PS_BCASE * ACCT_B;
        taper(true);
        if (!cont) for (int c : MapView.DRAW_ORDER) lines2(gd + c, c, floor, ik, casing, MapView.CASING_C, flatA);
        if (!cont) taper(false);
        acctBase = PS_BKERB * ACCT_B;
        for (int c : MapView.DRAW_ORDER) lines2(gd + c, c, floor, ik, kerb, MapView.dim(dl ? CloseView.DECK_KERBS[c] : MapView.KERBS[c]), flatA);
        if (cont) taper(false);
        acctBase = PS_BSURF * ACCT_B;
        for (int c : MapView.DRAW_ORDER) lines2(gd + c, c, floor, ik, 0, MapView.dim(dl ? CloseView.DECK_ROADS[c] : MapView.ROADS[c]), flatA);
      }
    }
    // live traffic (TrafficLayer): over the road fill and the flat bridges, under the carpet; WIDTH_K of the road's
    // drawn width (the width the fill used, floor included); the lines program rounds the caps
    acctBase = PS_DSURF * ACCT_B;
    for (int g = 0; g < TrafficLayer.GROUPS; g++) {
      lines(TRAFFIC + g, TrafficLayer.WIDTH_K * Math.max(floor, MapView.ROAD_M[g % TrafficLayer.CLASSES] * ik),
          MapView.TRAFFIC[g / TrafficLayer.CLASSES], 1);
    }
    // P6 (MapView.ROUTE_UNDER_GHOST): the under-deck carpet piece again over the decks and the traffic colours, faint,
    // so the route is still seen going under; same groups as the hidden pass above, only that stretch, route-length fill
    if (MapView.ROUTE_UNDER_GHOST && flatA > 0 && !Float.isNaN(cut)) {
      switchLine(false);
      GLES20.glUniform1f(lCarpet, 1);
      acctBase = PS_CARPET_UNDER * ACCT_B;
      float wide = Math.max(MapView.dm(MapView.LINE_MIN_PX), Math.min(MapView.dm(MapView.LINE_MAX_PX), MapView.LINE_M * ik));
      for (int l = 0; l < LEVELS; l++) lines(ROUTE + LEVELS + l, wide, l == 0 ? color : MapView.TRAFFIC[l - 1], MapView.ROUTE_UNDER_GHOST_A * 242 / 255f * flatA);
      GLES20.glUniform1f(lCarpet, 0);
      switchLine(true);
    }
    // zoomed in: the raised decks, lane lines, sidewalks and crosswalks, as the view's CloseView, then the carpet over
    if (close != null) {
      double rng = MapView.R0 / ik;
      float gr = CloseUp.gate(rng, CloseUp.ROAD_SHOW, CloseUp.ROAD_HIDE), gw = CloseUp.gate(rng, CloseUp.WALK_SHOW, CloseUp.WALK_HIDE);
      close.step(s);
      if (gr > 0 || gw > 0) {
        disableLineAttribs();
        long cd0 = close.statDraws, cq0 = close.statQuads;
        close.draw(s, f, proj, v[0], v[1], v[2], v[7], qa, gr, gw);
        acctD[PS_CLOSE * ACCT_B] += close.statDraws - cd0;
        acctQ[PS_CLOSE * ACCT_B] += close.statQuads - cq0;
        if (close.statDraws != cd0) acctCloseFrames++;
        GLES20.glUseProgram(line);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo);
        GLES20.glEnableVertexAttribArray(lSeg);
        GLES20.glEnableVertexAttribArray(lC);
        GLES20.glEnableVertexAttribArray(lE);
        usePlain = false;
        ptrPage = -1;  // the close-up set pointers of its own
      }
    }
    part(P_ROADS);
    if (!Float.isNaN(cut)) {
      switchLine(false);
      GLES20.glUniform1f(lCarpet, 1);
      acctBase = PS_CARPET * ACCT_B;
      float wide = Math.max(MapView.dm(MapView.LINE_MIN_PX), Math.min(MapView.dm(MapView.LINE_MAX_PX), MapView.LINE_M * ik));
      for (int l = 0; l < LEVELS; l++) lines(ROUTE + l, wide, l == 0 ? color : MapView.TRAFFIC[l - 1], 242 / 255f);
    }
    disableLineAttribs();
    part(P_CARPET);
    sumDraws += statDraws;
    sumPtr += statPtr;
    sumQuads += statQuads;
    sumCand += cur.candidateCount();
    sumRuns += cur.rFrom[cur.groups];
    // diagnostics: route / snap frames, and the runs per group (mean over the groups that have any, and the largest)
    if (s.route.length > 0) acctRouteFrames++;
    if (map.snap().run >= 0) acctSnapFrames++;
    int nz = 0, mx = 0;
    for (int g = 0; g < cur.groups; g++) {
      int n = cur.rFrom[g + 1] - cur.rFrom[g];
      if (n > 0) nz++;
      if (n > mx) mx = n;
    }
    if (nz > 0) acctRunsMeanSum += (double) (cur.rFrom[cur.groups] - cur.rFrom[0]) / nz;
    acctRunsMaxSum += mx;
    if (mx > acctRunsMax) acctRunsMax = mx;
    sumTicks = cur.ticks;
    statRebuildsNow = cur.rebuilds;
    statFramesNow = cur.frames;
    statForced = cur.forced;
    statIk = ik;

    // the fades over the roads, as the view's mask and fog: the band behind the cards with a route, the fog at the top
    GLES20.glUseProgram(fade);
    GLES20.glUniform2f(fSize, lw, lh);
    GLES20.glUniform3f(fRgb, (BG >> 16 & 0xff) / 255f, (BG >> 8 & 0xff) / 255f, (BG & 0xff) / 255f);
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, unit);
    GLES20.glEnableVertexAttribArray(fP);
    GLES20.glVertexAttribPointer(fP, 2, GLES20.GL_FLOAT, false, 8, 0);
    if (!free) fade(0, 0, MapView.COL, 215, 0, 1, 1, 0, (MapView.CARD_R + 4) / MapView.COL);
    fade(0, 0, 584, 78, 1, 1, 0xe6 / 255f, 0, 0.6f);
    GLES20.glDisableVertexAttribArray(fP);
    part(P_FADE);
    signals(f, lw, lh);  // under the names, as the view draws them
    labels(f, lw, lh);
    part(P_LABELS);

    if (checkNext) {
      // the first frame on a surface or with a scene is checked; later ones are trusted
      int err = GLES20.glGetError();
      if (err != GLES20.GL_NO_ERROR) return "gl error 0x" + Integer.toHexString(err) + " drawing";
    }
    if (!EGL14.eglSwapBuffers(dpy, surf)) {
      int err = EGL14.eglGetError();
      synchronized (lock) {
        if (holder != glHolder) return null;  // the surface is going away; the next turn of the loop lets it go
      }
      return "swap failed, egl error 0x" + Integer.toHexString(err);
    }
    long ns = System.nanoTime() - t0;
    lastCostNs = ns;
    part(P_SWAP);
    synchronized (lock) {
      part(P_LOCK);
      glSum += ns;
      glCount++;
    }
    checkNext = false;
    if (!ready) {
      ready = true;
      if (!loggedOn) {
        loggedOn = true;
        MapView.say("aaroad: gpu roads on, " + GLES20.glGetString(GLES20.GL_RENDERER) + ", " + w + "x" + h + (w != lw || h != lh ? " for a " + lw + "x" + lh + " view" : "")
            + ", first frame " + Math.round(ns / 1e5) / 10.0 + " ms");
      }
      invalidateMap();  // the view stops drawing the roads from its next frame
    }
    return null;
  }

  // The view's chosen labels where this frame puts them: each left out while it would cover a card, the car, the sign,
  // the tag or an edge, as the view decides. The texture holds premultiplied colour, blended as such.
  private void labels(MapView.Frame f, int w, int h) {
    MapView.Labels set = map.labels;
    int n = set == null || set.s != f.s ? 0 : Math.min(set.count, atlasText.length);  // none placed from an old anchor
    if (n == 0) return;
    // every row, so a name left in a row the last redraw erased is not taken as still there
    boolean same = true;
    for (int i = 0; i < atlasText.length && same; i++) same = i < n ? set.text[i].equals(atlasText[i]) : atlasText[i] == null;
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
    if (!same) {
      part(P_LABELS);
      if (atlas == null) {
        atlas = Bitmap.createBitmap(ATLAS_W, ATLAS_H, Bitmap.Config.ARGB_8888);
        atlasCanvas = new Canvas(atlas);
        paints = MapView.labelPaints();
      }
      atlas.eraseColor(0);
      for (int i = 0; i < n; i++) {
        // a route number ("US 75") as the overlay draws it, a white badge (MapView.drawLabel)
        MapView.drawLabel(atlasCanvas, set.text[i], Shield.ref(set.text[i]) != null, PAD, i * ROW + BASE, paints);
        atlasText[i] = set.text[i];
      }
      for (int i = n; i < atlasText.length; i++) atlasText[i] = null;
      GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, atlas, 0);
      atlasUploads++;
      part(P_ATLAS);  // the names drawn into the bitmap and the bitmap sent to GL
    }
    float off = f.free ? MapView.FREE_X - MapView.CAR_X : 0;
    float[] tag = map.tagShown;
    GLES20.glUseProgram(text);
    GLES20.glUniform2f(tSize, w, h);
    GLES20.glUniform1i(tTex, 0);
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, unit);
    GLES20.glEnableVertexAttribArray(tP);
    GLES20.glVertexAttribPointer(tP, 2, GLES20.GL_FLOAT, false, 8, 0);
    GLES20.glBlendFuncSeparate(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE);
    for (int i = 0; i < n; i++) {
      float de = set.e[i] - f.ce, dn = set.n[i] - f.cn;
      float x = (de * f.ch - dn * f.sh) * f.ik, z = (de * f.sh + dn * f.ch) * f.ik;
      if (!map.project(f.cam, x, z, off, lq) || map.blocked(lq[0], lq[1], set.w[i], f.free, tag)) continue;
      // where the view's centred text would start and sit, at whole pixels
      float x0 = Math.round(lq[0] - set.w[i] / 2) - PAD, y0 = Math.round(lq[1] + 4) - BASE;
      GLES20.glUniform4f(tRect, x0, y0, x0 + ATLAS_W, y0 + ROW);
      GLES20.glUniform4f(tUV, 0, i * ROW / (float) ATLAS_H, 1, (i + 1) * ROW / (float) ATLAS_H);
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
      acctD[PS_LABEL * ACCT_B]++;
    }
    GLES20.glDisableVertexAttribArray(tP);
    GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE);
  }

  // The four sprites side by side, each centred in its CELL square as the view draws an icon at its whole pixel.
  static Bitmap signalSprites() {
    int c = SignalIcon.CELL;
    Bitmap b = Bitmap.createBitmap(c * SignalIcon.SPRITES, c, Bitmap.Config.ARGB_8888);
    b.eraseColor(0);
    Canvas k = new Canvas(b);
    android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    android.graphics.Path path = new android.graphics.Path();
    android.graphics.RectF r = new android.graphics.RectF(0, 0, 0, 0);
    for (int i = 0; i < SignalIcon.SPRITES; i++) SignalIcon.draw(k, i, i * c + c / 2, c / 2, p, path, r);
    return b;
  }

  // The signal icons the view would draw this frame, placed as it places them (MapView.placeSignals), as quads of
  // their sprites with the labels' program and premultiplied blend.
  private void signals(MapView.Frame f, int w, int h) {
    MapView.Scene s = f.s;
    if (s == null || s.signals.length == 0) return;
    int n = map.placeSignals(s, f.ce, f.cn, f.ch, f.sh, f.ik, f.free, map.tagShown, sigChoice, sigQ, sigXY, sigSprite);
    if (n == 0) return;
    int c = SignalIcon.CELL;
    GLES20.glUseProgram(text);
    GLES20.glUniform2f(tSize, w, h);
    GLES20.glUniform1i(tTex, 0);
    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sigTex);
    GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, unit);
    GLES20.glEnableVertexAttribArray(tP);
    GLES20.glVertexAttribPointer(tP, 2, GLES20.GL_FLOAT, false, 8, 0);
    GLES20.glBlendFuncSeparate(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE);
    for (int i = 0; i < n; i++) {
      float x0 = sigXY[2 * i] - c / 2, y0 = sigXY[2 * i + 1] - c / 2;
      GLES20.glUniform4f(tRect, x0, y0, x0 + c, y0 + c);
      GLES20.glUniform4f(tUV, sigSprite[i] / (float) SignalIcon.SPRITES, 0, (sigSprite[i] + 1) / (float) SignalIcon.SPRITES, 1);
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
      acctD[PS_SIGNAL * ACCT_B]++;
    }
    GLES20.glDisableVertexAttribArray(tP);
    GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ZERO, GLES20.GL_ONE);
  }

  // The time since the last mark goes to stage i.
  private void part(int i) {
    long t = System.nanoTime();
    partNow[i] += t - partMark;
    partMark = t;
  }

  // One counted frame into the sums; one over SLOW_NS, sleep included as the gaps include it, notes its largest stage.
  private void addParts() {
    long total = 0;
    int top = 0;
    for (int i = 0; i < PARTS; i++) {
      long t = partNow[i];
      partSum[i] += t;
      if (t > partMax[i]) partMax[i] = t;
      if (t > partNow[top]) top = i;
      total += t;
    }
    partFrames++;
    if (total > SLOW_NS) {
      slowFrames++;
      slowTop[top]++;
    }
  }

  // GC since the last line: Dalvik's global counters (zero unless the runtime counts allocations, so guarded and
  // only shown when they move) and the heap-drop count, which works either way. No file I/O here; the line goes out
  // through AsyncLog.
  private void appendGc(StringBuilder b) {
    Runtime rt = Runtime.getRuntime();
    b.append("; gc");
    try {
      long c = android.os.Debug.getGlobalGcInvocationCount();
      if (gcCount0 != -2 && c > gcCount0) b.append(" runs ").append(c - gcCount0);
      gcCount0 = c;
    } catch (Throwable t) {
      // not on this runtime
    }
    b.append(" heap drops ").append(gcWatch.drops).append(" worst ").append(gcWatch.worstDrop >> 10).append(" KB, heap ")
        .append((rt.totalMemory() - rt.freeMemory()) >> 20).append(" MB");
    gcWatch.clear();
  }

  // Every PARTS_MS, one line if any moving frames were counted; the window starts over either way.
  private void logParts(long now) {
    if (partsFrom == 0) partsFrom = now;
    if (now - partsFrom < PARTS_MS) return;
    if (partFrames > 0) {
      StringBuilder b = new StringBuilder("aaroad: gl parts avg/max ms: ");
      for (int i = 0; i < PARTS; i++) {
        if (i > 0) b.append(", ");
        b.append(PART_NAMES[i]).append(' ').append(ms(partSum[i] / partFrames)).append('/').append(ms(partMax[i]));
      }
      b.append("; ").append(partFrames).append(" frames; label uploads ").append(atlasUploads)
          .append("; scene uploads ").append(sceneUploads).append("; slow frames ").append(slowFrames)
          .append("; tick age ").append(map.tickAge(now))
          .append("; looper max ").append(map.takeLooperMax(now)).append(" ms")
          .append("; cap ").append(pace.frameMs()).append(" ms (avg ").append(ms((long) (pace.lastAvg * 1e6)))
          .append(", switches ").append(pace.switches).append(")")
          .append("; kerb a ").append(statKerbA).append("; dp band ").append(dpBand).append(" repacks ").append(repacks);
      appendGc(b);
      // the roads' cost this window: per frame, the candidates the cull tests, runs it kept, draw calls (one a run
      // plus one per 16384-quad page crossed), quads drawn; and the culls made (the cull runs on a tick, early when
      // the camera leaves its margin), candidate lists rebuilt, and the zoom
      b.append("; roads cand ").append(sumCand / partFrames).append(" runs ").append(sumRuns / partFrames)
          .append(" draws ").append(sumDraws / partFrames).append(" ptr ").append(sumPtr / partFrames)
          .append(" quads ").append(sumQuads / partFrames).append("; culls ").append(sumTicks - tickLog)
          .append(" (early ").append(statForced - forcedLog).append(") of ").append(statFramesNow - framesLog)
          .append(" frames; rebuilds ").append(statRebuildsNow - rebuildLog).append("; ik ").append(statIk);
      appendAcct(b);
      tickLog = sumTicks;
      forcedLog = statForced;
      framesLog = statFramesNow;
      rebuildLog = statRebuildsNow;
      if (slowFrames > 0) {
        b.append(" (top stage");
        for (int i = 0; i < PARTS; i++) if (slowTop[i] > 0) b.append(' ').append(PART_NAMES[i]).append(' ').append(slowTop[i]);
        b.append(')');
      }
      AsyncLog.say(b.toString());
    }
    java.util.Arrays.fill(partSum, 0);
    java.util.Arrays.fill(partMax, 0);
    java.util.Arrays.fill(slowTop, 0);
    partFrames = slowFrames = atlasUploads = sceneUploads = 0;
    sumDraws = sumPtr = sumQuads = sumCand = sumRuns = 0;
    java.util.Arrays.fill(acctD, 0);
    java.util.Arrays.fill(acctQ, 0);
    acctRouteFrames = acctCloseFrames = acctSnapFrames = acctRunsMaxSum = 0;
    acctRunsMax = 0;
    acctRunsMeanSum = 0;
    partsFrom = now;
  }

  // "; draws by pass: kerb 12.0/900q {0t 2.0 2o 3.0 ...}, ..." per frame, non-zero only; then the frame fractions and
  // the runs per group. Built once a window, off the draw path.
  private void appendAcct(StringBuilder b) {
    double fr = partFrames;
    b.append("; draws by pass:");
    boolean first = true;
    for (int p = 0; p < ACCT_PASSES; p++) {
      long d = 0, q = 0;
      for (int k = 0; k < ACCT_B; k++) {
        d += acctD[p * ACCT_B + k];
        q += acctQ[p * ACCT_B + k];
      }
      if (d == 0) continue;
      b.append(first ? " " : ", ").append(PASS_NAMES[p]).append(' ').append(r1(d / fr)).append('/').append(r1(q / fr)).append('q');
      first = false;
      if (p > PS_CARPET) continue;
      boolean route = p == PS_RKERB || p == PS_RSURF || p == PS_CARPET_UNDER || p == PS_CARPET;
      b.append(" {");
      boolean f2 = true;
      for (int k = 0; k < ACCT_B; k++) {
        long n = acctD[p * ACCT_B + k];
        if (n == 0) continue;
        if (!f2) b.append(' ');
        f2 = false;
        if (route) b.append('L').append(k & 7);
        else b.append(k & 7).append((k & 16) != 0 ? 'o' : 't').append((k & 8) != 0 ? "d" : "");
        b.append('=').append(r1(n / fr));
      }
      b.append('}');
    }
    b.append("; frames route ").append(r2(acctRouteFrames / fr)).append(" close ").append(r2(acctCloseFrames / fr))
        .append(" snap ").append(r2(acctSnapFrames / fr)).append("; runs/grp mean ").append(r1(acctRunsMeanSum / fr))
        .append(" max avg ").append(r1(acctRunsMaxSum / fr)).append(" peak ").append(acctRunsMax);
  }

  private static double r1(double x) {
    return Math.round(x * 10) / 10.0;
  }

  private static double r2(double x) {
    return Math.round(x * 100) / 100.0;
  }

  private static String ms(long ns) {
    return String.valueOf(Math.round(ns / 1e5) / 10.0);
  }

  private void fade(float x0, float y0, float x1, float y1, int axis, float a0, float a1, float a2, float stop) {
    GLES20.glUniform4f(fRect, x0, y0, x1, y1);
    GLES20.glUniform1f(fAxis, axis);
    GLES20.glUniform4f(fA, a0, a1, a2, stop);
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    acctD[PS_FADE * ACCT_B]++;
  }

  // MapView's camera as a projection: car frame (x, z, 0, 1) to clip space for a w x h surface, the screen shifted
  // right by tx and up by lift (the lane row under the car, MapView.LIFT). Clip w is the camera's w, and clip z is
  // w - 2 NEAR_W, so the near plane drops w < NEAR_W.
  private void projection(int w, int h, float tx, float lift) {
    java.util.Arrays.fill(proj, 0);
    proj[0] = 2 * v[0] / w;
    proj[4] = 2 * v[1] / w + 2 * tx * v[7] / w - v[7];
    proj[5] = v[7] - 2 * v[4] / h;
    proj[6] = v[7];
    proj[7] = v[7];
    proj[12] = 2 * v[2] / w + 2 * tx / w - 1;
    proj[13] = 1 - 2 * v[5] / h;
    // up by lift px: clip y gains 2 lift / h times clip w (v[7] z + 1)
    proj[5] += 2 * lift * v[7] / h;
    proj[13] += 2 * lift / h;
    proj[14] = 1 - 2 * NEAR_W;
    proj[15] = 1;
  }

  private void invalidateMap() {
    map.postInvalidate();
  }

  private void fail(String why) {
    if (failed) return;
    failed = true;
    ready = false;
    MapView.say("aaroad: gpu roads off: " + why);
    try {
      if (dpy != EGL14.EGL_NO_DISPLAY) {
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
        if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
        surf = EGL14.EGL_NO_SURFACE;
        ctx = EGL14.EGL_NO_CONTEXT;
      }
    } catch (Throwable ignored) {
    }
    synchronized (lock) {
      glHolder = null;
      lock.notifyAll();
    }
    post(new Runnable() {
      @Override
      public void run() {
        setVisibility(GONE);
        if (map.gpu == GlRoads.this) map.gpu = null;  // the view draws everything itself from now on
        map.invalidate();
      }
    });
  }
}
