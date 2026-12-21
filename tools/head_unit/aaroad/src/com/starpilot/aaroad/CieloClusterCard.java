package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

// Android Auto Cielo (Material 3 Expressive) Cluster HUD for the 584x215 Civic instrument cluster.
// Borrows Tarmac's asphalt-dark / pale-concrete look, smooth Dark/Light crossfade, album-art ambient
// accent tinting, and a read-only Vehicle Data status strip (live Civic speed / openpilot state).
// Clears the 24px speedometer band at the top.
final class CieloClusterCard extends View {
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Typeface tfBold = Typeface.create("sans-serif", Typeface.BOLD);
  private final Typeface tfReg = Typeface.create("sans-serif", Typeface.NORMAL);
  private final RectF tmpRect = new RectF();
  private final Path tmpPath = new Path();

  private boolean lightMode = false;
  private float themeBlend = 0f;
  private float themeStart = 0f;
  private long themeAnimStartMs = 0L;
  private static final long THEME_ANIM_MS = 260L;
  private int accentRgb = 0xFF4C8DF6;

  private String distanceText = "0.4 mi";
  private String roadText = "US-75 N · Central Expy";
  private String etaText = "12:38 PM";
  private String remText = "14 min · 9.2 mi";
  private float progress = 0.68f;
  private String vehicleText = "OP READY";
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

  void setLightMode(boolean light) {
    setLightMode(light, true);
  }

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

  void setVehicleStatus(String text, boolean engaged) {
    this.vehicleText = text;
    this.opActive = engaged;
    postInvalidate();
  }

  void setClimateState(CieloClimateBar.State s) {
    if (s != null) {
      this.climate = s;
      postInvalidate();
    }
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
    int cardBg = CieloClimateBar.blendColor(0xEC141821, 0xF5F5F7FC, tb);
    int baseStroke = CieloClimateBar.blendColor(0xFF2D3648, 0xFFD0D9E8, tb);
    int cardStroke = CieloClimateBar.blendColor(baseStroke, accentRgb, 0.25f);
    int badgeBg = CieloClimateBar.blendColor(CieloClimateBar.blendColor(0xFF1D4E89, accentRgb, 0.28f), 0xFF0B57D0, tb);
    int badgeFg = 0xFFFFFFFF;
    int fgPrimary = CieloClimateBar.blendColor(0xFFF2F5FB, 0xFF121722, tb);
    int fgMuted = CieloClimateBar.blendColor(0xFF9AA6BC, 0xFF5A657A, tb);
    int etaBg = CieloClimateBar.blendColor(0xFF1A3A5C, 0xFFD3E3FD, tb);
    int etaFg = CieloClimateBar.blendColor(CieloClimateBar.blendColor(0xFFA8C7FA, accentRgb, 0.30f), 0xFF0842A0, tb);
    int trackBg = CieloClimateBar.blendColor(0xFF2B3345, 0xFFD8E0EE, tb);
    int trackFg = CieloClimateBar.blendColor(CieloClimateBar.blendColor(0xFF8AB4F8, accentRgb, 0.35f), 0xFF0B57D0, tb);
    int warmBg = CieloClimateBar.blendColor(0xFF5B251F, 0xFFFFDAD4, tb);
    int warmFg = CieloClimateBar.blendColor(0xFFFFB4A9, 0xFFB3261E, tb);
    int opBg = CieloClimateBar.blendColor(0xFF15382B, 0xFFD4F4E4, tb);
    int opFg = CieloClimateBar.blendColor(0xFF69F0AE, 0xFF0F6B43, tb);

    float padX = 12f;
    float topPad = Math.max(26f, h * 0.14f); // clear Civic speedometer digits
    float botPad = 10f;
    float cardH = h - topPad - botPad;
    float radius = 24f;

    // Left primary Turn-by-Turn Expressive Card (67% width)
    float leftW = (w - padX * 2f - 10f) * 0.67f;
    RectF navCard = new RectF(padX, topPad, padX + leftW, h - botPad);
    drawPill(c, navCard, radius, cardBg, cardStroke, 1.5f);

    // Expressive rounded square maneuver badge
    float badgeS = Math.min(58f, cardH * 0.44f);
    RectF badge = new RectF(navCard.left + 14f, navCard.top + 14f,
        navCard.left + 14f + badgeS, navCard.top + 14f + badgeS);
    drawPill(c, badge, 16f, badgeBg, 0, 0);
    drawRightTurnArrow(c, badge.centerX(), badge.centerY(), badgeS * 0.30f, badgeFg);

    // Distance + Road text
    float tx = badge.right + 14f;
    paint.setStyle(Paint.Style.FILL);
    paint.setTextAlign(Paint.Align.LEFT);
    paint.setTypeface(tfBold);
    paint.setTextSize(Math.min(30f, cardH * 0.23f));
    paint.setColor(fgPrimary);
    c.drawText(distanceText, tx, badge.top + badgeS * 0.48f, paint);

    paint.setTypeface(tfReg);
    paint.setTextSize(Math.min(18f, cardH * 0.14f));
    paint.setColor(fgMuted);
    c.drawText(roadText, tx, badge.top + badgeS * 0.94f, paint);

    // Expressive lane guidance pills (3 lanes, right lane highlighted) + Civic/openpilot Vehicle pill
    float laneY = badge.bottom + 14f;
    float laneH = 26f;
    float laneW = 28f;
    float lastLaneR = navCard.left + 14f;
    for (int i = 0; i < 3; i++) {
      float lx = navCard.left + 14f + i * (laneW + 8f);
      tmpRect.set(lx, laneY, lx + laneW, laneY + laneH);
      boolean active = (i == 2);
      drawPill(c, tmpRect, 10f, active ? etaBg : trackBg, 0, 0);
      drawMiniLaneArrow(c, tmpRect.centerX(), tmpRect.centerY(), 7f, active, active ? etaFg : fgMuted);
      lastLaneR = tmpRect.right;
    }

    // Tarmac-inspired Vehicle Data pill (live Civic / openpilot state)
    if (vehicleText != null && !vehicleText.isEmpty()) {
      float vx = lastLaneR + 14f;
      float vr = navCard.right - 14f;
      if (vr - vx >= 90f) {
        tmpRect.set(vx, laneY, vr, laneY + laneH);
        drawPill(c, tmpRect, 13f, opActive ? opBg : trackBg, 0, 0);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(opActive ? opFg : fgMuted);
        c.drawCircle(vx + 13f, tmpRect.centerY(), 4f, paint);
        paint.setTypeface(tfBold);
        paint.setTextSize(11.5f);
        paint.setTextAlign(Paint.Align.LEFT);
        Paint.FontMetrics fm = paint.getFontMetrics();
        c.drawText(vehicleText, vx + 23f, tmpRect.centerY() - (fm.ascent + fm.descent) * 0.5f, paint);
      }
    }

    // Thin rounded route progress bar along bottom of nav card
    float barY = navCard.bottom - 16f;
    float barH = 6f;
    tmpRect.set(navCard.left + 14f, barY, navCard.right - 14f, barY + barH);
    drawPill(c, tmpRect, 3f, trackBg, 0, 0);
    tmpRect.right = tmpRect.left + (tmpRect.right - tmpRect.left) * progress;
    drawPill(c, tmpRect, 3f, trackFg, 0, 0);

    // Right stacked Cielo pills (33% width): Top = ETA pill, Bottom = Synced Climate pill
    float rightX = navCard.right + 10f;
    float rightW = w - padX - rightX;
    float pillGap = 10f;
    float topPillH = (cardH - pillGap) * 0.52f;
    RectF etaCard = new RectF(rightX, topPad, rightX + rightW, topPad + topPillH);
    drawPill(c, etaCard, 22f, etaBg, 0, 0);
    drawCenteredText(c, etaText, etaCard.centerX(), etaCard.top + topPillH * 0.38f, 22f, etaFg, tfBold);
    drawCenteredText(c, remText, etaCard.centerX(), etaCard.top + topPillH * 0.75f, 13f, fgMuted, tfReg);

    RectF climCard = new RectF(rightX, etaCard.bottom + pillGap, rightX + rightW, h - botPad);
    int cBg = cardBg;
    int cFg = fgPrimary;
    if (climate.powerOn && climate.tempF >= 74) { cBg = warmBg; cFg = warmFg; }
    drawPill(c, climCard, 22f, cBg, cardStroke, 1.2f);
    String tempStr = climate.powerOn ? (climate.tempF + "°") : "OFF";
    String subStr = climate.powerOn
        ? ((climate.ac ? "A/C" : "VENT") + (climate.auto ? " · AUTO" : " · F" + climate.fan))
        : "CLIMATE OFF";
    drawCenteredText(c, tempStr, climCard.centerX(), climCard.top + climCard.height() * 0.40f, 24f, cFg, tfBold);
    drawCenteredText(c, subStr, climCard.centerX(), climCard.top + climCard.height() * 0.77f, 12.5f, fgMuted, tfBold);
  }

  private void drawPill(Canvas c, RectF r, float radius, int fillColor, int strokeColor, float strokeW) {
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(fillColor);
    c.drawRoundRect(r, radius, radius, paint);
    if (strokeColor != 0 && strokeW > 0f) {
      strokePaint.setColor(strokeColor);
      strokePaint.setStrokeWidth(strokeW);
      c.drawRoundRect(r, radius, radius, strokePaint);
    }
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
    strokePaint.setStrokeWidth(4.5f);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    tmpPath.reset();
    tmpPath.moveTo(cx - r * 0.45f, cy + r * 0.9f);
    tmpPath.lineTo(cx - r * 0.45f, cy - r * 0.1f);
    tmpPath.quadTo(cx - r * 0.45f, cy - r * 0.55f, cx + r * 0.1f, cy - r * 0.55f);
    tmpPath.lineTo(cx + r * 0.85f, cy - r * 0.55f);
    c.drawPath(tmpPath, strokePaint);
    // Arrowhead
    tmpPath.reset();
    tmpPath.moveTo(cx + r * 0.4f, cy - r * 1.0f);
    tmpPath.lineTo(cx + r * 0.92f, cy - r * 0.55f);
    tmpPath.lineTo(cx + r * 0.4f, cy - r * 0.1f);
    c.drawPath(tmpPath, strokePaint);
  }

  private void drawMiniLaneArrow(Canvas c, float cx, float cy, float r, boolean rightTurn, int color) {
    strokePaint.setColor(color);
    strokePaint.setStrokeWidth(2.4f);
    strokePaint.setStrokeCap(Paint.Cap.ROUND);
    strokePaint.setStrokeJoin(Paint.Join.ROUND);
    tmpPath.reset();
    if (rightTurn) {
      tmpPath.moveTo(cx - r * 0.3f, cy + r * 0.75f);
      tmpPath.lineTo(cx - r * 0.3f, cy - r * 0.15f);
      tmpPath.lineTo(cx + r * 0.65f, cy - r * 0.15f);
      c.drawPath(tmpPath, strokePaint);
    } else {
      tmpPath.moveTo(cx, cy + r * 0.75f);
      tmpPath.lineTo(cx, cy - r * 0.75f);
      c.drawPath(tmpPath, strokePaint);
    }
  }
}
