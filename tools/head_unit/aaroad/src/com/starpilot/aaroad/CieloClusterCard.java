package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;

// Authentic Android Auto Cielo (18.x Material 3 Expressive) 3rd Cluster Display for the 584x215 Civic cluster.
// Design goals:
//   - Borderless frosted floating surface (zero heavy outlines)
//   - Optional Inter font (/data/local/tmp/Inter-Medium.ttf / Inter-Bold.ttf) with clean sans-serif fallback
//   - Side-by-side Turn-by-Turn (left) + ETA / Now Playing with directional skip slide transitions (right)
//   - Transient steering-wheel Volume Bar morphing the bottom progress strip for 2.5 s on volume change
//   - Live @aaroad.climate pill + Speed Limit / OP status pair
// Clears the top 24px speedometer band.
final class CieloClusterCard extends View {
  private static final long THEME_ANIM_MS = 260L;
  private static final long MEDIA_SLIDE_MS = 240L;
  private static final long VOL_SHOW_MS = 2500L;

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Typeface tfBold;
  private final Typeface tfMed;
  private final Typeface tfReg;
  private final RectF tmpRect = new RectF();
  private final Path tmpPath = new Path();
  private final AudioManager audioMgr;

  private boolean lightMode = false;
  private float themeBlend = 0f;
  private float themeStart = 0f;
  private long themeAnimStartMs = 0L;
  private int accentRgb = 0xFF8CE0D0;

  private String distanceText = "0.4 mi";
  private String roadText = "US-75 N · Central Expy";
  private String etaText = "12:38";
  private String remText = "14 min · 9.2 mi";
  private float progress = 0.68f;
  private String speedLimit = "65";
  private String vehicleSub = "OP";
  private boolean opActive = true;
  private CieloClimateBar.State climate = new CieloClimateBar.State();

  // Now Playing right-card overlay with directional skip slide animation
  private String mediaTitle = null;
  private String mediaArtist = null;
  private float mediaSlide = 0f;       // -1..1 offset during track skip
  private int mediaSlideDir = 0;
  private long mediaSlideStartMs = 0L;

  // Transient volume bar state (morphs bottom progress strip for 2.5 s)
  private int volLevel = -1;
  private int volMax = 15;
  private long volUntilMs = 0L;
  private int lastObservedVol = -1;
  private boolean liveRunning = false;
  private long lastClimatePollMs = 0L;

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
      if (audioMgr != null) {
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
      if (now - lastClimatePollMs >= 1500L) {
        lastClimatePollMs = now;
        pollClimateAsync();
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
    climate.connected = true;
    climate.powerOn = true;
    climate.tempF = 71;
    climate.fan = 4;
    climate.ac = true;
    climate.auto = true;
  }

  private static Typeface loadFont(String path, Typeface fallback) {
    try {
      File f = new File(path);
      if (f.isFile() && f.canRead()) return Typeface.createFromFile(f);
    } catch (Throwable ignored) {}
    return fallback;
  }

  void startLive() {
    if (liveRunning) return;
    liveRunning = true;
    lastObservedVol = -1;
    ui.removeCallbacks(liveTick);
    ui.post(liveTick);
  }

  void stopLive() {
    liveRunning = false;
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

  // Updates Now Playing card on the right; dir = +1 slides in from right (next), -1 from left (prev).
  void setMedia(String title, String artist, int dir) {
    this.mediaTitle = (title != null && title.trim().length() > 0) ? title.trim() : null;
    this.mediaArtist = (artist != null && artist.trim().length() > 0) ? artist.trim() : null;
    if (dir != 0 && this.mediaTitle != null) {
      mediaSlideDir = dir > 0 ? 1 : -1;
      mediaSlide = mediaSlideDir;
      mediaSlideStartMs = System.currentTimeMillis();
      ui.removeCallbacks(slideTick);
      ui.post(slideTick);
    } else {
      mediaSlide = 0f;
      postInvalidate();
    }
  }

  void showVolume(int level, int max) {
    this.volLevel = Math.max(0, level);
    this.volMax = Math.max(1, max);
    this.volUntilMs = System.currentTimeMillis() + VOL_SHOW_MS;
    ui.removeCallbacks(volHideTick);
    ui.postDelayed(volHideTick, VOL_SHOW_MS + 40L);
    postInvalidate();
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
            int ac = parseKv(resp, "ac", 0);
            int auto = parseKv(resp, "auto", 0);
            int step = parseKv(resp, "step", 0);
            ns.connected = (conn != 0);
            ns.powerOn = (fan > 0 || temp > 0 || ac > 0 || auto > 0);
            ns.celsius = (step == 1);
            if (ns.celsius) {
              if (temp >= 30 && temp <= 64) ns.tempHalfC = temp;
            } else {
              if (temp > 2) ns.tempF = temp + 26;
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

    // 1. Left borderless frosted Turn-by-Turn Card (64% width)
    float gap = 12f;
    float leftW = (w - padX * 2f - gap) * 0.64f;
    RectF navCard = new RectF(padX, topPad, padX + leftW, h - botPad);
    fillPill(c, navCard, r, frostedCard);

    float circleS = Math.min(62f, cardH * 0.34f);
    float cxBadge = navCard.left + 22f + circleS * 0.5f;
    float cyBadge = navCard.top + 22f + circleS * 0.5f;
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(activePill);
    c.drawCircle(cxBadge, cyBadge, circleS * 0.5f, paint);
    drawRightTurnArrow(c, cxBadge, cyBadge, circleS * 0.25f, activeInk);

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
    c.drawText(ellipsize(roadText, 24), tx, cyBadge + Math.min(24f, cardH * 0.13f), paint);

    // Bottom row inside nav card: lane arrows (left) + Cielo speed/OP badge pair (right)
    float bottomRowY = navCard.bottom - 46f;
    for (int i = 0; i < 3; i++) {
      float lx = navCard.left + 28f + i * 34f;
      boolean active = (i == 2);
      drawMiniLaneArrow(c, lx, bottomRowY, 9f, active, active ? fgPrimary : fgMuted);
    }

    float bpW = 104f;
    float bpH = 40f;
    RectF badgePair = new RectF(navCard.right - 22f - bpW, bottomRowY - bpH * 0.5f, navCard.right - 22f, bottomRowY + bpH * 0.5f);
    fillPill(c, badgePair, 12f, softPill);
    RectF limRect = new RectF(badgePair.left + 4f, badgePair.top + 4f, badgePair.centerX() - 2f, badgePair.bottom - 4f);
    fillPill(c, limRect, 9f, 0xFFF7F8FA);
    drawCenteredText(c, speedLimit, limRect.centerX(), limRect.top + limRect.height() * 0.42f, 14f, 0xFF181A1F, tfBold);
    drawCenteredText(c, "MPH", limRect.centerX(), limRect.top + limRect.height() * 0.78f, 7f, 0xFF5F6368, tfBold);
    int opFg = opActive ? CieloClimateBar.blendColor(0xFF81C995, 0xFF137333, tb) : fgMuted;
    drawCenteredText(c, vehicleSub, badgePair.centerX() + 25f, badgePair.centerY(), 13.5f, opFg, tfBold);

    // Bottom progress strip — temporarily morphs into a live Volume Bar on steering-wheel volume changes
    boolean showingVol = volLevel >= 0 && System.currentTimeMillis() < volUntilMs;
    float barY = navCard.bottom - 16f;
    float barLeft = navCard.left + 22f;
    float barRight = navCard.right - 22f;
    if (showingVol) {
      String vLbl = "VOL " + volLevel;
      paint.setTypeface(tfBold);
      paint.setTextSize(11f);
      paint.setTextAlign(Paint.Align.LEFT);
      paint.setColor(activePill);
      c.drawText(vLbl, barLeft, barY + 6f, paint);
      float vlW = paint.measureText(vLbl) + 10f;
      tmpRect.set(barLeft + vlW, barY, barRight, barY + 6f);
      fillPill(c, tmpRect, 3f, trackBg);
      float frac = Math.max(0f, Math.min(1f, volLevel / (float) volMax));
      tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * frac;
      fillPill(c, tmpRect, 3f, activePill);
    } else {
      tmpRect.set(barLeft, barY, barRight, barY + 5f);
      fillPill(c, tmpRect, 2.5f, trackBg);
      tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * progress;
      fillPill(c, tmpRect, 2.5f, activePill);
    }

    // 2. Right borderless warm-wash Card (36% width): Now Playing (when set) or ETA + Climate
    float rightX = navCard.right + gap;
    RectF rightCard = new RectF(rightX, topPad, w - padX, h - botPad);
    paint.setStyle(Paint.Style.FILL);
    paint.setShader(new LinearGradient(rightCard.left, rightCard.top, rightCard.right, rightCard.bottom,
        washTop, washBot, Shader.TileMode.CLAMP));
    c.drawRoundRect(rightCard, r, r, paint);
    paint.setShader(null);

    if (mediaTitle != null) {
      c.save();
      c.clipRect(rightCard);
      float dx = mediaSlide * rightCard.width() * 0.45f;
      drawCenteredText(c, ellipsize(mediaTitle, 15), rightCard.centerX() + dx, rightCard.top + cardH * 0.28f,
          Math.min(24f, cardH * 0.14f), fgPrimary, tfBold);
      if (mediaArtist != null) {
        drawCenteredText(c, ellipsize(mediaArtist, 18), rightCard.centerX() + dx, rightCard.top + cardH * 0.46f,
            Math.min(16f, cardH * 0.095f), fgMuted, tfReg);
      }
      c.restore();
    } else {
      drawCenteredText(c, etaText, rightCard.centerX(), rightCard.top + cardH * 0.28f,
          Math.min(40f, cardH * 0.21f), fgPrimary, tfMed);
      drawCenteredText(c, remText, rightCard.centerX(), rightCard.top + cardH * 0.47f,
          Math.min(16f, cardH * 0.088f), fgMuted, tfReg);
    }

    // Synced Climate pill nested cleanly at bottom of right card
    float pillW = rightCard.width() * 0.80f;
    float pillH = Math.min(46f, cardH * 0.24f);
    RectF climPill = new RectF(rightCard.centerX() - pillW * 0.5f, rightCard.bottom - 18f - pillH,
                               rightCard.centerX() + pillW * 0.5f, rightCard.bottom - 18f);
    fillPill(c, climPill, pillH * 0.5f, activePill);
    String tStr = !climate.connected ? "--"
        : (!climate.powerOn ? "Off"
            : (climate.celsius
                ? ((climate.tempHalfC % 2 == 0) ? (climate.tempHalfC / 2 + "°") : (climate.tempHalfC / 2 + ".5°"))
                : (climate.tempF <= 57 ? "LO" : (climate.tempF >= 87 ? "HI" : (climate.tempF + "°")))));
    String cLabel = (climate.connected && climate.powerOn)
        ? (tStr + "  ·  " + (climate.ac ? "A/C" : "F" + climate.fan)) : tStr;
    drawCenteredText(c, cLabel, climPill.centerX(), climPill.centerY(), Math.min(18f, pillH * 0.42f), activeInk, tfMed);
  }

  private static String ellipsize(String s, int max) {
    if (s == null || s.length() <= max) return s == null ? "" : s;
    return s.substring(0, Math.max(1, max - 1)) + "…";
  }

  private void fillPill(Canvas c, RectF r, float radius, int fillColor) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(fillColor);
    c.drawRoundRect(r, radius, radius, paint);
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

  private void drawRightTurnArrow(Canvas c, float cx, float cy, float r, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(5f);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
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

  private void drawMiniLaneArrow(Canvas c, float cx, float cy, float r, boolean rightTurn, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(3f);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    tmpPath.reset();
    if (rightTurn) {
      tmpPath.moveTo(cx - r * 0.35f, cy + r * 0.8f);
      tmpPath.lineTo(cx - r * 0.35f, cy - r * 0.15f);
      tmpPath.lineTo(cx + r * 0.65f, cy - r * 0.15f);
      c.drawPath(tmpPath, strokePaint);
    } else {
      tmpPath.moveTo(cx, cy + r * 0.8f);
      tmpPath.lineTo(cx, cy - r * 0.8f);
      c.drawPath(tmpPath, strokePaint);
    }
  }
}
