package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import java.io.DataInputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

// H.264 (OMX.google.h264.decoder -> ByteBuffer YUV420 -> Tegra 3 OpenGL ES 2.0 GPU YUV shader)
// + legacy JPEG cluster overlay inside externaldisplay.
// Uses software H.264 decode to ByteBuffer so it never contends with Android Auto's Tegra 3
// hardware VDE decoder (OMX.Nvidia.h264.decode), then uploads Y/U/V planes directly to GLES 2.0
// textures (0% CPU color conversion, zero Bitmap/Canvas copies, avoids Tegra 3 SurfaceView
// gralloc YUV stride tiling bug).
// Stays GONE when idle (zero overhead); shows automatically when frames arrive on @"aaroad.cstream"
// and hides 4 s after idle. All MediaCodec calls run strictly on a single HandlerThread.
final class ClusterStreamView extends FrameLayout {
  private static final long IDLE_HIDE_MS = 4000;
  private static final int VIDEO_W = 576;
  private static final int VIDEO_H = 192;
  private static final int TOP_PAD = 24;
  private static final int MAX_PENDING_PACKETS = 4;

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final HandlerThread codecThread;
  private final Handler codecHandler;
  private final YuvGlView glView;
  private final FrameLayer jpegLayer;
  private final AtomicInteger pendingPackets = new AtomicInteger(0);

  // Owned exclusively by codecThread (no cross-thread MediaCodec access).
  private long nativeH264;
  private boolean nativeFirstFrameLogged;
  private MediaCodec decoder;
  private ByteBuffer[] inputBuffers;
  private ByteBuffer[] outputBuffers;
  private final MediaCodec.BufferInfo drainInfo = new MediaCodec.BufferInfo();
  private int outW = VIDEO_W;
  private int outH = VIDEO_H;
  private int outStride = VIDEO_W;
  private int outSliceH = VIDEO_H;
  private int outColorFmt = 19; // COLOR_FormatYUV420Planar (I420)
  private byte[] yuvTmp;
  private long renderedFrames;
  private int idleDrainTicks;
  private byte[] cachedSps;
  private byte[] cachedPps;
  private byte[] activeSps;
  private byte[] activePps;
  private boolean readerStarted;
  private volatile boolean modeAllowed = true;

  void setModeAllowed(boolean allowed) {
    this.modeAllowed = allowed;
    if (!allowed) {
      ui.removeCallbacks(hideTask);
      ui.post(hideTask);
    }
  }

  private final Runnable drainTick = new Runnable() {
    @Override
    public void run() {
      if (nativeH264 != 0L || decoder == null) return;
      if (drainOutputsOnCodecThread() > 0) {
        idleDrainTicks = 0;
        codecHandler.postDelayed(this, 4);
      } else if (++idleDrainTicks < 8) {
        codecHandler.postDelayed(this, 8);
      }
    }
  };

  private final Runnable releaseTask = new Runnable() {
    @Override
    public void run() {
      releaseDecoderOnCodecThread();
    }
  };

  private final Runnable hideTask = new Runnable() {
    @Override
    public void run() {
      if (getVisibility() != View.GONE) {
        setVisibility(View.GONE);
        glView.setVisibility(View.GONE);
        jpegLayer.setVisibility(View.GONE);
        jpegLayer.clearJpeg();
        postReleaseDecoder();
        Xlog.log("aaroad: cstream idle -> hidden");
      }
    }
  };

  ClusterStreamView(Context ctx) {
    super(ctx);
    setBackgroundColor(Color.BLACK);
    setVisibility(View.GONE);
    NativeNeon.ensureLoaded(ctx);

    codecThread = new HandlerThread("cstream-codec");
    codecThread.setDaemon(true);
    codecThread.start();
    codecHandler = new Handler(codecThread.getLooper());

    LayoutParams flp = new LayoutParams(VIDEO_W, VIDEO_H, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    flp.topMargin = TOP_PAD;

    glView = new YuvGlView(ctx);
    glView.setZOrderMediaOverlay(true);
    glView.setVisibility(View.GONE);
    addView(glView, flp);

    jpegLayer = new FrameLayer(ctx);
    jpegLayer.setVisibility(View.GONE);
    addView(jpegLayer, flp);

    startReader();
  }

  private void postReleaseDecoder() {
    codecHandler.removeCallbacks(drainTick);
    codecHandler.post(releaseTask);
  }

  private void touchVisible(final boolean isH264) {
    if (!modeAllowed) return;
    ui.post(new Runnable() {
      @Override
      public void run() {
        if (!modeAllowed) return;
        if (getVisibility() != View.VISIBLE) setVisibility(View.VISIBLE);
        if (isH264) {
          if (glView.getVisibility() != View.VISIBLE) glView.setVisibility(View.VISIBLE);
          if (jpegLayer.getVisibility() != View.GONE) jpegLayer.setVisibility(View.GONE);
        } else {
          if (jpegLayer.getVisibility() != View.VISIBLE) jpegLayer.setVisibility(View.VISIBLE);
          if (glView.getVisibility() != View.GONE) glView.setVisibility(View.GONE);
        }
        ui.removeCallbacks(hideTask);
        ui.postDelayed(hideTask, IDLE_HIDE_MS);
      }
    });
  }

  private void startReader() {
    if (readerStarted) return;
    readerStarted = true;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        byte[] buf = new byte[ClusterStreamRelay.MAX_FRAME];
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        while (true) {
          if (new File(ClusterStreamRelay.KILL_FILE).exists()) {
            postReleaseDecoder();
            sleepQuiet(5000);
            continue;
          }
          LocalSocket s = null;
          try {
            s = new LocalSocket();
            s.connect(new LocalSocketAddress(ClusterStreamRelay.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
            DataInputStream in = new DataInputStream(s.getInputStream());
            long frames = 0;
            while (true) {
              int len = in.readInt();
              if (len <= 0 || len > ClusterStreamRelay.MAX_FRAME) break;
              in.readFully(buf, 0, len);
              if (len >= 4 && buf[0] == (byte) 0xFF && buf[1] == (byte) 0xD8) {
                final Bitmap bmp = BitmapFactory.decodeByteArray(buf, 0, len, opts);
                if (bmp != null) {
                  frames++;
                  if (frames == 1) Xlog.log("aaroad: cstream JPEG first frame " + bmp.getWidth() + "x" + bmp.getHeight());
                  jpegLayer.postJpegBitmap(bmp);
                  touchVisible(false);
                }
              } else if (len >= 5 && isAnnexB(buf, len)) {
                touchVisible(true);
                enqueueH264Packet(buf, len);
                frames++;
                if (frames == 1) Xlog.log("aaroad: cstream H264 first packet (" + len + " B)");
              }
            }
          } catch (Throwable ignored) {
          } finally {
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
          }
          sleepQuiet(1500);
        }
      }
    }, "cstream-view");
    t.setDaemon(true);
    t.start();
  }

  private void enqueueH264Packet(byte[] buf, int len) {
    boolean important = isConfigOnly(buf, len) || containsIdr(buf, len);
    if (!important && pendingPackets.get() >= MAX_PENDING_PACKETS) {
      return;
    }
    final byte[] copy = new byte[len];
    System.arraycopy(buf, 0, copy, 0, len);
    pendingPackets.incrementAndGet();
    codecHandler.post(new Runnable() {
      @Override
      public void run() {
        try {
          handleH264PacketOnCodecThread(copy, copy.length);
        } finally {
          pendingPackets.decrementAndGet();
        }
      }
    });
  }

  private static boolean isAnnexB(byte[] b, int len) {
    return len >= 4 && b[0] == 0 && b[1] == 0 && (b[2] == 1 || (b[2] == 0 && b[3] == 1));
  }

  private void extractSpsPps(byte[] data, int len) {
    int i = 0;
    while (i < len - 4) {
      int sc = startCodeLen(data, i, len);
      if (sc == 0) { i++; continue; }
      int nalStart = i;
      int nalType = data[i + sc] & 0x1F;
      int next = i + sc;
      while (next < len - 3 && startCodeLen(data, next, len) == 0) next++;
      if (next >= len - 3) next = len;
      if (nalType == 7) {
        cachedSps = new byte[next - nalStart];
        System.arraycopy(data, nalStart, cachedSps, 0, cachedSps.length);
      } else if (nalType == 8) {
        cachedPps = new byte[next - nalStart];
        System.arraycopy(data, nalStart, cachedPps, 0, cachedPps.length);
      }
      i = next;
    }
  }

  private static int startCodeLen(byte[] d, int pos, int len) {
    if (pos + 3 < len && d[pos] == 0 && d[pos + 1] == 0 && d[pos + 2] == 0 && d[pos + 3] == 1) return 4;
    if (pos + 2 < len && d[pos] == 0 && d[pos + 1] == 0 && d[pos + 2] == 1) return 3;
    return 0;
  }

  private static boolean isConfigOnly(byte[] d, int len) {
    int sc = startCodeLen(d, 0, len);
    if (sc == 0 || sc >= len) return false;
    int t = d[sc] & 0x1F;
    return (t == 7 || t == 8) && !containsSlice(d, len);
  }

  private static boolean containsSlice(byte[] d, int len) {
    int i = 0;
    while (i < len - 4) {
      int sc = startCodeLen(d, i, len);
      if (sc > 0) {
        int t = d[i + sc] & 0x1F;
        if (t == 1 || t == 5) return true;
        i += sc;
      } else {
        i++;
      }
    }
    return false;
  }

  private static boolean containsIdr(byte[] d, int len) {
    int i = 0;
    while (i < len - 4) {
      int sc = startCodeLen(d, i, len);
      if (sc > 0) {
        int t = d[i + sc] & 0x1F;
        if (t == 5) return true;
        i += sc;
      } else {
        i++;
      }
    }
    return false;
  }

  private static boolean containsNalType(byte[] d, int len, int target) {
    int i = 0;
    while (i < len - 4) {
      int sc = startCodeLen(d, i, len);
      if (sc > 0) {
        if ((d[i + sc] & 0x1F) == target) return true;
        i += sc;
      } else {
        i++;
      }
    }
    return false;
  }

  private void handleH264PacketOnCodecThread(byte[] data, int len) {
    extractSpsPps(data, len);
    boolean configOnly = isConfigOnly(data, len);

    if (nativeH264 != 0L) {
      int rc = NativeNeon.h264Decode(nativeH264, data, len);
      if (rc > 0) {
        renderedFrames++;
        if (!nativeFirstFrameLogged) {
          nativeFirstFrameLogged = true;
          Xlog.log("aaroad: cstream NEON H264 first frame uploaded directly to GPU!");
        }
        glView.setNativeFrameReady(nativeH264);
      } else if (rc < 0 && !configOnly) {
        Xlog.log("aaroad: cstream NEON H264 decode rc=" + rc);
      }
      return;
    }

    if (decoder != null && cachedSps != null && cachedPps != null
        && (!java.util.Arrays.equals(cachedSps, activeSps) || !java.util.Arrays.equals(cachedPps, activePps))) {
      Xlog.log("aaroad: cstream H264 SPS/PPS changed -> reconfiguring decoder");
      releaseDecoderOnCodecThread();
    }

    if (decoder == null && nativeH264 == 0L) {
      if (cachedSps == null || cachedPps == null) return;
      if (!initDecoderOnCodecThread()) return;
      if (nativeH264 != 0L) {
        // Feed cached SPS/PPS only when not already present in the first packet.
        if (!containsNalType(data, len, 7) && cachedSps != null) {
          NativeNeon.h264Decode(nativeH264, cachedSps, cachedSps.length);
        }
        if (!containsNalType(data, len, 8) && cachedPps != null) {
          NativeNeon.h264Decode(nativeH264, cachedPps, cachedPps.length);
        }
        if (!configOnly) {
          int rc = NativeNeon.h264Decode(nativeH264, data, len);
          if (rc > 0) {
            renderedFrames++;
            if (!nativeFirstFrameLogged) {
              nativeFirstFrameLogged = true;
              Xlog.log("aaroad: cstream NEON H264 first frame uploaded directly to GPU!");
            }
            glView.setNativeFrameReady(nativeH264);
          }
        }
        return;
      }
      if (configOnly) return;
    } else if (configOnly) {
      try {
        decoder.flush();
      } catch (Throwable t) {
        Xlog.log("aaroad: cstream H264 flush error: " + t);
        releaseDecoderOnCodecThread();
      }
      return;
    }

    boolean isIdr = containsIdr(data, len);
    MediaCodec c = decoder;
    if (c == null) return;
    try {
      drainOutputsOnCodecThread();
      int inIdx = -1;
      int attempts = isIdr ? 4 : 2;
      long waitUs = isIdr ? 10000 : 4000;
      for (int a = 0; a < attempts && inIdx < 0; a++) {
        inIdx = c.dequeueInputBuffer(waitUs);
        if (inIdx < 0) drainOutputsOnCodecThread();
      }
      if (inIdx >= 0) {
        ByteBuffer inBuf = inputBuffers[inIdx];
        inBuf.clear();
        if (len <= inBuf.capacity()) {
          inBuf.put(data, 0, len);
          long ptsUs = System.nanoTime() / 1000L;
          c.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
        }
      }
      drainOutputsOnCodecThread();
      idleDrainTicks = 0;
      codecHandler.removeCallbacks(drainTick);
      codecHandler.postDelayed(drainTick, 4);
    } catch (Throwable t) {
      Xlog.log("aaroad: cstream H264 feed error: " + t);
      releaseDecoderOnCodecThread();
    }
  }

  private boolean initDecoderOnCodecThread() {
    if (nativeH264 != 0L || decoder != null) return true;

    if (NativeNeon.isAvailable()) {
      long h = NativeNeon.h264Create(2);
      if (h != 0L) {
        nativeH264 = h;
        nativeFirstFrameLogged = false;
        activeSps = cachedSps != null ? cachedSps.clone() : null;
        activePps = cachedPps != null ? cachedPps.clone() : null;
        renderedFrames = 0;
        idleDrainTicks = 0;
        Xlog.log("aaroad: cstream NEON H264 decoder active (threads=2)");
        return true;
      }
      Xlog.log("aaroad: cstream NEON H264 init failed -> falling back to OMX.google.h264.decoder");
    }

    MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", VIDEO_W, VIDEO_H);
    fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cachedSps));
    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(cachedPps));

    MediaCodec c = null;
    String name = "OMX.google.h264.decoder";
    try {
      c = MediaCodec.createByCodecName(name);
      c.configure(fmt, null, null, 0);
      c.start();
    } catch (Throwable err) {
      Xlog.log("aaroad: cstream " + name + " init failed: " + err);
      if (c != null) try { c.release(); } catch (Throwable ignored) {}
      return false;
    }

    decoder = c;
    activeSps = cachedSps.clone();
    activePps = cachedPps.clone();
    inputBuffers = c.getInputBuffers();
    outputBuffers = c.getOutputBuffers();
    outW = VIDEO_W;
    outH = VIDEO_H;
    outStride = VIDEO_W;
    outSliceH = VIDEO_H;
    outColorFmt = 19;
    renderedFrames = 0;
    idleDrainTicks = 0;
    Xlog.log("aaroad: cstream H264 GLES2 GPU renderer started (" + name + " " + VIDEO_W + "x" + VIDEO_H + ")");
    return true;
  }

  private void updateOutputFormat(MediaFormat fmt) {
    if (fmt == null) return;
    if (fmt.containsKey(MediaFormat.KEY_WIDTH)) outW = fmt.getInteger(MediaFormat.KEY_WIDTH);
    if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) outH = fmt.getInteger(MediaFormat.KEY_HEIGHT);
    if (fmt.containsKey("crop-left") && fmt.containsKey("crop-right")) {
      outW = fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1;
    }
    if (fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")) {
      outH = fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1;
    }
    outStride = fmt.containsKey("stride") ? fmt.getInteger("stride") : outW;
    if (outStride < outW) outStride = outW;
    outSliceH = fmt.containsKey("slice-height") ? fmt.getInteger("slice-height") : outH;
    if (outSliceH < outH) outSliceH = outH;
    if (fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
      outColorFmt = fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT);
    }
    Xlog.log("aaroad: cstream H264 format " + outW + "x" + outH + " stride=" + outStride + " sliceH=" + outSliceH + " fmt=" + outColorFmt);
  }

  private void submitYuvToGpu(ByteBuffer buf, int offset, int size) {
    int w = outW, h = outH;
    if (w <= 0 || h <= 0 || size <= 0) return;

    if (yuvTmp == null || yuvTmp.length < size) yuvTmp = new byte[size];
    buf.position(offset);
    buf.limit(offset + size);
    buf.get(yuvTmp, 0, size);

    int stride = outStride;
    int sliceH = outSliceH;
    boolean semiPlanar = (outColorFmt == 21 || outColorFmt == 2141391872 || outColorFmt == 0x7F000100);
    int uvW = stride >> 1;
    int uvH = h >> 1;
    int yPlaneSize = stride * sliceH;
    int uPlaneSize = (semiPlanar ? stride : uvW) * (sliceH >> 1);
    if (yPlaneSize + (semiPlanar ? (stride * (sliceH >> 1)) : (uPlaneSize * 2)) > size) {
      sliceH = h;
      yPlaneSize = stride * sliceH;
      uPlaneSize = (semiPlanar ? stride : uvW) * (sliceH >> 1);
    }
    int yBytes = stride * h;
    int uBase = yPlaneSize;
    int vBase = yPlaneSize + uPlaneSize;
    int uvBytes = (semiPlanar ? stride : uvW) * uvH;
    if (semiPlanar) {
      if (uBase + uvBytes > size) return;
    } else {
      if (vBase + uvBytes > size) return;
    }

    glView.updateYuv(yuvTmp, w, h, stride, semiPlanar, yBytes, uBase, vBase, uvBytes);
  }

  private int drainOutputsOnCodecThread() {
    MediaCodec c = decoder;
    if (c == null) return 0;
    int count = 0;
    int latestIdx = -1;
    int latestOffset = 0;
    int latestSize = 0;
    try {
      while (decoder == c) {
        int outIdx = c.dequeueOutputBuffer(drainInfo, 0);
        if (outIdx >= 0) {
          if (latestIdx >= 0) {
            c.releaseOutputBuffer(latestIdx, false);
          }
          latestIdx = outIdx;
          latestOffset = drainInfo.offset;
          latestSize = drainInfo.size;
          count++;
        } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
          outputBuffers = c.getOutputBuffers();
        } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          updateOutputFormat(c.getOutputFormat());
        } else {
          break;
        }
      }
      if (latestIdx >= 0) {
        if (latestSize > 0 && outputBuffers != null && latestIdx < outputBuffers.length) {
          submitYuvToGpu(outputBuffers[latestIdx], latestOffset, latestSize);
          renderedFrames++;
          if (renderedFrames == 1) Xlog.log("aaroad: cstream H264 GLES2 first frame submitted to GPU!");
        }
        c.releaseOutputBuffer(latestIdx, false);
      }
    } catch (Throwable t) {
      Xlog.log("aaroad: cstream H264 drain error: " + t);
      releaseDecoderOnCodecThread();
    }
    return count;
  }

  private void releaseDecoderOnCodecThread() {
    codecHandler.removeCallbacks(drainTick);
    if (nativeH264 != 0L) {
      long h = nativeH264;
      nativeH264 = 0L;
      nativeFirstFrameLogged = false;
      glView.clearNativeHandle();
      NativeNeon.h264Destroy(h);
    }
    MediaCodec c = decoder;
    decoder = null;
    inputBuffers = null;
    outputBuffers = null;
    activeSps = null;
    activePps = null;
    if (c != null) {
      try { c.stop(); } catch (Throwable ignored) {}
      try { c.release(); } catch (Throwable ignored) {}
    }
  }

  private static void sleepQuiet(long ms) {
    try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
  }

  // OpenGL ES 2.0 YUV420P (I420) / NV12 hardware GPU renderer (strict GLSL ES 1.00 mediump for Tegra 3).
  private static final class YuvGlView extends GLSurfaceView implements GLSurfaceView.Renderer {
    private static final String VS =
        "precision mediump float;\n" +
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "uniform float uScaleX;\n" +
        "uniform float uScaleUvX;\n" +
        "varying vec2 vTexY;\n" +
        "varying vec2 vTexUv;\n" +
        "void main() {\n" +
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
        "  vTexY = vec2(aTex.x * uScaleX, aTex.y);\n" +
        "  vTexUv = vec2(aTex.x * uScaleUvX, aTex.y);\n" +
        "}\n";

    private static final String FS =
        "precision mediump float;\n" +
        "uniform sampler2D sY;\n" +
        "uniform sampler2D sU;\n" +
        "uniform sampler2D sV;\n" +
        "uniform float uSemiPlanar;\n" +
        "varying vec2 vTexY;\n" +
        "varying vec2 vTexUv;\n" +
        "void main() {\n" +
        "  float y = (texture2D(sY, vTexY).r - 0.062745) * 1.16438;\n" +
        "  vec2 uv;\n" +
        "  if (uSemiPlanar > 0.5) {\n" +
        "    vec4 c = texture2D(sU, vTexUv);\n" +
        "    uv = vec2(c.r, c.a) - 0.5;\n" +
        "  } else {\n" +
        "    uv = vec2(texture2D(sU, vTexUv).r, texture2D(sV, vTexUv).r) - 0.5;\n" +
        "  }\n" +
        "  float r = y + 1.59603 * uv.y;\n" +
        "  float g = y - 0.39176 * uv.x - 0.81297 * uv.y;\n" +
        "  float b = y + 2.01723 * uv.x;\n" +
        "  gl_FragColor = vec4(clamp(vec3(r, g, b), 0.0, 1.0), 1.0);\n" +
        "}\n";

    private static final float[] QUAD = {
        -1f,  1f, 0f, 0f,
        -1f, -1f, 0f, 1f,
         1f,  1f, 1f, 0f,
         1f, -1f, 1f, 1f,
    };

    private final Object frameLock = new Object();
    private final FloatBuffer quadBuf;
    private ByteBuffer yBuf, uBuf, vBuf;
    private int frameW, frameH, frameStride, frameUvStride;
    private boolean frameSemiPlanar;
    private boolean frameDirty;
    private long nativeHandle;
    private boolean nativeDirty;
    private boolean nativeForceRealloc;
    private final int[] nativeDims = new int[4];

    private int prog;
    private int aPosLoc, aTexLoc, uScaleXLoc, uScaleUvXLoc, uSemiLoc, sYLoc, sULoc, sVLoc;
    private final int[] texIds = new int[3];
    private int texStride, texH;
    private boolean texSemiPlanar;

    private long glWindowStartMs;
    private long glWindowFrames;
    private long glDrawNs;

    YuvGlView(Context ctx) {
      super(ctx);
      quadBuf = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
      quadBuf.put(QUAD).position(0);
      setEGLContextClientVersion(2);
      setRenderer(this);
      setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    void setNativeFrameReady(long handle) {
      synchronized (frameLock) {
        nativeHandle = handle;
        nativeDirty = true;
      }
      requestRender();
    }

    void clearNativeHandle() {
      synchronized (frameLock) {
        nativeHandle = 0L;
        nativeDirty = false;
      }
    }

    void updateYuv(byte[] src, int w, int h, int stride, boolean semiPlanar,
                   int yBytes, int uBase, int vBase, int uvBytes) {
      synchronized (frameLock) {
        if (yBuf == null || yBuf.capacity() < yBytes) {
          yBuf = ByteBuffer.allocateDirect(yBytes);
        }
        yBuf.clear();
        yBuf.put(src, 0, yBytes);
        yBuf.flip();

        if (uBuf == null || uBuf.capacity() < uvBytes) {
          uBuf = ByteBuffer.allocateDirect(uvBytes);
        }
        uBuf.clear();
        uBuf.put(src, uBase, uvBytes);
        uBuf.flip();

        if (!semiPlanar) {
          if (vBuf == null || vBuf.capacity() < uvBytes) {
            vBuf = ByteBuffer.allocateDirect(uvBytes);
          }
          vBuf.clear();
          vBuf.put(src, vBase, uvBytes);
          vBuf.flip();
        }

        frameW = w;
        frameH = h;
        frameStride = stride;
        frameSemiPlanar = semiPlanar;
        frameDirty = true;
      }
      requestRender();
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
      GLES20.glClearColor(0f, 0f, 0f, 1f);
      GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);

      int vs = compileShader(GLES20.GL_VERTEX_SHADER, VS);
      int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FS);
      prog = GLES20.glCreateProgram();
      GLES20.glAttachShader(prog, vs);
      GLES20.glAttachShader(prog, fs);
      GLES20.glLinkProgram(prog);
      int[] linkStatus = new int[1];
      GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0);
      if (linkStatus[0] == 0) {
        Xlog.log("aaroad: cstream GLES link FAILED: " + GLES20.glGetProgramInfoLog(prog));
        GLES20.glDeleteProgram(prog);
        prog = 0;
        return;
      }
      GLES20.glDeleteShader(vs);
      GLES20.glDeleteShader(fs);

      aPosLoc = GLES20.glGetAttribLocation(prog, "aPos");
      aTexLoc = GLES20.glGetAttribLocation(prog, "aTex");
      uScaleXLoc = GLES20.glGetUniformLocation(prog, "uScaleX");
      uScaleUvXLoc = GLES20.glGetUniformLocation(prog, "uScaleUvX");
      uSemiLoc = GLES20.glGetUniformLocation(prog, "uSemiPlanar");
      sYLoc = GLES20.glGetUniformLocation(prog, "sY");
      sULoc = GLES20.glGetUniformLocation(prog, "sU");
      sVLoc = GLES20.glGetUniformLocation(prog, "sV");

      GLES20.glGenTextures(3, texIds, 0);
      for (int i = 0; i < 3; i++) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[i]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
      }
      texStride = 0;
      texH = 0;
      synchronized (frameLock) {
        nativeForceRealloc = true;
      }
      glWindowStartMs = System.currentTimeMillis();
      glWindowFrames = 0;
      glDrawNs = 0;
      Xlog.log("aaroad: cstream GLES2 YUV shader linked OK (" + GLES20.glGetString(GLES20.GL_RENDERER) + ")");
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
      GLES20.glViewport(0, 0, width, height);
    }

    @Override
    public void onDrawFrame(GL10 gl) {
      if (prog == 0) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        return;
      }
      long t0 = System.nanoTime();
      int w, h, stride, uvStride;
      boolean semi;
      long usedNative = 0L;
      synchronized (frameLock) {
        if (nativeHandle != 0L) {
          usedNative = nativeHandle;
          int rc = NativeNeon.h264UploadGl(nativeHandle, texIds[0], texIds[1], texIds[2],
              nativeForceRealloc, nativeDims);
          nativeForceRealloc = false;
          nativeDirty = false;
          if (rc <= 0 || nativeDims[0] <= 0 || nativeDims[1] <= 0) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            return;
          }
          w = nativeDims[0];
          h = nativeDims[1];
          stride = nativeDims[2];
          uvStride = nativeDims[3];
          semi = false;
          frameW = w;
          frameH = h;
          frameStride = stride;
          frameUvStride = uvStride;
        } else {
          if (yBuf == null || frameW <= 0 || frameH <= 0) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            return;
          }
          w = frameW;
          h = frameH;
          stride = frameStride;
          uvStride = Math.max(1, stride >> 1);
          semi = frameSemiPlanar;
          if (frameDirty) {
            boolean realloc = (stride != texStride || h != texH || semi != texSemiPlanar);
            int uvW = stride >> 1;
            int uvH = h >> 1;

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0]);
            yBuf.position(0);
            if (realloc) {
              GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, stride, h, 0,
                  GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, yBuf);
            } else {
              GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, stride, h,
                  GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, yBuf);
            }

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[1]);
            uBuf.position(0);
            int uFmt = semi ? GLES20.GL_LUMINANCE_ALPHA : GLES20.GL_LUMINANCE;
            if (realloc) {
              GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, uFmt, uvW, uvH, 0,
                  uFmt, GLES20.GL_UNSIGNED_BYTE, uBuf);
            } else {
              GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, uvW, uvH,
                  uFmt, GLES20.GL_UNSIGNED_BYTE, uBuf);
            }

            if (!semi && vBuf != null) {
              GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
              GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[2]);
              vBuf.position(0);
              if (realloc) {
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, uvW, uvH, 0,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, vBuf);
              } else {
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, uvW, uvH,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, vBuf);
              }
            }

            texStride = stride;
            texH = h;
            texSemiPlanar = semi;
            frameDirty = false;
          }
        }
      }

      GLES20.glUseProgram(prog);
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0]);
      GLES20.glUniform1i(sYLoc, 0);
      GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[1]);
      GLES20.glUniform1i(sULoc, 1);
      GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[2]);
      GLES20.glUniform1i(sVLoc, 2);

      GLES20.glUniform1f(uScaleXLoc, (float) w / (float) Math.max(1, stride));
      GLES20.glUniform1f(uScaleUvXLoc, (float) (w * 0.5f) / (float) Math.max(1, uvStride));
      GLES20.glUniform1f(uSemiLoc, semi ? 1.0f : 0.0f);

      quadBuf.position(0);
      GLES20.glEnableVertexAttribArray(aPosLoc);
      GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);
      quadBuf.position(2);
      GLES20.glEnableVertexAttribArray(aTexLoc);
      GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);

      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
      GLES20.glDisableVertexAttribArray(aPosLoc);
      GLES20.glDisableVertexAttribArray(aTexLoc);

      glDrawNs += (System.nanoTime() - t0);
      glWindowFrames++;
      long nowMs = System.currentTimeMillis();
      if (nowMs - glWindowStartMs >= 5000 && glWindowFrames > 0) {
        float fps = glWindowFrames * 1000f / (nowMs - glWindowStartMs);
        float avgMs = (glDrawNs / 1e6f) / glWindowFrames;
        if (usedNative != 0L) {
          float decMs = NativeNeon.h264AvgDecodeUs(usedNative) / 1000f;
          Xlog.log(String.format("aaroad: cstream NEON H264 %.1f fps (dec %.2f ms, gl %.1f ms/frame)", fps, decMs, avgMs));
        } else {
          Xlog.log(String.format("aaroad: cstream GLES2 %.1f fps (gl %.1f ms/frame)", fps, avgMs));
        }
        glWindowStartMs = nowMs;
        glWindowFrames = 0;
        glDrawNs = 0;
      }
    }

    private static int compileShader(int type, String src) {
      int s = GLES20.glCreateShader(type);
      GLES20.glShaderSource(s, src);
      GLES20.glCompileShader(s);
      int[] ok = new int[1];
      GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
      if (ok[0] == 0) {
        Xlog.log("aaroad: cstream GLES shader compile FAILED: " + GLES20.glGetShaderInfoLog(s));
      }
      return s;
    }
  }

  private static final class FrameLayer extends View {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect srcRect = new Rect();
    private final Rect dstRect = new Rect();
    private volatile Bitmap jpegBmp;

    FrameLayer(Context ctx) { super(ctx); }

    void postJpegBitmap(final Bitmap bmp) {
      ui.post(new Runnable() {
        @Override
        public void run() {
          Bitmap prev = jpegBmp;
          jpegBmp = bmp;
          invalidate();
          if (prev != null && prev != bmp) prev.recycle();
        }
      });
    }

    void clearJpeg() {
      Bitmap old = jpegBmp;
      jpegBmp = null;
      if (old != null) old.recycle();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      canvas.drawColor(Color.BLACK);
      Bitmap j = jpegBmp;
      if (j != null && !j.isRecycled()) {
        int vw = getWidth(), vh = getHeight();
        int bw = j.getWidth(), bh = j.getHeight();
        if (vw > 0 && vh > 0 && bw > 0 && bh > 0) {
          srcRect.set(0, 0, bw, bh);
          dstRect.set(0, 0, vw, vh);
          canvas.drawBitmap(j, srcRect, dstRect, paint);
        }
      }
    }
  }
}
