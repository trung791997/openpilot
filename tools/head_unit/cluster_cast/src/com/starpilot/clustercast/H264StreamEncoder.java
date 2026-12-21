package com.starpilot.clustercast;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

// Zero-copy Surface-to-Hardware-H.264 encoder tuned for Android 4.2.2 Tegra 3 (OMX.Nvidia.h264.decode):
// 576x192 (36x12 exact macroblocks), Constrained/Baseline profile (0 B-frames), up to 60 fps, 2 Mbps,
// 1 s IDR interval, hardware + software IDR keepalive (never triggers HU 4 s idle timeout on static screens),
// max-fps-to-encoder cap for 120 Hz displays, and automatic SPS/PPS caching for instant lock-on.
public final class H264StreamEncoder {
  public static final int WIDTH = 576;
  public static final int HEIGHT = 192;
  private static final long KEEPALIVE_MS = 1500;

  private final MediaCodec codec;
  private final Surface inputSurface;
  private final FrameSender sender;
  private final AtomicBoolean running = new AtomicBoolean(false);
  private final Object codecLock = new Object();
  private Thread drainThread;
  private volatile byte[] cachedCsd;
  private volatile byte[] cachedIdr;
  public volatile String statusLine = "Starting H.264...";

  public H264StreamEncoder(String host, int port, int fps, int bitrateBps) throws Exception {
    this.sender = new FrameSender(host, port, 60);
    MediaCodec enc = MediaCodec.createEncoderByType("video/avc");
    try {
      enc.configure(buildFormat(fps, bitrateBps, 2), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    } catch (Throwable t1) {
      enc.release();
      enc = MediaCodec.createEncoderByType("video/avc");
      try {
        enc.configure(buildFormat(fps, bitrateBps, 1), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      } catch (Throwable t2) {
        enc.release();
        enc = MediaCodec.createEncoderByType("video/avc");
        enc.configure(buildFormat(fps, bitrateBps, 0), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      }
    }
    this.codec = enc;
    this.inputSurface = enc.createInputSurface();
    this.codec.start();
  }

  private static MediaFormat buildFormat(int fps, int bitrateBps, int tier) {
    MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT);
    fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
    fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
    fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
    if (tier >= 1) {
      fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000);
      if (Build.VERSION.SDK_INT >= 29) {
        fmt.setFloat("max-fps-to-encoder", (float) fps);
      }
      fmt.setInteger("max-bframes", 0);
      fmt.setInteger("prepend-sps-pps-to-idr-frames", 1);
    }
    if (tier >= 2) {
      fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
      fmt.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);
    }
    return fmt;
  }

  public Surface getInputSurface() {
    return inputSurface;
  }

  public void start() {
    if (!running.compareAndSet(false, true)) return;
    drainThread = new Thread(new Runnable() {
      @Override
      public void run() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] pkt = new byte[512 * 1024];
        long frames = 0, bytes = 0, t0 = System.currentTimeMillis();
        long lastSendMs = t0;
        try {
          while (running.get()) {
            int idx;
            synchronized (codecLock) {
              if (!running.get()) break;
              idx = codec.dequeueOutputBuffer(info, 50_000);
            }
            long now = System.currentTimeMillis();
            if (idx >= 0) {
              int size = info.size;
              int flags = info.flags;
              boolean copied = false;
              synchronized (codecLock) {
                if (running.get()) {
                  try {
                    ByteBuffer outBuf = codec.getOutputBuffer(idx);
                    if (outBuf != null && size > 0 && size <= pkt.length) {
                      outBuf.position(info.offset);
                      outBuf.limit(info.offset + size);
                      outBuf.get(pkt, 0, size);
                      copied = true;
                    }
                  } finally {
                    codec.releaseOutputBuffer(idx, false);
                  }
                }
              }
              if (copied) {
                boolean isConfig = (flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                boolean isKey = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (isConfig) {
                  byte[] csd = new byte[size];
                  System.arraycopy(pkt, 0, csd, 0, size);
                  cachedCsd = csd;
                  sender.sendRaw(pkt, 0, size, null);
                } else {
                  if (isKey) {
                    byte[] idr = new byte[size];
                    System.arraycopy(pkt, 0, idr, 0, size);
                    cachedIdr = idr;
                  }
                  int n = sender.sendRaw(pkt, 0, size, cachedCsd);
                  if (n > 0) {
                    frames++;
                    bytes += n;
                    lastSendMs = now;
                  }
                }
              }
            } else if (now - lastSendMs >= KEEPALIVE_MS) {
              // Hardware encoders (e.g. Qualcomm) ignore KEY_REPEAT_PREVIOUS_FRAME_AFTER
              // on completely static VirtualDisplays. Re-send the last cached IDR directly
              // so the HU never hits its 4 s idle timeout and drops back to dash map.
              byte[] idr = cachedIdr;
              if (idr != null && idr.length > 0) {
                int n = sender.sendRaw(idr, 0, idr.length, cachedCsd);
                if (n > 0) {
                  frames++;
                  bytes += n;
                }
              }
              lastSendMs = now;
              try {
                synchronized (codecLock) {
                  if (running.get()) {
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    codec.setParameters(b);
                  }
                }
              } catch (Throwable ignored) {}
            }
            if (now - t0 >= 2000) {
              float fpsNow = frames * 1000f / (now - t0);
              float kbps = (bytes / 1024f) * 1000f / (now - t0);
              String h = sender.getActiveHost();
              statusLine = String.format("H.264 %.1f fps (%.0f KB/s) -> %s", fpsNow, kbps, h != null ? h : "connecting");
              frames = 0; bytes = 0; t0 = now;
            }
          }
        } catch (Throwable t) {
          if (running.get()) statusLine = "H.264 stopped: " + t.getMessage();
        } finally {
          sender.close();
        }
      }
    }, "cc-h264-enc");
    drainThread.setDaemon(true);
    drainThread.start();
  }

  public void stop() {
    if (!running.compareAndSet(true, false)) {
      sender.close();
      return;
    }
    Thread dt = drainThread;
    if (dt != null) {
      try { dt.join(400); } catch (InterruptedException ignored) {}
    }
    synchronized (codecLock) {
      try { codec.signalEndOfInputStream(); } catch (Throwable ignored) {}
      try { codec.stop(); } catch (Throwable ignored) {}
      try { codec.release(); } catch (Throwable ignored) {}
      try { inputSurface.release(); } catch (Throwable ignored) {}
    }
    sender.close();
  }
}
