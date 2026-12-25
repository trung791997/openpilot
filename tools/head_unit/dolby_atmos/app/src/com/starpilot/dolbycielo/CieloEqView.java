package com.starpilot.dolbycielo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

/**
 * Interactive N-band (10 or 20) Graphic EQ + optional live spectrum visualizer.
 * Shared across Flat EQ (10-band) and Dolby Atmos (20-band) tabs.
 * Zero allocations inside onDraw() for smooth rendering on Tegra 3.
 */
final class CieloEqView extends View {
    interface OnEqChangeListener {
        void onBandChanged(int bandIndex, float db, boolean commit);
    }

    private static final int MAX_BANDS = 20;
    private static final int COL_WELL = 0xFF0A0F17;
    private static final int COL_GRID = 0xFF1D2736;
    private static final int COL_ZERO = 0xFF3A4B66;
    private static final int COL_LABEL = 0xFF9FB0C4;
    private static final int COL_TEAL = 0xFF5EEAD4;
    private static final int COL_TEAL_DIM = 0xFF2B6B68;
    private static final int COL_AMBER = 0xFFFBBF24;
    private static final int COL_SPEC = 0x385EEAD4;
    private static final int COL_SPEC_OFF = 0x1864748B;
    private static final int COL_PILL_BG = 0xE610151E;
    private static final int COL_PILL_STROKE = 0xFF2E4057;
    private static final int COL_TEXT = 0xFFF4F7FB;

    private final float density;
    private final int bandCount;
    private final float[] gains;
    private final float[] ieqCurve = new float[MAX_BANDS];
    private final float[] specLevels;
    private int[] bandFreqs;
    private int ieqPreset = DolbyState.IEQ_OFF;
    private boolean powerOn = true;
    private boolean geqOn = false;
    private boolean hasLiveSpec = false;
    private int selectedBand;
    private boolean dragging = false;
    private long lastPushMs = 0L;
    private int lastGradientH = -1;
    private boolean lastShaderActive = false;

    private final OnEqChangeListener listener;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint specPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ieqPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path linePath = new Path();
    private final Path fillPath = new Path();
    private final Path ieqPath = new Path();
    private final RectF rf = new RectF();
    private final RectF plotRect = new RectF();

    private final float[] xs;
    private final float[] ys;
    private final float[] iys = new float[MAX_BANDS];
    private final int[] labelIndices;

    CieloEqView(Context ctx, int bandCount, int[] defaultFreqs, OnEqChangeListener listener) {
        super(ctx);
        this.density = ctx.getResources().getDisplayMetrics().density;
        this.bandCount = Math.max(2, Math.min(MAX_BANDS, bandCount));
        this.gains = new float[this.bandCount];
        this.specLevels = new float[this.bandCount];
        this.bandFreqs = defaultFreqs.clone();
        this.xs = new float[this.bandCount];
        this.ys = new float[this.bandCount];
        this.selectedBand = this.bandCount / 2;
        this.listener = listener;
        this.labelIndices = (this.bandCount == 20)
                ? new int[]{0, 2, 5, 9, 13, 17, 19}
                : new int[]{0, 2, 4, 6, 8, this.bandCount - 1};

        bgPaint.setColor(COL_WELL);
        gridPaint.setStrokeWidth(dp(1));
        labelPaint.setColor(COL_LABEL);
        labelPaint.setTextSize(dp(10.5f));
        labelPaint.setTextAlign(Paint.Align.CENTER);

        specPaint.setStyle(Paint.Style.FILL);
        specPaint.setColor(COL_SPEC);

        ieqPaint.setStyle(Paint.Style.STROKE);
        ieqPaint.setStrokeWidth(dp(1.5f));
        ieqPaint.setColor(0x99FBBF24);
        ieqPaint.setPathEffect(new DashPathEffect(new float[]{dp(5), dp(4)}, 0));

        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(dp(2.4f));
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        linePaint.setStrokeJoin(Paint.Join.ROUND);

        fillPaint.setStyle(Paint.Style.FILL);
        dotPaint.setStyle(Paint.Style.FILL);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(dp(2));

        pillPaint.setColor(COL_PILL_BG);
        pillStrokePaint.setStyle(Paint.Style.STROKE);
        pillStrokePaint.setStrokeWidth(dp(1));
        pillStrokePaint.setColor(COL_PILL_STROKE);
        pillTextPaint.setColor(COL_TEXT);
        pillTextPaint.setTextSize(dp(10.5f));
        pillTextPaint.setFakeBoldText(true);
        pillTextPaint.setTextAlign(Paint.Align.CENTER);

        setFocusable(true);
        setContentDescription(this.bandCount + "-band Graphic Equalizer");
    }

    private float dp(float v) {
        return v * density;
    }

    void setBandFreqs(int[] freqs) {
        if (freqs != null && freqs.length == bandCount) {
            boolean same = true;
            for (int i = 0; i < bandCount; i++) {
                if (this.bandFreqs[i] != freqs[i]) {
                    same = false;
                    break;
                }
            }
            if (!same) {
                this.bandFreqs = freqs.clone();
                invalidate();
            }
        }
    }

    void setState(boolean powerOn, boolean geqOn, int ieqPreset, float[] geqGains) {
        boolean changed = (this.powerOn != powerOn) || (this.geqOn != geqOn) || (this.ieqPreset != ieqPreset);
        this.powerOn = powerOn;
        this.geqOn = geqOn;
        this.ieqPreset = DolbyState.clampIeq(ieqPreset);
        if (bandCount == 20) {
            float[] ref = DolbyState.getIeqCurveDb(this.ieqPreset);
            System.arraycopy(ref, 0, this.ieqCurve, 0, 20);
        }
        if (geqGains != null) {
            int n = Math.min(bandCount, geqGains.length);
            for (int i = 0; i < n; i++) {
                float v = DolbyState.clampDb(geqGains[i]);
                if (Math.abs(v - this.gains[i]) > 0.01f) changed = true;
                this.gains[i] = v;
            }
        }
        if (!powerOn) {
            hasLiveSpec = false;
            for (int i = 0; i < bandCount; i++) specLevels[i] = 0f;
        }
        if (changed) invalidate();
    }

    void setVisualizerData(float[] gainsDb, float[] excitationsDb) {
        if (gainsDb == null) {
            if (hasLiveSpec) {
                hasLiveSpec = false;
                for (int i = 0; i < bandCount; i++) specLevels[i] = 0f;
                invalidate();
            }
            return;
        }
        hasLiveSpec = true;
        int n = Math.min(bandCount, gainsDb.length);
        for (int i = 0; i < n; i++) {
            float g = gainsDb[i];
            float e = (excitationsDb != null && i < excitationsDb.length) ? excitationsDb[i] : 0f;
            float norm = (Math.max(g, e) + 12.0f) / 24.0f;
            if (norm < 0f) norm = 0f;
            if (norm > 1f) norm = 1f;
            specLevels[i] = norm > specLevels[i] ? norm : (specLevels[i] * 0.72f + norm * 0.28f);
        }
        invalidate();
    }

    void nudgeSelectedBand(float deltaDb) {
        if (!powerOn || !geqOn) return;
        float nv = DolbyState.clampDb(gains[selectedBand] + deltaDb);
        if (Math.abs(nv - gains[selectedBand]) > 0.01f) {
            gains[selectedBand] = nv;
            if (listener != null) listener.onBandChanged(selectedBand, nv, true);
            invalidate();
        }
    }

    private void computePlotRect(int w, int h) {
        plotRect.set(dp(38), dp(26), w - dp(18), h - dp(22));
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!powerOn) return false;
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return false;

        computePlotRect(w, h);
        float left = plotRect.left;
        float right = plotRect.right;
        float top = plotRect.top;
        float bottom = plotRect.bottom;
        float plotW = Math.max(1f, right - left);
        float plotH = Math.max(1f, bottom - top);

        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
            if (action == MotionEvent.ACTION_DOWN) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            float x = Math.max(left, Math.min(right, ev.getX()));
            int idx = Math.round(((x - left) / plotW) * (bandCount - 1));
            idx = Math.max(0, Math.min(bandCount - 1, idx));
            selectedBand = idx;

            if (geqOn) {
                dragging = true;
                float y = Math.max(top, Math.min(bottom, ev.getY()));
                float norm = 1.0f - (y - top) / plotH;
                float db = DolbyState.clampDb(DolbyState.MIN_DB + norm * (DolbyState.MAX_DB - DolbyState.MIN_DB));
                if (Math.abs(db - gains[idx]) >= 0.05f) {
                    gains[idx] = db;
                    long now = SystemClock.uptimeMillis();
                    if (listener != null && now - lastPushMs >= 45L) {
                        lastPushMs = now;
                        listener.onBandChanged(idx, db, false);
                    }
                }
            }
            invalidate();
            return true;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (dragging && listener != null) {
                lastPushMs = SystemClock.uptimeMillis();
                listener.onBandChanged(selectedBand, gains[selectedBand], true);
            }
            dragging = false;
            getParent().requestDisallowInterceptTouchEvent(false);
            invalidate();
            return true;
        }
        return super.onTouchEvent(ev);
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        computePlotRect(w, h);
        float left = plotRect.left;
        float right = plotRect.right;
        float top = plotRect.top;
        float bottom = plotRect.bottom;
        float plotW = Math.max(1f, right - left);
        float plotH = Math.max(1f, bottom - top);

        rf.set(0, 0, w, h);
        c.drawRoundRect(rf, dp(10), dp(10), bgPaint);

        float[] dbLines = {12f, 6f, 0f, -6f, -12f};
        String[] dbLabels = {"+12", "+6", "0", "-6", "-12"};
        labelPaint.setTextAlign(Paint.Align.RIGHT);
        for (int i = 0; i < dbLines.length; i++) {
            float norm = (dbLines[i] - DolbyState.MIN_DB) / (DolbyState.MAX_DB - DolbyState.MIN_DB);
            float y = top + (1f - norm) * plotH;
            gridPaint.setColor(i == 2 ? COL_ZERO : COL_GRID);
            c.drawLine(left, y, right, y, gridPaint);
            if (i == 0 || i == 2 || i == 4) {
                c.drawText(dbLabels[i], left - dp(7), y + dp(3.5f), labelPaint);
            }
        }

        for (int i = 0; i < bandCount; i++) {
            float t = i / (float) (bandCount - 1);
            xs[i] = left + t * plotW;
            float norm = (gains[i] - DolbyState.MIN_DB) / (DolbyState.MAX_DB - DolbyState.MIN_DB);
            ys[i] = top + (1f - norm) * plotH;
            if (bandCount == 20) {
                float inorm = (ieqCurve[i] - DolbyState.MIN_DB) / (DolbyState.MAX_DB - DolbyState.MIN_DB);
                iys[i] = top + (1f - inorm) * plotH;
            }
        }

        // Subtle spectrum bars (live when DsService streams frames)
        float barW = Math.min(dp(11), Math.max(dp(3), (plotW / bandCount) * 0.42f));
        specPaint.setColor(powerOn ? COL_SPEC : COL_SPEC_OFF);
        for (int i = 0; i < bandCount; i++) {
            float lvl = hasLiveSpec ? specLevels[i] : (powerOn ? 0.06f : 0.02f);
            float bh = lvl * plotH * 0.90f;
            if (bh < dp(2)) bh = dp(2);
            rf.set(xs[i] - barW * 0.5f, bottom - bh, xs[i] + barW * 0.5f, bottom);
            c.drawRoundRect(rf, dp(2), dp(2), specPaint);
        }

        if (bandCount == 20 && ieqPreset != DolbyState.IEQ_OFF && powerOn) {
            buildSmoothPath(ieqPath, xs, iys, 20, false, bottom);
            c.drawPath(ieqPath, ieqPaint);
        }

        boolean active = powerOn && geqOn;
        if (lastGradientH != h || lastShaderActive != active || fillPaint.getShader() == null) {
            lastGradientH = h;
            lastShaderActive = active;
            fillPaint.setShader(new LinearGradient(
                    0, top, 0, bottom,
                    active ? 0x555EEAD4 : 0x2264748B,
                    active ? 0x055EEAD4 : 0x0264748B,
                    Shader.TileMode.CLAMP));
        }
        buildSmoothPath(fillPath, xs, ys, bandCount, true, bottom);
        c.drawPath(fillPath, fillPaint);

        linePaint.setColor(active ? COL_TEAL : (powerOn ? COL_TEAL_DIM : 0xFF475569));
        buildSmoothPath(linePath, xs, ys, bandCount, false, bottom);
        c.drawPath(linePath, linePaint);

        for (int i = 0; i < bandCount; i++) {
            boolean sel = (i == selectedBand) && powerOn;
            if (sel) {
                ringPaint.setColor(active ? COL_AMBER : COL_TEAL_DIM);
                c.drawCircle(xs[i], ys[i], dp(dragging ? 9f : 7f), ringPaint);
                dotPaint.setColor(active ? COL_TEXT : COL_LABEL);
                c.drawCircle(xs[i], ys[i], dp(3.6f), dotPaint);
            } else {
                dotPaint.setColor(active ? COL_TEAL : 0xFF475569);
                c.drawCircle(xs[i], ys[i], dp(bandCount == 10 ? 3.0f : 2.3f), dotPaint);
            }
        }

        labelPaint.setTextAlign(Paint.Align.CENTER);
        for (int k = 0; k < labelIndices.length; k++) {
            int idx = labelIndices[k];
            c.drawText(DolbyState.formatFreq(bandFreqs[idx]), xs[idx], h - dp(6), labelPaint);
        }

        String pillText;
        if (!powerOn) {
            pillText = "BYPASSED · POWER OFF";
        } else if (!geqOn) {
            pillText = "TAP EQ ON TO SHAPE " + bandCount + " BANDS"
                    + (bandCount == 20 && ieqPreset != DolbyState.IEQ_OFF ? "  ·  " + DolbyState.IEQ_NAMES[ieqPreset] + " IEQ" : "");
        } else {
            pillText = DolbyState.formatFreq(bandFreqs[selectedBand]) + " Hz  ·  " + DolbyState.formatDb(gains[selectedBand]);
        }
        float tw = pillTextPaint.measureText(pillText) + dp(16);
        float ph = dp(18);
        rf.set(left, dp(3), left + tw, dp(3) + ph);
        c.drawRoundRect(rf, dp(9), dp(9), pillPaint);
        c.drawRoundRect(rf, dp(9), dp(9), pillStrokePaint);
        c.drawText(pillText, rf.centerX(), dp(15.5f), pillTextPaint);

        if (dragging) {
            gridPaint.setColor(0x55FBBF24);
            c.drawLine(xs[selectedBand], top, xs[selectedBand], bottom, gridPaint);
        }
    }

    private static void buildSmoothPath(Path out, float[] xs, float[] ys, int n, boolean closeBottom, float bottom) {
        out.reset();
        out.moveTo(xs[0], ys[0]);
        for (int i = 1; i < n; i++) {
            float cx = (xs[i - 1] + xs[i]) * 0.5f;
            out.cubicTo(cx, ys[i - 1], cx, ys[i], xs[i], ys[i]);
        }
        if (closeBottom) {
            out.lineTo(xs[n - 1], bottom);
            out.lineTo(xs[0], bottom);
            out.close();
        }
    }
}
