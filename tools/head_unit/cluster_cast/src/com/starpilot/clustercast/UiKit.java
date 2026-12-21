package com.starpilot.clustercast;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shared Android Auto Cielo (18.3) Material 3 Expressive design system
 * and custom Canvas cockpit previews for ClusterCast.
 */
final class UiKit {
  // AMOLED True-Black surfaces & neutrals
  static final int BG_CANVAS = 0xFF000000;
  static final int CARD_BG = 0xFF090B0E;
  static final int CARD_ELEV = 0xFF101318;
  static final int FIELD_BG = 0xFF13171D;
  static final int HAIRLINE = 0xFF20252D;
  static final int TEXT_MAIN = 0xFFF5F4F0;
  static final int TEXT_BODY = 0xFFD0D5DD;
  static final int TEXT_MUTED = 0xFFAEB4BE;

  static final Typeface TF_REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
  static final Typeface TF_MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
  static final Typeface TF_BOLD = Typeface.create("sans-serif", Typeface.BOLD);
  static final int STONE_TONAL = 0xFF191C21;
  static final int STONE_INK = 0xFFF2ECE2;
  static final int DANGER_TONAL = 0xFF2E1215;
  static final int DANGER_STROKE = 0xFF6E272D;
  static final int DANGER_INK = 0xFFFFA8A1;

  // Mode accents: Android Auto (Cielo Teal) vs StarPort (Cockpit Amber-Gold)
  static final int AA_FILL = 0xFF8CE0D0;
  static final int AA_ON_FILL = 0xFF071A17;
  static final int AA_TONAL = 0xFF0E2421;
  static final int AA_STROKE = 0xFF234D47;

  static final int SP_FILL = 0xFFF4BE72;
  static final int SP_ON_FILL = 0xFF241502;
  static final int SP_TONAL = 0xFF261C0D;
  static final int SP_STROKE = 0xFF543D1E;

  static int accentFill(boolean starPort) { return starPort ? SP_FILL : AA_FILL; }
  static int accentOnFill(boolean starPort) { return starPort ? SP_ON_FILL : AA_ON_FILL; }
  static int accentTonal(boolean starPort) { return starPort ? SP_TONAL : AA_TONAL; }
  static int accentStroke(boolean starPort) { return starPort ? SP_STROKE : AA_STROKE; }

  static int dp(Context c, int v) {
    return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
  }

  static GradientDrawable roundRect(int fill, float radiusPx) {
    GradientDrawable gd = new GradientDrawable();
    gd.setColor(fill);
    gd.setCornerRadius(radiusPx);
    return gd;
  }

  static GradientDrawable strokedRect(int fill, int stroke, int strokeWidthPx, float radiusPx) {
    GradientDrawable gd = new GradientDrawable();
    gd.setColor(fill);
    gd.setCornerRadius(radiusPx);
    if (strokeWidthPx > 0 && stroke != 0) gd.setStroke(strokeWidthPx, stroke);
    return gd;
  }

  static Drawable rippleRect(int fill, int stroke, int strokeWidthPx, float radiusPx, int rippleColor) {
    GradientDrawable content = strokedRect(fill, stroke, strokeWidthPx, radiusPx);
    GradientDrawable mask = roundRect(0xFFFFFFFF, radiusPx);
    return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
  }

  static LinearLayout makeCard(Context c, int radiusDp, int fill, int stroke) {
    LinearLayout card = new LinearLayout(c);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setPadding(dp(c, 16), dp(c, 15), dp(c, 16), dp(c, 16));
    card.setBackground(strokedRect(fill, stroke, dp(c, 1), dp(c, radiusDp)));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 0, 0, dp(c, 12));
    card.setLayoutParams(lp);
    return card;
  }

  static TextView makeText(Context c, String s, float sp, int color, boolean bold) {
    TextView tv = new TextView(c);
    tv.setText(s);
    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    tv.setTextColor(color);
    tv.setTypeface(bold ? TF_BOLD : TF_REGULAR);
    return tv;
  }

  static TextView makeMediumText(Context c, String s, float sp, int color) {
    TextView tv = new TextView(c);
    tv.setText(s);
    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    tv.setTextColor(color);
    tv.setTypeface(TF_MEDIUM);
    return tv;
  }

  static TextView makeBadge(Context c, String s, int bg, int stroke, int fg) {
    TextView tv = makeMediumText(c, s, 12f, fg);
    tv.setLetterSpacing(0.04f);
    tv.setGravity(Gravity.CENTER);
    tv.setPadding(dp(c, 12), dp(c, 6), dp(c, 12), dp(c, 6));
    tv.setBackground(strokedRect(bg, stroke, dp(c, 1), dp(c, 999)));
    return tv;
  }

  static TextView makeChip(Context c, String label) {
    TextView tv = makeMediumText(c, label, 13.5f, TEXT_MAIN);
    tv.setGravity(Gravity.CENTER);
    tv.setSingleLine(true);
    tv.setPadding(dp(c, 13), dp(c, 10), dp(c, 13), dp(c, 10));
    tv.setBackground(rippleRect(FIELD_BG, HAIRLINE, dp(c, 1), dp(c, 18), 0x33FFFFFF));
    return tv;
  }

  static void styleChip(Context c, TextView tv, boolean active, int fill, int stroke, int fg) {
    tv.setBackground(rippleRect(active ? fill : FIELD_BG, active ? stroke : HAIRLINE,
        dp(c, 1), dp(c, 18), active ? 0x33000000 : 0x33FFFFFF));
    tv.setTextColor(active ? fg : TEXT_MAIN);
  }

  static EditText makeField(Context c, String def, String hint) {
    EditText et = new EditText(c);
    et.setText(def);
    if (hint != null) et.setHint(hint);
    et.setSingleLine(true);
    et.setTypeface(TF_REGULAR);
    et.setTextColor(TEXT_MAIN);
    et.setHintTextColor(0xFF7B828D);
    et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
    et.setBackground(strokedRect(FIELD_BG, HAIRLINE, dp(c, 1), dp(c, 16)));
    et.setPadding(dp(c, 14), dp(c, 13), dp(c, 14), dp(c, 13));
    return et;
  }

  static Button makeButton(Context c, String label, int bg, int stroke, int fg, int radiusDp) {
    Button b = new Button(c);
    b.setText(label);
    b.setAllCaps(false);
    b.setTypeface(TF_MEDIUM);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
    b.setTextColor(fg);
    b.setStateListAnimator(null);
    b.setPadding(dp(c, 16), dp(c, 15), dp(c, 16), dp(c, 15));
    b.setBackground(rippleRect(bg, stroke, dp(c, 1), dp(c, radiusDp), 0x33FFFFFF));
    return b;
  }

  /**
   * Miniature Civic 576x192 gauge cluster bezel preview showing where Crop Y lands.
   */
  static final class ClusterStripView extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private int cropY = 50;
    private int accent = AA_FILL;
    private boolean live = false;

    ClusterStripView(Context c) { super(c); }

    void setState(int cropY, int accent, boolean live) {
      this.cropY = Math.max(0, Math.min(100, cropY));
      this.accent = accent;
      this.live = live;
      invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      float w = getWidth();
      float h = getHeight();
      float pad = dp(getContext(), 2);
      float rad = h * 0.42f;

      // Outer cluster bezel
      r.set(pad, pad, w - pad, h - pad);
      p.setStyle(Paint.Style.FILL);
      p.setColor(0xFF030405);
      canvas.drawRoundRect(r, rad, rad, p);

      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(dp(getContext(), 1));
      p.setColor(live ? accent : 0xFF252B33);
      canvas.drawRoundRect(r, rad, rad, p);

      // Subtle Civic arch ticks left/right
      float archW = h * 0.42f;
      p.setStrokeWidth(dp(getContext(), 2));
      p.setColor(0xFF1E232A);
      canvas.drawArc(pad + dp(getContext(), 10), pad + dp(getContext(), 8),
          pad + dp(getContext(), 10) + archW, h - pad - dp(getContext(), 8),
          115, 130, false, p);
      canvas.drawArc(w - pad - dp(getContext(), 10) - archW, pad + dp(getContext(), 8),
          w - pad - dp(getContext(), 10), h - pad - dp(getContext(), 8),
          295, 130, false, p);

      // Inner 576x192 active stream strip
      float sx1 = w * 0.14f;
      float sx2 = w * 0.86f;
      float sy1 = h * 0.18f;
      float sy2 = h * 0.82f;
      r.set(sx1, sy1, sx2, sy2);
      p.setStyle(Paint.Style.FILL);
      p.setColor(0xFF0D1014);
      canvas.drawRoundRect(r, dp(getContext(), 10), dp(getContext(), 10), p);

      // Crop Y movable band inside the strip
      float bandH = (sy2 - sy1) * 0.44f;
      float maxOffset = (sy2 - sy1) - bandH;
      float by = sy1 + maxOffset * (cropY / 100f);
      r.set(sx1 + dp(getContext(), 4), by, sx2 - dp(getContext(), 4), by + bandH);
      p.setColor((accent & 0x00FFFFFF) | 0x30000000);
      canvas.drawRoundRect(r, dp(getContext(), 7), dp(getContext(), 7), p);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(dp(getContext(), 1));
      p.setColor(accent);
      canvas.drawRoundRect(r, dp(getContext(), 7), dp(getContext(), 7), p);

      // Label text
      p.setStyle(Paint.Style.FILL);
      p.setColor(TEXT_MAIN);
      p.setTypeface(Typeface.DEFAULT_BOLD);
      p.setTextSize(dp(getContext(), 10));
      p.setTextAlign(Paint.Align.CENTER);
      canvas.drawText("576×192 · CROP " + cropY + "%", w * 0.5f, by + bandH * 0.5f + dp(getContext(), 3), p);
    }
  }

  /**
   * Miniature Civic 800x480 Cielo display wireframe showing how DPI flips
   * between Left Rail (<=120), Compact (121-145), and Bottom Dock (>145).
   */
  static final class CieloPreviewView extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path route = new Path();
    private int effDpi = 160;
    private int accent = AA_FILL;

    CieloPreviewView(Context c) { super(c); }

    void setDpi(int effDpi, int accent) {
      this.effDpi = effDpi;
      this.accent = accent;
      invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      float w = getWidth();
      float h = getHeight();
      float d = getResources().getDisplayMetrics().density;
      float pad = 1.5f * d;
      float rad = 14f * d;

      // Outer HU screen bezel
      r.set(pad, pad, w - pad, h - pad);
      p.setStyle(Paint.Style.FILL);
      p.setColor(0xFF040507);
      canvas.drawRoundRect(r, rad, rad, p);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(d);
      p.setColor(0xFF252B33);
      canvas.drawRoundRect(r, rad, rad, p);

      float ix = pad + 5f * d;
      float iy = pad + 5f * d;
      float iw = w - 2 * ix;
      float barH = 14f * d; // 42px OEM Cielo climate bar
      float aaH = h - 2 * iy - barH - 4f * d;

      boolean leftRail = effDpi <= 120;
      boolean compact = effDpi > 120 && effDpi <= 145;

      float contentX = ix;
      float contentY = iy;
      float contentW = iw;
      float contentH = aaH;

      p.setStyle(Paint.Style.FILL);
      if (leftRail) {
        float railW = 24f * d;
        // Left vertical rail
        r.set(ix, iy, ix + railW, iy + aaH);
        p.setColor(0xFF23272D);
        canvas.drawRoundRect(r, 7f * d, 7f * d, p);
        // App icon dots on rail
        float cx = ix + railW * 0.5f;
        for (int i = 0; i < 4; i++) {
          float cy = iy + 12f * d + i * ((aaH - 24f * d) / 3f);
          p.setColor(i == 0 ? accent : 0xFF565C66);
          canvas.drawCircle(cx, cy, i == 0 ? 4.5f * d : 3.5f * d, p);
        }
        contentX = ix + railW + 4f * d;
        contentW = iw - railW - 4f * d;
      } else {
        float dockH = compact ? 15f * d : 21f * d;
        contentH = aaH - dockH - 4f * d;
        // Bottom horizontal dock
        r.set(ix, iy + contentH + 4f * d, ix + iw, iy + aaH);
        p.setColor(0xFF23272D);
        canvas.drawRoundRect(r, 7f * d, 7f * d, p);
        for (int i = 0; i < 5; i++) {
          float cx = ix + 18f * d + i * ((iw - 36f * d) / 4f);
          float cy = iy + contentH + 4f * d + dockH * 0.5f;
          p.setColor(i == 1 ? accent : 0xFF565C66);
          canvas.drawCircle(cx, cy, (compact ? 3.2f : 4.2f) * d, p);
        }
      }

      // Split dashboard: Map (68%) + Now Playing (32%)
      float mapW = contentW * 0.67f;
      float gap = 4f * d;
      r.set(contentX, contentY, contentX + mapW, contentY + contentH);
      p.setColor(0xFF1A2226);
      canvas.drawRoundRect(r, 8f * d, 8f * d, p);

      // Route polyline on map
      route.reset();
      route.moveTo(contentX + mapW * 0.28f, contentY + contentH * 0.84f);
      route.lineTo(contentX + mapW * 0.52f, contentY + contentH * 0.48f);
      route.lineTo(contentX + mapW * 0.68f, contentY + contentH * 0.30f);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(2.6f * d);
      p.setStrokeCap(Paint.Cap.ROUND);
      p.setColor(accent);
      canvas.drawPath(route, p);

      // Turn chip
      p.setStyle(Paint.Style.FILL);
      float chipH = leftRail ? 14f * d : 12f * d;
      r.set(contentX + 5f * d, contentY + 5f * d, contentX + mapW * 0.56f, contentY + 5f * d + chipH);
      p.setColor(0xFF1E4F47);
      canvas.drawRoundRect(r, 5f * d, 5f * d, p);
      if (leftRail) {
        // Extra "Then" chip unlocked at 110 DPI
        r.set(contentX + 5f * d, contentY + 21f * d, contentX + mapW * 0.34f, contentY + 29f * d);
        p.setColor(0xFF163B35);
        canvas.drawRoundRect(r, 4f * d, 4f * d, p);
      }

      // Now Playing card
      float npX = contentX + mapW + gap;
      float npW = contentW - mapW - gap;
      r.set(npX, contentY, npX + npW, contentY + contentH);
      p.setColor(0xFF23272D);
      canvas.drawRoundRect(r, 8f * d, 8f * d, p);
      // Album art box
      float artS = Math.min(npW - 10f * d, contentH * 0.45f);
      r.set(npX + (npW - artS) * 0.5f, contentY + 6f * d, npX + (npW + artS) * 0.5f, contentY + 6f * d + artS);
      p.setColor(0xFF39424B);
      canvas.drawRoundRect(r, 5f * d, 5f * d, p);
      // Progress line
      float py = contentY + contentH - 10f * d;
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(2f * d);
      p.setColor(0xFF474E58);
      canvas.drawLine(npX + 8f * d, py, npX + npW - 8f * d, py, p);
      p.setColor(accent);
      canvas.drawLine(npX + 8f * d, py, npX + npW * 0.62f, py, p);

      // Reserved 42px OEM Cielo Climate Bar underneath
      p.setStyle(Paint.Style.FILL);
      float barY = iy + aaH + 4f * d;
      r.set(ix, barY, ix + iw, barY + barH);
      p.setColor(0xFF1B1C1E);
      canvas.drawRoundRect(r, 5f * d, 5f * d, p);
      // A/C pill + temp + fan ticks
      r.set(ix + 5f * d, barY + 3f * d, ix + 24f * d, barY + barH - 3f * d);
      p.setColor(AA_TONAL);
      canvas.drawRoundRect(r, 4f * d, 4f * d, p);
      r.set(ix + iw - 30f * d, barY + 3f * d, ix + iw - 5f * d, barY + barH - 3f * d);
      p.setColor(0xFF3A3731);
      canvas.drawRoundRect(r, 4f * d, 4f * d, p);
    }
  }

  private UiKit() {}
}
