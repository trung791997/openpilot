package com.starpilot.aaroad;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.Looper;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.egl.EGLSurface;

// One-shot diagnostic probe, NOT a feature: can the AA video decoder's frames be taken through a GL texture on this
// head unit (Android 4.2.2, Tegra 3) and still reach the center screen? Today ProjectionRenderer.updateCodec() does
// MediaCodec.configure(format, surfaceView.getHolder().getSurface(), null, 0) and the decoded 800x480 frames go straight
// to a SurfaceView hardware overlay, where nothing of ours can read them (the cluster map would want them).
//
// Armed only when /data/local/tmp/waa_vidprobe exists at the time of a configure call; without that file this class
// only logs once at install and its configure hook returns at once, so the AA app behaves exactly as before.
// When armed, the hook swaps configure's Surface argument for one backed by a SurfaceTexture of ours. A render thread
// with its own EGL (EGL10: it exists on API 17, no EGL14 needed) then draws each frame as a full-screen quad
// (samplerExternalOES) into an EGL window surface made on the ORIGINAL Surface, so the center screen still shows the
// video, and every 5 s also renders the frame into an 800x480 FBO and glReadPixels it, timed. The first three
// captures go to /data/local/tmp/vidprobe_N.png. Logs: "waa: vidprobe ..." lines, each kind at most one per 5 s.
//
// RECOVERY: a configured codec cannot be un-swapped. If the swap misbehaves (blank center screen), delete
// /data/local/tmp/waa_vidprobe and restart the AA app (or reboot the head unit); the next configure is then untouched.
// If rendering fails after the swap (no frame within 3 s of codec start, or repeated GL errors) the probe logs
// "waa: vidprobe FAILED ..." and stops drawing; the swapped surface stays alive (frames are still drained when GL
// works) but the center screen may be frozen or black until the restart above.
final class VidProbe {
  private static final String ARM_FILE = "/data/local/tmp/waa_vidprobe";
  private static final String PNG_FMT = "/data/local/tmp/vidprobe_%d.png";
  private static final int W = 800, H = 480;
  private static final long LOG_GAP_MS = 5000, CAPTURE_GAP_MS = 5000, WATCHDOG_MS = 3000;
  private static final int MAX_BAD = 10, PNGS = 3;

  // /data/local/tmp is shell-owned 0771, so the AA app's uid cannot create files there (2026-12-18 car run: all
  // three PNGs failed with EACCES). Use a file there only if it already exists and is writable (pre-created 0666
  // by root); otherwise write into this app's own data dir, /data/data/<process>/vidprobe_N.png (pull with su).
  private static FileOutputStream openPng(int n) throws java.io.IOException {
    File tmp = new File(String.format(java.util.Locale.US, PNG_FMT, n));
    if (tmp.exists() && tmp.canWrite()) return new FileOutputStream(tmp);
    File own = new File("/data/data/" + processName() + "/vidprobe_" + n + ".png");
    Xlog.log("waa: vidprobe png -> " + own.getPath());
    return new FileOutputStream(own);
  }

  private static String processName() {
    try {
      byte[] b = new byte[256];
      java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline");
      int len;
      try {
        len = in.read(b);
      } finally {
        in.close();
      }
      int end = 0;
      while (end < len && b[end] != 0 && b[end] != ':') end++;
      return new String(b, 0, end, "US-ASCII");
    } catch (Throwable t) {
      return "com.mitsubishielectric.ada.app.androidauto";
    }
  }
  private static final int EGL_RENDERABLE_TYPE = 0x3040, EGL_OPENGL_ES2_BIT = 4, EGL_CONTEXT_CLIENT_VERSION = 0x3098;

  private static boolean installed;
  private static Session cur; // guarded by VidProbe.class

  static synchronized void install(String pkg, ClassLoader cl) {
    if (installed) return;
    installed = true;
    try {
      XposedHelpers.findAndHookMethod("android.media.MediaCodec", cl, "configure",
          MediaFormat.class, Surface.class, MediaCrypto.class, int.class, new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
          try {
            onConfigure(param);
          } catch (Throwable t) {
            // Never let the probe break the app's own configure call.
            Xlog.log("waa: vidprobe configure hook error: " + t);
          }
        }
      });
      XposedHelpers.findAndHookMethod("android.media.MediaCodec", cl, "start", new XC_MethodHook() {
        @Override
        protected void afterHookedMethod(MethodHookParam param) {
          try {
            Session s;
            synchronized (VidProbe.class) { s = cur; }
            if (s != null && s.codec == param.thisObject) s.startWatchdog();
          } catch (Throwable t) {
            Xlog.log("waa: vidprobe start hook error: " + t);
          }
        }
      });
      Xlog.log("waa: vidprobe installed (armed=" + new File(ARM_FILE).exists() + ")");
    } catch (Throwable t) {
      Xlog.log("waa: vidprobe install failed: " + t);
    }
  }

  private static synchronized void onConfigure(XC_MethodHook.MethodHookParam param) {
    if (!new File(ARM_FILE).exists()) return;
    MediaFormat fmt = (MediaFormat) param.args[0];
    Object orig = param.args[1];
    if (fmt == null || !(orig instanceof Surface)) return;
    if ((((Integer) param.args[3]) & MediaCodec.CONFIGURE_FLAG_ENCODE) != 0) return;
    String mime = fmt.getString(MediaFormat.KEY_MIME);
    if (!"video/avc".equals(mime)) return;
    Surface origSurface = (Surface) orig;
    if (cur != null && cur.mySurface == origSurface) return; // our own surface coming back: leave it
    // A new configure (new codec, or same Surface again): the old session's EGL window surface may still be connected
    // to the original Surface, which would make eglCreateWindowSurface fail, so release it first and wait for that.
    if (cur != null) {
      cur.release();
      cur = null;
    }
    if (!origSurface.isValid()) {
      Xlog.log("waa: vidprobe not swapping: original surface invalid");
      return;
    }
    int w = W, h = H;
    try {
      w = fmt.getInteger(MediaFormat.KEY_WIDTH);
      h = fmt.getInteger(MediaFormat.KEY_HEIGHT);
    } catch (Throwable ignored) {
      // format without size: keep 800x480
    }
    Session s = new Session(origSurface, param.thisObject, w, h);
    if (!s.setup()) return; // failed before commit: arg[1] stays the app's own Surface
    cur = s;
    param.args[1] = s.mySurface; // commit
    Xlog.log("waa: vidprobe swap ok surface=" + s.surfW + "x" + s.surfH);
  }

  // Everything GL lives on one thread with its own Looper; SurfaceTexture delivers onFrameAvailable to that Looper
  // (API 17 has no setOnFrameAvailableListener(listener, handler); it uses the Looper of the creating thread).
  private static final class Session implements SurfaceTexture.OnFrameAvailableListener, Runnable {
    final Surface orig;
    final Object codec;
    final int bufW, bufH;
    Surface mySurface;
    int surfW, surfH;

    private Thread thread;
    private Handler handler;
    private Looper looper;
    private volatile boolean failed, released;
    private volatile long frames; // frames drawn
    private volatile long frameEvents; // onFrameAvailable calls
    private String setupError;

    private EGL10 egl;
    private EGLDisplay dpy;
    private EGLContext ctx;
    private EGLSurface win = EGL10.EGL_NO_SURFACE;
    private SurfaceTexture st;
    private int oesTex, prog, fboTex, fbo;
    private int aPos, aTex, uMat, uSamp;
    private final float[] mat = new float[16];
    private FloatBuffer quad;
    private ByteBuffer pix;
    private String renderer = "?";

    private long lastLogMs, lastCapMs, lastErrLogMs, logFrames, logT0Ms;
    private long readbackMs = -1;
    private int captures, bad;

    Session(Surface orig, Object codec, int w, int h) {
      this.orig = orig;
      this.codec = codec;
      this.bufW = w;
      this.bufH = h;
    }

    // Returns true when the whole GL chain exists and mySurface is ready to be handed to the codec.
    boolean setup() {
      final CountDownLatch done = new CountDownLatch(1);
      final boolean[] ok = new boolean[1];
      thread = new Thread("vidprobe-gl") {
        @Override
        public void run() {
          Looper.prepare();
          looper = Looper.myLooper();
          handler = new Handler(looper);
          try {
            ok[0] = initGl();
          } catch (Throwable t) {
            setupError = String.valueOf(t);
            ok[0] = false;
          }
          if (!ok[0]) teardownGl();
          done.countDown();
          if (ok[0]) Looper.loop();
        }
      };
      thread.start();
      boolean timedOut = false;
      try {
        timedOut = !done.await(3000, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        timedOut = true;
      }
      if (timedOut || !ok[0]) {
        Xlog.log("waa: vidprobe swap failed before commit, not swapping: "
            + (timedOut ? "setup timeout" : setupError));
        released = true;
        if (looper != null) looper.quit();
        return false;
      }
      return true;
    }

    private boolean initGl() {
      egl = (EGL10) EGLContext.getEGL();
      dpy = egl.eglGetDisplay(EGL10.EGL_DEFAULT_DISPLAY);
      int[] ver = new int[2];
      if (!egl.eglInitialize(dpy, ver)) return fail("eglInitialize", egl.eglGetError());
      int[] cfgAttr = {
          EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
          EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE};
      EGLConfig[] cfgs = new EGLConfig[1];
      int[] n = new int[1];
      if (!egl.eglChooseConfig(dpy, cfgAttr, cfgs, 1, n) || n[0] < 1) return fail("eglChooseConfig", egl.eglGetError());
      ctx = egl.eglCreateContext(dpy, cfgs[0], EGL10.EGL_NO_CONTEXT,
          new int[] {EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE});
      if (ctx == null || ctx == EGL10.EGL_NO_CONTEXT) return fail("eglCreateContext", egl.eglGetError());
      // The window surface on the ORIGINAL Surface: the codec has not been connected to it (it will get our Surface),
      // so the producer slot is free for EGL.
      win = egl.eglCreateWindowSurface(dpy, cfgs[0], orig, new int[] {EGL10.EGL_NONE});
      if (win == null || win == EGL10.EGL_NO_SURFACE) return fail("eglCreateWindowSurface", egl.eglGetError());
      if (!egl.eglMakeCurrent(dpy, win, win, ctx)) return fail("eglMakeCurrent", egl.eglGetError());
      int[] q = new int[1];
      egl.eglQuerySurface(dpy, win, EGL10.EGL_WIDTH, q);
      surfW = q[0];
      egl.eglQuerySurface(dpy, win, EGL10.EGL_HEIGHT, q);
      surfH = q[0];
      String r = GLES20.glGetString(GLES20.GL_RENDERER);
      if (r != null) renderer = r;

      prog = buildProgram();
      if (prog == 0) return fail("shader", GLES20.glGetError());
      aPos = GLES20.glGetAttribLocation(prog, "aPos");
      aTex = GLES20.glGetAttribLocation(prog, "aTex");
      uMat = GLES20.glGetUniformLocation(prog, "uMat");
      uSamp = GLES20.glGetUniformLocation(prog, "uTex");
      float[] v = {-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1}; // x y s t, triangle strip
      quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
      quad.put(v).position(0);

      int[] t = new int[1];
      GLES20.glGenTextures(1, t, 0);
      oesTex = t[0];
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
      GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

      // 800x480 RGBA FBO for the readback.
      GLES20.glGenTextures(1, t, 0);
      fboTex = t[0];
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
      GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, W, H, 0, GLES20.GL_RGBA,
          GLES20.GL_UNSIGNED_BYTE, null);
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
      GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
      GLES20.glGenFramebuffers(1, t, 0);
      fbo = t[0];
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
      GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0);
      int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
      if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) return fail("fbo status", status);
      pix = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.nativeOrder());

      st = new SurfaceTexture(oesTex); // created on this thread: callbacks come to this Looper
      try {
        st.setDefaultBufferSize(bufW, bufH);
      } catch (Throwable ignored) {
        // optional hint only
      }
      st.setOnFrameAvailableListener(this);
      mySurface = new Surface(st);
      int err = GLES20.glGetError();
      if (err != 0) return fail("gl setup", err);
      return true;
    }

    private boolean fail(String what, int code) {
      setupError = what + " error=0x" + Integer.toHexString(code);
      return false;
    }

    private int buildProgram() {
      String vs = "uniform mat4 uMat; attribute vec4 aPos; attribute vec2 aTex; varying vec2 vTex;"
          + "void main(){ gl_Position = aPos; vTex = (uMat * vec4(aTex, 0.0, 1.0)).xy; }";
      String fs = "#extension GL_OES_EGL_image_external : require\n"
          + "precision mediump float; varying vec2 vTex; uniform samplerExternalOES uTex;"
          + "void main(){ gl_FragColor = texture2D(uTex, vTex); }";
      int v = compile(GLES20.GL_VERTEX_SHADER, vs), f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
      if (v == 0 || f == 0) return 0;
      int p = GLES20.glCreateProgram();
      GLES20.glAttachShader(p, v);
      GLES20.glAttachShader(p, f);
      GLES20.glLinkProgram(p);
      int[] ok = new int[1];
      GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
      if (ok[0] == 0) {
        setupError = "link: " + GLES20.glGetProgramInfoLog(p);
        return 0;
      }
      return p;
    }

    private int compile(int type, String src) {
      int s = GLES20.glCreateShader(type);
      GLES20.glShaderSource(s, src);
      GLES20.glCompileShader(s);
      int[] ok = new int[1];
      GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
      if (ok[0] == 0) {
        setupError = "compile: " + GLES20.glGetShaderInfoLog(s);
        return 0;
      }
      return s;
    }

    // ---- running ----

    // Arms the "no frame within 3 s of start" check; called after MediaCodec.start() on our codec.
    void startWatchdog() {
      final Handler h = handler;
      if (h == null || released) return;
      h.postDelayed(this, WATCHDOG_MS);
    }

    @Override
    public void run() { // watchdog
      if (released || failed) return;
      if (frameEvents == 0) stopFailed("no onFrameAvailable within " + WATCHDOG_MS + " ms of codec start");
    }

    @Override
    public void onFrameAvailable(SurfaceTexture t) {
      frameEvents++;
      final Handler h = handler;
      if (h == null || released) return;
      h.post(new Runnable() {
        @Override
        public void run() {
          drawFrame();
        }
      });
    }

    private void drawFrame() {
      if (released) return;
      try {
        if (!egl.eglMakeCurrent(dpy, win, win, ctx)) {
          badFrame("eglMakeCurrent", egl.eglGetError());
          return;
        }
        st.updateTexImage(); // always consume, even after FAILED, so the codec output queue never stalls
        if (failed) return;
        st.getTransformMatrix(mat);
        long now = System.currentTimeMillis();
        if (frames == 0) {
          logT0Ms = now;
          logFrames = 0;
        }
        boolean capture = frames == 0 || now - lastCapMs >= CAPTURE_GAP_MS;
        if (capture) {
          lastCapMs = now;
          captureFrame();
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, surfW, surfH);
        drawQuad();
        int glErr = GLES20.glGetError();
        if (glErr != 0) {
          badFrame("gl", glErr);
          return;
        }
        if (!egl.eglSwapBuffers(dpy, win)) {
          badFrame("eglSwapBuffers", egl.eglGetError());
          return;
        }
        bad = 0;
        frames++;
        logFrames++;
        if (capture || now - lastLogMs >= LOG_GAP_MS) {
          if (now - lastLogMs >= LOG_GAP_MS || lastLogMs == 0) {
            double secs = Math.max(0.001, (now - logT0Ms) / 1000.0);
            Xlog.log("waa: vidprobe fps=" + String.format(java.util.Locale.US, "%.1f", logFrames / secs)
                + " frames=" + frames + " readback_ms=" + readbackMs + " egl=" + renderer);
            lastLogMs = now;
            logT0Ms = now;
            logFrames = 0;
          }
        }
      } catch (Throwable t) {
        badFrame("exception " + t, 0);
      }
    }

    private void drawQuad() {
      GLES20.glUseProgram(prog);
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
      GLES20.glUniform1i(uSamp, 0);
      GLES20.glUniformMatrix4fv(uMat, 1, false, mat, 0);
      quad.position(0);
      GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad);
      GLES20.glEnableVertexAttribArray(aPos);
      quad.position(2);
      GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad);
      GLES20.glEnableVertexAttribArray(aTex);
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
      GLES20.glDisableVertexAttribArray(aPos);
      GLES20.glDisableVertexAttribArray(aTex);
    }

    // Renders the current frame into the 800x480 FBO and reads it back (timed). First PNGS captures go to files.
    private void captureFrame() {
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
      GLES20.glViewport(0, 0, W, H);
      drawQuad();
      pix.clear();
      long t0 = System.nanoTime();
      GLES20.glReadPixels(0, 0, W, H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pix);
      readbackMs = (System.nanoTime() - t0) / 1000000L;
      int err = GLES20.glGetError();
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
      if (err != 0) {
        logErr("readback gl error", err);
        return;
      }
      if (captures < PNGS) {
        captures++;
        writePng(captures);
      }
    }

    private void writePng(int n) {
      FileOutputStream out = null;
      try {
        int[] argb = new int[W * H];
        pix.position(0);
        for (int y = 0; y < H; y++) { // glReadPixels is bottom-up: flip
          int dst = (H - 1 - y) * W;
          for (int x = 0; x < W; x++) {
            int r = pix.get() & 0xff, g = pix.get() & 0xff, b = pix.get() & 0xff;
            pix.get();
            argb[dst + x] = 0xff000000 | (r << 16) | (g << 8) | b;
          }
        }
        Bitmap bm = Bitmap.createBitmap(argb, W, H, Bitmap.Config.ARGB_8888);
        out = openPng(n);
        bm.compress(Bitmap.CompressFormat.PNG, 100, out);
        bm.recycle();
      } catch (Throwable t) {
        logErr("png write failed " + t, 0);
      } finally {
        if (out != null) {
          try {
            out.close();
          } catch (Throwable ignored) {
            // nothing to do
          }
        }
      }
    }

    private void badFrame(String what, int code) {
      logErr(what, code);
      if (++bad >= MAX_BAD) stopFailed("repeated errors, last " + what + " 0x" + Integer.toHexString(code));
    }

    private void logErr(String what, int code) {
      long now = System.currentTimeMillis();
      if (now - lastErrLogMs < LOG_GAP_MS) return;
      lastErrLogMs = now;
      Xlog.log("waa: vidprobe error " + what + " code=0x" + Integer.toHexString(code));
    }

    private void stopFailed(String why) {
      if (failed) return;
      failed = true;
      Xlog.log("waa: vidprobe FAILED " + why + " (frames=" + frames
          + "); delete " + ARM_FILE + " and restart the AA app or reboot to recover");
    }

    // Called from the configure hook thread when a newer configure replaces this session. Blocks until the GL thread has
    // freed the EGL window surface, so the next one can attach to the same Surface.
    void release() {
      released = true;
      final Handler h = handler;
      if (h == null) return;
      h.removeCallbacks(this);
      h.post(new Runnable() {
        @Override
        public void run() {
          teardownGl();
          if (looper != null) looper.quit();
        }
      });
      try {
        thread.join(1500);
      } catch (InterruptedException ignored) {
        // proceed
      }
    }

    private void teardownGl() {
      try {
        if (st != null) {
          st.setOnFrameAvailableListener(null);
        }
        if (mySurface != null) mySurface.release();
        if (st != null) st.release();
        if (egl != null && dpy != null) {
          egl.eglMakeCurrent(dpy, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
          if (win != null && win != EGL10.EGL_NO_SURFACE) egl.eglDestroySurface(dpy, win);
          if (ctx != null && ctx != EGL10.EGL_NO_CONTEXT) egl.eglDestroyContext(dpy, ctx);
          egl.eglTerminate(dpy);
        }
      } catch (Throwable t) {
        Xlog.log("waa: vidprobe teardown error: " + t);
      }
      win = EGL10.EGL_NO_SURFACE;
      ctx = EGL10.EGL_NO_CONTEXT;
    }
  }

  private VidProbe() {}
}
