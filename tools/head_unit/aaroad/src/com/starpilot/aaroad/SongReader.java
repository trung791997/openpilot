package com.starpilot.aaroad;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.SystemClock;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

// Lightweight MY16ADA IAvApService media metadata reader used as a fallback when Feed.mediaTitle
// is unavailable (e.g., driving without comma connected). Adapted from chriswang2024/crv-custom-dash.
final class SongReader {
  private static final String SERVICE_PACKAGE = "com.mitsubishielectric.ada.appservice.avapservice";
  private static final String SERVICE_INTERFACE = SERVICE_PACKAGE + ".IAvApService";

  private static final int USB_AUDIO = 2;
  private static final int CD_AUDIO = 15;
  private static final int DATA_DISC = 16;
  private static final int BLUETOOTH_AUDIO = 19;
  private static final int PANDORA = 27;
  private static final int IPOD = 40;
  private static final int CARPLAY = 44;
  private static final int ANDROID_AUTO = 45;
  private static final int PANDORA_USB = 224;
  private static final int PANDORA_BLUETOOTH = 225;
  private static final int IPOD_USB = 227;
  private static final int IPOD_BLUETOOTH = 228;

  private static final int PLAY_STARTED = 0;
  private static final int PLAY_RESUMED = 2;

  static final class Song {
    final String title;
    final String artist;
    final int positionSeconds;
    final int durationSeconds;
    final Bitmap artwork;

    Song(String title, String artist, int positionSeconds, int durationSeconds, Bitmap artwork) {
      this.title = title;
      this.artist = artist;
      this.positionSeconds = positionSeconds;
      this.durationSeconds = durationSeconds;
      this.artwork = artwork;
    }
  }

  private final Context context;
  private boolean bound;
  private volatile AudioService audio;

  private final ServiceConnection connection = new ServiceConnection() {
    @Override
    public void onServiceConnected(ComponentName name, IBinder binder) {
      if (!bound) return;
      try {
        audio = new AudioService(binder);
        Xlog.log("aaroad: SongReader connected to AvApService");
      } catch (Throwable t) {
        Xlog.log("aaroad: SongReader unavailable: " + t);
      }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
      audio = null;
    }
  };

  SongReader(Context context) {
    this.context = context.getApplicationContext();
  }

  void start() {
    if (bound) return;
    Intent intent = new Intent(SERVICE_INTERFACE);
    intent.setClassName(SERVICE_PACKAGE, SERVICE_PACKAGE + ".AvApService");
    try {
      bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
    } catch (Throwable ignored) {
      bound = false;
    }
  }

  void stop() {
    audio = null;
    if (bound) {
      bound = false;
      try {
        context.unbindService(connection);
      } catch (Throwable ignored) {
      }
    }
  }

  boolean connected() {
    return audio != null;
  }

  Song read() {
    AudioService service = audio;
    if (service == null) return null;
    try {
      Song song = service.readSong();
      return audio == service ? song : null;
    } catch (Throwable t) {
      if (!service.readFailureLogged) {
        service.readFailureLogged = true;
        Xlog.log("aaroad: SongReader metadata error: " + t);
      }
      return null;
    }
  }

  private static int titleSource(int activeSource) {
    switch (activeSource) {
      case IPOD_USB:
      case IPOD_BLUETOOTH:
        return IPOD;
      case PANDORA_USB:
      case PANDORA_BLUETOOTH:
        return PANDORA;
      case USB_AUDIO:
      case CD_AUDIO:
      case DATA_DISC:
      case BLUETOOTH_AUDIO:
      case PANDORA:
      case IPOD:
      case CARPLAY:
      case ANDROID_AUTO:
        return activeSource;
      default:
        return -1;
    }
  }

  private static final class AudioService {
    private final Object remote;
    private final Method currentSource;
    private final Method playStatus;
    private final Method displayData;
    private final Method dataPayload;
    private final Method artwork;
    private int artSource = -1;
    private String artTrack = "";
    private Bitmap currentArtwork;
    private long currentArtSig;
    private long prevArtSig;
    private long trackChangedAt;
    private long nextArtworkAttempt;
    boolean readFailureLogged;

    AudioService(IBinder binder) throws Exception {
      Class<?> stub = Class.forName(SERVICE_INTERFACE + "$Stub");
      Class<?> iface = Class.forName(SERVICE_INTERFACE);
      remote = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
      currentSource = iface.getMethod("getCurrentSource");
      playStatus = iface.getMethod("getPlayStatus", int.class);
      displayData = iface.getMethod("getDisplayData", int.class);
      Class<?> dataCls = displayData.getReturnType();
      dataPayload = dataCls.getMethod("getData");
      Method artMethod = null;
      try {
        artMethod = iface.getMethod("getArtwork", int.class, String.class);
      } catch (NoSuchMethodException ignored) {
      }
      artwork = artMethod;
    }

    Song readSong() throws IllegalAccessException, InvocationTargetException {
      Object srcObj = currentSource.invoke(remote);
      if (!(srcObj instanceof Integer)) return null;
      int activeSource = (Integer) srcObj;
      int source = titleSource(activeSource);
      if (source < 0) return null;
      Object stObj = playStatus.invoke(remote, source);
      if (!(stObj instanceof Integer)) return null;
      int status = (Integer) stObj;
      if (status != PLAY_STARTED && status != PLAY_RESUMED) return null;
      Object display = displayData.invoke(remote, source);
      if (display == null) return null;
      Object payload = dataPayload.invoke(display);
      if (payload == null) return null;

      String title = field(payload, "getTrackName");
      String artist = field(payload, "getArtistName");
      String album = field(payload, "getAlbumName");
      if (title == null) return null;
      Object srcCheck = currentSource.invoke(remote);
      if (!(srcCheck instanceof Integer) || (Integer) srcCheck != activeSource) return null;

      int positionSeconds = -1;
      int durationSeconds = -1;
      if (source == CARPLAY || source == ANDROID_AUTO || source == IPOD) {
        String durMethod = source == ANDROID_AUTO ? "getTotalPlayTime" : "getTotalPlaytime";
        int duration = numberField(payload, durMethod);
        int position = numberField(payload, "getCurrentPlayTime");
        int unitsPerSec = source == ANDROID_AUTO ? 1 : 1000;
        if (duration > 0 && position >= 0 && position <= duration) {
          durationSeconds = duration / unitsPerSec;
          positionSeconds = position / unitsPerSec;
        }
        if (durationSeconds <= 0 || durationSeconds > 86400 || positionSeconds < 0) {
          positionSeconds = -1;
          durationSeconds = -1;
        }
      }

      String key = title + "\n" + artist + "\n" + album;
      long now = SystemClock.elapsedRealtime();
      if (source != artSource || !key.equals(artTrack)) {
        if (currentArtSig != 0L) prevArtSig = currentArtSig;
        artSource = source;
        artTrack = key;
        currentArtwork = null;
        currentArtSig = 0L;
        trackChangedAt = now;
        nextArtworkAttempt = now + 1200L;
      }
      if (artwork != null && currentArtwork == null && now >= nextArtworkAttempt) {
        nextArtworkAttempt = now + (now - trackChangedAt < 20000L ? 1200L : 10000L);
        try {
          Object image = artwork.invoke(remote, source, null);
          if (image instanceof Bitmap) {
            Bitmap original = (Bitmap) image;
            Bitmap candidate;
            int max = Math.max(original.getWidth(), original.getHeight());
            if (max > 128) {
              float scale = 128f / max;
              candidate = Bitmap.createScaledBitmap(original,
                  Math.max(1, Math.round(original.getWidth() * scale)),
                  Math.max(1, Math.round(original.getHeight() * scale)), true);
            } else {
              candidate = original;
            }
            long sig = bitmapSignature(candidate);
            // AvApService often serves the previous song's cached cover for 2-5 s after a track skip;
            // wait for a fresh bitmap before latching (accept after 12 s in case both songs share an album).
            if (prevArtSig != 0L && sig == prevArtSig && (now - trackChangedAt) < 12000L) {
              if (candidate != original && !candidate.isRecycled()) candidate.recycle();
            } else {
              currentArtwork = candidate;
              currentArtSig = sig;
            }
          }
        } catch (Throwable ignored) {
        }
      }
      return new Song(title, artist, positionSeconds, durationSeconds, currentArtwork);
    }

    private static long bitmapSignature(Bitmap bmp) {
      if (bmp == null || bmp.isRecycled()) return 0L;
      int w = bmp.getWidth();
      int h = bmp.getHeight();
      if (w <= 0 || h <= 0) return 0L;
      long hash = 0xcbf29ce484222325L;
      hash = (hash ^ w) * 0x100000001b3L;
      hash = (hash ^ h) * 0x100000001b3L;
      for (int gy = 0; gy < 4; gy++) {
        int y = Math.min(h - 1, (gy * h) / 4 + h / 8);
        for (int gx = 0; gx < 4; gx++) {
          int x = Math.min(w - 1, (gx * w) / 4 + w / 8);
          hash = (hash ^ (bmp.getPixel(x, y) & 0xFFFFFFFFL)) * 0x100000001b3L;
        }
      }
      return hash == 0L ? 1L : hash;
    }

    private static int numberField(Object payload, String method) {
      try {
        Object value = payload.getClass().getMethod(method).invoke(payload);
        return value instanceof Number ? ((Number) value).intValue() : -1;
      } catch (Throwable ignored) {
        return -1;
      }
    }

    private static String field(Object payload, String method) {
      try {
        Object value = payload.getClass().getMethod(method).invoke(payload);
        if (!(value instanceof String)) return null;
        String text = ((String) value).replace('\r', ' ').replace('\n', ' ').trim();
        return text.length() == 0 ? null : text;
      } catch (Throwable ignored) {
        return null;
      }
    }
  }
}
