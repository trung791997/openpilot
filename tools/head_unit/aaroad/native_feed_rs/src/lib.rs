#![cfg_attr(not(test), no_std)]

extern crate alloc;

mod gles2;
mod pose;
mod simplify;
mod sprt;
mod sys;

use core::ffi::c_void;
use core::ptr;
#[cfg(target_os = "android")]
use jni_sys::jfloat;
use jni_sys::{
    jboolean, jbyte, jbyteArray, jclass, jdouble, jdoubleArray, jfloatArray, jint, jintArray,
    jstring, JNIEnv, JNI_ABORT, JNI_FALSE, JNI_TRUE,
};

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_aaroad_NativeFeedRs_nativeProbe(
    env: *mut JNIEnv,
    _cls: jclass,
) -> jstring {
    #[cfg(target_arch = "aarch64")]
    let s = c"arm64-rust-no_std";
    #[cfg(target_arch = "arm")]
    let s = c"arm32-rust-no_std";
    #[cfg(not(any(target_arch = "aarch64", target_arch = "arm")))]
    let s = c"rust-no_std";
    ((**env).v1_2.NewStringUTF)(env, s.as_ptr())
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_aaroad_NativeFeedRs_nativeParsePose(
    env: *mut JNIEnv,
    _cls: jclass,
    data: jbyteArray,
    len: jint,
    out5: jdoubleArray,
    out_flags: jintArray,
) -> jboolean {
    if data.is_null() || out5.is_null() || out_flags.is_null() || len <= 0 || len > 1024 {
        return JNI_FALSE;
    }
    let arr_len = ((**env).v1_2.GetArrayLength)(env, data);
    if len > arr_len
        || ((**env).v1_2.GetArrayLength)(env, out5) < 5
        || ((**env).v1_2.GetArrayLength)(env, out_flags) < 1
    {
        return JNI_FALSE;
    }
    let mut buf = [0u8; 1024];
    ((**env).v1_2.GetByteArrayRegion)(env, data, 0, len, buf.as_mut_ptr() as *mut jbyte);
    let Some(p) = pose::parse_pose(&buf[..len as usize]) else {
        return JNI_FALSE;
    };
    let vals = [p.lat, p.lon, p.hdg, p.spd, p.age];
    let fl = [p.flags];
    ((**env).v1_2.SetDoubleArrayRegion)(env, out5, 0, 5, vals.as_ptr());
    ((**env).v1_2.SetIntArrayRegion)(env, out_flags, 0, 1, fl.as_ptr());
    JNI_TRUE
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_aaroad_NativeFeedRs_nativeInflateSprt(
    env: *mut JNIEnv,
    _cls: jclass,
    raw: jbyteArray,
    raw_len: jint,
) -> jbyteArray {
    if raw.is_null() || raw_len < 6 {
        return ptr::null_mut();
    }
    let arr_len = ((**env).v1_2.GetArrayLength)(env, raw);
    if raw_len > arr_len {
        return ptr::null_mut();
    }
    // Copy the small compressed input before inflating so Dalvik/ART GC is never blocked during decompression.
    let mut in_buf = alloc::vec![0u8; raw_len as usize];
    ((**env).v1_2.GetByteArrayRegion)(env, raw, 0, raw_len, in_buf.as_mut_ptr() as *mut jbyte);
    let Some(out) = sprt::inflate_sprt(&in_buf) else {
        return ptr::null_mut();
    };
    if out.len() > i32::MAX as usize {
        return ptr::null_mut();
    }
    let jout = ((**env).v1_2.NewByteArray)(env, out.len() as jint);
    if jout.is_null() {
        return ptr::null_mut();
    }
    ((**env).v1_2.SetByteArrayRegion)(env, jout, 0, out.len() as jint, out.as_ptr() as *const jbyte);
    jout
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_aaroad_NativeFeedRs_nativeUnpackDeltas(
    env: *mut JNIEnv,
    _cls: jclass,
    body: jbyteArray,
    offset: jint,
    count: jint,
    out_pts: jfloatArray,
) -> jboolean {
    if body.is_null() || out_pts.is_null() || offset < 0 || count < 0 {
        return JNI_FALSE;
    }
    if count == 0 {
        return JNI_TRUE;
    }
    let body_len = ((**env).v1_2.GetArrayLength)(env, body) as i64;
    let need_bytes = (offset as i64) + (count as i64) * 8;
    let out_len = ((**env).v1_2.GetArrayLength)(env, out_pts) as i64;
    if need_bytes > body_len || out_len < (count as i64) * 2 {
        return JNI_FALSE;
    }
    let src_ptr = ((**env).v1_2.GetPrimitiveArrayCritical)(env, body, ptr::null_mut());
    if src_ptr.is_null() {
        return JNI_FALSE;
    }
    let dst_ptr = ((**env).v1_2.GetPrimitiveArrayCritical)(env, out_pts, ptr::null_mut());
    if dst_ptr.is_null() {
        ((**env).v1_2.ReleasePrimitiveArrayCritical)(env, body, src_ptr, JNI_ABORT);
        return JNI_FALSE;
    }
    let src_slice = core::slice::from_raw_parts(
        (src_ptr as *const u8).add(offset as usize),
        (count as usize) * 8,
    );
    let dst_slice = core::slice::from_raw_parts_mut(dst_ptr as *mut f32, (count as usize) * 2);
    let mut ax = 0i32;
    let mut ay = 0i32;
    sprt::unpack_delta_chunk(src_slice, &mut ax, &mut ay, dst_slice);
    ((**env).v1_2.ReleasePrimitiveArrayCritical)(env, out_pts, dst_ptr as *mut c_void, 0);
    ((**env).v1_2.ReleasePrimitiveArrayCritical)(env, body, src_ptr, JNI_ABORT);
    JNI_TRUE
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_aaroad_NativeFeedRs_nativeDrawLineGroup(
    env: *mut JNIEnv,
    _cls: jclass,
    l_r: jint,
    l_rf: jint,
    l_color: jint,
    l_seg: jint,
    l_c: jint,
    l_e: jint,
    stride: jint,
    max_quads: jint,
    half_width: jfloat,
    r: jfloat,
    g: jfloat,
    b: jfloat,
    a: jfloat,
    r_start: jintArray,
    r_len: jintArray,
    run_from: jint,
    run_to: jint,
    state_out4: jintArray,
) -> jboolean {
    if r_start.is_null()
        || r_len.is_null()
        || state_out4.is_null()
        || run_from < 0
        || run_to < run_from
    {
        return JNI_FALSE;
    }
    let cfg = gles2::LineGroupConfig {
        l_r,
        l_rf,
        l_color,
        l_seg,
        l_c,
        l_e,
        stride,
        max_quads,
        half_width,
        r,
        g,
        b,
        a,
    };
    if !cfg.is_valid() {
        return JNI_FALSE;
    }
    let start_len = ((**env).v1_2.GetArrayLength)(env, r_start);
    let len_len = ((**env).v1_2.GetArrayLength)(env, r_len);
    let state_len = ((**env).v1_2.GetArrayLength)(env, state_out4);
    if run_to > start_len || run_to > len_len || state_len < 4 {
        return JNI_FALSE;
    }
    let mut state = [0i32; 4];
    ((**env).v1_2.GetIntArrayRegion)(env, state_out4, 0, 4, state.as_mut_ptr());
    let mut ptr_page = state[0];
    let mut stats = gles2::DrawStats::default();

    if run_from < run_to {
        let mut gl = gles2::AndroidGl;
        gles2::bind_line_group_uniforms(&mut gl, &cfg);
        const CHUNK: usize = 64;
        let mut st_buf = [0i32; CHUNK];
        let mut ln_buf = [0i32; CHUNK];
        let mut idx = run_from;
        while idx < run_to {
            let n = ((run_to - idx) as usize).min(CHUNK);
            ((**env).v1_2.GetIntArrayRegion)(env, r_start, idx, n as jint, st_buf.as_mut_ptr());
            ((**env).v1_2.GetIntArrayRegion)(env, r_len, idx, n as jint, ln_buf.as_mut_ptr());
            gles2::dispatch_line_runs(
                &mut gl,
                &cfg,
                &st_buf[..n],
                &ln_buf[..n],
                &mut ptr_page,
                &mut stats,
            );
            idx += n as jint;
        }
    }

    state[0] = ptr_page;
    state[1] = stats.draws;
    state[2] = stats.ptrs;
    state[3] = stats.quads;
    ((**env).v1_2.SetIntArrayRegion)(env, state_out4, 0, 4, state.as_ptr());
    JNI_TRUE
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_aaroad_NativeFeedRs_nativeSimplifyPolyline(
    env: *mut JNIEnv,
    _cls: jclass,
    pts: jfloatArray,
    n: jint,
    tol: jdouble,
) -> jfloatArray {
    if pts.is_null() || n < 0 {
        return ptr::null_mut();
    }
    let arr_len = ((**env).v1_2.GetArrayLength)(env, pts) as i64;
    let need = (n as i64) * 2;
    if need > arr_len || need > i32::MAX as i64 {
        return ptr::null_mut();
    }
    let n_u = n as usize;
    let need_i32 = need as jint;
    let make_jfloat = |out: &[f32]| -> jfloatArray {
        let jout = ((**env).v1_2.NewFloatArray)(env, out.len() as jint);
        if !jout.is_null() && !out.is_empty() {
            ((**env).v1_2.SetFloatArrayRegion)(env, jout, 0, out.len() as jint, out.as_ptr());
        }
        jout
    };
    if n_u <= 256 {
        let mut in_buf = [0f32; 512];
        if need_i32 > 0 {
            ((**env).v1_2.GetFloatArrayRegion)(env, pts, 0, need_i32, in_buf.as_mut_ptr());
        }
        simplify::simplify_with(&in_buf[..n_u * 2], n_u, tol, make_jfloat)
    } else {
        let mut in_buf = alloc::vec![0f32; n_u * 2];
        ((**env).v1_2.GetFloatArrayRegion)(env, pts, 0, need_i32, in_buf.as_mut_ptr());
        simplify::simplify_with(&in_buf, n_u, tol, make_jfloat)
    }
}
