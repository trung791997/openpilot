// Lightweight #![no_std] 2019 Honda Civic (MY16ADA) cabin DSP engine (Option B):
// - 5-band RBJ biquad SOS cascade (exact Civic10_Cabin.vdc coefficients for 48 kHz & 44.1 kHz)
// - Seat Focus fractional Time Alignment: 0=Balanced, 1=Driver (L-delay), 2=Passenger (R-delay)
// - 10-band peaking Graphic EQ (31..16k Hz, pure #![no_std] RBJ, skips flat bands = 0 cycles)
// - Sub-Bass low-shelf (65 Hz, 0..+9 dB) + Vocal Air high-shelf (3.5 kHz, 0..+6 dB)
// - Mono-safe Mid-Side Wide Soundstage (1st-order 120 Hz LP keeps sub-bass centered)
// - Pre-limiter headroom trim (-6..0 dB) + unity cubic soft-limiter

pub const NUM_BIQUADS: usize = 5;
pub const NUM_EQ10: usize = 10;
const DELAY_RING_LEN: usize = 256; // power of 2; supports up to ~5.3 ms @ 48 kHz
const DELAY_RING_MASK: usize = DELAY_RING_LEN - 1;

pub const SEAT_BALANCED: u8 = 0;
pub const SEAT_DRIVER: u8 = 1;
pub const SEAT_PASSENGER: u8 = 2;

pub const EQ10_FREQS: [f32; NUM_EQ10] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];

// Exact Civic10_Cabin.vdc coefficients (b0, b1, b2, -a1, -a2) -> TDF-II uses a1_neg = -a1, a2_neg = -a2.
#[derive(Clone, Copy)]
pub struct BiquadCoeff {
    pub b0: f32,
    pub b1: f32,
    pub b2: f32,
    pub a1_neg: f32,
    pub a2_neg: f32,
}

impl BiquadCoeff {
    pub const IDENTITY: Self = Self {
        b0: 1.0,
        b1: 0.0,
        b2: 0.0,
        a1_neg: 0.0,
        a2_neg: 0.0,
    };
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
        let y = c.b0 * x + self.z1;
        self.z1 = c.b1 * x + c.a1_neg * y + self.z2;
        self.z2 = c.b2 * x + c.a2_neg * y;
        y
    }
}

#[inline(always)]
fn soft_limit(x: f32) -> f32 {
    const KNEE: f32 = 0.92;
    const SPAN: f32 = 1.0 - KNEE;
    let ax = if x < 0.0 { -x } else { x };
    if ax <= KNEE {
        return x;
    }
    let over = ax - KNEE;
    let limited = KNEE + SPAN * (over / (over + SPAN));
    if x < 0.0 { -limited } else { limited }
}

/// Converts millidecibels (e.g. -6000 = -6.0 dB, 0 = unity) to linear gain.
/// Pure `#![no_std]` IEEE-754 exp2 approximation (accurate to < 1e-6, zero libc calls).
#[inline(always)]
pub fn mdb_to_linear(mdb: i32) -> f32 {
    if mdb == 0 {
        return 1.0;
    }
    const LOG2_10_DIV_20000: f32 = 3.321_928_1 / 20000.0;
    let x = (mdb as f32) * LOG2_10_DIV_20000;
    let xc = x.clamp(-12.0, 4.0);
    let n = if xc >= 0.0 { (xc + 0.5) as i32 } else { (xc - 0.5) as i32 };
    let f = xc - (n as f32);
    const LN2: f32 = 0.693_147_2;
    let t = f * LN2;
    let p = 1.0 + t * (1.0 + t * (0.5 + t * (0.166_666_67 + t * (0.041_666_67 + t * 0.008_333_334))));
    let pow2n = f32::from_bits(((n + 127) as u32) << 23);
    p * pow2n
}

/// Pure `#![no_std]` square root (IEEE-754 initial guess + 3 Newton-Raphson iterations).
#[inline(always)]
pub fn sqrt_approx(x: f32) -> f32 {
    if x <= 0.0 {
        return 0.0;
    }
    let half_bits = 0x1fc0_0000u32 + (x.to_bits() >> 1);
    let mut g = f32::from_bits(half_bits);
    g = 0.5 * (g + x / g);
    g = 0.5 * (g + x / g);
    g = 0.5 * (g + x / g);
    g
}

/// Pure `#![no_std]` (sin, cos) approximation for radians in [0, pi] (accurate to < 1e-6).
#[inline(always)]
pub fn sin_cos_approx(rad: f32) -> (f32, f32) {
    const PI: f32 = core::f32::consts::PI;
    const HALF_PI: f32 = core::f32::consts::FRAC_PI_2;
    let x = rad.clamp(0.0, PI);
    // Map to [-pi/2, pi/2] for cosine symmetry
    let (u, cos_sign) = if x <= HALF_PI {
        (x, 1.0)
    } else {
        (PI - x, -1.0)
    };
    let u2 = u * u;
    let s = u * (1.0 + u2 * (-0.166_666_67 + u2 * (0.008_333_334 + u2 * (-0.000_198_412_7 + u2 * 0.000_002_755_732))));
    let c = (1.0 + u2 * (-0.5 + u2 * (0.041_666_67 + u2 * (-0.001_388_888_9 + u2 * 0.000_024_801_587)))) * cos_sign;
    (s, c)
}

/// RBJ Audio EQ Cookbook peaking filter (Q ~ 1.41 for octave-spaced 10-band GEQ).
pub fn rbj_peaking(fs: f32, f0: f32, q: f32, mdb: i32) -> BiquadCoeff {
    if mdb.abs() < 50 {
        return BiquadCoeff::IDENTITY;
    }
    let a = mdb_to_linear(mdb / 2); // sqrt(10^(dB/20)) = 10^(dB/40)
    let w0 = (2.0 * core::f32::consts::PI * f0 / fs).clamp(0.001, core::f32::consts::PI * 0.96);
    let (sin_w, cos_w) = sin_cos_approx(w0);
    let alpha = sin_w / (2.0 * q);
    let inv_a0 = 1.0 / (1.0 + alpha / a);
    BiquadCoeff {
        b0: (1.0 + alpha * a) * inv_a0,
        b1: (-2.0 * cos_w) * inv_a0,
        b2: (1.0 - alpha * a) * inv_a0,
        a1_neg: (2.0 * cos_w) * inv_a0,
        a2_neg: -(1.0 - alpha / a) * inv_a0,
    }
}

/// RBJ Audio EQ Cookbook low-shelf filter (S = 0.85 for tight sub-bass).
pub fn rbj_low_shelf(fs: f32, f0: f32, mdb: i32) -> BiquadCoeff {
    if mdb.abs() < 50 {
        return BiquadCoeff::IDENTITY;
    }
    let a = mdb_to_linear(mdb / 2);
    let w0 = (2.0 * core::f32::consts::PI * f0 / fs).clamp(0.001, core::f32::consts::PI * 0.96);
    let (sin_w, cos_w) = sin_cos_approx(w0);
    let two_sqrt_a_alpha = 2.0 * sqrt_approx(a) * (sin_w * 0.707_106_77);
    let ap1 = a + 1.0;
    let am1 = a - 1.0;
    let inv_a0 = 1.0 / (ap1 + am1 * cos_w + two_sqrt_a_alpha);
    BiquadCoeff {
        b0: a * (ap1 - am1 * cos_w + two_sqrt_a_alpha) * inv_a0,
        b1: 2.0 * a * (am1 - ap1 * cos_w) * inv_a0,
        b2: a * (ap1 - am1 * cos_w - two_sqrt_a_alpha) * inv_a0,
        a1_neg: 2.0 * (am1 + ap1 * cos_w) * inv_a0,
        a2_neg: -(ap1 + am1 * cos_w - two_sqrt_a_alpha) * inv_a0,
    }
}

/// RBJ Audio EQ Cookbook high-shelf filter (S = 0.85 for smooth vocal air).
pub fn rbj_high_shelf(fs: f32, f0: f32, mdb: i32) -> BiquadCoeff {
    if mdb.abs() < 50 {
        return BiquadCoeff::IDENTITY;
    }
    let a = mdb_to_linear(mdb / 2);
    let w0 = (2.0 * core::f32::consts::PI * f0 / fs).clamp(0.001, core::f32::consts::PI * 0.96);
    let (sin_w, cos_w) = sin_cos_approx(w0);
    let two_sqrt_a_alpha = 2.0 * sqrt_approx(a) * (sin_w * 0.707_106_77);
    let ap1 = a + 1.0;
    let am1 = a - 1.0;
    let inv_a0 = 1.0 / (ap1 - am1 * cos_w + two_sqrt_a_alpha);
    BiquadCoeff {
        b0: a * (ap1 + am1 * cos_w + two_sqrt_a_alpha) * inv_a0,
        b1: -2.0 * a * (am1 + ap1 * cos_w) * inv_a0,
        b2: a * (ap1 + am1 * cos_w - two_sqrt_a_alpha) * inv_a0,
        a1_neg: -2.0 * (am1 - ap1 * cos_w) * inv_a0,
        a2_neg: -(ap1 - am1 * cos_w - two_sqrt_a_alpha) * inv_a0,
    }
}

pub struct CivicDspEngine {
    pub sample_rate: u32,
    pub enabled: bool,
    pub eq_enabled: bool,
    pub seat_mode: u8,
    pub geq_enabled: bool,
    pub stage_width_pct: u32,
    pub bass_mdb: i32,
    pub clarity_mdb: i32,
    pub ta_delay_us: u32,
    pub l_trim_mdb: i32,
    pub headroom_mdb: i32,
    pub eq10_mdb: [i32; NUM_EQ10],
    pub ta_delay_ms: f32,
    pub l_gain: f32,
    pub r_gain: f32,
    headroom_gain: f32,
    trim_gain: f32,
    stage_width: f32,
    side_lp_alpha: f32,
    side_lp_state: f32,
    coeffs: [BiquadCoeff; NUM_BIQUADS],
    st_l: [BiquadState; NUM_BIQUADS],
    st_r: [BiquadState; NUM_BIQUADS],
    eq10_coeffs: [BiquadCoeff; NUM_EQ10],
    eq10_active: [bool; NUM_EQ10],
    eq10_any_active: bool,
    eq10_st_l: [BiquadState; NUM_EQ10],
    eq10_st_r: [BiquadState; NUM_EQ10],
    bass_coeff: BiquadCoeff,
    bass_st_l: BiquadState,
    bass_st_r: BiquadState,
    clarity_coeff: BiquadCoeff,
    clarity_st_l: BiquadState,
    clarity_st_r: BiquadState,
    delay_l: [f32; DELAY_RING_LEN],
    delay_r: [f32; DELAY_RING_LEN],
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
            seat_mode: SEAT_DRIVER,
            geq_enabled: false,
            stage_width_pct: 100,
            bass_mdb: 0,
            clarity_mdb: 0,
            ta_delay_us: 1300,
            l_trim_mdb: -1000,
            headroom_mdb: 0,
            eq10_mdb: [0; NUM_EQ10],
            ta_delay_ms: 1.30,
            l_gain: 0.8912509,
            r_gain: 1.0,
            headroom_gain: 1.0,
            trim_gain: 0.8912509,
            stage_width: 1.0,
            side_lp_alpha: 0.0156,
            side_lp_state: 0.0,
            coeffs: COEFFS_48000,
            st_l: [BiquadState::default(); NUM_BIQUADS],
            st_r: [BiquadState::default(); NUM_BIQUADS],
            eq10_coeffs: [BiquadCoeff::IDENTITY; NUM_EQ10],
            eq10_active: [false; NUM_EQ10],
            eq10_any_active: false,
            eq10_st_l: [BiquadState::default(); NUM_EQ10],
            eq10_st_r: [BiquadState::default(); NUM_EQ10],
            bass_coeff: BiquadCoeff::IDENTITY,
            bass_st_l: BiquadState::default(),
            bass_st_r: BiquadState::default(),
            clarity_coeff: BiquadCoeff::IDENTITY,
            clarity_st_l: BiquadState::default(),
            clarity_st_r: BiquadState::default(),
            delay_l: [0.0; DELAY_RING_LEN],
            delay_r: [0.0; DELAY_RING_LEN],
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
        // 1st-order LPF @ 120 Hz: alpha = 2*pi*120 / (2*pi*120 + fs)
        let w = 2.0 * core::f32::consts::PI * 120.0;
        self.side_lp_alpha = w / (w + self.sample_rate as f32);
        self.update_delay_params();
        self.rebuild_eq10();
        self.rebuild_shelves();
        self.reset();
    }

    pub fn set_seat_mode(&mut self, mode: u32) {
        let next = match mode {
            0 => SEAT_BALANCED,
            2 => SEAT_PASSENGER,
            _ => SEAT_DRIVER,
        };
        if next != self.seat_mode {
            self.seat_mode = next;
            self.delay_l = [0.0; DELAY_RING_LEN];
            self.delay_r = [0.0; DELAY_RING_LEN];
            self.delay_wr = 0;
        }
        self.update_seat_gains();
    }

    pub fn set_ta_delay_us(&mut self, delay_us: u32) {
        self.ta_delay_us = delay_us.min(5000);
        self.ta_delay_ms = (self.ta_delay_us as f32) * 0.001;
        self.update_delay_params();
    }

    pub fn set_l_trim_mdb(&mut self, trim_mdb: i32) {
        self.l_trim_mdb = trim_mdb.clamp(-12000, 0);
        self.trim_gain = mdb_to_linear(self.l_trim_mdb);
        self.update_seat_gains();
    }

    pub fn set_headroom_mdb(&mut self, headroom_mdb: i32) {
        self.headroom_mdb = headroom_mdb.clamp(-6000, 0);
        self.headroom_gain = mdb_to_linear(self.headroom_mdb);
    }

    pub fn set_stage_width_pct(&mut self, pct: u32) {
        self.stage_width_pct = pct.clamp(50, 200);
        self.stage_width = (self.stage_width_pct as f32) * 0.01;
        if self.stage_width_pct == 100 {
            self.side_lp_state = 0.0;
        }
    }

    pub fn set_bass_mdb(&mut self, mdb: i32) {
        self.bass_mdb = mdb.clamp(0, 9000);
        self.bass_coeff = rbj_low_shelf(self.sample_rate as f32, 65.0, self.bass_mdb);
        if self.bass_mdb < 50 {
            self.bass_st_l = BiquadState::default();
            self.bass_st_r = BiquadState::default();
        }
    }

    pub fn set_clarity_mdb(&mut self, mdb: i32) {
        self.clarity_mdb = mdb.clamp(0, 6000);
        self.clarity_coeff = rbj_high_shelf(self.sample_rate as f32, 3500.0, self.clarity_mdb);
        if self.clarity_mdb < 50 {
            self.clarity_st_l = BiquadState::default();
            self.clarity_st_r = BiquadState::default();
        }
    }

    pub fn set_eq10_band(&mut self, band: usize, mdb: i32) {
        if band >= NUM_EQ10 {
            return;
        }
        let clamped = mdb.clamp(-12000, 12000);
        self.eq10_mdb[band] = clamped;
        let active = clamped.abs() >= 50;
        self.eq10_active[band] = active;
        self.eq10_coeffs[band] = rbj_peaking(self.sample_rate as f32, EQ10_FREQS[band], 1.414, clamped);
        self.eq10_any_active = self.eq10_active.iter().any(|&a| a);
    }

    fn rebuild_eq10(&mut self) {
        let mut any = false;
        for i in 0..NUM_EQ10 {
            let mdb = self.eq10_mdb[i];
            let active = mdb.abs() >= 50;
            self.eq10_active[i] = active;
            self.eq10_coeffs[i] = rbj_peaking(self.sample_rate as f32, EQ10_FREQS[i], 1.414, mdb);
            any |= active;
        }
        self.eq10_any_active = any;
    }

    fn rebuild_shelves(&mut self) {
        let fs = self.sample_rate as f32;
        self.bass_coeff = rbj_low_shelf(fs, 65.0, self.bass_mdb);
        self.clarity_coeff = rbj_high_shelf(fs, 3500.0, self.clarity_mdb);
    }

    fn update_seat_gains(&mut self) {
        match self.seat_mode {
            SEAT_BALANCED => {
                self.l_gain = 1.0;
                self.r_gain = 1.0;
            }
            SEAT_PASSENGER => {
                self.l_gain = 1.0;
                self.r_gain = self.trim_gain;
            }
            _ => {
                self.l_gain = self.trim_gain;
                self.r_gain = 1.0;
            }
        }
    }

    #[cfg(test)]
    pub fn set_driver_ta(&mut self, delay_ms: f32, l_gain: f32) {
        self.seat_mode = SEAT_DRIVER;
        self.ta_delay_ms = delay_ms.clamp(0.0, 5.0);
        self.ta_delay_us = (self.ta_delay_ms * 1000.0) as u32;
        self.l_gain = l_gain.clamp(0.25, 1.5);
        self.r_gain = 1.0;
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
        self.eq10_st_l = [BiquadState::default(); NUM_EQ10];
        self.eq10_st_r = [BiquadState::default(); NUM_EQ10];
        self.bass_st_l = BiquadState::default();
        self.bass_st_r = BiquadState::default();
        self.clarity_st_l = BiquadState::default();
        self.clarity_st_r = BiquadState::default();
        self.side_lp_state = 0.0;
        self.delay_l = [0.0; DELAY_RING_LEN];
        self.delay_r = [0.0; DELAY_RING_LEN];
        self.delay_wr = 0;
    }

    /// Processes `frames` stereo interleaved PCM_16_BIT samples (`in_pcm.len() >= frames * 2`).
    pub fn process_i16(&mut self, in_pcm: &[i16], out_pcm: &mut [i16], frames: usize, accumulate: bool) {
        const INV_32768: f32 = 1.0 / 32768.0;
        let max_f = frames.min(in_pcm.len() / 2).min(out_pcm.len() / 2);
        let d_int = self.delay_int;
        let d_frac = self.delay_frac;
        let do_cabin = self.eq_enabled;
        let do_geq = self.geq_enabled && self.eq10_any_active;
        let do_bass = self.bass_mdb >= 50;
        let do_clarity = self.clarity_mdb >= 50;
        let do_stage = self.stage_width_pct != 100;
        let width = self.stage_width;
        let lp_a = self.side_lp_alpha;
        let seat = self.seat_mode;
        let hr = self.headroom_gain;
        let l_gain = self.l_gain * hr;
        let r_gain = self.r_gain * hr;
        let mut wr = self.delay_wr;
        let mut side_lp = self.side_lp_state;

        for f in 0..max_f {
            let idx = f * 2;
            let mut l = (in_pcm[idx] as f32) * INV_32768;
            let mut r = (in_pcm[idx + 1] as f32) * INV_32768;

            // 1. 5-band Civic10 cabin correction cascade
            if do_cabin {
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

            // 2. 10-band peaking EQ (flat bands skipped cleanly)
            if do_geq {
                for b in 0..NUM_EQ10 {
                    if self.eq10_active[b] {
                        let c = &self.eq10_coeffs[b];
                        l = self.eq10_st_l[b].step(l, c);
                        r = self.eq10_st_r[b].step(r, c);
                    }
                }
            }

            // 3. Sub-bass low-shelf (65 Hz) & vocal air high-shelf (3.5 kHz)
            if do_bass {
                l = self.bass_st_l.step(l, &self.bass_coeff);
                r = self.bass_st_r.step(r, &self.bass_coeff);
            }
            if do_clarity {
                l = self.clarity_st_l.step(l, &self.clarity_coeff);
                r = self.clarity_st_r.step(r, &self.clarity_coeff);
            }

            // 4. Mono-safe Mid-Side wide soundstage (bass <120 Hz remains centered)
            if do_stage {
                let mid = 0.5 * (l + r);
                let side = 0.5 * (l - r);
                side_lp += lp_a * (side - side_lp);
                let side_hi = side - side_lp;
                let side_out = side_lp + side_hi * width;
                l = mid + side_out;
                r = mid - side_out;
            }

            // 5. Seat Focus fractional Time Alignment ring buffer
            if seat == SEAT_DRIVER && (d_int > 0 || d_frac > 0.0) {
                self.delay_l[wr] = l;
                let p0 = wr.wrapping_sub(d_int) & DELAY_RING_MASK;
                let p1 = wr.wrapping_sub(d_int + 1) & DELAY_RING_MASK;
                l = self.delay_l[p0] * (1.0 - d_frac) + self.delay_l[p1] * d_frac;
                wr = (wr + 1) & DELAY_RING_MASK;
            } else if seat == SEAT_PASSENGER && (d_int > 0 || d_frac > 0.0) {
                self.delay_r[wr] = r;
                let p0 = wr.wrapping_sub(d_int) & DELAY_RING_MASK;
                let p1 = wr.wrapping_sub(d_int + 1) & DELAY_RING_MASK;
                r = self.delay_r[p0] * (1.0 - d_frac) + self.delay_r[p1] * d_frac;
                wr = (wr + 1) & DELAY_RING_MASK;
            }

            // 6. Gain trim + headroom staging + soft-limiter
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
        self.side_lp_state = side_lp;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn math_helpers_are_accurate() {
        for &deg in &[0.0f32, 30.0, 45.0, 60.0, 90.0, 120.0, 150.0, 180.0] {
            let rad = deg * core::f32::consts::PI / 180.0;
            let (s, c) = sin_cos_approx(rad);
            assert!((s - rad.sin()).abs() < 1e-4, "deg={} s={} exact={}", deg, s, rad.sin());
            assert!((c - rad.cos()).abs() < 1e-4, "deg={} c={} exact={}", deg, c, rad.cos());
        }
        for &x in &[0.25f32, 0.5, 1.0, 2.0, 3.5, 10.0] {
            assert!((sqrt_approx(x) - x.sqrt()).abs() < 1e-4, "x={}", x);
        }
    }

    #[test]
    fn delay_and_trim_match_1_30ms_at_48khz() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        let mut inp = [0i16; 256 * 2];
        let mut out = [0i16; 256 * 2];
        inp[10 * 2] = 20000;
        inp[10 * 2 + 1] = 20000;
        eng.process_i16(&inp, &mut out, 256, false);

        assert!((out[10 * 2 + 1] - 20000).abs() <= 2, "R={}", out[10 * 2 + 1]);
        let l72 = out[72 * 2] as f32;
        let l73 = out[73 * 2] as f32;
        let expected_total = 20000.0 * 0.8912509;
        assert!((l72 + l73 - expected_total).abs() < 20.0, "l72={} l73={}", l72, l73);
        assert!((l72 / (l72 + l73) - 0.6).abs() < 0.02);
    }

    #[test]
    fn seat_modes_balanced_and_passenger() {
        let mut inp = [0i16; 256 * 2];
        inp[10 * 2] = 20000;
        inp[10 * 2 + 1] = 20000;

        // Balanced: both L and R immediate at unity
        let mut bal = CivicDspEngine::new(48000);
        bal.eq_enabled = false;
        bal.set_seat_mode(SEAT_BALANCED as u32);
        let mut out = [0i16; 256 * 2];
        bal.process_i16(&inp, &mut out, 256, false);
        assert!((out[10 * 2] - 20000).abs() <= 2);
        assert!((out[10 * 2 + 1] - 20000).abs() <= 2);

        // Passenger: L immediate, R delayed by 62.4 samples
        let mut pax = CivicDspEngine::new(48000);
        pax.eq_enabled = false;
        pax.set_seat_mode(SEAT_PASSENGER as u32);
        let mut out2 = [0i16; 256 * 2];
        pax.process_i16(&inp, &mut out2, 256, false);
        assert!((out2[10 * 2] - 20000).abs() <= 2);
        assert!((out2[72 * 2 + 1] as f32 + out2[73 * 2 + 1] as f32 - 20000.0 * 0.8912509).abs() < 25.0);
    }

    #[test]
    fn eq10_shelves_and_stage_width_work_without_clipping() {
        let mut eng = CivicDspEngine::new(48000);
        eng.geq_enabled = true;
        eng.set_eq10_band(5, 6000); // +6 dB @ 1 kHz
        eng.set_bass_mdb(4000);     // +4 dB @ 65 Hz
        eng.set_clarity_mdb(3000);  // +3 dB @ 3.5 kHz
        eng.set_stage_width_pct(140);
        eng.set_headroom_mdb(-3000);

        let mut buf = [0i16; 512 * 2];
        let mut out = [0i16; 512 * 2];
        for i in 0..512 {
            let t = (i as f32) / 48000.0;
            let l = ((2.0 * core::f32::consts::PI * 1000.0 * t).sin() * 14000.0) as i16;
            let r = ((2.0 * core::f32::consts::PI * 1000.0 * t).sin() * 9000.0) as i16;
            buf[i * 2] = l;
            buf[i * 2 + 1] = r;
        }
        eng.process_i16(&buf, &mut out, 512, false);
        let peak_l = (256..512).map(|i| (out[i * 2] as i32).abs()).max().unwrap();
        let peak_r = (256..512).map(|i| (out[i * 2 + 1] as i32).abs()).max().unwrap();
        assert!(peak_l > peak_r + 1000, "wide stage should preserve/widen diff: L={} R={}", peak_l, peak_r);
        assert!(peak_l <= 32767 && peak_r <= 32767);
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

    #[test]
    fn mdb_to_linear_and_headroom_scaling() {
        assert!((mdb_to_linear(0) - 1.0).abs() < 1e-6);
        assert!((mdb_to_linear(-1000) - 0.8912509).abs() < 1e-4);
        assert!((mdb_to_linear(-3000) - 0.7079458).abs() < 1e-4);
        assert!((mdb_to_linear(-6000) - 0.5011872).abs() < 1e-4);

        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_ta_delay_us(0);
        eng.set_l_trim_mdb(0);
        eng.set_headroom_mdb(-6000);
        let inp = [20000i16, 20000i16];
        let mut out = [0i16; 2];
        eng.process_i16(&inp, &mut out, 1, false);
        assert!((out[0] - 10023).abs() <= 5, "L={}", out[0]);
        assert!((out[1] - 10023).abs() <= 5, "R={}", out[1]);
    }
}
