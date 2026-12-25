package com.starpilot.dolbycielo;

/**
 * Pure Java state/model for Dolby Cielo (no Android dependencies — unit tested on host JVM).
 * Matches dlb-default.civic.xml (48 kHz, 20 bands, 6 profiles, 4 IEQ presets).
 */
public final class DolbyState {
    public static final int PROFILE_COUNT = 6;
    public static final int BAND_COUNT = 20;
    public static final float MIN_DB = -12.0f;
    public static final float MAX_DB = 12.0f;

    public static final int IEQ_OFF = 0;
    public static final int IEQ_OPEN = 1;
    public static final int IEQ_RICH = 2;
    public static final int IEQ_FOCUSED = 3;

    public static final String[] PROFILE_NAMES = {
            "Movie", "Music", "Game", "Voice", "Custom 1", "Custom 2"
    };

    public static final String[] IEQ_NAMES = {
            "Off", "Open", "Rich", "Focused"
    };

    // Exact gebf band center frequencies from dlb-default.civic.xml (Hz).
    public static final int[] DEFAULT_BAND_FREQS = {
            43, 129, 215, 301, 431, 603, 775, 947, 1206, 1550,
            2067, 2756, 3618, 4651, 5685, 7063, 8958, 11025, 13781, 18777
    };

    // Exact iebt arrays from dlb-default.civic.xml scaled for -12..+12 dB visual guide curve.
    private static final int[][] IEQ_RAW = {
            new int[BAND_COUNT],
            {117, 133, 188, 176, 141, 149, 175, 185, 185, 200, 236, 242, 228, 213, 182, 132, 110, 68, -27, -240},
            {67, 95, 172, 163, 168, 201, 189, 242, 196, 221, 192, 186, 168, 139, 102, 57, 35, 9, -55, -235},
            {-419, -112, 75, 116, 113, 160, 165, 80, 61, 79, 98, 121, 64, 70, 44, -71, -33, -100, -238, -411}
    };

    public static final class ProfileData {
        public boolean geqOn;
        public boolean dialogueOn;
        public boolean levelerOn;
        public boolean surroundOn;
        public int ieqPreset;
        public final float[] geq = new float[BAND_COUNT];
    }

    public boolean powerOn = true;
    public int selectedProfile = 1; // Music default
    public final ProfileData[] profiles = new ProfileData[PROFILE_COUNT];

    public DolbyState() {
        for (int i = 0; i < PROFILE_COUNT; i++) {
            profiles[i] = defaultProfile(i);
        }
    }

    public static ProfileData defaultProfile(int index) {
        ProfileData p = new ProfileData();
        p.geqOn = false;
        p.levelerOn = false; // OFF by default for Civic amp headroom
        switch (index) {
            case 0: // Movie
                p.dialogueOn = true;
                p.surroundOn = true;
                p.ieqPreset = IEQ_OFF;
                break;
            case 1: // Music (Flat EQ base: IEQ off unless opted in)
                p.dialogueOn = false;
                p.surroundOn = true;
                p.ieqPreset = IEQ_OFF;
                break;
            case 2: // Game
                p.dialogueOn = false;
                p.surroundOn = true;
                p.ieqPreset = IEQ_OFF;
                break;
            case 3: // Voice
                p.dialogueOn = true;
                p.surroundOn = false;
                p.ieqPreset = IEQ_OFF;
                break;
            default: // Custom 1, Custom 2
                p.dialogueOn = false;
                p.surroundOn = true;
                p.ieqPreset = IEQ_OFF;
                break;
        }
        return p;
    }

    public ProfileData current() {
        return profiles[clampProfile(selectedProfile)];
    }

    public void resetCurrentProfile() {
        int idx = clampProfile(selectedProfile);
        profiles[idx] = defaultProfile(idx);
    }

    public static int clampProfile(int profile) {
        if (profile < 0) return 0;
        if (profile >= PROFILE_COUNT) return PROFILE_COUNT - 1;
        return profile;
    }

    public static int clampIeq(int preset) {
        if (preset < IEQ_OFF) return IEQ_OFF;
        if (preset > IEQ_FOCUSED) return IEQ_FOCUSED;
        return preset;
    }

    public static float clampDb(float db) {
        if (Float.isNaN(db) || Float.isInfinite(db)) return 0.0f;
        if (db < MIN_DB) return MIN_DB;
        if (db > MAX_DB) return MAX_DB;
        // Snap cleanly to 0.1 dB increments to avoid float jitter.
        return Math.round(db * 10.0f) / 10.0f;
    }

    /** Returns IEQ reference curve in dB (scaled for -12..+12 dB display). */
    public static float[] getIeqCurveDb(int preset) {
        int[] raw = IEQ_RAW[clampIeq(preset)];
        float[] out = new float[BAND_COUNT];
        for (int i = 0; i < BAND_COUNT; i++) {
            out[i] = clampDb(raw[i] / 32.0f);
        }
        return out;
    }

    public static String formatFreq(int hz) {
        if (hz >= 1000) {
            float k = hz / 1000.0f;
            if (Math.abs(k - Math.round(k)) < 0.05f) {
                return Math.round(k) + "k";
            }
            return (Math.round(k * 10.0f) / 10.0f) + "k";
        }
        return String.valueOf(hz);
    }

    public static String formatDb(float db) {
        float v = clampDb(db);
        if (Math.abs(v) < 0.05f) return "0.0 dB";
        return (v > 0 ? "+" : "") + v + " dB";
    }

    public static String encodeGeq(float[] gains) {
        StringBuilder sb = new StringBuilder(gains.length * 6);
        for (int i = 0; i < gains.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(clampDb(gains[i]));
        }
        return sb.toString();
    }

    public static void decodeGeq(String csv, float[] out) {
        if (csv == null || csv.length() == 0) return;
        String[] parts = csv.split(",");
        int n = Math.min(parts.length, out.length);
        for (int i = 0; i < n; i++) {
            try {
                out[i] = clampDb(Float.parseFloat(parts[i].trim()));
            } catch (NumberFormatException ignored) {
                out[i] = 0.0f;
            }
        }
    }
}
