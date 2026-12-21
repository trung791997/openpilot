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

    // Main 800x480 HU frame (1200x720): AA viewport inset ABOVE reserved 64px (42px native) OEM climate bar
    final android.widget.LinearLayout mainFrame = new android.widget.LinearLayout(this);
    mainFrame.setOrientation(android.widget.LinearLayout.VERTICAL);
    final CieloAaBackdropView backdrop = new CieloAaBackdropView(this);
    backdrop.setLightMode(initialLight);
    backdrop.setFullMapMode(getIntent().getBooleanExtra("fullmap", false));
    mainFrame.addView(backdrop, new android.widget.LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    final CieloClimateBar climateBar = new CieloClimateBar(this);
    climateBar.setDemoMode(true);
    climateBar.setAccentColor(0xFFFFD8B5); // warm Cielo peach monet accent for cluster/media
    climateBar.setLightMode(initialLight, false);
    mainFrame.addView(climateBar, new android.widget.LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, 64));

    android.widget.LinearLayout.LayoutParams mainLp = new android.widget.LinearLayout.LayoutParams(1200, 720);
    mainLp.rightMargin = 28;
    root.addView(mainFrame, mainLp);

    // Right column: Cluster 584x215 frame (876x322) + label
    android.widget.LinearLayout rightCol = new android.widget.LinearLayout(this);
    rightCol.setOrientation(android.widget.LinearLayout.VERTICAL);
    rightCol.setGravity(android.view.Gravity.CENTER_HORIZONTAL);

    final android.widget.TextView title = new android.widget.TextView(this);
    title.setText("2019 Civic Cluster (584×215 · Cielo 18.x)");
    title.setTextSize(15f);
    title.setTextColor(initialLight ? 0xFF334055 : 0xFF9AA6BC);
    title.setPadding(0, 0, 0, 12);
    rightCol.addView(title);

    final FrameLayout clusterFrame = new FrameLayout(this);
    clusterFrame.setBackgroundColor(initialLight ? 0xFFE9EEF7 : 0xFF0E121A);
    final CieloClusterCard clusterCard = new CieloClusterCard(this);
    clusterCard.setAccentColor(0xFFFFD8B5);
    clusterCard.setVehicleStatus("65", "OP", true);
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
        backdrop.setLightMode(light, true);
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

  // Authentic Android Auto Cielo (18.x Material 3 Expressive) main-screen canvas for emulator preview.
  private static final class CieloAaBackdropView extends View {
    private static final long THEME_ANIM_MS = 260L;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.RectF r = new android.graphics.RectF();
    private final android.graphics.Path path = new android.graphics.Path();
    private final android.graphics.Typeface tfBold = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD);
    private final android.graphics.Typeface tfMed = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL);
    private final android.graphics.Typeface tfReg = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL);
    private boolean light;
    private boolean fullMapMode = false;
    private float themeBlend = 0f;
    private float themeStart = 0f;
    private long themeAnimStartMs = 0L;

    void setFullMapMode(boolean fullMap) { this.fullMapMode = fullMap; postInvalidate(); }

    private final Runnable themeTick = new Runnable() {
      @Override
      public void run() {
        float target = light ? 1f : 0f;
        long elapsed = System.currentTimeMillis() - themeAnimStartMs;
        float t = Math.min(1f, Math.max(0f, elapsed / (float) THEME_ANIM_MS));
        float e = 1f - (1f - t) * (1f - t) * (1f - t);
        themeBlend = themeStart + (target - themeStart) * e;
        invalidate();
        if (t < 1f) ui.postDelayed(this, 16L);
      }
    };

    CieloAaBackdropView(android.content.Context ctx) { super(ctx); }

    void setLightMode(boolean light) { setLightMode(light, false); }

    void setLightMode(boolean light, boolean animate) {
      if (this.light != light) {
        this.light = light;
        if (animate) {
          themeStart = themeBlend;
          themeAnimStartMs = System.currentTimeMillis();
          ui.removeCallbacks(themeTick);
          ui.post(themeTick);
        } else {
          themeBlend = light ? 1f : 0f;
          postInvalidate();
        }
      }
    }

    private static int blend(int c1, int c2, float t) {
      float it = 1f - t;
      int a = Math.round(((c1 >>> 24) & 0xFF) * it + ((c2 >>> 24) & 0xFF) * t);
      int red = Math.round(((c1 >>> 16) & 0xFF) * it + ((c2 >>> 16) & 0xFF) * t);
      int g = Math.round(((c1 >>> 8) & 0xFF) * it + ((c2 >>> 8) & 0xFF) * t);
      int b = Math.round((c1 & 0xFF) * it + (c2 & 0xFF) * t);
      return (a << 24) | (red << 16) | (g << 8) | b;
    }

    @Override
    protected void onDraw(android.graphics.Canvas c) {
      int w = getWidth(), h = getHeight();
      if (w <= 0 || h <= 0) return;
      float tb = themeBlend;

      // 1. Edge-to-edge map background (gm_ref_palette_grey900 / grey100)
      c.drawColor(blend(0xFF202124, 0xFFF1F3F4, tb));

      // Subtle park/water blocks for authentic map depth
      p.setStyle(android.graphics.Paint.Style.FILL);
      p.setColor(blend(0xFF24302C, 0xFFD4EAD9, tb));
      r.set(w * 0.14f, h * 0.50f, w * 0.34f, h * 0.78f);
      c.drawRoundRect(r, 24, 24, p);
      p.setColor(blend(0xFF1E2D40, 0xFFCFE2F5, tb));
      r.set(w * 0.52f, h * 0.06f, w * 0.72f, h * 0.30f);
      c.drawRoundRect(r, 28, 28, p);

      // Clean road network
      p.setStyle(android.graphics.Paint.Style.STROKE);
      p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
      p.setStrokeWidth(10f);
      p.setColor(blend(0xFF282A2D, 0xFFF8F9FA, tb)); // boardwalk_gray_868 / grey50
      c.drawLine(w * 0.08f, h * 0.18f, w * 0.78f, h * 0.24f, p);
      c.drawLine(w * 0.12f, h * 0.62f, w * 0.85f, h * 0.56f, p);
      c.drawLine(w * 0.40f, 0, w * 0.44f, h, p);

      p.setStrokeWidth(18f);
      p.setColor(blend(0xFF3C4043, 0xFFFFFFFF, tb)); // gm_ref_palette_grey800
      c.drawLine(0, h * 0.36f, w, h * 0.43f, p);
      c.drawLine(w * 0.26f, 0, w * 0.33f, h, p);
      c.drawLine(w * 0.64f, 0, w * 0.58f, h, p);

      // Highlighted blue navigation route (google_blue300 / google_blue600)
      p.setStrokeWidth(22f);
      p.setColor(blend(0x3D8AB4F8, 0x331A73E8, tb));
      c.drawLine(w * 0.32f, h * 0.86f, w * 0.36f, h * 0.40f, p);
      c.drawLine(w * 0.36f, h * 0.40f, w * 0.62f, h * 0.40f, p);
      p.setStrokeWidth(11f);
      p.setColor(blend(0xFF8AB4F8, 0xFF1A73E8, tb));
      c.drawLine(w * 0.32f, h * 0.86f, w * 0.36f, h * 0.40f, p);
      c.drawLine(w * 0.36f, h * 0.40f, w * 0.62f, h * 0.40f, p);

      // Navigation puck on route
      p.setStyle(android.graphics.Paint.Style.FILL);
      p.setColor(0xFFFFFFFF);
      c.drawCircle(w * 0.352f, h * 0.50f, 16f, p);
      p.setColor(blend(0xFF4285F4, 0xFF1A73E8, tb));
      c.drawCircle(w * 0.352f, h * 0.50f, 11f, p);

      // 2. Exact Cielo vertical rail tokens: cielo_insets=8dp (12px), cielo_vertical_rail_width=72dp (72px@1x, 108px@1.5x -> 76px compact)
      int frosted = blend(0xEB282A2D, 0xF2F8F9FA, tb); // boardwalk_gray_868 / grey50
      int fg = blend(0xFFFAFAFA, 0xFF202124, tb);      // gearhead_sdk_tint_light / grey900
      int muted = blend(0xFFBDC1C6, 0xFF3C4043, tb);   // boardwalk_gray_400 / grey800

      float inset = 12f; // cielo_insets = 8dp * 1.5x
      float railX = inset, railW = 72f, railTop = inset, railBot = h - inset;
      p.setColor(frosted);
      r.set(railX, railTop, railX + railW, railBot);
      c.drawRoundRect(r, 27f, 27f, p); // rail_coolwalk_status_bar_corner_radius=18dp * 1.5x

      // Status stack: time, signal bars, battery pill
      float rcx = railX + railW * 0.5f;
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfBold);
      p.setTextSize(17f);
      p.setColor(fg);
      c.drawText("12:24", rcx, railTop + 42f, p);

      // Signal bars + tiny battery capsule
      float barBaseY = railTop + 66f;
      for (int i = 0; i < 4; i++) {
        float bh = 4f + i * 2.5f;
        p.setColor(i < 3 ? fg : muted);
        r.set(rcx - 22f + i * 5.2f, barBaseY - bh, rcx - 18.5f + i * 5.2f, barBaseY);
        c.drawRoundRect(r, 1.5f, 1.5f, p);
      }
      r.set(rcx + 4f, barBaseY - 9f, rcx + 21f, barBaseY);
      p.setColor(muted);
      c.drawRoundRect(r, 2.5f, 2.5f, p);
      r.set(rcx + 5.5f, barBaseY - 7.5f, rcx + 17.5f, barBaseY - 1.5f);
      p.setColor(fg);
      c.drawRoundRect(r, 1.5f, 1.5f, p);

      // Clean rounded app badges (Maps, Spotify, Phone, Settings)
      int[] badgeBg = {
          blend(0xFF1E3A5F, 0xFFD2E3FC, tb),
          blend(0xFF1E3B2B, 0xFFCEEAD6, tb),
          blend(0xFF233A3E, 0xFFCDE7EC, tb),
          blend(0xFF2A2D34, 0xFFE8EAED, tb)
      };
      int[] badgeFg = {
          blend(0xFF8AB4F8, 0xFF1A73E8, tb),
          blend(0xFF81C995, 0xFF1E8E3E, tb),
          blend(0xFF78D9EC, 0xFF007B83, tb),
          blend(0xFFE8EAED, 0xFF3C4043, tb)
      };
      String[] badgeGlyph = {"N", "♫", "☎", "⚙"};
      float appStartY = railTop + 132f;
      float appStep = 76f;
      for (int i = 0; i < 4; i++) {
        float ay = appStartY + i * appStep;
        p.setColor(badgeBg[i]);
        r.set(rcx - 23f, ay - 23f, rcx + 23f, ay + 23f);
        c.drawRoundRect(r, 16f, 16f, p);
        p.setColor(badgeFg[i]);
        p.setTypeface(tfBold);
        p.setTextSize(i == 0 ? 19f : 21f);
        c.drawText(badgeGlyph[i], rcx, ay + 7f, p);
      }

      // Gemini 4-point sparkle icon at bottom of rail
      float gx = rcx, gy = railBot - 44f, gr = 16f;
      path.reset();
      path.moveTo(gx, gy - gr);
      path.quadTo(gx + 2f, gy - 2f, gx + gr, gy);
      path.quadTo(gx + 2f, gy + 2f, gx, gy + gr);
      path.quadTo(gx - 2f, gy + 2f, gx - gr, gy);
      path.quadTo(gx - 2f, gy - 2f, gx, gy - gr);
      path.close();
      android.graphics.LinearGradient gemGrad = new android.graphics.LinearGradient(
          gx - gr, gy - gr, gx + gr, gy + gr,
          new int[] {0xFF4285F4, 0xFF9B72CB, 0xFFD96570}, null, android.graphics.Shader.TileMode.CLAMP);
      p.setShader(gemGrad);
      c.drawPath(path, p);
      p.setShader(null);

      // 3. Floating rounded "Search" pill near top-left beside rail
      float sx = railX + railW + 18f, sy = 20f, sw = 210f, sh = 58f;
      p.setColor(frosted);
      r.set(sx, sy, sx + sw, sy + sh);
      c.drawRoundRect(r, sh * 0.5f, sh * 0.5f, p);

      // Crisp magnifying glass icon
      float mx = sx + 28f, my = sy + sh * 0.5f - 2f;
      p.setStyle(android.graphics.Paint.Style.STROKE);
      p.setStrokeWidth(2.8f);
      p.setColor(fg);
      c.drawCircle(mx, my, 8.5f, p);
      c.drawLine(mx + 6.5f, my + 6.5f, mx + 12f, my + 12f, p);

      p.setStyle(android.graphics.Paint.Style.FILL);
      p.setTextAlign(android.graphics.Paint.Align.LEFT);
      p.setTypeface(tfMed);
      p.setTextSize(20f);
      p.setColor(muted);
      c.drawText("Search", sx + 52f, sy + sh * 0.5f + 7f, p);

      // 4. Media UI: either Full-Map mode with floating mini Now Playing pill, or Split Dashboard card
      float contentLeft = railX + railW + inset;
      float contentRight = w - inset;
      float mb = h - inset; // backdrop now sits cleanly above reserved OEM climate bar (zero overlap)

      if (fullMapMode) {
        // Floating Cielo turn-by-turn pill (top-left beside Search pill? Keep clean next to rail)
        float bW = 132f, bH = 68f;
        float bR = contentRight, bB = mb;
        float bL = bR - bW, bT = bB - bH;

        // Floating horizontal Mini Now Playing pill along bottom of full map
        float pillH = 74f;
        float pillL = contentLeft;
        float pillR = Math.min(bL - inset, pillL + 560f);
        float pillT = mb - pillH;
        r.set(pillL, pillT, pillR, mb);
        int washStart = blend(0xEE36261E, 0xF5FFE9D6, tb);
        int washEnd = blend(0xEE282A2D, 0xF5F8F9FA, tb); // boardwalk_gray_868 / grey50
        android.graphics.LinearGradient miniWash = new android.graphics.LinearGradient(
            pillL, pillT, pillR, mb, washStart, washEnd, android.graphics.Shader.TileMode.CLAMP);
        p.setShader(miniWash);
        c.drawRoundRect(r, pillH * 0.5f, pillH * 0.5f, p);
        p.setShader(null);

        // Rounded square mini album artwork
        float artS = 54f;
        float ax = pillL + 10f, ay = pillT + (pillH - artS) * 0.5f;
        r.set(ax, ay, ax + artS, ay + artS);
        android.graphics.LinearGradient artGrad = new android.graphics.LinearGradient(
            ax, ay, ax + artS, ay + artS,
            new int[] {0xFFFFA97A, 0xFF8C3B5E, 0xFF1F1D36}, null, android.graphics.Shader.TileMode.CLAMP);
        p.setShader(artGrad);
        c.drawRoundRect(r, artS * 0.5f, artS * 0.5f, p);
        p.setShader(null);
        p.setColor(0xCCFFE0C2);
        c.drawCircle(ax + artS * 0.5f, ay + artS * 0.44f, 10f, p);

        // Track & artist
        p.setTextAlign(android.graphics.Paint.Align.LEFT);
        p.setTypeface(tfBold);
        p.setTextSize(20f);
        p.setColor(fg);
        c.drawText("Midnight City", ax + artS + 14f, pillT + 33f, p);
        p.setTypeface(tfReg);
        p.setTextSize(15f);
        p.setColor(muted);
        c.drawText("M83 · Spotify", ax + artS + 14f, pillT + 55f, p);

        // Subtle progress line tucked cleanly inside pill bottom
        float progL = ax + artS + 14f, progR = pillR - 196f, progY = mb - 11f;
        p.setColor(blend(0x27F0F1F4, 0x22202124, tb));
        r.set(progL, progY, progR, progY + 4f);
        c.drawRoundRect(r, 2f, 2f, p);
        p.setColor(blend(0xFFFFD8B5, 0xFF8A4B22, tb));
        r.set(progL, progY, progL + (progR - progL) * 0.47f, progY + 4f);
        c.drawRoundRect(r, 2f, 2f, p);

        // Compact right-aligned transport: Prev | Peach Pill Pause | Next
        float cy = pillT + pillH * 0.5f;
        p.setTextAlign(android.graphics.Paint.Align.CENTER);
        p.setTypeface(tfBold);
        p.setTextSize(18f);
        p.setColor(fg);
        c.drawText("⏮", pillR - 160f, cy + 6f, p);
        float ppW = 70f, ppH = 48f, ppCx = pillR - 102f;
        r.set(ppCx - ppW * 0.5f, cy - ppH * 0.5f, ppCx + ppW * 0.5f, cy + ppH * 0.5f);
        p.setColor(blend(0xFFFFD8B5, 0xFFEBC19C, tb));
        c.drawRoundRect(r, ppH * 0.5f, ppH * 0.5f, p);
        p.setColor(0xFF1F1610);
        r.set(ppCx - 7f, cy - 9f, ppCx - 2f, cy + 9f);
        c.drawRoundRect(r, 2f, 2f, p);
        r.set(ppCx + 2f, cy - 9f, ppCx + 7f, cy + 9f);
        c.drawRoundRect(r, 2f, 2f, p);
        p.setColor(fg);
        c.drawText("⏭", pillR - 42f, cy + 6f, p);

        // Paired Speed-Limit + Current-Speed badge at bottom-right corner
        p.setColor(frosted);
        r.set(bL, bT, bR, bB);
        c.drawRoundRect(r, bH * 0.5f, bH * 0.5f, p);
        p.setColor(0xFFFFFFFF);
        r.set(bL + 9f, bT + 9f, bL + 58f, bB - 9f);
        c.drawRoundRect(r, (bH - 18f) * 0.5f, (bH - 18f) * 0.5f, p);
        p.setColor(0xFF202124);
        p.setTypeface(tfBold);
        p.setTextSize(19f);
        c.drawText("65", bL + 33.5f, bT + 41f, p);
        p.setColor(fg);
        p.setTextSize(23f);
        c.drawText("68", bL + 93f, bT + 42f, p);
        return;
      }

      // Full-height Cielo 18.3 Now Playing Card (right pane, scaled for 800x480 HU @ 1.5x = 1200x720)
      float mw = Math.round((contentRight - contentLeft - inset) * 0.385f); // ~414px on 1200px wide
      float ml = contentRight - mw;
      float mt = inset;
      float mh = mb - mt;
      float cardR = 36f; // coolwalk_dashboard_card_radius = 24dp * 1.5x

      r.set(ml, mt, ml + mw, mb);
      int washStart = blend(0xEE36261E, 0xF5FFE9D6, tb);
      int washEnd = blend(0xEE202124, 0xF5F1F3F4, tb); // gm_ref_palette_grey900 / grey100
      android.graphics.LinearGradient mediaWash = new android.graphics.LinearGradient(
          ml, mt, ml + mw, mb, washStart, washEnd, android.graphics.Shader.TileMode.CLAMP);
      p.setShader(mediaWash);
      c.drawRoundRect(r, cardR, cardR, p);
      p.setShader(null);

      // Large rounded album artwork filling upper half of the card
      float mPad = 24f;
      float artW = mw - mPad * 2f;
      float artH = Math.min(artW * 0.84f, mh * 0.50f);
      float ax = ml + mPad, ay = mt + mPad;
      r.set(ax, ay, ax + artW, ay + artH);
      android.graphics.LinearGradient artGrad = new android.graphics.LinearGradient(
          ax, ay, ax + artW, ay + artH,
          new int[] {0xFFFFA97A, 0xFF8C3B5E, 0xFF1F1D36}, null, android.graphics.Shader.TileMode.CLAMP);
      p.setShader(artGrad);
      c.drawRoundRect(r, 24f, 24f, p); // 16dp * 1.5x primary_icon_card_radius
      p.setShader(null);
      // Minimal sunset motif inside album art
      p.setColor(0xCCFFE0C2);
      c.drawCircle(ax + artW * 0.5f, ay + artH * 0.44f, artH * 0.20f, p);
      p.setColor(0x441F1D36);
      r.set(ax, ay + artH * 0.64f, ax + artW, ay + artH);
      c.drawRoundRect(r, 24f, 24f, p);

      // Subtle source chip in top-left corner of album art
      p.setColor(0x99202124);
      r.set(ax + 14f, ay + 14f, ax + 110f, ay + 46f);
      c.drawRoundRect(r, 16f, 16f, p);
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfMed);
      p.setTextSize(15f);
      p.setColor(0xFFFFFFFF);
      c.drawText("Spotify", ax + 62f, ay + 35f, p);

      // Track & artist typography
      float metaY = ay + artH + 46f;
      p.setTextAlign(android.graphics.Paint.Align.LEFT);
      p.setTypeface(tfBold);
      p.setTextSize(29f);
      p.setColor(fg);
      c.drawText("Midnight City", ax, metaY, p);
      p.setTypeface(tfReg);
      p.setTextSize(19f);
      p.setColor(muted);
      c.drawText("M83 · Hurry Up, We're Dreaming", ax, metaY + 30f, p);

      // Like/heart toggle pill on right of title row
      p.setColor(blend(0x3DFFFFFF, 0x1A202124, tb));
      c.drawCircle(ml + mw - mPad - 22f, metaY - 6f, 22f, p);
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTextSize(19f);
      p.setColor(blend(0xFFFFD8B5, 0xFF8A4B22, tb));
      c.drawText("♥", ml + mw - mPad - 22f, metaY + 1f, p);

      // Full-width tactile progress scrubber + timestamps
      float progY = metaY + 62f;
      float progL = ax, progR = ml + mw - mPad;
      p.setColor(blend(0x27F0F1F4, 0x22202124, tb)); // dashboard_coolwalk_legacy_progress_surface
      r.set(progL, progY, progR, progY + 7f);
      c.drawRoundRect(r, 3.5f, 3.5f, p);
      float progFillX = progL + (progR - progL) * 0.47f;
      p.setColor(blend(0xFFFFD8B5, 0xFF8A4B22, tb));
      r.set(progL, progY, progFillX, progY + 7f);
      c.drawRoundRect(r, 3.5f, 3.5f, p);
      c.drawCircle(progFillX, progY + 3.5f, 8f, p);

      p.setTypeface(tfReg);
      p.setTextSize(14f);
      p.setColor(muted);
      p.setTextAlign(android.graphics.Paint.Align.LEFT);
      c.drawText("1:54", progL, progY + 26f, p);
      p.setTextAlign(android.graphics.Paint.Align.RIGHT);
      c.drawText("4:03", progR, progY + 26f, p);

      // Transport row anchored cleanly near bottom: secondary icons + large peach Play/Pause pill
      float ctrlY = mb - 52f;
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfBold);
      p.setTextSize(20f);
      p.setColor(muted);
      c.drawText("⇄", ml + mPad + 22f, ctrlY + 7f, p);
      p.setColor(fg);
      c.drawText("⏮", ml + mw * 0.25f, ctrlY + 7f, p);

      // Expressive oversized peach pill Play/Pause button
      float ppW = 120f, ppH = 66f;
      float ppCx = ml + mw * 0.50f;
      r.set(ppCx - ppW * 0.5f, ctrlY - ppH * 0.5f, ppCx + ppW * 0.5f, ctrlY + ppH * 0.5f);
      p.setColor(blend(0xFFFFD8B5, 0xFFEBC19C, tb));
      c.drawRoundRect(r, ppH * 0.5f, ppH * 0.5f, p);
      p.setColor(0xFF1F1610);
      r.set(ppCx - 10f, ctrlY - 13f, ppCx - 3f, ctrlY + 13f);
      c.drawRoundRect(r, 2.5f, 2.5f, p);
      r.set(ppCx + 3f, ctrlY - 13f, ppCx + 10f, ctrlY + 13f);
      c.drawRoundRect(r, 2.5f, 2.5f, p);

      p.setColor(fg);
      c.drawText("⏭", ml + mw * 0.75f, ctrlY + 7f, p);
      p.setColor(muted);
      c.drawText("↻", ml + mw - mPad - 22f, ctrlY + 7f, p);

      // 5. Rounded paired Speed-Limit + Current-Speed badge (bottom-right of MAP area, beside Now Playing card)
      float bW = 132f, bH = 58f;
      float bR = ml - inset, bB = mb;
      float bL = bR - bW, bT = bB - bH;
      p.setColor(frosted);
      r.set(bL, bT, bR, bB);
      c.drawRoundRect(r, bH * 0.5f, bH * 0.5f, p);
      // Tiny white rounded speed limit sub-pill
      p.setColor(0xFFFFFFFF);
      r.set(bL + 8f, bT + 8f, bL + 56f, bB - 8f);
      c.drawRoundRect(r, (bH - 16f) * 0.5f, (bH - 16f) * 0.5f, p);
      p.setColor(0xFF202124);
      p.setTypeface(tfBold);
      p.setTextSize(19f);
      c.drawText("65", bL + 32f, bT + 36f, p);
      p.setColor(fg);
      p.setTextSize(22f);
      c.drawText("68", bL + 92f, bT + 37f, p);
    }
  }
}
