package com.starpilot.dolbycielo;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;

/**
 * Crisp API 17 Canvas vector drawables matching Civic Cockpit OLED / Cielo Precision style.
 * Zero emojis, uniform 2dp rounded strokes.
 */
final class CieloIcons {
    static final int LOGO = 0;
    static final int POWER = 1;
    static final int MOVIE = 2;
    static final int MUSIC = 3;
    static final int GAME = 4;
    static final int VOICE = 5;
    static final int CUSTOM = 6;
    static final int SURROUND = 7;
    static final int DIALOGUE = 8;
    static final int LEVELER = 9;
    static final int FLAT_EQ = 10;
    static final int DSEE = 11;
    static final int RUST_HF = 12;
    static final int AI_DIRECTOR = 13;
    static final int PUNCH = 14;
    static final int SUB_BASS = 15;

    static GradientDrawable roundRect(int fill, int stroke, int strokePx, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(radiusPx);
        if (strokePx > 0) g.setStroke(strokePx, stroke);
        return g;
    }

    static StateListDrawable pressable(int fill, int pressFill, int stroke, int pressStroke,
                                       int strokePx, float radiusPx) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, roundRect(pressFill, pressStroke, strokePx, radiusPx));
        s.addState(new int[]{android.R.attr.state_focused}, roundRect(pressFill, pressStroke, strokePx, radiusPx));
        s.addState(new int[]{}, roundRect(fill, stroke, strokePx, radiusPx));
        return s;
    }

    static final class VectorIcon extends Drawable {
        private final int kind;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pf = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();
        private final Path path = new Path();

        VectorIcon(int kind, int color, float strokeWidthPx) {
            this.kind = kind;
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(strokeWidthPx);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);

            pf.setColor(color);
            pf.setStyle(Paint.Style.FILL);
        }

        void setColor(int color) {
            if (p.getColor() != color) {
                p.setColor(color);
                pf.setColor(color);
                invalidateSelf();
            }
        }

        @Override
        public void draw(Canvas c) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            float s = Math.min(w, h);
            float ox = b.left + (w - s) * 0.5f;
            float oy = b.top + (h - s) * 0.5f;

            switch (kind) {
                case LOGO: {
                    rf.set(ox + s * 0.14f, oy + s * 0.16f, ox + s * 0.86f, oy + s * 0.84f);
                    c.drawArc(rf, 122f, 116f, false, p);
                    c.drawArc(rf, -58f, 116f, false, p);
                    c.drawLine(ox + s * 0.38f, oy + s * 0.38f, ox + s * 0.38f, oy + s * 0.62f, p);
                    c.drawLine(ox + s * 0.50f, oy + s * 0.27f, ox + s * 0.50f, oy + s * 0.73f, p);
                    c.drawLine(ox + s * 0.62f, oy + s * 0.38f, ox + s * 0.62f, oy + s * 0.62f, p);
                    break;
                }
                case POWER: {
                    rf.set(ox + s * 0.18f, oy + s * 0.20f, ox + s * 0.82f, oy + s * 0.84f);
                    c.drawArc(rf, -55f, 290f, false, p);
                    c.drawLine(ox + s * 0.50f, oy + s * 0.14f, ox + s * 0.50f, oy + s * 0.46f, p);
                    break;
                }
                case MOVIE: {
                    rf.set(ox + s * 0.14f, oy + s * 0.22f, ox + s * 0.86f, oy + s * 0.78f);
                    c.drawRoundRect(rf, s * 0.10f, s * 0.10f, p);
                    c.drawLine(ox + s * 0.14f, oy + s * 0.39f, ox + s * 0.86f, oy + s * 0.39f, p);
                    c.drawLine(ox + s * 0.34f, oy + s * 0.22f, ox + s * 0.44f, oy + s * 0.39f, p);
                    c.drawLine(ox + s * 0.56f, oy + s * 0.22f, ox + s * 0.66f, oy + s * 0.39f, p);
                    break;
                }
                case MUSIC: {
                    c.drawCircle(ox + s * 0.32f, oy + s * 0.72f, s * 0.11f, p);
                    c.drawCircle(ox + s * 0.70f, oy + s * 0.64f, s * 0.11f, p);
                    path.reset();
                    path.moveTo(ox + s * 0.43f, oy + s * 0.72f);
                    path.lineTo(ox + s * 0.43f, oy + s * 0.25f);
                    path.lineTo(ox + s * 0.81f, oy + s * 0.17f);
                    path.lineTo(ox + s * 0.81f, oy + s * 0.64f);
                    c.drawPath(path, p);
                    break;
                }
                case GAME: {
                    rf.set(ox + s * 0.12f, oy + s * 0.28f, ox + s * 0.88f, oy + s * 0.74f);
                    c.drawRoundRect(rf, s * 0.18f, s * 0.18f, p);
                    c.drawLine(ox + s * 0.28f, oy + s * 0.51f, ox + s * 0.44f, oy + s * 0.51f, p);
                    c.drawLine(ox + s * 0.36f, oy + s * 0.43f, ox + s * 0.36f, oy + s * 0.59f, p);
                    c.drawCircle(ox + s * 0.63f, oy + s * 0.55f, s * 0.045f, pf);
                    c.drawCircle(ox + s * 0.73f, oy + s * 0.46f, s * 0.045f, pf);
                    break;
                }
                case VOICE: {
                    rf.set(ox + s * 0.36f, oy + s * 0.15f, ox + s * 0.64f, oy + s * 0.58f);
                    c.drawRoundRect(rf, s * 0.14f, s * 0.14f, p);
                    rf.set(ox + s * 0.24f, oy + s * 0.32f, ox + s * 0.76f, oy + s * 0.70f);
                    c.drawArc(rf, 0f, 180f, false, p);
                    c.drawLine(ox + s * 0.50f, oy + s * 0.70f, ox + s * 0.50f, oy + s * 0.85f, p);
                    c.drawLine(ox + s * 0.35f, oy + s * 0.85f, ox + s * 0.65f, oy + s * 0.85f, p);
                    break;
                }
                case CUSTOM: {
                    c.drawLine(ox + s * 0.24f, oy + s * 0.20f, ox + s * 0.24f, oy + s * 0.80f, p);
                    c.drawLine(ox + s * 0.50f, oy + s * 0.20f, ox + s * 0.50f, oy + s * 0.80f, p);
                    c.drawLine(ox + s * 0.76f, oy + s * 0.20f, ox + s * 0.76f, oy + s * 0.80f, p);
                    c.drawCircle(ox + s * 0.24f, oy + s * 0.36f, s * 0.09f, pf);
                    c.drawCircle(ox + s * 0.50f, oy + s * 0.64f, s * 0.09f, pf);
                    c.drawCircle(ox + s * 0.76f, oy + s * 0.42f, s * 0.09f, pf);
                    break;
                }
                case SURROUND: {
                    c.drawCircle(ox + s * 0.50f, oy + s * 0.50f, s * 0.08f, pf);
                    rf.set(ox + s * 0.28f, oy + s * 0.28f, ox + s * 0.72f, oy + s * 0.72f);
                    c.drawArc(rf, 130f, 100f, false, p);
                    c.drawArc(rf, -50f, 100f, false, p);
                    rf.set(ox + s * 0.14f, oy + s * 0.14f, ox + s * 0.86f, oy + s * 0.86f);
                    c.drawArc(rf, 125f, 110f, false, p);
                    c.drawArc(rf, -55f, 110f, false, p);
                    break;
                }
                case DIALOGUE: {
                    path.reset();
                    path.moveTo(ox + s * 0.18f, oy + s * 0.26f);
                    path.lineTo(ox + s * 0.82f, oy + s * 0.26f);
                    path.lineTo(ox + s * 0.82f, oy + s * 0.64f);
                    path.lineTo(ox + s * 0.44f, oy + s * 0.64f);
                    path.lineTo(ox + s * 0.24f, oy + s * 0.80f);
                    path.lineTo(ox + s * 0.24f, oy + s * 0.64f);
                    path.lineTo(ox + s * 0.18f, oy + s * 0.64f);
                    path.close();
                    c.drawPath(path, p);
                    c.drawLine(ox + s * 0.34f, oy + s * 0.45f, ox + s * 0.66f, oy + s * 0.45f, p);
                    break;
                }
                case LEVELER: {
                    c.drawLine(ox + s * 0.16f, oy + s * 0.66f, ox + s * 0.16f, oy + s * 0.34f, p);
                    c.drawLine(ox + s * 0.33f, oy + s * 0.78f, ox + s * 0.33f, oy + s * 0.22f, p);
                    c.drawLine(ox + s * 0.50f, oy + s * 0.62f, ox + s * 0.50f, oy + s * 0.38f, p);
                    c.drawLine(ox + s * 0.67f, oy + s * 0.72f, ox + s * 0.67f, oy + s * 0.28f, p);
                    c.drawLine(ox + s * 0.84f, oy + s * 0.58f, ox + s * 0.84f, oy + s * 0.42f, p);
                    break;
                }
                case FLAT_EQ: {
                    c.drawLine(ox + s * 0.14f, oy + s * 0.50f, ox + s * 0.86f, oy + s * 0.50f, p);
                    c.drawLine(ox + s * 0.26f, oy + s * 0.36f, ox + s * 0.26f, oy + s * 0.64f, p);
                    c.drawLine(ox + s * 0.50f, oy + s * 0.32f, ox + s * 0.50f, oy + s * 0.68f, p);
                    c.drawLine(ox + s * 0.74f, oy + s * 0.36f, ox + s * 0.74f, oy + s * 0.64f, p);
                    break;
                }
                case DSEE: {
                    // Ascending harmonic bars + upper-band restoration arc
                    c.drawLine(ox + s * 0.18f, oy + s * 0.76f, ox + s * 0.18f, oy + s * 0.52f, p);
                    c.drawLine(ox + s * 0.38f, oy + s * 0.76f, ox + s * 0.38f, oy + s * 0.42f, p);
                    c.drawLine(ox + s * 0.58f, oy + s * 0.76f, ox + s * 0.58f, oy + s * 0.30f, p);
                    c.drawLine(ox + s * 0.78f, oy + s * 0.76f, ox + s * 0.78f, oy + s * 0.18f, p);
                    rf.set(ox + s * 0.48f, oy + s * 0.14f, ox + s * 0.88f, oy + s * 0.44f);
                    c.drawArc(rf, -155f, 110f, false, p);
                    break;
                }
                case RUST_HF: {
                    // Precision high-frequency harmonic wave
                    path.reset();
                    path.moveTo(ox + s * 0.12f, oy + s * 0.54f);
                    path.lineTo(ox + s * 0.28f, oy + s * 0.34f);
                    path.lineTo(ox + s * 0.44f, oy + s * 0.70f);
                    path.lineTo(ox + s * 0.60f, oy + s * 0.22f);
                    path.lineTo(ox + s * 0.74f, oy + s * 0.62f);
                    path.lineTo(ox + s * 0.88f, oy + s * 0.38f);
                    c.drawPath(path, p);
                    break;
                }
                case AI_DIRECTOR: {
                    // Neural spark + 3 connected audio nodes (zero emoji, uniform stroke)
                    c.drawCircle(ox + s * 0.50f, oy + s * 0.50f, s * 0.12f, pf);
                    c.drawCircle(ox + s * 0.20f, oy + s * 0.24f, s * 0.08f, p);
                    c.drawCircle(ox + s * 0.80f, oy + s * 0.24f, s * 0.08f, p);
                    c.drawCircle(ox + s * 0.20f, oy + s * 0.78f, s * 0.08f, p);
                    c.drawCircle(ox + s * 0.80f, oy + s * 0.78f, s * 0.08f, p);
                    c.drawLine(ox + s * 0.26f, oy + s * 0.30f, ox + s * 0.42f, oy + s * 0.43f, p);
                    c.drawLine(ox + s * 0.74f, oy + s * 0.30f, ox + s * 0.58f, oy + s * 0.43f, p);
                    c.drawLine(ox + s * 0.26f, oy + s * 0.72f, ox + s * 0.42f, oy + s * 0.57f, p);
                    c.drawLine(ox + s * 0.74f, oy + s * 0.72f, ox + s * 0.58f, oy + s * 0.57f, p);
                    break;
                }
                case PUNCH: {
                    // Sharp transient attack impulse bolt
                    path.reset();
                    path.moveTo(ox + s * 0.56f, oy + s * 0.12f);
                    path.lineTo(ox + s * 0.24f, oy + s * 0.54f);
                    path.lineTo(ox + s * 0.48f, oy + s * 0.54f);
                    path.lineTo(ox + s * 0.42f, oy + s * 0.88f);
                    path.lineTo(ox + s * 0.76f, oy + s * 0.44f);
                    path.lineTo(ox + s * 0.52f, oy + s * 0.44f);
                    path.close();
                    c.drawPath(path, p);
                    break;
                }
                case SUB_BASS: {
                    // Concentric woofer cone + low-frequency wave ring
                    c.drawCircle(ox + s * 0.50f, oy + s * 0.50f, s * 0.36f, p);
                    c.drawCircle(ox + s * 0.50f, oy + s * 0.50f, s * 0.16f, p);
                    c.drawCircle(ox + s * 0.50f, oy + s * 0.50f, s * 0.05f, pf);
                    break;
                }
            }
        }

        @Override public void setAlpha(int alpha) { p.setAlpha(alpha); pf.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { p.setColorFilter(cf); pf.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
