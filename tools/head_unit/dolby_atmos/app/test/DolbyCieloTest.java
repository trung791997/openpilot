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
        DolbyState st = new DolbyState();
        assertEq("default profile", st.selectedProfile, 1);
        assertTrue("default music ieq open", st.current().ieqPreset == DolbyState.IEQ_OPEN);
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

        // Option A: ViPER FX state tests (default = real Civic10 Stage preset)
        AudioEnginesState.ViperState vs = new AudioEnginesState.ViperState();
        assertEq("viper default preset", vs.presetIdx, 0);
        assertTrue("viper default convolver on", vs.convolverOn);
        assertTrue("viper default no psychoacoustic bass", !vs.bassOn);
        assertTrue("viper default no surround", !vs.surroundOn);
        assertEq("viper default outvol 100", vs.getOutVolPct(), 100);
        vs.applyPreset(1); // DolbyWarm
        assertTrue("viper dolbywarm surround on", vs.surroundOn);
        vs.applyPreset(3); // Flat
        assertTrue("viper flat clears convolver", !vs.convolverOn);
        assertEq("viper flat band 1", vs.firEq[1], 0.0f);

        // Option B: Rust DSP state tests (all 6 Civic V4A presets ported 1:1)
        AudioEnginesState.RustDspState rs = new AudioEnginesState.RustDspState();
        assertEq("rust preset count", AudioEnginesState.RustDspState.PRESET_NAMES.length, 6);
        assertEq("rust default seat driver", rs.seatMode, AudioEnginesState.RustDspState.SEAT_DRIVER);
        assertEq("rust default headroom 0dB", rs.getHeadroomMdb(), 0);
        assertTrue("rust default cabin eq on", rs.cabinEqOn);
        assertTrue("rust default wide stage off", !rs.wideStageOn);
        rs.applyPreset(1); // All Seats
        assertEq("rust all seats balanced", rs.seatMode, AudioEnginesState.RustDspState.SEAT_BALANCED);
        assertEq("rust balanced label", rs.getSeatDelayLabel(), "0.0 ms · L=R");
        rs.applyPreset(2); // Stage Wide
        assertTrue("rust stage wide on", rs.wideStageOn);
        assertEq("rust stage wide headroom", rs.getHeadroomMdb(), -2000);
        assertEq("rust stage wide subair label", rs.getSubAirLabel(), "ON · +3/+2");
        rs.applyPreset(3); // DolbyWarm
        assertTrue("rust dolbywarm cabin off", !rs.cabinEqOn);
        assertEq("rust dolbywarm eq[1]", rs.geq[1], 3.5f);
        assertEq("rust dolbywarm subair label", rs.getSubAirLabel(), "ON · +3.5dB");
        assertEq("rust dolbywarm keeps seat balanced", rs.seatMode, AudioEnginesState.RustDspState.SEAT_BALANCED);
        rs.applyPreset(4); // WarmBass
        assertTrue("rust warmbass cabin on", rs.cabinEqOn);
        assertEq("rust warmbass bass", rs.bassMdb, 5000);
        assertEq("rust warmbass subair label", rs.getSubAirLabel(), "ON · +5dB");
        rs.applyPreset(5); // Stock Civic
        assertTrue("rust stock civic cabin off", !rs.cabinEqOn);
        assertEq("rust stock civic eq[0]", rs.geq[0], -1.0f);
        assertEq("rust stock civic eq[9]", rs.geq[9], 2.0f);
        assertEq("rust stock civic headroom", rs.getHeadroomMdb(), -2000);
        rs.applyPreset(0); // Civic10 Stage resets seat to Driver
        assertEq("rust civic10 stage resets driver", rs.seatMode, AudioEnginesState.RustDspState.SEAT_DRIVER);

        System.out.println("DolbyCieloTest: ALL PASSED");
    }
}
