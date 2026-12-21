package com.starpilot.aaroad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

// Android Auto Cielo (Material 3 Expressive) Cluster HUD for the 584x215 Civic instrument cluster.
// Renders floating rounded tonal pills (Turn-by-Turn Nav card + ETA pill + synced Climate pill)
// below the 24px speedometer band, adapting seamlessly between Cielo Dark and Cielo Light themes.
final class CieloClusterCard extends View {
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Typeface tfBold = Typeface.create("sans-serif", Typeface.BOLD);
  private final Typeface tfReg = Typeface.create("sans-serif", Typeface.NORMAL);
  private final RectF tmpRect = new RectF();
  private final Path tmpPath = new Path();

  private boolean lightMode = false;
  private String distanceText = "0.4 mi";
  private String roadText = "US-75 N · Central Expy";
  private String etaText = "12:38 PM";
  private String remText = "14 min · 9.2 mi";
  private float progress = 0.68f;
  private CieloClimateBar.State climate = new CieloClimateBar.State();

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
    if (this.lightMode != light) {
      this.lightMode = light;
      postInvalidate();
    }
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

    boolean light = lightMode;
    int cardBg = light ? 0xF2F4F7FD : 0xEC161B25;
    int cardStroke = light ? 0xFFD0D9E8 : 0xFF2D3648;
    int badgeBg = light ? 0xFF0B57D0 : 0xFF1D4E89;
    int badgeFg = 0xFFFFFFFF;
    int fgPrimary = light ? 0xFF121722 : 0xFFF2F5FB;
    int fgMuted = light ? 0xFF5A657A : 0xFF9AA6BC;
    int etaBg = light ? 0xFFD3E3FD : 0xFF1A3A5C;
    int etaFg = light ? 0xFF0842A0 : 0xFFA8C7FA;
    int trackBg = light ? 0xFFD8E0EE : 0xFF2B3345;
    int trackFg = light ? 0xFF0B57D0 : 0xFF8AB4F8;
    int warmBg = light ? 0xFFFFDAD4 : 0xFF5B251F;
    int warmFg = light ? 0xFFB3261E : 0xFFFFB4A9;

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

    // Expressive lane guidance pills (3 lanes, right lane highlighted)
    float laneY = badge.bottom + 14f;
    float laneH = 26f;
    float laneW = 28f;
    for (int i = 0; i < 3; i++) {
      float lx = navCard.left + 14f + i * (laneW + 8f);
      tmpRect.set(lx, laneY, lx + laneW, laneY + laneH);
      boolean active = (i == 2);
      drawPill(c, tmpRect, 10f, active ? etaBg : trackBg, 0, 0);
      drawMiniLaneArrow(c, tmpRect.centerX(), tmpRect.centerY(), 7f, active, active ? etaFg : fgMuted);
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
