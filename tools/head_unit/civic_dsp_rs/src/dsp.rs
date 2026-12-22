// Lightweight #![no_std] 2019 Honda Civic (MY16ADA) cabin DSP engine:
// - 5-band RBJ biquad SOS cascade (exact Civic10_Cabin.vdc coefficients for 48 kHz & 44.1 kHz)
// - Fractional driver-seat L-channel Time Alignment (default 1.30 ms = 62.4 samples @ 48 kHz)
// - Driver-seat L-channel gain trim (default -1.0 dB = 0.8912509)
// - Unity midband soft-limiter (prevents digital clipping without triggering Honda bass roll-off)

pub const NUM_BIQUADS: usize = 5;
const DELAY_RING_LEN: usize = 256; // power of 2; supports up to ~5.3 ms @ 48 kHz
const DELAY_RING_MASK: usize = DELAY_RING_LEN - 1;

// Exact Civic10_Cabin.vdc coefficients (b0, b1, b2, -a1, -a2) -> TDF-II uses a1_neg = -a1, a2_neg = -a2.
#[derive(Clone, Copy)]
pub struct BiquadCoeff {
    pub b0: f32,
    pub b1: f32,
    pub b2: f32,
    pub a1_neg: f32,
    pub a2_neg: f32,
}

// SR_48000 from civic/audio/Civic10_Cabin.vdc
pub const COEFFS_48000: [BiquadCoeff; NUM_BIQUADS] = [
    BiquadCoeff { b0: 0.99722702, b1: -1.99445405, b2: 0.99722702, a1_neg: 1.99444636, a2_neg: -0.99446174 },
    BiquadCoeff { b0: 1.00094247, b1: -1.99429666, b2: 0.99340587, a1_neg: 1.99429666, a2_neg: -0.99434834 },
    BiquadCoeff { b0: 0.99806585, b1: -1.98407045, b2: 0.98646747, a1_neg: 1.98407045, a2_neg: -0.98453332 },
    BiquadCoeff { b0: 0.97933590, b1: -1.67956491, b2: 0.81972164, a1_neg: 1.67956491, a2_neg: -0.79905754 },
    BiquadCoeff { b0: 1.09742988, b1: -0.22343374, b2: 0.19633627, a1_neg: 0.10311610, a2_neg: -0.17344852 },
];

// SR_44100 from civic/audio/Civic10_Cabin.vdc
pub const COEFFS_44100: [BiquadCoeff; NUM_BIQUADS] = [
    BiquadCoeff { b0: 0.99698216, b1: -1.99396433, b2: 0.99698216, a1_neg: 1.99395522, a2_neg: -0.99397344 },
    BiquadCoeff { b0: 1.00102556, b1: -1.99378887, b2: 0.99282452, a1_neg: 1.99378887, a2_neg: -0.99385008 },
    BiquadCoeff { b0: 0.99789627, b1: -1.98262928, b2: 0.98528099, a1_neg: 1.98262928, a2_neg: -0.98317726 },
    BiquadCoeff { b0: 0.97778942, b1: -1.64393125, b2: 0.80622977, a1_neg: 1.64393125, a2_neg: -0.78401920 },
    BiquadCoeff { b0: 1.09038087, b1: -0.05968591, b2: 0.18765232, a1_neg: -0.04639846, a2_neg: -0.17194882 },
];

#[derive(Clone, Copy, Default)]
struct BiquadState {
    z1: f32,
    z2: f32,
}

impl BiquadState {
    #[inline(always)]
    fn step(&mut self, x: f32, c: &BiquadCoeff) -> f32 {
        // Transposed Direct Form II: y[n] = b0*x[n] + z1; z1 = b1*x[n] + (-a1)*y[n] + z2; z2 = b2*x[n] + (-a2)*y[n]
        let y = c.b0 * x + self.z1;
        self.z1 = c.b1 * x + c.a1_neg * y + self.z2;
        self.z2 = c.b2 * x + c.a2_neg * y;
        y
    }
}

#[inline(always)]
fn soft_limit(x: f32) -> f32 {
    // Transparent unity gain up to |x| <= 0.92 (~-0.72 dBFS), smooth cubic saturation to 1.0 above.
    const KNEE: f32 = 0.92;
    const SPAN: f32 = 1.0 - KNEE; // 0.08
    let ax = if x < 0.0 { -x } else { x };
    if ax <= KNEE {
        return x;
    }
    let over = ax - KNEE;
    // y = KNEE + SPAN * over / (over + SPAN)  -> strictly < 1.0, C1 continuous at KNEE.
    let limited = KNEE + SPAN * (over / (over + SPAN));
    if x < 0.0 { -limited } else { limited }
}

pub struct CivicDspEngine {
    pub sample_rate: u32,
    pub enabled: bool,
    pub eq_enabled: bool,
    pub ta_delay_ms: f32,
    pub l_gain: f32,
    pub r_gain: f32,
    coeffs: [BiquadCoeff; NUM_BIQUADS],
    st_l: [BiquadState; NUM_BIQUADS],
    st_r: [BiquadState; NUM_BIQUADS],
    delay_l: [f32; DELAY_RING_LEN],
    delay_wr: usize,
    delay_int: usize,
    delay_frac: f32,
}

impl CivicDspEngine {
    pub fn new(sample_rate: u32) -> Self {
        let mut eng = Self {
            sample_rate: 48000,
            enabled: false,
            eq_enabled: true,
            ta_delay_ms: 1.30,      // Driver-seat L delay (62.4 samples @ 48 kHz)
            l_gain: 0.8912509,      // -1.0 dB L-channel trim
            r_gain: 1.0,
            coeffs: COEFFS_48000,
            st_l: [BiquadState::default(); NUM_BIQUADS],
            st_r: [BiquadState::default(); NUM_BIQUADS],
            delay_l: [0.0; DELAY_RING_LEN],
            delay_wr: 0,
            delay_int: 0,
            delay_frac: 0.0,
        };
        eng.configure(sample_rate);
        eng
    }

    pub fn configure(&mut self, sample_rate: u32) {
        self.sample_rate = if sample_rate == 44100 { 44100 } else { 48000 };
        self.coeffs = if self.sample_rate == 44100 { COEFFS_44100 } else { COEFFS_48000 };
        self.update_delay_params();
        self.reset();
    }

    #[cfg(test)]
    pub fn set_driver_ta(&mut self, delay_ms: f32, l_gain: f32) {
        self.ta_delay_ms = delay_ms.clamp(0.0, 5.0);
        self.l_gain = l_gain.clamp(0.25, 1.5);
        self.update_delay_params();
    }

    fn update_delay_params(&mut self) {
        let samples = (self.ta_delay_ms * (self.sample_rate as f32) * 0.001).clamp(0.0, (DELAY_RING_LEN - 2) as f32);
        self.delay_int = samples as usize;
        self.delay_frac = samples - (self.delay_int as f32);
    }

    pub fn reset(&mut self) {
        self.st_l = [BiquadState::default(); NUM_BIQUADS];
        self.st_r = [BiquadState::default(); NUM_BIQUADS];
        self.delay_l = [0.0; DELAY_RING_LEN];
        self.delay_wr = 0;
    }

    /// Processes `frames` stereo interleaved PCM_16_BIT samples (`in_pcm.len() >= frames * 2`).
    /// When `accumulate` is true, adds output into `out_pcm` (AudioFlinger `EFFECT_BUFFER_ACCESS_ACCUMULATE`).
    pub fn process_i16(&mut self, in_pcm: &[i16], out_pcm: &mut [i16], frames: usize, accumulate: bool) {
        const INV_32768: f32 = 1.0 / 32768.0;
        let max_f = frames.min(in_pcm.len() / 2).min(out_pcm.len() / 2);
        let d_int = self.delay_int;
        let d_frac = self.delay_frac;
        let do_eq = self.eq_enabled;
        let l_gain = self.l_gain;
        let r_gain = self.r_gain;
        let mut wr = self.delay_wr;

        for f in 0..max_f {
            let idx = f * 2;
            let mut l = (in_pcm[idx] as f32) * INV_32768;
            let mut r = (in_pcm[idx + 1] as f32) * INV_32768;

            if do_eq {
                l = self.st_l[0].step(l, &self.coeffs[0]);
                l = self.st_l[1].step(l, &self.coeffs[1]);
                l = self.st_l[2].step(l, &self.coeffs[2]);
                l = self.st_l[3].step(l, &self.coeffs[3]);
                l = self.st_l[4].step(l, &self.coeffs[4]);

                r = self.st_r[0].step(r, &self.coeffs[0]);
                r = self.st_r[1].step(r, &self.coeffs[1]);
                r = self.st_r[2].step(r, &self.coeffs[2]);
                r = self.st_r[3].step(r, &self.coeffs[3]);
                r = self.st_r[4].step(r, &self.coeffs[4]);
            }

            // Fractional L-channel Time Alignment ring buffer
            self.delay_l[wr] = l;
            if d_int > 0 || d_frac > 0.0 {
                let p0 = wr.wrapping_sub(d_int) & DELAY_RING_MASK;
                let p1 = wr.wrapping_sub(d_int + 1) & DELAY_RING_MASK;
                l = self.delay_l[p0] * (1.0 - d_frac) + self.delay_l[p1] * d_frac;
            }
            wr = (wr + 1) & DELAY_RING_MASK;

            let yl = soft_limit(l * l_gain);
            let yr = soft_limit(r * r_gain);

            let sl = (yl * 32767.0) as i32;
            let sr = (yr * 32767.0) as i32;

            if accumulate {
                out_pcm[idx] = (out_pcm[idx] as i32 + sl).clamp(-32768, 32767) as i16;
                out_pcm[idx + 1] = (out_pcm[idx + 1] as i32 + sr).clamp(-32768, 32767) as i16;
            } else {
                out_pcm[idx] = sl.clamp(-32768, 32767) as i16;
                out_pcm[idx + 1] = sr.clamp(-32768, 32767) as i16;
            }
        }
        self.delay_wr = wr;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn delay_and_trim_match_1_30ms_at_48khz() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        let mut inp = [0i16; 256 * 2];
        let mut out = [0i16; 256 * 2];
        // Unit impulse at frame 10 on L and R
        inp[10 * 2] = 20000;
        inp[10 * 2 + 1] = 20000;
        eng.process_i16(&inp, &mut out, 256, false);

        // R arrives immediately at frame 10 with unity gain
        assert!((out[10 * 2 + 1] - 20000).abs() <= 2, "R={}", out[10 * 2 + 1]);
        // L is delayed by 62.4 samples -> split across frames 72 (0.6) and 73 (0.4), scaled by -1.0 dB (~0.89125)
        let l72 = out[72 * 2] as f32;
        let l73 = out[73 * 2] as f32;
        let expected_total = 20000.0 * 0.8912509;
        assert!((l72 + l73 - expected_total).abs() < 20.0, "l72={} l73={}", l72, l73);
        assert!((l72 / (l72 + l73) - 0.6).abs() < 0.02);
    }

    #[test]
    fn eq_cascade_is_stable_and_bounded_at_48k_and_44k1() {
        for &sr in &[48000u32, 44100u32] {
            let mut eng = CivicDspEngine::new(sr);
            let mut buf = [0i16; 512 * 2];
            for i in 0..512 {
                let phase = 2.0 * core::f32::consts::PI * 1000.0 * (i as f32) / (sr as f32);
                let s = (phase.sin() * 28000.0) as i16;
                buf[i * 2] = s;
                buf[i * 2 + 1] = s;
            }
            let mut out = [0i16; 512 * 2];
            eng.process_i16(&buf, &mut out, 512, false);
            let peak = out.iter().map(|&v| (v as i32).abs()).max().unwrap();
            assert!(peak > 15000 && peak <= 32767, "sr={} peak={}", sr, peak);
        }
    }

    #[test]
    fn soft_limiter_never_clips_full_scale_overdrive() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_driver_ta(0.0, 1.4);
        let inp = [32767i16, -32768i16, 32767, -32768];
        let mut out = [0i16; 4];
        eng.process_i16(&inp, &mut out, 2, false);
        assert!(out[0] > 30000);
        assert!(out[1] < -30000 && out[1] >= -32767);
    }
}
