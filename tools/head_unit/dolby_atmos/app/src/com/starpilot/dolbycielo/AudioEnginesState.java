package com.starpilot.dolbycielo;

/**
 * Pure Java state models for Dolby Cielo v3.0:
 *   - Tiny AI Audio Director (4.4 KB MLP Auto AI + Quick Genre Profiles + Punch & Virtual Sub-Bass)
 *   - Flat EQ Base (Honda MY16ADA sub-CPU mode 6)
 *   - Surround System on top of Flat EQ (Off / Dolby Atmos / DTS Neural Surround)
 *   - Unified High-Frequency Restoration (Off / Sony DSEE HX 1x / Clean-Room Rust HF)
 * No Android dependencies — unit tested on host JVM.
 */
public final class AudioEnginesState {
    public static final int EQ10_COUNT = 10;
    public static final int[] EQ10_FREQS = {
            31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000
    };

    public static final int SURROUND_OFF = 0;
    public static final int SURROUND_DOLBY = 1;
    public static final int SURROUND_DTS_NEURAL = 2;

    public static final String[] SURROUND_NAMES = {
            "Off (Flat)", "Dolby Atmos", "DTS Neural"
    };

    public static final int[] NEURAL_PRESET_PCTS = {25, 50, 75, 100};
    public static final String[] NEURAL_PRESET_NAMES = {"Subtle", "Balanced", "Studio", "Wide"};

    public static final int DSEE_LEVEL_AUTO = 1;
    public static final int[] DSEE_LEVELS = {14, 12, 10, 8};
    public static final String[] DSEE_LEVEL_NAMES = {"Mild", "Standard", "Strong", "Max"};
    public static final String[] DSEE_LEVEL_DESCS = {
            "256-320 kbps · Gentle air",
            "Recommended · 128-192 kbps",
            "Heavily compressed streams",
            "Maximum upper-band lift"
    };

    public static final int RUST_HF_AUTO = 101;
    public static final int[] RUST_HF_PCTS = {25, 50, 75, 100};
    public static final String[] RUST_HF_NAMES = {"Subtle", "Natural", "Studio", "Crisp"};
    public static final String[] RUST_HF_DESCS = {
            "Gentle top-end sheen",
            "Balanced daily listening",
            "Recommended · Crisp air",
            "Maximum harmonic detail"
    };

    public static final int[] LIVELINESS_PCTS = {0, 25, 50, 75};
    public static final String[] LIVELINESS_LABELS = {"Off", "25%", "50%", "75%"};

    public static final int HF_MODE_OFF = 0;
    public static final int HF_MODE_DSEE = 1;
    public static final int HF_MODE_RUST = 2;
    public static final String[] HF_MODE_NAMES = {"Off", "Sony DSEE HX", "Rust HF"};

    public static final int PROFILE_AUTO_AI = 0;
    public static final int PROFILE_EDM_TECHNO = 1;
    public static final int PROFILE_RNB_POP = 2;
    public static final int PROFILE_VOICE_POD = 3;
    public static final String[] QUICK_PROFILE_NAMES = {
            "Auto AI", "EDM / Techno", "R&B / Pop", "Voice / Pod"
    };
    public static final String[] QUICK_PROFILE_DESCS = {
            "Adaptive 4.4 KB MLP",
            "Punch 50% · Sub 25%",
            "Punch 25% · Sub 50%",
            "Pure vocal clarity"
    };

    public static int nearestLivelinessIndex(int pct) {
        int bestIdx = 0;
        int bestDist = Math.abs(pct - LIVELINESS_PCTS[0]);
        for (int i = 1; i < LIVELINESS_PCTS.length; i++) {
            int d = Math.abs(pct - LIVELINESS_PCTS[i]);
            if (d < bestDist) {
                bestDist = d;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    public static final int STREAM_IDLE = 0;
    public static final int STREAM_SPEECH = 1;
    public static final int STREAM_HIRES = 2;
    public static final int STREAM_HIGH_LOSSY = 3;
    public static final int STREAM_STD_LOSSY = 4;
    public static final int STREAM_HEAVY_LOSSY = 5;

    public static String formatStreamTelemetry(int packed) {
        int cls = (packed >>> 8) & 0xFF;
        int pct = Math.max(0, Math.min(100, packed & 0xFF));
        switch (cls) {
            case STREAM_SPEECH:
                return "AI: Speech / Podcast · Bypass (" + pct + "%)";
            case STREAM_HIRES:
                return "AI: Hi-Res / Lossless · Gentle (" + pct + "%)";
            case STREAM_HIGH_LOSSY:
                return "AI: High-Bitrate Stream · " + pct + "%";
            case STREAM_STD_LOSSY:
                return "AI: Lossy Stream · " + pct + "%";
            case STREAM_HEAVY_LOSSY:
                return "AI: Heavy Lossy · Max (" + pct + "%)";
            default:
                return "AI: Listening for audio...";
        }
    }

    public static String formatStreamClassShort(int packed) {
        int cls = (packed >>> 8) & 0xFF;
        switch (cls) {
            case STREAM_SPEECH: return "SPEECH / PODCAST";
            case STREAM_HIRES: return "HI-RES LOSSLESS";
            case STREAM_HIGH_LOSSY: return "HIGH-BITRATE";
            case STREAM_STD_LOSSY: return "LOSSY STREAM";
            case STREAM_HEAVY_LOSSY: return "HEAVY LOSSY";
            default: return "LISTENING";
        }
    }

    public static int unpackTelemetryPct(int packed) {
        return Math.max(0, Math.min(100, packed & 0xFF));
    }

    public static final class RustDspState {
        public static final int SEAT_BALANCED = 0;
        public static final int SEAT_DRIVER = 1;
        public static final int SEAT_PASSENGER = 2;

        public static final String[] SEAT_NAMES = {"Balanced", "Driver", "Pass."};
        public static final int[] SEAT_MODES = {SEAT_BALANCED, SEAT_DRIVER, SEAT_PASSENGER};

        // Master power for the Rust AudioFlinger DSP engine
        public boolean powerOn = true;

        // Base Foundation: Flat EQ (Honda sub-CPU mode 6)
        public boolean autoFlatEqOnBoot = true;
        public int seatMode = SEAT_BALANCED;
        public int headroomIdx = 0;       // 0=0dB, 1=-2dB, 2=-3dB
        public boolean geqOn = false;     // Optional 10-band fine-tune EQ (flat by default)
        public final float[] geq = new float[EQ10_COUNT];

        // Surround System layered on top of Flat EQ (mutually exclusive: Off / Dolby / DTS Neural)
        public int surroundMode = SURROUND_DTS_NEURAL;
        public int neuralPct = 75;

        // High-Frequency Restoration (mutually exclusive: Sony DSEE HX vs Clean-Room Rust HF)
        public boolean dseeOn = false;
        public boolean dseeAuto = true;
        public int dseeLevel = 12; // 8..15 (manual Sony F76 level when dseeAuto is false)
        public boolean rustHfOn = false;
        public boolean rustHfAuto = true;
        public int rustHfPct = 75; // 0..100 (manual intensity when rustHfAuto is false)

        // Full-Spectrum Liveliness (Dynamic Punch transient shaper + Psychoacoustic Virtual Sub-Bass)
        public boolean aiDirectorAuto = false; // Master AI Director mode (coordinates HF + Punch + Sub-Bass)
        public int punchPct = 0;       // 0..100
        public int virtualBassPct = 0; // 0..100

        public RustDspState() {
            resetToFlatBase();
        }

        public void resetToFlatBase() {
            seatMode = SEAT_BALANCED;
            headroomIdx = 0;
            geqOn = false;
            aiDirectorAuto = false;
            punchPct = 0;
            virtualBassPct = 0;
            for (int i = 0; i < EQ10_COUNT; i++) {
                geq[i] = 0.0f;
            }
        }

        public int getHfMode() {
            if (dseeOn) return HF_MODE_DSEE;
            if (rustHfOn) return HF_MODE_RUST;
            return HF_MODE_OFF;
        }

        public void setHfMode(int mode) {
            if (mode == HF_MODE_DSEE) {
                setDseeOn(true);
            } else if (mode == HF_MODE_RUST) {
                setRustHfOn(true);
            } else {
                dseeOn = false;
                rustHfOn = false;
                aiDirectorAuto = false;
            }
        }

        public void setAiDirectorAuto(boolean auto) {
            aiDirectorAuto = auto;
            if (auto) {
                // Ensure an AI-adaptive HF engine is active when turning on AI Director
                if (dseeOn) {
                    dseeAuto = true;
                } else {
                    setRustHfOn(true);
                    rustHfAuto = true;
                }
                if (punchPct == 0) punchPct = 25;
                if (virtualBassPct == 0) virtualBassPct = 25;
            }
        }

        public void applyQuickProfile(int profile) {
            switch (profile) {
                case PROFILE_AUTO_AI:
                    setAiDirectorAuto(true);
                    punchPct = 25;
                    virtualBassPct = 25;
                    break;
                case PROFILE_EDM_TECHNO:
                    aiDirectorAuto = false;
                    punchPct = 50;
                    virtualBassPct = 25;
                    if (!dseeOn && !rustHfOn) {
                        setRustHfOn(true);
                        rustHfAuto = true;
                    }
                    break;
                case PROFILE_RNB_POP:
                    aiDirectorAuto = false;
                    punchPct = 25;
                    virtualBassPct = 50;
                    if (!dseeOn && !rustHfOn) {
                        setRustHfOn(true);
                        rustHfAuto = true;
                    }
                    break;
                case PROFILE_VOICE_POD:
                    aiDirectorAuto = false;
                    punchPct = 0;
                    virtualBassPct = 0;
                    setHfMode(HF_MODE_OFF);
                    break;
                default:
                    break;
            }
        }

        public int getActiveQuickProfile() {
            if (aiDirectorAuto) return PROFILE_AUTO_AI;
            if (punchPct == 50 && virtualBassPct == 25 && (dseeOn || rustHfOn)) return PROFILE_EDM_TECHNO;
            if (punchPct == 25 && virtualBassPct == 50 && (dseeOn || rustHfOn)) return PROFILE_RNB_POP;
            if (punchPct == 0 && virtualBassPct == 0 && !dseeOn && !rustHfOn) return PROFILE_VOICE_POD;
            return -1;
        }

        public String getActiveLivelinessSummary() {
            if (aiDirectorAuto) return "AI Director · Auto";
            if (punchPct == 0 && virtualBassPct == 0) return "Liveliness Off";
            return "P " + punchPct + "% · Sub " + virtualBassPct + "%";
        }

        public void setSurroundMode(int mode) {
            surroundMode = clampSurroundMode(mode);
        }

        public void setNeuralPct(int pct) {
            neuralPct = clampPct(pct);
        }

        /** Enables or disables Sony DSEE HX 1x; enabling automatically disables Clean-Room Rust HF. */
        public void setDseeOn(boolean on) {
            dseeOn = on;
            if (on) {
                rustHfOn = false;
            }
        }

        public void setDseeAuto(boolean auto) {
            dseeAuto = auto;
        }

        public void setDseeLevel(int level) {
            dseeLevel = clampDseeLevel(level);
        }

        /** Enables or disables Clean-Room Rust HF; enabling automatically disables Sony DSEE HX. */
        public void setRustHfOn(boolean on) {
            rustHfOn = on;
            if (on) {
                dseeOn = false;
            }
        }

        public void setRustHfAuto(boolean auto) {
            rustHfAuto = auto;
        }

        public void setRustHfPct(int pct) {
            rustHfPct = clampPct(pct);
        }

        public void setPunchPct(int pct) {
            punchPct = clampPct(pct);
        }

        public void setVirtualBassPct(int pct) {
            virtualBassPct = clampPct(pct);
        }

        public int getEffectiveNeuralPct() {
            if (!powerOn || surroundMode != SURROUND_DTS_NEURAL) return 0;
            return clampPct(neuralPct);
        }

        public int getEffectiveDseeLevel() {
            if (!powerOn || !dseeOn) return 0;
            return dseeAuto ? DSEE_LEVEL_AUTO : clampDseeLevel(dseeLevel);
        }

        public int getEffectiveRustHfPct() {
            if (!powerOn || dseeOn || !rustHfOn) return 0;
            return rustHfAuto ? RUST_HF_AUTO : clampPct(rustHfPct);
        }

        public int getEffectivePunchPct() {
            if (!powerOn) return 0;
            return clampPct(punchPct);
        }

        public int getEffectiveVirtualBassPct() {
            if (!powerOn) return 0;
            return clampPct(virtualBassPct);
        }

        public boolean isAnyHfAutoActive() {
            if (!powerOn) return false;
            if (dseeOn) return dseeAuto;
            return rustHfOn && rustHfAuto;
        }

        public int getHeadroomMdb() {
            switch (headroomIdx) {
                case 1: return -2000;
                case 2: return -3000;
                default: return 0;
            }
        }

        public String getSeatDelayLabel() {
            switch (seatMode) {
                case SEAT_DRIVER: return "1.3 ms L · -1 dB";
                case SEAT_PASSENGER: return "1.3 ms R · -1 dB";
                default: return "0.0 ms · L=R Flat";
            }
        }

        public String getActiveSurroundSummary() {
            switch (surroundMode) {
                case SURROUND_DOLBY: return "Dolby Atmos";
                case SURROUND_DTS_NEURAL: return "DTS Neural · " + clampPct(neuralPct) + "%";
                default: return "Surround Off";
            }
        }

        public String getActiveHfSummary() {
            if (dseeOn) return dseeAuto ? "DSEE HX · Auto AI" : ("DSEE HX · Lv " + clampDseeLevel(dseeLevel));
            if (rustHfOn) return rustHfAuto ? "Rust HF · Auto AI" : ("Rust HF · " + clampPct(rustHfPct) + "%");
            return "HF Restore Off";
        }

        public static int clampSurroundMode(int mode) {
            if (mode < SURROUND_OFF) return SURROUND_OFF;
            if (mode > SURROUND_DTS_NEURAL) return SURROUND_DTS_NEURAL;
            return mode;
        }

        public static int clampPct(int pct) {
            if (pct < 0) return 0;
            if (pct > 100) return 100;
            return pct;
        }

        public static int clampDseeLevel(int level) {
            if (level < 8) return 8;
            if (level > 15) return 15;
            return level;
        }
    }
}
