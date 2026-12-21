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
import java.util.concurrent.atomic.AtomicInteger;

// H.264 (OMX.google.h264.decoder -> ByteBuffer YUV420 -> RGB565 Bitmap) + legacy JPEG cluster overlay
// inside externaldisplay. Uses software H.264 decode to ByteBuffer so it never contends with Android Auto's
// Tegra 3 hardware VDE decoder (OMX.Nvidia.h264.decode) and avoids Tegra 3's Android 4.2.2 SurfaceView
// YUV420P stride/tiling bug on the external cluster display.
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
  private byte[] rgb565Bytes;
  private ByteBuffer rgb565Buf;
  private Bitmap h264Bitmap;
  private long renderedFrames;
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
        codecHandler.postDelayed(this, 8);
      } else if (++idleDrainTicks < 10) {
        codecHandler.postDelayed(this, 10);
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
      long waitUs = isIdr ? 12000 : 8000;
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
      codecHandler.postDelayed(drainTick, 8);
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
    idleDrainTicks = 0;
    Xlog.log("aaroad: cstream H264 SW ByteBuffer decoder started (" + name + " " + VIDEO_W + "x" + VIDEO_H + ")");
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

  private void renderYuvBuffer(ByteBuffer buf, int offset, int size) {
    int w = outW, h = outH;
    if (w <= 0 || h <= 0 || size <= 0) return;
    if (yuvTmp == null || yuvTmp.length < size) yuvTmp = new byte[size];
    buf.position(offset);
    buf.limit(offset + size);
    buf.get(yuvTmp, 0, size);

    int needRgb = w * h * 2;
    if (rgb565Bytes == null || rgb565Bytes.length != needRgb) {
      rgb565Bytes = new byte[needRgb];
      rgb565Buf = ByteBuffer.wrap(rgb565Bytes);
    }

    int stride = outStride;
    int sliceH = outSliceH;
    int yPlaneSize = stride * sliceH;
    boolean semiPlanar = (outColorFmt == 21 || outColorFmt == 2141391872 || outColorFmt == 0x7F000100);
    int uvStride = semiPlanar ? stride : (stride >> 1);
    int uPlaneSize = uvStride * (sliceH >> 1);
    if (yPlaneSize + (semiPlanar ? (stride * (sliceH >> 1)) : (uPlaneSize * 2)) > size) {
      // Fallback if sliceH wasn't padded in buffer
      sliceH = h;
      yPlaneSize = stride * sliceH;
      uPlaneSize = uvStride * (sliceH >> 1);
    }
    int uBase = yPlaneSize;
    int vBase = yPlaneSize + uPlaneSize;

    byte[] yuv = yuvTmp;
    byte[] out = rgb565Bytes;
    int dst = 0;
    for (int y = 0; y < h; y++) {
      int yRow = y * stride;
      int uvRow = (y >> 1) * uvStride;
      for (int x = 0; x < w; x++) {
        int yVal = (yuv[yRow + x] & 0xFF) - 16;
        if (yVal < 0) yVal = 0;
        int uVal, vVal;
        if (semiPlanar) {
          int uvIdx = uBase + uvRow + (x & ~1);
          uVal = (uvIdx < size ? (yuv[uvIdx] & 0xFF) : 128) - 128;
          vVal = (uvIdx + 1 < size ? (yuv[uvIdx + 1] & 0xFF) : 128) - 128;
        } else {
          int uvOff = uvRow + (x >> 1);
          uVal = (uBase + uvOff < size ? (yuv[uBase + uvOff] & 0xFF) : 128) - 128;
          vVal = (vBase + uvOff < size ? (yuv[vBase + uvOff] & 0xFF) : 128) - 128;
        }
        int c = 298 * yVal;
        int r = (c + 409 * vVal + 128) >> 8;
        int g = (c - 100 * uVal - 208 * vVal + 128) >> 8;
        int b = (c + 516 * uVal + 128) >> 8;
        if (r < 0) r = 0; else if (r > 255) r = 255;
        if (g < 0) g = 0; else if (g > 255) g = 255;
        if (b < 0) b = 0; else if (b > 255) b = 255;
        int rgb565 = ((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3);
        out[dst++] = (byte) (rgb565 & 0xFF);
        out[dst++] = (byte) ((rgb565 >> 8) & 0xFF);
      }
    }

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
  }

  private int drainOutputsOnCodecThread() {
    MediaCodec c = decoder;
    if (c == null) return 0;
    int count = 0;
    try {
      while (decoder == c) {
        int outIdx = c.dequeueOutputBuffer(drainInfo, 0);
        if (outIdx >= 0) {
          if (drainInfo.size > 0 && outputBuffers != null && outIdx < outputBuffers.length) {
            renderYuvBuffer(outputBuffers[outIdx], drainInfo.offset, drainInfo.size);
            renderedFrames++;
            if (renderedFrames == 1) Xlog.log("aaroad: cstream H264 RGB565 first frame rendered!");
          }
          c.releaseOutputBuffer(outIdx, false);
          count++;
        } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
          outputBuffers = c.getOutputBuffers();
        } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          updateOutputFormat(c.getOutputFormat());
        } else {
          break;
        }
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
