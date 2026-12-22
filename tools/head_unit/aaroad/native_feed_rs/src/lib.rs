#![cfg_attr(not(test), no_std)]

extern crate alloc;

mod pose;
mod sprt;
mod sys;

use core::ffi::c_void;
use core::ptr;
use jni_sys::{
    jboolean, jbyte, jbyteArray, jclass, jdoubleArray, jfloatArray, jint, jintArray, jstring,
    JNIEnv, JNI_ABORT, JNI_FALSE, JNI_TRUE,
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
    // Zero-copy read via GetPrimitiveArrayCritical; release BEFORE any JNI allocation (NewByteArray).
    let raw_ptr = ((**env).v1_2.GetPrimitiveArrayCritical)(env, raw, ptr::null_mut());
    if raw_ptr.is_null() {
        return ptr::null_mut();
    }
    let in_slice = core::slice::from_raw_parts(raw_ptr as *const u8, raw_len as usize);
    let inflated = sprt::inflate_sprt(in_slice);
    ((**env).v1_2.ReleasePrimitiveArrayCritical)(env, raw, raw_ptr, JNI_ABORT);

    let Some(out) = inflated else {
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
