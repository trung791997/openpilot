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
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import java.io.DataInputStream;
import java.io.File;
import java.nio.ByteBuffer;

// Hardware-accelerated H.264 (OMX.Nvidia.h264.decode) + legacy JPEG cluster overlay
// inside externaldisplay. Stays GONE when idle (zero overhead / releases VDE decoder);
// shows automatically when frames arrive on @"aaroad.cstream" and hides 4 s after idle.
final class ClusterStreamView extends FrameLayout implements SurfaceHolder.Callback {
  private static final long IDLE_HIDE_MS = 4000;
  private static final int VIDEO_W = 576;
  private static final int VIDEO_H = 192;
  private static final int TOP_PAD = 24;

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final SurfaceView videoView;
  private final JpegLayer jpegLayer;

  private final Object codecLock = new Object();
  private volatile Surface videoSurface;
  private MediaCodec decoder;
  private ByteBuffer[] inputBuffers;
  private ByteBuffer[] outputBuffers;
  private Thread drainThread;
  private volatile boolean drainRunning;
  private byte[] cachedSps;
  private byte[] cachedPps;
  private byte[] activeSps;
  private byte[] activePps;
  private boolean readerStarted;

  private final Runnable hideTask = new Runnable() {
    @Override
    public void run() {
      if (getVisibility() != View.GONE) {
        setVisibility(View.GONE);
        jpegLayer.clear();
        releaseDecoder();
        Xlog.log("aaroad: cstream idle -> hidden");
      }
    }
  };

  ClusterStreamView(Context ctx) {
    super(ctx);
    setBackgroundColor(Color.BLACK);
    setVisibility(View.GONE);

    videoView = new SurfaceView(ctx);
    videoView.setZOrderOnTop(true);
    videoView.getHolder().addCallback(this);
    LayoutParams vlp = new LayoutParams(VIDEO_W, VIDEO_H, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    vlp.topMargin = TOP_PAD;
    addView(videoView, vlp);

    jpegLayer = new JpegLayer(ctx);
    jpegLayer.setVisibility(View.GONE);
    addView(jpegLayer, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

    startReader();
  }

  @Override
  public void surfaceCreated(SurfaceHolder holder) {
    videoSurface = holder.getSurface();
    synchronized (codecLock) {
      codecLock.notifyAll();
    }
  }

  @Override
  public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    videoSurface = holder.getSurface();
  }

  @Override
  public void surfaceDestroyed(SurfaceHolder holder) {
    videoSurface = null;
    releaseDecoder();
  }

  private void touchVisible(final boolean h264Mode) {
    ui.post(new Runnable() {
      @Override
      public void run() {
        if (getVisibility() != View.VISIBLE) setVisibility(View.VISIBLE);
        int vVis = h264Mode ? View.VISIBLE : View.GONE;
        int jVis = h264Mode ? View.GONE : View.VISIBLE;
        if (videoView.getVisibility() != vVis) videoView.setVisibility(vVis);
        if (jpegLayer.getVisibility() != jVis) jpegLayer.setVisibility(jVis);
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
            releaseDecoder();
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
                // Legacy JPEG frame
                final Bitmap bmp = BitmapFactory.decodeByteArray(buf, 0, len, opts);
                if (bmp != null) {
                  frames++;
                  if (frames == 1) Xlog.log("aaroad: cstream JPEG first frame " + bmp.getWidth() + "x" + bmp.getHeight());
                  jpegLayer.postBitmap(bmp);
                  touchVisible(false);
                }
              } else if (len >= 5 && isAnnexB(buf, len)) {
                // Hardware H.264 Annex-B NAL unit(s)
                touchVisible(true);
                handleH264Packet(buf, len);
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

  private void handleH264Packet(byte[] data, int len) {
    extractSpsPps(data, len);
    boolean configOnly = isConfigOnly(data, len);

    // If SPS or PPS changed (e.g. switched app/encoder or reconnected from another phone),
    // tear down the existing decoder so it reconfigures cleanly with the new parameters.
    if (decoder != null && cachedSps != null && cachedPps != null
        && (!java.util.Arrays.equals(cachedSps, activeSps) || !java.util.Arrays.equals(cachedPps, activePps))) {
      Xlog.log("aaroad: cstream H264 SPS/PPS changed -> reconfiguring decoder");
      releaseDecoder();
    }

    if (decoder == null) {
      if (cachedSps == null || cachedPps == null) return;
      if (!initDecoder()) return;
      if (configOnly) return; // already passed via csd-0/csd-1
    } else if (configOnly) {
      // Same SPS/PPS arrived as a standalone config packet (new TCP session/reconnect):
      // flush stale reference frames so the upcoming IDR locks on cleanly without artifacts.
      synchronized (codecLock) {
        MediaCodec c = decoder;
        if (c != null) {
          try { c.flush(); } catch (Throwable ignored) {}
        }
      }
      return;
    }

    boolean isIdr = containsIdr(data, len);
    synchronized (codecLock) {
      MediaCodec c = decoder;
      if (c == null) return;
      try {
        int inIdx = -1;
        int attempts = isIdr ? 4 : 1;
        long waitUs = isIdr ? 25000 : 15000;
        for (int a = 0; a < attempts && inIdx < 0; a++) {
          inIdx = c.dequeueInputBuffer(waitUs);
        }
        if (inIdx < 0) return;
        ByteBuffer inBuf = inputBuffers[inIdx];
        inBuf.clear();
        if (len > inBuf.capacity()) return;
        inBuf.put(data, 0, len);
        long ptsUs = System.nanoTime() / 1000L;
        c.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
      } catch (Throwable t) {
        Xlog.log("aaroad: cstream H264 feed error: " + t);
        releaseDecoderLocked();
      }
    }
  }

  private boolean initDecoder() {
    // Wait briefly for SurfaceView to attach after setVisibility(VISIBLE)
    long deadline = System.currentTimeMillis() + 1500;
    synchronized (codecLock) {
      while (videoSurface == null && System.currentTimeMillis() < deadline) {
        try { codecLock.wait(50); } catch (InterruptedException ignored) {}
      }
      Surface surf = videoSurface;
      if (surf == null || !surf.isValid()) return false;
      if (decoder != null) return true;

      MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", VIDEO_W, VIDEO_H);
      fmt.setByteBuffer("csd-0", ByteBuffer.wrap(cachedSps));
      fmt.setByteBuffer("csd-1", ByteBuffer.wrap(cachedPps));

      MediaCodec c = null;
      String name = "OMX.Nvidia.h264.decode";
      try {
        c = MediaCodec.createByCodecName(name);
        c.configure(fmt, surf, null, 0);
        c.start();
      } catch (Throwable hwErr) {
        Xlog.log("aaroad: cstream HW decode failed (" + hwErr + "), trying default AVC");
        if (c != null) try { c.release(); } catch (Throwable ignored) {}
        try {
          name = "video/avc";
          c = MediaCodec.createDecoderByType("video/avc");
          c.configure(fmt, surf, null, 0);
          c.start();
        } catch (Throwable swErr) {
          Xlog.log("aaroad: cstream AVC init failed: " + swErr);
          if (c != null) try { c.release(); } catch (Throwable ignored) {}
          return false;
        }
      }

      decoder = c;
      activeSps = cachedSps.clone();
      activePps = cachedPps.clone();
      inputBuffers = c.getInputBuffers();
      outputBuffers = c.getOutputBuffers();
      drainRunning = true;
      final MediaCodec fc = c;
      drainThread = new Thread(new Runnable() {
        @Override
        public void run() {
          MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
          long rendered = 0;
          while (drainRunning) {
            try {
              int outIdx = fc.dequeueOutputBuffer(info, 20000);
              if (outIdx >= 0) {
                fc.releaseOutputBuffer(outIdx, true);
                rendered++;
                if (rendered == 1) Xlog.log("aaroad: cstream H264 first frame rendered!");
              } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                outputBuffers = fc.getOutputBuffers();
              }
            } catch (Throwable t) {
              if (drainRunning) Xlog.log("aaroad: cstream H264 drain ended: " + t);
              break;
            }
          }
        }
      }, "cstream-h264-drain");
      drainThread.setDaemon(true);
      drainThread.start();
      Xlog.log("aaroad: cstream H264 decoder started (" + name + " " + VIDEO_W + "x" + VIDEO_H + ")");
      return true;
    }
  }

  private void releaseDecoder() {
    synchronized (codecLock) {
      releaseDecoderLocked();
    }
  }

  private void releaseDecoderLocked() {
    drainRunning = false;
    MediaCodec c = decoder;
    decoder = null;
    inputBuffers = null;
    outputBuffers = null;
    if (c != null) {
      try { c.stop(); } catch (Throwable ignored) {}
      try { c.release(); } catch (Throwable ignored) {}
    }
  }

  private static void sleepQuiet(long ms) {
    try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
  }

  private static final class JpegLayer extends View {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect srcRect = new Rect();
    private final Rect dstRect = new Rect();
    private volatile Bitmap current;

    JpegLayer(Context ctx) { super(ctx); }

    void postBitmap(final Bitmap bmp) {
      ui.post(new Runnable() {
        @Override
        public void run() {
          Bitmap prev = current;
          current = bmp;
          invalidate();
          if (prev != null && prev != bmp) prev.recycle();
        }
      });
    }

    void clear() {
      Bitmap old = current;
      current = null;
      if (old != null) old.recycle();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      canvas.drawColor(Color.BLACK);
      Bitmap bmp = current;
      if (bmp == null || bmp.isRecycled()) return;
      int vw = getWidth(), vh = getHeight();
      int bw = bmp.getWidth(), bh = bmp.getHeight();
      if (vw <= 0 || vh <= 0 || bw <= 0 || bh <= 0) return;
      srcRect.set(0, 0, bw, bh);
      dstRect.set(0, 0, vw, vh);
      canvas.drawBitmap(bmp, srcRect, dstRect, paint);
    }
  }
}
