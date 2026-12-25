package com.starpilot.dolbycielo;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.audiofx.AudioEffect;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Direct AudioEffect controller for our #![no_std] libcivic_dsp.so (Flat EQ base +
 * DTS Neural Surround + Native Sony DSEE HX 1x + Clean-Room Rust HF Restorer).
 * Exact PARAM_* IDs matched to tools/head_unit/civic_dsp_rs/src/lib.rs.
 * Falls back cleanly to SharedPreferences Preview mode when libcivic_dsp.so is absent.
 */
public final class CivicDspBridge {
    private static final String PREFS = "cielo_rust_dsp_v2";
    private static final UUID EFFECT_TYPE_NULL = UUID.fromString("ec7178ec-e5e1-4432-a3f4-4657e6795210");
    private static final UUID CIVIC_DSP_UUID = UUID.fromString("9c4d10c0-4800-4a17-b100-00c171cd5001");

    private static final int PARAM_EQ_ENABLED = 1;
    private static final int PARAM_HEADROOM_MDB = 4;
    private static final int PARAM_SEAT_MODE = 5;
    private static final int PARAM_GEQ10_ENABLED = 6;
    private static final int PARAM_STAGE_WIDTH_PCT = 7;
    private static final int PARAM_BASS_MDB = 8;
    private static final int PARAM_CLARITY_MDB = 9;
    private static final int PARAM_NEURAL_SURROUND_PCT = 10;
    private static final int PARAM_HF_RESTORE_PCT = 11;
    private static final int PARAM_DSEE_HX_LEVEL = 12;
    private static final int PARAM_STREAM_CLASS = 13;
    private static final int PARAM_PUNCH_PCT = 14;
    private static final int PARAM_VIRTUAL_BASS_PCT = 15;
    private static final int PARAM_GEQ10_BAND_BASE = 100;

    private final SharedPreferences prefs;
    public final AudioEnginesState.RustDspState state = new AudioEnginesState.RustDspState();

    private AudioEffect fx;
    private Method mSetParamInt;
    private Method mGetParamIntArr;
    private final int[] telemetryBuf = new int[1];

    public CivicDspBridge(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        loadPrefs();
    }

    public synchronized void attach() {
        if (fx != null) return;
        try {
            Constructor<AudioEffect> ctor = AudioEffect.class.getConstructor(
                    UUID.class, UUID.class, int.class, int.class);
            fx = ctor.newInstance(EFFECT_TYPE_NULL, CIVIC_DSP_UUID, 0, 0);
            mSetParamInt = AudioEffect.class.getMethod("setParameter", int.class, int.class);
            mGetParamIntArr = AudioEffect.class.getMethod("getParameter", int.class, int[].class);
            pushAll(false);
        } catch (Throwable ignored) {
            release();
        }
    }

    public synchronized void release() {
        if (fx != null) {
            try { fx.release(); } catch (Throwable ignored) {}
            fx = null;
        }
        mSetParamInt = null;
        mGetParamIntArr = null;
    }

    public synchronized boolean isLive() {
        return fx != null;
    }

    /** Reads live AI stream telemetry `(stream_class << 8) | eff_pct` from libcivic_dsp.so. */
    public synchronized int getStreamTelemetry() {
        if (fx == null || mGetParamIntArr == null) return 0;
        try {
            telemetryBuf[0] = 0;
            Object ret = mGetParamIntArr.invoke(fx, PARAM_STREAM_CLASS, telemetryBuf);
            if (ret instanceof Integer && ((Integer) ret) >= 0) {
                return telemetryBuf[0];
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    public synchronized void pushAll(boolean persist) {
        if (persist) savePrefs();
        if (fx == null) return;
        try {
            fx.setEnabled(state.powerOn);
            setParam(PARAM_EQ_ENABLED, 0); // Flat EQ base: never stack Honda cabin VDC curve
            setParam(PARAM_SEAT_MODE, state.seatMode);
            setParam(PARAM_HEADROOM_MDB, state.getHeadroomMdb());
            setParam(PARAM_GEQ10_ENABLED, state.geqOn ? 1 : 0);
            setParam(PARAM_STAGE_WIDTH_PCT, 100);
            setParam(PARAM_BASS_MDB, 0);
            setParam(PARAM_CLARITY_MDB, 0);
            setParam(PARAM_NEURAL_SURROUND_PCT, state.getEffectiveNeuralPct());
            setParam(PARAM_HF_RESTORE_PCT, state.getEffectiveRustHfPct());
            setParam(PARAM_DSEE_HX_LEVEL, state.getEffectiveDseeLevel());
            setParam(PARAM_PUNCH_PCT, state.getEffectivePunchPct());
            setParam(PARAM_VIRTUAL_BASS_PCT, state.getEffectiveVirtualBassPct());
            for (int i = 0; i < AudioEnginesState.EQ10_COUNT; i++) {
                setParam(PARAM_GEQ10_BAND_BASE + i, Math.round(state.geq[i] * 1000.0f));
            }
        } catch (Throwable ignored) {
        }
    }

    public synchronized void pushEqBand(int band, float db, boolean persist) {
        if (band < 0 || band >= AudioEnginesState.EQ10_COUNT) return;
        state.geq[band] = DolbyState.clampDb(db);
        if (persist) savePrefs();
        if (fx != null) {
            setParam(PARAM_GEQ10_BAND_BASE + band, Math.round(state.geq[band] * 1000.0f));
        }
    }

    private void setParam(int id, int val) {
        if (mSetParamInt == null || fx == null) return;
        try {
            mSetParamInt.invoke(fx, id, val);
        } catch (Throwable ignored) {
        }
    }

    private void loadPrefs() {
        state.powerOn = prefs.getBoolean("power", true);
        state.autoFlatEqOnBoot = prefs.getBoolean("auto_flateq", true);
        state.seatMode = Math.max(0, Math.min(2, prefs.getInt("seat", AudioEnginesState.RustDspState.SEAT_BALANCED)));
        state.headroomIdx = Math.max(0, Math.min(2, prefs.getInt("hr", 0)));
        state.geqOn = prefs.getBoolean("geq_on", false);
        state.setSurroundMode(prefs.getInt("surround_mode", AudioEnginesState.SURROUND_DTS_NEURAL));
        state.setNeuralPct(prefs.getInt("neural_pct", 75));
        state.setDseeLevel(prefs.getInt("dsee_level", 12));
        state.setDseeAuto(prefs.getBoolean("dsee_auto", true));
        state.setRustHfPct(prefs.getInt("rust_hf_pct", 75));
        state.setRustHfAuto(prefs.getBoolean("rust_hf_auto", true));
        state.setPunchPct(prefs.getInt("punch_pct", 0));
        state.setVirtualBassPct(prefs.getInt("virtual_bass_pct", 0));
        state.aiDirectorAuto = prefs.getBoolean("ai_director_auto", false);
        boolean dsee = prefs.getBoolean("dsee_on", false);
        boolean rustHf = prefs.getBoolean("rust_hf_on", false);
        if (dsee) {
            state.setDseeOn(true);
        } else if (rustHf) {
            state.setRustHfOn(true);
        }
        DolbyState.decodeGeq(prefs.getString("eq", null), state.geq);
    }

    private void savePrefs() {
        prefs.edit()
                .putBoolean("power", state.powerOn)
                .putBoolean("auto_flateq", state.autoFlatEqOnBoot)
                .putInt("seat", state.seatMode)
                .putInt("hr", state.headroomIdx)
                .putBoolean("geq_on", state.geqOn)
                .putInt("surround_mode", state.surroundMode)
                .putInt("neural_pct", state.neuralPct)
                .putBoolean("dsee_on", state.dseeOn)
                .putBoolean("dsee_auto", state.dseeAuto)
                .putInt("dsee_level", state.dseeLevel)
                .putBoolean("rust_hf_on", state.rustHfOn)
                .putBoolean("rust_hf_auto", state.rustHfAuto)
                .putInt("rust_hf_pct", state.rustHfPct)
                .putInt("punch_pct", state.punchPct)
                .putInt("virtual_bass_pct", state.virtualBassPct)
                .putBoolean("ai_director_auto", state.aiDirectorAuto)
                .putString("eq", DolbyState.encodeGeq(state.geq))
                .apply();
    }
}
