package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

// Authentic Android Auto Cielo (18.x Material 3 Expressive) Cluster HUD for the 584x215 Civic cluster.
// Design goals:
//   - Borderless frosted floating surface (zero heavy outlines)
//   - Warm album-art / monet gradient wash across the right ETA card
//   - Airy Google Sans-style typography, crisp monochrome turn arrow, minimal lane arrows
//   - Clean rounded speed-limit / OP status pair mirroring real Cielo's "25 MPH | --" badge
// Clears the top 24px speedometer band.
final class CieloClusterCard extends View {
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Typeface tfBold = Typeface.create("sans-serif", Typeface.BOLD);
  private final Typeface tfMed = Typeface.create("sans-serif-medium", Typeface.NORMAL);
  private final Typeface tfReg = Typeface.create("sans-serif", Typeface.NORMAL);
  private final RectF tmpRect = new RectF();
  private final Path tmpPath = new Path();

  private boolean lightMode = false;
  private float themeBlend = 0f;
  private float themeStart = 0f;
  private long themeAnimStartMs = 0L;
  private static final long THEME_ANIM_MS = 260L;
  private int accentRgb = 0xFFFFD8B5;

  private String distanceText = "0.4 mi";
  private String roadText = "US-75 N · Central Expy";
  private String etaText = "12:38";
  private String remText = "14 min · 9.2 mi";
  private float progress = 0.68f;
  private String speedLimit = "65";
  private String vehicleSub = "OP";
  private boolean opActive = true;
  private CieloClimateBar.State climate = new CieloClimateBar.State();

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

  CieloClusterCard(Context ctx) {
    super(ctx);
    strokePaint.setStyle(Paint.Style.STROKE);
    climate.connected = true;
    climate.powerOn = true;
    climate.tempF = 71;
    climate.fan = 4;
    climate.ac = true;
    climate.auto = true;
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
    this.distanceText = dist;
    this.roadText = road;
    this.etaText = eta;
    this.remText = rem;
    this.progress = Math.max(0f, Math.min(1f, prog));
    postInvalidate();
  }

  @Override
  protected void onDraw(Canvas c) {
    int w = getWidth();
    int h = getHeight();
    if (w <= 0 || h <= 0) return;

    float tb = themeBlend;
    // Exact Android Auto 18.3.665024-release tokens (boardwalk / gm_ref_palette / cielo)
    int frostedCard = CieloClimateBar.blendColor(0xEE282A2D, 0xF7F8F9FA, tb); // boardwalk_gray_868 / grey50
    int washTop = CieloClimateBar.blendColor(CieloClimateBar.blendColor(0xFF2E3134, accentRgb, 0.22f),
                                             CieloClimateBar.blendColor(0xFFF1F3F4, accentRgb, 0.24f), tb);
    int washBot = CieloClimateBar.blendColor(0xFF202124, 0xFFE8EAED, tb);     // grey900 / grey200
    int fgPrimary = CieloClimateBar.blendColor(0xFFFAFAFA, 0xFF202124, tb);   // gearhead_sdk_tint_light / grey900
    int fgMuted = CieloClimateBar.blendColor(0xFFBDC1C6, 0xFF3C4043, tb);     // boardwalk_gray_400 / grey800
    int softPill = CieloClimateBar.blendColor(0xFF3C4043, 0xFFE8EAED, tb);    // grey800 / grey200
    int activePill = CieloClimateBar.blendColor(accentRgb, CieloClimateBar.blendColor(accentRgb, 0xFF202124, 0.08f), tb);
    int activeInk = 0xFF1E1712;
    int trackBg = CieloClimateBar.blendColor(0x27F0F1F4, 0x22202124, tb);     // dashboard_coolwalk_legacy_progress_surface

    float padX = 12f; // ~8dp * 1.5x (cielo_insets)
    float topPad = Math.max(30f, h * 0.14f); // clear Civic speedometer digits
    float botPad = 12f;
    float cardH = h - topPad - botPad;
    float r = 36f; // ~24dp * 1.5x (coolwalk_dashboard_card_radius / turncard)

    // 1. Left borderless frosted Turn-by-Turn Card (66% width)
    float gap = 14f;
    float leftW = (w - padX * 2f - gap) * 0.66f;
    RectF navCard = new RectF(padX, topPad, padX + leftW, h - botPad);
    fillPill(c, navCard, r, frostedCard);

    // Crisp floating circular arrow badge (soft tonal, no heavy box)
    float circleS = Math.min(68f, cardH * 0.34f);
    float cxBadge = navCard.left + 26f + circleS * 0.5f;
    float cyBadge = navCard.top + 26f + circleS * 0.5f;
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(activePill);
    c.drawCircle(cxBadge, cyBadge, circleS * 0.5f, paint);
    drawRightTurnArrow(c, cxBadge, cyBadge, circleS * 0.25f, activeInk);

    // Distance + Road text
    float tx = cxBadge + circleS * 0.5f + 20f;
    paint.setStyle(Paint.Style.FILL);
    paint.setTextAlign(Paint.Align.LEFT);
    paint.setTypeface(tfMed);
    paint.setTextSize(Math.min(40f, cardH * 0.19f));
    paint.setColor(fgPrimary);
    c.drawText(distanceText, tx, cyBadge - 2f, paint);

    paint.setTypeface(tfReg);
    paint.setTextSize(Math.min(22f, cardH * 0.105f));
    paint.setColor(fgMuted);
    c.drawText(roadText, tx, cyBadge + Math.min(28f, cardH * 0.13f), paint);

    // Bottom row inside nav card: clean monochrome lane arrows (left) + Cielo speed/OP badge pair (right)
    float bottomRowY = navCard.bottom - 52f;
    for (int i = 0; i < 3; i++) {
      float lx = navCard.left + 32f + i * 38f;
      boolean active = (i == 2);
      drawMiniLaneArrow(c, lx, bottomRowY, 10f, active, active ? fgPrimary : fgMuted);
    }

    // Authentic Cielo paired pill badge (matches real AA 18.x "25 MPH | --" rounded rectangle pair)
    float bpW = 108f;
    float bpH = 44f;
    RectF badgePair = new RectF(navCard.right - 26f - bpW, bottomRowY - bpH * 0.5f, navCard.right - 26f, bottomRowY + bpH * 0.5f);
    fillPill(c, badgePair, 14f, softPill);
    // Left half: Speed limit (white crisp box inside pill)
    RectF limRect = new RectF(badgePair.left + 4f, badgePair.top + 4f, badgePair.centerX() - 2f, badgePair.bottom - 4f);
    fillPill(c, limRect, 10f, 0xFFF7F8FA);
    drawCenteredText(c, speedLimit, limRect.centerX(), limRect.top + limRect.height() * 0.42f, 15f, 0xFF181A1F, tfBold);
    drawCenteredText(c, "MPH", limRect.centerX(), limRect.top + limRect.height() * 0.78f, 7.5f, 0xFF5F6368, tfBold);
    // Right half: OP engaged status (subtle mint/monochrome)
    int opFg = opActive ? CieloClimateBar.blendColor(0xFF81C995, 0xFF137333, tb) : fgMuted;
    drawCenteredText(c, vehicleSub, badgePair.centerX() + 26f, badgePair.centerY(), 14f, opFg, tfBold);

    // Whisper-thin rounded progress bar along very bottom
    float barY = navCard.bottom - 18f;
    tmpRect.set(navCard.left + 26f, barY, navCard.right - 26f, barY + 5f);
    fillPill(c, tmpRect, 2.5f, trackBg);
    tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * progress;
    fillPill(c, tmpRect, 2.5f, activePill);

    // 2. Right borderless warm album-wash ETA + Climate Card (34% width)
    float rightX = navCard.right + gap;
    RectF etaCard = new RectF(rightX, topPad, w - padX, h - botPad);
    paint.setStyle(Paint.Style.FILL);
    paint.setShader(new LinearGradient(etaCard.left, etaCard.top, etaCard.right, etaCard.bottom,
        washTop, washBot, Shader.TileMode.CLAMP));
    c.drawRoundRect(etaCard, r, r, paint);
    paint.setShader(null);

    drawCenteredText(c, etaText, etaCard.centerX(), etaCard.top + cardH * 0.30f, Math.min(44f, cardH * 0.21f), fgPrimary, tfMed);
    drawCenteredText(c, remText, etaCard.centerX(), etaCard.top + cardH * 0.49f, Math.min(18f, cardH * 0.088f), fgMuted, tfReg);

    // Synced Climate pill nested cleanly at bottom of ETA card (matches Cielo Play pill geometry)
    float pillW = etaCard.width() * 0.78f;
    float pillH = Math.min(54f, cardH * 0.23f);
    RectF climPill = new RectF(etaCard.centerX() - pillW * 0.5f, etaCard.bottom - 24f - pillH,
                               etaCard.centerX() + pillW * 0.5f, etaCard.bottom - 24f);
    fillPill(c, climPill, pillH * 0.5f, activePill);
    String cLabel = climate.powerOn ? (climate.tempF + "°  ·  " + (climate.ac ? "A/C" : "F" + climate.fan)) : "Off";
    drawCenteredText(c, cLabel, climPill.centerX(), climPill.centerY(), Math.min(20f, pillH * 0.40f), activeInk, tfMed);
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
