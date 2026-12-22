#![cfg_attr(not(test), no_std)]
#![allow(non_camel_case_types)]

extern crate alloc;

pub mod dsp;
mod sys;

use alloc::boxed::Box;
use core::ffi::c_void;
use core::ptr;

use crate::dsp::CivicDspEngine;

// Android 4.2.2 (API 17) hardware/audio_effect.h ABI (v2.0, symbol `AELI`).
pub const AUDIO_EFFECT_LIBRARY_TAG: u32 = 0x4145_4C54; // 'A','E','L','T'
pub const EFFECT_LIBRARY_API_VERSION_2_0: u32 = 0x0002_0000;
pub const EFFECT_CONTROL_API_VERSION: u32 = 0x0002_0000;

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
    desc.cpu_load = 5;    // 0.5 MIPS nominal
    desc.memory_usage = 2; // 2 KB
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
        EFFECT_CMD_SET_PARAM | EFFECT_CMD_GET_PARAM | EFFECT_CMD_SET_DEVICE
        | EFFECT_CMD_SET_VOLUME | EFFECT_CMD_SET_AUDIO_MODE => {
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

#[no_mangle]
pub static AELI: AudioEffectLibrary = AudioEffectLibrary {
    tag: AUDIO_EFFECT_LIBRARY_TAG,
    version: EFFECT_LIBRARY_API_VERSION_2_0,
    name: b"Civic10 Rust NEON DSP Library\0".as_ptr(),
    implementor: b"StarPilot\0".as_ptr(),
    create_effect: lib_create,
    release_effect: lib_release,
    get_descriptor: lib_get_descriptor,
};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aeli_lifecycle_and_processing() {
        // Verify exact Android 4.2.2 AudioEffectLibrary struct size (28B on 32-bit, 48B on 64-bit).
        let expected = if core::mem::size_of::<usize>() == 4 { 28 } else { 48 };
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
