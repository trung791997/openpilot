package com.starpilot.dolbycielo;

/**
 * Pure Java state models for Option A (ViPER4Android FX) and Option B (Civic Rust NEON DSP).
 * Default preset 0 ("Civic10 Stage") mirrors the real deployed Civic HU configuration
 * from civic/audio/deploy_dsp.sh (zero proprietary V4A psychoacoustics, 0 dB outvol).
 * No Android dependencies — unit tested on host JVM.
 */
public final class AudioEnginesState {
    public static final int EQ10_COUNT = 10;
    public static final int[] EQ10_FREQS = {
            31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000
    };

    // --- Option A: ViPER4Android FX ---
    public static final class ViperState {
        public static final String[] PRESET_NAMES = {
                "Civic10 Stage", "DolbyWarm", "WarmBass", "Flat"
        };
        public static final String[] DEFAULT_KERNELS = {
                "Civic10_Stage_TA_48k.irs",
                "Civic10_AllSeats_48k.irs",
                "Atmos_DAP65_48k.irs",
                "Atmos_DAP65_48k_Clean.irs",
                "Harman_Kardon_LiveStage3.irs"
        };

        public boolean powerOn = false;
        public int presetIdx = 0; // Civic10 Stage (exact match to deploy_dsp.sh)
        public boolean convolverOn = true;
        public String kernelName = "Civic10_Stage_TA_48k.irs";
        public int crossChannel = 0;
        public boolean firEqOn = false;
        public final float[] firEq = new float[EQ10_COUNT];
        public boolean bassOn = false;
        public int bassMode = 1; // 0=Natural, 1=Pure+, 2=Sub
        public int bassDb = 4;   // 0..10
        public boolean clarityOn = false;
        public int clarityDb = 3; // 0..6
        public boolean surroundOn = false;
        public int surroundDepth = 2; // 0..10
        public int headroomIdx = 0; // 0=0dB (100%), 1=-1.5dB (84%), 2=-3dB (70%)

        public ViperState() {
            applyPreset(0);
        }

        public void applyPreset(int idx) {
            presetIdx = Math.max(0, Math.min(PRESET_NAMES.length - 1, idx));
            float[] eq;
            switch (presetIdx) {
                case 0: // Civic10 Stage (exact real HU preset from deploy_dsp.sh: Convolver only, all psychoacoustics OFF)
                    convolverOn = true;
                    kernelName = "Civic10_Stage_TA_48k.irs";
                    crossChannel = 0;
                    firEqOn = false;
                    eq = new float[EQ10_COUNT];
                    bassOn = false; bassMode = 0; bassDb = 0;
                    clarityOn = false; clarityDb = 0;
                    surroundOn = false; surroundDepth = 0;
                    headroomIdx = 0;
                    break;
                case 1: // DolbyWarm (optional warm legacy profile)
                    convolverOn = true;
                    kernelName = "Atmos_DAP65_48k.irs";
                    crossChannel = 15;
                    firEqOn = true;
                    eq = new float[]{0.0f, 3.5f, 1.5f, 0.0f, 1.0f, 2.0f, 1.0f, -1.5f, -1.5f, -0.5f};
                    bassOn = false; bassMode = 1; bassDb = 3;
                    clarityOn = false; clarityDb = 2;
                    surroundOn = true; surroundDepth = 2;
                    headroomIdx = 0;
                    break;
                case 2: // WarmBass
                    convolverOn = true;
                    kernelName = "Dolby_Bass_Boost.irs";
                    crossChannel = 10;
                    firEqOn = true;
                    eq = new float[]{2.5f, 4.5f, 2.5f, 0.5f, 0.0f, 0.5f, 0.0f, -1.0f, 0.0f, 1.0f};
                    bassOn = true; bassMode = 2; bassDb = 6;
                    clarityOn = false; clarityDb = 2;
                    surroundOn = false; surroundDepth = 1;
                    headroomIdx = 2;
                    break;
                default: // Flat
                    convolverOn = false;
                    crossChannel = 0;
                    firEqOn = false;
                    eq = new float[EQ10_COUNT];
                    bassOn = false; bassDb = 0;
                    clarityOn = false; clarityDb = 0;
                    surroundOn = false; surroundDepth = 0;
                    headroomIdx = 0;
                    break;
            }
            for (int i = 0; i < EQ10_COUNT; i++) {
                firEq[i] = DolbyState.clampDb(eq[i]);
            }
        }

        public int getOutVolPct() {
            switch (headroomIdx) {
                case 1: return 84;
                case 2: return 70;
                default: return 100;
            }
        }
    }

    // --- Option B: Civic Rust NEON DSP ---
    public static final class RustDspState {
        public static final int SEAT_BALANCED = 0;
        public static final int SEAT_DRIVER = 1;
        public static final int SEAT_PASSENGER = 2;

        public static final String[] SEAT_NAMES = {"Driver", "Balanced", "Pass."};
        public static final int[] SEAT_MODES = {SEAT_DRIVER, SEAT_BALANCED, SEAT_PASSENGER};
        public static final String[] PRESET_NAMES = {
                "Civic10 Stage", "All Seats", "Stage Wide",
                "DolbyWarm", "WarmBass", "Stock Civic"
        };

        public boolean powerOn = true;
        public int presetIdx = 0;
        public int seatMode = SEAT_DRIVER;
        public boolean cabinEqOn = true;
        public int headroomIdx = 0; // 0=0dB (matches HU outvol=100), 1=-2dB, 2=-3dB
        public boolean geqOn = false;
        public final float[] geq = new float[EQ10_COUNT];
        public boolean wideStageOn = false;
        public int stageWidthPct = 100;
        public boolean subAirOn = false;
        public int bassMdb = 0;
        public int clarityMdb = 0;

        public RustDspState() {
            applyPreset(0);
        }

        public void applyPreset(int idx) {
            presetIdx = Math.max(0, Math.min(PRESET_NAMES.length - 1, idx));
            float[] eq;
            switch (presetIdx) {
                case 0: // Civic10 Stage (1:1 match to Civic10_Stage_TA)
                    seatMode = SEAT_DRIVER;
                    cabinEqOn = true;
                    geqOn = false;
                    eq = new float[EQ10_COUNT];
                    wideStageOn = false; stageWidthPct = 100;
                    subAirOn = false; bassMdb = 0; clarityMdb = 0;
                    headroomIdx = 0;
                    break;
                case 1: // All Seats (1:1 match to Civic10_AllSeats)
                    seatMode = SEAT_BALANCED;
                    cabinEqOn = true;
                    geqOn = false;
                    eq = new float[EQ10_COUNT];
                    wideStageOn = false; stageWidthPct = 100;
                    subAirOn = false; bassMdb = 0; clarityMdb = 0;
                    headroomIdx = 0;
                    break;
                case 2: // Stage Wide (adds mono-safe M/S 135% + gentle Sub/Air + -2 dB headroom)
                    cabinEqOn = true;
                    geqOn = true;
                    eq = new float[]{1.0f, 3.0f, 1.5f, 0.0f, 0.5f, 1.0f, -0.5f, -1.5f, 0.0f, 1.5f};
                    wideStageOn = true; stageWidthPct = 135;
                    subAirOn = true; bassMdb = 3000; clarityMdb = 2000;
                    headroomIdx = 1;
                    break;
                case 3: // DolbyWarm (exact CivicSport_2019_DolbyWarm speaker curve + warm bass)
                    cabinEqOn = false;
                    geqOn = true;
                    eq = new float[]{0.0f, 3.5f, 1.5f, 0.0f, 1.0f, 2.0f, 1.0f, -1.5f, -1.5f, -0.5f};
                    wideStageOn = true; stageWidthPct = 120;
                    subAirOn = true; bassMdb = 3500; clarityMdb = 0;
                    headroomIdx = 0;
                    break;
                case 4: // WarmBass (exact CivicSport_2019_WarmBass speaker curve + sub lift)
                    cabinEqOn = true;
                    geqOn = true;
                    eq = new float[]{0.0f, 3.5f, 1.5f, 0.0f, 1.0f, 2.0f, 1.0f, -1.5f, -1.5f, -0.5f};
                    wideStageOn = false; stageWidthPct = 100;
                    subAirOn = true; bassMdb = 5000; clarityMdb = 0;
                    headroomIdx = 1;
                    break;
                default: // Stock Civic (exact CivicSport_2019_Stock speaker curve, -2 dB matches outvol=80)
                    cabinEqOn = false;
                    geqOn = true;
                    eq = new float[]{-1.0f, 2.0f, -1.5f, -1.0f, 0.0f, 0.5f, -1.0f, -1.5f, 1.5f, 2.0f};
                    wideStageOn = false; stageWidthPct = 100;
                    subAirOn = true; bassMdb = 2000; clarityMdb = 2000;
                    headroomIdx = 1;
                    break;
            }
            for (int i = 0; i < EQ10_COUNT; i++) {
                geq[i] = DolbyState.clampDb(eq[i]);
            }
        }

        private static String fmtDbShort(int mdb) {
            if (mdb % 1000 == 0) return "+" + (mdb / 1000);
            return "+" + (Math.round(mdb / 100.0f) / 10.0f);
        }

        public String getSubAirLabel() {
            if (!subAirOn) return "OFF";
            if (bassMdb > 0 && clarityMdb > 0) return "ON · " + fmtDbShort(bassMdb) + "/" + fmtDbShort(clarityMdb);
            if (bassMdb > 0) return "ON · " + fmtDbShort(bassMdb) + "dB";
            if (clarityMdb > 0) return "ON · Air " + fmtDbShort(clarityMdb);
            return "ON";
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
                case SEAT_BALANCED: return "0.0 ms · L=R";
                case SEAT_PASSENGER: return "1.3 ms R · -1 dB";
                default: return "1.3 ms L · -1 dB";
            }
        }
    }
}
