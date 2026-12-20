package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import java.io.DataInputStream;
import java.io.File;

// Full-bleed cluster overlay view inside externaldisplay for custom phone streams.
// Stays GONE when idle (zero overhead); shows automatically when JPEG frames arrive
// on @"aaroad.cstream" and hides itself 4 s after the stream stops.
final class ClusterStreamView extends View {
  private static final long IDLE_HIDE_MS = 4000;

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Rect srcRect = new Rect();
  private final Rect dstRect = new Rect();
  private volatile Bitmap current;
  private boolean readerStarted;

  private final Runnable hideTask = new Runnable() {
    @Override
    public void run() {
      if (getVisibility() != View.GONE) {
        setVisibility(View.GONE);
        Bitmap old = current;
        current = null;
        if (old != null) old.recycle();
        Xlog.log("aaroad: cstream idle -> hidden");
      }
    }
  };

  ClusterStreamView(Context ctx) {
    super(ctx);
    setVisibility(View.GONE);
    startReader();
  }

  private synchronized void startReader() {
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
              final Bitmap bmp = BitmapFactory.decodeByteArray(buf, 0, len, opts);
              if (bmp == null) continue;
              frames++;
              if (frames == 1) Xlog.log("aaroad: cstream decoded first frame " + bmp.getWidth() + "x" + bmp.getHeight());
              ui.post(new Runnable() {
                @Override
                public void run() {
                  Bitmap prev = current;
                  current = bmp;
                  if (getVisibility() != View.VISIBLE) setVisibility(View.VISIBLE);
                  invalidate();
                  if (prev != null && prev != bmp) prev.recycle();
                  ui.removeCallbacks(hideTask);
                  ui.postDelayed(hideTask, IDLE_HIDE_MS);
                }
              });
            }
          } catch (Throwable ignored) {
          } finally {
            if (s != null) try { s.close(); } catch (Throwable ignored) {}
          }
          sleepQuiet(2000);
        }
      }
    }, "cstream-view");
    t.setDaemon(true);
    t.start();
  }

  private static void sleepQuiet(long ms) {
    try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
  }

  @Override
  protected void onDraw(Canvas canvas) {
    canvas.drawColor(Color.BLACK);
    Bitmap bmp = current;
    if (bmp == null || bmp.isRecycled()) return;
    int vw = getWidth(), vh = getHeight();
    int bw = bmp.getWidth(), bh = bmp.getHeight();
    if (vw <= 0 || vh <= 0 || bw <= 0 || bh <= 0) return;

    // Aspect-preserving CENTER_CROP so the cluster strip fills edge-to-edge without stretching.
    float viewAspect = (float) vw / vh;
    float bmpAspect = (float) bw / bh;
    if (bmpAspect > viewAspect) {
      int cw = Math.round(bh * viewAspect);
      int x0 = (bw - cw) / 2;
      srcRect.set(x0, 0, x0 + cw, bh);
    } else {
      int ch = Math.round(bw / viewAspect);
      int y0 = (bh - ch) / 2;
      srcRect.set(0, y0, bw, y0 + ch);
    }
    dstRect.set(0, 0, vw, vh);
    canvas.drawBitmap(bmp, srcRect, dstRect, paint);
  }
}
