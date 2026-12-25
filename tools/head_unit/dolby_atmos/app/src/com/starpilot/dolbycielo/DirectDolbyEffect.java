package com.starpilot.dolbycielo;

import android.media.audiofx.AudioEffect;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Native Android 4.2.2 (API 17) direct AudioEffect driver for Dolby Atmos (libdlbatmos_v2.so).
 * Replaces the Android 5.0+ Atmos.apk (com.atmos.DsService) completely by speaking the exact
 * decoded DAX1 wire protocol (DS_PARAM_DEFINE_PARAMS, DS_PARAM_DEFINE_SETTINGS,
 * DS_PARAM_ALL_VALUES) directly to EFFECT_DS on Session 0.
 */
public final class DirectDolbyEffect {
    private static final String TAG = "DirectDolbyEffect";

    private static final UUID EFFECT_TYPE_NULL = UUID.fromString("ec7178ec-e5e1-4432-a3f4-4657e6795210");
    private static final UUID EFFECT_DS_UUID = UUID.fromString("9d4921da-8225-4f29-aefa-39537a041337");

    public static final int DS_PARAM_DEFINE_SETTINGS = 1;
    public static final int DS_PARAM_ALL_VALUES = 2;
    public static final int DS_PARAM_DEFINE_PARAMS = 5;
    public static final int DEVICE_WIRED_HEADPHONE = 8;

    // Exact 64 AK parameter names in index order (0..63) from DsAkSettings.
    static final String[] AK_PARAMS = {
            "bver", "bndl", "ocf", "preg", "vdhe", "vspe", "dssf", "dvli",
            "dvlo", "dvle", "dvmc", "dvme", "ienb", "iebf", "ieon", "deon",
            "ngon", "geon", "genb", "gebf", "aonb", "aobf", "aobg", "aoon",
            "arnb", "arbf", "plb", "plmd", "ven", "vnnb", "vnbf", "vnbg",
            "vnbe", "vcnb", "vcbf", "vcbg", "vcbe", "ver", "pstg", "dhsb",
            "dhrg", "dssb", "dssa", "dvla", "iebt", "iea", "dea", "ded",
            "gebg", "aocc", "arbi", "arbl", "arbh", "arod", "artp", "endp",
            "mxou", "vol", "vmon", "vmb", "lcmf", "lcvd", "lcsz", "lcpt"
    };

    // Exact 42 settable parameters (254 total int16 elements) matching dlb-default.civic.xml.
    static final int[][] SETTING_SPECS = {
            {4, 1}, {5, 1}, {6, 1}, {7, 1}, {8, 1}, {9, 1}, {10, 1}, {11, 1},
            {12, 1}, {13, 20}, {14, 1}, {15, 1}, {16, 1}, {17, 1}, {18, 1}, {19, 20},
            {20, 1}, {21, 20}, {22, 42}, {23, 1}, {24, 1}, {25, 20}, {26, 1}, {27, 1},
            {39, 1}, {40, 1}, {41, 1}, {42, 1}, {43, 1}, {44, 20}, {45, 1}, {46, 1},
            {47, 1}, {48, 20}, {49, 1}, {50, 20}, {51, 20}, {52, 20}, {53, 1}, {54, 1},
            {58, 1}, {59, 1}
    };

    public static final int TOTAL_SETTING_ELEMENTS = 254;

    // 48 kHz band center frequencies and Audio Regulator tables from dlb-default.civic.xml.
    private static final short[] IEBF = {
            65, 136, 223, 332, 467, 634, 841, 1098, 1416, 1812,
            2302, 2909, 3663, 4598, 5756, 7194, 8976, 11186, 13927, 17326
    };
    private static final short[] GEBF = {
            43, 129, 215, 301, 431, 603, 775, 947, 1206, 1550,
            2067, 2756, 3618, 4651, 5685, 7063, 8958, 11025, 13781, 18777
    };
    // Full-range car cabin Audio Regulator tables (no phone-speaker -60 dB bass/air cut).
    private static final short[] ARBI = new short[20];
    private static final short[] ARBL = new short[20];
    private static final short[] ARBH = new short[20];

    // Exact raw iebt curves from dlb-default.civic.xml (Off, Open, Rich, Focused).
    private static final short[][] IEQ_TARGETS = {
            new short[20],
            {117, 133, 188, 176, 141, 149, 175, 185, 185, 200, 236, 242, 228, 213, 182, 132, 110, 68, -27, -240},
            {67, 95, 172, 163, 168, 201, 189, 242, 196, 221, 192, 186, 168, 139, 102, 57, 35, 9, -55, -235},
            {-419, -112, 75, 116, 113, 160, 165, 80, 61, 79, 98, 121, 64, 70, 44, -71, -33, -100, -238, -411}
    };

    // Per-profile Civic cabin tuning constants: {dhsb, dssb, dvla, dea}
    // Keep dssb subtle (+2.0 dB on Music) so Dolby Speaker Virtualizer blends cleanly
    // with Civic10 Rust NEON DSP's Wide Stage without phasey/heady double-widening.
    private static final short[][] PROFILE_TUNING = {
            {48, 48, 7, 7},  // 0: Movie  (+3.0 dB surround)
            {0, 32, 4, 7},   // 1: Music  (+2.0 dB natural surround, zero heady HRTF)
            {0, 32, 0, 7},   // 2: Game
            {0, 0, 4, 10},   // 3: Voice  (dry vocal clarity)
            {0, 32, 5, 7},   // 4: Custom 1
            {0, 32, 5, 7}    // 5: Custom 2
    };

    private AudioEffect fx;
    private Method mSetParamBytes;
    private boolean initialized;

    public synchronized boolean attach(DolbyState initialState) {
        if (fx != null && initialized) {
            return true;
        }
        release();
        try {
            Constructor<AudioEffect> ctor = AudioEffect.class.getConstructor(
                    UUID.class, UUID.class, int.class, int.class);
            fx = ctor.newInstance(EFFECT_TYPE_NULL, EFFECT_DS_UUID, 0, 0);
            mSetParamBytes = AudioEffect.class.getMethod("setParameter", byte[].class, byte[].class);

            int rc1 = setParam(DS_PARAM_DEFINE_PARAMS, buildDefineParamsPayload());
            int rc2 = setParam(DS_PARAM_DEFINE_SETTINGS, buildDefineSettingsPayload());
            if (rc1 != 0 || rc2 != 0) {
                Log.w(TAG, "Dolby define failed: rc1=" + rc1 + " rc2=" + rc2);
                release();
                return false;
            }
            initialized = true;
            if (initialState != null) {
                applyState(initialState);
            }
            Log.i(TAG, "Direct Dolby Atmos engine attached on Session 0 (rc1=0, rc2=0)");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Direct Dolby Atmos attach failed: " + t.getMessage());
            release();
            return false;
        }
    }

    public synchronized boolean isLive() {
        return fx != null && initialized;
    }

    public synchronized boolean applyState(DolbyState state) {
        if (!isLive() || state == null) return false;
        try {
            int rc = setParam(DS_PARAM_ALL_VALUES, buildAllValuesPayload(state));
            int enRc = fx.setEnabled(state.powerOn);
            return rc == 0 && enRc == 0;
        } catch (Throwable t) {
            Log.w(TAG, "applyState failed: " + t.getMessage());
            return false;
        }
    }

    public synchronized boolean setPower(boolean on) {
        if (!isLive()) return false;
        try {
            return fx.setEnabled(on) == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    public synchronized void release() {
        initialized = false;
        if (fx != null) {
            try {
                fx.release();
            } catch (Throwable ignored) {
            }
            fx = null;
        }
        mSetParamBytes = null;
    }

    private int setParam(int paramId, byte[] value) {
        if (fx == null || mSetParamBytes == null || value == null) return -1;
        try {
            byte[] p = intToLeBytes(paramId);
            Object r = mSetParamBytes.invoke(fx, p, value);
            return (r instanceof Integer) ? ((Integer) r).intValue() : -1;
        } catch (Throwable t) {
            Log.w(TAG, "setParam(" + paramId + ") exception: " + t.getMessage());
            return -1;
        }
    }

    public static byte[] intToLeBytes(int v) {
        return new byte[]{
                (byte) (v & 0xff),
                (byte) ((v >>> 8) & 0xff),
                (byte) ((v >>> 16) & 0xff),
                (byte) ((v >>> 24) & 0xff)
        };
    }

    public static byte[] buildDefineParamsPayload() {
        byte[] out = new byte[2 + AK_PARAMS.length * 4];
        int off = putLe16(out, 0, AK_PARAMS.length);
        for (int i = 0; i < AK_PARAMS.length; i++) {
            String name = AK_PARAMS[i];
            int len = name.length();
            for (int j = 0; j < 4; j++) {
                out[off++] = (j < len) ? (byte) (name.charAt(j) & 0x7f) : 0;
            }
        }
        return out;
    }

    public static byte[] buildDefineSettingsPayload() {
        byte[] out = new byte[2 + TOTAL_SETTING_ELEMENTS * 3];
        int off = putLe16(out, 0, TOTAL_SETTING_ELEMENTS);
        for (int i = 0; i < SETTING_SPECS.length; i++) {
            byte paramIdx = (byte) SETTING_SPECS[i][0];
            int count = SETTING_SPECS[i][1];
            for (int k = 0; k < count; k++) {
                out[off++] = paramIdx;
                off = putLe16(out, off, k);
            }
        }
        return out;
    }

    public static byte[] buildAllValuesPayload(DolbyState state) {
        int prof = DolbyState.clampProfile(state.selectedProfile);
        DolbyState.ProfileData pd = state.profiles[prof];
        short[] tune = PROFILE_TUNING[prof];
        short[] iebt = IEQ_TARGETS[DolbyState.clampIeq(pd.ieqPreset)];

        short[] vals = new short[TOTAL_SETTING_ELEMENTS];
        int vi = 0;
        vals[vi++] = 0;                                         // vdhe (0 = no headphone HRTF "heady" phasey crossfeed on car speakers)
        vals[vi++] = (short) (pd.surroundOn ? 1 : 0);           // vspe (Speaker Virtualizer above dssf=200 Hz)
        vals[vi++] = 200;                                       // dssf
        vals[vi++] = -320;                                      // dvli
        vals[vi++] = -320;                                      // dvlo
        vals[vi++] = (short) (pd.levelerOn ? 1 : 0);            // dvle
        vals[vi++] = 0;                                         // dvmc
        vals[vi++] = 0;                                         // dvme
        vals[vi++] = 20;                                        // ienb
        for (int k = 0; k < 20; k++) vals[vi++] = IEBF[k];      // iebf
        vals[vi++] = (short) (pd.ieqPreset != DolbyState.IEQ_OFF ? 1 : 0); // ieon
        vals[vi++] = (short) (pd.dialogueOn ? 1 : 0);           // deon
        vals[vi++] = 2;                                         // ngon
        vals[vi++] = (short) (pd.geqOn ? 1 : 0);                // geon
        vals[vi++] = 20;                                        // genb
        for (int k = 0; k < 20; k++) vals[vi++] = GEBF[k];      // gebf
        vals[vi++] = 20;                                        // aonb
        for (int k = 0; k < 20; k++) vals[vi++] = GEBF[k];      // aobf
        for (int k = 0; k < 42; k++) vals[vi++] = 0;            // aobg
        vals[vi++] = 0;                                         // aoon
        vals[vi++] = 20;                                        // arnb
        for (int k = 0; k < 20; k++) vals[vi++] = GEBF[k];      // arbf
        vals[vi++] = 0;                                         // plb
        vals[vi++] = 1;                                         // plmd (1 = Peak Limiter only; disables phone-speaker Audio Regulator bass cut)
        vals[vi++] = tune[0];                                   // dhsb
        vals[vi++] = 0;                                         // dhrg
        vals[vi++] = tune[1];                                   // dssb (+2.0 dB natural surround)
        vals[vi++] = 15;                                        // dssa (natural cabin speaker angle)
        vals[vi++] = tune[2];                                   // dvla
        for (int k = 0; k < 20; k++) vals[vi++] = iebt[k];      // iebt
        vals[vi++] = 10;                                        // iea
        vals[vi++] = tune[3];                                   // dea
        vals[vi++] = 0;                                         // ded
        for (int k = 0; k < 20; k++) {                          // gebg (1/16 dB units)
            int q16 = Math.round(DolbyState.clampDb(pd.geq[k]) * 16.0f);
            if (q16 < -192) q16 = -192;
            if (q16 > 192) q16 = 192;
            vals[vi++] = (short) q16;
        }
        vals[vi++] = 2;                                         // aocc
        for (int k = 0; k < 20; k++) vals[vi++] = ARBI[k];      // arbi
        for (int k = 0; k < 20; k++) vals[vi++] = ARBL[k];      // arbl
        for (int k = 0; k < 20; k++) vals[vi++] = ARBH[k];      // arbh
        vals[vi++] = 0;                                         // arod
        vals[vi++] = 15;                                        // artp
        vals[vi++] = 0;                                         // vmon
        vals[vi++] = 144;                                       // vmb

        byte[] out = new byte[2 + 4 + TOTAL_SETTING_ELEMENTS * 2];
        int off = putLe16(out, 0, 1); // numDevices = 1
        off = putLe32(out, off, DEVICE_WIRED_HEADPHONE);
        for (int i = 0; i < TOTAL_SETTING_ELEMENTS; i++) {
            off = putLe16(out, off, vals[i]);
        }
        return out;
    }

    private static int putLe16(byte[] b, int off, int v) {
        b[off++] = (byte) (v & 0xff);
        b[off++] = (byte) ((v >>> 8) & 0xff);
        return off;
    }

    private static int putLe32(byte[] b, int off, int v) {
        b[off++] = (byte) (v & 0xff);
        b[off++] = (byte) ((v >>> 8) & 0xff);
        b[off++] = (byte) ((v >>> 16) & 0xff);
        b[off++] = (byte) ((v >>> 24) & 0xff);
        return off;
    }
}
