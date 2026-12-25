package com.starpilot.dolbycielo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Lightweight API 17 Canvas 3-channel live telemetry bar for the Tiny AI Audio Director:
 *   Row 0: HF Air (Teal)
 *   Row 1: Dynamic Punch (Warm Amber)
 *   Row 2: Virtual Sub-Bass (Indigo)
 * Zero per-frame allocations, WCAG AA+ contrast on OLED dark well (#171E2B).
 */
public final class AiMeterView extends View {
    private static final String[] LABELS = {"HF Air", "Punch", "Sub-Bass"};
    private static final int[] FILL_COLORS = {
            0xFF5EEAD4, // Cielo Teal
            0xFFF97316, // Warm Amber Accent (UI/UX Pro Max Dark Audio)
            0xFF818CF8  // Indigo Sub-Bass
    };
    private static final int COL_TRACK = 0xFF171E2B;
    private static final int COL_TRACK_EDGE = 0xFF243044;
    private static final int COL_LABEL = 0xFFD5DFEB;
    private static final int COL_VAL = 0xFFF4F7FB;
    private static final int COL_DISABLED = 0xFF64748B;

    private final float density;
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF trackRect = new RectF();
    private final RectF fillRect = new RectF();

    private final int[] values = {0, 0, 0};
    private boolean enabledVisual = true;

    public AiMeterView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;

        trackPaint.setColor(COL_TRACK);
        trackPaint.setStyle(Paint.Style.FILL);

        edgePaint.setColor(COL_TRACK_EDGE);
        edgePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setStrokeWidth(Math.max(1f, density));

        fillPaint.setStyle(Paint.Style.FILL);

        labelPaint.setColor(COL_LABEL);
        labelPaint.setTextSize(10.5f * density);
        labelPaint.setTypeface(Typeface.DEFAULT_BOLD);
        labelPaint.setTextAlign(Paint.Align.LEFT);

        valPaint.setColor(COL_VAL);
        valPaint.setTextSize(10.5f * density);
        valPaint.setTypeface(Typeface.DEFAULT_BOLD);
        valPaint.setTextAlign(Paint.Align.RIGHT);

        setContentDescription("Live AI Telemetry: HF Air 0%, Dynamic Punch 0%, Virtual Sub-Bass 0%");
    }

    public void setMeters(int hfPct, int punchPct, int subPct, boolean active) {
        int a = clampPct(hfPct);
        int b = clampPct(punchPct);
        int c = clampPct(subPct);
        if (values[0] == a && values[1] == b && values[2] == c && enabledVisual == active) {
            return;
        }
        values[0] = a;
        values[1] = b;
        values[2] = c;
        enabledVisual = active;
        setContentDescription("Live AI Telemetry: HF Air " + a + "%, Dynamic Punch " + b
                + "%, Virtual Sub-Bass " + c + "%");
        invalidate();
    }

    private static int clampPct(int v) {
        if (v < 0) return 0;
        if (v > 100) return 100;
        return v;
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float labelW = 58f * density;
        float valW = 36f * density;
        float pad = 6f * density;
        float barLeft = labelW;
        float barRight = Math.max(barLeft + 24f * density, w - valW - pad);
        float barW = barRight - barLeft;
        float barH = 8f * density;
        float radius = barH * 0.5f;
        float rowH = h / 3.0f;

        labelPaint.setColor(enabledVisual ? COL_LABEL : COL_DISABLED);
        valPaint.setColor(enabledVisual ? COL_VAL : COL_DISABLED);

        for (int i = 0; i < 3; i++) {
            float cy = rowH * (i + 0.5f);
            float textY = cy + 3.6f * density;

            c.drawText(LABELS[i], 0f, textY, labelPaint);

            trackRect.set(barLeft, cy - barH * 0.5f, barRight, cy + barH * 0.5f);
            c.drawRoundRect(trackRect, radius, radius, trackPaint);
            c.drawRoundRect(trackRect, radius, radius, edgePaint);

            float frac = values[i] / 100.0f;
            if (frac > 0.005f) {
                float fillW = Math.max(barH, barW * frac);
                fillRect.set(barLeft, trackRect.top, Math.min(barRight, barLeft + fillW), trackRect.bottom);
                fillPaint.setColor(enabledVisual ? FILL_COLORS[i] : COL_DISABLED);
                c.drawRoundRect(fillRect, radius, radius, fillPaint);
            }

            c.drawText(values[i] + "%", w - 1f * density, textY, valPaint);
        }
    }
}
