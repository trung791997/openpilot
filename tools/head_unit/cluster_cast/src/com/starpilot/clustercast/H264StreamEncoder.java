package com.starpilot.clustercast;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

// Zero-copy Surface-to-Hardware-H.264 encoder tuned for Android 4.2.2 Tegra 3 (OMX.Nvidia.h264.decode):
// 576x192 (36x12 exact macroblocks), Constrained/Baseline profile (0 B-frames), 60 fps, 2 Mbps,
// 1 s IDR interval, 500 ms static repeat keepalive, and automatic SPS/PPS caching for instant lock-on.
public final class H264StreamEncoder {
  public static final int WIDTH = 576;
  public static final int HEIGHT = 192;

  private final MediaCodec codec;
  private final Surface inputSurface;
  private final FrameSender sender;
  private final AtomicBoolean running = new AtomicBoolean(false);
  private Thread drainThread;
  private volatile byte[] cachedCsd;
  public volatile String statusLine = "Starting H.264...";

  public H264StreamEncoder(String host, int port, int fps, int bitrateBps) throws Exception {
    this.sender = new FrameSender(host, port, 60);
    MediaCodec enc = MediaCodec.createEncoderByType("video/avc");
    MediaFormat fmt = buildFormat(fps, bitrateBps, true);
    try {
      enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    } catch (Throwable t) {
      enc.release();
      enc = MediaCodec.createEncoderByType("video/avc");
      fmt = buildFormat(fps, bitrateBps, false);
      enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }
    this.codec = enc;
    this.inputSurface = enc.createInputSurface();
    this.codec.start();
  }

  private static MediaFormat buildFormat(int fps, int bitrateBps, boolean setProfile) {
    MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT);
    fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
    fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
    fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
    fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000);
    fmt.setInteger("max-bframes", 0);
    fmt.setInteger("prepend-sps-pps-to-idr-frames", 1);
    if (setProfile) {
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
        long lastFrameMs = t0;
        try {
          while (running.get()) {
            int idx = codec.dequeueOutputBuffer(info, 50_000);
            long now = System.currentTimeMillis();
            if (idx >= 0) {
              try {
                ByteBuffer outBuf = codec.getOutputBuffer(idx);
                if (outBuf != null && info.size > 0 && info.size <= pkt.length) {
                  outBuf.position(info.offset);
                  outBuf.limit(info.offset + info.size);
                  outBuf.get(pkt, 0, info.size);
                  boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                  if (isConfig) {
                    cachedCsd = new byte[info.size];
                    System.arraycopy(pkt, 0, cachedCsd, 0, info.size);
                    sender.sendRaw(pkt, 0, info.size, null);
                  } else {
                    int n = sender.sendRaw(pkt, 0, info.size, cachedCsd);
                    if (n > 0) {
                      frames++;
                      bytes += n;
                      lastFrameMs = now;
                    }
                  }
                }
              } finally {
                codec.releaseOutputBuffer(idx, false);
              }
            } else if (now - lastFrameMs >= 1500) {
              try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(b);
                lastFrameMs = now;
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
          statusLine = "H.264 stopped: " + t.getMessage();
        } finally {
          sender.close();
        }
      }
    }, "cc-h264-enc");
    drainThread.setDaemon(true);
    drainThread.start();
  }

  public void stop() {
    running.set(false);
    try { codec.signalEndOfInputStream(); } catch (Throwable ignored) {}
    try { codec.stop(); } catch (Throwable ignored) {}
    try { codec.release(); } catch (Throwable ignored) {}
    try { inputSurface.release(); } catch (Throwable ignored) {}
    sender.close();
  }
}
