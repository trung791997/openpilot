package com.starpilot.clustercast;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Shared Civic Cockpit OLED / Cielo Precision design system, vector Canvas icons
 * (zero emojis), safe-area inset helper, and live cockpit previews for ClusterCast.
 */
final class UiKit {
  // AMOLED True-Black surfaces & WCAG AAA/AA neutrals
  static final int BG_CANVAS = 0xFF000000;
  static final int CARD_BG = 0xFF0C1017;
  static final int CARD_ELEV = 0xFF131924;
  static final int FIELD_BG = 0xFF131924;
  static final int HAIRLINE = 0xFF222B3B;
  static final int HAIRLINE_HI = 0xFF334155;
  static final int TEXT_MAIN = 0xFFF4F7FB;
  static final int TEXT_BODY = 0xFFCBD5E1;
  static final int TEXT_MUTED = 0xFF94A3B8;

  static final Typeface TF_REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
  static final Typeface TF_MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
  static final Typeface TF_BOLD = Typeface.create("sans-serif", Typeface.BOLD);

  static final int STONE_TONAL = 0xFF171E2B;
  static final int STONE_INK = 0xFFF4F7FB;

  static final int PASS_BG = 0xFF0D2B20;
  static final int PASS_STROKE = 0xFF1D5E45;
  static final int PASS_INK = 0xFF34D399;

  static final int DANGER_RED = 0xFFEF4444;
  static final int DANGER_TONAL = 0xFF2F131A;
  static final int DANGER_STROKE = 0xFF6E2738;
  static final int DANGER_INK = 0xFFFB7185;

  // Mode accents: Android Auto (Cielo Teal) vs StarPort (Cockpit Amber)
  static final int AA_FILL = 0xFF5EEAD4;
  static final int AA_ON_FILL = 0xFF041B1E;
  static final int AA_TONAL = 0xFF0B292D;
  static final int AA_STROKE = 0xFF1E5A63;

  static final int SP_FILL = 0xFFFBBF24;
  static final int SP_ON_FILL = 0xFF1F1302;
  static final int SP_TONAL = 0xFF2B1F0A;
  static final int SP_STROKE = 0xFF614515;

  // Vector icon kinds (consistent 2dp rounded stroke)
  static final int ICON_EMBLEM = 0;
  static final int ICON_CAST = 1;
  static final int ICON_DPI = 2;
  static final int ICON_SOURCE = 3;
  static final int ICON_CIELO = 4;
  static final int ICON_MAP = 5;
  static final int ICON_SCREEN = 6;
  static final int ICON_STOCK = 7;
  static final int ICON_SHIZUKU = 8;
  static final int ICON_LINK = 9;
  static final int ICON_PHONE = 10;
  static final int ICON_STARPORT = 11;
  static final int ICON_HEALTH = 12;
  static final int ICON_GUIDE = 13;
  static final int ICON_STOP = 15;
  static final int ICON_CHECK = 16;
  static final int ICON_CHEVRON_DOWN = 17;
  static final int ICON_CHEVRON_UP = 18;
  static final int ICON_CLOSE = 19;
  static final int ICON_SLIDERS = 20;
  static final int ICON_WIFI = 21;
  static final int ICON_BT = 22;
  static final int ICON_ECU = 23;
  static final int ICON_STAR_OUTLINE = 24;
  static final int ICON_STAR_FILLED = 25;

  static int accentFill(boolean starPort) { return starPort ? SP_FILL : AA_FILL; }
  static int accentOnFill(boolean starPort) { return starPort ? SP_ON_FILL : AA_ON_FILL; }
  static int accentTonal(boolean starPort) { return starPort ? SP_TONAL : AA_TONAL; }
  static int accentStroke(boolean starPort) { return starPort ? SP_STROKE : AA_STROKE; }

  static int dp(Context c, int v) {
    return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
  }

  static void applySafeAreaInsets(final View target, final int baseHDp, final int baseTopDp, final int baseBottomDp) {
    final Context c = target.getContext();
    final int baseH = dp(c, baseHDp);
    final int baseTop = dp(c, baseTopDp);
    final int baseBot = dp(c, baseBottomDp);
    target.setPadding(baseH, baseTop, baseH, baseBot);
    target.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
      @Override
      public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
        int left = insets.getSystemWindowInsetLeft();
        int top = insets.getSystemWindowInsetTop();
        int right = insets.getSystemWindowInsetRight();
        int bottom = insets.getSystemWindowInsetBottom();
        if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
          left = Math.max(left, insets.getDisplayCutout().getSafeInsetLeft());
          top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
          right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
          bottom = Math.max(bottom, insets.getDisplayCutout().getSafeInsetBottom());
        }
        v.setPadding(baseH + left, baseTop + top, baseH + right, baseBot + bottom);
        return insets;
      }
    });
    target.requestApplyInsets();
  }

  static Drawable icon(Context c, int kind, int color, int sizeDp) {
    return new IconDrawable(kind, color, dp(c, sizeDp));
  }

  static Drawable dot(Context c, int color, int sizeDp) {
    GradientDrawable gd = new GradientDrawable();
    gd.setShape(GradientDrawable.OVAL);
    gd.setColor(color);
    int px = dp(c, sizeDp);
    gd.setSize(px, px);
    return gd;
  }

  static void setLeadingIcon(TextView tv, int kind, int color, int sizeDp, int padDp) {
    Context c = tv.getContext();
    Drawable d = icon(c, kind, color, sizeDp);
    int px = dp(c, sizeDp);
    d.setBounds(0, 0, px, px);
    tv.setCompoundDrawables(d, null, null, null);
    tv.setCompoundDrawablePadding(dp(c, padDp));
  }

  // Centers a vector icon inline right beside the button label (never pinned flush-left on wide CTAs).
  static void setCenteredIconLabel(TextView tv, int kind, int color, int sizeDp, String label) {
    Context c = tv.getContext();
    final Drawable d = icon(c, kind, color, sizeDp);
    final int px = dp(c, sizeDp);
    d.setBounds(0, 0, px, px);
    android.text.SpannableStringBuilder ssb = new android.text.SpannableStringBuilder("\uFFFC  " + label);
    android.text.style.ReplacementSpan span = new android.text.style.ReplacementSpan() {
      @Override
      public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
        return px;
      }
      @Override
      public void draw(Canvas canvas, CharSequence text, int start, int end,
          float x, int top, int y, int bottom, Paint paint) {
        Paint.FontMetricsInt pfm = paint.getFontMetricsInt();
        int transY = y + (pfm.descent + pfm.ascent - px) / 2;
        canvas.save();
        canvas.translate(x, transY);
        d.draw(canvas);
        canvas.restore();
      }
    };
    ssb.setSpan(span, 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    tv.setCompoundDrawables(null, null, null, null);
    tv.setText(ssb);
  }

  static void setTrailingIcon(TextView tv, int kind, int color, int sizeDp, int padDp) {
    Context c = tv.getContext();
    Drawable d = icon(c, kind, color, sizeDp);
    int px = dp(c, sizeDp);
    d.setBounds(0, 0, px, px);
    tv.setCompoundDrawables(null, null, d, null);
    tv.setCompoundDrawablePadding(dp(c, padDp));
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
    TextView tv = makeMediumText(c, s, 11.5f, fg);
    tv.setLetterSpacing(0.04f);
    tv.setGravity(Gravity.CENTER);
    tv.setPadding(dp(c, 11), dp(c, 6), dp(c, 11), dp(c, 6));
    tv.setBackground(strokedRect(bg, stroke, dp(c, 1), dp(c, 999)));
    return tv;
  }

  static TextView makeStatusPill(Context c, String s, int bg, int stroke, int fg, int dotColor) {
    TextView tv = makeBadge(c, s, bg, stroke, fg);
    styleStatusPill(tv, s, bg, stroke, fg, dotColor);
    return tv;
  }

  static void styleStatusPill(TextView tv, String s, int bg, int stroke, int fg, int dotColor) {
    Context c = tv.getContext();
    tv.setText(s);
    tv.setTextColor(fg);
    tv.setBackground(strokedRect(bg, stroke, dp(c, 1), dp(c, 999)));
    Drawable d = dot(c, dotColor, 6);
    int px = dp(c, 6);
    d.setBounds(0, 0, px, px);
    tv.setCompoundDrawables(d, null, null, null);
    tv.setCompoundDrawablePadding(dp(c, 6));
  }

  static TextView makeChip(Context c, String label) {
    TextView tv = makeMediumText(c, label, 13.5f, TEXT_MAIN);
    tv.setGravity(Gravity.CENTER);
    tv.setSingleLine(true);
    tv.setMinHeight(dp(c, 44));
    tv.setPadding(dp(c, 13), dp(c, 10), dp(c, 13), dp(c, 10));
    tv.setBackground(rippleRect(FIELD_BG, HAIRLINE, dp(c, 1), dp(c, 16), 0x33FFFFFF));
    return tv;
  }

  static void styleChip(Context c, TextView tv, boolean active, int fill, int stroke, int fg) {
    tv.setBackground(rippleRect(active ? fill : FIELD_BG, active ? stroke : HAIRLINE,
        dp(c, 1), dp(c, 16), active ? 0x33000000 : 0x33FFFFFF));
    tv.setTextColor(active ? fg : TEXT_MAIN);
  }

  static EditText makeField(Context c, String def, String hint) {
    EditText et = new EditText(c);
    et.setText(def);
    if (hint != null) et.setHint(hint);
    et.setSingleLine(true);
    et.setMinHeight(dp(c, 48));
    et.setTypeface(TF_REGULAR);
    et.setTextColor(TEXT_MAIN);
    et.setHintTextColor(0xFF64748B);
    et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
    et.setBackground(strokedRect(FIELD_BG, HAIRLINE, dp(c, 1), dp(c, 14)));
    et.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
    return et;
  }

  static Button makeButton(Context c, String label, int bg, int stroke, int fg, int radiusDp) {
    Button b = new Button(c);
    b.setText(label);
    b.setAllCaps(false);
    b.setTypeface(TF_MEDIUM);
    b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
    b.setTextColor(fg);
    b.setMinHeight(dp(c, 48));
    b.setStateListAnimator(null);
    b.setGravity(Gravity.CENTER);
    b.setPadding(dp(c, 16), dp(c, 13), dp(c, 16), dp(c, 13));
    b.setBackground(rippleRect(bg, stroke, dp(c, 1), dp(c, radiusDp), 0x33FFFFFF));
    return b;
  }

  static final class IconDrawable extends Drawable {
    private final int kind;
    private final int sizePx;
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rf = new RectF();

    IconDrawable(int kind, int color, int sizePx) {
      this.kind = kind;
      this.sizePx = Math.max(1, sizePx);
      stroke.setStyle(Paint.Style.STROKE);
      stroke.setStrokeCap(Paint.Cap.ROUND);
      stroke.setStrokeJoin(Paint.Join.ROUND);
      stroke.setColor(color);
      fill.setStyle(Paint.Style.FILL);
      fill.setColor(color);
    }

    @Override public int getIntrinsicWidth() { return sizePx; }
    @Override public int getIntrinsicHeight() { return sizePx; }
    @Override public void setAlpha(int alpha) { stroke.setAlpha(alpha); fill.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter cf) { stroke.setColorFilter(cf); fill.setColorFilter(cf); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }

    @Override
    public void draw(Canvas c) {
      float w = getBounds().width();
      float h = getBounds().height();
      float s = Math.min(w, h);
      if (s <= 0f) return;
      float ox = getBounds().left + (w - s) * 0.5f;
      float oy = getBounds().top + (h - s) * 0.5f;
      float u = s / 24f;
      stroke.setStrokeWidth(Math.max(1.5f, 2.0f * u));

      c.save();
      c.translate(ox, oy);
      switch (kind) {
        case ICON_EMBLEM:
          // Civic cockpit tach + cast arc
          rf.set(2.5f * u, 3.5f * u, 21.5f * u, 22.5f * u);
          stroke.setStrokeWidth(Math.max(2f, 2.6f * u));
          stroke.setColor(AA_FILL);
          c.drawArc(rf, 160f, 152f, false, stroke);
          stroke.setColor(DANGER_RED);
          c.drawArc(rf, 316f, 64f, false, stroke);
          stroke.setStrokeWidth(Math.max(1.8f, 2.2f * u));
          c.drawLine(12f * u, 13.5f * u, 17.5f * u, 7.8f * u, stroke);
          fill.setColor(DANGER_RED);
          c.drawCircle(12f * u, 13.5f * u, 2.1f * u, fill);
          fill.setColor(AA_FILL);
          rf.set(6.5f * u, 18.2f * u, 17.5f * u, 20.6f * u);
          c.drawRoundRect(rf, 1.2f * u, 1.2f * u, fill);
          break;
        case ICON_CAST:
        case ICON_SCREEN:
          rf.set(2.5f * u, 4.5f * u, 21.5f * u, 17f * u);
          c.drawRoundRect(rf, 2.5f * u, 2.5f * u, stroke);
          c.drawLine(8.5f * u, 20f * u, 15.5f * u, 20f * u, stroke);
          rf.set(5.5f * u, 10f * u, 12.5f * u, 17f * u);
          c.drawArc(rf, 270f, 90f, false, stroke);
          c.drawCircle(6.5f * u, 13.5f * u, 1.1f * u, fill);
          break;
        case ICON_DPI:
        case ICON_SLIDERS:
          c.drawLine(4f * u, 7f * u, 20f * u, 7f * u, stroke);
          c.drawLine(4f * u, 12f * u, 20f * u, 12f * u, stroke);
          c.drawLine(4f * u, 17f * u, 20f * u, 17f * u, stroke);
          fill.setColor(CARD_BG);
          c.drawCircle(9f * u, 7f * u, 2.2f * u, fill);
          c.drawCircle(9f * u, 7f * u, 2.2f * u, stroke);
          c.drawCircle(16f * u, 12f * u, 2.2f * u, fill);
          c.drawCircle(16f * u, 12f * u, 2.2f * u, stroke);
          c.drawCircle(11f * u, 17f * u, 2.2f * u, fill);
          c.drawCircle(11f * u, 17f * u, 2.2f * u, stroke);
          break;
        case ICON_SOURCE:
          c.drawLine(4f * u, 9f * u, 19f * u, 9f * u, stroke);
          c.drawLine(15f * u, 5f * u, 19f * u, 9f * u, stroke);
          c.drawLine(20f * u, 15f * u, 5f * u, 15f * u, stroke);
          c.drawLine(9f * u, 19f * u, 5f * u, 15f * u, stroke);
          break;
        case ICON_CIELO:
          rf.set(2.5f * u, 5f * u, 13f * u, 19f * u);
          c.drawRoundRect(rf, 2.6f * u, 2.6f * u, stroke);
          rf.set(15.5f * u, 5f * u, 21.5f * u, 11.5f * u);
          c.drawRoundRect(rf, 2f * u, 2f * u, stroke);
          rf.set(15.5f * u, 13.5f * u, 21.5f * u, 19f * u);
          c.drawRoundRect(rf, 2f * u, 2f * u, stroke);
          path.reset();
          path.moveTo(6.2f * u, 14.4f * u);
          path.lineTo(7.8f * u, 9.2f * u);
          path.lineTo(9.4f * u, 14.4f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_MAP:
          c.drawLine(7.5f * u, 4f * u, 3f * u, 20f * u, stroke);
          c.drawLine(16.5f * u, 4f * u, 21f * u, 20f * u, stroke);
          c.drawLine(12f * u, 5.5f * u, 12f * u, 8.5f * u, stroke);
          path.reset();
          path.moveTo(9f * u, 16.5f * u);
          path.lineTo(12f * u, 11.5f * u);
          path.lineTo(15f * u, 16.5f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_STOCK:
          rf.set(3f * u, 4f * u, 21f * u, 22f * u);
          c.drawArc(rf, 145f, 250f, false, stroke);
          c.drawLine(12f * u, 13f * u, 16.5f * u, 8.5f * u, stroke);
          c.drawCircle(12f * u, 13f * u, 1.5f * u, fill);
          break;
        case ICON_SHIZUKU:
          path.reset();
          path.moveTo(12f * u, 3f * u);
          path.lineTo(20f * u, 7.5f * u);
          path.lineTo(12f * u, 12f * u);
          path.lineTo(4f * u, 7.5f * u);
          path.close();
          c.drawPath(path, stroke);
          path.reset();
          path.moveTo(4f * u, 12.2f * u);
          path.lineTo(12f * u, 16.6f * u);
          path.lineTo(20f * u, 12.2f * u);
          c.drawPath(path, stroke);
          path.reset();
          path.moveTo(4f * u, 16.5f * u);
          path.lineTo(12f * u, 20.8f * u);
          path.lineTo(20f * u, 16.5f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_LINK:
          rf.set(3f * u, 8f * u, 12.5f * u, 16f * u);
          c.drawRoundRect(rf, 4f * u, 4f * u, stroke);
          rf.set(11.5f * u, 8f * u, 21f * u, 16f * u);
          c.drawRoundRect(rf, 4f * u, 4f * u, stroke);
          break;
        case ICON_PHONE:
          rf.set(6.5f * u, 2.5f * u, 17.5f * u, 21.5f * u);
          c.drawRoundRect(rf, 2.6f * u, 2.6f * u, stroke);
          c.drawLine(10.5f * u, 18.2f * u, 13.5f * u, 18.2f * u, stroke);
          break;
        case ICON_STARPORT:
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
        case ICON_HEALTH:
          path.reset();
          path.moveTo(2.5f * u, 12f * u);
          path.lineTo(7f * u, 12f * u);
          path.lineTo(9.8f * u, 5.5f * u);
          path.lineTo(13.8f * u, 18.5f * u);
          path.lineTo(16.8f * u, 12f * u);
          path.lineTo(21.5f * u, 12f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_GUIDE:
          c.drawCircle(12f * u, 12f * u, 9f * u, stroke);
          c.drawLine(12f * u, 11f * u, 12f * u, 16.5f * u, stroke);
          c.drawCircle(12f * u, 7.6f * u, 1.1f * u, fill);
          break;
        case ICON_STOP:
          rf.set(6.5f * u, 6.5f * u, 17.5f * u, 17.5f * u);
          c.drawRoundRect(rf, 2.2f * u, 2.2f * u, fill);
          break;
        case ICON_CHECK:
          path.reset();
          path.moveTo(5f * u, 12.5f * u);
          path.lineTo(9.8f * u, 17.2f * u);
          path.lineTo(19f * u, 7f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_CHEVRON_DOWN:
          path.reset();
          path.moveTo(6.5f * u, 9.5f * u);
          path.lineTo(12f * u, 15f * u);
          path.lineTo(17.5f * u, 9.5f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_CHEVRON_UP:
          path.reset();
          path.moveTo(6.5f * u, 15f * u);
          path.lineTo(12f * u, 9.5f * u);
          path.lineTo(17.5f * u, 15f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_CLOSE:
          c.drawLine(6.5f * u, 6.5f * u, 17.5f * u, 17.5f * u, stroke);
          c.drawLine(17.5f * u, 6.5f * u, 6.5f * u, 17.5f * u, stroke);
          break;
        case ICON_WIFI:
          rf.set(2.5f * u, 5f * u, 21.5f * u, 24f * u);
          c.drawArc(rf, 222f, 96f, false, stroke);
          rf.set(6f * u, 9f * u, 18f * u, 21f * u);
          c.drawArc(rf, 222f, 96f, false, stroke);
          c.drawCircle(12f * u, 17.5f * u, 1.3f * u, fill);
          break;
        case ICON_BT:
          path.reset();
          path.moveTo(7f * u, 8f * u);
          path.lineTo(17f * u, 16.5f * u);
          path.lineTo(12f * u, 21f * u);
          path.lineTo(12f * u, 3f * u);
          path.lineTo(17f * u, 7.5f * u);
          path.lineTo(7f * u, 16f * u);
          c.drawPath(path, stroke);
          break;
        case ICON_ECU:
          rf.set(6.5f * u, 6.5f * u, 17.5f * u, 17.5f * u);
          c.drawRoundRect(rf, 2f * u, 2f * u, stroke);
          c.drawLine(9.5f * u, 3f * u, 9.5f * u, 6.5f * u, stroke);
          c.drawLine(14.5f * u, 3f * u, 14.5f * u, 6.5f * u, stroke);
          c.drawLine(9.5f * u, 17.5f * u, 9.5f * u, 21f * u, stroke);
          c.drawLine(14.5f * u, 17.5f * u, 14.5f * u, 21f * u, stroke);
          break;
        case ICON_STAR_OUTLINE:
        case ICON_STAR_FILLED:
          path.reset();
          path.moveTo(12f * u, 3.2f * u);
          path.lineTo(14.7f * u, 8.7f * u);
          path.lineTo(20.8f * u, 9.6f * u);
          path.lineTo(16.4f * u, 13.9f * u);
          path.lineTo(17.4f * u, 20f * u);
          path.lineTo(12f * u, 17.1f * u);
          path.lineTo(6.6f * u, 20f * u);
          path.lineTo(7.6f * u, 13.9f * u);
          path.lineTo(3.2f * u, 9.6f * u);
          path.lineTo(9.3f * u, 8.7f * u);
          path.close();
          if (kind == ICON_STAR_FILLED) {
            c.drawPath(path, fill);
          }
          c.drawPath(path, stroke);
          break;
        default:
          break;
      }
      c.restore();
    }
  }

  /**
   * 10th-Gen Civic 576x192 gauge cluster bezel preview showing tach redline ticks
   * and where the movable Crop Y window lands.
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
      if (w <= 0 || h <= 0) return;
      float d = getResources().getDisplayMetrics().density;
      float pad = 1.5f * d;
      float rad = h * 0.42f;

      // Outer obsidian cluster bezel
      r.set(pad, pad, w - pad, h - pad);
      p.setStyle(Paint.Style.FILL);
      p.setColor(0xFF04070B);
      canvas.drawRoundRect(r, rad, rad, p);

      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(d);
      p.setColor(live ? accent : HAIRLINE_HI);
      canvas.drawRoundRect(r, rad, rad, p);

      // Left teal & right Civic crimson redline tach arches
      float archW = h * 0.42f;
      p.setStrokeWidth(2.4f * d);
      p.setStrokeCap(Paint.Cap.ROUND);
      p.setColor(0xFF1E4C54);
      canvas.drawArc(pad + 10f * d, pad + 9f * d,
          pad + 10f * d + archW, h - pad - 9f * d,
          118f, 124f, false, p);
      p.setColor(0xFF7D2430);
      canvas.drawArc(w - pad - 10f * d - archW, pad + 9f * d,
          w - pad - 10f * d, h - pad - 9f * d,
          298f, 124f, false, p);

      // Inner 576x192 active stream strip
      float sx1 = w * 0.14f;
      float sx2 = w * 0.86f;
      float sy1 = h * 0.16f;
      float sy2 = h * 0.84f;
      r.set(sx1, sy1, sx2, sy2);
      p.setStyle(Paint.Style.FILL);
      p.setColor(0xFF0E141E);
      canvas.drawRoundRect(r, 10f * d, 10f * d, p);

      // Movable crop window band with grip notches
      float bandH = (sy2 - sy1) * 0.46f;
      float maxOffset = (sy2 - sy1) - bandH;
      float by = sy1 + maxOffset * (cropY / 100f);
      r.set(sx1 + 4f * d, by, sx2 - 4f * d, by + bandH);
      p.setColor((accent & 0x00FFFFFF) | 0x2E000000);
      canvas.drawRoundRect(r, 7f * d, 7f * d, p);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(1.2f * d);
      p.setColor(accent);
      canvas.drawRoundRect(r, 7f * d, 7f * d, p);

      // Grip handles on left/right edges
      p.setStyle(Paint.Style.FILL);
      p.setColor(accent);
      canvas.drawRoundRect(sx1 + 8f * d, by + bandH * 0.30f, sx1 + 10.5f * d, by + bandH * 0.70f, 2f * d, 2f * d, p);
      canvas.drawRoundRect(sx2 - 10.5f * d, by + bandH * 0.30f, sx2 - 8f * d, by + bandH * 0.70f, 2f * d, 2f * d, p);

      // Status dot + label
      float dotX = w * 0.5f - 58f * d;
      float midY = by + bandH * 0.5f;
      p.setColor(live ? DANGER_RED : PASS_INK);
      canvas.drawCircle(dotX, midY, 2.8f * d, p);

      p.setColor(TEXT_MAIN);
      p.setTypeface(TF_BOLD);
      p.setTextSize(10f * d);
      p.setTextAlign(Paint.Align.CENTER);
      canvas.drawText((live ? "LIVE" : "STANDBY") + " · 576×192 · " + cropY + "%",
          w * 0.5f + 6f * d, midY + 3.5f * d, p);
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
      if (w <= 0 || h <= 0) return;
      float d = getResources().getDisplayMetrics().density;
      float pad = 1.5f * d;
      float rad = 14f * d;

      // Outer HU bezel
      r.set(pad, pad, w - pad, h - pad);
      p.setStyle(Paint.Style.FILL);
      p.setColor(0xFF04070B);
      canvas.drawRoundRect(r, rad, rad, p);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(d);
      p.setColor(HAIRLINE_HI);
      canvas.drawRoundRect(r, rad, rad, p);

      float ix = pad + 6f * d;
      float iy = pad + 6f * d;
      float iw = w - 2 * ix;
      float barH = 15f * d;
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
        r.set(ix, iy, ix + railW, iy + aaH);
        p.setColor(0xFF192230);
        canvas.drawRoundRect(r, 7f * d, 7f * d, p);
        float cx = ix + railW * 0.5f;
        for (int i = 0; i < 4; i++) {
          float cy = iy + 13f * d + i * ((aaH - 26f * d) / 3f);
          p.setColor(i == 0 ? accent : 0xFF475569);
          canvas.drawCircle(cx, cy, i == 0 ? 4.5f * d : 3.4f * d, p);
        }
        contentX = ix + railW + 4f * d;
        contentW = iw - railW - 4f * d;
      } else {
        float dockH = compact ? 15f * d : 21f * d;
        contentH = aaH - dockH - 4f * d;
        r.set(ix, iy + contentH + 4f * d, ix + iw, iy + aaH);
        p.setColor(0xFF192230);
        canvas.drawRoundRect(r, 7f * d, 7f * d, p);
        for (int i = 0; i < 5; i++) {
          float cx = ix + 20f * d + i * ((iw - 40f * d) / 4f);
          float cy = iy + contentH + 4f * d + dockH * 0.5f;
          p.setColor(i == 1 ? accent : 0xFF475569);
          canvas.drawCircle(cx, cy, (compact ? 3.2f : 4.1f) * d, p);
        }
      }

      // Split dashboard: Map (67%) + Now Playing (33%)
      float mapW = contentW * 0.67f;
      float gap = 4f * d;
      r.set(contentX, contentY, contentX + mapW, contentY + contentH);
      p.setColor(0xFF101D26);
      canvas.drawRoundRect(r, 8f * d, 8f * d, p);

      // Subtle map road grid + highlighted route
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(1f * d);
      p.setColor(0xFF1E3240);
      canvas.drawLine(contentX + 10f * d, contentY + contentH * 0.58f, contentX + mapW - 10f * d, contentY + contentH * 0.42f, p);
      canvas.drawLine(contentX + mapW * 0.36f, contentY + 8f * d, contentX + mapW * 0.72f, contentY + contentH - 8f * d, p);

      route.reset();
      route.moveTo(contentX + mapW * 0.28f, contentY + contentH * 0.85f);
      route.lineTo(contentX + mapW * 0.52f, contentY + contentH * 0.48f);
      route.lineTo(contentX + mapW * 0.68f, contentY + contentH * 0.28f);
      p.setStrokeWidth(2.8f * d);
      p.setStrokeCap(Paint.Cap.ROUND);
      p.setColor(accent);
      canvas.drawPath(route, p);

      // Turn card chip
      p.setStyle(Paint.Style.FILL);
      float chipH = leftRail ? 15f * d : 13f * d;
      r.set(contentX + 5f * d, contentY + 5f * d, contentX + mapW * 0.56f, contentY + 5f * d + chipH);
      p.setColor(0xFF0E3D3F);
      canvas.drawRoundRect(r, 5f * d, 5f * d, p);
      if (leftRail) {
        r.set(contentX + 5f * d, contentY + 22f * d, contentX + mapW * 0.36f, contentY + 30f * d);
        p.setColor(0xFF0B2F33);
        canvas.drawRoundRect(r, 4f * d, 4f * d, p);
      }

      // Now Playing card
      float npX = contentX + mapW + gap;
      float npW = contentW - mapW - gap;
      r.set(npX, contentY, npX + npW, contentY + contentH);
      p.setColor(0xFF17202D);
      canvas.drawRoundRect(r, 8f * d, 8f * d, p);
      float artS = Math.min(npW - 12f * d, contentH * 0.44f);
      r.set(npX + (npW - artS) * 0.5f, contentY + 7f * d, npX + (npW + artS) * 0.5f, contentY + 7f * d + artS);
      p.setColor(0xFF2B3B50);
      canvas.drawRoundRect(r, 5f * d, 5f * d, p);

      // Equalizer mini bars + progress
      float barTop = contentY + contentH - 19f * d;
      for (int i = 0; i < 4; i++) {
        float bh = (4f + (i == 1 ? 5f : i == 2 ? 7f : 3f)) * d;
        float bx = npX + 10f * d + i * 5f * d;
        p.setColor(i == 2 ? accent : 0xFF475569);
        canvas.drawRoundRect(bx, barTop + (7f * d - bh), bx + 2.5f * d, barTop + 7f * d, d, d, p);
      }
      float py = contentY + contentH - 7f * d;
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeWidth(2f * d);
      p.setColor(0xFF334155);
      canvas.drawLine(npX + 8f * d, py, npX + npW - 8f * d, py, p);
      p.setColor(accent);
      canvas.drawLine(npX + 8f * d, py, npX + npW * 0.62f, py, p);

      // Reserved 42px OEM Cielo Climate Bar underneath
      p.setStyle(Paint.Style.FILL);
      float barY = iy + aaH + 4f * d;
      r.set(ix, barY, ix + iw, barY + barH);
      p.setColor(0xFF141A24);
      canvas.drawRoundRect(r, 5f * d, 5f * d, p);
      r.set(ix + 5f * d, barY + 3.5f * d, ix + 24f * d, barY + barH - 3.5f * d);
      p.setColor(AA_TONAL);
      canvas.drawRoundRect(r, 3.5f * d, 3.5f * d, p);
      r.set(ix + iw - 32f * d, barY + 3.5f * d, ix + iw - 5f * d, barY + barH - 3.5f * d);
      p.setColor(SP_TONAL);
      canvas.drawRoundRect(r, 3.5f * d, 3.5f * d, p);
    }
  }

  private UiKit() {}
}
