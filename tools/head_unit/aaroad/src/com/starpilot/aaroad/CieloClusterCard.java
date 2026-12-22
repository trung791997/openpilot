package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

// Authentic Android Auto Cielo (18.x Material 3 Expressive) 3rd Cluster Display for the 584x215 Civic cluster.
// Live-wired to Feed (comma nav/OP/speed limit/lanes/media/cover), SongReader (IAvApService fallback),
// ClimateBridge (read-only dual-zone HVAC state), and HeaderListener (instant 0..40 hardware volume bar).
// Shows a clean idle card (clock + road + OP/speed-limit badge) when no active route is present — no fake defaults.
// Clears the top 24px speedometer band.
final class CieloClusterCard extends View {
  private static final long THEME_ANIM_MS = 260L;
  private static final long MEDIA_SLIDE_MS = 240L;
  private static final long VOL_SHOW_MS = 2500L;
  private static final long NAV_FRESH_MS = 8000L;
  private static final long EXT_NAV_FRESH_MS = 10000L;

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final Matrix artMatrix = new Matrix();
  private final Typeface tfBold;
  private final Typeface tfMed;
  private final Typeface tfReg;
  private final RectF tmpRect = new RectF();
  private final Path tmpPath = new Path();
  private final AudioManager audioMgr;
  private final HeaderListener headerListener;
  private final SongReader songReader;
  private final SimpleDateFormat clockFmt = new SimpleDateFormat("h:mm", Locale.US);

  private boolean demoMode = false;
  private boolean lightMode = false;
  private float themeBlend = 0f;
  private float themeStart = 0f;
  private long themeAnimStartMs = 0L;
  private int accentRgb = 0xFF8CE0D0;
  private Bitmap lastCoverBmp = null;
  private Bitmap mediaArtBmp = null;
  private BitmapShader artShader = null;
  private Bitmap artShaderBmp = null;

  // Navigation state (null = idle)
  private String distanceText = null;
  private String roadText = null;
  private String etaText = null;
  private String remText = null;
  private float progress = 0f;
  private String navType = null;
  private String navModifier = null;
  private double navDistMeters = -1;
  private int[] lanes = null;
  private int[] lanesTake = null;

  // External TextView fallback (Meter.java seg_dist / next_road)
  private String extDistText = null;
  private String extRoadText = null;
  private long extNavAtMs = 0L;

  // Vehicle & climate state
  private String speedLimit = null;
  private String vehicleSub = "MAN";
  private boolean opActive = false;
  private CieloClimateBar.State climate = new CieloClimateBar.State();
  private String headerDriverTemp = null;
  private String headerPassengerTemp = null;
  private boolean singleZone = true;
  private long tempPulseUntilMs = 0L;

  // Now Playing right-card overlay with directional skip slide animation
  private String mediaTitle = null;
  private String mediaArtist = null;
  private float mediaProgress = -1f;
  private float mediaSlide = 0f;       // -1..1 offset during track skip
  private int mediaSlideDir = 0;
  private long mediaSlideStartMs = 0L;

  // Transient volume / fan bar state (morphs bottom progress strip for 2.5 s)
  private int volLevel = -1;
  private int volMax = HeaderEvent.VOLUME_MAX;
  private long volUntilMs = 0L;
  private int fanToastLevel = -1;
  private long fanUntilMs = 0L;
  private int lastObservedVol = -1;
  private boolean seenHeaderVol = false;
  private boolean liveRunning = false;
  private long lastClimatePollMs = 0L;
  private long lastSongPollMs = 0L;

  private final Runnable themeTick = new Runnable() {
    @Override
    public void run() {
      float target = lightMode ? 1f : 0f;
      long elapsed = System.currentTimeMillis() - themeAnimStartMs;
      float t = Math.min(1f, Math.max(0f, elapsed / (float) THEME_ANIM_MS));
      float e = 1f - (1f - t) * (1f - t) * (1f - t);
      themeBlend = themeStart + (target - themeStart) * e;
      invalidate();
      if (t < 1f) ui.postDelayed(this, 16L);
    }
  };

  private final Runnable slideTick = new Runnable() {
    @Override
    public void run() {
      long elapsed = System.currentTimeMillis() - mediaSlideStartMs;
      float t = Math.min(1f, Math.max(0f, elapsed / (float) MEDIA_SLIDE_MS));
      float e = 1f - (1f - t) * (1f - t) * (1f - t);
      mediaSlide = mediaSlideDir * (1f - e);
      invalidate();
      if (t < 1f) ui.postDelayed(this, 16L);
      else mediaSlide = 0f;
    }
  };

  private final Runnable volHideTick = new Runnable() {
    @Override
    public void run() {
      invalidate();
    }
  };

  private final Runnable liveTick = new Runnable() {
    @Override
    public void run() {
      if (!liveRunning) return;
      if (!demoMode) {
        syncFromFeed();
      }
      if (!seenHeaderVol && audioMgr != null) {
        try {
          int v = audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC);
          int m = Math.max(1, audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
          if (lastObservedVol >= 0 && v != lastObservedVol) {
            showVolume(v, m);
          }
          lastObservedVol = v;
        } catch (Throwable ignored) {}
      }
      long now = System.currentTimeMillis();
      if (!demoMode && now - lastClimatePollMs >= 1500L) {
        lastClimatePollMs = now;
        pollClimateAsync();
      }
      if (!demoMode && now - lastSongPollMs >= 1000L) {
        lastSongPollMs = now;
        pollSongFallbackIfNeeded();
      }
      ui.postDelayed(this, 250L);
    }
  };

  CieloClusterCard(Context ctx) {
    super(ctx);
    tfBold = loadFont("/data/local/tmp/Inter-Bold.ttf", Typeface.create("sans-serif", Typeface.BOLD));
    tfMed = loadFont("/data/local/tmp/Inter-Medium.ttf", Typeface.create("sans-serif-medium", Typeface.NORMAL));
    tfReg = loadFont("/data/local/tmp/Inter-Regular.ttf", Typeface.create("sans-serif", Typeface.NORMAL));
    AudioManager am = null;
    try { am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE); } catch (Throwable ignored) {}
    audioMgr = am;
    strokePaint.setStyle(Paint.Style.STROKE);
    climate.connected = false;
    climate.powerOn = false;
    songReader = new SongReader(ctx);
    headerListener = new HeaderListener(ctx, new HeaderListener.Listener() {
      @Override
      public void onTemps(String passenger, String driver, boolean passengerChanged, boolean driverChanged) {
        headerPassengerTemp = passenger;
        headerDriverTemp = driver;
        climate.connected = true;
        climate.powerOn = true;
        float df = HeaderEvent.degrees(driver);
        if (!Float.isNaN(df)) {
          if (df <= 40f) { climate.celsius = true; climate.tempHalfC = Math.round(df * 2f); }
          else { climate.celsius = false; climate.tempF = Math.round(df); }
        }
        float pf = HeaderEvent.degrees(passenger);
        if (!Float.isNaN(pf)) {
          if (pf <= 40f) climate.passTempHalfC = Math.round(pf * 2f);
          else climate.passTempF = Math.round(pf);
        }
        tempPulseUntilMs = System.currentTimeMillis() + VOL_SHOW_MS;
        ui.removeCallbacks(volHideTick);
        ui.postDelayed(volHideTick, VOL_SHOW_MS + 40L);
        postInvalidate();
      }

      @Override
      public void onFan(int level) {
        climate.connected = true;
        climate.fan = Math.max(0, Math.min(7, level));
        climate.powerOn = (climate.fan > 0 || climate.ac || climate.auto);
        showFan(climate.fan);
      }

      @Override
      public void onVolume(int level) {
        seenHeaderVol = true;
        showVolume(level, HeaderEvent.VOLUME_MAX);
      }
    });
  }

  private static Typeface loadFont(String path, Typeface fallback) {
    try {
      File f = new File(path);
      if (f.isFile() && f.canRead()) return Typeface.createFromFile(f);
    } catch (Throwable ignored) {}
    return fallback;
  }

  // Populates realistic preview data strictly for EmuActivity showcase mode.
  void setDemoData() {
    demoMode = true;
    accentRgb = 0xFFFFD8B5;
    distanceText = "0.4 mi";
    roadText = "Oak Lawn Ave";
    etaText = "12:38";
    remText = "14 min · 9.2 mi";
    progress = 0.68f;
    navType = "turn";
    navModifier = "right";
    navDistMeters = 640;
    lanes = new int[] {Lanes.STRAIGHT, Lanes.STRAIGHT, Lanes.STRAIGHT | Lanes.RIGHT};
    lanesTake = new int[] {0, 0, Lanes.RIGHT};
    speedLimit = "45";
    vehicleSub = "OP";
    opActive = true;
    climate.connected = true;
    climate.powerOn = true;
    climate.tempF = 71;
    climate.passTempF = 71;
    climate.fan = 4;
    climate.ac = true;
    climate.auto = true;
    postInvalidate();
  }

  void setDemoMode(boolean demo) {
    this.demoMode = demo;
  }

  void startLive() {
    if (liveRunning) return;
    liveRunning = true;
    lastObservedVol = -1;
    headerListener.start();
    if (!demoMode) songReader.start();
    ui.removeCallbacks(liveTick);
    ui.post(liveTick);
  }

  void stopLive() {
    liveRunning = false;
    headerListener.stop();
    songReader.stop();
    ui.removeCallbacks(liveTick);
  }

  @Override
  protected void onDetachedFromWindow() {
    stopLive();
    ui.removeCallbacks(themeTick);
    ui.removeCallbacks(slideTick);
    ui.removeCallbacks(volHideTick);
    super.onDetachedFromWindow();
  }

  void setLightMode(boolean light) { setLightMode(light, true); }

  void setLightMode(boolean light, boolean animate) {
    if (this.lightMode != light) {
      this.lightMode = light;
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

  void setAccentColor(int argb) {
    this.accentRgb = argb | 0xFF000000;
    postInvalidate();
  }

  void setVehicleStatus(String limit, String badge, boolean engaged) {
    this.speedLimit = limit;
    this.vehicleSub = badge;
    this.opActive = engaged;
    postInvalidate();
  }

  void setClimateState(CieloClimateBar.State s) {
    if (s != null) { this.climate = s; postInvalidate(); }
  }

  void setNav(String dist, String road, String eta, String rem, float prog) {
    if (dist != null) this.distanceText = dist;
    if (road != null) this.roadText = road;
    if (eta != null) this.etaText = eta;
    if (rem != null) this.remText = rem;
    if (prog >= 0f) this.progress = Math.max(0f, Math.min(1f, prog));
    postInvalidate();
  }

  // Fallback TextView hook from Meter.java (does not override live Feed nav).
  void setExternalNav(String dist, String road) {
    if (dist != null && dist.length() > 0) this.extDistText = dist;
    if (road != null && road.length() > 0) this.extRoadText = road;
    this.extNavAtMs = SystemClock.uptimeMillis();
  }

  // Updates Now Playing card on the right; dir = +1 slides in from right (next), -1 from left (prev).
  void setMedia(String title, String artist, int dir) {
    String nt = (title != null && title.trim().length() > 0) ? title.trim() : null;
    String na = (artist != null && artist.trim().length() > 0) ? artist.trim() : null;
    boolean changed = (nt != null && !nt.equals(this.mediaTitle))
        || (nt == null && this.mediaTitle != null);
    this.mediaTitle = nt;
    this.mediaArtist = na;
    if (dir != 0 && this.mediaTitle != null && changed) {
      mediaSlideDir = dir > 0 ? 1 : -1;
      mediaSlide = mediaSlideDir;
      mediaSlideStartMs = System.currentTimeMillis();
      ui.removeCallbacks(slideTick);
      ui.post(slideTick);
    } else if (changed) {
      mediaSlide = 0f;
      postInvalidate();
    }
  }

  void setMediaArtwork(Bitmap bmp) {
    Bitmap clean = (bmp != null && !bmp.isRecycled() && bmp.getWidth() > 0 && bmp.getHeight() > 0) ? bmp : null;
    this.mediaArtBmp = clean;
    if (clean != null && clean != lastCoverBmp) {
      lastCoverBmp = clean;
      int sampled = sampleSoftAccent(clean);
      if (sampled != 0) accentRgb = sampled;
    }
    postInvalidate();
  }

  void setSingleZone(boolean single) {
    this.singleZone = single;
    postInvalidate();
  }

  void showFan(int level) {
    this.fanToastLevel = Math.max(0, Math.min(7, level));
    this.fanUntilMs = System.currentTimeMillis() + VOL_SHOW_MS;
    this.volUntilMs = 0L;
    ui.removeCallbacks(volHideTick);
    ui.postDelayed(volHideTick, VOL_SHOW_MS + 40L);
    postInvalidate();
  }

  void showVolume(int level, int max) {
    this.volLevel = Math.max(0, level);
    this.volMax = Math.max(1, max);
    this.volUntilMs = System.currentTimeMillis() + VOL_SHOW_MS;
    this.fanUntilMs = 0L;
    ui.removeCallbacks(volHideTick);
    ui.postDelayed(volHideTick, VOL_SHOW_MS + 40L);
    postInvalidate();
  }

  private void syncFromFeed() {
    long now = SystemClock.uptimeMillis();
    boolean dirty = false;

    // 1. Navigation (comma Feed.nav -> Feed.aaNav -> Meter TextView fallback -> idle)
    Feed.Nav active = freshNav(now);
    if (active != null) {
      double m = Feed.turnMeters >= 0 && now - Feed.stateAt < NAV_FRESH_MS ? Feed.turnMeters : active.distance;
      String nd = m >= 0 ? formatDistance(m, Feed.metric) : null;
      String nr = (active.road != null && active.road.length() > 0) ? active.road
          : (active.text != null && active.text.length() > 0 ? active.text : null);
      if (!eq(nd, distanceText) || !eq(nr, roadText) || !eq(active.type, navType)
          || !eq(active.modifier, navModifier)) {
        dirty = true;
      }
      distanceText = nd;
      roadText = nr;
      navType = active.type;
      navModifier = active.modifier;
      navDistMeters = m;
      lanes = active.lanes;
      lanesTake = active.take;
      if (Feed.remainingSec > 0 && now - Feed.stateAt < NAV_FRESH_MS) {
        etaText = clockFmt.format(new Date(System.currentTimeMillis() + Math.round(Feed.remainingSec * 1000.0)));
        int mins = Math.max(1, (int) Math.round(Feed.remainingSec / 60.0));
        remText = Feed.remainingMeters > 0
            ? (mins + " min · " + formatDistance(Feed.remainingMeters, Feed.metric))
            : (mins + " min");
      } else {
        etaText = null;
        remText = null;
      }
    } else if (extNavAtMs > 0 && now - extNavAtMs < EXT_NAV_FRESH_MS && (extDistText != null || extRoadText != null)) {
      if (!eq(extDistText, distanceText) || !eq(extRoadText, roadText)) dirty = true;
      distanceText = extDistText;
      roadText = extRoadText;
      navType = null;
      navModifier = null;
      navDistMeters = -1;
      lanes = null;
      lanesTake = null;
      etaText = null;
      remText = null;
    } else {
      if (distanceText != null || navType != null || lanes != null) dirty = true;
      distanceText = null;
      roadText = (Feed.road != null && Feed.road.length() > 0) ? Feed.road : null;
      navType = null;
      navModifier = null;
      navDistMeters = -1;
      lanes = null;
      lanesTake = null;
      etaText = null;
      remText = null;
    }

    // 2. OP status & speed limit from Feed
    String fm = Feed.mode != null ? Feed.mode : "off";
    boolean newOp = "engaged".equals(fm) || "lat".equals(fm);
    String newBadge = "lat".equals(fm) ? "LAT" : ("engaged".equals(fm) || "standby".equals(fm) ? "OP" : "MAN");
    String newLimit = null;
    if (Feed.limitMs > 0 && now - Feed.stateAt < NAV_FRESH_MS) {
      double unit = Feed.metric ? (Feed.limitMs * 3.6) : (Feed.limitMs * 2.23694);
      newLimit = String.valueOf(Math.max(5, Math.round(unit / 5.0) * 5));
    }
    if (newOp != opActive || !eq(newBadge, vehicleSub) || !eq(newLimit, speedLimit)) {
      opActive = newOp;
      vehicleSub = newBadge;
      speedLimit = newLimit;
      dirty = true;
    }

    // 3. Media from Feed (with slide animation on track change + album-art accent sampling)
    String mt = Feed.mediaTitle;
    if (Feed.mediaStatus != null && mt != null && mt.trim().length() > 0) {
      int dir = (mediaTitle != null && !mt.trim().equals(mediaTitle)) ? 1 : 0;
      setMedia(mt, Feed.mediaArtist, dir);
      if (Feed.mediaDur > 0) {
        long est = Feed.mediaPos + Math.max(0L, now - Feed.mediaAt);
        mediaProgress = Math.max(0f, Math.min(1f, est / (float) Feed.mediaDur));
        dirty = true;
      } else {
        mediaProgress = -1f;
      }
      if (Feed.cover != null && !Feed.cover.isRecycled()) {
        if (mediaArtBmp != Feed.cover) {
          mediaArtBmp = Feed.cover;
          dirty = true;
        }
        if (Feed.cover != lastCoverBmp) {
          lastCoverBmp = Feed.cover;
          int sampled = sampleSoftAccent(Feed.cover);
          if (sampled != 0) accentRgb = sampled;
          dirty = true;
        }
      } else if (Feed.mediaArt == 0 && mediaArtBmp != null) {
        mediaArtBmp = null;
        dirty = true;
      }
    } else if (!songReader.connected()) {
      if (mediaTitle != null || mediaArtBmp != null) {
        setMedia(null, null, 0);
        mediaArtBmp = null;
        mediaProgress = -1f;
        dirty = true;
      }
    }

    if (dirty) postInvalidate();
  }

  private void pollSongFallbackIfNeeded() {
    if (Feed.mediaStatus != null && Feed.mediaTitle != null && Feed.mediaTitle.trim().length() > 0) return;
    if (!songReader.connected()) return;
    Thread t = new Thread(new Runnable() {
      @Override
      public void run() {
        final SongReader.Song s = songReader.read();
        ui.post(new Runnable() {
          @Override
          public void run() {
            if (Feed.mediaStatus != null && Feed.mediaTitle != null && Feed.mediaTitle.trim().length() > 0) return;
            if (s != null && s.title != null) {
              int dir = (mediaTitle != null && !s.title.equals(mediaTitle)) ? 1 : 0;
              setMedia(s.title, s.artist, dir);
              mediaProgress = (s.durationSeconds > 0 && s.positionSeconds >= 0)
                  ? Math.max(0f, Math.min(1f, s.positionSeconds / (float) s.durationSeconds)) : -1f;
              Bitmap sa = (s.artwork != null && !s.artwork.isRecycled()
                  && s.artwork.getWidth() > 0 && s.artwork.getHeight() > 0) ? s.artwork : null;
              mediaArtBmp = sa;
              if (sa != null && sa != lastCoverBmp) {
                lastCoverBmp = sa;
                int sampled = sampleSoftAccent(sa);
                if (sampled != 0) accentRgb = sampled;
              }
              postInvalidate();
            } else if (mediaTitle != null || mediaArtBmp != null) {
              setMedia(null, null, 0);
              mediaArtBmp = null;
              mediaProgress = -1f;
              postInvalidate();
            }
          }
        });
      }
    }, "cielo-song-fb");
    t.setDaemon(true);
    t.start();
  }

  private static Feed.Nav freshNav(long now) {
    Feed.Nav n = Feed.nav;
    if (n != null && now - n.at < NAV_FRESH_MS) return n;
    Feed.Nav aa = Feed.aaNav;
    if (aa != null && now - aa.at < NAV_FRESH_MS) return aa;
    return null;
  }

  private static String formatDistance(double meters, boolean metric) {
    if (metric) {
      if (meters < 1000.0) return Math.max(10, Math.round(meters / 10.0) * 10) + " m";
      double km = meters / 1000.0;
      return km < 10.0 ? String.format(Locale.US, "%.1f km", km) : (Math.round(km) + " km");
    }
    double feet = meters * 3.28084;
    if (feet < 1000.0) return Math.max(50, Math.round(feet / 50.0) * 50) + " ft";
    double mi = meters / 1609.344;
    return mi < 10.0 ? String.format(Locale.US, "%.1f mi", mi) : (Math.round(mi) + " mi");
  }

  private static int sampleSoftAccent(Bitmap bmp) {
    if (bmp == null || bmp.isRecycled()) return 0;
    try {
      int w = bmp.getWidth();
      int h = bmp.getHeight();
      if (w <= 0 || h <= 0) return 0;
      long r = 0, g = 0, b = 0;
      int cnt = 0;
      int stepX = Math.max(1, w / 6);
      int stepY = Math.max(1, h / 6);
      for (int y = stepY / 2; y < h; y += stepY) {
        for (int x = stepX / 2; x < w; x += stepX) {
          int px = bmp.getPixel(x, y);
          r += (px >> 16) & 0xFF;
          g += (px >> 8) & 0xFF;
          b += px & 0xFF;
          cnt++;
        }
      }
      if (cnt == 0) return 0;
      int avg = 0xFF000000 | ((int) (r / cnt) << 16) | ((int) (g / cnt) << 8) | (int) (b / cnt);
      // Soften toward warm pastel white so active ink always stays crisp and readable
      return CieloClimateBar.blendColor(avg, 0xFFEAF2F0, 0.48f);
    } catch (Throwable ignored) {
      return 0;
    }
  }

  private static boolean eq(String a, String b) {
    return a == null ? b == null : a.equals(b);
  }

  private void pollClimateAsync() {
    Thread t = new Thread(new Runnable() {
      @Override public void run() {
        LocalSocket sock = new LocalSocket();
        try {
          sock.connect(new LocalSocketAddress(ClimateBridge.SOCKET, LocalSocketAddress.Namespace.ABSTRACT));
          sock.setSoTimeout(600);
          OutputStream out = sock.getOutputStream();
          out.write("state\n".getBytes("UTF-8"));
          out.flush();
          BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), "UTF-8"));
          String resp = br.readLine();
          if (resp != null && resp.startsWith("ok ")) {
            final CieloClimateBar.State ns = new CieloClimateBar.State();
            int conn = parseKv(resp, "conn", 0);
            int fan = parseKv(resp, "fan", 0);
            int temp = parseKv(resp, "temp", 0);
            int pass = parseKv(resp, "pass", 0);
            int ac = parseKv(resp, "ac", 0);
            int auto = parseKv(resp, "auto", 0);
            int step = parseKv(resp, "step", 0);
            ns.connected = (conn != 0);
            ns.powerOn = (fan > 0 || temp > 0 || ac > 0 || auto > 0);
            ns.celsius = (step == 1);
            if (ns.celsius) {
              if (temp >= 30 && temp <= 64) ns.tempHalfC = temp;
              if (pass >= 30 && pass <= 64) ns.passTempHalfC = pass;
            } else {
              if (temp > 2) ns.tempF = temp + 26;
              if (pass > 2) ns.passTempF = pass + 26;
            }
            ns.fan = Math.max(0, Math.min(7, fan));
            ns.ac = (ac == 2);
            ns.auto = (auto == 1);
            ui.post(new Runnable() {
              @Override public void run() { setClimateState(ns); }
            });
          }
        } catch (Throwable ignored) {
        } finally {
          try { sock.close(); } catch (Throwable ignored) {}
        }
      }
    }, "cielo-cluster-clim");
    t.setDaemon(true);
    t.start();
  }

  private static int parseKv(String line, String key, int def) {
    String tok = key + "=";
    int i = line.indexOf(tok);
    if (i < 0) return def;
    int s = i + tok.length();
    int e = line.indexOf(' ', s);
    if (e < 0) e = line.length();
    try { return Integer.parseInt(line.substring(s, e).trim()); }
    catch (Throwable ignored) { return def; }
  }

  @Override
  protected void onDraw(Canvas c) {
    int w = getWidth();
    int h = getHeight();
    if (w <= 0 || h <= 0) return;

    float tb = themeBlend;
    int frostedCard = CieloClimateBar.blendColor(0xEE181A1E, 0xF7F8F9FA, tb);
    int washTop = CieloClimateBar.blendColor(CieloClimateBar.blendColor(0xFF1F2328, accentRgb, 0.22f),
                                             CieloClimateBar.blendColor(0xFFF1F3F4, accentRgb, 0.24f), tb);
    int washBot = CieloClimateBar.blendColor(0xFF101215, 0xFFE8EAED, tb);
    int fgPrimary = CieloClimateBar.blendColor(0xFFFAFAFA, 0xFF202124, tb);
    int fgMuted = CieloClimateBar.blendColor(0xFFBDC1C6, 0xFF3C4043, tb);
    int softPill = CieloClimateBar.blendColor(0xFF2E3238, 0xFFE8EAED, tb);
    int activePill = CieloClimateBar.blendColor(accentRgb, CieloClimateBar.blendColor(accentRgb, 0xFF202124, 0.08f), tb);
    int activeInk = 0xFF0B1C19;
    int trackBg = CieloClimateBar.blendColor(0x27F0F1F4, 0x22202124, tb);

    float padX = 12f;
    float topPad = Math.max(28f, h * 0.13f);
    float botPad = 10f;
    float cardH = h - topPad - botPad;
    float r = 32f;

    // 1. Left borderless frosted Turn-by-Turn / Idle Card (64% width)
    float gap = 12f;
    float leftW = (w - padX * 2f - gap) * 0.64f;
    RectF navCard = new RectF(padX, topPad, padX + leftW, h - botPad);
    fillPill(c, navCard, r, frostedCard);

    boolean hasNav = (distanceText != null && distanceText.length() > 0);
    if (hasNav) {
      float circleS = Math.min(62f, cardH * 0.34f);
      float cxBadge = navCard.left + 22f + circleS * 0.5f;
      float cyBadge = navCard.top + 22f + circleS * 0.5f;
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(activePill);
      c.drawCircle(cxBadge, cyBadge, circleS * 0.5f, paint);
      drawManeuverIcon(c, cxBadge, cyBadge, circleS, activeInk);

      float tx = cxBadge + circleS * 0.5f + 16f;
      paint.setStyle(Paint.Style.FILL);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setTypeface(tfMed);
      paint.setTextSize(Math.min(36f, cardH * 0.20f));
      paint.setColor(fgPrimary);
      c.drawText(distanceText, tx, cyBadge - 2f, paint);

      paint.setTypeface(tfReg);
      paint.setTextSize(Math.min(20f, cardH * 0.11f));
      paint.setColor(fgMuted);
      c.drawText(ellipsize(roadText != null ? roadText : "Next turn", 24), tx, cyBadge + Math.min(24f, cardH * 0.13f), paint);
    } else {
      // Clean idle state: live clock + current road (or Ready)
      float tx = navCard.left + 26f;
      paint.setStyle(Paint.Style.FILL);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setTypeface(tfMed);
      paint.setTextSize(Math.min(44f, cardH * 0.24f));
      paint.setColor(fgPrimary);
      c.drawText(clockFmt.format(new Date()), tx, navCard.top + cardH * 0.34f, paint);

      paint.setTypeface(tfReg);
      paint.setTextSize(Math.min(20f, cardH * 0.11f));
      paint.setColor(fgMuted);
      String idleSub = (roadText != null && roadText.length() > 0) ? roadText : "Ready · No active route";
      c.drawText(ellipsize(idleSub, 28), tx, navCard.top + cardH * 0.50f, paint);
    }

    // Bottom row inside nav card: real lane arrows (when available) + Speed/OP badge pair
    float bottomRowY = navCard.bottom - 46f;
    if (hasNav && lanes != null && lanes.length > 0
        && (navDistMeters < 0 || Lanes.shown(lanes, navDistMeters))) {
      int count = Math.min(6, lanes.length);
      float step = 30f;
      float startX = navCard.left + 28f;
      float sz = 22f;
      float[] line = new float[24];
      float[] head = new float[6];
      for (int i = 0; i < count; i++) {
        int lit = (lanesTake != null && i < lanesTake.length) ? lanesTake[i] : 0;
        drawLaneCell(c, startX + i * step, bottomRowY, sz, lanes[i], lit, fgPrimary,
            CieloClimateBar.blendColor(fgMuted, frostedCard, 0.45f), line, head);
      }
    }

    float bpW = 104f;
    float bpH = 40f;
    RectF badgePair = new RectF(navCard.right - 22f - bpW, bottomRowY - bpH * 0.5f, navCard.right - 22f, bottomRowY + bpH * 0.5f);
    fillPill(c, badgePair, 12f, softPill);
    RectF limRect = new RectF(badgePair.left + 4f, badgePair.top + 4f, badgePair.centerX() - 2f, badgePair.bottom - 4f);
    fillPill(c, limRect, 9f, 0xFFF7F8FA);
    drawCenteredText(c, speedLimit != null ? speedLimit : "--", limRect.centerX(), limRect.top + limRect.height() * 0.42f, 14f, 0xFF181A1F, tfBold);
    drawCenteredText(c, Feed.metric ? "KPH" : "MPH", limRect.centerX(), limRect.top + limRect.height() * 0.78f, 7f, 0xFF5F6368, tfBold);
    int opFg = opActive ? CieloClimateBar.blendColor(0xFF81C995, 0xFF137333, tb) : fgMuted;
    drawCenteredText(c, vehicleSub, badgePair.centerX() + 25f, badgePair.centerY(), 13.5f, opFg, tfBold);

    // Bottom progress strip — morphs into live Volume / Fan Bar on knob change; otherwise route or song progress
    long nowWall = System.currentTimeMillis();
    boolean showingVol = volLevel >= 0 && nowWall < volUntilMs;
    boolean showingFan = !showingVol && fanToastLevel >= 0 && nowWall < fanUntilMs;
    float barY = navCard.bottom - 16f;
    float barLeft = navCard.left + 22f;
    float barRight = navCard.right - 22f;
    if (showingVol || showingFan) {
      String vLbl = showingVol ? ("VOL " + volLevel) : (fanToastLevel == 0 ? "FAN OFF" : ("FAN " + fanToastLevel));
      float frac = showingVol
          ? Math.max(0f, Math.min(1f, volLevel / (float) volMax))
          : Math.max(0f, Math.min(1f, fanToastLevel / 7f));
      paint.setTypeface(tfBold);
      paint.setTextSize(12.5f);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setColor(activePill);
      c.drawText(vLbl, barLeft, barY + 6f, paint);
      float vlW = paint.measureText(vLbl) + 10f;
      tmpRect.set(barLeft + vlW, barY, barRight, barY + 6f);
      fillPill(c, tmpRect, 3f, trackBg);
      if (frac > 0.01f) {
        tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * frac;
        fillPill(c, tmpRect, 3f, activePill);
      }
    } else {
      float showProg = hasNav && progress > 0f ? progress : (mediaProgress >= 0f ? mediaProgress : 0f);
      tmpRect.set(barLeft, barY, barRight, barY + 5f);
      fillPill(c, tmpRect, 2.5f, trackBg);
      if (showProg > 0f) {
        tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * showProg;
        fillPill(c, tmpRect, 2.5f, activePill);
      }
    }

    // 2. Right borderless warm-wash Card (36% width): Now Playing / ETA / Climate
    float rightX = navCard.right + gap;
    RectF rightCard = new RectF(rightX, topPad, w - padX, h - botPad);
    paint.setStyle(Paint.Style.FILL);
    paint.setShader(new LinearGradient(rightCard.left, rightCard.top, rightCard.right, rightCard.bottom,
        washTop, washBot, Shader.TileMode.CLAMP));
    c.drawRoundRect(rightCard, r, r, paint);
    paint.setShader(null);

    // Synced Climate pill nested cleanly at bottom of right card (dual-zone aware)
    float pillW = rightCard.width() * 0.84f;
    float pillH = Math.min(46f, cardH * 0.24f);
    RectF climPill = new RectF(rightCard.centerX() - pillW * 0.5f, rightCard.bottom - 18f - pillH,
                               rightCard.centerX() + pillW * 0.5f, rightCard.bottom - 18f);

    if (mediaTitle != null) {
      float mediaTop = rightCard.top + 12f;
      float mediaBot = climPill.top - 10f;
      float mediaH = Math.max(24f, mediaBot - mediaTop);
      float mediaCy = (mediaTop + mediaBot) * 0.5f;
      c.save();
      c.clipRect(rightCard);
      float dx = mediaSlide * rightCard.width() * 0.45f;
      Bitmap art = (mediaArtBmp != null && !mediaArtBmp.isRecycled()
          && mediaArtBmp.getWidth() > 0 && mediaArtBmp.getHeight() > 0) ? mediaArtBmp : null;
      if (art != null) {
        float padIn = Math.max(12f, rightCard.width() * 0.065f);
        float artS = Math.min(mediaH * 0.84f, rightCard.width() * 0.34f);
        float artL = rightCard.left + padIn + dx;
        float artT = mediaCy - artS * 0.5f;
        tmpRect.set(artL, artT, artL + artS, artT + artS);
        float artR = Math.max(8f, artS * 0.18f);
        if (art != artShaderBmp) {
          artShader = new BitmapShader(art, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
          artShaderBmp = art;
          artPaint.setShader(artShader);
        }
        float bw = art.getWidth();
        float bh = art.getHeight();
        float sc = Math.max(artS / bw, artS / bh);
        float ox = tmpRect.left + (artS - bw * sc) * 0.5f;
        float oy = tmpRect.top + (artS - bh * sc) * 0.5f;
        artMatrix.reset();
        artMatrix.setScale(sc, sc);
        artMatrix.postTranslate(ox, oy);
        artShader.setLocalMatrix(artMatrix);
        c.drawRoundRect(tmpRect, artR, artR, artPaint);
        strokePaint.setColor(CieloClimateBar.blendColor(0x28FFFFFF, 0x1E000000, tb));
        strokePaint.setStrokeWidth(1.5f);
        c.drawRoundRect(tmpRect, artR, artR, strokePaint);

        float textGap = Math.max(10f, rightCard.width() * 0.045f);
        float textL = tmpRect.right + textGap;
        float textMaxW = Math.max(24f, (rightCard.right - padIn + dx) - textL);
        float titleCy = (mediaArtist != null) ? (mediaCy - Math.min(12f, cardH * 0.068f)) : mediaCy;
        drawLeftText(c, mediaTitle, textL, titleCy, textMaxW,
            Math.min(18.5f, cardH * 0.105f), fgPrimary, tfBold);
        if (mediaArtist != null) {
          drawLeftText(c, mediaArtist, textL, mediaCy + Math.min(14f, cardH * 0.080f), textMaxW,
              Math.min(14.5f, cardH * 0.085f), fgMuted, tfReg);
        }
      } else {
        float maxW = Math.max(24f, rightCard.width() - 24f);
        drawCenteredTextFit(c, mediaTitle, rightCard.centerX() + dx, rightCard.top + cardH * 0.28f, maxW,
            Math.min(20f, cardH * 0.12f), fgPrimary, tfBold);
        if (mediaArtist != null) {
          drawCenteredTextFit(c, mediaArtist, rightCard.centerX() + dx, rightCard.top + cardH * 0.46f, maxW,
              Math.min(16f, cardH * 0.095f), fgMuted, tfReg);
        }
      }
      c.restore();
    } else if (etaText != null) {
      drawCenteredText(c, etaText, rightCard.centerX(), rightCard.top + cardH * 0.28f,
          Math.min(40f, cardH * 0.21f), fgPrimary, tfMed);
      if (remText != null) {
        drawCenteredText(c, remText, rightCard.centerX(), rightCard.top + cardH * 0.47f,
            Math.min(16f, cardH * 0.088f), fgMuted, tfReg);
      }
    } else {
      drawCenteredText(c, opActive ? "Openpilot" : "Civic HUD", rightCard.centerX(), rightCard.top + cardH * 0.29f,
          Math.min(23f, cardH * 0.13f), fgPrimary, tfMed);
      drawCenteredText(c, hasNav ? "Guiding" : "No media", rightCard.centerX(), rightCard.top + cardH * 0.47f,
          Math.min(15f, cardH * 0.09f), fgMuted, tfReg);
    }

    boolean tempHot = System.currentTimeMillis() < tempPulseUntilMs;
    int pillBg = tempHot ? CieloClimateBar.blendColor(activePill, 0xFFFFFFFF, 0.25f) : activePill;
    fillPill(c, climPill, pillH * 0.5f, pillBg);
    if (tempHot) {
      strokePaint.setColor(CieloClimateBar.blendColor(0x99FFFFFF, 0x66000000, tb));
      strokePaint.setStrokeWidth(2f);
      c.drawRoundRect(climPill, pillH * 0.5f, pillH * 0.5f, strokePaint);
    }
    drawCenteredText(c, formatClimatePill(), climPill.centerX(), climPill.centerY(),
        Math.min(17.5f, pillH * 0.41f), activeInk, tfMed);
  }

  private String formatClimatePill() {
    if (!climate.connected) return "HVAC --";
    if (!climate.powerOn) return "HVAC Off";
    String drv = headerDriverTemp != null ? formatHeaderTemp(headerDriverTemp)
        : (climate.celsius
            ? ((climate.tempHalfC % 2 == 0) ? (climate.tempHalfC / 2 + "°") : (climate.tempHalfC / 2 + ".5°"))
            : (climate.tempF <= 57 ? "LO" : (climate.tempF >= 87 ? "HI" : (climate.tempF + "°"))));
    if (!singleZone) {
      String pass = headerPassengerTemp != null ? formatHeaderTemp(headerPassengerTemp) : null;
      if (pass == null) {
        if (climate.celsius && climate.passTempHalfC >= 30 && climate.passTempHalfC <= 64) {
          pass = (climate.passTempHalfC % 2 == 0)
              ? (climate.passTempHalfC / 2 + "°") : (climate.passTempHalfC / 2 + ".5°");
        } else if (!climate.celsius && climate.passTempF >= 57 && climate.passTempF <= 87) {
          pass = climate.passTempF <= 57 ? "LO" : (climate.passTempF >= 87 ? "HI" : (climate.passTempF + "°"));
        }
      }
      if (pass != null && !pass.equals(drv)) {
        return drv + " / " + pass;
      }
    }
    return drv + "  ·  " + (climate.ac ? "A/C" : (climate.auto ? "Auto" : ("F" + climate.fan)));
  }

  private static String formatHeaderTemp(String t) {
    if (t == null) return "--";
    String s = t.trim();
    if ("LO".equalsIgnoreCase(s) || "HI".equalsIgnoreCase(s)) return s.toUpperCase(Locale.US);
    return s.endsWith("°") ? s : (s + "°");
  }

  private void drawManeuverIcon(Canvas c, float cx, float cy, float circleS, int color) {
    if (navType != null) {
      int px = Math.max(24, Math.round(circleS * 0.56f));
      Bitmap arrow = NavArrow.get(navType, navModifier != null ? navModifier : "", px);
      if (arrow != null) {
        iconPaint.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        float half = px * 0.5f;
        tmpRect.set(cx - half, cy - half, cx + half, cy + half);
        c.drawBitmap(arrow, null, tmpRect, iconPaint);
        return;
      }
    }
    drawVectorManeuverArrow(c, cx, cy, circleS * 0.25f, navType, navModifier, color);
  }

  private void drawVectorManeuverArrow(Canvas c, float cx, float cy, float r, String type, String mod, int color) {
    String m = mod == null ? "" : mod.toLowerCase(Locale.US);
    String t = type == null ? "" : type.toLowerCase(Locale.US);
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(5f);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);

    if (m.contains("uturn")) {
      tmpPath.reset();
      tmpPath.moveTo(cx + r * 0.45f, cy + r * 0.85f);
      tmpPath.lineTo(cx + r * 0.45f, cy - r * 0.25f);
      tmpPath.quadTo(cx, cy - r * 1.0f, cx - r * 0.45f, cy - r * 0.25f);
      tmpPath.lineTo(cx - r * 0.45f, cy + r * 0.65f);
      c.drawPath(tmpPath, strokePaint);
      tmpPath.reset();
      tmpPath.moveTo(cx - r * 0.88f, cy + r * 0.20f);
      tmpPath.lineTo(cx - r * 0.45f, cy + r * 0.72f);
      tmpPath.lineTo(cx - r * 0.02f, cy + r * 0.20f);
      c.drawPath(tmpPath, strokePaint);
      return;
    }
    if (m.contains("left")) {
      tmpPath.reset();
      tmpPath.moveTo(cx + r * 0.45f, cy + r * 0.90f);
      tmpPath.lineTo(cx + r * 0.45f, cy - r * 0.12f);
      tmpPath.quadTo(cx + r * 0.45f, cy - r * 0.55f, cx - r * 0.10f, cy - r * 0.55f);
      tmpPath.lineTo(cx - r * 0.85f, cy - r * 0.55f);
      c.drawPath(tmpPath, strokePaint);
      tmpPath.reset();
      tmpPath.moveTo(cx - r * 0.38f, cy - r * 1.00f);
      tmpPath.lineTo(cx - r * 0.92f, cy - r * 0.55f);
      tmpPath.lineTo(cx - r * 0.38f, cy - r * 0.10f);
      c.drawPath(tmpPath, strokePaint);
      return;
    }
    if (m.contains("straight") || t.equals("continue") || t.equals("new name") || t.equals("depart")) {
      c.drawLine(cx, cy + r * 0.90f, cx, cy - r * 0.82f, strokePaint);
      tmpPath.reset();
      tmpPath.moveTo(cx - r * 0.48f, cy - r * 0.30f);
      tmpPath.lineTo(cx, cy - r * 0.90f);
      tmpPath.lineTo(cx + r * 0.48f, cy - r * 0.30f);
      c.drawPath(tmpPath, strokePaint);
      return;
    }
    // Default / right turn
    tmpPath.reset();
    tmpPath.moveTo(cx - r * 0.45f, cy + r * 0.90f);
    tmpPath.lineTo(cx - r * 0.45f, cy - r * 0.12f);
    tmpPath.quadTo(cx - r * 0.45f, cy - r * 0.55f, cx + r * 0.10f, cy - r * 0.55f);
    tmpPath.lineTo(cx + r * 0.85f, cy - r * 0.55f);
    c.drawPath(tmpPath, strokePaint);
    tmpPath.reset();
    tmpPath.moveTo(cx + r * 0.38f, cy - r * 1.00f);
    tmpPath.lineTo(cx + r * 0.92f, cy - r * 0.55f);
    tmpPath.lineTo(cx + r * 0.38f, cy - r * 0.10f);
    c.drawPath(tmpPath, strokePaint);
  }

  private void drawLaneCell(Canvas c, float cx, float cy, float s, int arrows, int lit,
      int litColor, int dimColor, float[] line, float[] head) {
    int[] order = new int[10];
    int count = Lanes.order(arrows, lit, order);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    for (int i = 0; i < count; i++) {
      int bit = order[i];
      int pts = Lanes.arrow(bit, false, cx, cy, s, line, head);
      int col = (bit == lit) ? litColor : dimColor;
      strokePaint.setColor(col);
      strokePaint.setStrokeWidth(bit == lit ? 2.8f : 2.0f);
      tmpPath.reset();
      if (pts >= 2) {
        tmpPath.moveTo(line[0], line[1]);
        for (int p = 2; p < pts * 2; p += 2) tmpPath.lineTo(line[p], line[p + 1]);
        c.drawPath(tmpPath, strokePaint);
      }
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(col);
      tmpPath.reset();
      tmpPath.moveTo(head[0], head[1]);
      tmpPath.lineTo(head[2], head[3]);
      tmpPath.lineTo(head[4], head[5]);
      tmpPath.close();
      c.drawPath(tmpPath, paint);
    }
  }

  private static String ellipsize(String s, int max) {
    if (s == null || s.length() <= max) return s == null ? "" : s;
    return s.substring(0, Math.max(1, max - 1)) + "…";
  }

  private static String fitText(String s, Paint p, float maxW) {
    if (s == null || s.length() == 0) return "";
    if (p.measureText(s) <= maxW) return s;
    int end = s.length();
    while (end > 1) {
      end--;
      String cand = s.substring(0, end).trim() + "…";
      if (p.measureText(cand) <= maxW) return cand;
    }
    return s.substring(0, 1) + "…";
  }

  private void fillPill(Canvas c, RectF r, float radius, int fillColor) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(fillColor);
    c.drawRoundRect(r, radius, radius, paint);
  }

  private void drawLeftText(Canvas c, String text, float x, float cy, float maxW, float sizePx, int color, Typeface tf) {
    paint.setStyle(Paint.Style.FILL);
    paint.setTypeface(tf);
    paint.setTextSize(sizePx);
    paint.setTextAlign(Paint.Align.LEFT);
    paint.setColor(color);
    Paint.FontMetrics fm = paint.getFontMetrics();
    c.drawText(fitText(text, paint, maxW), x, cy - (fm.ascent + fm.descent) * 0.5f, paint);
  }

  private void drawCenteredTextFit(Canvas c, String text, float cx, float cy, float maxW, float sizePx, int color, Typeface tf) {
    paint.setStyle(Paint.Style.FILL);
    paint.setTypeface(tf);
    paint.setTextSize(sizePx);
    paint.setTextAlign(Paint.Align.CENTER);
    paint.setColor(color);
    Paint.FontMetrics fm = paint.getFontMetrics();
    c.drawText(fitText(text, paint, maxW), cx, cy - (fm.ascent + fm.descent) * 0.5f, paint);
  }

  private void drawCenteredText(Canvas c, String text, float cx, float cy, float sizePx, int color, Typeface tf) {
    paint.setStyle(Paint.Style.FILL);
    paint.setTypeface(tf);
    paint.setTextSize(sizePx);
    paint.setTextAlign(Paint.Align.CENTER);
    paint.setColor(color);
    Paint.FontMetrics fm = paint.getFontMetrics();
    c.drawText(text, cx, cy - (fm.ascent + fm.descent) * 0.5f, paint);
  }
}
