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
const AP1_LEN: usize = 139;
const AP2_LEN: usize = 251;
const AP_GAIN: f32 = 0.5;
const DENORMAL_FLOOR: f32 = 1e-20;

#[inline(always)]
fn flush_denormal(x: f32) -> f32 {
    if x.abs() < DENORMAL_FLOOR { 0.0 } else { x }
}

pub const SEAT_BALANCED: u8 = 0;
pub const SEAT_DRIVER: u8 = 1;
pub const SEAT_PASSENGER: u8 = 2;

pub const HF_RESTORE_AUTO: u32 = 101;
pub const STREAM_IDLE: u8 = 0;
pub const STREAM_SPEECH: u8 = 1;
pub const STREAM_HIRES: u8 = 2;
pub const STREAM_HIGH_LOSSY: u8 = 3;
pub const STREAM_STD_LOSSY: u8 = 4;
pub const STREAM_HEAVY_LOSSY: u8 = 5;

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

/// RBJ constant-0-dB-peak 2nd-order bandpass filter.
pub fn rbj_bandpass(fs: f32, f0: f32, q: f32) -> BiquadCoeff {
    let w0 = (2.0 * core::f32::consts::PI * f0 / fs).clamp(0.001, core::f32::consts::PI * 0.96);
    let (sin_w, cos_w) = sin_cos_approx(w0);
    let alpha = sin_w / (2.0 * q);
    let inv_a0 = 1.0 / (1.0 + alpha);
    BiquadCoeff {
        b0: alpha * inv_a0,
        b1: 0.0,
        b2: -alpha * inv_a0,
        a1_neg: 2.0 * cos_w * inv_a0,
        a2_neg: -(1.0 - alpha) * inv_a0,
    }
}

/// RBJ 2nd-order Butterworth high-pass filter.
pub fn rbj_highpass(fs: f32, f0: f32, q: f32) -> BiquadCoeff {
    let w0 = (2.0 * core::f32::consts::PI * f0 / fs).clamp(0.001, core::f32::consts::PI * 0.96);
    let (sin_w, cos_w) = sin_cos_approx(w0);
    let alpha = sin_w / (2.0 * q);
    let inv_a0 = 1.0 / (1.0 + alpha);
    let one_plus_cos = 1.0 + cos_w;
    BiquadCoeff {
        b0: 0.5 * one_plus_cos * inv_a0,
        b1: -one_plus_cos * inv_a0,
        b2: 0.5 * one_plus_cos * inv_a0,
        a1_neg: 2.0 * cos_w * inv_a0,
        a2_neg: -(1.0 - alpha) * inv_a0,
    }
}

/// RBJ 2nd-order Butterworth low-pass filter.
pub fn rbj_lowpass(fs: f32, f0: f32, q: f32) -> BiquadCoeff {
    let w0 = (2.0 * core::f32::consts::PI * f0 / fs).clamp(0.001, core::f32::consts::PI * 0.96);
    let (sin_w, cos_w) = sin_cos_approx(w0);
    let alpha = sin_w / (2.0 * q);
    let inv_a0 = 1.0 / (1.0 + alpha);
    let one_minus_cos = 1.0 - cos_w;
    BiquadCoeff {
        b0: 0.5 * one_minus_cos * inv_a0,
        b1: one_minus_cos * inv_a0,
        b2: 0.5 * one_minus_cos * inv_a0,
        a1_neg: 2.0 * cos_w * inv_a0,
        a2_neg: -(1.0 - alpha) * inv_a0,
    }
}

pub struct CivicDspEngine {
    pub sample_rate: u32,
    pub enabled: bool,
    pub eq_enabled: bool,
    pub seat_mode: u8,
    pub geq_enabled: bool,
    pub stage_width_pct: u32,
    pub neural_surround_pct: u32,
    pub hf_restore_pct: u32,
    pub punch_pct: u32,
    pub virtual_bass_pct: u32,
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
    neural_depth: f32,
    neural_target_depth: f32,
    neural_ap_mix: f32,
    neural_slew_alpha: f32,
    hf_depth: f32,
    hf_target_depth: f32,
    hf_env_src_l: f32,
    hf_env_src_r: f32,
    hf_env_in_l: f32,
    hf_env_in_r: f32,
    hf_bp_coeff: BiquadCoeff,
    hf_hp_coeff: BiquadCoeff,
    hf_bp_st_l: BiquadState,
    hf_bp_st_r: BiquadState,
    hf_in_hp_st_l: BiquadState,
    hf_in_hp_st_r: BiquadState,
    hf_syn_hp_st_l: BiquadState,
    hf_syn_hp_st_r: BiquadState,
    side_lp_alpha: f32,
    side_lp_state: f32,
    env_alpha: f32,
    env_mid: f32,
    env_side: f32,
    ap1_buf: [f32; AP1_LEN],
    ap2_buf: [f32; AP2_LEN],
    ap1_idx: usize,
    ap2_idx: usize,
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
    dsee: crate::dsee::DseeHxEngine,
    // Research-backed AI spectral + temporal stream analyzer (runs only in DSEE/Rust HF Auto)
    ai_low_alpha: f32,
    ai_low_lp: f32,
    ai_voice_coeff: BiquadCoeff,
    ai_voice_st: BiquadState,
    ai_b1_coeff: BiquadCoeff, // 8-12 kHz reference band
    ai_b2_coeff: BiquadCoeff, // 12.7-15.8 kHz (below 16 kHz 128k MP3/AAC wall)
    ai_b3_coeff: BiquadCoeff, // >16.8 kHz (above 128k brickwall, high-bitrate/lossless air)
    ai_b1_st: BiquadState,
    ai_b2_st: BiquadState,
    ai_b3_st: BiquadState,
    ai_b3_st2: BiquadState,
    ai_env_alpha: f32,
    ai_e_total: f32,
    ai_e_low: f32,
    ai_e_voice: f32,
    ai_e_b1: f32,
    ai_e_b2: f32,
    ai_e_b3: f32,
    // Extra acoustic features for tiny AI Director (mid-bass 85-220 Hz, stereo width, crest)
    ai_mb_coeff: BiquadCoeff,
    ai_mb_st: BiquadState,
    ai_e_mb: f32,
    ai_e_side: f32,
    ai_blk_peak: f32,
    ai_crest: f32,
    // 5.5s track-level peak-hold ratios (distinguishes brickwall cutoff from natural roll-off)
    ai_peak_r21: f32,
    ai_peak_r32: f32,
    ai_peak_r31: f32,
    ai_peak_attack: f32,
    ai_peak_decay: f32,
    // Scheirer & Slaney (1997) 4 Hz syllabic modulation + MLER speech/music discriminator
    ai_blk_e_sum: f32,
    ai_mean_rms: f32,
    ai_mler: f32,
    ai_mod4_coeff: BiquadCoeff,
    ai_mod4_st: BiquadState,
    ai_mod4_e: f32,
    ai_hop_a_1000: f32,
    ai_hop_a_1200: f32,
    ai_hop_a_1500: f32,
    ai_speech_conf: f32,
    ai_is_speech: bool,
    ai_music_hold: u16,
    ai_hold_init_hops: u16,
    ai_hold_up_hops: u16,
    ai_slew_up: f32,
    ai_slew_down: f32,
    ai_target: f32,
    ai_mix: f32,
    ai_stream_class: u8,
    ai_frame_ctr: u16,
    last_dsee_mix: f32,
    // Dynamic Punch (SPL-style dual-envelope transient shaper)
    punch_depth: f32,
    punch_target: f32,
    punch_fast_a: f32,
    punch_slow_a: f32,
    punch_env_fast: f32,
    punch_env_slow: f32,
    // Psychoacoustic Virtual Sub-Bass (MaxxBass / Larsen & Aarts 30-90 Hz -> 85-220 Hz harmonics)
    vb_depth: f32,
    vb_target: f32,
    vb_env: f32,
    vb_hp_in_coeff: BiquadCoeff,
    vb_lp_in_coeff: BiquadCoeff,
    vb_hp_out_coeff: BiquadCoeff,
    vb_lp_out_coeff: BiquadCoeff,
    vb_hp_in_st: BiquadState,
    vb_lp_in_st: BiquadState,
    vb_hp_out_st: BiquadState,
    vb_lp_out_st: BiquadState,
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
            neural_surround_pct: 0,
            hf_restore_pct: 0,
            punch_pct: 0,
            virtual_bass_pct: 0,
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
            neural_depth: 0.0,
            neural_target_depth: 0.0,
            neural_ap_mix: 0.0,
            neural_slew_alpha: 0.00208,
            hf_depth: 0.0,
            hf_target_depth: 0.0,
            hf_env_src_l: 0.0,
            hf_env_src_r: 0.0,
            hf_env_in_l: 0.0,
            hf_env_in_r: 0.0,
            hf_bp_coeff: BiquadCoeff::IDENTITY,
            hf_hp_coeff: BiquadCoeff::IDENTITY,
            hf_bp_st_l: BiquadState::default(),
            hf_bp_st_r: BiquadState::default(),
            hf_in_hp_st_l: BiquadState::default(),
            hf_in_hp_st_r: BiquadState::default(),
            hf_syn_hp_st_l: BiquadState::default(),
            hf_syn_hp_st_r: BiquadState::default(),
            side_lp_alpha: 0.0156,
            side_lp_state: 0.0,
            env_alpha: 0.00052,
            env_mid: 0.0,
            env_side: 0.0,
            ap1_buf: [0.0; AP1_LEN],
            ap2_buf: [0.0; AP2_LEN],
            ap1_idx: 0,
            ap2_idx: 0,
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
            dsee: crate::dsee::DseeHxEngine::new(sample_rate),
            ai_low_alpha: 0.0316,
            ai_low_lp: 0.0,
            ai_voice_coeff: BiquadCoeff::IDENTITY,
            ai_voice_st: BiquadState::default(),
            ai_b1_coeff: BiquadCoeff::IDENTITY,
            ai_b2_coeff: BiquadCoeff::IDENTITY,
            ai_b3_coeff: BiquadCoeff::IDENTITY,
            ai_b1_st: BiquadState::default(),
            ai_b2_st: BiquadState::default(),
            ai_b3_st: BiquadState::default(),
            ai_b3_st2: BiquadState::default(),
            ai_env_alpha: 0.000173,
            ai_e_total: 0.0,
            ai_e_low: 0.0,
            ai_e_voice: 0.0,
            ai_e_b1: 0.0,
            ai_e_b2: 0.0,
            ai_e_b3: 0.0,
            ai_mb_coeff: BiquadCoeff::IDENTITY,
            ai_mb_st: BiquadState::default(),
            ai_e_mb: 0.0,
            ai_e_side: 0.0,
            ai_blk_peak: 0.0,
            ai_crest: 0.0,
            ai_peak_r21: 0.0,
            ai_peak_r32: 0.0,
            ai_peak_r31: 0.0,
            ai_peak_attack: 0.018,
            ai_peak_decay: 0.9995,
            ai_blk_e_sum: 0.0,
            ai_mean_rms: 0.0,
            ai_mler: 0.0,
            ai_mod4_coeff: BiquadCoeff::IDENTITY,
            ai_mod4_st: BiquadState::default(),
            ai_mod4_e: 0.0,
            ai_hop_a_1000: 0.00266,
            ai_hop_a_1200: 0.00222,
            ai_hop_a_1500: 0.00177,
            ai_speech_conf: 0.0,
            ai_is_speech: false,
            ai_music_hold: 0,
            ai_hold_init_hops: 45,
            ai_hold_up_hops: 225,
            ai_slew_up: 0.0000173,
            ai_slew_down: 0.000115,
            ai_target: 0.0,
            ai_mix: 0.0,
            ai_stream_class: STREAM_IDLE,
            ai_frame_ctr: 0,
            last_dsee_mix: 1.0,
            punch_depth: 0.0,
            punch_target: 0.0,
            punch_fast_a: 0.0069,
            punch_slow_a: 0.00046,
            punch_env_fast: 0.0,
            punch_env_slow: 0.0,
            vb_depth: 0.0,
            vb_target: 0.0,
            vb_env: 0.0,
            vb_hp_in_coeff: BiquadCoeff::IDENTITY,
            vb_lp_in_coeff: BiquadCoeff::IDENTITY,
            vb_hp_out_coeff: BiquadCoeff::IDENTITY,
            vb_lp_out_coeff: BiquadCoeff::IDENTITY,
            vb_hp_in_st: BiquadState::default(),
            vb_lp_in_st: BiquadState::default(),
            vb_hp_out_st: BiquadState::default(),
            vb_lp_out_st: BiquadState::default(),
        };
        eng.configure(sample_rate);
        eng
    }

    pub fn configure(&mut self, sample_rate: u32) {
        self.sample_rate = if sample_rate == 44100 { 44100 } else { 48000 };
        self.coeffs = if self.sample_rate == 44100 { COEFFS_44100 } else { COEFFS_48000 };
        let fs = self.sample_rate as f32;
        // 1st-order LPF @ 120 Hz: alpha = 2*pi*120 / (2*pi*120 + fs)
        let w = 2.0 * core::f32::consts::PI * 120.0;
        self.side_lp_alpha = w / (w + fs);
        // ~40 ms envelope follower for adaptive M/S steering
        self.env_alpha = 1.0 / (0.040 * fs + 1.0);
        // ~10 ms click-free slew for live Neural Surround / HF Restorer parameter changes
        self.neural_slew_alpha = 1.0 / (0.010 * fs + 1.0);
        // Alias-free clean-room HF restorer filters:
        // 6.0-9.8 kHz BP (pure 2nd harmonics land at 12.0-19.6 kHz < Nyquist) + 13.5 kHz Butterworth HP
        self.hf_bp_coeff = rbj_bandpass(fs, 7800.0, 1.8);
        self.hf_hp_coeff = rbj_highpass(fs, 13500.0, 0.707_106_77);
        // Research-backed AI spectral + temporal analyzer filters
        // 60 Hz sub-bass LPF (excludes 110-250 Hz male/female voice fundamentals while catching kick/bass)
        let w_low = 2.0 * core::f32::consts::PI * 60.0;
        self.ai_low_alpha = w_low / (w_low + fs);
        self.ai_mb_coeff = rbj_bandpass(fs, 140.0, 1.1);
        self.ai_voice_coeff = rbj_bandpass(fs, 1200.0, 0.70);
        self.ai_b1_coeff = rbj_bandpass(fs, 9800.0, 2.4);
        self.ai_b2_coeff = rbj_bandpass(fs, 14200.0, 4.5);
        // 4th-order cascaded HPF (2x biquad) at 17.6 kHz (48k) / 17.0 kHz (44.1k):
        // >20 dB rejection at 14.2 kHz so 128k MP3 (~16 kHz brickwall) never leaks into B3
        let b3_fc = if self.sample_rate == 44100 { 17000.0 } else { 17600.0 };
        self.ai_b3_coeff = rbj_highpass(fs, b3_fc, 0.707_106_77);
        self.ai_env_alpha = 1.0 / (0.120 * fs + 1.0);
        self.ai_slew_up = 1.0 / (1.20 * fs + 1.0);
        self.ai_slew_down = 1.0 / (0.18 * fs + 1.0);
        // Block-rate (128-frame hop = 375 Hz @ 48k, 344.5 Hz @ 44.1k) temporal speech features
        let f_hop = fs / 128.0;
        self.ai_mod4_coeff = rbj_bandpass(f_hop, 4.0, 1.2);
        self.ai_hop_a_1000 = 1.0 / (1.00 * f_hop + 1.0);
        self.ai_hop_a_1200 = 1.0 / (1.20 * f_hop + 1.0);
        self.ai_hop_a_1500 = 1.0 / (1.50 * f_hop + 1.0);
        // Fast ~150 ms attack (immune to 1-frame start-up transients) + ~5.5 s peak-hold decay
        self.ai_peak_attack = 1.0 / (0.15 * f_hop + 1.0);
        self.ai_peak_decay = 1.0 - (0.693_147_2 / (5.5 * f_hop));
        // Sample-rate-invariant music-class hysteresis hold durations (~0.12 s init, ~0.60 s step-up)
        self.ai_hold_init_hops = (0.12 * f_hop + 0.5) as u16;
        self.ai_hold_up_hops = (0.60 * f_hop + 0.5) as u16;
        // Dynamic Punch (3 ms fast attack vs 45 ms slow sustain envelope)
        self.punch_fast_a = 1.0 / (0.003 * fs + 1.0);
        self.punch_slow_a = 1.0 / (0.045 * fs + 1.0);
        // Psychoacoustic Virtual Sub-Bass (30-90 Hz extraction -> 85-220 Hz warm harmonics)
        self.vb_hp_in_coeff = rbj_highpass(fs, 30.0, 0.707_106_77);
        self.vb_lp_in_coeff = rbj_lowpass(fs, 90.0, 0.707_106_77);
        self.vb_hp_out_coeff = rbj_highpass(fs, 85.0, 0.707_106_77);
        self.vb_lp_out_coeff = rbj_lowpass(fs, 220.0, 0.707_106_77);
        self.update_delay_params();
        self.rebuild_eq10();
        self.rebuild_shelves();
        self.dsee.set_sample_rate(self.sample_rate);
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
        if self.stage_width_pct == 100 && self.neural_surround_pct == 0 {
            self.side_lp_state = 0.0;
        }
    }

    pub fn set_neural_surround_pct(&mut self, pct: u32) {
        self.neural_surround_pct = pct.min(100);
        self.neural_target_depth = (self.neural_surround_pct as f32) * 0.01;
    }

    pub fn set_hf_restore_pct(&mut self, pct: u32) {
        if pct == HF_RESTORE_AUTO {
            self.hf_restore_pct = HF_RESTORE_AUTO;
            self.hf_target_depth = self.ai_mix;
        } else {
            self.hf_restore_pct = pct.min(100);
            self.hf_target_depth = (self.hf_restore_pct as f32) * 0.01;
        }
    }

    pub fn set_dsee_hx_level(&mut self, level: u32) {
        self.dsee.set_level(level);
    }

    pub fn set_punch_pct(&mut self, pct: u32) {
        self.punch_pct = pct.min(100);
        self.punch_target = (self.punch_pct as f32) * 0.01;
    }

    pub fn set_virtual_bass_pct(&mut self, pct: u32) {
        self.virtual_bass_pct = pct.min(100);
        self.vb_target = (self.virtual_bass_pct as f32) * 0.01;
    }

    pub fn dsee_hx_level(&self) -> u32 {
        self.dsee.level()
    }

    /// Packed AI stream telemetry: `(stream_class << 8) | effective_pct` (0 when Auto is off).
    pub fn stream_telemetry(&self) -> u32 {
        let ai_active = self.dsee.is_auto() || (!self.dsee.is_active() && self.hf_restore_pct == HF_RESTORE_AUTO);
        if !ai_active {
            return 0;
        }
        let eff_pct = ((self.ai_mix * 100.0 + 0.5) as u32).min(100);
        ((self.ai_stream_class as u32) << 8) | eff_pct
    }

    /// Bit-exact 12-feature acoustic snapshot for the tiny AI Director MLP:
    /// `[sub_bass, mid_bass, voice, b1, peak_r21, peak_r32, peak_r31, inst_r32, mod4, mler, crest, stereo_width]`.
    pub fn ai_features(&self) -> [f32; 12] {
        let denom = self.ai_e_total + 1e-9;
        let sub_bass = (self.ai_e_low / denom).clamp(0.0, 2.0);
        let mid_bass = (self.ai_e_mb / denom).clamp(0.0, 2.0);
        let voice = (self.ai_e_voice / denom).clamp(0.0, 2.0);
        let b1 = (self.ai_e_b1 / denom).clamp(0.0, 2.0);
        let inst_r32 = if self.ai_e_b2 > 4e-7 {
            (self.ai_e_b3 / (self.ai_e_b2 + 1e-9)).clamp(0.0, 4.0)
        } else {
            0.0
        };
        let stereo_width = (self.ai_e_side / (self.ai_e_total + self.ai_e_side + 1e-9)).clamp(0.0, 1.0);
        [
            sub_bass,
            mid_bass,
            voice,
            b1,
            self.ai_peak_r21.clamp(0.0, 4.0),
            self.ai_peak_r32.clamp(0.0, 4.0),
            self.ai_peak_r31.clamp(0.0, 4.0),
            inst_r32,
            self.ai_mod4_e.clamp(0.0, 2.0),
            self.ai_mler.clamp(0.0, 1.0),
            self.ai_crest.clamp(0.0, 1.0),
            stereo_width,
        ]
    }

    /// Research-backed 3-band upper-spectrum codec brickwall classifier.
    /// Distinguishes:
    /// - Hi-Res / Lossless / gentle natural acoustic roll-off (no cliff between B2 & B3) -> 0.10
    /// - High-bitrate lossy (192-320k, B2 full, moderate B3 shelf) -> 0.25
    /// - Standard lossy (128-160k, ~16 kHz brickwall: B2 full, B3 collapses) -> 0.72
    /// - Heavy lossy (<13 kHz brickwall: both B2 and B3 collapse vs B1) -> 0.95
    #[inline(always)]
    fn classify_music_bands(
        e_total: f32,
        e_b1: f32,
        peak_r21: f32,
        peak_r32: f32,
        peak_r31: f32,
    ) -> (u8, f32) {
        if e_total < 1e-6 {
            return (STREAM_IDLE, 0.0);
        }
        // Dark/bass-only intro before any 8-12 kHz content has ever appeared (peak-hold still 0):
        // stay gentle (25%) rather than blindly boosting room tone or bass-only intros.
        if e_b1 <= 2e-6 && peak_r21 < 0.01 && peak_r32 < 0.01 && peak_r31 < 0.005 {
            return (STREAM_HIGH_LOSSY, 0.25);
        }
        // Hi-Res / Lossless / warm natural acoustic roll-off: B3 smoothly follows B2 or strong air
        if peak_r32 >= 0.14 || peak_r31 >= 0.10 {
            return (STREAM_HIRES, 0.10);
        }
        // Heavy lossy (<13 kHz cutoff, e.g. 64-96 kbps MP3/AAC/SBC): B2 collapses relative to B1
        if peak_r21 < 0.08 && peak_r31 < 0.005 {
            return (STREAM_HEAVY_LOSSY, 0.95);
        }
        // Standard lossy (128-160 kbps MP3/AAC, ~16 kHz brickwall): B2 present, B3 drops off cliff
        if peak_r32 < 0.055 && peak_r31 < 0.035 {
            return (STREAM_STD_LOSSY, 0.72);
        }
        // High-bitrate lossy (192-320 kbps, ~18.5-20.5 kHz shelf): restrained 25% ceiling
        (STREAM_HIGH_LOSSY, 0.25)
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
        self.neural_depth = self.neural_target_depth;
        self.neural_ap_mix = if self.neural_target_depth > 0.0 { 1.0 } else { 0.0 };
        self.hf_depth = self.hf_target_depth;
        self.hf_env_src_l = 0.0;
        self.hf_env_src_r = 0.0;
        self.hf_env_in_l = 0.0;
        self.hf_env_in_r = 0.0;
        self.hf_bp_st_l = BiquadState::default();
        self.hf_bp_st_r = BiquadState::default();
        self.hf_in_hp_st_l = BiquadState::default();
        self.hf_in_hp_st_r = BiquadState::default();
        self.hf_syn_hp_st_l = BiquadState::default();
        self.hf_syn_hp_st_r = BiquadState::default();
        self.env_mid = 0.0;
        self.env_side = 0.0;
        self.ap1_buf = [0.0; AP1_LEN];
        self.ap2_buf = [0.0; AP2_LEN];
        self.ap1_idx = 0;
        self.ap2_idx = 0;
        self.delay_l = [0.0; DELAY_RING_LEN];
        self.delay_r = [0.0; DELAY_RING_LEN];
        self.delay_wr = 0;
        self.punch_depth = self.punch_target;
        self.punch_env_fast = 0.0;
        self.punch_env_slow = 0.0;
        self.vb_depth = self.vb_target;
        self.vb_env = 0.0;
        self.vb_hp_in_st = BiquadState::default();
        self.vb_lp_in_st = BiquadState::default();
        self.vb_hp_out_st = BiquadState::default();
        self.vb_lp_out_st = BiquadState::default();
        self.dsee.reset();
        self.reset_ai_analyzer();
    }

    fn reset_ai_analyzer(&mut self) {
        self.ai_low_lp = 0.0;
        self.ai_voice_st = BiquadState::default();
        self.ai_b1_st = BiquadState::default();
        self.ai_b2_st = BiquadState::default();
        self.ai_b3_st = BiquadState::default();
        self.ai_b3_st2 = BiquadState::default();
        self.ai_e_total = 0.0;
        self.ai_e_low = 0.0;
        self.ai_e_voice = 0.0;
        self.ai_e_b1 = 0.0;
        self.ai_e_b2 = 0.0;
        self.ai_e_b3 = 0.0;
        self.ai_mb_st = BiquadState::default();
        self.ai_e_mb = 0.0;
        self.ai_e_side = 0.0;
        self.ai_blk_peak = 0.0;
        self.ai_crest = 0.0;
        self.ai_peak_r21 = 0.0;
        self.ai_peak_r32 = 0.0;
        self.ai_peak_r31 = 0.0;
        self.ai_blk_e_sum = 0.0;
        self.ai_mean_rms = 0.0;
        self.ai_mler = 0.0;
        self.ai_mod4_st = BiquadState::default();
        self.ai_mod4_e = 0.0;
        self.ai_speech_conf = 0.0;
        self.ai_is_speech = false;
        self.ai_music_hold = 0;
        self.ai_target = 0.0;
        self.ai_mix = 0.0;
        self.ai_stream_class = STREAM_IDLE;
        self.ai_frame_ctr = 0;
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
        let punch_target = self.punch_target;
        let do_punch = punch_target > 0.0 || self.punch_depth > 1e-4;
        let vb_target = self.vb_target;
        let do_vb = vb_target > 0.0 || self.vb_depth > 1e-4;
        let do_stage = self.stage_width_pct != 100;
        let target_depth = self.neural_target_depth;
        let do_neural = target_depth > 0.0 || self.neural_depth > 1e-4 || self.neural_ap_mix > 1e-4;
        let do_dsee = self.dsee.is_active();
        let dsee_auto = self.dsee.is_auto();
        let hf_auto = !do_dsee && self.hf_restore_pct == HF_RESTORE_AUTO;
        let do_ai = (do_dsee && dsee_auto) || hf_auto;
        let hf_target = if hf_auto { self.ai_mix } else { self.hf_target_depth };
        let do_hf = !do_dsee && (hf_auto || hf_target > 0.0 || self.hf_depth > 1e-4);
        let width = self.stage_width;
        let mut neural_depth = self.neural_depth;
        let mut ap_mix = self.neural_ap_mix;
        let mut hf_depth = self.hf_depth;
        let mut hf_env_src_l = self.hf_env_src_l;
        let mut hf_env_src_r = self.hf_env_src_r;
        let mut hf_env_in_l = self.hf_env_in_l;
        let mut hf_env_in_r = self.hf_env_in_r;
        let mut ai_low_lp = self.ai_low_lp;
        let mut ai_e_total = self.ai_e_total;
        let mut ai_e_low = self.ai_e_low;
        let mut ai_e_voice = self.ai_e_voice;
        let mut ai_e_b1 = self.ai_e_b1;
        let mut ai_e_b2 = self.ai_e_b2;
        let mut ai_e_b3 = self.ai_e_b3;
        let mut ai_e_mb = self.ai_e_mb;
        let mut ai_e_side = self.ai_e_side;
        let mut ai_blk_peak = self.ai_blk_peak;
        let mut ai_crest = self.ai_crest;
        let mut ai_peak_r21 = self.ai_peak_r21;
        let mut ai_peak_r32 = self.ai_peak_r32;
        let mut ai_peak_r31 = self.ai_peak_r31;
        let ai_peak_attack = self.ai_peak_attack;
        let ai_peak_decay = self.ai_peak_decay;
        let mut ai_blk_e_sum = self.ai_blk_e_sum;
        let mut ai_mean_rms = self.ai_mean_rms;
        let mut ai_mler = self.ai_mler;
        let mut ai_mod4_e = self.ai_mod4_e;
        let ai_hop_a_1000 = self.ai_hop_a_1000;
        let ai_hop_a_1200 = self.ai_hop_a_1200;
        let ai_hop_a_1500 = self.ai_hop_a_1500;
        let mut ai_speech_conf = self.ai_speech_conf;
        let mut ai_is_speech = self.ai_is_speech;
        let mut ai_music_hold = self.ai_music_hold;
        let ai_hold_init_hops = self.ai_hold_init_hops;
        let ai_hold_up_hops = self.ai_hold_up_hops;
        let mut ai_target = self.ai_target;
        let mut ai_mix = self.ai_mix;
        let mut ai_stream_class = self.ai_stream_class;
        let mut ai_frame_ctr = self.ai_frame_ctr;
        let mut last_dsee_mix = self.last_dsee_mix;
        let mut punch_depth = self.punch_depth;
        let mut punch_env_fast = self.punch_env_fast;
        let mut punch_env_slow = self.punch_env_slow;
        let punch_fast_a = self.punch_fast_a;
        let punch_slow_a = self.punch_slow_a;
        let mut vb_depth = self.vb_depth;
        let mut vb_env = self.vb_env;
        let ai_low_a = self.ai_low_alpha;
        let ai_env_a = self.ai_env_alpha;
        let ai_slew_up = self.ai_slew_up;
        let ai_slew_down = self.ai_slew_down;
        let slew_a = self.neural_slew_alpha;
        let lp_a = self.side_lp_alpha;
        let env_a = self.env_alpha;
        let seat = self.seat_mode;
        let hr = self.headroom_gain;
        let l_gain = self.l_gain * hr;
        let r_gain = self.r_gain * hr;
        let mut wr = self.delay_wr;
        let mut side_lp = self.side_lp_state;
        let mut env_mid = self.env_mid;
        let mut env_side = self.env_side;
        let mut ap1_idx = self.ap1_idx;
        let mut ap2_idx = self.ap2_idx;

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

            // 3b. Psychoacoustic Virtual Sub-Bass (Larsen & Aarts missing-fundamental bass):
            //     extracts 30-90 Hz mono sub-bass, generates warm 2nd+3rd harmonics in 85-220 Hz,
            //     soft-gated at -50 dBFS so stock 6.5" door woofers sound deeper without bottoming out.
            if do_vb {
                vb_depth += slew_a * (vb_target - vb_depth);
                if vb_target == 0.0 && vb_depth < 1e-4 {
                    vb_depth = 0.0;
                }
                let mono_vb = 0.5 * (l + r);
                let sub_hp = self.vb_hp_in_st.step(mono_vb, &self.vb_hp_in_coeff);
                let sub = self.vb_lp_in_st.step(sub_hp, &self.vb_lp_in_coeff);
                vb_env = flush_denormal(vb_env + env_a * (sub * sub - vb_env));
                let rms_vb = sqrt_approx(vb_env + 1e-7);
                let u_vb = (sub / rms_vb).clamp(-3.0, 3.0);
                let h_vb = (0.55 * u_vb * u_vb + 0.30 * u_vb * u_vb * u_vb)
                    / (1.0 + 0.4 * u_vb.abs())
                    * rms_vb;
                let syn_hp = self.vb_hp_out_st.step(h_vb, &self.vb_hp_out_coeff);
                let syn_vb = self.vb_lp_out_st.step(syn_hp, &self.vb_lp_out_coeff);
                let gate_vb = ((rms_vb - 0.003) * (1.0 / 0.006)).clamp(0.0, 1.0);
                let add_vb = syn_vb * (0.42 * vb_depth * gate_vb);
                l += add_vb;
                r += add_vb;
            }

            // 3c. Dynamic Punch (SPL-style dual-envelope transient shaper):
            //     compares 3 ms fast attack envelope against 45 ms sustain envelope, boosting
            //     percussive attacks (drums, plucks) while leaving sustained vocals untouched.
            if do_punch {
                punch_depth += slew_a * (punch_target - punch_depth);
                if punch_target == 0.0 && punch_depth < 1e-4 {
                    punch_depth = 0.0;
                }
                let abs_m = (0.5 * (l + r)).abs();
                punch_env_fast = flush_denormal(punch_env_fast + punch_fast_a * (abs_m - punch_env_fast));
                punch_env_slow = flush_denormal(punch_env_slow + punch_slow_a * (abs_m - punch_env_slow));
                let diff = (punch_env_fast - punch_env_slow).max(0.0);
                let gate_p = ((punch_env_fast - 0.003) * (1.0 / 0.006)).clamp(0.0, 1.0);
                let tr = (diff / (punch_env_slow + 0.015)).clamp(0.0, 1.5);
                let g_p = 1.0 + 0.45 * punch_depth * gate_p * tr;
                l *= g_p;
                r *= g_p;
            }

            // 4. Mono-safe Mid-Side wide soundstage & DTS Neural-style adaptive surround
            //    (bass <120 Hz remains centered; mid is strictly untouched so L+R mono sum
            //    is preserved and centered vocals never pump)
            if do_stage || do_neural {
                let mid = 0.5 * (l + r);
                let side = 0.5 * (l - r);
                side_lp = flush_denormal(side_lp + lp_a * (side - side_lp));
                let side_hi = side - side_lp;

                let side_out = if do_neural {
                    neural_depth += slew_a * (target_depth - neural_depth);
                    let target_ap = if target_depth > 0.0 { 1.0 } else { 0.0 };
                    ap_mix += slew_a * (target_ap - ap_mix);
                    if target_depth > 0.0 && ap_mix > 0.999 {
                        ap_mix = 1.0;
                    } else if target_depth == 0.0 && neural_depth < 1e-4 && ap_mix < 1e-4 {
                        neural_depth = 0.0;
                        ap_mix = 0.0;
                    }

                    env_mid = flush_denormal(env_mid + env_a * (mid * mid - env_mid));
                    env_side = flush_denormal(env_side + env_a * (side_hi * side_hi - env_side));
                    let amb_ratio = env_side / (env_mid + env_side + 1e-9);
                    let steer = 0.35 + 0.65 * amb_ratio;

                    // Smooth mono-safe M/S shelf (bass <120 Hz stays at unity gain), then run
                    // the 2-stage Schroeder all-pass (|H(f)| = 1 everywhere) on the shaped Side
                    // so there is zero crossover notch and zero dry+wet comb filtering.
                    let base_width = if do_stage { width } else { 1.0 };
                    let side_gain = base_width + 0.60 * neural_depth * steer;
                    let side_shaped = side_lp + side_hi * side_gain;

                    let d1 = self.ap1_buf[ap1_idx];
                    let y1 = -AP_GAIN * side_shaped + d1;
                    self.ap1_buf[ap1_idx] = flush_denormal(side_shaped + AP_GAIN * y1);
                    ap1_idx += 1;
                    if ap1_idx == AP1_LEN {
                        ap1_idx = 0;
                    }

                    let d2 = self.ap2_buf[ap2_idx];
                    let y2 = -AP_GAIN * y1 + d2;
                    self.ap2_buf[ap2_idx] = flush_denormal(y1 + AP_GAIN * y2);
                    ap2_idx += 1;
                    if ap2_idx == AP2_LEN {
                        ap2_idx = 0;
                    }

                    side_shaped + ap_mix * (y2 - side_shaped)
                } else {
                    side_lp + side_hi * width
                };

                l = mid + side_out;
                r = mid - side_out;
            }

            // 4a. Research-backed AI spectral + temporal stream analyzer
            //     (only runs when DSEE HX Auto or Rust HF Auto is enabled)
            if do_ai {
                let mono = 0.5 * (l + r);
                let side_ai = 0.5 * (l - r);
                ai_low_lp = flush_denormal(ai_low_lp + ai_low_a * (mono - ai_low_lp));
                let mb_band = self.ai_mb_st.step(mono, &self.ai_mb_coeff);
                let v_band = self.ai_voice_st.step(mono, &self.ai_voice_coeff);
                let b1 = self.ai_b1_st.step(mono, &self.ai_b1_coeff);
                let b2 = self.ai_b2_st.step(mono, &self.ai_b2_coeff);
                let b3_1 = self.ai_b3_st.step(mono, &self.ai_b3_coeff);
                let b3 = self.ai_b3_st2.step(b3_1, &self.ai_b3_coeff);

                let mono2 = mono * mono;
                let abs_mono = mono.abs();
                if abs_mono > ai_blk_peak {
                    ai_blk_peak = abs_mono;
                }
                ai_blk_e_sum += mono2;
                ai_e_total = flush_denormal(ai_e_total + ai_env_a * (mono2 - ai_e_total));
                ai_e_low = flush_denormal(ai_e_low + ai_env_a * (ai_low_lp * ai_low_lp - ai_e_low));
                ai_e_mb = flush_denormal(ai_e_mb + ai_env_a * (mb_band * mb_band - ai_e_mb));
                ai_e_side = flush_denormal(ai_e_side + ai_env_a * (side_ai * side_ai - ai_e_side));
                ai_e_voice = flush_denormal(ai_e_voice + ai_env_a * (v_band * v_band - ai_e_voice));
                ai_e_b1 = flush_denormal(ai_e_b1 + ai_env_a * (b1 * b1 - ai_e_b1));
                ai_e_b2 = flush_denormal(ai_e_b2 + ai_env_a * (b2 * b2 - ai_e_b2));
                ai_e_b3 = flush_denormal(ai_e_b3 + ai_env_a * (b3 * b3 - ai_e_b3));

                ai_frame_ctr = ai_frame_ctr.wrapping_add(1);
                if (ai_frame_ctr & 0x7F) == 0 {
                    // 128-frame hop (~375 Hz @ 48k, ~344.5 Hz @ 44.1k):
                    // 1) Scheirer & Slaney (1997) 4 Hz syllabic modulation + MLER + crest ratio
                    let blk_rms = sqrt_approx(ai_blk_e_sum * (1.0 / 128.0) + 1e-12);
                    let blk_pk = ai_blk_peak;
                    ai_blk_e_sum = 0.0;
                    ai_blk_peak = 0.0;
                    ai_mean_rms = flush_denormal(ai_mean_rms + ai_hop_a_1200 * (blk_rms - ai_mean_rms));
                    if blk_rms > 0.003 {
                        let c_norm = ((blk_pk / (blk_rms + 1e-5)) - 1.0).clamp(0.0, 6.0) * (1.0 / 6.0);
                        ai_crest = flush_denormal(ai_crest + ai_hop_a_1200 * (c_norm - ai_crest));
                    }

                    if ai_e_total < 1e-6 {
                        // Track gap / silence: decay peak-hold 4x faster so new tracks lock cleanly
                        let fast_decay = ai_peak_decay * ai_peak_decay * ai_peak_decay * ai_peak_decay;
                        ai_peak_r21 = flush_denormal(ai_peak_r21 * fast_decay);
                        ai_peak_r32 = flush_denormal(ai_peak_r32 * fast_decay);
                        ai_peak_r31 = flush_denormal(ai_peak_r31 * fast_decay);
                        ai_speech_conf = flush_denormal(ai_speech_conf * (1.0 - (3.0 * ai_hop_a_1000).min(0.05)));
                        if ai_speech_conf <= 0.32 {
                            ai_is_speech = false;
                        }
                        ai_music_hold = 0;
                        ai_stream_class = STREAM_IDLE;
                        ai_target = 0.0;
                    } else {
                        // MLER: fraction of hops dropping below 35% of running 1.2s mean RMS
                        let is_low = if blk_rms < 0.35 * ai_mean_rms { 1.0 } else { 0.0 };
                        ai_mler = flush_denormal(ai_mler + ai_hop_a_1500 * (is_low - ai_mler));

                        // 4 Hz syllabic modulation energy on normalized envelope
                        let env_norm = (blk_rms / (ai_mean_rms + 1e-5)).min(3.0);
                        let mod4 = self.ai_mod4_st.step(env_norm, &self.ai_mod4_coeff);
                        ai_mod4_e = flush_denormal(ai_mod4_e + ai_hop_a_1000 * (mod4 * mod4 - ai_mod4_e));

                        // Track-level ~5.5 s peak-hold on 3-band upper-spectrum ratios
                        // (~150 ms attack rejects single-frame start-up clicks/transients)
                        if ai_e_b1 > 2e-6 && ai_e_b1 > 0.0005 * ai_e_total {
                            let r21 = (ai_e_b2 / (ai_e_b1 + 1e-9)).min(4.0);
                            let r31 = (ai_e_b3 / (ai_e_b1 + 1e-9)).min(4.0);
                            if r21 > ai_peak_r21 {
                                ai_peak_r21 = flush_denormal(ai_peak_r21 + ai_peak_attack * (r21 - ai_peak_r21));
                            } else {
                                ai_peak_r21 = flush_denormal(ai_peak_r21 * ai_peak_decay);
                            }
                            if r31 > ai_peak_r31 {
                                ai_peak_r31 = flush_denormal(ai_peak_r31 + ai_peak_attack * (r31 - ai_peak_r31));
                            } else {
                                ai_peak_r31 = flush_denormal(ai_peak_r31 * ai_peak_decay);
                            }
                            if ai_e_b2 > 4e-7 {
                                let r32 = (ai_e_b3 / (ai_e_b2 + 1e-9)).min(4.0);
                                if r32 > ai_peak_r32 {
                                    ai_peak_r32 = flush_denormal(ai_peak_r32 + ai_peak_attack * (r32 - ai_peak_r32));
                                } else {
                                    ai_peak_r32 = flush_denormal(ai_peak_r32 * ai_peak_decay);
                                }
                            } else {
                                ai_peak_r32 = flush_denormal(ai_peak_r32 * ai_peak_decay);
                            }
                        } else {
                            ai_peak_r21 = flush_denormal(ai_peak_r21 * ai_peak_decay);
                            ai_peak_r32 = flush_denormal(ai_peak_r32 * ai_peak_decay);
                            ai_peak_r31 = flush_denormal(ai_peak_r31 * ai_peak_decay);
                        }

                        // Combined spectral + temporal speech score with Schmitt-trigger hysteresis
                        // Calibrated on Scheirer & Slaney (1997): real speech has strong 4 Hz
                        // syllabic modulation (>0.095), inter-word pauses (MLER >0.14), minimal
                        // sub-bass (<60 Hz <0.25), and no >17.6 kHz musical air (peak_r32 <0.05).
                        let voice_ratio = ai_e_voice / (ai_e_total + 1e-9);
                        let sub_bass_ratio = ai_e_low / (ai_e_total + 1e-9);
                        let b1_vs_voice = ai_e_b1 / (ai_e_voice + 1e-9);
                        let temporal_speech = (ai_mod4_e > 0.095 && ai_mler > 0.14)
                            || (ai_mod4_e > 0.135 && ai_mler > 0.10);
                        let pure_voice = voice_ratio > 0.45
                            && sub_bass_ratio < 0.12
                            && b1_vs_voice < 0.05
                            && ai_mler > 0.14
                            && ai_mod4_e > 0.070;
                        let podcast_voice = sub_bass_ratio < 0.25 && ai_peak_r32 < 0.05;

                        let speech_ev = if (podcast_voice && temporal_speech) || pure_voice {
                            1.0
                        } else {
                            0.0
                        };
                        let conf_a = if speech_ev == 0.0 && (ai_peak_r32 >= 0.08 || sub_bass_ratio > 0.15) {
                            (4.0 * ai_hop_a_1000).min(0.08)
                        } else {
                            (2.5 * ai_hop_a_1000).min(0.05)
                        };
                        ai_speech_conf = flush_denormal(ai_speech_conf + conf_a * (speech_ev - ai_speech_conf));
                        if !ai_is_speech && ai_speech_conf >= 0.58 {
                            ai_is_speech = true;
                        } else if ai_is_speech && ai_speech_conf <= 0.32 {
                            ai_is_speech = false;
                        }

                        if ai_is_speech {
                            ai_music_hold = 0;
                            ai_stream_class = STREAM_SPEECH;
                            ai_target = 0.0;
                        } else {
                            let (raw_cls, raw_tgt) = Self::classify_music_bands(
                                ai_e_total,
                                ai_e_b1,
                                ai_peak_r21,
                                ai_peak_r32,
                                ai_peak_r31,
                            );
                            // Asymmetric music-class hysteresis:
                            // - Step DOWN (or switch to Hi-Res) immediately to protect fidelity
                            // - Step UP only after ~0.6 s hold (~220 hops), or ~0.12 s from IDLE
                            if raw_cls == ai_stream_class {
                                ai_music_hold = 0;
                                ai_target = raw_tgt;
                            } else if raw_tgt <= ai_target || raw_cls == STREAM_HIRES {
                                ai_music_hold = 0;
                                ai_stream_class = raw_cls;
                                ai_target = raw_tgt;
                            } else {
                                let hold_req: u16 = if ai_stream_class == STREAM_IDLE {
                                    ai_hold_init_hops
                                } else {
                                    ai_hold_up_hops
                                };
                                ai_music_hold = ai_music_hold.saturating_add(1);
                                if ai_music_hold >= hold_req {
                                    ai_music_hold = 0;
                                    ai_stream_class = raw_cls;
                                    ai_target = raw_tgt;
                                }
                            }
                        }
                    }
                }
                let a_slew = if ai_target > ai_mix { ai_slew_up } else { ai_slew_down };
                ai_mix = flush_denormal(ai_mix + a_slew * (ai_target - ai_mix));
            }

            // 4b. Alias-free clean-room adaptive HF harmonic restorer (Larsen & Aarts 2002/2005):
            //     extracts 6.0-9.8 kHz source band, synthesizes pure even-order 2nd harmonics
            //     (12.0-19.6 kHz < Nyquist, zero 3rd-harmonic foldback), soft-gated at -55 dBFS,
            //     and adapts gain to existing >13.5 kHz energy so lossless tracks never get harsh.
            if do_hf {
                let cur_hf_target = if hf_auto { ai_mix } else { hf_target };
                hf_depth += slew_a * (cur_hf_target - hf_depth);
                if cur_hf_target == 0.0 && hf_depth < 1e-4 {
                    hf_depth = 0.0;
                }

                let src_l = self.hf_bp_st_l.step(l, &self.hf_bp_coeff);
                let src_r = self.hf_bp_st_r.step(r, &self.hf_bp_coeff);
                let in_hf_l = self.hf_in_hp_st_l.step(l, &self.hf_hp_coeff);
                let in_hf_r = self.hf_in_hp_st_r.step(r, &self.hf_hp_coeff);

                hf_env_src_l = flush_denormal(hf_env_src_l + env_a * (src_l * src_l - hf_env_src_l));
                hf_env_src_r = flush_denormal(hf_env_src_r + env_a * (src_r * src_r - hf_env_src_r));
                hf_env_in_l = flush_denormal(hf_env_in_l + env_a * (in_hf_l * in_hf_l - hf_env_in_l));
                hf_env_in_r = flush_denormal(hf_env_in_r + env_a * (in_hf_r * in_hf_r - hf_env_in_r));

                let rms_l = sqrt_approx(hf_env_src_l + 1e-6);
                let rms_r = sqrt_approx(hf_env_src_r + 1e-6);
                let ul = (src_l / rms_l).clamp(-3.0, 3.0);
                let ur = (src_r / rms_r).clamp(-3.0, 3.0);

                // Pure even-order 2nd-harmonic soft shaper (zero 3rd-harmonic Nyquist foldback)
                let hl = (0.58 * ul * ul) / (1.0 + 0.5 * ul.abs()) * rms_l;
                let hr_s = (0.58 * ur * ur) / (1.0 + 0.5 * ur.abs()) * rms_r;

                let syn_l = self.hf_syn_hp_st_l.step(hl, &self.hf_hp_coeff);
                let syn_r = self.hf_syn_hp_st_r.step(hr_s, &self.hf_hp_coeff);

                // -55 dBFS soft noise-floor gate (0.0015..0.0045) prevents hiss synthesis in quiet tails
                let gate_l = ((rms_l - 0.0015) * (1.0 / 0.0030)).clamp(0.0, 1.0);
                let gate_r = ((rms_r - 0.0015) * (1.0 / 0.0030)).clamp(0.0, 1.0);

                let def_l = (1.0 - 3.5 * (hf_env_in_l / (hf_env_src_l + 1e-6))).clamp(0.15, 1.0);
                let def_r = (1.0 - 3.5 * (hf_env_in_r / (hf_env_src_r + 1e-6))).clamp(0.15, 1.0);
                let mix = 0.55 * hf_depth;
                l += syn_l * (mix * def_l * gate_l);
                r += syn_r * (mix * def_r * gate_r);
            }

            // 4c. Native Sony DSEE HX 1x (HEQ + F76, native IEEE f64 biquads)
            if do_dsee && self.dsee.is_active() {
                let dsee_mix = if dsee_auto {
                    last_dsee_mix = ai_mix;
                    ai_mix
                } else if self.dsee.level() != 0 {
                    last_dsee_mix = 1.0;
                    1.0
                } else {
                    last_dsee_mix
                };
                let (dl, dr) = self.dsee.process_sample(l, r, dsee_mix);
                l = dl;
                r = dr;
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
        self.neural_depth = neural_depth;
        self.neural_ap_mix = ap_mix;
        self.hf_depth = hf_depth;
        self.hf_env_src_l = hf_env_src_l;
        self.hf_env_src_r = hf_env_src_r;
        self.hf_env_in_l = hf_env_in_l;
        self.hf_env_in_r = hf_env_in_r;
        self.ai_low_lp = ai_low_lp;
        self.ai_e_total = ai_e_total;
        self.ai_e_low = ai_e_low;
        self.ai_e_voice = ai_e_voice;
        self.ai_e_b1 = ai_e_b1;
        self.ai_e_b2 = ai_e_b2;
        self.ai_e_b3 = ai_e_b3;
        self.ai_e_mb = ai_e_mb;
        self.ai_e_side = ai_e_side;
        self.ai_blk_peak = ai_blk_peak;
        self.ai_crest = ai_crest;
        self.ai_peak_r21 = ai_peak_r21;
        self.ai_peak_r32 = ai_peak_r32;
        self.ai_peak_r31 = ai_peak_r31;
        self.ai_blk_e_sum = ai_blk_e_sum;
        self.ai_mean_rms = ai_mean_rms;
        self.ai_mler = ai_mler;
        self.ai_mod4_e = ai_mod4_e;
        self.ai_speech_conf = ai_speech_conf;
        self.ai_is_speech = ai_is_speech;
        self.ai_music_hold = ai_music_hold;
        self.ai_target = ai_target;
        self.ai_mix = ai_mix;
        self.ai_stream_class = ai_stream_class;
        self.ai_frame_ctr = ai_frame_ctr;
        self.last_dsee_mix = last_dsee_mix;
        self.punch_depth = punch_depth;
        self.punch_env_fast = punch_env_fast;
        self.punch_env_slow = punch_env_slow;
        self.vb_depth = vb_depth;
        self.vb_env = vb_env;
        if do_punch && punch_target == 0.0 && punch_depth == 0.0 {
            self.punch_env_fast = 0.0;
            self.punch_env_slow = 0.0;
        }
        if do_vb && vb_target == 0.0 && vb_depth == 0.0 {
            self.vb_env = 0.0;
            self.vb_hp_in_st = BiquadState::default();
            self.vb_lp_in_st = BiquadState::default();
            self.vb_hp_out_st = BiquadState::default();
            self.vb_lp_out_st = BiquadState::default();
        }
        if !do_ai && (self.ai_stream_class != STREAM_IDLE || self.ai_mix != 0.0) {
            self.reset_ai_analyzer();
        }
        self.env_mid = env_mid;
        self.env_side = env_side;
        self.ap1_idx = ap1_idx;
        self.ap2_idx = ap2_idx;
        if do_hf && hf_target == 0.0 && hf_depth == 0.0 {
            self.hf_env_src_l = 0.0;
            self.hf_env_src_r = 0.0;
            self.hf_env_in_l = 0.0;
            self.hf_env_in_r = 0.0;
            self.hf_bp_st_l = BiquadState::default();
            self.hf_bp_st_r = BiquadState::default();
            self.hf_in_hp_st_l = BiquadState::default();
            self.hf_in_hp_st_r = BiquadState::default();
            self.hf_syn_hp_st_l = BiquadState::default();
            self.hf_syn_hp_st_r = BiquadState::default();
        }
        if do_neural && target_depth == 0.0 && neural_depth == 0.0 && ap_mix == 0.0 {
            self.env_mid = 0.0;
            self.env_side = 0.0;
            self.ap1_buf = [0.0; AP1_LEN];
            self.ap2_buf = [0.0; AP2_LEN];
            self.ap1_idx = 0;
            self.ap2_idx = 0;
            if !do_stage {
                self.side_lp_state = 0.0;
            }
        }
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

    #[test]
    fn neural_surround_flat_eq_only_preserves_mono_and_widens_ambience() {
        // Pure Flat-EQ + Neural Surround only: every other DSP stage OFF.
        let mut eng_off = CivicDspEngine::new(48000);
        eng_off.eq_enabled = false;
        eng_off.set_ta_delay_us(0);
        eng_off.set_l_trim_mdb(0);
        eng_off.set_headroom_mdb(0);
        eng_off.set_stage_width_pct(100);
        eng_off.set_neural_surround_pct(0);

        let mut eng_on = CivicDspEngine::new(48000);
        eng_on.eq_enabled = false;
        eng_on.set_ta_delay_us(0);
        eng_on.set_l_trim_mdb(0);
        eng_on.set_headroom_mdb(0);
        eng_on.set_stage_width_pct(100);
        eng_on.set_neural_surround_pct(75);
        assert_eq!(eng_on.neural_surround_pct, 75);

        // 1) Clamping check
        eng_on.set_neural_surround_pct(250);
        assert_eq!(eng_on.neural_surround_pct, 100);
        eng_on.set_neural_surround_pct(75);

        // 2) Pure mono 1 kHz vocal: L == R must remain centered (|L - R| == 0).
        let frames = 2048usize;
        let mut mono_in = vec![0i16; frames * 2];
        for i in 0..frames {
            let s = ((2.0 * core::f32::consts::PI * 1000.0 * i as f32 / 48000.0).sin() * 12000.0)
                as i16;
            mono_in[i * 2] = s;
            mono_in[i * 2 + 1] = s;
        }
        let mut mono_out = vec![0i16; frames * 2];
        eng_on.process_i16(&mono_in, &mut mono_out, frames, false);
        let max_mono_diff = (512..frames)
            .map(|i| (mono_out[i * 2] as i32 - mono_out[i * 2 + 1] as i32).abs())
            .max()
            .unwrap_or(0);
        assert!(
            max_mono_diff <= 1,
            "pure mono must stay locked to center, got diff={}",
            max_mono_diff
        );
        let max_mono_err = (512..frames)
            .map(|i| (mono_out[i * 2] as i32 - mono_in[i * 2] as i32).abs())
            .max()
            .unwrap_or(0);
        assert!(
            max_mono_err <= 2,
            "pure mono must remain unity gain (0.0 dB), got err={}",
            max_mono_err
        );

        // 3) Ambient stereo (1 kHz center + 1.37 kHz side): Neural Surround widens side energy
        //    without clipping and preserves mono sum energy.
        eng_on.reset();
        let mut amb_in = vec![0i16; frames * 2];
        for i in 0..frames {
            let m = (2.0 * core::f32::consts::PI * 1000.0 * i as f32 / 48000.0).sin() * 6000.0;
            let s = (2.0 * core::f32::consts::PI * 1370.0 * i as f32 / 48000.0).sin() * 5000.0;
            amb_in[i * 2] = (m + s) as i16;
            amb_in[i * 2 + 1] = (m - s) as i16;
        }
        let mut out_off = vec![0i16; frames * 2];
        let mut out_on = vec![0i16; frames * 2];
        eng_off.process_i16(&amb_in, &mut out_off, frames, false);
        eng_on.process_i16(&amb_in, &mut out_on, frames, false);

        let side_rms = |buf: &[i16]| -> f64 {
            let sum: f64 = (512..frames)
                .map(|i| {
                    let d = (buf[i * 2] as f64 - buf[i * 2 + 1] as f64) * 0.5;
                    d * d
                })
                .sum();
            (sum / (frames - 512) as f64).sqrt()
        };
        let s_off = side_rms(&out_off);
        let s_on = side_rms(&out_on);
        assert!(
            s_on > s_off * 1.10,
            "ambient stereo should widen: off={:.1} on={:.1}",
            s_off,
            s_on
        );
        // Steady-state pure all-pass (zero dry+wet comb bleed) and strict L+R mono-sum
        // preservation (centered vocals never duck when wide stereo enters).
        assert_eq!(eng_on.neural_ap_mix, 1.0);
        let max_sum_err = (512..frames)
            .map(|i| {
                let in_sum = amb_in[i * 2] as i32 + amb_in[i * 2 + 1] as i32;
                let out_sum = out_on[i * 2] as i32 + out_on[i * 2 + 1] as i32;
                (out_sum - in_sum).abs()
            })
            .max()
            .unwrap_or(0);
        assert!(
            max_sum_err <= 2,
            "L+R mono sum must stay strictly preserved, got err={}",
            max_sum_err
        );
        let peak_on = out_on.iter().map(|&v| (v as i32).abs()).max().unwrap_or(0);
        assert!(peak_on < 32767, "ambient stereo should not clip, peak={}", peak_on);

        // 4) Sub-bass (< 120 Hz) stays bass-locked (30 Hz sub-bass stays near unity gain).
        eng_off.reset();
        eng_on.reset();
        let mut bass_in = vec![0i16; frames * 2];
        for i in 0..frames {
            let b = (2.0 * core::f32::consts::PI * 30.0 * i as f32 / 48000.0).sin() * 8000.0;
            bass_in[i * 2] = b as i16;
            bass_in[i * 2 + 1] = -b as i16;
        }
        eng_off.process_i16(&bass_in, &mut out_off, frames, false);
        eng_on.process_i16(&bass_in, &mut out_on, frames, false);
        let bass_off = side_rms(&out_off);
        let bass_on = side_rms(&out_on);
        assert!(
            bass_on >= bass_off * 0.95 && bass_on <= bass_off * 1.08,
            "sub-bass should remain flat and locked: off={:.1} on={:.1}",
            bass_off,
            bass_on
        );

        // 5) Live toggle OFF slews smoothly and clears buffers once ramped down, with zero denormals.
        eng_on.set_neural_surround_pct(0);
        let silence = vec![0i16; 8192 * 2];
        let mut sil_out = vec![0i16; 8192 * 2];
        eng_on.process_i16(&silence, &mut sil_out, 8192, false);
        assert_eq!(eng_on.neural_depth, 0.0);
        assert_eq!(eng_on.neural_ap_mix, 0.0);
        assert!(eng_on.env_mid == 0.0 && eng_on.env_side == 0.0);
        assert!(eng_on.ap1_buf.iter().all(|&v| v == 0.0));
        assert!(eng_on.ap2_buf.iter().all(|&v| v == 0.0));
    }

    #[test]
    fn hf_restorer_synthesizes_upper_harmonics_and_ducks_on_bright_audio() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_ta_delay_us(0);
        eng.set_l_trim_mdb(0);
        eng.set_headroom_mdb(0);
        eng.set_stage_width_pct(100);
        eng.set_neural_surround_pct(0);
        eng.set_hf_restore_pct(80);
        eng.reset();
        assert_eq!(eng.hf_restore_pct, 80);

        // Lossy-like input: 8 kHz tone (zero energy above 13.5 kHz).
        // HF restorer should synthesize 16 kHz (2nd harmonic) above 13.5 kHz!
        let frames = 4096usize;
        let mut inp = vec![0i16; frames * 2];
        for i in 0..frames {
            let s = ((2.0 * core::f32::consts::PI * 8000.0 * i as f32 / 48000.0).sin() * 10000.0)
                as i16;
            inp[i * 2] = s;
            inp[i * 2 + 1] = s;
        }
        let mut out = vec![0i16; frames * 2];
        eng.process_i16(&inp, &mut out, frames, false);

        // Measure 16 kHz (2nd harmonic) energy in output vs input via quadrature correlation
        let mut re_out = 0.0f64;
        let mut im_out = 0.0f64;
        let mut re_in = 0.0f64;
        let mut im_in = 0.0f64;
        for i in 2048..frames {
            let ph = 2.0 * core::f64::consts::PI * 16000.0 * i as f64 / 48000.0;
            let c = ph.cos();
            let s = ph.sin();
            re_out += out[i * 2] as f64 * c;
            im_out += out[i * 2] as f64 * s;
            re_in += inp[i * 2] as f64 * c;
            im_in += inp[i * 2] as f64 * s;
        }
        let h2_out = (re_out * re_out + im_out * im_out).sqrt() / 1024.0;
        let h2_in = (re_in * re_in + im_in * im_in).sqrt() / 1024.0;
        assert!(
            h2_out > h2_in + 200.0,
            "should synthesize 16 kHz 2nd harmonic: in={:.1} out={:.1}",
            h2_in,
            h2_out
        );

        // Bright/lossless input (8 kHz + already-present 16 kHz): adaptive deficit must duck!
        eng.reset();
        let mut bright_in = vec![0i16; frames * 2];
        for i in 0..frames {
            let s8 = (2.0 * core::f32::consts::PI * 8000.0 * i as f32 / 48000.0).sin() * 8000.0;
            let s16 = (2.0 * core::f32::consts::PI * 16000.0 * i as f32 / 48000.0).sin() * 6000.0;
            let v = (s8 + s16) as i16;
            bright_in[i * 2] = v;
            bright_in[i * 2 + 1] = v;
        }
        let mut bright_out = vec![0i16; frames * 2];
        eng.process_i16(&bright_in, &mut bright_out, frames, false);
        let ratio_bright = eng.hf_env_in_l / (eng.hf_env_src_l + 1e-6);
        assert!(
            ratio_bright > 0.25,
            "bright input should trigger HF ducking: ratio={:.3}",
            ratio_bright
        );

        // Live toggle off + silence leaves zero denormals
        eng.set_hf_restore_pct(0);
        let sil = vec![0i16; 8192 * 2];
        let mut sil_out = vec![0i16; 8192 * 2];
        eng.process_i16(&sil, &mut sil_out, 8192, false);
        assert_eq!(eng.hf_depth, 0.0);
        assert_eq!(eng.hf_env_src_l, 0.0);
    }

    #[test]
    fn dsee_hx_1x_restores_upper_harmonics_and_handles_arbitrary_blocks() {
        for &sr in &[48000u32, 44100u32] {
            let mut eng = CivicDspEngine::new(sr);
            eng.eq_enabled = false;
            eng.set_ta_delay_us(0);
            eng.set_l_trim_mdb(0);
            eng.set_headroom_mdb(0);
            eng.set_stage_width_pct(100);
            eng.set_neural_surround_pct(0);
            eng.set_hf_restore_pct(0);
            eng.set_dsee_hx_level(99);
            assert_eq!(eng.dsee_hx_level(), 15);
            eng.set_dsee_hx_level(3);
            assert_eq!(eng.dsee_hx_level(), 8);
            eng.set_dsee_hx_level(12);
            assert_eq!(eng.dsee_hx_level(), 12);

            // Multi-tone lossy-like signal (< 11 kHz, zero energy above 13.5 kHz),
            // fed in non-128-aligned 100-frame chunks to verify FIFO framing.
            let total_frames = 8192usize;
            let mut inp = vec![0i16; total_frames * 2];
            for i in 0..total_frames {
                let t = i as f64 / sr as f64;
                let s = 4500.0 * (2.0 * core::f64::consts::PI * 1000.0 * t).sin()
                    + 4500.0 * (2.0 * core::f64::consts::PI * 5500.0 * t).sin()
                    + 5500.0 * (2.0 * core::f64::consts::PI * 8000.0 * t).sin()
                    + 4500.0 * (2.0 * core::f64::consts::PI * 10500.0 * t).sin();
                let v = s as i16;
                inp[i * 2] = v;
                inp[i * 2 + 1] = v;
            }
            let mut out = vec![0i16; total_frames * 2];
            let mut pos = 0usize;
            while pos < total_frames {
                let chunk = (total_frames - pos).min(100);
                eng.process_i16(
                    &inp[pos * 2..(pos + chunk) * 2],
                    &mut out[pos * 2..(pos + chunk) * 2],
                    chunk,
                    false,
                );
                pos += chunk;
            }

            // Measure restored energy in 13.5-20.5 kHz via exact DFT bins (Hann-windowed,
            // zero leakage from the 10.5 kHz input tones).
            let n_win = 2048usize;
            let start = total_frames - n_win;
            let mut e_in = 0.0f64;
            let mut e_out = 0.0f64;
            let k_lo = ((13500.0 * n_win as f64) / sr as f64).ceil() as usize;
            let k_hi = ((20500.0 * n_win as f64) / sr as f64).floor() as usize;
            for k in k_lo..=k_hi {
                let mut ri = 0.0f64;
                let mut ii = 0.0f64;
                let mut ro = 0.0f64;
                let mut io = 0.0f64;
                let w_step = 2.0 * core::f64::consts::PI * (k as f64) / (n_win as f64);
                for n in 0..n_win {
                    let hann = 0.5 * (1.0 - (2.0 * core::f64::consts::PI * n as f64 / n_win as f64).cos());
                    let xi = (inp[(start + n) * 2] as f64 / 32768.0) * hann;
                    let xo = (out[(start + n) * 2] as f64 / 32768.0) * hann;
                    let ph = w_step * (n as f64);
                    let c = ph.cos();
                    let s = ph.sin();
                    ri += xi * c;
                    ii -= xi * s;
                    ro += xo * c;
                    io -= xo * s;
                }
                e_in += ri * ri + ii * ii;
                e_out += ro * ro + io * io;
            }
            let peak = out.iter().map(|&v| (v as i32).abs()).max().unwrap_or(0);
            assert!(peak > 5000 && peak <= 32767, "sr={} peak={}", sr, peak);
            assert!(
                e_out > e_in * 20.0 && e_out > 0.001,
                "sr={} DSEE HX 1x should restore 13.5-20.5 kHz harmonics: e_in={:.6} e_out={:.6}",
                sr,
                e_in,
                e_out
            );

            // Silence tail after active audio must decay cleanly without clipping or instability
            let sil = vec![0i16; 4096 * 2];
            let mut sil_out = vec![0i16; 4096 * 2];
            eng.process_i16(&sil, &mut sil_out, 4096, false);
            let tail_peak = sil_out[(3072 * 2)..].iter().map(|&v| (v as i32).abs()).max().unwrap_or(0);
            assert!(tail_peak <= 8, "sr={} silence tail should settle to near-zero: {}", sr, tail_peak);

            // Toggle OFF cleanly: 10 ms fade-out then complete deactivation
            eng.set_dsee_hx_level(0);
            assert_eq!(eng.dsee_hx_level(), 0);
            assert!(eng.dsee.is_active(), "sr={} should fade out over ~10 ms before deactivating", sr);
            let mut fade_out = vec![0i16; 1024 * 2];
            eng.process_i16(&sil[..1024 * 2], &mut fade_out, 1024, false);
            assert!(!eng.dsee.is_active(), "sr={} should be fully inactive after 10 ms fade-out", sr);
        }

        // Live 48 kHz -> 44.1 kHz sample-rate switch while DSEE HX is active + double-HF guard
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_ta_delay_us(0);
        eng.set_l_trim_mdb(0);
        eng.set_hf_restore_pct(80);
        eng.set_dsee_hx_level(12);
        eng.configure(44100);
        assert_eq!(eng.sample_rate, 44100);
        assert_eq!(eng.dsee_hx_level(), 12);
        let inp = vec![4000i16; 512 * 2];
        let mut out = vec![0i16; 512 * 2];
        eng.process_i16(&inp, &mut out, 512, false);
        // Clean-room HF envelope must remain 0 because Stage 4b is bypassed while DSEE HX is active
        assert_eq!(eng.hf_env_src_l, 0.0);
    }

    #[test]
    fn ai_stream_analyzer_classifies_speech_hires_and_lossy_for_dsee_and_rust_hf() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_ta_delay_us(0);
        eng.set_l_trim_mdb(0);
        eng.set_headroom_mdb(0);
        eng.set_stage_width_pct(100);
        eng.set_neural_surround_pct(0);
        eng.set_dsee_hx_level(crate::dsee::DseeHxEngine::LEVEL_AUTO);
        assert_eq!(eng.dsee_hx_level(), crate::dsee::DseeHxEngine::LEVEL_AUTO);

        // 1) Speech / Podcast: 1.1 kHz voice band with 4 Hz syllabic cadence -> STREAM_SPEECH, target 0%
        let frames = 48000usize;
        let speech_frames = 96000usize; // 2.0 s for 1.5s MLER + Schmitt-trigger speech confidence lock
        let mut speech = vec![0i16; speech_frames * 2];
        for i in 0..speech_frames {
            let t = i as f32 / 48000.0;
            // 4 Hz syllabic envelope with brief inter-word pauses
            let env = (0.5 + 0.5 * (2.0 * core::f32::consts::PI * 4.0 * t).sin()).powi(3);
            let s = ((2.0 * core::f32::consts::PI * 1100.0 * t).sin() * 9000.0 * env) as i16;
            speech[i * 2] = s;
            speech[i * 2 + 1] = s;
        }
        let mut out_speech = vec![0i16; speech_frames * 2];
        eng.process_i16(&speech, &mut out_speech, speech_frames, false);
        let mut out = vec![0i16; frames * 2];
        let tel_speech = eng.stream_telemetry();
        assert_eq!((tel_speech >> 8) as u8, STREAM_SPEECH, "tel={:#x}", tel_speech);
        assert!((tel_speech & 0xFF) <= 5, "speech should bypass HF: pct={}", tel_speech & 0xFF);

        // 2) Heavy lossy music (<13 kHz cutoff): 150 Hz + 1 kHz + 9.8 kHz, zero >13 kHz -> STREAM_HEAVY_LOSSY
        eng.reset();
        let long_frames = 96000usize; // 2.0 s so hold + 1.2s slew_up ramp smoothly
        let mut lossy = vec![0i16; long_frames * 2];
        for i in 0..long_frames {
            let t = i as f32 / 48000.0;
            let s = (2.0 * core::f32::consts::PI * 150.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 1000.0 * t).sin() * 3500.0
                + (2.0 * core::f32::consts::PI * 9800.0 * t).sin() * 4500.0;
            let v = s as i16;
            lossy[i * 2] = v;
            lossy[i * 2 + 1] = v;
        }
        let mut out_long = vec![0i16; long_frames * 2];
        eng.process_i16(&lossy, &mut out_long, long_frames, false);
        let tel_lossy = eng.stream_telemetry();
        assert_eq!((tel_lossy >> 8) as u8, STREAM_HEAVY_LOSSY, "tel={:#x}", tel_lossy);
        assert!((tel_lossy & 0xFF) >= 65, "lossy should ramp up HF: pct={}", tel_lossy & 0xFF);

        // 3) Hi-Res / Lossless: 150 Hz + 9.8 kHz + 14.2 kHz + strong 18.5 kHz air -> STREAM_HIRES, ducks fast (~180ms)
        let mut hires = vec![0i16; frames * 2];
        for i in 0..frames {
            let t = i as f32 / 48000.0;
            let s = (2.0 * core::f32::consts::PI * 150.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 9800.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 14200.0 * t).sin() * 3000.0
                + (2.0 * core::f32::consts::PI * 18500.0 * t).sin() * 2800.0;
            let v = s as i16;
            hires[i * 2] = v;
            hires[i * 2 + 1] = v;
        }
        eng.process_i16(&hires, &mut out, frames, false);
        let tel_hires = eng.stream_telemetry();
        assert_eq!((tel_hires >> 8) as u8, STREAM_HIRES, "tel={:#x}", tel_hires);
        assert!((tel_hires & 0xFF) <= 20, "hires should duck fast: pct={}", tel_hires & 0xFF);

        // 4) Switch to Clean-Room Rust HF Auto (101) with DSEE HX off
        eng.set_dsee_hx_level(0);
        eng.set_hf_restore_pct(HF_RESTORE_AUTO);
        eng.reset();
        assert_eq!(eng.hf_restore_pct, HF_RESTORE_AUTO);
        eng.process_i16(&lossy, &mut out_long, long_frames, false);
        let tel_rust = eng.stream_telemetry();
        assert_eq!((tel_rust >> 8) as u8, STREAM_HEAVY_LOSSY, "rust auto tel={:#x}", tel_rust);
        assert!((tel_rust & 0xFF) >= 65, "rust auto should ramp up HF: pct={}", tel_rust & 0xFF);
        assert!(eng.hf_depth >= 0.60, "rust hf_depth should track ai_mix: {}", eng.hf_depth);
    }

    #[test]
    fn ai_v2_cliff_detector_peak_hold_and_alias_free_rust_hf() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_ta_delay_us(0);
        eng.set_l_trim_mdb(0);
        eng.set_headroom_mdb(0);
        eng.set_stage_width_pct(100);
        eng.set_neural_surround_pct(0);
        eng.set_dsee_hx_level(crate::dsee::DseeHxEngine::LEVEL_AUTO);

        // 1) Classic 128k MP3 ~16 kHz brickwall: strong B1 (9.8k) + strong B2 (14.2k), ZERO B3 (>16.8k)
        //    Must classify as STREAM_STD_LOSSY (~72%), NEVER mislabeled Hi-Res!
        let n_2s = 96000usize;
        let mut mp3_128 = vec![0i16; n_2s * 2];
        for i in 0..n_2s {
            let t = i as f32 / 48000.0;
            let s = (2.0 * core::f32::consts::PI * 150.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 1000.0 * t).sin() * 3500.0
                + (2.0 * core::f32::consts::PI * 9800.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 14200.0 * t).sin() * 3200.0;
            let v = s as i16;
            mp3_128[i * 2] = v;
            mp3_128[i * 2 + 1] = v;
        }
        let mut out = vec![0i16; n_2s * 2];
        eng.process_i16(&mp3_128, &mut out, n_2s, false);
        let tel_128 = eng.stream_telemetry();
        assert_eq!((tel_128 >> 8) as u8, STREAM_STD_LOSSY, "128k cliff tel={:#x}", tel_128);
        assert!((tel_128 & 0xFF) >= 45 && (tel_128 & 0xFF) <= 78, "128k pct={}", tel_128 & 0xFF);

        // 2) Warm natural acoustic roll-off (gentle B1 -> B2 -> B3 decay, NO brickwall cliff):
        //    Must classify as STREAM_HIRES (<=15%), NOT over-boosted!
        eng.reset();
        let mut warm = vec![0i16; n_2s * 2];
        for i in 0..n_2s {
            let t = i as f32 / 48000.0;
            let s = (2.0 * core::f32::consts::PI * 160.0 * t).sin() * 4500.0
                + (2.0 * core::f32::consts::PI * 1000.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 9800.0 * t).sin() * 2500.0
                + (2.0 * core::f32::consts::PI * 14200.0 * t).sin() * 1400.0
                + (2.0 * core::f32::consts::PI * 18500.0 * t).sin() * 900.0;
            let v = s as i16;
            warm[i * 2] = v;
            warm[i * 2 + 1] = v;
        }
        eng.process_i16(&warm, &mut out, n_2s, false);
        let tel_warm = eng.stream_telemetry();
        assert_eq!((tel_warm >> 8) as u8, STREAM_HIRES, "warm acoustic tel={:#x}", tel_warm);
        assert!((tel_warm & 0xFF) <= 15, "warm acoustic should stay gentle: pct={}", tel_warm & 0xFF);

        // 3) Track-level peak-hold: 1.5 s bass-only breakdown right after Hi-Res stays STREAM_HIRES
        let n_15s = 72000usize;
        let mut breakdown = vec![0i16; n_15s * 2];
        for i in 0..n_15s {
            let t = i as f32 / 48000.0;
            let s = ((2.0 * core::f32::consts::PI * 120.0 * t).sin() * 6000.0) as i16;
            breakdown[i * 2] = s;
            breakdown[i * 2 + 1] = s;
        }
        let mut out_bd = vec![0i16; n_15s * 2];
        eng.process_i16(&breakdown, &mut out_bd, n_15s, false);
        let tel_bd = eng.stream_telemetry();
        assert_eq!((tel_bd >> 8) as u8, STREAM_HIRES, "peak-hold should keep Hi-Res during breakdown: {:#x}", tel_bd);

        // 4) Alias-free Clean-Room Rust HF (pure 2nd harmonic, zero 3rd-harmonic foldback) + -55 dBFS gate
        eng.set_dsee_hx_level(0);
        eng.set_hf_restore_pct(85);
        eng.reset();
        let n_hf = 4096usize;
        let mut tone9k = vec![0i16; n_hf * 2];
        for i in 0..n_hf {
            let s = ((2.0 * core::f32::consts::PI * 9000.0 * i as f32 / 48000.0).sin() * 10000.0) as i16;
            tone9k[i * 2] = s;
            tone9k[i * 2 + 1] = s;
        }
        let mut out_hf = vec![0i16; n_hf * 2];
        eng.process_i16(&tone9k, &mut out_hf, n_hf, false);
        let mag_at = |buf: &[i16], freq: f64| -> f64 {
            let mut re = 0.0f64;
            let mut im = 0.0f64;
            for i in 2048..n_hf {
                let ph = 2.0 * core::f64::consts::PI * freq * i as f64 / 48000.0;
                re += buf[i * 2] as f64 * ph.cos();
                im += buf[i * 2] as f64 * ph.sin();
            }
            (re * re + im * im).sqrt() / 1024.0
        };
        let h2_18k = mag_at(&out_hf, 18000.0);
        let h3_alias_21k = mag_at(&out_hf, 21000.0); // 3 * 9k = 27k -> folds to 21k at 48k
        assert!(h2_18k > 150.0, "should synthesize 18 kHz 2nd harmonic: {:.1}", h2_18k);
        assert!(
            h2_18k > h3_alias_21k * 10.0,
            "3rd-harmonic alias at 21 kHz must be suppressed: h2={:.1} h3_alias={:.1}",
            h2_18k,
            h3_alias_21k
        );

        // -55 dBFS noise-floor gate: very quiet 8 kHz hiss (amp=18, ~-65 dBFS) must not synthesize HF
        eng.reset();
        let mut quiet = vec![0i16; n_hf * 2];
        for i in 0..n_hf {
            let s = ((2.0 * core::f32::consts::PI * 8000.0 * i as f32 / 48000.0).sin() * 18.0) as i16;
            quiet[i * 2] = s;
            quiet[i * 2 + 1] = s;
        }
        eng.process_i16(&quiet, &mut out_hf, n_hf, false);
        let h2_quiet = mag_at(&out_hf, 16000.0);
        assert!(h2_quiet < 1.0, "-55 dBFS gate must block quiet hiss synthesis: {:.3}", h2_quiet);

        // 5) 44.1 kHz sample-rate parity: 128k cliff (9.8k + 14.2k, zero >17 kHz) -> STREAM_STD_LOSSY
        let mut eng44 = CivicDspEngine::new(44100);
        eng44.eq_enabled = false;
        eng44.set_ta_delay_us(0);
        eng44.set_l_trim_mdb(0);
        eng44.set_headroom_mdb(0);
        eng44.set_stage_width_pct(100);
        eng44.set_neural_surround_pct(0);
        eng44.set_dsee_hx_level(crate::dsee::DseeHxEngine::LEVEL_AUTO);
        let n44 = 88200usize; // 2.0 s @ 44.1 kHz
        let mut mp3_44 = vec![0i16; n44 * 2];
        for i in 0..n44 {
            let t = i as f32 / 44100.0;
            let s = (2.0 * core::f32::consts::PI * 150.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 1000.0 * t).sin() * 3500.0
                + (2.0 * core::f32::consts::PI * 9800.0 * t).sin() * 4000.0
                + (2.0 * core::f32::consts::PI * 14200.0 * t).sin() * 3200.0;
            let v = s as i16;
            mp3_44[i * 2] = v;
            mp3_44[i * 2 + 1] = v;
        }
        let mut out44 = vec![0i16; n44 * 2];
        eng44.process_i16(&mp3_44, &mut out44, n44, false);
        let tel_44 = eng44.stream_telemetry();
        assert_eq!((tel_44 >> 8) as u8, STREAM_STD_LOSSY, "44.1k 128k cliff tel={:#x}", tel_44);
    }

    #[test]
    fn dynamic_punch_boosts_transients_without_coloring_steady_tones() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_ta_delay_us(0);
        eng.set_l_trim_mdb(0);
        eng.set_headroom_mdb(0);
        eng.set_punch_pct(80);
        eng.reset();
        assert_eq!(eng.punch_pct, 80);

        // 1) Steady 1 kHz tone (0.3 s): once envelopes settle, gain must return to ~1.0 (zero steady coloration)
        let n_steady = 14400usize;
        let mut steady = vec![0i16; n_steady * 2];
        for i in 0..n_steady {
            let s = ((2.0 * core::f32::consts::PI * 1000.0 * i as f32 / 48000.0).sin() * 8000.0) as i16;
            steady[i * 2] = s;
            steady[i * 2 + 1] = s;
        }
        let mut out_s = vec![0i16; n_steady * 2];
        eng.process_i16(&steady, &mut out_s, n_steady, false);
        let tail_peak = (10000..n_steady).map(|i| (out_s[i * 2] as i32).abs()).max().unwrap_or(0);
        assert!((tail_peak - 8000).abs() <= 250, "steady tone should stay near unity: peak={}", tail_peak);

        // 2) Percussive transient burst (quiet bed -> sudden 10x drum attack): peak must be boosted cleanly!
        eng.reset();
        let n_tr = 9600usize;
        let mut burst = vec![0i16; n_tr * 2];
        for i in 0..n_tr {
            let amp = if i >= 4800 && i < 5520 { 12000.0 } else { 1000.0 };
            let s = ((2.0 * core::f32::consts::PI * 500.0 * i as f32 / 48000.0).sin() * amp) as i16;
            burst[i * 2] = s;
            burst[i * 2 + 1] = s;
        }
        let mut out_b = vec![0i16; n_tr * 2];
        eng.process_i16(&burst, &mut out_b, n_tr, false);
        let attack_peak = (4800..5520).map(|i| (out_b[i * 2] as i32).abs()).max().unwrap_or(0);
        assert!(attack_peak > 14000 && attack_peak < 32767, "transient attack should boost cleanly: {}", attack_peak);

        // 3) Live toggle off + silence leaves zero denormals
        eng.set_punch_pct(0);
        let sil = vec![0i16; 8192 * 2];
        let mut sil_out = vec![0i16; 8192 * 2];
        eng.process_i16(&sil, &mut sil_out, 8192, false);
        assert_eq!(eng.punch_depth, 0.0);
        assert_eq!(eng.punch_env_fast, 0.0);
    }

    #[test]
    fn virtual_sub_bass_synthesizes_100hz_150hz_harmonics_and_gates_noise() {
        let mut eng = CivicDspEngine::new(48000);
        eng.eq_enabled = false;
        eng.set_ta_delay_us(0);
        eng.set_l_trim_mdb(0);
        eng.set_headroom_mdb(0);
        eng.set_virtual_bass_pct(80);
        eng.reset();
        assert_eq!(eng.virtual_bass_pct, 80);

        // Pure 50 Hz sub-bass tone -> must synthesize 100 Hz (2nd) and 150 Hz (3rd) harmonics!
        let n = 16384usize;
        let mut inp = vec![0i16; n * 2];
        for i in 0..n {
            let s = ((2.0 * core::f32::consts::PI * 50.0 * i as f32 / 48000.0).sin() * 12000.0) as i16;
            inp[i * 2] = s;
            inp[i * 2 + 1] = s;
        }
        let mut out = vec![0i16; n * 2];
        eng.process_i16(&inp, &mut out, n, false);

        let mag_at = |buf: &[i16], freq: f64| -> f64 {
            let mut re = 0.0f64;
            let mut im = 0.0f64;
            let len = 8192usize;
            for i in (n - len)..n {
                let ph = 2.0 * core::f64::consts::PI * freq * i as f64 / 48000.0;
                re += buf[i * 2] as f64 * ph.cos();
                im += buf[i * 2] as f64 * ph.sin();
            }
            (re * re + im * im).sqrt() / (len as f64 * 0.5)
        };
        let h2_100 = mag_at(&out, 100.0);
        let h3_150 = mag_at(&out, 150.0);
        assert!(h2_100 > 250.0, "should synthesize 100 Hz 2nd harmonic from 50 Hz: {:.1}", h2_100);
        assert!(h3_150 > 100.0, "should synthesize 150 Hz 3rd harmonic from 50 Hz: {:.1}", h3_150);

        // Quiet -62 dBFS rumble (amp=25) must be blocked by -50 dBFS soft gate
        eng.reset();
        let mut quiet = vec![0i16; n * 2];
        for i in 0..n {
            let s = ((2.0 * core::f32::consts::PI * 50.0 * i as f32 / 48000.0).sin() * 25.0) as i16;
            quiet[i * 2] = s;
            quiet[i * 2 + 1] = s;
        }
        eng.process_i16(&quiet, &mut out, n, false);
        assert!(mag_at(&out, 100.0) < 1.0, "-50 dBFS gate must block quiet rumble");
    }
}
