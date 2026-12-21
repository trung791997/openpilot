package com.starpilot.aaroad;

import android.app.Activity;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

// Off-car host for the real, unmodified aaroad sources (same package, so it may use their package-private classes).
// Does what Meter.java does on the car after Honda Hack's navi_layout is found: a MapView, then (MapView.GPU) a GlRoads
// added at index 0 underneath it, map.gpu set, gl.setShown, Feed.start. Only the hook that finds navi_layout is replaced.
// Intent extras (adb shell am start -n com.starpilot.aaroad.emu/com.starpilot.aaroad.EmuActivity --ez gpu false):
//   gpu (bool, default true)  MapView.GPU: GlRoads on, or the software path only
//   w, h (int, default 584, 215)  size of the cluster surface in px (the density is 160 so px = dp)
public class EmuActivity extends Activity {
  private static final String TAG = "AaroadEmu";

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    if (getIntent().getBooleanExtra("cielo", false)) {
      setupCieloShowcase(getIntent().getBooleanExtra("light", false));
      return;
    }
    boolean gpu = getIntent().getBooleanExtra("gpu", true);
    int w = getIntent().getIntExtra("w", 584), h = getIntent().getIntExtra("h", 215);
    ModPath.modulePath = getPackageCodePath();
    glFacts();
    MapView.GPU = gpu;
    FrameLayout screen = new FrameLayout(this);
    screen.setBackgroundColor(0xff202020);
    FrameLayout root = new FrameLayout(this);  // stands for the meter view that holds navi_layout
    root.setBackgroundColor(0xff000000);
    FrameLayout navi = new FrameLayout(this);  // stands for navi_layout
    root.addView(navi, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    screen.addView(root, new FrameLayout.LayoutParams(w, h));
    setContentView(screen);
    String pkg = getPackageName();
    try {
      MapView map = new MapView(root.getContext(), navi, pkg);
      root.addView(map, 0, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
      if (MapView.GPU) {
        try {
          GlRoads gl = new GlRoads(root.getContext(), map);
          root.addView(gl, 0, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
          map.gpu = gl;
          gl.setShown(map.getVisibility() == View.VISIBLE);
        } catch (Throwable t) {
          MapView.say("aaroad: gpu roads off: " + t);
        }
      }
      Feed.start();
      ClusterStreamRelay.install(Relay.PKG, Relay.PKG);
      ClusterStreamView cstream = new ClusterStreamView(root.getContext());
      root.addView(cstream, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
      MapView.say("aaroad: meter map + cstream added (emu host, gpu=" + gpu + ", " + w + "x" + h + ")");
    } catch (Throwable t) {
      MapView.say("aaroad: meter map failed: " + t);
      Log.e(TAG, "meter map failed", t);
    }
  }

  // GL_RENDERER / GL_VERSION / extensions / limits from a throwaway pbuffer context, to logcat (tag AaroadEmu).
  private static void glFacts() {
    EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    int[] ver = new int[2];
    if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) {
      Log.i(TAG, "gl facts: no EGL display");
      return;
    }
    EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    EGLSurface surf = EGL14.EGL_NO_SURFACE;
    try {
      EGLConfig[] cfg = new EGLConfig[1];
      int[] n = new int[1];
      int[] attrs = {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                     EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE};
      if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, n, 0) || n[0] < 1) {
        Log.i(TAG, "gl facts: no ES2 pbuffer config");
        return;
      }
      ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
      surf = EGL14.eglCreatePbufferSurface(dpy, cfg[0], new int[] {EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
      if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
        Log.i(TAG, "gl facts: makeCurrent failed");
        return;
      }
      Log.i(TAG, "GL_VENDOR=" + GLES20.glGetString(GLES20.GL_VENDOR));
      Log.i(TAG, "GL_RENDERER=" + GLES20.glGetString(GLES20.GL_RENDERER));
      Log.i(TAG, "GL_VERSION=" + GLES20.glGetString(GLES20.GL_VERSION));
      Log.i(TAG, "GL_SHADING_LANGUAGE_VERSION=" + GLES20.glGetString(GLES20.GL_SHADING_LANGUAGE_VERSION));
      Log.i(TAG, "GL_EXTENSIONS=" + GLES20.glGetString(GLES20.GL_EXTENSIONS));
      int[] v = new int[2];
      String[] names = {"MAX_VARYING_VECTORS", "MAX_VERTEX_ATTRIBS", "MAX_VERTEX_UNIFORM_VECTORS", "MAX_FRAGMENT_UNIFORM_VECTORS",
                        "MAX_TEXTURE_SIZE", "MAX_VERTEX_TEXTURE_IMAGE_UNITS", "MAX_TEXTURE_IMAGE_UNITS"};
      int[] enums = {GLES20.GL_MAX_VARYING_VECTORS, GLES20.GL_MAX_VERTEX_ATTRIBS, GLES20.GL_MAX_VERTEX_UNIFORM_VECTORS,
                     GLES20.GL_MAX_FRAGMENT_UNIFORM_VECTORS, GLES20.GL_MAX_TEXTURE_SIZE, GLES20.GL_MAX_VERTEX_TEXTURE_IMAGE_UNITS,
                     GLES20.GL_MAX_TEXTURE_IMAGE_UNITS};
      for (int i = 0; i < enums.length; i++) {
        GLES20.glGetIntegerv(enums[i], v, 0);
        Log.i(TAG, "GL_" + names[i] + "=" + v[0]);
      }
      int[] r = new int[2], p = new int[1];
      GLES20.glGetShaderPrecisionFormat(GLES20.GL_FRAGMENT_SHADER, GLES20.GL_HIGH_FLOAT, r, 0, p, 0);
      Log.i(TAG, "fragment highp float range " + r[0] + ".." + r[1] + " precision " + p[0] + " bits (0 = highp unsupported)");
      GLES20.glGetShaderPrecisionFormat(GLES20.GL_FRAGMENT_SHADER, GLES20.GL_MEDIUM_FLOAT, r, 0, p, 0);
      Log.i(TAG, "fragment mediump float range " + r[0] + ".." + r[1] + " precision " + p[0] + " bits");
      audit(GlRoads.class, new String[] {"LINE", "FAST", "GRID", "GRID_LN", "FADE", "TEXT"});
      audit(GlClose.class, new String[] {""});
    } catch (Throwable t) {
      Log.i(TAG, "gl facts failed: " + t);
    } finally {
      EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
      if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
      if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
    }
  }

  // Compiles and links every *_VS/*_FS pair of the module's GL classes (their private String constants, read by reflection)
  // and logs the driver's info logs, which the module itself does not log for GlRoads' programs (GlProbe.program is silent).
  private static void audit(Class<?> c, String[] prefixes) {
    for (String pre : prefixes) {
      String vn = pre.isEmpty() ? "VS" : pre + "_VS", fn = pre.isEmpty() ? "FS" : pre + "_FS";
      try {
        java.lang.reflect.Field vf = c.getDeclaredField(vn), ff = c.getDeclaredField(fn);
        vf.setAccessible(true);
        ff.setAccessible(true);
        String name = c.getSimpleName() + "." + (pre.isEmpty() ? "VS/FS" : pre);
        int v = compile(GLES20.GL_VERTEX_SHADER, (String) vf.get(null), name + " vertex");
        int f = compile(GLES20.GL_FRAGMENT_SHADER, (String) ff.get(null), name + " fragment");
        if (v == 0 || f == 0) continue;
        int pr = GLES20.glCreateProgram();
        GLES20.glAttachShader(pr, v);
        GLES20.glAttachShader(pr, f);
        GLES20.glLinkProgram(pr);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(pr, GLES20.GL_LINK_STATUS, ok, 0);
        Log.i(TAG, "audit " + name + " link " + (ok[0] != 0 ? "OK" : "FAILED") + ": " + GLES20.glGetProgramInfoLog(pr).trim());
      } catch (Throwable t) {
        Log.i(TAG, "audit " + c.getSimpleName() + " " + pre + " skipped: " + t);
      }
    }
  }

  private static int compile(int type, String src, String what) {
    int s = GLES20.glCreateShader(type);
    GLES20.glShaderSource(s, src);
    GLES20.glCompileShader(s);
    int[] ok = new int[1];
    GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
    Log.i(TAG, "audit " + what + " compile " + (ok[0] != 0 ? "OK" : "FAILED") + ": " + GLES20.glGetShaderInfoLog(s).trim());
    if (ok[0] == 0) Log.i(TAG, "audit " + what + " source:\n" + src);
    return ok[0] != 0 ? s : 0;
  }

  // Dual-display Android Auto Ultra (Cielo Design) interactive cockpit preview for emulator testing.
  // Left: 800x480 main screen (scaled 1.5x -> 1200x720) with edge-to-edge Cielo map, floating rail/media pill,
  //       and live interactive CieloClimateBar (84px = 56px native).
  // Right: 584x215 instrument cluster (scaled 1.5x -> 876x322) with live synced CieloClusterCard.
  private void setupCieloShowcase(boolean initialLight) {
    final android.widget.LinearLayout root = new android.widget.LinearLayout(this);
    root.setOrientation(android.widget.LinearLayout.HORIZONTAL);
    root.setGravity(android.view.Gravity.CENTER);
    root.setBackgroundColor(initialLight ? 0xFFE3E8F2 : 0xFF0B0E14);
    root.setPadding(24, 24, 24, 24);

    // Main 800x480 HU frame (1200x720)
    final FrameLayout mainFrame = new FrameLayout(this);
    final CieloAaBackdropView backdrop = new CieloAaBackdropView(this);
    backdrop.setLightMode(initialLight);
    mainFrame.addView(backdrop, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    final CieloClimateBar climateBar = new CieloClimateBar(this);
    climateBar.setDemoMode(true);
    climateBar.setAccentColor(0xFF4FD1C5); // M83 Midnight City ambient album-art teal tint
    climateBar.setLightMode(initialLight, false);
    mainFrame.addView(climateBar, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, 84, android.view.Gravity.BOTTOM));

    android.widget.LinearLayout.LayoutParams mainLp = new android.widget.LinearLayout.LayoutParams(1200, 720);
    mainLp.rightMargin = 28;
    root.addView(mainFrame, mainLp);

    // Right column: Cluster 584x215 frame (876x322) + label
    android.widget.LinearLayout rightCol = new android.widget.LinearLayout(this);
    rightCol.setOrientation(android.widget.LinearLayout.VERTICAL);
    rightCol.setGravity(android.view.Gravity.CENTER_HORIZONTAL);

    final android.widget.TextView title = new android.widget.TextView(this);
    title.setText("2019 Civic Cluster (584×215 · Cielo Ultra + Tarmac)");
    title.setTextSize(15f);
    title.setTextColor(initialLight ? 0xFF334055 : 0xFF9AA6BC);
    title.setPadding(0, 0, 0, 12);
    rightCol.addView(title);

    final FrameLayout clusterFrame = new FrameLayout(this);
    clusterFrame.setBackgroundColor(initialLight ? 0xFFE9EEF7 : 0xFF0E121A);
    final CieloClusterCard clusterCard = new CieloClusterCard(this);
    clusterCard.setAccentColor(0xFF4FD1C5);
    clusterCard.setVehicleStatus("OP · 68 MPH · 14.1V", true);
    clusterCard.setLightMode(initialLight, false);
    clusterCard.setClimateState(climateBar.snapshotState());
    clusterFrame.addView(clusterCard, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    rightCol.addView(clusterFrame, new android.widget.LinearLayout.LayoutParams(876, 322));

    root.addView(rightCol);
    setContentView(root);

    climateBar.setThemeListener(new CieloClimateBar.ThemeListener() {
      @Override
      public void onThemeChanged(boolean light) {
        root.setBackgroundColor(light ? 0xFFE3E8F2 : 0xFF0B0E14);
        clusterFrame.setBackgroundColor(light ? 0xFFE9EEF7 : 0xFF0E121A);
        title.setTextColor(light ? 0xFF334055 : 0xFF9AA6BC);
        backdrop.setLightMode(light);
        clusterCard.setLightMode(light);
      }
    });

    // Periodically mirror live climateBar demo state into CieloClusterCard
    final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
    final Runnable sync = new Runnable() {
      @Override
      public void run() {
        clusterCard.setClimateState(climateBar.snapshotState());
        h.postDelayed(this, 120);
      }
    };
    h.postDelayed(sync, 120);
    Log.i(TAG, "cielo ultra showcase ready (light=" + initialLight + ")");
  }

  // Stylized Android Auto Cielo (Material 3 Expressive) main-screen canvas for emulator preview.
  private static final class CieloAaBackdropView extends View {
    private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.RectF r = new android.graphics.RectF();
    private final android.graphics.Typeface tfBold = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD);
    private final android.graphics.Typeface tfReg = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL);
    private boolean light;

    CieloAaBackdropView(android.content.Context ctx) { super(ctx); }

    void setLightMode(boolean light) { this.light = light; postInvalidate(); }

    @Override
    protected void onDraw(android.graphics.Canvas c) {
      int w = getWidth(), h = getHeight();
      // Edge-to-edge map background (Cielo dark/light)
      c.drawColor(light ? 0xFFEAF0F7 : 0xFF1A2230);
      // Subtle road grid + highlighted blue navigation route
      p.setStyle(android.graphics.Paint.Style.STROKE);
      p.setStrokeWidth(14f);
      p.setColor(light ? 0xFFFFFFFF : 0xFF283449);
      c.drawLine(0, h * 0.34f, w, h * 0.42f, p);
      c.drawLine(w * 0.25f, 0, w * 0.32f, h, p);
      c.drawLine(w * 0.68f, 0, w * 0.62f, h, p);

      p.setStrokeWidth(18f);
      p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
      p.setColor(light ? 0xFF1A73E8 : 0xFF4C8DF6);
      c.drawLine(w * 0.48f, h * 0.85f, w * 0.50f, h * 0.44f, p);
      c.drawLine(w * 0.50f, h * 0.44f, w * 0.78f, h * 0.40f, p);

      // Left floating Cielo rail pill
      int surface = light ? 0xF5FFFFFF : 0xEE181D27;
      int fg = light ? 0xFF131823 : 0xFFF1F4FA;
      int muted = light ? 0xFF5A657A : 0xFF9AA5BA;
      p.setStyle(android.graphics.Paint.Style.FILL);
      p.setColor(surface);
      r.set(16, 18, 92, h - 102);
      c.drawRoundRect(r, 38, 38, p);
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfBold);
      p.setTextSize(17f);
      p.setColor(fg);
      c.drawText("12:24", 54, 58, p);
      // App dots on rail
      int[] dotColors = {0xFF4285F4, 0xFF34A853, 0xFFEA4335, 0xFFFBBC04};
      for (int i = 0; i < dotColors.length; i++) {
        p.setColor(dotColors[i]);
        c.drawCircle(54, 130 + i * 74, 22, p);
      }

      // Floating Cielo Turn Card (top-left beside rail)
      p.setColor(light ? 0xFF0B57D0 : 0xFF15457A);
      r.set(112, 18, 490, 146);
      c.drawRoundRect(r, 28, 28, p);
      p.setTextAlign(android.graphics.Paint.Align.LEFT);
      p.setColor(0xFFFFFFFF);
      p.setTextSize(34f);
      c.drawText("0.4 mi", 142, 72, p);
      p.setTypeface(tfReg);
      p.setTextSize(21f);
      p.setColor(0xFFDCE9FF);
      c.drawText("Turn right onto US-75 N", 142, 114, p);

      // Floating Cielo Media Widget Card (top-right)
      p.setColor(surface);
      r.set(w - 340, 18, w - 18, 178);
      c.drawRoundRect(r, 28, 28, p);
      p.setColor(light ? 0xFFD3E3FD : 0xFF28354D);
      r.set(w - 320, 38, w - 236, 122);
      c.drawRoundRect(r, 18, 18, p);
      p.setTypeface(tfBold);
      p.setTextSize(20f);
      p.setColor(fg);
      c.drawText("Midnight City", w - 220, 74, p);
      p.setTypeface(tfReg);
      p.setTextSize(16f);
      p.setColor(muted);
      c.drawText("M83 · Spotify", w - 220, 104, p);
      p.setTypeface(tfBold);
      p.setTextSize(18f);
      p.setColor(fg);
      c.drawText("◀◀    ❚❚    ▶▶", w - 220, 152, p);
    }
  }
}
