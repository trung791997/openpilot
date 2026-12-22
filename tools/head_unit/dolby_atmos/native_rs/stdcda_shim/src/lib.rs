#![cfg_attr(not(test), no_std)]

use core::ffi::c_void;

extern "C" {
    fn malloc(size: usize) -> *mut c_void;
    fn free(ptr: *mut c_void);
    fn abort() -> !;
}

#[cfg(not(test))]
#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    unsafe { abort() }
}

// Android 4.2.2 (API 17) shim for libstdcda.so.
// Reiryuki's bundled libstdcda.so targets Android 8+ (@@LIBC_O, __memcpy_chk, etc.).
// libdlbatmos.so imports these 5 C++ allocation/runtime symbols plus __aeabi_lasr,
// which is absent from Android 4.2.2's libc.so/libutils.so/libm.so.

#[no_mangle]
pub unsafe extern "C" fn _Znwj(size: usize) -> *mut c_void {
    malloc(if size == 0 { 1 } else { size })
}

#[no_mangle]
pub unsafe extern "C" fn _Znaj(size: usize) -> *mut c_void {
    malloc(if size == 0 { 1 } else { size })
}

#[no_mangle]
pub unsafe extern "C" fn _ZdlPv(ptr: *mut c_void) {
    if !ptr.is_null() {
        free(ptr);
    }
}

#[no_mangle]
pub unsafe extern "C" fn _ZdaPv(ptr: *mut c_void) {
    if !ptr.is_null() {
        free(ptr);
    }
}

#[no_mangle]
pub unsafe extern "C" fn __cxa_pure_virtual() -> ! {
    abort()
}

// Explicit 32-bit lo/hi math avoids LLVM emitting a recursive call to __aeabi_lasr
// or __aeabi_llsl on armv7-linux-androideabi.
#[no_mangle]
pub extern "C" fn __aeabi_lasr(val: i64, shift: u32) -> i64 {
    let lo = val as u32;
    let hi = (val >> 32) as i32;
    let (out_lo, out_hi) = if shift == 0 {
        (lo, hi)
    } else if shift < 32 {
        ((lo >> shift) | ((hi as u32) << (32 - shift)), hi >> shift)
    } else if shift < 64 {
        ((hi >> (shift - 32)) as u32, hi >> 31)
    } else {
        let sign = hi >> 31;
        (sign as u32, sign)
    };
    ((out_lo as u64) | ((out_hi as u32 as u64) << 32)) as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn alloc_and_free_roundtrip() {
        unsafe {
            let p1 = _Znwj(64);
            assert!(!p1.is_null());
            _ZdlPv(p1);

            let p2 = _Znwj(0);
            assert!(!p2.is_null());
            _ZdlPv(p2);

            let p3 = _Znaj(128);
            assert!(!p3.is_null());
            _ZdaPv(p3);

            _ZdlPv(core::ptr::null_mut());
            _ZdaPv(core::ptr::null_mut());
        }
    }

    #[test]
    fn aeabi_lasr_matches_signed_shift() {
        let vals = [
            0_i64,
            1,
            -1,
            i64::MAX,
            i64::MIN,
            0x1234_5678_9abc_def0_i64,
            -0x1234_5678_9abc_def0_i64,
            1_i64 << 32,
            -1_i64 << 32,
        ];
        for &val in &vals {
            for &shift in &[0_u32, 1, 7, 31, 32, 33, 47, 63] {
                assert_eq!(
                    __aeabi_lasr(val, shift),
                    val >> shift,
                    "val={val:#x} shift={shift}"
                );
            }
            let expected_fill = if val < 0 { -1_i64 } else { 0_i64 };
            for &shift in &[64_u32, 65, 100, u32::MAX] {
                assert_eq!(
                    __aeabi_lasr(val, shift),
                    expected_fill,
                    "val={val:#x} shift={shift}"
                );
            }
        }
    }
}
