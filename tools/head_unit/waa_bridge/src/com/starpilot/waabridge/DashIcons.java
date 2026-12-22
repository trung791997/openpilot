package com.starpilot.waabridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;

// Vector Canvas icons, API 17 tactile press drawables, and compact 10th-Gen Civic
// cluster strip preview for Civic Dash (zero emojis, consistent 2dp rounded strokes).
final class DashIcons {
  static final int EMBLEM = 0;
  static final int CIELO = 1;
  static final int MAP = 2;
  static final int CAST = 3;
  static final int STOCK = 4;
  static final int CLIMATE = 5;
  static final int PHONE = 6;
  static final int STARPORT = 7;
  static final int WIFI = 8;
  static final int BRIDGE = 9;
  static final int BT = 10;
  static final int ECU = 11;
  static final int STREAM = 12;

  static Drawable icon(Context ctx, int kind, int color, int sizeDp) {
    float d = ctx.getResources().getDisplayMetrics().density;
    int px = Math.max(1, Math.round(sizeDp * d));
    return new VectorDrawable17(kind, color, px);
  }

  static Drawable roundRect(int fill, int stroke, int strokePx, float radiusPx) {
    GradientDrawable gd = new GradientDrawable();
    gd.setShape(GradientDrawable.RECTANGLE);
    gd.setColor(fill);
    gd.setCornerRadius(radiusPx);
    if (strokePx > 0 && stroke != 0) gd.setStroke(strokePx, stroke);
    return gd;
  }

  static Drawable pressable(int fill, int pressedFill, int stroke, int pressedStroke,
      int strokePx, float radiusPx) {
    StateListDrawable sld = new StateListDrawable();
    sld.addState(new int[] {android.R.attr.state_pressed},
        roundRect(pressedFill, pressedStroke, strokePx, radiusPx));
    sld.addState(new int[] {android.R.attr.state_focused},
        roundRect(pressedFill, pressedStroke, strokePx, radiusPx));
    sld.addState(new int[] {}, roundRect(fill, stroke, strokePx, radiusPx));
    return sld;
  }

  static Drawable dot(int color, int sizePx) {
    GradientDrawable gd = new GradientDrawable();
    gd.setShape(GradientDrawable.OVAL);
    gd.setColor(color);
    gd.setSize(sizePx, sizePx);
    return gd;
  }

  private static final class VectorDrawable17 extends Drawable {
    private final int kind;
    private final int sizePx;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rf = new RectF();

    VectorDrawable17(int kind, int color, int sizePx) {
      this.kind = kind;
      this.sizePx = sizePx;
      stroke.setStyle(Paint.Style.STROKE);
      stroke.setStrokeCap(Paint.Cap.ROUND);
      stroke.setStrokeJoin(Paint.Join.ROUND);
      stroke.setColor(color);
      fill.setStyle(Paint.Style.FILL);
      fill.setColor(color);
    }

    @Override
    public int getIntrinsicWidth() {
      return sizePx;
    }

    @Override
    public int getIntrinsicHeight() {
      return sizePx;
    }

    @Override
    public void setAlpha(int alpha) {
      stroke.setAlpha(alpha);
      fill.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
      stroke.setColorFilter(cf);
      fill.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
      return PixelFormat.TRANSLUCENT;
    }

    @Override
    public void draw(Canvas c) {
      float w = getBounds().width();
      float h = getBounds().height();
      float s = Math.min(w, h);
      if (s <= 0f) return;
      float ox = getBounds().left + (w - s) * 0.5f;
      float oy = getBounds().top + (h - s) * 0.5f;
      float u = s / 24f;
      stroke.setStrokeWidth(Math.max(1.4f, 2.0f * u));

      c.save();
      c.translate(ox, oy);
      switch (kind) {
        case EMBLEM:
          // Civic Dash mini tach emblem: teal arc + redline + crimson needle
          rf.set(2.5f * u, 3.5f * u, 21.5f * u, 22.5f * u);
          stroke.setStrokeWidth(Math.max(2f, 2.7f * u));
          stroke.setColor(0xFF5EEAD4);
          c.drawArc(rf, 160f, 152f, false, stroke);
          stroke.setColor(0xFFEF4444);
          c.drawArc(rf, 316f, 64f, false, stroke);
          stroke.setStrokeWidth(Math.max(1.8f, 2.2f * u));
          c.drawLine(12f * u, 13.5f * u, 17.5f * u, 7.8f * u, stroke);
          fill.setColor(0xFFEF4444);
          c.drawCircle(12f * u, 13.5f * u, 2.1f * u, fill);
          fill.setColor(0xFF5EEAD4);
          rf.set(6f * u, 18.2f * u, 18f * u, 20.6f * u);
          c.drawRoundRect(rf, 1.2f * u, 1.2f * u, fill);
          break;
        case CIELO:
          // Split HUD capsule cards
          rf.set(2.5f * u, 5f * u, 13f * u, 19f * u);
          c.drawRoundRect(rf, 2.8f * u, 2.8f * u, stroke);
          rf.set(15.5f * u, 5f * u, 21.5f * u, 11.5f * u);
          c.drawRoundRect(rf, 2f * u, 2f * u, stroke);
          rf.set(15.5f * u, 13.5f * u, 21.5f * u, 19f * u);
          c.drawRoundRect(rf, 2f * u, 2f * u, stroke);
          // Mini nav arrow inside left card
          path.reset();
          path.moveTo(6.2f * u, 14.5f * u);
          path.lineTo(7.8f * u, 9.2f * u);
          path.lineTo(9.4f * u, 14.5f * u);
          c.drawPath(path, stroke);
          break;
        case MAP:
          // 3D perspective road lanes + navigation chevron
          c.drawLine(7.5f * u, 4f * u, 3f * u, 20f * u, stroke);
          c.drawLine(16.5f * u, 4f * u, 21f * u, 20f * u, stroke);
          c.drawLine(12f * u, 5.5f * u, 12f * u, 8.5f * u, stroke);
          path.reset();
          path.moveTo(9f * u, 16.5f * u);
          path.lineTo(12f * u, 11.5f * u);
          path.lineTo(15f * u, 16.5f * u);
          c.drawPath(path, stroke);
          break;
        case CAST:
          // Stream screen with broadcast arcs
          rf.set(2.5f * u, 4.5f * u, 21.5f * u, 17f * u);
          c.drawRoundRect(rf, 2.5f * u, 2.5f * u, stroke);
          c.drawLine(8.5f * u, 20f * u, 15.5f * u, 20f * u, stroke);
          rf.set(5.5f * u, 10f * u, 12.5f * u, 17f * u);
          c.drawArc(rf, 270f, 90f, false, stroke);
          c.drawCircle(6.5f * u, 13.5f * u, 1.1f * u, fill);
          break;
        case STOCK:
          // Classic factory speedometer dial
          rf.set(3f * u, 4f * u, 21f * u, 22f * u);
          c.drawArc(rf, 145f, 250f, false, stroke);
          c.drawLine(12f * u, 13f * u, 16.5f * u, 8.5f * u, stroke);
          c.drawCircle(12f * u, 13f * u, 1.6f * u, fill);
          break;
        case CLIMATE:
          // Fan blades / snowflake HVAC symbol
          c.drawCircle(12f * u, 12f * u, 2.1f * u, stroke);
          rf.set(9.8f * u, 3.2f * u, 14.2f * u, 9.6f * u);
          c.drawArc(rf, 180f, 180f, false, stroke);
          rf.set(14.4f * u, 9.8f * u, 20.8f * u, 14.2f * u);
          c.drawArc(rf, 270f, 180f, false, stroke);
          rf.set(9.8f * u, 14.4f * u, 14.2f * u, 20.8f * u);
          c.drawArc(rf, 0f, 180f, false, stroke);
          rf.set(3.2f * u, 9.8f * u, 9.6f * u, 14.2f * u);
          c.drawArc(rf, 90f, 180f, false, stroke);
          break;
        case PHONE:
          rf.set(6.5f * u, 2.5f * u, 17.5f * u, 21.5f * u);
          c.drawRoundRect(rf, 2.6f * u, 2.6f * u, stroke);
          c.drawLine(10.5f * u, 18.2f * u, 13.5f * u, 18.2f * u, stroke);
          break;
        case STARPORT:
          // Crisp 4-point spark / comma star emblem
          path.reset();
          path.moveTo(12f * u, 3f * u);
          path.lineTo(14.4f * u, 9.6f * u);
          path.lineTo(21f * u, 12f * u);
          path.lineTo(14.4f * u, 14.4f * u);
          path.lineTo(12f * u, 21f * u);
          path.lineTo(9.6f * u, 14.4f * u);
          path.lineTo(3f * u, 12f * u);
          path.lineTo(9.6f * u, 9.6f * u);
          path.close();
          c.drawPath(path, stroke);
          break;
        case WIFI:
          rf.set(2.5f * u, 5f * u, 21.5f * u, 24f * u);
          c.drawArc(rf, 222f, 96f, false, stroke);
          rf.set(6f * u, 9f * u, 18f * u, 21f * u);
          c.drawArc(rf, 222f, 96f, false, stroke);
          c.drawCircle(12f * u, 17.5f * u, 1.4f * u, fill);
          break;
        case BRIDGE:
          // Dual node link
          rf.set(3f * u, 8f * u, 12f * u, 16f * u);
          c.drawRoundRect(rf, 4f * u, 4f * u, stroke);
          rf.set(12f * u, 8f * u, 21f * u, 16f * u);
          c.drawRoundRect(rf, 4f * u, 4f * u, stroke);
          break;
        case BT:
          path.reset();
          path.moveTo(7f * u, 8f * u);
          path.lineTo(17f * u, 16.5f * u);
          path.lineTo(12f * u, 21f * u);
          path.lineTo(12f * u, 3f * u);
          path.lineTo(17f * u, 7.5f * u);
          path.lineTo(7f * u, 16f * u);
          c.drawPath(path, stroke);
          break;
        case ECU:
          // Chip / processor outline
          rf.set(6.5f * u, 6.5f * u, 17.5f * u, 17.5f * u);
          c.drawRoundRect(rf, 2f * u, 2f * u, stroke);
          c.drawLine(9.5f * u, 3f * u, 9.5f * u, 6.5f * u, stroke);
          c.drawLine(14.5f * u, 3f * u, 14.5f * u, 6.5f * u, stroke);
          c.drawLine(9.5f * u, 17.5f * u, 9.5f * u, 21f * u, stroke);
          c.drawLine(14.5f * u, 17.5f * u, 14.5f * u, 21f * u, stroke);
          c.drawLine(3f * u, 9.5f * u, 6.5f * u, 9.5f * u, stroke);
          c.drawLine(3f * u, 14.5f * u, 6.5f * u, 14.5f * u, stroke);
          c.drawLine(17.5f * u, 9.5f * u, 21f * u, 9.5f * u, stroke);
          c.drawLine(17.5f * u, 14.5f * u, 21f * u, 14.5f * u, stroke);
          break;
        case STREAM:
          // Play/frame monitor
          rf.set(2.5f * u, 5f * u, 21.5f * u, 19f * u);
          c.drawRoundRect(rf, 2.5f * u, 2.5f * u, stroke);
          path.reset();
          path.moveTo(10f * u, 9.2f * u);
          path.lineTo(15.2f * u, 12f * u);
          path.lineTo(10f * u, 14.8f * u);
          path.close();
          c.drawPath(path, fill);
          break;
        default:
          break;
      }
      c.restore();
    }
  }

  // Compact live preview of the 10th-Gen Civic instrument cluster bezel inside Civic Dash.
  static final class ClusterMiniPreview extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rf = new RectF();
    private final Path path = new Path();
    private String mode = "cielo";

    ClusterMiniPreview(Context ctx) {
      super(ctx);
    }

    void setMode(String mode) {
      this.mode = mode == null ? "cielo" : mode;
      invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
      float w = getWidth();
      float h = getHeight();
      if (w <= 0 || h <= 0) return;
      float d = getResources().getDisplayMetrics().density;
      float rad = 10f * d;

      // Dark cluster housing
      rf.set(0.5f * d, 0.5f * d, w - 0.5f * d, h - 0.5f * d);
      p.setStyle(Paint.Style.FILL);
      p.setColor(0xFF06090E);
      c.drawRoundRect(rf, rad, rad, p);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(d);
      p.setColor(0xFF222B3B);
      c.drawRoundRect(rf, rad, rad, p);

      // Left/right subtle tach arches with redline hint on right
      float archH = h - 8f * d;
      p.setStrokeWidth(2f * d);
      p.setColor(0xFF1F3842);
      rf.set(8f * d, 4f * d, 8f * d + archH * 0.9f, h - 4f * d);
      c.drawArc(rf, 125f, 110f, false, p);
      p.setColor(0xFF7A2630);
      rf.set(w - 8f * d - archH * 0.9f, 4f * d, w - 8f * d, h - 4f * d);
      c.drawArc(rf, 305f, 110f, false, p);

      // Center active preview strip (matches Civic 576x192 aspect visually)
      float sx1 = w * 0.14f;
      float sx2 = w * 0.86f;
      float sy1 = 5f * d;
      float sy2 = h - 5f * d;
      float sw = sx2 - sx1;
      float sh = sy2 - sy1;
      p.setStyle(Paint.Style.FILL);

      if ("cielo".equals(mode)) {
        // Left turn card + right media/climate card
        float lw = sw * 0.58f;
        rf.set(sx1, sy1, sx1 + lw, sy2);
        p.setColor(0xFF0E343A);
        c.drawRoundRect(rf, 5f * d, 5f * d, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(d);
        p.setColor(0xFF5EEAD4);
        c.drawRoundRect(rf, 5f * d, 5f * d, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF5EEAD4);
        rf.set(sx1 + 6f * d, sy1 + sh * 0.28f, sx1 + 16f * d, sy1 + sh * 0.72f);
        c.drawRoundRect(rf, 2f * d, 2f * d, p);
        p.setColor(0xFFF4F7FB);
        rf.set(sx1 + 22f * d, sy1 + sh * 0.30f, sx1 + lw * 0.78f, sy1 + sh * 0.48f);
        c.drawRoundRect(rf, 2f * d, 2f * d, p);
        p.setColor(0xFF94A3B8);
        rf.set(sx1 + 22f * d, sy1 + sh * 0.56f, sx1 + lw * 0.56f, sy1 + sh * 0.70f);
        c.drawRoundRect(rf, 2f * d, 2f * d, p);

        rf.set(sx1 + lw + 5f * d, sy1, sx2, sy2);
        p.setColor(0xFF171E2B);
        c.drawRoundRect(rf, 5f * d, 5f * d, p);
        p.setColor(0xFF38BDF8);
        rf.set(sx1 + lw + 10f * d, sy1 + 5f * d, sx1 + lw + 10f * d + (sh - 10f * d), sy2 - 5f * d);
        c.drawRoundRect(rf, 3f * d, 3f * d, p);
        p.setColor(0xFFFBBF24);
        rf.set(sx1 + lw + 16f * d + (sh - 10f * d), sy1 + sh * 0.55f, sx2 - 8f * d, sy1 + sh * 0.72f);
        c.drawRoundRect(rf, 2f * d, 2f * d, p);
      } else if ("map".equals(mode)) {
        rf.set(sx1, sy1, sx2, sy2);
        p.setColor(0xFF0E1824);
        c.drawRoundRect(rf, 5f * d, 5f * d, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.6f * d);
        p.setColor(0xFF334155);
        float mx = (sx1 + sx2) * 0.5f;
        c.drawLine(mx - 24f * d, sy2 - 2f * d, mx - 8f * d, sy1 + 3f * d, p);
        c.drawLine(mx + 24f * d, sy2 - 2f * d, mx + 8f * d, sy1 + 3f * d, p);
        p.setColor(0xFF5EEAD4);
        path.reset();
        path.moveTo(mx - 6f * d, sy2 - 5f * d);
        path.lineTo(mx, sy1 + 5f * d);
        path.lineTo(mx + 6f * d, sy2 - 5f * d);
        c.drawPath(path, p);
      } else if ("cast".equals(mode)) {
        rf.set(sx1, sy1, sx2, sy2);
        p.setColor(0xFF141827);
        c.drawRoundRect(rf, 5f * d, 5f * d, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(d);
        p.setColor(0xFF38BDF8);
        c.drawRoundRect(rf, 5f * d, 5f * d, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF38BDF8);
        float mx = (sx1 + sx2) * 0.5f;
        float my = (sy1 + sy2) * 0.5f;
        path.reset();
        path.moveTo(mx - 5f * d, my - 5f * d);
        path.lineTo(mx + 6f * d, my);
        path.lineTo(mx - 5f * d, my + 5f * d);
        path.close();
        c.drawPath(path, p);
        p.setColor(0xFFEF4444);
        c.drawCircle(sx1 + 10f * d, my, 3f * d, p);
      } else {
        rf.set(sx1, sy1, sx2, sy2);
        p.setColor(0xFF151921);
        c.drawRoundRect(rf, 5f * d, 5f * d, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f * d);
        p.setColor(0xFF64748B);
        float mx = (sx1 + sx2) * 0.5f;
        float r = Math.min(sh * 0.42f, 11f * d);
        c.drawCircle(mx, (sy1 + sy2) * 0.5f, r, p);
        c.drawLine(mx, (sy1 + sy2) * 0.5f, mx + r * 0.6f, (sy1 + sy2) * 0.5f - r * 0.5f, p);
      }
    }
  }

  private DashIcons() {}
}
