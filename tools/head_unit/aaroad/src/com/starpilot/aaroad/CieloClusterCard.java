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
// Opaque full-bleed 584x215 layout covering Honda's underlying navi_layout background bars.
final class CieloClusterCard extends View {
  private static final long THEME_ANIM_MS = 260L;
  private static final long MEDIA_SLIDE_MS = 240L;
  private static final long VOL_SHOW_MS = 2500L;
  private static final long NAV_FRESH_MS = 8000L;
  private static final long AA_NAV_FRESH_MS = 15000L;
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
  private Bitmap blurBackdropBmp = null;
  private Bitmap blurBackdropSrc = null;
  private boolean blurBackdropLight = false;
  private final Paint blurPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
  private final android.graphics.Rect blurSrcRect = new android.graphics.Rect();

  // Navigation state (null = idle)
  private String distanceText = null;
  private String roadText = null;
  private String navText = null;
  private String etaText = null;
  private String remText = null;
  private float progress = 0f;
  private String navType = null;
  private String navModifier = null;
  private double navDistMeters = -1;
  private int[] lanes = null;
  private int[] lanesTake = null;
  private Bitmap navIconBmp = null;

  // External TextView / ImageView fallback (Meter.java seg_dist / next_road / turn_icon)
  private String extDistText = null;
  private String extRoadText = null;
  private Bitmap extNavIconBmp = null;
  private long extNavAtMs = 0L;

  // Vehicle & climate state
  private String speedLimit = null;
  private String vehicleSub = null;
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
    NativeNeon.ensureLoaded(ctx);
    NativeFeedRs.ensureLoaded(ctx);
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
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    if (getVisibility() == View.VISIBLE && !liveRunning) {
      startLive();
    }
  }

  @Override
  protected void onDetachedFromWindow() {
    stopLive();
    clearBlurBackdrop();
    ui.removeCallbacks(themeTick);
    ui.removeCallbacks(slideTick);
    ui.removeCallbacks(volHideTick);
    super.onDetachedFromWindow();
  }

  private void clearBlurBackdrop() {
    if (blurBackdropBmp != null && !blurBackdropBmp.isRecycled()) {
      blurBackdropBmp.recycle();
    }
    blurBackdropBmp = null;
    blurBackdropSrc = null;
  }

  private Bitmap getOrBuildBlurredBackdrop(Bitmap art, boolean light) {
    if (art == null || art.isRecycled() || !NativeNeon.isAvailable()) return null;
    if (blurBackdropBmp != null && !blurBackdropBmp.isRecycled()
        && blurBackdropSrc == art && blurBackdropLight == light) {
      return blurBackdropBmp;
    }
    try {
      int tw = 96, th = 64;
      Bitmap bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
      Canvas bc = new Canvas(bmp);
      int sw = art.getWidth(), sh = art.getHeight();
      float scale = Math.max(tw / (float) sw, th / (float) sh);
      int cw = Math.max(1, Math.round(tw / scale));
      int ch = Math.max(1, Math.round(th / scale));
      int sx = Math.max(0, (sw - cw) / 2);
      int sy = Math.max(0, (sh - ch) / 2);
      blurSrcRect.set(sx, sy, Math.min(sw, sx + cw), Math.min(sh, sy + ch));
      tmpRect.set(0f, 0f, tw, th);
      bc.drawBitmap(art, blurSrcRect, tmpRect, blurPaint);
      long us = NativeNeon.blurAlbumBackdrop(bmp, 8, !light);
      if (us >= 0L) {
        Xlog.log("aaroad: cielo NEON blur 96x64 r=8 in " + us + " us");
        clearBlurBackdrop();
        blurBackdropBmp = bmp;
        blurBackdropSrc = art;
        blurBackdropLight = light;
        return bmp;
      }
      bmp.recycle();
    } catch (Throwable ignored) {}
    return null;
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

  // Fallback TextView / ImageView hook from Meter.java (does not override live Feed nav).
  void setExternalNav(String dist, String road) {
    if (dist != null && dist.length() > 0) this.extDistText = dist;
    if (road != null && road.length() > 0) this.extRoadText = road;
    this.extNavAtMs = SystemClock.uptimeMillis();
  }

  void setExternalNavIcon(Bitmap bmp) {
    this.extNavIconBmp = (bmp != null && !bmp.isRecycled() && bmp.getWidth() > 0 && bmp.getHeight() > 0) ? bmp : null;
    if (this.extNavIconBmp != null) {
      this.extNavAtMs = SystemClock.uptimeMillis();
    }
    postInvalidate();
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
    } else if (clean == null) {
      lastCoverBmp = null;
      clearBlurBackdrop();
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
      boolean isCommaNav = (active == Feed.nav);
      double m = (isCommaNav && Feed.turnMeters >= 0 && now - Feed.stateAt < NAV_FRESH_MS)
          ? Feed.turnMeters
          : MapView.turnLeft(active, now);
      String nd = m >= 0 ? formatDistance(m, Feed.metric)
          : ((active.road != null && active.road.length() > 0) || (active.type != null && active.type.length() > 0) ? "--" : null);
      String nr = (active.road != null && active.road.length() > 0) ? active.road
          : (active.text != null && active.text.length() > 0 ? active.text : null);
      String ntx = (active.text != null && active.text.length() > 0) ? active.text : nr;
      Bitmap nIcon = (active.icon != null && !active.icon.isRecycled()) ? active.icon
          : ((extNavAtMs > 0 && now - extNavAtMs < EXT_NAV_FRESH_MS && extNavIconBmp != null && !extNavIconBmp.isRecycled())
              ? extNavIconBmp : null);
      if (!eq(nd, distanceText) || !eq(nr, roadText) || !eq(ntx, navText) || !eq(active.type, navType)
          || !eq(active.modifier, navModifier) || nIcon != navIconBmp) {
        dirty = true;
      }
      distanceText = nd;
      roadText = nr;
      navText = ntx;
      navType = active.type;
      navModifier = active.modifier;
      navDistMeters = m;
      lanes = active.lanes;
      lanesTake = active.take;
      navIconBmp = nIcon;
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
      Bitmap nIcon = (extNavIconBmp != null && !extNavIconBmp.isRecycled()) ? extNavIconBmp : null;
      if (!eq(extDistText, distanceText) || !eq(extRoadText, roadText) || nIcon != navIconBmp) dirty = true;
      distanceText = extDistText;
      roadText = extRoadText;
      navText = extRoadText;
      navType = null;
      navModifier = null;
      navDistMeters = -1;
      lanes = null;
      lanesTake = null;
      navIconBmp = nIcon;
      etaText = null;
      remText = null;
    } else {
      if (distanceText != null || navType != null || lanes != null || navIconBmp != null) dirty = true;
      distanceText = null;
      roadText = (Feed.road != null && Feed.road.length() > 0) ? Feed.road : null;
      navText = null;
      navType = null;
      navModifier = null;
      navDistMeters = -1;
      lanes = null;
      lanesTake = null;
      navIconBmp = null;
      etaText = null;
      remText = null;
    }

    // 2. OP status & speed limit from Feed (omit "MAN" when manual — only show OP/LAT when active)
    String fm = Feed.mode != null ? Feed.mode : "off";
    boolean newOp = "engaged".equals(fm) || "lat".equals(fm);
    String newBadge = "lat".equals(fm) ? "LAT" : ("engaged".equals(fm) || "standby".equals(fm) ? "OP" : null);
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

    // 3. Media from Feed (with slide animation on track change + strict coverId == mediaArt check so old art never sticks)
    String mt = Feed.mediaTitle;
    boolean feedHasMedia = Feed.mediaStatus != null
        && !"stopped".equalsIgnoreCase(Feed.mediaStatus)
        && mt != null && mt.trim().length() > 0;
    if (feedHasMedia) {
      int dir = (mediaTitle != null && !mt.trim().equals(mediaTitle)) ? 1 : 0;
      setMedia(mt, Feed.mediaArtist, dir);
      if (Feed.mediaDur > 0) {
        long est = Feed.mediaPos + Math.max(0L, now - Feed.mediaAt);
        mediaProgress = Math.max(0f, Math.min(1f, est / (float) Feed.mediaDur));
        dirty = true;
      } else {
        mediaProgress = -1f;
      }
      Bitmap cover = Feed.cover;
      if (cover != null && !cover.isRecycled() && Feed.mediaArt != 0 && Feed.coverId == Feed.mediaArt) {
        if (mediaArtBmp != cover) {
          mediaArtBmp = cover;
          dirty = true;
        }
        if (cover != lastCoverBmp) {
          lastCoverBmp = cover;
          int sampled = sampleSoftAccent(cover);
          if (sampled != 0) accentRgb = sampled;
          dirty = true;
        }
      } else if (mediaArtBmp != null || blurBackdropBmp != null) {
        mediaArtBmp = null;
        lastCoverBmp = null;
        clearBlurBackdrop();
        dirty = true;
      }
    } else if (!songReader.connected()) {
      if (mediaTitle != null || mediaArtBmp != null || blurBackdropBmp != null) {
        setMedia(null, null, 0);
        mediaArtBmp = null;
        lastCoverBmp = null;
        clearBlurBackdrop();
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
              } else if (sa == null) {
                lastCoverBmp = null;
                clearBlurBackdrop();
              }
              postInvalidate();
            } else if (mediaTitle != null || mediaArtBmp != null || blurBackdropBmp != null) {
              setMedia(null, null, 0);
              mediaArtBmp = null;
              lastCoverBmp = null;
              clearBlurBackdrop();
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
    if (n != null && now - n.at < NAV_FRESH_MS
        && (n.distance >= 0 || (n.type != null && n.type.length() > 0))) {
      return n;
    }
    Feed.Nav aa = Feed.aaNav;
    if (aa != null && now - aa.at < AA_NAV_FRESH_MS
        && (aa.distance >= 0 || (aa.type != null && aa.type.length() > 0))) {
      return aa;
    }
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
              if (temp == 1) ns.tempHalfC = 64;
              else if (temp == 2) ns.tempHalfC = 30;
              else if (temp >= 30 && temp <= 64) ns.tempHalfC = temp;
              if (pass == 1) ns.passTempHalfC = 64;
              else if (pass == 2) ns.passTempHalfC = 30;
              else if (pass >= 30 && pass <= 64) ns.passTempHalfC = pass;
            } else {
              if (temp == 1) ns.tempF = 87;
              else if (temp == 2) ns.tempF = 57;
              else if (temp > 2) ns.tempF = temp + 26;
              if (pass == 1) ns.passTempF = 87;
              else if (pass == 2) ns.passTempF = 57;
              else if (pass > 2) ns.passTempF = pass + 26;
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
    int rawW = getWidth();
    int rawH = getHeight();
    if (rawW <= 0 || rawH <= 0) return;

    final float w = 584f;
    final float h = 215f;
    c.save();
    c.scale(rawW / w, rawH / h);
    c.drawColor(Color.BLACK);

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

    // Full-bleed across the 584x215 Civic cluster LCD with inner edge padding
    float padX = 4f;
    float topPad = 4f;
    float botPad = 4f;
    float cardH = h - topPad - botPad;
    float gap = 8f;

    boolean hasNav = (distanceText != null && distanceText.length() > 0);
    float leftFrac = hasNav ? 0.54f : 0.50f;
    float leftW = (w - padX * 2f - gap) * leftFrac;
    RectF navCard = new RectF(padX, topPad, padX + leftW, h - botPad);
    fillCard(c, navCard, 24f, 14f, 14f, 20f, frostedCard);

    if (hasNav) {
      float circleS = 50f;
      float cxBadge = navCard.left + 24f + circleS * 0.5f;
      float cyBadge = navCard.top + 24f + circleS * 0.5f;
      paint.setStyle(Paint.Style.FILL);
      paint.setColor(activePill);
      c.drawCircle(cxBadge, cyBadge, circleS * 0.5f, paint);
      drawManeuverIcon(c, cxBadge, cyBadge, circleS, activeInk);

      float tx = cxBadge + circleS * 0.5f + 12f;
      paint.setStyle(Paint.Style.FILL);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setTypeface(tfMed);
      paint.setTextSize(32f);
      paint.setColor(fgPrimary);
      c.drawText(distanceText, tx, cyBadge - 1f, paint);

      paint.setTypeface(tfReg);
      paint.setTextSize(16f);
      paint.setColor(fgMuted);
      c.drawText(ellipsize(roadText != null ? roadText : "Next turn", 20), tx, cyBadge + 20f, paint);
    } else {
      // Clean idle state: live clock + current road (or Ready)
      float tx = navCard.left + 24f;
      paint.setStyle(Paint.Style.FILL);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setTypeface(tfMed);
      paint.setTextSize(38f);
      paint.setColor(fgPrimary);
      c.drawText(clockFmt.format(new Date()), tx, navCard.top + 62f, paint);

      paint.setTypeface(tfReg);
      paint.setTextSize(16f);
      paint.setColor(fgMuted);
      String idleSub = (roadText != null && roadText.length() > 0) ? roadText : "Ready · No active route";
      c.drawText(ellipsize(idleSub, 24), tx, navCard.top + 90f, paint);
    }

    // Bottom strip flags computed before row vertical position
    long nowWall = System.currentTimeMillis();
    boolean showingVol = volLevel >= 0 && nowWall < volUntilMs;
    boolean showingFan = !showingVol && fanToastLevel >= 0 && nowWall < fanUntilMs;
    boolean showNavProg = hasNav && progress > 0f;

    // Bottom row inside nav card: real lane arrows (when available) + compact Speed/OP badge pair
    float bottomRowY = (showingVol || showingFan || showNavProg) ? (navCard.bottom - 38f) : (navCard.bottom - 32f);
    if (hasNav && lanes != null && lanes.length > 0
        && (navDistMeters < 0 || Lanes.shown(lanes, navDistMeters))) {
      int count = Math.min(6, lanes.length);
      float step = 26f;
      float startX = navCard.left + 24f;
      float sz = 20f;
      float[] line = new float[24];
      float[] head = new float[6];
      for (int i = 0; i < count; i++) {
        int lit = (lanesTake != null && i < lanesTake.length) ? lanesTake[i] : 0;
        drawLaneCell(c, startX + i * step, bottomRowY, sz, lanes[i], lit, fgPrimary,
            CieloClimateBar.blendColor(fgMuted, frostedCard, 0.45f), line, head);
      }
    }

    // Bigger, crisp MUTCD-style Speed Limit sign (no "MAN" badge; only show OP/LAT pill when Openpilot is active)
    boolean showOpBadge = (vehicleSub != null && vehicleSub.length() > 0 && !"MAN".equalsIgnoreCase(vehicleSub));
    float limW = 54f;
    float limH = 44f;
    float opPillW = showOpBadge ? 38f : 0f;
    float opGap = showOpBadge ? 6f : 0f;
    float rightEdge = navCard.right - 12f;
    float signCy = bottomRowY - 2f;

    if (showOpBadge) {
      RectF opRect = new RectF(rightEdge - opPillW, signCy - 14f, rightEdge, signCy + 14f);
      int opBg = opActive
          ? CieloClimateBar.blendColor(0xFF1E3A2A, 0xFFDCEFE2, tb)
          : softPill;
      int opFg = opActive
          ? CieloClimateBar.blendColor(0xFF81C995, 0xFF137333, tb)
          : fgMuted;
      fillPill(c, opRect, 8f, opBg);
      drawCenteredText(c, vehicleSub, opRect.centerX(), opRect.centerY(), 12.5f, opFg, tfBold);
    }

    float limRight = rightEdge - (showOpBadge ? (opPillW + opGap) : 0f);
    RectF limRect = new RectF(limRight - limW, signCy - limH * 0.5f, limRight, signCy + limH * 0.5f);
    fillPill(c, limRect, 8f, 0xFFF7F8FA);
    strokePaint.setStyle(Paint.Style.STROKE);
    strokePaint.setColor(0xFF202227);
    strokePaint.setStrokeWidth(1.6f);
    tmpRect.set(limRect.left + 2.2f, limRect.top + 2.2f, limRect.right - 2.2f, limRect.bottom - 2.2f);
    c.drawRoundRect(tmpRect, 6f, 6f, strokePaint);
    drawCenteredText(c, speedLimit != null ? speedLimit : "--", limRect.centerX(), limRect.top + limRect.height() * 0.43f, 19.5f, 0xFF14161A, tfBold);
    drawCenteredText(c, Feed.metric ? "KPH" : "MPH", limRect.centerX(), limRect.top + limRect.height() * 0.79f, 8.2f, 0xFF4A4E54, tfBold);

    // Bottom progress strip — Volume/Fan toast on knob change, or route progress during active nav only
    float barY = navCard.bottom - 14f;
    float barLeft = navCard.left + 24f;
    float barRight = navCard.right - 14f;
    if (showingVol || showingFan) {
      String vLbl = showingVol ? ("VOL " + volLevel) : (fanToastLevel == 0 ? "FAN OFF" : ("FAN " + fanToastLevel));
      float frac = showingVol
          ? Math.max(0f, Math.min(1f, volLevel / (float) volMax))
          : Math.max(0f, Math.min(1f, fanToastLevel / 7f));
      paint.setTypeface(tfBold);
      paint.setTextSize(10.5f);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setColor(activePill);
      c.drawText(vLbl, barLeft, barY + 4f, paint);
      float vlW = paint.measureText(vLbl) + 8f;
      tmpRect.set(barLeft + vlW, barY - 1f, barRight, barY + 3f);
      fillPill(c, tmpRect, 2f, trackBg);
      if (frac > 0.01f) {
        tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * frac;
        fillPill(c, tmpRect, 2f, activePill);
      }
    } else if (showNavProg) {
      tmpRect.set(barLeft, barY - 1f, barRight, barY + 3f);
      fillPill(c, tmpRect, 2f, trackBg);
      tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * progress;
      fillPill(c, tmpRect, 2f, activePill);
    }

    // 2. Right borderless warm-wash Card (mirror tach-hugging radii): Now Playing / ETA / Climate
    float rightX = navCard.right + gap;
    RectF rightCard = new RectF(rightX, topPad, w - padX, h - botPad);
    tmpPath.reset();
    tmpPath.addRoundRect(rightCard,
        new float[] {14f, 14f, 24f, 24f, 20f, 20f, 14f, 14f},
        Path.Direction.CW);
    Bitmap art = (mediaArtBmp != null && !mediaArtBmp.isRecycled()
        && mediaArtBmp.getWidth() > 0 && mediaArtBmp.getHeight() > 0) ? mediaArtBmp : null;
    Bitmap backdrop = (mediaTitle != null) ? getOrBuildBlurredBackdrop(art, lightMode) : null;
    if (backdrop != null) {
      c.save();
      c.clipPath(tmpPath);
      blurSrcRect.set(0, 0, backdrop.getWidth(), backdrop.getHeight());
      c.drawBitmap(backdrop, blurSrcRect, rightCard, blurPaint);
      paint.setStyle(Paint.Style.FILL);
      paint.setShader(new LinearGradient(rightCard.left, rightCard.top, rightCard.left, rightCard.bottom,
          lightMode ? 0x20FFFFFF : 0x28000000,
          lightMode ? 0x48FFFFFF : 0x62000000,
          Shader.TileMode.CLAMP));
      c.drawRect(rightCard, paint);
      paint.setShader(null);
      strokePaint.setColor(CieloClimateBar.blendColor(0x28FFFFFF, 0x20000000, tb));
      strokePaint.setStrokeWidth(1.2f);
      c.drawPath(tmpPath, strokePaint);
      c.restore();
    } else {
      paint.setStyle(Paint.Style.FILL);
      paint.setShader(new LinearGradient(rightCard.left, rightCard.top, rightCard.right, rightCard.bottom,
          washTop, washBot, Shader.TileMode.CLAMP));
      c.drawPath(tmpPath, paint);
      paint.setShader(null);
    }

    // Sleek tonal Climate pill nested cleanly at bottom of right card (dual-zone aware)
    float padL = 16f;
    float padR = 20f;
    float pillH = 32f;
    RectF climPill = new RectF(rightCard.left + padL, rightCard.bottom - 14f - pillH,
                               rightCard.right - padR, rightCard.bottom - 14f);

    if (mediaTitle != null) {
      boolean hasMediaProg = mediaProgress >= 0f;
      float mediaTop = rightCard.top + 16f;
      float mediaBot = hasMediaProg ? (climPill.top - 14f) : (climPill.top - 8f);
      float mediaH = Math.max(24f, mediaBot - mediaTop);
      float mediaCy = (mediaTop + mediaBot) * 0.5f;
      if (hasMediaProg) {
        tmpRect.set(rightCard.left + padL, climPill.top - 9f, rightCard.right - padR, climPill.top - 6f);
        fillPill(c, tmpRect, 1.5f, trackBg);
        if (mediaProgress > 0.01f) {
          tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * Math.min(1f, mediaProgress);
          fillPill(c, tmpRect, 1.5f, activePill);
        }
      }
      c.save();
      c.clipPath(tmpPath);
      float dx = mediaSlide * rightCard.width() * 0.45f;
      if (art != null) {
        float artS = Math.min(68f, mediaH * 0.84f);
        float artL = rightCard.left + padL + dx;
        float artT = mediaCy - artS * 0.5f;
        tmpRect.set(artL, artT, artL + artS, artT + artS);
        float artR = 11f;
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
        strokePaint.setStrokeWidth(1.2f);
        c.drawRoundRect(tmpRect, artR, artR, strokePaint);

        float textL = tmpRect.right + 10f;
        float textMaxW = Math.max(24f, (rightCard.right - padR + dx) - textL);
        float titleCy = (mediaArtist != null) ? (mediaCy - 10f) : mediaCy;
        drawLeftText(c, mediaTitle, textL, titleCy, textMaxW, 17f, fgPrimary, tfBold);
        if (mediaArtist != null) {
          drawLeftText(c, mediaArtist, textL, mediaCy + 11f, textMaxW, 13.5f, fgMuted, tfReg);
        }
      } else {
        float maxW = Math.max(24f, rightCard.width() - padL - padR);
        drawCenteredTextFit(c, mediaTitle, rightCard.centerX() - 2f + dx, mediaCy - (mediaArtist != null ? 10f : 0f),
            maxW, 17f, fgPrimary, tfBold);
        if (mediaArtist != null) {
          drawCenteredTextFit(c, mediaArtist, rightCard.centerX() - 2f + dx, mediaCy + 11f,
              maxW, 13.5f, fgMuted, tfReg);
        }
      }
      c.restore();
    } else if (hasNav) {
      // Mini Navigation Panel mirrored from Google Maps / Waze / comma nav (replaces "Civic HUD / Guiding")
      drawMiniNavPanel(c, rightCard, climPill, padL, padR, fgPrimary, fgMuted, activePill, trackBg, tb);
    } else if (etaText != null) {
      drawCenteredText(c, etaText, rightCard.centerX() - 2f, rightCard.top + cardH * 0.30f,
          34f, fgPrimary, tfMed);
      if (remText != null) {
        drawCenteredText(c, remText, rightCard.centerX() - 2f, rightCard.top + cardH * 0.50f,
            14.5f, fgMuted, tfReg);
      }
    } else {
      drawCenteredText(c, opActive ? "Openpilot" : "Civic HUD", rightCard.centerX() - 2f, rightCard.top + cardH * 0.32f,
          22f, fgPrimary, tfMed);
      drawCenteredText(c, "No media", rightCard.centerX() - 2f, rightCard.top + cardH * 0.50f,
          14.5f, fgMuted, tfReg);
    }

    boolean tempHot = System.currentTimeMillis() < tempPulseUntilMs;
    int pillBg = softPill;
    int pillFg = fgPrimary;
    int pillStroke = 0;
    if (climate.connected && climate.powerOn) {
      int eqF = CieloClimateBar.tempEqF(climate, climate.celsius ? climate.tempHalfC : climate.tempF, headerDriverTemp);
      int tCol = CieloClimateBar.tempColor(eqF, tb);
      float intensity = Math.min(1f, Math.abs((eqF - 72f) / 15f));
      if (intensity > 0.15f) {
        float mix = tempHot ? (0.85f * intensity) : (0.50f * intensity);
        pillBg = CieloClimateBar.blendColor(softPill, tCol, mix);
        pillFg = (mix >= 0.35f) ? 0xFFFFFFFF : fgPrimary;
        int sa = Math.round(255f * (tempHot ? 0.95f : (0.65f * intensity))) & 0xFF;
        pillStroke = (sa << 24) | (tCol & 0x00FFFFFF);
      } else if (tempHot) {
        pillBg = CieloClimateBar.blendColor(activePill, 0xFFFFFFFF, 0.20f);
        pillFg = activeInk;
        pillStroke = CieloClimateBar.blendColor(0x99FFFFFF, 0x66000000, tb);
      }
    } else if (tempHot) {
      pillBg = CieloClimateBar.blendColor(activePill, 0xFFFFFFFF, 0.20f);
      pillFg = activeInk;
      pillStroke = CieloClimateBar.blendColor(0x99FFFFFF, 0x66000000, tb);
    }
    fillPill(c, climPill, pillH * 0.5f, pillBg);
    if (pillStroke != 0) {
      strokePaint.setColor(pillStroke);
      strokePaint.setStrokeWidth(tempHot ? 1.8f : 1.2f);
      c.drawRoundRect(climPill, pillH * 0.5f, pillH * 0.5f, strokePaint);
    }
    drawCenteredText(c, formatClimatePill(), climPill.centerX(), climPill.centerY(),
        14.5f, pillFg, tfMed);
    c.restore();
  }

  private void fillCard(Canvas c, RectF rect, float tl, float tr, float br, float bl, int color) {
    tmpPath.reset();
    tmpPath.addRoundRect(rect, new float[] {tl, tl, tr, tr, br, br, bl, bl}, Path.Direction.CW);
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(color);
    c.drawPath(tmpPath, paint);
  }

  private String formatClimatePill() {
    if (!climate.connected) return "HVAC --";
    if (!climate.powerOn) return "HVAC Off";
    String drv = headerDriverTemp != null ? formatHeaderTemp(headerDriverTemp)
        : (climate.celsius
            ? (climate.tempHalfC <= 30 ? "LO" : (climate.tempHalfC >= 64 ? "HI"
                : ((climate.tempHalfC % 2 == 0) ? (climate.tempHalfC / 2 + "°") : (climate.tempHalfC / 2 + ".5°"))))
            : (climate.tempF <= 57 ? "LO" : (climate.tempF >= 87 ? "HI" : (climate.tempF + "°"))));
    if (!singleZone) {
      String pass = headerPassengerTemp != null ? formatHeaderTemp(headerPassengerTemp) : null;
      if (pass == null) {
        if (climate.celsius && climate.passTempHalfC >= 30 && climate.passTempHalfC <= 64) {
          pass = climate.passTempHalfC <= 30 ? "LO" : (climate.passTempHalfC >= 64 ? "HI"
              : ((climate.passTempHalfC % 2 == 0)
                  ? (climate.passTempHalfC / 2 + "°") : (climate.passTempHalfC / 2 + ".5°")));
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

  private void drawMiniNavPanel(Canvas c, RectF rightCard, RectF climPill, float padL, float padR,
      int fgPrimary, int fgMuted, int activePill, int trackBg, float tb) {
    float top = rightCard.top + 14f;
    float bot = climPill.top - 10f;
    float panelH = Math.max(40f, bot - top);
    float mapS = Math.min(88f, panelH);
    float mapL = rightCard.left + padL;
    float mapT = top + (panelH - mapS) * 0.5f;
    RectF mapBox = new RectF(mapL, mapT, mapL + mapS, mapT + mapS);

    int mapBg = CieloClimateBar.blendColor(0xFF141920, 0xFFDCE3EC, tb);
    int gridCol = CieloClimateBar.blendColor(0xFF232B36, 0xFFC5D0DE, tb);
    int roadBase = CieloClimateBar.blendColor(0xFF313B49, 0xFFB0BECB, tb);
    int routeCol = CieloClimateBar.blendColor(0xFF4CD6C0, 0xFF00796B, tb);
    int routeGlow = (0x44 << 24) | (routeCol & 0x00FFFFFF);

    fillPill(c, mapBox, 12f, mapBg);
    c.save();
    tmpPath.reset();
    tmpPath.addRoundRect(mapBox, 12f, 12f, Path.Direction.CW);
    c.clipPath(tmpPath);

    // Subtle map street grid
    strokePaint.setStyle(Paint.Style.STROKE);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    strokePaint.setColor(gridCol);
    strokePaint.setStrokeWidth(2.2f);
    c.drawLine(mapBox.left + mapS * 0.22f, mapBox.top, mapBox.left + mapS * 0.22f, mapBox.bottom, strokePaint);
    c.drawLine(mapBox.left + mapS * 0.78f, mapBox.top, mapBox.left + mapS * 0.78f, mapBox.bottom, strokePaint);
    c.drawLine(mapBox.left, mapBox.top + mapS * 0.36f, mapBox.right, mapBox.top + mapS * 0.36f, strokePaint);

    // Draw turn-matched mini road geometry (straight, left, right, slight, sharp, uturn, roundabout, fork/merge)
    float mcx = mapBox.centerX();
    float mcy = mapBox.top + mapS * 0.42f;
    String mod = navModifier != null ? navModifier.toLowerCase(Locale.US) : "";
    String typ = navType != null ? navType.toLowerCase(Locale.US) : "";

    tmpPath.reset();
    tmpPath.moveTo(mcx, mapBox.bottom + 4f);
    if (mod.contains("uturn")) {
      tmpPath.lineTo(mcx + mapS * 0.14f, mcy + mapS * 0.10f);
      tmpPath.quadTo(mcx, mcy - mapS * 0.22f, mcx - mapS * 0.18f, mcy + mapS * 0.08f);
      tmpPath.lineTo(mcx - mapS * 0.18f, mapBox.bottom - mapS * 0.18f);
    } else if (typ.contains("roundabout") || typ.contains("rotary")) {
      tmpPath.lineTo(mcx, mcy + mapS * 0.18f);
      strokePaint.setColor(roadBase);
      strokePaint.setStrokeWidth(9f);
      c.drawCircle(mcx, mcy, mapS * 0.19f, strokePaint);
      strokePaint.setColor(routeCol);
      strokePaint.setStrokeWidth(4.5f);
      c.drawCircle(mcx, mcy, mapS * 0.19f, strokePaint);
      if (mod.contains("left")) {
        tmpPath.moveTo(mcx - mapS * 0.19f, mcy);
        tmpPath.lineTo(mapBox.left - 4f, mcy);
      } else if (mod.contains("right")) {
        tmpPath.moveTo(mcx + mapS * 0.19f, mcy);
        tmpPath.lineTo(mapBox.right + 4f, mcy);
      } else {
        tmpPath.moveTo(mcx, mcy - mapS * 0.19f);
        tmpPath.lineTo(mcx, mapBox.top - 4f);
      }
    } else if (mod.contains("slight") && mod.contains("left")) {
      tmpPath.lineTo(mcx, mcy + mapS * 0.12f);
      tmpPath.lineTo(mapBox.left + mapS * 0.16f, mapBox.top - 4f);
    } else if (mod.contains("slight") && mod.contains("right")) {
      tmpPath.lineTo(mcx, mcy + mapS * 0.12f);
      tmpPath.lineTo(mapBox.right - mapS * 0.16f, mapBox.top - 4f);
    } else if (mod.contains("left")) {
      tmpPath.lineTo(mcx, mcy);
      tmpPath.lineTo(mapBox.left - 4f, mcy);
    } else if (mod.contains("right")) {
      tmpPath.lineTo(mcx, mcy);
      tmpPath.lineTo(mapBox.right + 4f, mcy);
    } else {
      tmpPath.lineTo(mcx, mapBox.top - 4f);
    }

    // Road casing + route glow + crisp route corridor
    strokePaint.setColor(roadBase);
    strokePaint.setStrokeWidth(11f);
    c.drawPath(tmpPath, strokePaint);
    strokePaint.setColor(routeGlow);
    strokePaint.setStrokeWidth(9f);
    c.drawPath(tmpPath, strokePaint);
    strokePaint.setColor(routeCol);
    strokePaint.setStrokeWidth(4.8f);
    c.drawPath(tmpPath, strokePaint);

    // Car chevron near bottom center of mini map
    float carY = mapBox.bottom - mapS * 0.22f;
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(0xFFFFFFFF);
    tmpPath.reset();
    tmpPath.moveTo(mcx, carY - 9f);
    tmpPath.lineTo(mcx + 7.5f, carY + 7f);
    tmpPath.lineTo(mcx, carY + 3.5f);
    tmpPath.lineTo(mcx - 7.5f, carY + 7f);
    tmpPath.close();
    c.drawPath(tmpPath, paint);
    strokePaint.setColor(0xFF1A73E8);
    strokePaint.setStrokeWidth(1.8f);
    c.drawPath(tmpPath, strokePaint);

    c.restore();
    strokePaint.setColor(CieloClimateBar.blendColor(0x30FFFFFF, 0x24000000, tb));
    strokePaint.setStrokeWidth(1.2f);
    c.drawRoundRect(mapBox, 12f, 12f, strokePaint);

    // Right info column: Maneuver badge + ETA or Road + Remaining or Approach bar
    float infoL = mapBox.right + 10f;
    float infoW = Math.max(32f, (rightCard.right - padR) - infoL);
    String actionLbl = formatManeuverBadge(navType, navModifier);
    drawLeftText(c, actionLbl, infoL, mapBox.top + 12f, infoW, 10.5f, activePill, tfBold);

    if (etaText != null) {
      drawLeftText(c, etaText, infoL, mapBox.centerY() - 2f, infoW, 25f, fgPrimary, tfMed);
      if (remText != null) {
        drawLeftText(c, remText, infoL, mapBox.bottom - 14f, infoW, 12f, fgMuted, tfReg);
      }
    } else {
      String mainLine = (roadText != null && roadText.length() > 0) ? roadText
          : ((navText != null && navText.length() > 0) ? navText : "On route");
      drawLeftText(c, mainLine, infoL, mapBox.centerY() - 2f, infoW, 16.5f, fgPrimary, tfBold);
      String subLine = (distanceText != null && distanceText.length() > 0)
          ? ("Next · " + distanceText)
          : "Google Maps";
      drawLeftText(c, subLine, infoL, mapBox.bottom - 14f, infoW, 12.5f, fgMuted, tfReg);
    }
  }

  private static String formatManeuverBadge(String type, String mod) {
    String m = mod == null ? "" : mod.toLowerCase(Locale.US);
    String t = type == null ? "" : type.toLowerCase(Locale.US);
    if (m.contains("uturn")) return "U-TURN";
    if (t.contains("roundabout") || t.contains("rotary")) return "ROUNDABOUT";
    if (t.contains("arrive")) return "ARRIVE";
    if (t.contains("off ramp") || t.contains("exit")) return m.contains("left") ? "EXIT LEFT" : "EXIT RIGHT";
    if (t.contains("on ramp")) return "ON RAMP";
    if (t.contains("merge")) return "MERGE";
    if (t.contains("fork")) return m.contains("left") ? "KEEP LEFT" : "KEEP RIGHT";
    if (m.contains("sharp") && m.contains("left")) return "SHARP LEFT";
    if (m.contains("sharp") && m.contains("right")) return "SHARP RIGHT";
    if (m.contains("slight") && m.contains("left")) return "KEEP LEFT";
    if (m.contains("slight") && m.contains("right")) return "KEEP RIGHT";
    if (m.contains("left")) return "TURN LEFT";
    if (m.contains("right")) return "TURN RIGHT";
    if (t.contains("continue") || t.contains("new name") || m.contains("straight")) return "CONTINUE";
    return "NAVIGATING";
  }

  private void drawManeuverIcon(Canvas c, float cx, float cy, float circleS, int color) {
    // 1. Live mirrored turn icon from Google Maps / Waze / CarPlay / Honda navi_layout
    if (navIconBmp != null && !navIconBmp.isRecycled() && navIconBmp.getWidth() > 0 && navIconBmp.getHeight() > 0) {
      int px = Math.max(26, Math.round(circleS * 0.62f));
      float half = px * 0.5f;
      tmpRect.set(cx - half, cy - half, cx + half, cy + half);
      int cornerA = (navIconBmp.getPixel(0, 0) >>> 24) & 0xFF;
      if (cornerA < 32) {
        iconPaint.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        c.drawBitmap(navIconBmp, null, tmpRect, iconPaint);
        iconPaint.setColorFilter(null);
      } else {
        iconPaint.setColorFilter(null);
        c.save();
        tmpPath.reset();
        tmpPath.addCircle(cx, cy, circleS * 0.44f, Path.Direction.CW);
        c.clipPath(tmpPath);
        c.drawBitmap(navIconBmp, null, tmpRect, iconPaint);
        c.restore();
      }
      return;
    }
    // 2. Bundled StarPilot / Mapbox turn arrow PNG
    if (navType != null) {
      int px = Math.max(24, Math.round(circleS * 0.56f));
      Bitmap arrow = NavArrow.get(navType, navModifier != null ? navModifier : "", px);
      if (arrow != null) {
        iconPaint.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        float half = px * 0.5f;
        tmpRect.set(cx - half, cy - half, cx + half, cy + half);
        c.drawBitmap(arrow, null, tmpRect, iconPaint);
        iconPaint.setColorFilter(null);
        return;
      }
    }
    // 3. Vector maneuver arrow fallback
    drawVectorManeuverArrow(c, cx, cy, circleS * 0.25f, navType, navModifier, color);
  }

  private void drawVectorManeuverArrow(Canvas c, float cx, float cy, float r, String type, String mod, int color) {
    String m = mod == null ? "" : mod.toLowerCase(Locale.US);
    String t = type == null ? "" : type.toLowerCase(Locale.US);
    strokePaint.setStyle(Paint.Style.STROKE);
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
    if (m.contains("right")) {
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
      return;
    }
    // Straight / continue / unknown maneuver default
    c.drawLine(cx, cy + r * 0.90f, cx, cy - r * 0.82f, strokePaint);
    tmpPath.reset();
    tmpPath.moveTo(cx - r * 0.48f, cy - r * 0.30f);
    tmpPath.lineTo(cx, cy - r * 0.90f);
    tmpPath.lineTo(cx + r * 0.48f, cy - r * 0.30f);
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
