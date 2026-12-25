import com.starpilot.dolbycielo.AudioEnginesState;
import com.starpilot.dolbycielo.DolbyState;

public class DolbyCieloTest {
    private static void assertEq(String msg, Object a, Object b) {
        if (!a.equals(b)) throw new AssertionError(msg + ": expected=" + b + " actual=" + a);
    }

    private static void assertTrue(String msg, boolean cond) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // --- Dolby Atmos state (Flat EQ base: Music IEQ defaults to OFF) ---
        DolbyState st = new DolbyState();
        assertEq("default profile", st.selectedProfile, 1);
        assertEq("default music ieq off for flat base", st.current().ieqPreset, DolbyState.IEQ_OFF);
        assertTrue("default leveler off", !st.current().levelerOn);
        assertTrue("default music surround on", st.current().surroundOn);

        assertEq("clamp low", DolbyState.clampDb(-25.0f), -12.0f);
        assertEq("clamp high", DolbyState.clampDb(18.7f), 12.0f);
        assertEq("clamp nan", DolbyState.clampDb(Float.NaN), 0.0f);
        assertEq("snap tenth", DolbyState.clampDb(2.34f), 2.3f);

        float[] openCurve = DolbyState.getIeqCurveDb(DolbyState.IEQ_OPEN);
        assertEq("ieq len", openCurve.length, DolbyState.BAND_COUNT);
        assertTrue("ieq mid positive", openCurve[11] > 5.0f);
        assertTrue("ieq top negative", openCurve[19] < -5.0f);

        st.current().geqOn = true;
        st.current().geq[4] = 6.5f;
        String enc = DolbyState.encodeGeq(st.current().geq);
        float[] dec = new float[DolbyState.BAND_COUNT];
        DolbyState.decodeGeq(enc, dec);
        assertEq("roundtrip band 4", dec[4], 6.5f);

        st.resetCurrentProfile();
        assertTrue("reset clears geqOn", !st.current().geqOn);
        assertEq("reset clears band 4", st.current().geq[4], 0.0f);

        assertEq("freq 43", DolbyState.formatFreq(43), "43");
        assertEq("freq 1550", DolbyState.formatFreq(1550), "1.6k");
        assertEq("freq 11025", DolbyState.formatFreq(11025), "11k");
        assertEq("db 0", DolbyState.formatDb(0.0f), "0.0 dB");
        assertEq("db +3.5", DolbyState.formatDb(3.5f), "+3.5 dB");

        // --- Flat EQ Base + Surround System + DSEE HX + Clean-Room Rust HF ---
        AudioEnginesState.RustDspState rs = new AudioEnginesState.RustDspState();
        assertTrue("flat base default power on", rs.powerOn);
        assertTrue("flat base geq off", !rs.geqOn);
        assertEq("flat base balanced seat", rs.seatMode, AudioEnginesState.RustDspState.SEAT_BALANCED);
        assertEq("flat base headroom 0dB", rs.getHeadroomMdb(), 0);
        assertEq("flat base seat label", rs.getSeatDelayLabel(), "0.0 ms · L=R Flat");

        // Surround system switching (DTS Neural / Dolby Atmos / Off)
        assertEq("default surround dts neural", rs.surroundMode, AudioEnginesState.SURROUND_DTS_NEURAL);
        assertEq("effective neural pct", rs.getEffectiveNeuralPct(), 75);
        rs.setSurroundMode(AudioEnginesState.SURROUND_DOLBY);
        assertEq("dolby mode zeroes neural pct", rs.getEffectiveNeuralPct(), 0);
        assertEq("dolby summary", rs.getActiveSurroundSummary(), "Dolby Atmos");
        rs.setSurroundMode(AudioEnginesState.SURROUND_OFF);
        assertEq("off summary", rs.getActiveSurroundSummary(), "Surround Off");
        rs.setSurroundMode(99);
        assertEq("surround clamp high", rs.surroundMode, AudioEnginesState.SURROUND_DTS_NEURAL);
        rs.setNeuralPct(250);
        assertEq("neural clamp high", rs.neuralPct, 100);
        rs.setNeuralPct(50);
        assertEq("neural summary", rs.getActiveSurroundSummary(), "DTS Neural · 50%");

        // DSEE HX vs Clean-Room Rust HF mutual exclusion, AI Auto mode & clamping
        assertEq("hf default off", rs.getActiveHfSummary(), "HF Restore Off");
        assertTrue("dsee auto default true", rs.dseeAuto);
        assertTrue("rust hf auto default true", rs.rustHfAuto);
        assertTrue("no ai active when both off", !rs.isAnyHfAutoActive());
        rs.setDseeLevel(99);
        assertEq("dsee clamp high", rs.dseeLevel, 15);
        rs.setDseeLevel(2);
        assertEq("dsee clamp low", rs.dseeLevel, 8);
        rs.setDseeLevel(12);
        rs.setDseeOn(true);
        assertTrue("dsee active", rs.dseeOn);
        assertTrue("dsee ai auto active", rs.isAnyHfAutoActive());
        assertEq("effective dsee auto", rs.getEffectiveDseeLevel(), AudioEnginesState.DSEE_LEVEL_AUTO);
        assertEq("dsee auto summary", rs.getActiveHfSummary(), "DSEE HX · Auto AI");
        rs.setDseeAuto(false);
        assertTrue("dsee manual disables ai", !rs.isAnyHfAutoActive());
        assertEq("effective dsee 12", rs.getEffectiveDseeLevel(), 12);
        assertEq("effective rust hf 0 when dsee on", rs.getEffectiveRustHfPct(), 0);
        assertEq("dsee summary", rs.getActiveHfSummary(), "DSEE HX · Lv 12");

        // Turning on Clean-Room Rust HF automatically turns off DSEE HX
        rs.setRustHfPct(75);
        rs.setRustHfOn(true);
        assertTrue("rust hf active", rs.rustHfOn);
        assertTrue("dsee auto-disabled", !rs.dseeOn);
        assertEq("effective dsee 0", rs.getEffectiveDseeLevel(), 0);
        assertEq("effective rust hf auto", rs.getEffectiveRustHfPct(), AudioEnginesState.RUST_HF_AUTO);
        assertEq("rust hf auto summary", rs.getActiveHfSummary(), "Rust HF · Auto AI");
        assertTrue("rust hf ai auto active", rs.isAnyHfAutoActive());
        rs.setRustHfAuto(false);
        assertEq("effective rust hf 75", rs.getEffectiveRustHfPct(), 75);
        assertEq("rust hf summary", rs.getActiveHfSummary(), "Rust HF · 75%");

        // AI stream telemetry formatting
        assertEq("tel idle", AudioEnginesState.formatStreamTelemetry(0), "AI: Listening for audio...");
        assertEq("tel speech", AudioEnginesState.formatStreamTelemetry((AudioEnginesState.STREAM_SPEECH << 8)), "AI: Speech / Podcast · Bypass (0%)");
        assertEq("tel hires", AudioEnginesState.formatStreamTelemetry((AudioEnginesState.STREAM_HIRES << 8) | 12), "AI: Hi-Res / Lossless · Gentle (12%)");
        assertEq("tel heavy", AudioEnginesState.formatStreamTelemetry((AudioEnginesState.STREAM_HEAVY_LOSSY << 8) | 98), "AI: Heavy Lossy · Max (98%)");

        // Turning DSEE HX back on automatically turns off Clean-Room Rust HF
        rs.setDseeOn(true);
        assertTrue("dsee re-enabled", rs.dseeOn);
        assertTrue("rust hf auto-disabled", !rs.rustHfOn);
        assertEq("effective rust hf 0 again", rs.getEffectiveRustHfPct(), 0);

        // Full-Spectrum Liveliness: Dynamic Punch & Psychoacoustic Virtual Sub-Bass
        assertEq("default punch 0", rs.punchPct, 0);
        assertEq("default virtual bass 0", rs.virtualBassPct, 0);
        rs.setPunchPct(150);
        assertEq("punch clamp high", rs.punchPct, 100);
        rs.setPunchPct(-5);
        assertEq("punch clamp low", rs.punchPct, 0);
        rs.setPunchPct(50);
        assertEq("effective punch 50", rs.getEffectivePunchPct(), 50);
        rs.setVirtualBassPct(180);
        assertEq("vb clamp high", rs.virtualBassPct, 100);
        rs.setVirtualBassPct(-10);
        assertEq("vb clamp low", rs.virtualBassPct, 0);
        rs.setVirtualBassPct(50);
        assertEq("effective vb 50", rs.getEffectiveVirtualBassPct(), 50);
        assertEq("liveliness idx 0", AudioEnginesState.nearestLivelinessIndex(0), 0);
        assertEq("liveliness idx 35", AudioEnginesState.nearestLivelinessIndex(35), 1);
        assertEq("liveliness idx 50", AudioEnginesState.nearestLivelinessIndex(50), 2);
        assertEq("liveliness idx 100", AudioEnginesState.nearestLivelinessIndex(100), 3);

        // resetToFlatBase resets base trims & liveliness while preserving Surround & HF choices
        rs.powerOn = true;
        rs.seatMode = AudioEnginesState.RustDspState.SEAT_DRIVER;
        rs.headroomIdx = 2;
        rs.geqOn = true;
        rs.geq[3] = 4.0f;
        rs.resetToFlatBase();
        assertEq("reset seat balanced", rs.seatMode, AudioEnginesState.RustDspState.SEAT_BALANCED);
        assertEq("reset headroom 0dB", rs.getHeadroomMdb(), 0);
        assertTrue("reset geq off", !rs.geqOn);
        assertEq("reset geq band 3", rs.geq[3], 0.0f);
        assertEq("reset punch 0", rs.punchPct, 0);
        assertEq("reset virtual bass 0", rs.virtualBassPct, 0);
        assertTrue("reset preserves dsee", rs.dseeOn);
        assertEq("reset preserves surround", rs.surroundMode, AudioEnginesState.SURROUND_DTS_NEURAL);

        // Seat focus labels & headroom mapping
        rs.seatMode = AudioEnginesState.RustDspState.SEAT_DRIVER;
        assertEq("driver seat label", rs.getSeatDelayLabel(), "1.3 ms L · -1 dB");
        rs.seatMode = AudioEnginesState.RustDspState.SEAT_PASSENGER;
        assertEq("passenger seat label", rs.getSeatDelayLabel(), "1.3 ms R · -1 dB");
        rs.headroomIdx = 1;
        assertEq("headroom -2dB", rs.getHeadroomMdb(), -2000);
        rs.headroomIdx = 2;
        assertEq("headroom -3dB", rs.getHeadroomMdb(), -3000);
        rs.headroomIdx = 99;
        assertEq("headroom fallback 0dB", rs.getHeadroomMdb(), 0);

        // Clamping lower bounds
        assertEq("surround clamp low", AudioEnginesState.RustDspState.clampSurroundMode(-5), AudioEnginesState.SURROUND_OFF);
        assertEq("pct clamp low", AudioEnginesState.RustDspState.clampPct(-10), 0);

        // v3.0 AI Studio: unified HF mode, AI Director Auto, Quick Genre Profiles, telemetry helpers
        rs.powerOn = true;
        rs.setHfMode(AudioEnginesState.HF_MODE_OFF);
        assertEq("hf mode off", rs.getHfMode(), AudioEnginesState.HF_MODE_OFF);
        assertTrue("hf off clears dsee", !rs.dseeOn);
        assertTrue("hf off clears rust", !rs.rustHfOn);
        rs.setHfMode(AudioEnginesState.HF_MODE_DSEE);
        assertEq("hf mode dsee", rs.getHfMode(), AudioEnginesState.HF_MODE_DSEE);
        rs.setHfMode(AudioEnginesState.HF_MODE_RUST);
        assertEq("hf mode rust", rs.getHfMode(), AudioEnginesState.HF_MODE_RUST);
        assertTrue("hf rust clears dsee", !rs.dseeOn);

        rs.applyQuickProfile(AudioEnginesState.PROFILE_EDM_TECHNO);
        assertTrue("edm clears ai auto", !rs.aiDirectorAuto);
        assertEq("edm punch 50", rs.punchPct, 50);
        assertEq("edm sub 25", rs.virtualBassPct, 25);
        assertEq("edm active profile", rs.getActiveQuickProfile(), AudioEnginesState.PROFILE_EDM_TECHNO);
        assertEq("edm summary", rs.getActiveLivelinessSummary(), "P 50% · Sub 25%");

        rs.applyQuickProfile(AudioEnginesState.PROFILE_RNB_POP);
        assertEq("rnb punch 25", rs.punchPct, 25);
        assertEq("rnb sub 50", rs.virtualBassPct, 50);
        assertEq("rnb active profile", rs.getActiveQuickProfile(), AudioEnginesState.PROFILE_RNB_POP);

        rs.applyQuickProfile(AudioEnginesState.PROFILE_VOICE_POD);
        assertEq("voice punch 0", rs.punchPct, 0);
        assertEq("voice sub 0", rs.virtualBassPct, 0);
        assertEq("voice hf off", rs.getHfMode(), AudioEnginesState.HF_MODE_OFF);
        assertEq("voice active profile", rs.getActiveQuickProfile(), AudioEnginesState.PROFILE_VOICE_POD);
        assertEq("voice summary", rs.getActiveLivelinessSummary(), "Liveliness Off");

        rs.applyQuickProfile(AudioEnginesState.PROFILE_AUTO_AI);
        assertTrue("auto ai enabled", rs.aiDirectorAuto);
        assertTrue("auto ai enables hf auto", rs.isAnyHfAutoActive());
        assertEq("auto ai active profile", rs.getActiveQuickProfile(), AudioEnginesState.PROFILE_AUTO_AI);
        assertEq("auto ai summary", rs.getActiveLivelinessSummary(), "AI Director · Auto");

        rs.setHfMode(AudioEnginesState.HF_MODE_OFF);
        assertTrue("hf off clears ai director auto", !rs.aiDirectorAuto);

        assertEq("short class speech", AudioEnginesState.formatStreamClassShort(AudioEnginesState.STREAM_SPEECH << 8), "SPEECH / PODCAST");
        assertEq("short class hires", AudioEnginesState.formatStreamClassShort(AudioEnginesState.STREAM_HIRES << 8), "HI-RES LOSSLESS");
        assertEq("short class idle", AudioEnginesState.formatStreamClassShort(0), "LISTENING");
        assertEq("unpack pct clamp", AudioEnginesState.unpackTelemetryPct((AudioEnginesState.STREAM_STD_LOSSY << 8) | 180), 100);
        assertEq("unpack pct 64", AudioEnginesState.unpackTelemetryPct((AudioEnginesState.STREAM_STD_LOSSY << 8) | 64), 64);

        // Master power OFF zeroes all effective Rust DSP parameters
        rs.setPunchPct(50);
        rs.setVirtualBassPct(50);
        rs.powerOn = false;
        assertEq("power off neural 0", rs.getEffectiveNeuralPct(), 0);
        assertEq("power off dsee 0", rs.getEffectiveDseeLevel(), 0);
        assertEq("power off rust hf 0", rs.getEffectiveRustHfPct(), 0);
        assertEq("power off punch 0", rs.getEffectivePunchPct(), 0);
        assertEq("power off virtual bass 0", rs.getEffectiveVirtualBassPct(), 0);

        System.out.println("DolbyCieloTest: ALL PASSED");
    }
}
