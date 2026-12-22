#![cfg_attr(not(test), no_std)]

extern crate alloc;

mod relay;
mod sys;

use alloc::boxed::Box;
use core::ffi::CStr;
use core::ptr;
use jni_sys::{jboolean, jclass, jint, jlong, jlongArray, jobject, jstring, JNIEnv, JNI_FALSE, JNI_TRUE};

use crate::relay::WaaRelayServer;

unsafe fn jstring_to_str<'a>(env: *mut JNIEnv, js: jstring) -> Option<(*const u8, &'a str)> {
    if js.is_null() {
        return None;
    }
    let p = ((**env).v1_2.GetStringUTFChars)(env, js, ptr::null_mut());
    if p.is_null() {
        return None;
    }
    match CStr::from_ptr(p).to_str().ok() {
        Some(text) => Some((p as *const u8, text)),
        None => {
            ((**env).v1_2.ReleaseStringUTFChars)(env, js, p);
            None
        }
    }
}

unsafe fn release_jstring(env: *mut JNIEnv, js: jstring, p: *const u8) {
    if !js.is_null() && !p.is_null() {
        ((**env).v1_2.ReleaseStringUTFChars)(env, js, p as *const core::ffi::c_char);
    }
}

unsafe fn clear_exception(env: *mut JNIEnv) {
    if ((**env).v1_2.ExceptionCheck)(env) {
        ((**env).v1_2.ExceptionClear)(env);
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_waabridge_WaaNativeRelay_nativeBackend(
    env: *mut JNIEnv,
    _cls: jclass,
) -> jstring {
    ((**env).v1_2.NewStringUTF)(env, c"rust-no_std".as_ptr())
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_waabridge_WaaNativeRelay_nativeStart(
    env: *mut JNIEnv,
    _cls: jclass,
    jbind: jstring,
    port: jint,
    jname: jstring,
) -> jlong {
    let Some((np, name)) = jstring_to_str(env, jname) else {
        return 0;
    };
    let bind_opt = jstring_to_str(env, jbind);
    let srv = WaaRelayServer::start(bind_opt.map(|(_, s)| s), port, name);
    if let Some((bp, _)) = bind_opt {
        release_jstring(env, jbind, bp);
    }
    release_jstring(env, jname, np);
    match srv {
        Some(b) => Box::into_raw(b) as jlong,
        None => 0,
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_waabridge_WaaNativeRelay_nativeRunOnce(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    listener: jobject,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let srv = &*(handle as *const WaaRelayServer);
    if listener.is_null() {
        return srv.accept_and_pump(None);
    }
    let lcls = ((**env).v1_2.GetObjectClass)(env, listener);
    let mid = if !lcls.is_null() {
        let m = ((**env).v1_2.GetMethodID)(
            env,
            lcls,
            c"onPeerAccepted".as_ptr(),
            c"(Ljava/lang/String;)V".as_ptr(),
        );
        clear_exception(env);
        ((**env).v1_2.DeleteLocalRef)(env, lcls);
        m
    } else {
        ptr::null_mut()
    };

    if mid.is_null() {
        return srv.accept_and_pump(None);
    }

    let mut cb = |peer_ip: &str| {
        let mut buf = [0u8; 64];
        let n = peer_ip.len().min(buf.len() - 1);
        buf[..n].copy_from_slice(&peer_ip.as_bytes()[..n]);
        let jip = ((**env).v1_2.NewStringUTF)(env, buf.as_ptr() as *const core::ffi::c_char);
        if !jip.is_null() {
            ((**env).v1_2.CallVoidMethod)(env, listener, mid, jip);
            clear_exception(env);
            ((**env).v1_2.DeleteLocalRef)(env, jip);
        }
    };
    srv.accept_and_pump(Some(&mut cb))
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_waabridge_WaaNativeRelay_nativeGetStats(
    env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
    out5: jlongArray,
) {
    if out5.is_null() {
        return;
    }
    let len = ((**env).v1_2.GetArrayLength)(env, out5);
    if len < 5 {
        return;
    }
    let stats = if handle != 0 {
        (*(handle as *const WaaRelayServer)).stats()
    } else {
        [0i64; 5]
    };
    ((**env).v1_2.SetLongArrayRegion)(env, out5, 0, 5, stats.as_ptr());
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_waabridge_WaaNativeRelay_nativeIsListening(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) -> jboolean {
    if handle != 0 && (*(handle as *const WaaRelayServer)).is_listening() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_waabridge_WaaNativeRelay_nativeStop(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle != 0 {
        (*(handle as *const WaaRelayServer)).stop();
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_starpilot_waabridge_WaaNativeRelay_nativeDestroy(
    _env: *mut JNIEnv,
    _cls: jclass,
    handle: jlong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut WaaRelayServer));
    }
}
