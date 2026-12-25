#![cfg_attr(not(any(test, feature = "std")), no_std)]
#![allow(non_camel_case_types)]

extern crate alloc;

pub mod dsee;
pub mod dsp;
mod sys;

use alloc::boxed::Box;
use core::ffi::c_void;
use core::ptr;

use crate::dsp::CivicDspEngine;

// Android AudioEffect Library ABI:
// - API 2.0 (0x00020000, 36B on 32-bit ARM): required by Android 4.2.2 (API 17) EffectsFactory.c
// - API 3.0 (0x00030000, 28B/48B): Android 4.3+ (API 18+)
pub const AUDIO_EFFECT_LIBRARY_TAG: u32 = 0x4145_4C54; // 'A','E','L','T'
pub const EFFECT_LIBRARY_API_VERSION_2_0: u32 = 0x0002_0000;
pub const EFFECT_LIBRARY_API_VERSION_3_0: u32 = 0x0003_0000;
pub const EFFECT_CONTROL_API_VERSION: u32 = 0x0002_0000;

// Custom Civic DSP parameter IDs for EFFECT_CMD_SET_PARAM / EFFECT_CMD_GET_PARAM.
pub const PARAM_EQ_ENABLED: u32 = 1;       // u32: 0 or 1 (Civic10 5-band VDC)
pub const PARAM_TA_DELAY_US: u32 = 2;      // u32: 0..5000 (TA delay in microseconds)
pub const PARAM_L_TRIM_MDB: u32 = 3;       // i32: -12000..0 (active seat trim in mdB)
pub const PARAM_HEADROOM_MDB: u32 = 4;     // i32: -6000..0 (pre-limiter gain staging)
pub const PARAM_SEAT_MODE: u32 = 5;        // u32: 0=Balanced, 1=Driver, 2=Passenger
pub const PARAM_GEQ10_ENABLED: u32 = 6;    // u32: 0 or 1 (10-band peaking EQ)
pub const PARAM_STAGE_WIDTH_PCT: u32 = 7;  // u32: 50..200 (mono-safe M/S width)
pub const PARAM_BASS_MDB: u32 = 8;         // i32: 0..9000 (65 Hz low-shelf)
pub const PARAM_CLARITY_MDB: u32 = 9;      // i32: 0..6000 (3.5 kHz high-shelf)
pub const PARAM_NEURAL_SURROUND_PCT: u32 = 10; // u32: 0..100 (DTS Neural-style adaptive M/S + all-pass)
pub const PARAM_HF_RESTORE_PCT: u32 = 11;  // u32: 0..100 manual, 101=Auto AI (clean-room HF restorer)
pub const PARAM_DSEE_HX_LEVEL: u32 = 12;   // u32: 0=off, 1=Auto AI, 8..15=manual Sony DSEE HX 1x
pub const PARAM_STREAM_CLASS: u32 = 13;    // read-only u32: (stream_class << 8) | eff_pct
pub const PARAM_PUNCH_PCT: u32 = 14;       // u32: 0..100 (Dynamic Punch transient shaper)
pub const PARAM_VIRTUAL_BASS_PCT: u32 = 15; // u32: 0..100 (MaxxBass-style 30-90 Hz -> 85-220 Hz)
pub const PARAM_GEQ10_BAND_BASE: u32 = 100; // 100..109: 10-band gains in mdB (-12000..12000)

pub const EFFECT_CMD_INIT: u32 = 0;
pub const EFFECT_CMD_SET_CONFIG: u32 = 1;
pub const EFFECT_CMD_RESET: u32 = 2;
pub const EFFECT_CMD_ENABLE: u32 = 3;
pub const EFFECT_CMD_DISABLE: u32 = 4;
pub const EFFECT_CMD_SET_PARAM: u32 = 5;
pub const EFFECT_CMD_GET_PARAM: u32 = 8;
pub const EFFECT_CMD_SET_DEVICE: u32 = 9;
pub const EFFECT_CMD_SET_VOLUME: u32 = 10;
pub const EFFECT_CMD_SET_AUDIO_MODE: u32 = 11;
pub const EFFECT_CMD_GET_CONFIG: u32 = 14;

pub const EFFECT_BUFFER_ACCESS_WRITE: u8 = 1;
pub const EFFECT_BUFFER_ACCESS_ACCUMULATE: u8 = 3;

const EINVAL: i32 = -22;
const ENODATA: i32 = -61;

#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq)]
pub struct EffectUuid {
    pub time_low: u32,
    pub time_mid: u16,
    pub time_hi_and_version: u16,
    pub clock_seq: u16,
    pub node: [u8; 6],
}

// Unique Civic10 Rust DSP effect UUID: 9c4d10c0-4800-4a17-b100-00c171cd5001
pub const CIVIC_DSP_UUID: EffectUuid = EffectUuid {
    time_low: 0x9c4d_10c0,
    time_mid: 0x4800,
    time_hi_and_version: 0x4a17,
    clock_seq: 0xb100,
    node: [0x00, 0xc1, 0x71, 0xcd, 0x50, 0x01],
};

// EFFECT_UUID_NULL (insert effect type)
pub const EFFECT_TYPE_NULL: EffectUuid = EffectUuid {
    time_low: 0xec71_78ec,
    time_mid: 0xe5e1,
    time_hi_and_version: 0x4432,
    clock_seq: 0xa3f4,
    node: [0x46, 0x57, 0xe6, 0x79, 0x52, 0x10],
};

#[repr(C)]
pub struct AudioBuffer {
    pub frame_count: usize,
    pub raw: *mut c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct BufferConfig {
    pub buffer: AudioBufferPtr,
    pub sampling_rate: u32,
    pub channels: u32,
    pub buffer_provider: BufferProvider,
    pub format: u8,
    pub access_mode: u8,
    pub mask: u16,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct AudioBufferPtr {
    pub frame_count: usize,
    pub raw: *mut c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct BufferProvider {
    pub get_buffer: *const c_void,
    pub release_buffer: *const c_void,
    pub cookie: *mut c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct EffectConfig {
    pub input_cfg: BufferConfig,
    pub output_cfg: BufferConfig,
}

#[repr(C)]
pub struct EffectDescriptor {
    pub type_uuid: EffectUuid,
    pub uuid: EffectUuid,
    pub api_version: u32,
    pub flags: u32,
    pub cpu_load: u16,
    pub memory_usage: u16,
    pub name: [u8; 64],
    pub implementor: [u8; 64],
}

pub type EffectHandle = *mut *const EffectInterface;

#[repr(C)]
pub struct EffectInterface {
    pub process: unsafe extern "C" fn(
        self_: EffectHandle,
        in_buffer: *mut AudioBuffer,
        out_buffer: *mut AudioBuffer,
    ) -> i32,
    pub command: unsafe extern "C" fn(
        self_: EffectHandle,
        cmd_code: u32,
        cmd_size: u32,
        p_cmd_data: *mut c_void,
        reply_size: *mut u32,
        p_reply_data: *mut c_void,
    ) -> i32,
    pub get_descriptor: unsafe extern "C" fn(
        self_: EffectHandle,
        p_descriptor: *mut EffectDescriptor,
    ) -> i32,
    pub process_reverse: *const c_void,
}

#[repr(C)]
pub struct AudioEffectLibrary {
    pub tag: u32,
    pub version: u32,
    pub name: *const u8,
    pub implementor: *const u8,
    #[cfg(target_arch = "arm")]
    pub query_num_effects: unsafe extern "C" fn(p_num_effects: *mut u32) -> i32,
    #[cfg(target_arch = "arm")]
    pub query_effect: unsafe extern "C" fn(
        index: u32,
        p_descriptor: *mut EffectDescriptor,
    ) -> i32,
    pub create_effect: unsafe extern "C" fn(
        uuid: *const EffectUuid,
        session_id: i32,
        io_id: i32,
        p_handle: *mut EffectHandle,
    ) -> i32,
    pub release_effect: unsafe extern "C" fn(handle: EffectHandle) -> i32,
    pub get_descriptor: unsafe extern "C" fn(
        uuid: *const EffectUuid,
        p_descriptor: *mut EffectDescriptor,
    ) -> i32,
}

#[repr(C)]
struct EffectParamHeader {
    status: i32,
    psize: u32,
    vsize: u32,
}

unsafe impl Sync for EffectInterface {}
unsafe impl Sync for AudioEffectLibrary {}

#[repr(C)]
struct EffectContext {
    itfe: *const EffectInterface,
    engine: CivicDspEngine,
    access_mode: u8,
    cfg: EffectConfig,
}

fn fill_str(dst: &mut [u8; 64], src: &[u8]) {
    *dst = [0u8; 64];
    let n = src.len().min(63);
    dst[..n].copy_from_slice(&src[..n]);
}

fn fill_descriptor(desc: &mut EffectDescriptor) {
    desc.type_uuid = EFFECT_TYPE_NULL;
    desc.uuid = CIVIC_DSP_UUID;
    desc.api_version = EFFECT_CONTROL_API_VERSION;
    // EFFECT_FLAG_TYPE_INSERT (0) | EFFECT_FLAG_INSERT_LAST (2<<1)
    desc.flags = 2 << 1;
    desc.cpu_load = 5;      // 0.5 MIPS nominal (bypass/Neural); ~1% RT CPU w/ DSEE HX
    desc.memory_usage = 176; // ~176 KB incl. pre-allocated DSEE HX 1x state buffer
    fill_str(&mut desc.name, b"Civic10 Rust NEON DSP");
    fill_str(&mut desc.implementor, b"StarPilot");
}

static EFFECT_ITFE: EffectInterface = EffectInterface {
    process: fx_process,
    command: fx_command,
    get_descriptor: fx_get_descriptor,
    process_reverse: ptr::null(),
};

unsafe extern "C" fn fx_process(
    self_: EffectHandle,
    in_buffer: *mut AudioBuffer,
    out_buffer: *mut AudioBuffer,
) -> i32 {
    if self_.is_null() || in_buffer.is_null() || out_buffer.is_null() {
        return EINVAL;
    }
    let ctx = &mut *(self_ as *mut EffectContext);
    let in_b = &*in_buffer;
    let out_b = &mut *out_buffer;
    if in_b.raw.is_null() || out_b.raw.is_null() {
        return EINVAL;
    }
    let frames = in_b.frame_count.min(out_b.frame_count);
    if frames == 0 {
        return 0;
    }
    let in_pcm = core::slice::from_raw_parts(in_b.raw as *const i16, frames * 2);
    let out_pcm = core::slice::from_raw_parts_mut(out_b.raw as *mut i16, frames * 2);

    if !ctx.engine.enabled {
        if !ptr::eq(in_b.raw, out_b.raw) {
            if ctx.access_mode == EFFECT_BUFFER_ACCESS_ACCUMULATE {
                for i in 0..(frames * 2) {
                    out_pcm[i] = (out_pcm[i] as i32 + in_pcm[i] as i32).clamp(-32768, 32767) as i16;
                }
            } else {
                out_pcm.copy_from_slice(in_pcm);
            }
        }
        return ENODATA;
    }

    let accum = ctx.access_mode == EFFECT_BUFFER_ACCESS_ACCUMULATE;
    ctx.engine.process_i16(in_pcm, out_pcm, frames, accum);
    0
}

unsafe extern "C" fn fx_command(
    self_: EffectHandle,
    cmd_code: u32,
    cmd_size: u32,
    p_cmd_data: *mut c_void,
    reply_size: *mut u32,
    p_reply_data: *mut c_void,
) -> i32 {
    if self_.is_null() {
        return EINVAL;
    }
    let ctx = &mut *(self_ as *mut EffectContext);
    let write_status = |st: i32| {
        if !reply_size.is_null() && !p_reply_data.is_null() && *reply_size >= 4 {
            *(p_reply_data as *mut i32) = st;
            *reply_size = 4;
        }
    };

    match cmd_code {
        EFFECT_CMD_INIT => {
            ctx.engine.reset();
            write_status(0);
            0
        }
        EFFECT_CMD_SET_CONFIG => {
            if p_cmd_data.is_null() || (cmd_size as usize) < core::mem::size_of::<EffectConfig>() {
                return EINVAL;
            }
            let cfg = *(p_cmd_data as *const EffectConfig);
            const MASK_SMP_RATE: u16 = 0x01;
            const MASK_CHANNELS: u16 = 0x02;
            const MASK_FORMAT: u16 = 0x04;
            const MASK_ACC_MODE: u16 = 0x08;
            let in_mask = cfg.input_cfg.mask;
            let out_mask = cfg.output_cfg.mask;
            // Reject non-stereo or non-PCM_16_BIT configs so fx_process never overreads a mono/float buffer.
            if ((in_mask == 0 || (in_mask & MASK_CHANNELS) != 0) && cfg.input_cfg.channels != 3)
                || ((out_mask == 0 || (out_mask & MASK_CHANNELS) != 0) && cfg.output_cfg.channels != 3)
                || ((in_mask == 0 || (in_mask & MASK_FORMAT) != 0) && cfg.input_cfg.format != 1)
                || ((out_mask == 0 || (out_mask & MASK_FORMAT) != 0) && cfg.output_cfg.format != 1)
            {
                write_status(EINVAL);
                return 0;
            }
            ctx.cfg = cfg;
            if out_mask == 0 || (out_mask & MASK_ACC_MODE) != 0 {
                ctx.access_mode = cfg.output_cfg.access_mode;
            }
            if in_mask == 0 || (in_mask & MASK_SMP_RATE) != 0 {
                ctx.engine.configure(cfg.input_cfg.sampling_rate);
            }
            write_status(0);
            0
        }
        EFFECT_CMD_GET_CONFIG => {
            if p_reply_data.is_null()
                || reply_size.is_null()
                || (*reply_size as usize) < core::mem::size_of::<EffectConfig>()
            {
                return EINVAL;
            }
            *(p_reply_data as *mut EffectConfig) = ctx.cfg;
            *reply_size = core::mem::size_of::<EffectConfig>() as u32;
            0
        }
        EFFECT_CMD_RESET => {
            ctx.engine.reset();
            0
        }
        EFFECT_CMD_ENABLE => {
            ctx.engine.enabled = true;
            write_status(0);
            0
        }
        EFFECT_CMD_DISABLE => {
            ctx.engine.enabled = false;
            write_status(0);
            0
        }
        EFFECT_CMD_SET_PARAM => {
            let hdr_sz = core::mem::size_of::<EffectParamHeader>();
            if p_cmd_data.is_null() || (cmd_size as usize) < hdr_sz + 8 {
                write_status(EINVAL);
                return 0;
            }
            let base = p_cmd_data as *const u8;
            let hdr = &*(base as *const EffectParamHeader);
            let psize = hdr.psize as usize;
            let vsize = hdr.vsize as usize;
            let v_off = hdr_sz + if psize == 0 { 0 } else { ((psize - 1) / 4 + 1) * 4 };
            if psize < 4 || vsize < 4 || v_off + 4 > cmd_size as usize {
                write_status(EINVAL);
                return 0;
            }
            let pid = ptr::read_unaligned(base.add(hdr_sz) as *const u32);
            let val_u32 = ptr::read_unaligned(base.add(v_off) as *const u32);
            let status = match pid {
                PARAM_EQ_ENABLED => {
                    ctx.engine.eq_enabled = val_u32 != 0;
                    0
                }
                PARAM_TA_DELAY_US => {
                    ctx.engine.set_ta_delay_us(val_u32);
                    0
                }
                PARAM_L_TRIM_MDB => {
                    ctx.engine.set_l_trim_mdb(val_u32 as i32);
                    0
                }
                PARAM_HEADROOM_MDB => {
                    ctx.engine.set_headroom_mdb(val_u32 as i32);
                    0
                }
                PARAM_SEAT_MODE => {
                    ctx.engine.set_seat_mode(val_u32);
                    0
                }
                PARAM_GEQ10_ENABLED => {
                    ctx.engine.geq_enabled = val_u32 != 0;
                    0
                }
                PARAM_STAGE_WIDTH_PCT => {
                    ctx.engine.set_stage_width_pct(val_u32);
                    0
                }
                PARAM_BASS_MDB => {
                    ctx.engine.set_bass_mdb(val_u32 as i32);
                    0
                }
                PARAM_CLARITY_MDB => {
                    ctx.engine.set_clarity_mdb(val_u32 as i32);
                    0
                }
                PARAM_NEURAL_SURROUND_PCT => {
                    ctx.engine.set_neural_surround_pct(val_u32);
                    0
                }
                PARAM_HF_RESTORE_PCT => {
                    ctx.engine.set_hf_restore_pct(val_u32);
                    0
                }
                PARAM_DSEE_HX_LEVEL => {
                    ctx.engine.set_dsee_hx_level(val_u32);
                    0
                }
                PARAM_PUNCH_PCT => {
                    ctx.engine.set_punch_pct(val_u32);
                    0
                }
                PARAM_VIRTUAL_BASS_PCT => {
                    ctx.engine.set_virtual_bass_pct(val_u32);
                    0
                }
                PARAM_GEQ10_BAND_BASE..=109 => {
                    ctx.engine.set_eq10_band((pid - PARAM_GEQ10_BAND_BASE) as usize, val_u32 as i32);
                    0
                }
                _ => EINVAL,
            };
            write_status(status);
            0
        }
        EFFECT_CMD_GET_PARAM => {
            let hdr_sz = core::mem::size_of::<EffectParamHeader>();
            if p_cmd_data.is_null()
                || p_reply_data.is_null()
                || reply_size.is_null()
                || (cmd_size as usize) < hdr_sz + 4
                || (*reply_size as usize) < hdr_sz + 8
            {
                return EINVAL;
            }
            let cmd_base = p_cmd_data as *const u8;
            let hdr = &*(cmd_base as *const EffectParamHeader);
            let psize = hdr.psize as usize;
            if psize < 4 || hdr_sz + psize > cmd_size as usize {
                return EINVAL;
            }
            let pid = ptr::read_unaligned(cmd_base.add(hdr_sz) as *const u32);
            if psize != 4 {
                return EINVAL;
            }
            let v_off = hdr_sz + 4;
            let rep_base = p_reply_data as *mut u8;
            let (status, val_u32) = match pid {
                PARAM_EQ_ENABLED => (0, if ctx.engine.eq_enabled { 1 } else { 0 }),
                PARAM_TA_DELAY_US => (0, ctx.engine.ta_delay_us),
                PARAM_L_TRIM_MDB => (0, ctx.engine.l_trim_mdb as u32),
                PARAM_HEADROOM_MDB => (0, ctx.engine.headroom_mdb as u32),
                PARAM_SEAT_MODE => (0, ctx.engine.seat_mode as u32),
                PARAM_GEQ10_ENABLED => (0, if ctx.engine.geq_enabled { 1 } else { 0 }),
                PARAM_STAGE_WIDTH_PCT => (0, ctx.engine.stage_width_pct),
                PARAM_BASS_MDB => (0, ctx.engine.bass_mdb as u32),
                PARAM_CLARITY_MDB => (0, ctx.engine.clarity_mdb as u32),
                PARAM_NEURAL_SURROUND_PCT => (0, ctx.engine.neural_surround_pct),
                PARAM_HF_RESTORE_PCT => (0, ctx.engine.hf_restore_pct),
                PARAM_DSEE_HX_LEVEL => (0, ctx.engine.dsee_hx_level()),
                PARAM_STREAM_CLASS => (0, ctx.engine.stream_telemetry()),
                PARAM_PUNCH_PCT => (0, ctx.engine.punch_pct),
                PARAM_VIRTUAL_BASS_PCT => (0, ctx.engine.virtual_bass_pct),
                PARAM_GEQ10_BAND_BASE..=109 => (0, ctx.engine.eq10_mdb[(pid - PARAM_GEQ10_BAND_BASE) as usize] as u32),
                _ => (EINVAL, 0),
            };
            ptr::write_unaligned(
                rep_base as *mut EffectParamHeader,
                EffectParamHeader { status, psize: 4, vsize: 4 },
            );
            ptr::write_unaligned(rep_base.add(hdr_sz) as *mut u32, pid);
            ptr::write_unaligned(rep_base.add(v_off) as *mut u32, val_u32);
            *reply_size = (v_off + 4) as u32;
            0
        }
        EFFECT_CMD_SET_DEVICE | EFFECT_CMD_SET_VOLUME | EFFECT_CMD_SET_AUDIO_MODE => {
            write_status(0);
            0
        }
        _ => 0,
    }
}

unsafe extern "C" fn fx_get_descriptor(
    self_: EffectHandle,
    p_descriptor: *mut EffectDescriptor,
) -> i32 {
    if self_.is_null() || p_descriptor.is_null() {
        return EINVAL;
    }
    fill_descriptor(&mut *p_descriptor);
    0
}

unsafe extern "C" fn lib_create(
    uuid: *const EffectUuid,
    _session_id: i32,
    _io_id: i32,
    p_handle: *mut EffectHandle,
) -> i32 {
    if uuid.is_null() || p_handle.is_null() {
        return EINVAL;
    }
    if *uuid != CIVIC_DSP_UUID {
        return EINVAL;
    }
    let zero_cfg = EffectConfig {
        input_cfg: BufferConfig {
            buffer: AudioBufferPtr { frame_count: 0, raw: ptr::null_mut() },
            sampling_rate: 48000,
            channels: 3, // AUDIO_CHANNEL_OUT_STEREO
            buffer_provider: BufferProvider {
                get_buffer: ptr::null(),
                release_buffer: ptr::null(),
                cookie: ptr::null_mut(),
            },
            format: 1, // AUDIO_FORMAT_PCM_16_BIT
            access_mode: EFFECT_BUFFER_ACCESS_WRITE,
            mask: 0,
        },
        output_cfg: BufferConfig {
            buffer: AudioBufferPtr { frame_count: 0, raw: ptr::null_mut() },
            sampling_rate: 48000,
            channels: 3,
            buffer_provider: BufferProvider {
                get_buffer: ptr::null(),
                release_buffer: ptr::null(),
                cookie: ptr::null_mut(),
            },
            format: 1,
            access_mode: EFFECT_BUFFER_ACCESS_WRITE,
            mask: 0,
        },
    };
    let ctx = Box::new(EffectContext {
        itfe: &EFFECT_ITFE,
        engine: CivicDspEngine::new(48000),
        access_mode: EFFECT_BUFFER_ACCESS_WRITE,
        cfg: zero_cfg,
    });
    *p_handle = Box::into_raw(ctx) as EffectHandle;
    0
}

unsafe extern "C" fn lib_release(handle: EffectHandle) -> i32 {
    if handle.is_null() {
        return EINVAL;
    }
    drop(Box::from_raw(handle as *mut EffectContext));
    0
}

unsafe extern "C" fn lib_get_descriptor(
    uuid: *const EffectUuid,
    p_descriptor: *mut EffectDescriptor,
) -> i32 {
    if uuid.is_null() || p_descriptor.is_null() || *uuid != CIVIC_DSP_UUID {
        return EINVAL;
    }
    fill_descriptor(&mut *p_descriptor);
    0
}

#[cfg(target_arch = "arm")]
unsafe extern "C" fn lib_query_num_effects(p_num_effects: *mut u32) -> i32 {
    if p_num_effects.is_null() {
        return EINVAL;
    }
    *p_num_effects = 1;
    0
}

#[cfg(target_arch = "arm")]
unsafe extern "C" fn lib_query_effect(index: u32, p_descriptor: *mut EffectDescriptor) -> i32 {
    if p_descriptor.is_null() || index != 0 {
        return EINVAL;
    }
    fill_descriptor(&mut *p_descriptor);
    0
}

#[no_mangle]
pub static AELI: AudioEffectLibrary = AudioEffectLibrary {
    tag: AUDIO_EFFECT_LIBRARY_TAG,
    #[cfg(target_arch = "arm")]
    version: EFFECT_LIBRARY_API_VERSION_2_0,
    #[cfg(not(target_arch = "arm"))]
    version: EFFECT_LIBRARY_API_VERSION_3_0,
    name: b"Civic10 Rust NEON DSP Library\0".as_ptr(),
    implementor: b"StarPilot\0".as_ptr(),
    #[cfg(target_arch = "arm")]
    query_num_effects: lib_query_num_effects,
    #[cfg(target_arch = "arm")]
    query_effect: lib_query_effect,
    create_effect: lib_create,
    release_effect: lib_release,
    get_descriptor: lib_get_descriptor,
};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aeli_lifecycle_and_processing() {
        // Verify exact AudioEffectLibrary struct size:
        // - ARMv7 API 2.0: 36B (9 words)
        // - Non-ARM API 3.0: 28B on 32-bit, 48B on 64-bit
        let expected = if cfg!(target_arch = "arm") {
            36
        } else if core::mem::size_of::<usize>() == 4 {
            28
        } else {
            48
        };
        assert_eq!(core::mem::size_of::<AudioEffectLibrary>(), expected);

        unsafe {
            let mut handle: EffectHandle = ptr::null_mut();
            assert_eq!((AELI.create_effect)(&CIVIC_DSP_UUID, 0, 0, &mut handle), 0);
            assert!(!handle.is_null());

            let itfe = &**handle;
            let mut status = -1i32;
            let mut rsz = 4u32;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_ENABLE,
                    0,
                    ptr::null_mut(),
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, 0);

            // Verify SET_PARAM / GET_PARAM for headroom staging (-3.0 dB = -3000 mdB)
            let mut set_pkt = [0u32; 5];
            set_pkt[0] = 0; // status
            set_pkt[1] = 4; // psize
            set_pkt[2] = 4; // vsize
            set_pkt[3] = PARAM_HEADROOM_MDB;
            set_pkt[4] = (-3000i32) as u32;
            status = -1;
            rsz = 4;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_SET_PARAM,
                    20,
                    set_pkt.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, 0);

            let mut get_cmd = [0u32; 4];
            get_cmd[1] = 4;
            get_cmd[3] = PARAM_HEADROOM_MDB;
            let mut get_rep = [0u32; 5];
            rsz = 20;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_GET_PARAM,
                    16,
                    get_cmd.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    get_rep.as_mut_ptr() as *mut c_void,
                ),
                0
            );
            assert_eq!(get_rep[0] as i32, 0);
            assert_eq!(get_rep[4] as i32, -3000);

            // Verify SET_PARAM / GET_PARAM for PARAM_NEURAL_SURROUND_PCT (clamped to 0..100)
            set_pkt[3] = PARAM_NEURAL_SURROUND_PCT;
            set_pkt[4] = 75;
            status = -1;
            rsz = 4;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_SET_PARAM,
                    20,
                    set_pkt.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, 0);
            get_cmd[3] = PARAM_NEURAL_SURROUND_PCT;
            rsz = 20;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_GET_PARAM,
                    16,
                    get_cmd.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    get_rep.as_mut_ptr() as *mut c_void,
                ),
                0
            );
            assert_eq!(get_rep[0] as i32, 0);
            assert_eq!(get_rep[4], 75);

            // Verify SET_PARAM / GET_PARAM for PARAM_HF_RESTORE_PCT
            set_pkt[3] = PARAM_HF_RESTORE_PCT;
            set_pkt[4] = 80;
            status = -1;
            rsz = 4;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_SET_PARAM,
                    20,
                    set_pkt.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, 0);
            get_cmd[3] = PARAM_HF_RESTORE_PCT;
            rsz = 20;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_GET_PARAM,
                    16,
                    get_cmd.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    get_rep.as_mut_ptr() as *mut c_void,
                ),
                0
            );
            assert_eq!(get_rep[0] as i32, 0);
            assert_eq!(get_rep[4], 80);

            // Verify SET_PARAM / GET_PARAM for PARAM_DSEE_HX_LEVEL (0, 1=Auto, or 8..=15)
            set_pkt[3] = PARAM_DSEE_HX_LEVEL;
            set_pkt[4] = 1;
            status = -1;
            rsz = 4;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_SET_PARAM,
                    20,
                    set_pkt.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, 0);
            get_cmd[3] = PARAM_DSEE_HX_LEVEL;
            rsz = 20;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_GET_PARAM,
                    16,
                    get_cmd.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    get_rep.as_mut_ptr() as *mut c_void,
                ),
                0
            );
            assert_eq!(get_rep[0] as i32, 0);
            assert_eq!(get_rep[4], 1);

            // Verify read-only PARAM_STREAM_CLASS telemetry returns 0 status on GET and EINVAL on SET
            set_pkt[3] = PARAM_STREAM_CLASS;
            set_pkt[4] = 1;
            status = 0;
            rsz = 4;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_SET_PARAM,
                    20,
                    set_pkt.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, EINVAL);

            get_cmd[3] = PARAM_STREAM_CLASS;
            rsz = 20;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_GET_PARAM,
                    16,
                    get_cmd.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    get_rep.as_mut_ptr() as *mut c_void,
                ),
                0
            );
            assert_eq!(get_rep[0] as i32, 0);

            set_pkt[3] = PARAM_DSEE_HX_LEVEL;
            set_pkt[4] = 12;
            status = -1;
            rsz = 4;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_SET_PARAM,
                    20,
                    set_pkt.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, 0);
            get_cmd[3] = PARAM_DSEE_HX_LEVEL;
            rsz = 20;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_GET_PARAM,
                    16,
                    get_cmd.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    get_rep.as_mut_ptr() as *mut c_void,
                ),
                0
            );
            assert_eq!(get_rep[0] as i32, 0);
            assert_eq!(get_rep[4], 12);

            // Verify PARAM_PUNCH_PCT (14) and PARAM_VIRTUAL_BASS_PCT (15) round-trip + clamping over AELI
            for &(pid, set_val, exp_val) in &[
                (PARAM_PUNCH_PCT, 50u32, 50u32),
                (PARAM_PUNCH_PCT, 150u32, 100u32),
                (PARAM_VIRTUAL_BASS_PCT, 75u32, 75u32),
                (PARAM_VIRTUAL_BASS_PCT, 200u32, 100u32),
                (PARAM_PUNCH_PCT, 0u32, 0u32),
                (PARAM_VIRTUAL_BASS_PCT, 0u32, 0u32),
            ] {
                set_pkt[3] = pid;
                set_pkt[4] = set_val;
                status = -1;
                rsz = 4;
                assert_eq!(
                    (itfe.command)(
                        handle,
                        EFFECT_CMD_SET_PARAM,
                        20,
                        set_pkt.as_mut_ptr() as *mut c_void,
                        &mut rsz,
                        &mut status as *mut i32 as *mut c_void,
                    ),
                    0
                );
                assert_eq!(status, 0);
                get_cmd[3] = pid;
                rsz = 20;
                assert_eq!(
                    (itfe.command)(
                        handle,
                        EFFECT_CMD_GET_PARAM,
                        16,
                        get_cmd.as_mut_ptr() as *mut c_void,
                        &mut rsz,
                        get_rep.as_mut_ptr() as *mut c_void,
                    ),
                    0
                );
                assert_eq!(get_rep[0] as i32, 0);
                assert_eq!(get_rep[4], exp_val);
            }

            // Turn DSEE HX back off before the short 256-frame DC pass (DSEE has ~1700-frame HEQ latency)
            set_pkt[3] = PARAM_DSEE_HX_LEVEL;
            set_pkt[4] = 0;
            status = -1;
            rsz = 4;
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_SET_PARAM,
                    20,
                    set_pkt.as_mut_ptr() as *mut c_void,
                    &mut rsz,
                    &mut status as *mut i32 as *mut c_void,
                ),
                0
            );
            assert_eq!(status, 0);
            assert_eq!(
                (itfe.command)(
                    handle,
                    EFFECT_CMD_RESET,
                    0,
                    ptr::null_mut(),
                    ptr::null_mut(),
                    ptr::null_mut(),
                ),
                0
            );

            let mut in_samples = [0i16; 256 * 2];
            for i in 0..256 {
                in_samples[i * 2] = 10000;
                in_samples[i * 2 + 1] = 10000;
            }
            let mut out_samples = [0i16; 256 * 2];
            let mut in_buf = AudioBuffer { frame_count: 256, raw: in_samples.as_mut_ptr() as *mut c_void };
            let mut out_buf = AudioBuffer { frame_count: 256, raw: out_samples.as_mut_ptr() as *mut c_void };
            assert_eq!((itfe.process)(handle, &mut in_buf, &mut out_buf), 0);
            assert!(out_samples[200 * 2].abs() > 1000);

            assert_eq!((AELI.release_effect)(handle), 0);
        }
    }
}
