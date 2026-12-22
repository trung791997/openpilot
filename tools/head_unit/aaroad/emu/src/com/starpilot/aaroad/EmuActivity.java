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
  private android.os.Handler dhuPollHandler;
  private Runnable dhuPollTask;
  private CieloClusterCard activeClusterCard;

  @Override
  protected void onDestroy() {
    if (dhuPollHandler != null && dhuPollTask != null) {
      dhuPollHandler.removeCallbacks(dhuPollTask);
    }
    if (activeClusterCard != null) {
      activeClusterCard.stopLive();
    }
    super.onDestroy();
  }

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    if (getIntent().getBooleanExtra("bench_feed_rs", false)) {
      runFeedRsBench();
      return;
    }
    if (getIntent().getBooleanExtra("bench_cull", false)) {
      runGlCullBench();
      return;
    }
    if (getIntent().getBooleanExtra("climate_screen", false)) {
      setupClimateScreenShowcase(getIntent().getBooleanExtra("light", false),
          getIntent().getBooleanExtra("demo_vol", false));
      return;
    }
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
      if (getIntent().getBooleanExtra("no_cstream_relay", false)) {
        MapView.say("aaroad: skipping Java ClusterStreamRelay (external daemon mode)");
      } else if (getIntent().getBooleanExtra("cstream_tcp", false)) {
        startEmuCstreamBridge();
      } else {
        ClusterStreamRelay.install(Relay.PKG, Relay.PKG);
      }
      CieloClusterCard cielo = new CieloClusterCard(root.getContext());
      cielo.setVisibility(View.GONE);
      root.addView(cielo, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
      ClusterStreamView cstream = new ClusterStreamView(root.getContext());
      root.addView(cstream, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
      MapView.say("aaroad: meter map + cielo + cstream added (emu host, gpu=" + gpu + ", " + w + "x" + h + ")");
    } catch (Throwable t) {
      MapView.say("aaroad: meter map failed: " + t);
      Log.e(TAG, "meter map failed", t);
    }
  }

  // On-device Rust #![no_std] Feed parser + SPRT zlib/delta benchmark (--ez bench_feed_rs true).
  private void runFeedRsBench() {
    android.widget.TextView tv = new android.widget.TextView(this);
    tv.setBackgroundColor(0xFF0E1117);
    tv.setTextColor(0xFFE6EDF3);
    tv.setPadding(24, 24, 24, 24);
    tv.setTextSize(14f);
    tv.setText("Running NativeFeedRs benchmark...");
    setContentView(tv);
    NativeFeedRs.ensureLoaded(this);
    StringBuilder sb = new StringBuilder();
    sb.append("NativeFeedRs probe=").append(NativeFeedRs.getProbe())
        .append(" avail=").append(NativeFeedRs.isAvailable()).append('\n');
    try {
      // 1. Pose JSON benchmark: 5,000 poses Java JSONObject vs Rust zero-alloc parser.
      final int N_POSE = 5000;
      byte[] sample = "{\"v\":1,\"t\":\"p\",\"lat\":30.267153,\"lon\":-97.743061,\"hdg\":182.5,\"spd\":19.4,\"age\":0.042,\"b\":1,\"br\":1,\"tl\":1}"
          .getBytes("UTF-8");
      double[] vals = new double[5];
      int[] flags = new int[1];
      int poseDiff = 0;
      // Warmup
      for (int i = 0; i < 200; i++) {
        NativeFeedRs.parsePose(sample, sample.length, vals, flags);
        new org.json.JSONObject(new String(sample, 0, sample.length, "UTF-8"));
      }
      long t0 = System.nanoTime();
      double jSum = 0;
      for (int i = 0; i < N_POSE; i++) {
        org.json.JSONObject o = new org.json.JSONObject(new String(sample, 0, sample.length, "UTF-8"));
        jSum += o.getDouble("lat") + o.getDouble("lon") + o.getDouble("hdg")
            + o.optDouble("spd", 0) + o.optDouble("age", 0);
        int fl = (o.optInt("b", 0) == 1 ? 1 : 0) | (o.optInt("bl", 0) == 1 ? 2 : 0)
            | (o.optInt("br", 0) == 1 ? 4 : 0) | (o.optInt("tl", 0) == 1 ? 8 : 0)
            | (o.optInt("tr", 0) == 1 ? 16 : 0);
        if (i == 0 && fl != (1 | 4 | 8)) poseDiff++;
      }
      long t1 = System.nanoTime();
      double rSum = 0;
      for (int i = 0; i < N_POSE; i++) {
        if (!NativeFeedRs.parsePose(sample, sample.length, vals, flags)) poseDiff++;
        rSum += vals[0] + vals[1] + vals[2] + vals[3] + vals[4];
        if (i == 0 && flags[0] != (1 | 4 | 8)) poseDiff++;
      }
      long t2 = System.nanoTime();
      if (Math.abs(jSum - rSum) > 1e-6) poseDiff++;
      double poseJavaMs = (t1 - t0) / 1e6;
      double poseRustMs = (t2 - t1) / 1e6;

      // 2. SPRT v6 tile benchmark: 50,000 delta points zlib inflate + unpack.
      final int N_PTS = 50000;
      java.nio.ByteBuffer rawBody = java.nio.ByteBuffer.allocate(N_PTS * 8)
          .order(java.nio.ByteOrder.LITTLE_ENDIAN);
      java.util.Random rnd = new java.util.Random(42);
      for (int i = 0; i < N_PTS; i++) {
        rawBody.putInt(rnd.nextInt(40) - 20);
        rawBody.putInt(rnd.nextInt(40) - 20);
      }
      byte[] plainBody = rawBody.array();
      java.util.zip.Deflater def = new java.util.zip.Deflater(6);
      def.setInput(plainBody);
      def.finish();
      java.io.ByteArrayOutputStream zout = new java.io.ByteArrayOutputStream();
      zout.write('S'); zout.write('P'); zout.write('R'); zout.write('T');
      zout.write(6); zout.write(1);
      byte[] zbuf = new byte[16384];
      while (!def.finished()) {
        int n = def.deflate(zbuf);
        if (n > 0) zout.write(zbuf, 0, n);
      }
      def.end();
      byte[] sprt = zout.toByteArray();

      long s0 = System.nanoTime();
      java.util.zip.Inflater inf = new java.util.zip.Inflater();
      inf.setInput(sprt, 6, sprt.length - 6);
      java.io.ByteArrayOutputStream jba = new java.io.ByteArrayOutputStream(plainBody.length);
      while (!inf.finished()) {
        int n = inf.inflate(zbuf);
        if (n > 0) jba.write(zbuf, 0, n);
        else if (inf.needsInput() || inf.needsDictionary()) break;
      }
      inf.end();
      byte[] jBody = jba.toByteArray();
      java.nio.ByteBuffer jbb = java.nio.ByteBuffer.wrap(jBody).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      float[] jPts = new float[N_PTS * 2];
      int ax = 0, ay = 0;
      for (int p = 0; p < N_PTS; p++) {
        ax += jbb.getInt();
        ay += jbb.getInt();
        jPts[2 * p] = ax;
        jPts[2 * p + 1] = ay;
      }
      long s1 = System.nanoTime();

      byte[] rBody = NativeFeedRs.inflateSprt(sprt, sprt.length);
      float[] rPts = new float[N_PTS * 2];
      boolean okUnpack = rBody != null && NativeFeedRs.unpackDeltas(rBody, 0, N_PTS, rPts);
      long s2 = System.nanoTime();

      int sprtDiff = okUnpack && jBody.length == rBody.length ? 0 : 1;
      if (sprtDiff == 0) {
        for (int i = 0; i < rPts.length; i++) {
          if (jPts[i] != rPts[i]) { sprtDiff++; break; }
        }
      }
      double sprtJavaMs = (s1 - s0) / 1e6;
      double sprtRustMs = (s2 - s1) / 1e6;

      String msg = String.format(java.util.Locale.US,
          "FeedRs bench: pose5k java=%.2fms rust=%.2fms (%.2fx) diff=%d | sprt50k java=%.2fms rust=%.2fms (%.2fx) diff=%d",
          poseJavaMs, poseRustMs, poseJavaMs / Math.max(0.01, poseRustMs), poseDiff,
          sprtJavaMs, sprtRustMs, sprtJavaMs / Math.max(0.01, sprtRustMs), sprtDiff);
      sb.append(msg);
      Log.i(TAG, msg);
    } catch (Throwable t) {
      sb.append("ERR: ").append(t);
      Log.e(TAG, "FeedRs bench failed", t);
    }
    tv.setText(sb.toString());
  }

  // On-device GlCull Java vs ARM NEON parity & latency benchmark (launch with --ez bench_cull true).
  private void runGlCullBench() {
    android.widget.TextView tv = new android.widget.TextView(this);
    tv.setBackgroundColor(0xFF0E1117);
    tv.setTextColor(0xFFE6EDF3);
    tv.setPadding(24, 24, 24, 24);
    tv.setTextSize(14f);
    tv.setText("Running GlCull NEON benchmark...");
    setContentView(tv);
    NativeNeon.ensureLoaded(this);
    java.util.Random rnd = new java.util.Random(7);
    java.util.List<float[]> pts = new java.util.ArrayList<float[]>();
    java.util.List<Integer> cls = new java.util.ArrayList<Integer>();
    for (int dir = 0; dir < 2; dir++) {
      for (float u = -4000; u <= 4000; u += 60) {
        int c = rnd.nextInt(5);
        for (float v = -4000; v < 4000; v += 150) {
          float[] p = new float[12];
          for (int j = 0; j < 6; j++) {
            float w = v + 30 * j, o = u + (float) rnd.nextGaussian() * 2;
            p[2 * j] = dir == 0 ? w : o;
            p[2 * j + 1] = dir == 0 ? o : w;
          }
          pts.add(p);
          cls.add(c);
        }
      }
    }
    float[][] rp = pts.toArray(new float[0][]);
    int[] rc = new int[rp.length];
    for (int i = 0; i < rc.length; i++) rc[i] = cls.get(i);
    float[] rat = new float[rp.length];
    float[][] rb = new float[rp.length][];
    for (int i = 0; i < rp.length; i++) {
      float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
      float[] p = rp[i];
      for (int j = 0; j + 1 < p.length; j += 2) {
        if (p[j] < x0) x0 = p[j]; if (p[j] > x1) x1 = p[j];
        if (p[j + 1] < y0) y0 = p[j + 1]; if (p[j + 1] > y1) y1 = p[j + 1];
      }
      rb[i] = new float[] {x0, y0, x1, y1};
    }
    float[][] up = new float[53][];
    float[][] ub = new float[53][];
    float[] uat = new float[53];
    for (int i = 0; i < 53; i++) {
      float[] p = new float[12];
      float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
      for (int j = 0; j < 6; j++) {
        double t = (i * 5 + j) * 30.0;
        p[2 * j] = (float) (-4000 + t);
        p[2 * j + 1] = (float) (800 * Math.sin(t / 1500));
        if (p[2 * j] < x0) x0 = p[2 * j]; if (p[2 * j] > x1) x1 = p[2 * j];
        if (p[2 * j + 1] < y0) y0 = p[2 * j + 1]; if (p[2 * j + 1] > y1) y1 = p[2 * j + 1];
      }
      up[i] = p; ub[i] = new float[] {x0, y0, x1, y1}; uat[i] = i * 150;
    }

    GlCull.nativeOps = null;
    GlCull jc = new GlCull(null, 5, 1, rp, rb, rc, rat, up, ub, null, uat);
    GlCull nc = new GlCull(null, 5, 1, rp, rb, rc, rat, up, ub, null, uat);
    java.nio.ByteBuffer jb = java.nio.ByteBuffer.allocateDirect(jc.bytes()).order(java.nio.ByteOrder.nativeOrder());
    java.nio.ByteBuffer nb = java.nio.ByteBuffer.allocateDirect(nc.bytes()).order(java.nio.ByteOrder.nativeOrder());
    float[] tmp = new float[4088];

    long p0 = System.nanoTime();
    jc.pack(jb, tmp);
    long p1 = System.nanoTime();
    GlCull.nativeOps = NativeNeon.glCullOps();
    long p2 = System.nanoTime();
    nc.pack(nb, tmp);
    long p3 = System.nanoTime();
    int byteDiff = 0;
    for (int i = 0; i < jc.bytes(); i++) if (jb.get(i) != nb.get(i)) byteDiff++;

    long javaNs = 0, neonNs = 0;
    int frameDiff = 0, frames = 0;
    double along = 0;
    for (int f = 0; f < 300; f++) {
      float ce, cn, ch, sh, ik;
      if (f < 200) {
        double spd = 10 + 25 * (0.5 + 0.5 * Math.sin(f / 40.0));
        along += spd / 30;
        double t = along, h = Math.atan2(1, 800 / 1500.0 * Math.cos(t / 1500));
        ce = (float) (-4000 + t); cn = (float) (800 * Math.sin(t / 1500));
        ch = (float) Math.cos(h); sh = (float) Math.sin(h);
        ik = (float) (70.03 / Math.max(200, Math.min(600, spd * 20)));
      } else {
        ce = (rnd.nextFloat() - 0.5f) * 6000; cn = (rnd.nextFloat() - 0.5f) * 6000;
        double h = rnd.nextDouble() * 2 * Math.PI;
        ch = (float) Math.cos(h); sh = (float) Math.sin(h);
        ik = (float) (70.03 / (120 + rnd.nextDouble() * 480));
      }
      GlCull.nativeOps = null;
      long a0 = System.nanoTime();
      jc.cull(ce, cn, ch, sh, ik, -380f, 240f, -45f, 185f);
      long a1 = System.nanoTime();
      GlCull.nativeOps = NativeNeon.glCullOps();
      long a2 = System.nanoTime();
      nc.cull(ce, cn, ch, sh, ik, -380f, 240f, -45f, 185f);
      long a3 = System.nanoTime();
      if (f >= 20) { javaNs += (a1 - a0); neonNs += (a3 - a2); frames++; }
      boolean same = true;
      for (int g = 0; g <= 6 && same; g++) same = jc.rFrom[g] == nc.rFrom[g];
      for (int r = 0; r < jc.rFrom[6] && same; r++) same = jc.rStart[r] == nc.rStart[r] && jc.rLen[r] == nc.rLen[r];
      if (!same) frameDiff++;
    }
    jc.close();
    nc.close();
    double pj = (p1 - p0) / 1e6, pn = (p3 - p2) / 1e6;
    double cj = (javaNs / (double) frames) / 1000.0, cnUs = (neonNs / (double) frames) / 1000.0;
    String msg = String.format(java.util.Locale.US,
        "GlCull bench (%d pieces): pack java=%.1fms neon=%.1fms (%.1fx), cull java=%.1fus neon=%.1fus (%.1fx), byteDiff=%d frameDiff=%d",
        jc.count, pj, pn, pj / Math.max(0.01, pn), cj, cnUs, cj / Math.max(0.1, cnUs), byteDiff, frameDiff);
    Log.i(TAG, msg);
    tv.setText(msg);
  }

  // Emulator-only loopback H.264 bridge (127.0.0.1:5290 -> @aaroad.cstream) for testing ClusterStreamView.
  private static boolean emuCstreamStarted;
  private static void startEmuCstreamBridge() {
    if (emuCstreamStarted) return;
    emuCstreamStarted = true;
    final Object lock = new Object();
    final java.io.DataOutputStream[] outHolder = new java.io.DataOutputStream[1];
    Thread localT = new Thread(new Runnable() {
      @Override public void run() {
        try {
          android.net.LocalServerSocket srv = new android.net.LocalServerSocket(ClusterStreamRelay.SOCKET_NAME);
          Log.i(TAG, "emu cstream bridge listening on @" + ClusterStreamRelay.SOCKET_NAME);
          while (true) {
            android.net.LocalSocket s = srv.accept();
            synchronized (lock) { outHolder[0] = new java.io.DataOutputStream(s.getOutputStream()); }
            Log.i(TAG, "emu cstream bridge meter connected");
          }
        } catch (Throwable t) {
          Log.w(TAG, "emu cstream local error: " + t);
        }
      }
    }, "emu-cstream-local");
    localT.setDaemon(true);
    localT.start();
    Thread tcpT = new Thread(new Runnable() {
      @Override public void run() {
        byte[] buf = new byte[ClusterStreamRelay.MAX_FRAME];
        try {
          java.net.ServerSocket ss = new java.net.ServerSocket();
          ss.setReuseAddress(true);
          ss.bind(new java.net.InetSocketAddress("127.0.0.1", 5290));
          Log.i(TAG, "emu cstream bridge listening on 127.0.0.1:5290");
          while (true) {
            java.net.Socket c = ss.accept();
            c.setTcpNoDelay(true);
            try {
              java.io.DataInputStream in = new java.io.DataInputStream(c.getInputStream());
              while (true) {
                int len = in.readInt();
                if (len <= 0 || len > ClusterStreamRelay.MAX_FRAME) break;
                in.readFully(buf, 0, len);
                synchronized (lock) {
                  if (outHolder[0] != null) {
                    outHolder[0].writeInt(len);
                    outHolder[0].write(buf, 0, len);
                    outHolder[0].flush();
                  }
                }
              }
            } catch (Throwable ignored) {
            } finally {
              try { c.close(); } catch (Throwable ignored) {}
            }
          }
        } catch (Throwable t) {
          Log.w(TAG, "emu cstream tcp error: " + t);
        }
      }
    }, "emu-cstream-tcp");
    tcpT.setDaemon(true);
    tcpT.start();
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

  // Standalone full-screen Cielo Climate Screen showcase (800x480 proportional, single-zone Civic).
  private void setupClimateScreenShowcase(boolean initialLight, boolean demoVol) {
    final FrameLayout root = new FrameLayout(this);
    root.setBackgroundColor(initialLight ? 0xFFE3E8F2 : 0xFF07090D);
    final CieloClimateScreen screen = new CieloClimateScreen(this);
    screen.setDemoMode(true);
    screen.setLightMode(initialLight, false);
    if (demoVol) {
      screen.showVolume(22, HeaderEvent.VOLUME_MAX);
    }
    android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
    int h = dm.heightPixels;
    int w = Math.round(h * 800f / 480f);
    if (w > dm.widthPixels) {
      w = dm.widthPixels;
      h = Math.round(w * 480f / 800f);
    }
    final FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, android.view.Gravity.CENTER);
    root.addView(screen, lp);
    root.post(new Runnable() {
      @Override
      public void run() {
        int iw = root.getWidth();
        int ih = root.getHeight();
        if (iw <= 100 || ih <= 100) return;
        int nw = Math.round(ih * 800f / 480f);
        int nh = ih;
        if (nw > iw) {
          nw = iw;
          nh = Math.round(iw * 480f / 800f);
        }
        lp.width = nw;
        lp.height = nh;
        screen.setLayoutParams(lp);
        root.requestLayout();
      }
    });
    setContentView(root);
    Log.i(TAG, "cielo climate screen showcase ready (light=" + initialLight + " demo_vol=" + demoVol + ")");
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

    // Main 800x480 HU frame (1200x720):
    //   bar_mode=bar     -> AA viewport inset ABOVE reserved 64px OEM climate bar
    //   bar_mode=bubbles -> full-screen AA with transparent floating auto-fading bubbles overlaid
    //   bar_mode=off     -> full-screen AA only
    String barMode = getIntent().getStringExtra("bar_mode");
    if (barMode == null || barMode.trim().length() == 0) barMode = "bar";
    barMode = barMode.trim().toLowerCase();
    final boolean liveFeed = getIntent().getBooleanExtra("live_feed", false);
    final String dhuFramePath = getIntent().getStringExtra("dhu_frame");
    boolean idle = getIntent().getBooleanExtra("idle", false);
    boolean demoMedia = getIntent().getBooleanExtra("demo_media", false);
    boolean demoVol = getIntent().getBooleanExtra("demo_vol", false);

    final ViewGroup mainFrame;
    final CieloAaBackdropView backdrop;
    final View mainContent;
    if (dhuFramePath != null && dhuFramePath.trim().length() > 0) {
      backdrop = null;
      final android.widget.ImageView dhuImg = new android.widget.ImageView(this);
      dhuImg.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
      dhuImg.setBackgroundColor(0xFF000000);
      mainContent = dhuImg;
      final java.io.File frameFile = new java.io.File(dhuFramePath.trim());
      final long[] lastMod = new long[] {-1L};
      dhuPollHandler = new android.os.Handler(android.os.Looper.getMainLooper());
      dhuPollTask = new Runnable() {
        @Override
        public void run() {
          if (isFinishing()) return;
          try {
            if (frameFile.isFile() && frameFile.length() > 0) {
              long lm = frameFile.lastModified();
              if (lm != lastMod[0]) {
                android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(frameFile.getAbsolutePath());
                if (bmp != null) {
                  lastMod[0] = lm;
                  dhuImg.setImageBitmap(bmp);
                }
              }
            }
          } catch (Throwable ignored) {}
          dhuPollHandler.postDelayed(this, 400L);
        }
      };
      dhuPollHandler.post(dhuPollTask);
    } else {
      backdrop = new CieloAaBackdropView(this);
      backdrop.setLightMode(initialLight);
      backdrop.setFullMapMode(getIntent().getBooleanExtra("fullmap", false));
      mainContent = backdrop;
    }

    final CieloClimateBar climateBar = new CieloClimateBar(this);
    climateBar.setDemoMode(true);
    climateBar.setAccentColor(0xFFFFD8B5);
    climateBar.setLightMode(initialLight, false);

    if ("bubbles".equals(barMode)) {
      FrameLayout fl = new FrameLayout(this);
      fl.addView(mainContent, new FrameLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
      climateBar.setBubbleMode(true);
      fl.addView(climateBar, new FrameLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, 64, android.view.Gravity.BOTTOM));
      mainFrame = fl;
    } else {
      android.widget.LinearLayout ll = new android.widget.LinearLayout(this);
      ll.setOrientation(android.widget.LinearLayout.VERTICAL);
      ll.addView(mainContent, new android.widget.LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
      if ("off".equals(barMode)) climateBar.setVisibility(View.GONE);
      ll.addView(climateBar, new android.widget.LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, 64));
      mainFrame = ll;
    }

    android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
    int availW = Math.max(800, dm.widthPixels - 96);
    int mainW = Math.min(1200, Math.round(availW * 0.56f));
    int mainH = Math.round(mainW * 480f / 800f);
    int clusterW = Math.min(876, availW - mainW - 28);
    int clusterH = Math.round(clusterW * 215f / 584f);

    final android.widget.LinearLayout.LayoutParams mainLp = new android.widget.LinearLayout.LayoutParams(mainW, mainH);
    mainLp.rightMargin = 28;
    root.addView(mainFrame, mainLp);

    // Right column: Cluster 584x215 frame + label
    final android.widget.LinearLayout rightCol = new android.widget.LinearLayout(this);
    rightCol.setOrientation(android.widget.LinearLayout.VERTICAL);
    rightCol.setGravity(android.view.Gravity.CENTER_HORIZONTAL);

    final android.widget.TextView title = new android.widget.TextView(this);
    title.setText(liveFeed
        ? "2019 Civic Cluster (584×215 · Live S20 FE)"
        : ("2019 Civic Cluster (584×215 · Cielo 18.x" + (idle ? " · Idle" : "") + ")"));
    title.setTextSize(14f);
    title.setTextColor(initialLight ? 0xFF334055 : 0xFF9AA6BC);
    title.setPadding(0, 0, 0, 12);
    rightCol.addView(title);

    final FrameLayout clusterFrame = new FrameLayout(this);
    clusterFrame.setBackgroundColor(android.graphics.Color.TRANSPARENT);
    final CieloClusterCard clusterCard = new CieloClusterCard(this);
    activeClusterCard = clusterCard;
    clusterCard.setLightMode(initialLight, false);
    if (liveFeed) {
      Feed.start();
      clusterCard.setDemoMode(false);
    } else if (!idle) {
      clusterCard.setDemoData();
      clusterCard.setClimateState(climateBar.snapshotState());
    } else {
      clusterCard.setDemoMode(true);
    }
    if (!liveFeed && demoMedia) {
      android.graphics.Bitmap demoArt = makeDemoCoverBitmap();
      clusterCard.setMedia("ocean eyes", "Billie Eilish", 0);
      try {
        java.lang.reflect.Field fArt = CieloClusterCard.class.getDeclaredField("mediaArtBmp");
        fArt.setAccessible(true);
        fArt.set(clusterCard, demoArt);
        java.lang.reflect.Field fProg = CieloClusterCard.class.getDeclaredField("mediaProgress");
        fProg.setAccessible(true);
        fProg.setFloat(clusterCard, 0.36f);
      } catch (Throwable ignored) {}
    }
    if (!liveFeed && demoVol) {
      clusterCard.showVolume(22, HeaderEvent.VOLUME_MAX);
    }
    clusterCard.startLive();
    clusterFrame.addView(clusterCard, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

    final FrameLayout bezelWrap = new FrameLayout(this);
    final CivicTachBezelView bezelView = new CivicTachBezelView(this);
    bezelWrap.addView(bezelView, new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    final FrameLayout.LayoutParams innerClusterLp = new FrameLayout.LayoutParams(
        clusterW, clusterH, android.view.Gravity.CENTER);
    bezelWrap.addView(clusterFrame, innerClusterLp);
    final int bezelH = Math.round(clusterW * 530f / 780f);
    final android.widget.LinearLayout.LayoutParams clusterLp = new android.widget.LinearLayout.LayoutParams(clusterW, bezelH);
    rightCol.addView(bezelWrap, clusterLp);

    final android.widget.LinearLayout.LayoutParams rightLp = new android.widget.LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    root.addView(rightCol, rightLp);

    // Re-fit both panels to actual laid-out content width (accounts for system bar / cutout insets on API 36).
    root.post(new Runnable() {
      @Override
      public void run() {
        int innerW = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight();
        if (innerW <= 200) return;
        int gap = 28;
        int mw = Math.min(1200, Math.round((innerW - gap) * 0.56f));
        int mh = Math.round(mw * 480f / 800f);
        int cw = Math.min(876, innerW - gap - mw);
        int bh = Math.round(cw * 530f / 780f);
        int icw = Math.round(cw * 584f / 780f);
        int ich = Math.round(cw * 215f / 780f);
        mainLp.width = mw;
        mainLp.height = mh;
        mainFrame.setLayoutParams(mainLp);
        clusterLp.width = cw;
        clusterLp.height = bh;
        bezelWrap.setLayoutParams(clusterLp);
        innerClusterLp.width = icw;
        innerClusterLp.height = ich;
        innerClusterLp.topMargin = Math.round(cw * 212f / 780f);
        innerClusterLp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
        clusterFrame.setLayoutParams(innerClusterLp);
        rightLp.width = cw;
        rightCol.setLayoutParams(rightLp);
        root.requestLayout();
      }
    });
    setContentView(root);

    climateBar.setThemeListener(new CieloClimateBar.ThemeListener() {
      @Override
      public void onThemeChanged(boolean light) {
        root.setBackgroundColor(light ? 0xFFE3E8F2 : 0xFF0B0E14);
        title.setTextColor(light ? 0xFF334055 : 0xFF9AA6BC);
        if (backdrop != null) backdrop.setLightMode(light, true);
        clusterCard.setLightMode(light);
      }
    });

    // Mirror interactive climateBar demo state into CieloClusterCard only when not testing pure idle or live feed
    if (!idle && !liveFeed) {
      final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
      final Runnable sync = new Runnable() {
        @Override
        public void run() {
          clusterCard.setClimateState(climateBar.snapshotState());
          h.postDelayed(this, 120);
        }
      };
      h.postDelayed(sync, 120);
    }
    Log.i(TAG, "cielo ultra showcase ready (light=" + initialLight + " bar_mode=" + barMode
        + " idle=" + idle + " live_feed=" + liveFeed + ")");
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

      // 2. Real Android Auto Cielo (18.3.665024 at 800x480) HORIZONTAL BOTTOM DOCK (matches live DHU!)
      int frosted = blend(0xEE282A2D, 0xF5F8F9FA, tb); // boardwalk_gray_868 / grey50
      int fg = blend(0xFFFAFAFA, 0xFF202124, tb);      // gearhead_sdk_tint_light / grey900
      int muted = blend(0xFFBDC1C6, 0xFF5F6368, tb);   // boardwalk_gray_400

      float inset = 12f; // cielo_insets = 8dp * 1.5x
      float dockH = 74f;
      float dockT = h - inset - dockH;
      float dockB = h - inset;
      p.setColor(frosted);
      r.set(inset, dockT, w - inset, dockB);
      c.drawRoundRect(r, dockH * 0.5f, dockH * 0.5f, p);

      float dockCy = dockT + dockH * 0.5f;
      // Left: Gemini 4-point sparkle icon
      float gx = inset + 42f, gy = dockCy, gr = 15f;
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

      // Center: App drawer dot grid + Maps + Spotify + Phone + Settings
      float appCx0 = w * 0.5f - 148f;
      float appStep = 74f;
      // 4-dot app drawer icon
      p.setColor(fg);
      for (int di = 0; di < 4; di++) {
        float dx = appCx0 + (di % 2 == 0 ? -7f : 7f);
        float dy = dockCy + (di < 2 ? -7f : 7f);
        c.drawCircle(dx, dy, 4.5f, p);
      }
      int[] badgeBg = {
          blend(0xFF1E3A5F, 0xFFD2E3FC, tb),
          blend(0xFF163A22, 0xFF1ED760, tb),
          blend(0xFF1A4329, 0xFF34A853, tb),
          blend(0xFF28354D, 0xFF39496B, tb)
      };
      int[] badgeFg = {
          blend(0xFF8AB4F8, 0xFF1A73E8, tb),
          0xFF0B1F12,
          0xFFFFFFFF,
          0xFFFFFFFF
      };
      String[] badgeGlyph = {"N", "♫", "☎", "⚙"};
      for (int i = 0; i < 4; i++) {
        float cx = appCx0 + (i + 1) * appStep;
        p.setColor(badgeBg[i]);
        r.set(cx - 24f, dockCy - 24f, cx + 24f, dockCy + 24f);
        c.drawRoundRect(r, 15f, 15f, p);
        p.setColor(badgeFg[i]);
        p.setTextAlign(android.graphics.Paint.Align.CENTER);
        p.setTypeface(tfBold);
        p.setTextSize(22f);
        c.drawText(badgeGlyph[i], cx, dockCy + 8f, p);
      }

      // Right: Notification count pill ("1") + Signal + Battery + Time ("1:34")
      float nCx = w - inset - 150f;
      p.setColor(blend(0xFF2B4C7E, 0xFFC2E7FF, tb));
      c.drawCircle(nCx, dockCy, 16f, p);
      p.setColor(blend(0xFFD2E3FC, 0xFF004A77, tb));
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfBold);
      p.setTextSize(15f);
      c.drawText("1", nCx, dockCy + 5.5f, p);

      float sX = w - inset - 112f;
      for (int i = 0; i < 4; i++) {
        float bh = 5f + i * 3f;
        p.setColor(i < 3 ? fg : muted);
        r.set(sX + i * 5f, dockCy - 2f - bh, sX + i * 5f + 3.5f, dockCy - 2f);
        c.drawRoundRect(r, 1.5f, 1.5f, p);
      }
      p.setColor(fg);
      p.setTextAlign(android.graphics.Paint.Align.RIGHT);
      p.setTypeface(tfMed);
      p.setTextSize(19f);
      c.drawText("1:34", w - inset - 24f, dockCy + 7f, p);

      // Content area cleanly ABOVE horizontal bottom dock
      float contentLeft = inset;
      float contentRight = w - inset;
      float mt = inset;
      float mb = dockT - inset;

      // 3. Left pane (~62%): Dark-teal Turn Card + ETA pill + Speed-limit pair
      float mw = Math.round((contentRight - contentLeft - inset) * 0.375f);
      float mapR = contentRight - mw - inset;

      // Dark-teal turn-by-turn banner (matches Google Maps live DHU!)
      float tCardW = Math.min(mapR - contentLeft, 580f);
      float tCardH = 122f;
      p.setColor(blend(0xFF0B5D51, 0xFF0D6E5F, tb));
      r.set(contentLeft, mt, contentLeft + tCardW, mt + tCardH);
      c.drawRoundRect(r, 28f, 28f, p);
      p.setTextAlign(android.graphics.Paint.Align.LEFT);
      p.setColor(0xFFFFFFFF);
      p.setTypeface(tfBold);
      p.setTextSize(42f);
      c.drawText("↰", contentLeft + 26f, mt + 72f, p);
      p.setTextSize(34f);
      c.drawText("0.1 mi", contentLeft + 88f, mt + 54f, p);
      p.setTypeface(tfMed);
      p.setTextSize(28f);
      p.setColor(0xFFE8F7F4);
      c.drawText("S Westgate Way", contentLeft + 88f, mt + 96f, p);

      // Floating ETA pill bottom-left of map
      float etaW = 340f, etaH = 62f;
      float etaT = mb - etaH;
      p.setColor(frosted);
      r.set(contentLeft, etaT, contentLeft + etaW, mb);
      c.drawRoundRect(r, etaH * 0.5f, etaH * 0.5f, p);
      p.setTextAlign(android.graphics.Paint.Align.LEFT);
      p.setColor(fg);
      p.setTypeface(tfMed);
      p.setTextSize(22f);
      c.drawText("✕   3 min · 0.8 mi · 1:37 AM", contentLeft + 26f, etaT + 39f, p);

      // Paired Speed-Limit + Current-Speed badge floating bottom-right of map
      float bW = 148f, bH = 66f;
      float bR = mapR - 8f, bB = mb - 68f;
      float bL = bR - bW, bT = bB - bH;
      p.setColor(frosted);
      r.set(bL, bT, bR, bB);
      c.drawRoundRect(r, 18f, 18f, p);
      p.setColor(0xFFFFFFFF);
      p.setStyle(android.graphics.Paint.Style.FILL);
      r.set(bL + 8f, bT + 8f, bL + 72f, bB - 8f);
      c.drawRoundRect(r, 12f, 12f, p);
      p.setColor(0xFF202124);
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfBold);
      p.setTextSize(22f);
      c.drawText("30", bL + 40f, bT + 34f, p);
      p.setTextSize(11f);
      c.drawText("MPH", bL + 40f, bT + 49f, p);
      p.setColor(muted);
      p.setTextSize(20f);
      c.drawText("--", bL + 110f, bT + 34f, p);
      p.setTextSize(11f);
      c.drawText("MPH", bL + 110f, bT + 49f, p);

      // 4. Right pane (~38%): Full-height warm Cielo Media Card (matches Boots on the Ground!)
      if (fullMapMode) return;
      float ml = contentRight - mw;
      float mh = mb - mt;
      float cardR = 36f; // coolwalk_dashboard_card_radius = 24dp * 1.5x

      r.set(ml, mt, ml + mw, mb);
      int washStart = blend(0xEE3A2F26, 0xF5EFE5DA, tb);
      int washEnd = blend(0xEE202124, 0xF5E5DBD0, tb);
      android.graphics.LinearGradient mediaWash = new android.graphics.LinearGradient(
          ml, mt, ml + mw, mb, washStart, washEnd, android.graphics.Shader.TileMode.CLAMP);
      p.setShader(mediaWash);
      c.drawRoundRect(r, cardR, cardR, p);
      p.setShader(null);

      // Centered large rounded square album art + tiny Spotify corner badge
      float artS = Math.min(mw - 96f, mh * 0.45f);
      float ax = ml + (mw - artS) * 0.5f, ay = mt + 26f;
      r.set(ax, ay, ax + artS, ay + artS);
      android.graphics.LinearGradient artGrad = new android.graphics.LinearGradient(
          ax, ay, ax + artS, ay + artS,
          new int[] {0xFFE8B06F, 0xFF8C5B32, 0xFF2B1C12}, null, android.graphics.Shader.TileMode.CLAMP);
      p.setShader(artGrad);
      c.drawRoundRect(r, 24f, 24f, p);
      p.setShader(null);
      p.setColor(0xFFFFFFFF);
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfBold);
      p.setTextSize(22f);
      c.drawText("BOOTS ON", ax + artS * 0.5f, ay + artS * 0.46f, p);
      c.drawText("THE GROUND", ax + artS * 0.5f, ay + artS * 0.62f, p);
      // Spotify badge bottom-right corner of cover art
      p.setColor(0xFF1ED760);
      c.drawCircle(ax + artS - 20f, ay + artS - 20f, 16f, p);
      p.setColor(0xFF0B1F12);
      p.setTextSize(15f);
      c.drawText("♫", ax + artS - 20f, ay + artS - 14f, p);

      // Centered title & artist
      float metaY = ay + artS + 44f;
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(tfBold);
      p.setTextSize(26f);
      p.setColor(fg);
      c.drawText("Boots on the Ground", ml + mw * 0.5f, metaY, p);
      p.setTypeface(tfReg);
      p.setTextSize(19f);
      p.setColor(muted);
      c.drawText("803Fresh", ml + mw * 0.5f, metaY + 30f, p);

      // Clean scrubber hairline
      float progY = metaY + 60f;
      float progL = ml + 26f, progR = ml + mw - 26f;
      p.setColor(blend(0x3DFFFFFF, 0x33202124, tb));
      r.set(progL, progY, progR, progY + 5f);
      c.drawRoundRect(r, 2.5f, 2.5f, p);
      p.setColor(blend(0xFFD8B594, 0xFF6B533F, tb));
      r.set(progL, progY, progL + (progR - progL) * 0.35f, progY + 5f);
      c.drawRoundRect(r, 2.5f, 2.5f, p);

      // Transport row matching real DHU: big warm Play pill + Prev + Next
      float ctrlY = mb - 46f;
      float ppW = 136f, ppH = 62f;
      float ppL = ml + 26f;
      r.set(ppL, ctrlY - ppH * 0.5f, ppL + ppW, ctrlY + ppH * 0.5f);
      p.setColor(blend(0xFFD8B594, 0xFF6B533F, tb));
      c.drawRoundRect(r, ppH * 0.5f, ppH * 0.5f, p);
      p.setColor(blend(0xFF201812, 0xFFFFFFFF, tb));
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTextSize(26f);
      c.drawText("▶", ppL + ppW * 0.5f, ctrlY + 9f, p);

      p.setColor(fg);
      p.setTextSize(26f);
      c.drawText("⏮", ml + mw - 122f, ctrlY + 9f, p);
      c.drawText("⏭", ml + mw - 52f, ctrlY + 9f, p);
    }
  }

  private static android.graphics.Bitmap makeDemoCoverBitmap() {
    int sz = 128;
    android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(sz, sz, android.graphics.Bitmap.Config.ARGB_8888);
    android.graphics.Canvas c = new android.graphics.Canvas(bmp);
    android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    p.setShader(new android.graphics.LinearGradient(0, 0, sz, sz,
        new int[] {0xFF1D4E89, 0xFF00A896, 0xFFFF6B6B}, new float[] {0f, 0.55f, 1f},
        android.graphics.Shader.TileMode.CLAMP));
    c.drawRect(0, 0, sz, sz, p);
    p.setShader(null);
    p.setColor(0x66FFE082);
    c.drawCircle(sz * 0.72f, sz * 0.28f, sz * 0.28f, p);
    p.setColor(0x55FFFFFF);
    c.drawCircle(sz * 0.42f, sz * 0.52f, sz * 0.22f, p);
    p.setColor(0xCCFFFFFF);
    c.drawCircle(sz * 0.42f, sz * 0.52f, sz * 0.12f, p);
    return bmp;
  }

  // Emulator-only 2019 Civic circular tachometer arc bezel matching the real instrument cluster photo.
  private static final class CivicTachBezelView extends View {
    private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.RectF arc = new android.graphics.RectF();

    CivicTachBezelView(android.content.Context ctx) { super(ctx); }

    @Override
    protected void onDraw(android.graphics.Canvas c) {
      float w = getWidth();
      float h = getHeight();
      if (w <= 0 || h <= 0) return;
      // Virtual 780x530 bezel coordinate space matching real 2019 Civic photo where 584x215 LCD sits inside the ring
      float s = w / 780f;
      c.save();
      c.scale(s, s);
      float vh = h / s;
      p.setStyle(android.graphics.Paint.Style.FILL);
      p.setColor(0xFF06070A);
      c.drawRoundRect(new android.graphics.RectF(0f, 0f, 780f, vh), 34f, 34f, p);

      float cx = 390f;
      float cy = 352f;
      float rad = 325f;
      arc.set(cx - rad, cy - rad, cx + rad, cy + rad);

      // Soft dark red inner tachometer glow ring
      p.setStyle(android.graphics.Paint.Style.STROKE);
      p.setStrokeWidth(26f);
      p.setColor(0xFF8C140A);
      c.drawArc(arc, 162f, 216f, false, p);

      // Outer white glowing arc
      p.setStrokeWidth(6f);
      p.setColor(0xFFDDE3EC);
      float rOut = rad + 17f;
      arc.set(cx - rOut, cy - rOut, cx + rOut, cy + rOut);
      c.drawArc(arc, 160f, 220f, false, p);

      // Crisp RPM numbers 0..8 wrapping completely OUTSIDE the 584x215 overlay
      p.setStyle(android.graphics.Paint.Style.FILL);
      p.setTextAlign(android.graphics.Paint.Align.CENTER);
      p.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD));
      p.setTextSize(23f);
      for (int i = 0; i <= 8; i++) {
        double deg = 168.0 + i * (204.0 / 8.0);
        double radA = Math.toRadians(deg);
        float tx = cx + (float) Math.cos(radA) * (rad - 34f);
        float ty = cy + (float) Math.sin(radA) * (rad - 34f) + 8f;
        p.setColor(i >= 7 ? 0xFFFF5A4F : 0xFFEAEFF7);
        c.drawText(String.valueOf(i), tx, ty, p);
      }

      // Top "0 mph" readout sitting right inside the arch above the 584x215 overlay
      p.setColor(0xFFFFFFFF);
      p.setTextSize(64f);
      c.drawText("0", cx + 4f, 192f, p);
      p.setColor(0xFFC7CDD6);
      p.setTextSize(19f);
      c.drawText("mph", cx + 54f, 188f, p);
      p.setTextSize(12.5f);
      c.drawText("x1000r/min", cx, 118f, p);

      // Idle tachometer needle near ~750 RPM
      double needleA = Math.toRadians(168.0 + 0.75 * (204.0 / 8.0));
      p.setStyle(android.graphics.Paint.Style.STROKE);
      p.setStrokeWidth(5f);
      p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
      p.setColor(0xFFFF6A2B);
      c.drawLine(cx + (float) Math.cos(needleA) * (rad - 14f),
                 cy + (float) Math.sin(needleA) * (rad - 14f),
                 cx + (float) Math.cos(needleA) * (rad + 24f),
                 cy + (float) Math.sin(needleA) * (rad + 24f), p);

      // Bottom factory strip (65°F · 165654 miles · 10:38)
      p.setStyle(android.graphics.Paint.Style.FILL);
      p.setColor(0xFFDDE3EC);
      p.setTextSize(21f);
      c.drawText("65°F", 268f, 466f, p);
      c.drawText("165654 miles", 404f, 466f, p);
      c.drawText("10:38", 548f, 466f, p);
      c.restore();
    }
  }
}
