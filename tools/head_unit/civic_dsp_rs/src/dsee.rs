//! Safe `#![no_std]` Rust wrapper for the 1x same-rate Sony DSEE HX kernel
//! (`HEQ` + `F76`, native IEEE `f64` biquads, zero heap allocation on the RT audio thread).

use alloc::vec;
use alloc::vec::Vec;

const HEQ_RING_LEN: usize = 1589;
const HEQ_HIST_LEN: usize = 42;
const HOP_FRAMES: usize = 128;
const HOP_SAMPLES: usize = HOP_FRAMES * 2;
const Q31_FROM_NORM: f64 = 2_147_483_648.0;
const NORM_FROM_Q31: f64 = 1.0 / 2_147_483_648.0;

#[repr(C)]
#[derive(Default)]
struct DseeCfg {
    f76: i32,
    f80: i32,
    upmode: i32,
    src: i32,
    dst: i32,
    step_src: i32,
    step_dst: i32,
    n12: i32,
    f18992: i32,
    nblk: i32,
    off_up: i32,
    off_low: i32,
    channels: i32,
    nch_gate: i32,
    st1: i32,
    active: i32,
    rs_in: i32,
    rs_out: i32,
    rate: i32,
    gain_a: f32,
    gain_b: f32,
    gain_c: f32,
    gain_e: f32,
}

#[repr(C)]
#[derive(Default)]
struct DseeSource {
    mode: i32,
    channels: i32,
    codec: i32,
    input_fs: i32,
    output_fs: i32,
    input_bits: i32,
    output_bits: i32,
    vbr: i32,
    abr: i32,
    sb: i32,
    head: i32,
    dcr: i32,
    gain: i32,
    offset: i32,
}

extern "C" {
    fn dsee_mem_size() -> i32;
    fn dsee_open_source_1x(
        mem: *mut u8,
        mem_size: i32,
        s: *const DseeSource,
        level_override: i32,
        out: *mut DseeCfg,
    ) -> i32;
    fn dsee_heq_delays(rate: i32, delay: *mut i32) -> i32;
    fn dsee_heq_gain(bits: i32, gain: *mut f32) -> i32;
    fn dsee_heq(
        ring0: *mut f32,
        ring1: *mut f32,
        hist0: *mut f32,
        hist1: *mut f32,
        lag: *mut i32,
        hidx: *mut i32,
        delay: *const i32,
        gain: f64,
        inp: *const i32,
        out: *mut i32,
        nframe: i32,
    );
    fn dsee_f76_frame(
        mem: *mut u8,
        pcm: *mut f32,
        n_in_ch: i32,
        n_out_ch: i32,
        wb_f32_off: i32,
    );
}

pub struct DseeHxEngine {
    sample_rate: u32,
    level: u32, // 0 = OFF, 8..=15 = active Sony F76 level (12 = typical 128-192k lossy)
    ready: bool,
    mem: Vec<u8>,
    ring0: Vec<f32>,
    ring1: Vec<f32>,
    hist0: [f32; HEQ_HIST_LEN],
    hist1: [f32; HEQ_HIST_LEN],
    delay: [i32; 7],
    heq_gain: f64,
    lag: i32,
    hidx: i32,
    // Fixed 128-frame stereo hop buffers (zero RT allocation)
    in_fifo: [i32; HOP_SAMPLES],
    heq_buf: [i32; HOP_SAMPLES],
    dry_fifo: [f32; HOP_SAMPLES],
    out_fifo: [f32; HOP_SAMPLES],
    fifo_pos: usize,
    fade_gain: f32,
    fade_step: f32,
    fading_out: bool,
}

impl DseeHxEngine {
    pub const LEVEL_AUTO: u32 = 1;

    pub fn new(sample_rate: u32) -> Self {
        let raw_sz = unsafe { dsee_mem_size() };
        let mem_sz = if raw_sz > 0 { raw_sz as usize } else { 0 };
        let sr = if sample_rate == 44100 { 44100 } else { 48000 };
        Self {
            sample_rate: sr,
            level: 0,
            ready: false,
            mem: vec![0u8; mem_sz],
            ring0: vec![0.0f32; HEQ_RING_LEN * 2],
            ring1: vec![0.0f32; HEQ_RING_LEN * 2],
            hist0: [0.0f32; HEQ_HIST_LEN],
            hist1: [0.0f32; HEQ_HIST_LEN],
            delay: [0i32; 7],
            heq_gain: 0.0,
            lag: 0,
            hidx: 0,
            in_fifo: [0i32; HOP_SAMPLES],
            heq_buf: [0i32; HOP_SAMPLES],
            dry_fifo: [0.0f32; HOP_SAMPLES],
            out_fifo: [0.0f32; HOP_SAMPLES],
            fifo_pos: 0,
            fade_gain: 1.0,
            fade_step: 1.0 / (0.010 * sr as f32),
            fading_out: false,
        }
    }

    pub fn level(&self) -> u32 {
        self.level
    }

    pub fn is_auto(&self) -> bool {
        self.level == Self::LEVEL_AUTO
    }

    pub fn is_active(&self) -> bool {
        (self.level != 0 || self.fading_out) && self.ready
    }

    pub fn set_sample_rate(&mut self, sample_rate: u32) {
        let next = if sample_rate == 44100 { 44100 } else { 48000 };
        if next != self.sample_rate {
            self.sample_rate = next;
            self.fade_step = 1.0 / (0.010 * next as f32);
            self.fading_out = false;
            if self.level != 0 {
                self.reinit();
            }
        }
    }

    /// 0 = OFF; 1 = Auto (AI Adaptive wet/dry over Lv 10); 8..=15 = Manual Sony F76 level.
    pub fn set_level(&mut self, level: u32) {
        let clamped = if level == 0 {
            0
        } else if level == Self::LEVEL_AUTO {
            Self::LEVEL_AUTO
        } else {
            level.clamp(8, 15)
        };
        if clamped != self.level {
            let was_active = self.level != 0 && self.ready;
            self.level = clamped;
            if clamped != 0 {
                self.fading_out = false;
                self.reinit();
            } else if was_active {
                // Smooth 10 ms fade-out before releasing streaming buffers
                self.fading_out = true;
            } else {
                self.fading_out = false;
                self.clear_streaming_state();
            }
        }
    }

    pub fn reset(&mut self) {
        self.fading_out = false;
        if self.level != 0 {
            self.reinit();
        } else {
            self.clear_streaming_state();
        }
    }

    fn clear_streaming_state(&mut self) {
        self.ring0.fill(0.0);
        self.ring1.fill(0.0);
        self.hist0 = [0.0; HEQ_HIST_LEN];
        self.hist1 = [0.0; HEQ_HIST_LEN];
        self.lag = 0;
        self.hidx = 0;
        self.in_fifo = [0; HOP_SAMPLES];
        self.heq_buf = [0; HOP_SAMPLES];
        self.dry_fifo = [0.0; HOP_SAMPLES];
        self.out_fifo = [0.0; HOP_SAMPLES];
        self.fifo_pos = 0;
    }

    fn reinit(&mut self) {
        if self.mem.is_empty() {
            self.ready = false;
            return;
        }
        self.mem.fill(0);
        self.clear_streaming_state();
        self.fade_gain = 0.0;
        self.fading_out = false;

        let eff_level = if self.level == 0 {
            12
        } else if self.level == Self::LEVEL_AUTO {
            10 // Full Sony F76 headroom; AI stream analyzer scales phase-aligned wet/dry blend
        } else {
            self.level as i32
        };
        let fs = self.sample_rate as i32;
        // Direct 1x same-rate MP3 128k stereo descriptor (matches dsee_fill_source output)
        let src = DseeSource {
            mode: 1,
            channels: 2,
            codec: 2,
            input_fs: fs,
            output_fs: fs,
            input_bits: 16,
            output_bits: 16,
            vbr: 0,
            abr: 128,
            sb: 0,
            head: 0,
            dcr: 0,
            gain: 1,
            offset: 3,
        };

        let mut cfg = DseeCfg::default();
        let mut gain_f = 0.0f32;
        unsafe {
            let orc = dsee_open_source_1x(
                self.mem.as_mut_ptr(),
                self.mem.len() as i32,
                &src,
                eff_level,
                &mut cfg,
            );
            if orc != 0 || cfg.f76 == 0 || cfg.step_src as usize != HOP_FRAMES {
                self.ready = false;
                return;
            }
            if dsee_heq_delays(cfg.src, self.delay.as_mut_ptr()) != 0 {
                self.ready = false;
                return;
            }
            if dsee_heq_gain(16, &mut gain_f) != 0 {
                self.ready = false;
                return;
            }
        }
        self.heq_gain = gain_f as f64;
        self.ready = true;
    }

    /// Streams one stereo sample pair in normalized `f32` (`-1.0..1.0`).
    /// `f76_mix` (`0.0..=1.0`) scales ONLY the phase-aligned Sony F76 restoration delta
    /// against `dry_fifo`, so AI Auto mode modulates smoothly with zero comb filtering.
    #[inline(always)]
    pub fn process_sample(&mut self, l: f32, r: f32, f76_mix: f32) -> (f32, f32) {
        let mix = f76_mix.clamp(0.0, 1.0);
        if self.fading_out {
            let idx = self.fifo_pos * 2;
            let g = self.fade_gain;
            let out_l = (self.dry_fifo[idx] + (self.out_fifo[idx] - self.dry_fifo[idx]) * mix) * g;
            let out_r = (self.dry_fifo[idx + 1] + (self.out_fifo[idx + 1] - self.dry_fifo[idx + 1]) * mix) * g;
            let next_g = (g - self.fade_step).max(0.0);
            self.fade_gain = next_g;
            if next_g == 0.0 {
                self.fading_out = false;
                self.clear_streaming_state();
                return (0.0, 0.0);
            }
            let ql = ((l as f64) * Q31_FROM_NORM).clamp(-2_147_483_648.0, 2_147_483_647.0) as i32;
            let qr = ((r as f64) * Q31_FROM_NORM).clamp(-2_147_483_648.0, 2_147_483_647.0) as i32;
            self.in_fifo[idx] = ql;
            self.in_fifo[idx + 1] = qr;
            self.fifo_pos += 1;
            if self.fifo_pos == HOP_FRAMES {
                self.run_hop();
                self.fifo_pos = 0;
            }
            return (out_l, out_r);
        }

        let idx = self.fifo_pos * 2;
        let g = self.fade_gain;
        if g < 1.0 {
            self.fade_gain = (g + self.fade_step).min(1.0);
        }
        let dl = self.dry_fifo[idx];
        let dr = self.dry_fifo[idx + 1];
        let out_l = (dl + (self.out_fifo[idx] - dl) * mix) * g;
        let out_r = (dr + (self.out_fifo[idx + 1] - dr) * mix) * g;

        let ql = ((l as f64) * Q31_FROM_NORM).clamp(-2_147_483_648.0, 2_147_483_647.0) as i32;
        let qr = ((r as f64) * Q31_FROM_NORM).clamp(-2_147_483_648.0, 2_147_483_647.0) as i32;
        self.in_fifo[idx] = ql;
        self.in_fifo[idx + 1] = qr;
        self.fifo_pos += 1;

        if self.fifo_pos == HOP_FRAMES {
            self.run_hop();
            self.fifo_pos = 0;
        }

        (out_l, out_r)
    }

    fn run_hop(&mut self) {
        unsafe {
            dsee_heq(
                self.ring0.as_mut_ptr(),
                self.ring1.as_mut_ptr(),
                self.hist0.as_mut_ptr(),
                self.hist1.as_mut_ptr(),
                &mut self.lag,
                &mut self.hidx,
                self.delay.as_ptr(),
                self.heq_gain,
                self.in_fifo.as_ptr(),
                self.heq_buf.as_mut_ptr(),
                HOP_FRAMES as i32,
            );
            for i in 0..HOP_SAMPLES {
                let s = ((self.heq_buf[i] as f64) * NORM_FROM_Q31) as f32;
                self.dry_fifo[i] = s;
                self.out_fifo[i] = s;
            }
            dsee_f76_frame(
                self.mem.as_mut_ptr(),
                self.out_fifo.as_mut_ptr(),
                HOP_FRAMES as i32,
                HOP_FRAMES as i32,
                0,
            );
        }
    }
}
