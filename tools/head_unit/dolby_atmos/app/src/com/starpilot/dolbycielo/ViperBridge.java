package com.starpilot.dolbycielo;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.audiofx.AudioEffect;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Option A: Direct AudioEffect controller for ViPER4Android FX (libv4a_fx_ics.so).
 * Parameter IDs verified directly from ViPER4Android_FX_v2505.apk DEX.
 * Uses reflection for @hide AudioEffect constructor/setParameter so it compiles on SDK 17
 * and falls back seamlessly to SharedPreferences Preview mode when libv4a_fx_ics.so is absent.
 */
public final class ViperBridge {
    private static final String PREFS = "cielo_viper_fx";
    private static final UUID EFFECT_TYPE_NULL = UUID.fromString("ec7178ec-e5e1-4432-a3f4-4657e6795210");
    private static final UUID V4A_FX_UUID = UUID.fromString("41d3c987-e6cf-11e3-a88a-11aba5d5c51b");
    private static final String KERNEL_DIR = "/sdcard/ViPER4Android/Kernel";

    // Exact V4A FX v2.5.0.5 parameter IDs (DEX verified)
    private static final int PARAM_FX_TYPE = 0x00009003;           // 1 = headphone/global, 2 = speaker
    private static final int PARAM_CONVOLVER_EN = 0x00010002;
    private static final int PARAM_CONVOLVER_PREP = 0x00010004;
    private static final int PARAM_CONVOLVER_CHUNK = 0x00010005;
    private static final int PARAM_CONVOLVER_COMMIT = 0x00010006;
    private static final int PARAM_CONVOLVER_CROSS = 0x00010007;
    private static final int PARAM_FIREQ_EN = 0x0001000f;
    private static final int PARAM_FIREQ_BAND = 0x00010010;
    private static final int PARAM_SURROUND_EN = 0x00010011;
    private static final int PARAM_SURROUND_COEFF = 0x00010012;
    private static final int PARAM_SURROUND_MID = 0x00010013;
    private static final int PARAM_SURROUND_DEPTH = 0x00010014;
    private static final int PARAM_BASS_EN = 0x00010026;
    private static final int PARAM_BASS_MODE = 0x00010028;
    private static final int PARAM_BASS_GAIN = 0x00010029;
    private static final int PARAM_CLARITY_EN = 0x0001002a;
    private static final int PARAM_CLARITY_GAIN = 0x0001002c;
    private static final int PARAM_OUT_VOL = 0x00010033;
    private static final int PARAM_SPK_EN = 0x0001003b;

    private final SharedPreferences prefs;
    public final AudioEnginesState.ViperState state = new AudioEnginesState.ViperState();
    public final List<String> kernels = new ArrayList<String>();

    private final Object fxLock = new Object();
    private AudioEffect fx;
    private Method mSetParamInt;
    private Method mSetParamBytes;

    public ViperBridge(Context ctx) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        scanKernels();
        loadPrefs();
    }

    public void attach() {
        if (fx != null) return;
        try {
            Constructor<AudioEffect> ctor = AudioEffect.class.getConstructor(
                    UUID.class, UUID.class, int.class, int.class);
            fx = ctor.newInstance(EFFECT_TYPE_NULL, V4A_FX_UUID, 0, 0);
            mSetParamInt = AudioEffect.class.getMethod("setParameter", int.class, int.class);
            mSetParamBytes = AudioEffect.class.getMethod("setParameter", byte[].class, byte[].class);
            pushAll(false);
        } catch (Throwable ignored) {
            release();
        }
    }

    public void release() {
        synchronized (fxLock) {
            if (fx != null) {
                try { fx.release(); } catch (Throwable ignored) {}
                fx = null;
            }
            mSetParamInt = null;
            mSetParamBytes = null;
        }
    }

    public boolean isLive() {
        return fx != null;
    }

    public void scanKernels() {
        kernels.clear();
        File dir = new File(KERNEL_DIR);
        if (dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    String n = files[i].getName();
                    if (n.endsWith(".irs") || n.endsWith(".wav")) {
                        kernels.add(n);
                    }
                }
            }
        }
        if (kernels.isEmpty()) {
            for (int i = 0; i < AudioEnginesState.ViperState.DEFAULT_KERNELS.length; i++) {
                kernels.add(AudioEnginesState.ViperState.DEFAULT_KERNELS[i]);
            }
        }
    }

    public void cycleKernel() {
        int idx = kernels.indexOf(state.kernelName);
        idx = (idx + 1) % kernels.size();
        state.kernelName = kernels.get(idx);
        savePrefs();
        if (isLive() && state.convolverOn) {
            uploadKernelIfPresent(state.kernelName);
            setParam(PARAM_CONVOLVER_CROSS, state.crossChannel);
        }
    }

    public void pushAll(boolean persist) {
        if (persist) savePrefs();
        if (!isLive()) return;
        try {
            fx.setEnabled(state.powerOn);
            setParam(PARAM_FX_TYPE, 1);
            setParam(PARAM_SPK_EN, 0);
            setParam(PARAM_FIREQ_EN, state.firEqOn ? 1 : 0);
            for (int i = 0; i < AudioEnginesState.EQ10_COUNT; i++) {
                setBand(i, state.firEq[i]);
            }
            setParam(PARAM_CONVOLVER_EN, state.convolverOn ? 1 : 0);
            setParam(PARAM_CONVOLVER_CROSS, state.crossChannel);
            if (state.convolverOn) uploadKernelIfPresent(state.kernelName);
            setParam(PARAM_BASS_EN, state.bassOn ? 1 : 0);
            setParam(PARAM_BASS_MODE, state.bassMode);
            setParam(PARAM_BASS_GAIN, state.bassDb * 50);
            setParam(PARAM_CLARITY_EN, state.clarityOn ? 1 : 0);
            setParam(PARAM_CLARITY_GAIN, state.clarityDb * 50);
            setParam(PARAM_SURROUND_EN, state.surroundOn ? 1 : 0);
            setParam(PARAM_SURROUND_COEFF, 150);
            setParam(PARAM_SURROUND_MID, 150);
            setParam(PARAM_SURROUND_DEPTH, state.surroundDepth * 100);
            setParam(PARAM_OUT_VOL, state.getOutVolPct());
        } catch (Throwable ignored) {
        }
    }

    public void pushEqBand(int band, float db, boolean persist) {
        state.firEq[band] = DolbyState.clampDb(db);
        if (persist) savePrefs();
        if (isLive()) setBand(band, state.firEq[band]);
    }

    private void setBand(int band, float db) {
        if (mSetParamBytes == null) return;
        try {
            byte[] p = leInt(PARAM_FIREQ_BAND);
            byte[] v = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(band)
                    .putInt(Math.round(db * 100.0f))
                    .array();
            mSetParamBytes.invoke(fx, p, v);
        } catch (Throwable ignored) {
        }
    }

    private void setParam(int id, int val) {
        if (mSetParamInt == null) return;
        try {
            mSetParamInt.invoke(fx, id, val);
        } catch (Throwable ignored) {
        }
    }

    private void uploadKernelIfPresent(final String name) {
        final File f = new File(KERNEL_DIR, name);
        if (!f.isFile() || f.length() < 44 || f.length() > 1024 * 1024 || mSetParamBytes == null) {
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                FileInputStream fis = null;
                try {
                    fis = new FileInputStream(f);
                    byte[] raw = new byte[(int) f.length()];
                    int off = 0;
                    while (off < raw.length) {
                        int r = fis.read(raw, off, raw.length - off);
                        if (r <= 0) break;
                        off += r;
                    }
                    if (off < 44) return;
                    synchronized (fxLock) {
                        if (fx == null || mSetParamBytes == null) return;
                        mSetParamBytes.invoke(fx, leInt(PARAM_CONVOLVER_PREP), leInt(off));
                        int chunkSz = 4096;
                        for (int pos = 0; pos < off; pos += chunkSz) {
                            int len = Math.min(chunkSz, off - pos);
                            byte[] chunk = new byte[4 + len];
                            System.arraycopy(leInt(len), 0, chunk, 0, 4);
                            System.arraycopy(raw, pos, chunk, 4, len);
                            mSetParamBytes.invoke(fx, leInt(PARAM_CONVOLVER_CHUNK), chunk);
                        }
                        mSetParamBytes.invoke(fx, leInt(PARAM_CONVOLVER_COMMIT), leInt(1));
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (fis != null) try { fis.close(); } catch (Throwable ignored) {}
                }
            }
        }, "v4a-irs-upload").start();
    }

    private static byte[] leInt(int v) {
        return new byte[]{
                (byte) (v & 0xFF),
                (byte) ((v >>> 8) & 0xFF),
                (byte) ((v >>> 16) & 0xFF),
                (byte) ((v >>> 24) & 0xFF)
        };
    }

    private void loadPrefs() {
        state.powerOn = prefs.getBoolean("power", false);
        state.applyPreset(prefs.getInt("preset", 0));
        state.convolverOn = prefs.getBoolean("conv_on", state.convolverOn);
        state.kernelName = prefs.getString("kernel", state.kernelName);
        state.crossChannel = Math.max(0, Math.min(50, prefs.getInt("cross", state.crossChannel)));
        state.firEqOn = prefs.getBoolean("eq_on", state.firEqOn);
        state.bassOn = prefs.getBoolean("bass_on", state.bassOn);
        state.clarityOn = prefs.getBoolean("clr_on", state.clarityOn);
        state.surroundOn = prefs.getBoolean("sur_on", state.surroundOn);
        state.headroomIdx = Math.max(0, Math.min(2, prefs.getInt("hr", state.headroomIdx)));
        DolbyState.decodeGeq(prefs.getString("eq", null), state.firEq);
    }

    private void savePrefs() {
        prefs.edit()
                .putBoolean("power", state.powerOn)
                .putInt("preset", state.presetIdx)
                .putBoolean("conv_on", state.convolverOn)
                .putString("kernel", state.kernelName)
                .putInt("cross", state.crossChannel)
                .putBoolean("eq_on", state.firEqOn)
                .putBoolean("bass_on", state.bassOn)
                .putBoolean("clr_on", state.clarityOn)
                .putBoolean("sur_on", state.surroundOn)
                .putInt("hr", state.headroomIdx)
                .putString("eq", DolbyState.encodeGeq(state.firEq))
                .apply();
    }
}
