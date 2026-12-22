package com.starpilot.dolbycielo;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.audiofx.AudioEffect;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Option B: Direct AudioEffect controller for our pure-Rust #![no_std] libcivic_dsp.so.
 * Exact PARAM_* IDs matched to tools/head_unit/civic_dsp_rs/src/lib.rs.
 * Falls back cleanly to SharedPreferences Preview mode when libcivic_dsp.so is absent.
 */
public final class CivicDspBridge {
    private static final String PREFS = "cielo_rust_dsp";
    private static final UUID EFFECT_TYPE_NULL = UUID.fromString("ec7178ec-e5e1-4432-a3f4-4657e6795210");
    private static final UUID CIVIC_DSP_UUID = UUID.fromString("9c4d10c0-4800-4a17-b100-00c171cd5001");

    private static final int PARAM_EQ_ENABLED = 1;
    private static final int PARAM_HEADROOM_MDB = 4;
    private static final int PARAM_SEAT_MODE = 5;
    private static final int PARAM_GEQ10_ENABLED = 6;
    private static final int PARAM_STAGE_WIDTH_PCT = 7;
    private static final int PARAM_BASS_MDB = 8;
    private static final int PARAM_CLARITY_MDB = 9;
    private static final int PARAM_GEQ10_BAND_BASE = 100;

    private final SharedPreferences prefs;
    public final AudioEnginesState.RustDspState state = new AudioEnginesState.RustDspState();

    private AudioEffect fx;
    private Method mSetParamInt;

    public CivicDspBridge(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        loadPrefs();
    }

    public void attach() {
        if (fx != null) return;
        try {
            Constructor<AudioEffect> ctor = AudioEffect.class.getConstructor(
                    UUID.class, UUID.class, int.class, int.class);
            fx = ctor.newInstance(EFFECT_TYPE_NULL, CIVIC_DSP_UUID, 0, 0);
            mSetParamInt = AudioEffect.class.getMethod("setParameter", int.class, int.class);
            pushAll(false);
        } catch (Throwable ignored) {
            release();
        }
    }

    public void release() {
        if (fx != null) {
            try { fx.release(); } catch (Throwable ignored) {}
            fx = null;
        }
        mSetParamInt = null;
    }

    public boolean isLive() {
        return fx != null;
    }

    public void pushAll(boolean persist) {
        if (persist) savePrefs();
        if (!isLive()) return;
        try {
            fx.setEnabled(state.powerOn);
            setParam(PARAM_EQ_ENABLED, state.cabinEqOn ? 1 : 0);
            setParam(PARAM_SEAT_MODE, state.seatMode);
            setParam(PARAM_HEADROOM_MDB, state.getHeadroomMdb());
            setParam(PARAM_GEQ10_ENABLED, state.geqOn ? 1 : 0);
            setParam(PARAM_STAGE_WIDTH_PCT, state.wideStageOn ? state.stageWidthPct : 100);
            setParam(PARAM_BASS_MDB, state.subAirOn ? state.bassMdb : 0);
            setParam(PARAM_CLARITY_MDB, state.subAirOn ? state.clarityMdb : 0);
            for (int i = 0; i < AudioEnginesState.EQ10_COUNT; i++) {
                setParam(PARAM_GEQ10_BAND_BASE + i, Math.round(state.geq[i] * 1000.0f));
            }
        } catch (Throwable ignored) {
        }
    }

    public void pushEqBand(int band, float db, boolean persist) {
        state.geq[band] = DolbyState.clampDb(db);
        if (persist) savePrefs();
        if (isLive()) setParam(PARAM_GEQ10_BAND_BASE + band, Math.round(state.geq[band] * 1000.0f));
    }

    private void setParam(int id, int val) {
        if (mSetParamInt == null) return;
        try {
            mSetParamInt.invoke(fx, id, val);
        } catch (Throwable ignored) {
        }
    }

    private void loadPrefs() {
        state.powerOn = prefs.getBoolean("power", true);
        state.applyPreset(prefs.getInt("preset", 0));
        state.seatMode = Math.max(0, Math.min(2, prefs.getInt("seat", state.seatMode)));
        state.cabinEqOn = prefs.getBoolean("cabin", state.cabinEqOn);
        state.headroomIdx = Math.max(0, Math.min(2, prefs.getInt("hr", state.headroomIdx)));
        state.geqOn = prefs.getBoolean("geq_on", state.geqOn);
        state.wideStageOn = prefs.getBoolean("stage_on", state.wideStageOn);
        state.subAirOn = prefs.getBoolean("subair_on", state.subAirOn);
        DolbyState.decodeGeq(prefs.getString("eq", null), state.geq);
    }

    private void savePrefs() {
        prefs.edit()
                .putBoolean("power", state.powerOn)
                .putInt("preset", state.presetIdx)
                .putInt("seat", state.seatMode)
                .putBoolean("cabin", state.cabinEqOn)
                .putInt("hr", state.headroomIdx)
                .putBoolean("geq_on", state.geqOn)
                .putBoolean("stage_on", state.wideStageOn)
                .putBoolean("subair_on", state.subAirOn)
                .putString("eq", DolbyState.encodeGeq(state.geq))
                .apply();
    }
}
