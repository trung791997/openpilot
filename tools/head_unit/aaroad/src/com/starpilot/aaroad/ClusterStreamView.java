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
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import java.io.DataInputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

// H.264 (OMX.google.h264.decoder -> ByteBuffer YUV420 -> fast 2-thread LUT RGB565 Bitmap) + legacy JPEG
// cluster overlay inside externaldisplay. Uses software H.264 decode to ByteBuffer so it never contends
// with Android Auto's Tegra 3 hardware VDE decoder (OMX.Nvidia.h264.decode) and avoids Tegra 3's
// Android 4.2.2 SurfaceView YUV420P stride/tiling bug on the external cluster display.
// Stays GONE when idle (zero overhead); shows automatically when frames arrive on @"aaroad.cstream"
// and hides 4 s after idle. All MediaCodec calls run strictly on a single HandlerThread.
final class ClusterStreamView extends FrameLayout {
  private static final long IDLE_HIDE_MS = 4000;
  private static final int VIDEO_W = 576;
  private static final int VIDEO_H = 192;
  private static final int TOP_PAD = 24;
  private static final int MAX_PENDING_PACKETS = 4;

  // Precomputed zero-multiply, zero-branch YUV -> RGB565 lookup tables (BT.601 studio range).
  // Offset bias of 512 keeps all indices safely in [0..1023].
  private static final int LUT_BIAS = 512;
  private static final int[] Y_LUT = new int[256];
  private static final int[] V_R = new int[256];
  private static final int[] U_G = new int[256];
  private static final int[] V_G = new int[256];
  private static final int[] U_B = new int[256];
  private static final short[] R5_LUT = new short[1024];
  private static final short[] G6_LUT = new short[1024];
  private static final short[] B5_LUT = new short[1024];

  static {
    for (int i = 0; i < 256; i++) {
      int yv = i - 16;
      if (yv < 0) yv = 0;
      Y_LUT[i] = ((298 * yv + 128) >> 8) + LUT_BIAS;
      int d = i - 128;
      V_R[i] = (409 * d) >> 8;
      U_G[i] = (-100 * d) >> 8;
      V_G[i] = (-208 * d) >> 8;
      U_B[i] = (516 * d) >> 8;
    }
    for (int i = 0; i < 1024; i++) {
      int v = i - LUT_BIAS;
      if (v < 0) v = 0;
      else if (v > 255) v = 255;
      R5_LUT[i] = (short) ((v & 0xF8) << 8);
      G6_LUT[i] = (short) ((v & 0xFC) << 3);
      B5_LUT[i] = (short) (v >> 3);
    }
  }

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final HandlerThread codecThread;
  private final Handler codecHandler;
  private final ExecutorService yuvWorker;
  private final FrameLayer frameLayer;
  private final AtomicInteger pendingPackets = new AtomicInteger(0);

  // Owned exclusively by codecThread (no cross-thread MediaCodec access).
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
  private short[] rgb565Shorts;
  private ShortBuffer rgb565Buf;
  private Bitmap h264Bitmap;
  private long renderedFrames;
  private long statsWindowStartMs;
  private long statsWindowFrames;
  private long statsYuvNs;
  private int idleDrainTicks;
  private byte[] cachedSps;
  private byte[] cachedPps;
  private byte[] activeSps;
  private byte[] activePps;
  private boolean readerStarted;

  private final Runnable drainTick = new Runnable() {
    @Override
    public void run() {
      if (decoder == null) return;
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
        frameLayer.clearJpeg();
        postReleaseDecoder();
        Xlog.log("aaroad: cstream idle -> hidden");
      }
    }
  };

  ClusterStreamView(Context ctx) {
    super(ctx);
    setBackgroundColor(Color.BLACK);
    setVisibility(View.GONE);

    codecThread = new HandlerThread("cstream-codec");
    codecThread.setDaemon(true);
    codecThread.start();
    codecHandler = new Handler(codecThread.getLooper());

    yuvWorker = Executors.newSingleThreadExecutor();

    frameLayer = new FrameLayer(ctx);
    LayoutParams flp = new LayoutParams(VIDEO_W, VIDEO_H, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    flp.topMargin = TOP_PAD;
    addView(frameLayer, flp);

    startReader();
  }

  private void postReleaseDecoder() {
    codecHandler.removeCallbacks(drainTick);
    codecHandler.post(releaseTask);
  }

  private void touchVisible() {
    ui.post(new Runnable() {
      @Override
      public void run() {
        if (getVisibility() != View.VISIBLE) setVisibility(View.VISIBLE);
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
                  frameLayer.postJpegBitmap(bmp);
                  touchVisible();
                }
              } else if (len >= 5 && isAnnexB(buf, len)) {
                touchVisible();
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

  private void handleH264PacketOnCodecThread(byte[] data, int len) {
    extractSpsPps(data, len);
    boolean configOnly = isConfigOnly(data, len);

    if (decoder != null && cachedSps != null && cachedPps != null
        && (!java.util.Arrays.equals(cachedSps, activeSps) || !java.util.Arrays.equals(cachedPps, activePps))) {
      Xlog.log("aaroad: cstream H264 SPS/PPS changed -> reconfiguring decoder");
      releaseDecoderOnCodecThread();
    }

    if (decoder == null) {
      if (cachedSps == null || cachedPps == null) return;
      if (!initDecoderOnCodecThread()) return;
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
    if (decoder != null) return true;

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
    statsWindowStartMs = System.currentTimeMillis();
    statsWindowFrames = 0;
    statsYuvNs = 0;
    idleDrainTicks = 0;
    Xlog.log("aaroad: cstream H264 fast-LUT SW decoder started (" + name + " " + VIDEO_W + "x" + VIDEO_H + ")");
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

  // Convert rows [yStart, yEnd) (both even) in 2x2 blocks using precomputed LUTs (0 multiplies, 0 branches).
  private static void convertBand(
      byte[] yuv, short[] out, int w, int stride, int uvStride,
      int uBase, int vBase, boolean semiPlanar, int yStart, int yEnd) {
    final int[] yLut = Y_LUT;
    final int[] vR = V_R;
    final int[] uG = U_G;
    final int[] vG = V_G;
    final int[] uB = U_B;
    final short[] r5 = R5_LUT;
    final short[] g6 = G6_LUT;
    final short[] b5 = B5_LUT;

    int wEven = w & ~1;
    for (int y = yStart; y < yEnd; y += 2) {
      int yRow0 = y * stride;
      int yRow1 = yRow0 + stride;
      int uvRow = (y >> 1) * uvStride;
      int dst0 = y * w;
      int dst1 = dst0 + w;
      if (semiPlanar) {
        int uvPos = uBase + uvRow;
        for (int x = 0; x < wEven; x += 2) {
          int u = yuv[uvPos] & 0xFF;
          int v = yuv[uvPos + 1] & 0xFF;
          uvPos += 2;
          int rv = vR[v];
          int guv = uG[u] + vG[v];
          int bu = uB[u];

          int y00 = yLut[yuv[yRow0 + x] & 0xFF];
          out[dst0 + x] = (short) (r5[y00 + rv] | g6[y00 + guv] | b5[y00 + bu]);
          int y01 = yLut[yuv[yRow0 + x + 1] & 0xFF];
          out[dst0 + x + 1] = (short) (r5[y01 + rv] | g6[y01 + guv] | b5[y01 + bu]);
          int y10 = yLut[yuv[yRow1 + x] & 0xFF];
          out[dst1 + x] = (short) (r5[y10 + rv] | g6[y10 + guv] | b5[y10 + bu]);
          int y11 = yLut[yuv[yRow1 + x + 1] & 0xFF];
          out[dst1 + x + 1] = (short) (r5[y11 + rv] | g6[y11 + guv] | b5[y11 + bu]);
        }
      } else {
        int uPos = uBase + uvRow;
        int vPos = vBase + uvRow;
        for (int x = 0; x < wEven; x += 2) {
          int u = yuv[uPos++] & 0xFF;
          int v = yuv[vPos++] & 0xFF;
          int rv = vR[v];
          int guv = uG[u] + vG[v];
          int bu = uB[u];

          int y00 = yLut[yuv[yRow0 + x] & 0xFF];
          out[dst0 + x] = (short) (r5[y00 + rv] | g6[y00 + guv] | b5[y00 + bu]);
          int y01 = yLut[yuv[yRow0 + x + 1] & 0xFF];
          out[dst0 + x + 1] = (short) (r5[y01 + rv] | g6[y01 + guv] | b5[y01 + bu]);
          int y10 = yLut[yuv[yRow1 + x] & 0xFF];
          out[dst1 + x] = (short) (r5[y10 + rv] | g6[y10 + guv] | b5[y10 + bu]);
          int y11 = yLut[yuv[yRow1 + x + 1] & 0xFF];
          out[dst1 + x + 1] = (short) (r5[y11 + rv] | g6[y11 + guv] | b5[y11 + bu]);
        }
      }
    }
  }

  private void renderYuvBuffer(ByteBuffer buf, int offset, int size) {
    final int w = outW, h = outH;
    if (w <= 0 || h <= 0 || size <= 0) return;
    long t0 = System.nanoTime();

    if (yuvTmp == null || yuvTmp.length < size) yuvTmp = new byte[size];
    buf.position(offset);
    buf.limit(offset + size);
    buf.get(yuvTmp, 0, size);

    int needPixels = w * h;
    if (rgb565Shorts == null || rgb565Shorts.length != needPixels) {
      rgb565Shorts = new short[needPixels];
      rgb565Buf = ShortBuffer.wrap(rgb565Shorts);
    }

    final int stride = outStride;
    int sliceH = outSliceH;
    int yPlaneSize = stride * sliceH;
    final boolean semiPlanar = (outColorFmt == 21 || outColorFmt == 2141391872 || outColorFmt == 0x7F000100);
    final int uvStride = semiPlanar ? stride : (stride >> 1);
    int uPlaneSize = uvStride * (sliceH >> 1);
    if (yPlaneSize + (semiPlanar ? (stride * (sliceH >> 1)) : (uPlaneSize * 2)) > size) {
      sliceH = h;
      yPlaneSize = stride * sliceH;
      uPlaneSize = uvStride * (sliceH >> 1);
    }
    final int uBase = yPlaneSize;
    final int vBase = yPlaneSize + uPlaneSize;
    if (vBase + (semiPlanar ? 0 : uPlaneSize) > size) return;

    final byte[] yuv = yuvTmp;
    final short[] out = rgb565Shorts;
    final int hEven = h & ~1;
    final int mid = (hEven >> 1) & ~1;

    // Split top & bottom halves across 2 Tegra 3 cores.
    final CountDownLatch latch = new CountDownLatch(1);
    yuvWorker.execute(new Runnable() {
      @Override
      public void run() {
        try {
          convertBand(yuv, out, w, stride, uvStride, uBase, vBase, semiPlanar, 0, mid);
        } finally {
          latch.countDown();
        }
      }
    });
    convertBand(yuv, out, w, stride, uvStride, uBase, vBase, semiPlanar, mid, hEven);
    try { latch.await(); } catch (InterruptedException ignored) {}

    synchronized (frameLayer.bitmapLock) {
      if (h264Bitmap == null || h264Bitmap.getWidth() != w || h264Bitmap.getHeight() != h) {
        if (h264Bitmap != null) h264Bitmap.recycle();
        h264Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
      }
      rgb565Buf.position(0);
      h264Bitmap.copyPixelsFromBuffer(rgb565Buf);
      frameLayer.setSharedBitmap(h264Bitmap);
    }
    frameLayer.postInvalidate();

    statsYuvNs += (System.nanoTime() - t0);
    statsWindowFrames++;
    long nowMs = System.currentTimeMillis();
    if (nowMs - statsWindowStartMs >= 5000 && statsWindowFrames > 0) {
      float fps = statsWindowFrames * 1000f / (nowMs - statsWindowStartMs);
      float avgMs = (statsYuvNs / 1e6f) / statsWindowFrames;
      Xlog.log(String.format("aaroad: cstream H264 %.1f fps (yuv %.1f ms/frame)", fps, avgMs));
      statsWindowStartMs = nowMs;
      statsWindowFrames = 0;
      statsYuvNs = 0;
    }
  }

  private int drainOutputsOnCodecThread() {
    MediaCodec c = decoder;
    if (c == null) return 0;
    int count = 0;
    int latestIdx = -1;
    int latestOffset = 0;
    int latestSize = 0;
    try {
      // Drain all ready outputs; if multiple frames queued, skip older ones and convert only the latest.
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
          renderYuvBuffer(outputBuffers[latestIdx], latestOffset, latestSize);
          renderedFrames++;
          if (renderedFrames == 1) Xlog.log("aaroad: cstream H264 fast-LUT RGB565 first frame rendered!");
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

  private static final class FrameLayer extends View {
    final Object bitmapLock = new Object();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect srcRect = new Rect();
    private final Rect dstRect = new Rect();
    private Bitmap sharedH264;
    private volatile Bitmap jpegBmp;

    FrameLayer(Context ctx) { super(ctx); }

    void setSharedBitmap(Bitmap bmp) {
      sharedH264 = bmp;
      jpegBmp = null;
    }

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
        drawScaled(canvas, j);
        return;
      }
      synchronized (bitmapLock) {
        if (sharedH264 != null && !sharedH264.isRecycled()) {
          drawScaled(canvas, sharedH264);
        }
      }
    }

    private void drawScaled(Canvas canvas, Bitmap bmp) {
      int vw = getWidth(), vh = getHeight();
      int bw = bmp.getWidth(), bh = bmp.getHeight();
      if (vw <= 0 || vh <= 0 || bw <= 0 || bh <= 0) return;
      srcRect.set(0, 0, bw, bh);
      dstRect.set(0, 0, vw, vh);
      canvas.drawBitmap(bmp, srcRect, dstRect, paint);
    }
  }
}
