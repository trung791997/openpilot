#![cfg_attr(not(test), no_std)]
#![allow(non_camel_case_types)]

use core::ffi::c_void;
use core::ptr;
use core::sync::atomic::{AtomicPtr, AtomicUsize, Ordering};

// Android 4.2.2 (API 17) AudioEffect Library API 2.0 (36B on 32-bit ARM)
// bridging cleanly to libdlbatmos.so's API 3.0 (28B) AELI with zero
// per-buffer audio overhead (raw effect_handle_t is returned directly).
pub const AUDIO_EFFECT_LIBRARY_TAG: u32 = 0x4145_4C54; // 'A','E','L','T'
pub const EFFECT_LIBRARY_API_VERSION_2_0: u32 = 0x0002_0000;
pub const EFFECT_LIBRARY_API_VERSION_3_0: u32 = 0x0003_0000;
pub const EFFECT_CONTROL_API_VERSION_2_0: u32 = 0x0002_0000;

const EINVAL: i32 = -22;
const ENOENT: i32 = -2;
const ENOSYS: i32 = -38;

// 32-bit Android Bionic dlfcn.h: RTLD_NOW = 0, RTLD_LOCAL = 0.
#[cfg(not(test))]
const RTLD_NOW_LOCAL: i32 = 0;

// Init state machine (avoids pthread_mutex_t ABI assumptions across Bionic versions).
const STATE_UNINIT: usize = 0;
const STATE_LOADING: usize = 1;
const STATE_READY: usize = 2;
const STATE_FAILED: usize = 3;

#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct EffectUuid {
    pub time_low: u32,
    pub time_mid: u16,
    pub time_hi_and_version: u16,
    pub clock_seq: u16,
    pub node: [u8; 6],
}

// Dolby Atmos Ds effect UUID: 9d4921da-8225-4f29-aefa-39537a041337
pub const EFFECT_DS_UUID: EffectUuid = EffectUuid {
    time_low: 0x9d49_21da,
    time_mid: 0x8225,
    time_hi_and_version: 0x4f29,
    clock_seq: 0xaefa,
    node: [0x39, 0x53, 0x7a, 0x04, 0x13, 0x37],
};

#[repr(C)]
#[derive(Clone, Copy)]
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

pub type EffectHandle = *mut c_void;

// AudioEffect Library API 3.0 (28B on 32-bit, 48B on 64-bit) — exported by libdlbatmos.so.
#[repr(C)]
pub struct AudioEffectLibraryV3 {
    pub tag: u32,
    pub version: u32,
    pub name: *const u8,
    pub implementor: *const u8,
    pub create_effect: Option<
        unsafe extern "C" fn(
            uuid: *const EffectUuid,
            session_id: i32,
            io_id: i32,
            p_handle: *mut EffectHandle,
        ) -> i32,
    >,
    pub release_effect: Option<unsafe extern "C" fn(handle: EffectHandle) -> i32>,
    pub get_descriptor: Option<
        unsafe extern "C" fn(
            uuid: *const EffectUuid,
            p_descriptor: *mut EffectDescriptor,
        ) -> i32,
    >,
}

// AudioEffect Library API 2.0 (36B on 32-bit ARM) — required by Android 4.2.2 EffectsFactory.c.
#[repr(C)]
pub struct AudioEffectLibraryV2 {
    pub tag: u32,
    pub version: u32,
    pub name: *const u8,
    pub implementor: *const u8,
    pub query_num_effects: unsafe extern "C" fn(p_num_effects: *mut u32) -> i32,
    pub query_effect: unsafe extern "C" fn(index: u32, p_descriptor: *mut EffectDescriptor) -> i32,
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

unsafe impl Sync for AudioEffectLibraryV2 {}

static INIT_STATE: AtomicUsize = AtomicUsize::new(STATE_UNINIT);
static V3_LIB_PTR: AtomicPtr<AudioEffectLibraryV3> = AtomicPtr::new(ptr::null_mut());

#[cfg(not(test))]
#[repr(C)]
struct DlInfo {
    dli_fname: *const u8,
    dli_fbase: *mut c_void,
    dli_sname: *const u8,
    dli_saddr: *mut c_void,
}

#[cfg(not(test))]
extern "C" {
    fn dlopen(filename: *const u8, flag: i32) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const u8) -> *mut c_void;
    fn dladdr(addr: *const c_void, info: *mut DlInfo) -> i32;
    fn mprotect(addr: *mut c_void, len: usize, prot: i32) -> i32;
    fn malloc(size: usize) -> *mut c_void;
    fn free(ptr: *mut c_void);
    fn usleep(usec: u32) -> i32;
    fn abort() -> !;
}

#[cfg(test)]
extern "C" {
    fn malloc(size: usize) -> *mut c_void;
    fn free(ptr: *mut c_void);
}

// ---------------------------------------------------------------------------
// Android 5.0+ SortedVectorImpl ABI shim for Android 4.2.2 (API 17).
// Android 4.2.2's libutils.so VectorImpl had 8 reserved virtual slots before
// SortedVectorImpl::do_compare (vptr[16]), whereas Android 5.0+ removed them
// so libdlbatmos.so's SortedVector vtables place do_compare at vptr[8].
// Implementing the 6 imported SortedVectorImpl/VectorImpl methods in Rust and
// redirecting libdlbatmos.so's 6 .got.plt slots keeps libdlbatmos.so untouched
// on disk while eliminating the vtable mismatch crash.
// ---------------------------------------------------------------------------

#[repr(C)]
struct VectorImpl {
    vptr: *const *const c_void, // +0x00
    m_storage: *mut u8,         // +0x04 (preceded by 2*usize header storing capacity)
    m_count: usize,             // +0x08
    m_flags: u32,               // +0x0c
    m_item_size: usize,         // +0x10
}

const VECTOR_HDR_BYTES: usize = 2 * core::mem::size_of::<usize>();
const NAME_NOT_FOUND: isize = -2;
const ENOMEM_ISIZE: isize = -12;
const HAS_DUPLICATES: u32 = 0x0001_0000;

type DoDestroyFn = unsafe extern "C" fn(*const VectorImpl, *mut c_void, usize);
type DoCopyFn = unsafe extern "C" fn(*const VectorImpl, *mut c_void, *const c_void, usize);
type DoMoveFn = unsafe extern "C" fn(*const VectorImpl, *mut c_void, *const c_void, usize);
type DoCompareFn = unsafe extern "C" fn(*const VectorImpl, *const c_void, *const c_void) -> i32;

#[inline]
unsafe fn vtable_slot<T: Copy>(v: *const VectorImpl, idx: usize) -> T {
    let f = *(*v).vptr.add(idx);
    core::mem::transmute_copy(&f)
}

unsafe fn sv_binary_search(v: *const VectorImpl, item: *const c_void) -> (bool, usize) {
    let count = (*v).m_count;
    if count == 0 || (*v).m_storage.is_null() {
        return (false, 0);
    }
    let do_compare: DoCompareFn = vtable_slot(v, 8);
    let item_size = (*v).m_item_size;
    let storage = (*v).m_storage;
    let mut lo: usize = 0;
    let mut hi: usize = count;
    while lo < hi {
        let mid = lo + ((hi - lo) >> 1);
        let elem = storage.add(mid * item_size) as *const c_void;
        let cmp = do_compare(v, elem, item);
        if cmp < 0 {
            lo = mid + 1;
        } else if cmp > 0 {
            hi = mid;
        } else {
            return (true, mid);
        }
    }
    (false, lo)
}

unsafe extern "C" fn sv_ctor(v: *mut VectorImpl, item_size: usize, flags: u32) -> *mut VectorImpl {
    if !v.is_null() {
        (*v).m_storage = ptr::null_mut();
        (*v).m_count = 0;
        (*v).m_flags = flags;
        (*v).m_item_size = item_size;
    }
    v
}

unsafe extern "C" fn sv_clear(v: *mut VectorImpl) {
    if v.is_null() {
        return;
    }
    let count = (*v).m_count;
    if count > 0 && !(*v).m_storage.is_null() {
        let do_destroy: DoDestroyFn = vtable_slot(v, 3);
        do_destroy(v, (*v).m_storage as *mut c_void, count);
        (*v).m_count = 0;
    }
}

unsafe extern "C" fn sv_finish_vector(v: *mut VectorImpl) {
    if v.is_null() {
        return;
    }
    sv_clear(v);
    if !(*v).m_storage.is_null() {
        let raw = (*v).m_storage.sub(VECTOR_HDR_BYTES) as *mut c_void;
        free(raw);
        (*v).m_storage = ptr::null_mut();
    }
}

unsafe extern "C" fn sv_dtor(v: *mut VectorImpl) -> *mut VectorImpl {
    sv_finish_vector(v);
    v
}

unsafe extern "C" fn sv_index_of(v: *const VectorImpl, item: *const c_void) -> isize {
    if v.is_null() || item.is_null() || (*v).m_count == 0 || (*v).m_storage.is_null() {
        return NAME_NOT_FOUND;
    }
    let (found, idx) = sv_binary_search(v, item);
    if found {
        idx as isize
    } else {
        NAME_NOT_FOUND
    }
}

unsafe extern "C" fn sv_add(v: *mut VectorImpl, item: *const c_void) -> isize {
    if v.is_null() || item.is_null() || (*v).m_item_size == 0 {
        return EINVAL as isize;
    }
    let item_size = (*v).m_item_size;
    let (found, idx) = sv_binary_search(v, item);
    if found && ((*v).m_flags & HAS_DUPLICATES) == 0 {
        let slot = (*v).m_storage.add(idx * item_size) as *mut c_void;
        let do_destroy: DoDestroyFn = vtable_slot(v, 3);
        let do_copy: DoCopyFn = vtable_slot(v, 4);
        do_destroy(v, slot, 1);
        do_copy(v, slot, item, 1);
        return idx as isize;
    }

    let count = (*v).m_count;
    let cur_cap = if (*v).m_storage.is_null() {
        0
    } else {
        *((*v).m_storage.sub(VECTOR_HDR_BYTES) as *const usize)
    };
    if count >= cur_cap {
        let new_cap = if cur_cap == 0 { 8 } else { cur_cap.saturating_mul(2) };
        let alloc_bytes = match new_cap
            .checked_mul(item_size)
            .and_then(|n| n.checked_add(VECTOR_HDR_BYTES))
        {
            Some(b) => b,
            None => return ENOMEM_ISIZE,
        };
        let raw = malloc(alloc_bytes) as *mut u8;
        if raw.is_null() {
            return ENOMEM_ISIZE;
        }
        *(raw as *mut usize) = new_cap;
        let new_storage = raw.add(VECTOR_HDR_BYTES);
        if !(*v).m_storage.is_null() {
            if count > 0 {
                let do_move_fwd: DoMoveFn = vtable_slot(v, 6);
                do_move_fwd(v, new_storage as *mut c_void, (*v).m_storage as *const c_void, count);
            }
            free((*v).m_storage.sub(VECTOR_HDR_BYTES) as *mut c_void);
        }
        (*v).m_storage = new_storage;
    }

    if idx < count {
        let dst = (*v).m_storage.add((idx + 1) * item_size) as *mut c_void;
        let src = (*v).m_storage.add(idx * item_size) as *const c_void;
        let do_move_bwd: DoMoveFn = vtable_slot(v, 7);
        do_move_bwd(v, dst, src, count - idx);
    }
    let slot = (*v).m_storage.add(idx * item_size) as *mut c_void;
    let do_copy: DoCopyFn = vtable_slot(v, 4);
    do_copy(v, slot, item, 1);
    (*v).m_count = count + 1;
    idx as isize
}

#[cfg(not(test))]
unsafe fn patch_libdlbatmos_sorted_vector_got(aeli_sym: *const c_void) {
    // Verified R_ARM_JUMP_SLOT offsets in libdlbatmos.so (437,880 B):
    //   0x66f80: _ZN7android10VectorImpl13finish_vectorEv
    //   0x66f84: _ZN7android16SortedVectorImplD2Ev
    //   0x66fac: _ZNK7android16SortedVectorImpl7indexOfEPKv
    //   0x66fbc: _ZN7android16SortedVectorImplC2Ejj
    //   0x66fc0: _ZN7android10VectorImpl5clearEv
    //   0x66fc4: _ZN7android16SortedVectorImpl3addEPKv
    let mut info = DlInfo {
        dli_fname: ptr::null(),
        dli_fbase: ptr::null_mut(),
        dli_sname: ptr::null(),
        dli_saddr: ptr::null_mut(),
    };
    if dladdr(aeli_sym, &mut info) == 0 || info.dli_fbase.is_null() {
        return;
    }
    let base = info.dli_fbase as usize;
    let page = (base + 0x66f80) & !0xfff;
    // PROT_READ (1) | PROT_WRITE (2) = 3
    if mprotect(page as *mut c_void, 8192, 3) != 0 {
        return;
    }
    *((base + 0x66f80) as *mut usize) = sv_finish_vector as *const () as usize;
    *((base + 0x66f84) as *mut usize) = sv_dtor as *const () as usize;
    *((base + 0x66fac) as *mut usize) = sv_index_of as *const () as usize;
    *((base + 0x66fbc) as *mut usize) = sv_ctor as *const () as usize;
    *((base + 0x66fc0) as *mut usize) = sv_clear as *const () as usize;
    *((base + 0x66fc4) as *mut usize) = sv_add as *const () as usize;
}

#[cfg(not(test))]
#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    unsafe { abort() }
}

fn validate_v3(lib: *const AudioEffectLibraryV3) -> bool {
    if lib.is_null() {
        return false;
    }
    let r = unsafe { &*lib };
    r.tag == AUDIO_EFFECT_LIBRARY_TAG
        && r.version == EFFECT_LIBRARY_API_VERSION_3_0
        && r.create_effect.is_some()
        && r.release_effect.is_some()
        && r.get_descriptor.is_some()
}

#[cfg(not(test))]
unsafe fn load_v3_from_disk() -> *mut AudioEffectLibraryV3 {
    const PRIMARY: &[u8] = b"/system/lib/soundfx/libdlbatmos.so\0";
    const FALLBACK: &[u8] = b"libdlbatmos.so\0";
    const SYM_AELI: &[u8] = b"AELI\0";

    let mut h = dlopen(PRIMARY.as_ptr(), RTLD_NOW_LOCAL);
    if h.is_null() {
        h = dlopen(FALLBACK.as_ptr(), RTLD_NOW_LOCAL);
    }
    if h.is_null() {
        return ptr::null_mut();
    }
    let sym = dlsym(h, SYM_AELI.as_ptr()) as *mut AudioEffectLibraryV3;
    if !validate_v3(sym) {
        return ptr::null_mut();
    }
    patch_libdlbatmos_sorted_vector_got(sym as *const c_void);
    sym
}

#[cfg(test)]
unsafe fn load_v3_from_disk() -> *mut AudioEffectLibraryV3 {
    ptr::null_mut()
}

unsafe fn ensure_v3() -> Result<&'static AudioEffectLibraryV3, i32> {
    loop {
        match INIT_STATE.load(Ordering::Acquire) {
            STATE_READY => {
                let p = V3_LIB_PTR.load(Ordering::Acquire);
                return if p.is_null() { Err(ENOENT) } else { Ok(&*p) };
            }
            STATE_FAILED => return Err(ENOENT),
            STATE_UNINIT => {
                if INIT_STATE
                    .compare_exchange(
                        STATE_UNINIT,
                        STATE_LOADING,
                        Ordering::AcqRel,
                        Ordering::Acquire,
                    )
                    .is_ok()
                {
                    let loaded = load_v3_from_disk();
                    if !loaded.is_null() {
                        V3_LIB_PTR.store(loaded, Ordering::Release);
                        INIT_STATE.store(STATE_READY, Ordering::Release);
                        return Ok(&*loaded);
                    }
                    INIT_STATE.store(STATE_FAILED, Ordering::Release);
                    return Err(ENOENT);
                }
            }
            STATE_LOADING => {
                #[cfg(not(test))]
                {
                    usleep(1000);
                }
                #[cfg(test)]
                {
                    core::hint::spin_loop();
                }
            }
            _ => return Err(ENOSYS),
        }
    }
}

unsafe extern "C" fn v2_query_num_effects(p_num_effects: *mut u32) -> i32 {
    if p_num_effects.is_null() {
        return EINVAL;
    }
    if let Err(e) = ensure_v3() {
        return e;
    }
    *p_num_effects = 1;
    0
}

unsafe extern "C" fn v2_get_descriptor(
    uuid: *const EffectUuid,
    p_descriptor: *mut EffectDescriptor,
) -> i32 {
    if uuid.is_null() || p_descriptor.is_null() {
        return EINVAL;
    }
    if *uuid != EFFECT_DS_UUID {
        return EINVAL;
    }
    let v3 = match ensure_v3() {
        Ok(v) => v,
        Err(e) => return e,
    };
    let get_desc = match v3.get_descriptor {
        Some(f) => f,
        None => return ENOSYS,
    };
    let rc = get_desc(uuid, p_descriptor);
    if rc == 0 {
        // Ensure AudioFlinger 4.2.2 sees API 2.0 control descriptor version.
        (*p_descriptor).api_version = EFFECT_CONTROL_API_VERSION_2_0;
    }
    rc
}

unsafe extern "C" fn v2_query_effect(index: u32, p_descriptor: *mut EffectDescriptor) -> i32 {
    if p_descriptor.is_null() || index != 0 {
        return EINVAL;
    }
    v2_get_descriptor(&EFFECT_DS_UUID, p_descriptor)
}

unsafe extern "C" fn v2_create_effect(
    uuid: *const EffectUuid,
    session_id: i32,
    io_id: i32,
    p_handle: *mut EffectHandle,
) -> i32 {
    if uuid.is_null() || p_handle.is_null() {
        return EINVAL;
    }
    if *uuid != EFFECT_DS_UUID {
        return EINVAL;
    }
    let v3 = match ensure_v3() {
        Ok(v) => v,
        Err(e) => return e,
    };
    let create = match v3.create_effect {
        Some(f) => f,
        None => return ENOSYS,
    };
    // Direct delegation: zero per-buffer wrapper overhead on AudioFlinger's mixer thread.
    create(uuid, session_id, io_id, p_handle)
}

unsafe extern "C" fn v2_release_effect(handle: EffectHandle) -> i32 {
    if handle.is_null() {
        return EINVAL;
    }
    let v3 = match ensure_v3() {
        Ok(v) => v,
        Err(e) => return e,
    };
    let release = match v3.release_effect {
        Some(f) => f,
        None => return ENOSYS,
    };
    release(handle)
}

#[no_mangle]
pub static AELI: AudioEffectLibraryV2 = AudioEffectLibraryV2 {
    tag: AUDIO_EFFECT_LIBRARY_TAG,
    version: EFFECT_LIBRARY_API_VERSION_2_0,
    name: b"Dolby Atmos API 2.0 Rust Bridge\0".as_ptr(),
    implementor: b"StarPilot\0".as_ptr(),
    query_num_effects: v2_query_num_effects,
    query_effect: v2_query_effect,
    create_effect: v2_create_effect,
    release_effect: v2_release_effect,
    get_descriptor: v2_get_descriptor,
};

#[cfg(test)]
mod tests {
    use super::*;

    static MOCK_CREATED: AtomicUsize = AtomicUsize::new(0);
    static MOCK_RELEASED: AtomicUsize = AtomicUsize::new(0);
    static mut MOCK_TOKEN: u8 = 42;

    unsafe extern "C" fn mock_create(
        uuid: *const EffectUuid,
        _session_id: i32,
        _io_id: i32,
        p_handle: *mut EffectHandle,
    ) -> i32 {
        if uuid.is_null() || p_handle.is_null() || *uuid != EFFECT_DS_UUID {
            return EINVAL;
        }
        MOCK_CREATED.fetch_add(1, Ordering::Relaxed);
        *p_handle = core::ptr::addr_of_mut!(MOCK_TOKEN) as EffectHandle;
        0
    }

    unsafe extern "C" fn mock_release(handle: EffectHandle) -> i32 {
        if handle != core::ptr::addr_of_mut!(MOCK_TOKEN) as EffectHandle {
            return EINVAL;
        }
        MOCK_RELEASED.fetch_add(1, Ordering::Relaxed);
        0
    }

    unsafe extern "C" fn mock_get_desc(
        uuid: *const EffectUuid,
        p_desc: *mut EffectDescriptor,
    ) -> i32 {
        if uuid.is_null() || p_desc.is_null() || *uuid != EFFECT_DS_UUID {
            return EINVAL;
        }
        let mut d = EffectDescriptor {
            type_uuid: EffectUuid {
                time_low: 0x46d2_79d9,
                time_mid: 0x9be7,
                time_hi_and_version: 0x453d,
                clock_seq: 0x9d7c,
                node: [0xef, 0x93, 0x7f, 0x67, 0x99, 0x99],
            },
            uuid: EFFECT_DS_UUID,
            api_version: 0x0003_0000,
            flags: 0x0004_0288,
            cpu_load: 10,
            memory_usage: 64,
            name: [0; 64],
            implementor: [0; 64],
        };
        d.name[0] = b'D';
        d.name[1] = b's';
        d.implementor[0] = b'D';
        *p_desc = d;
        0
    }

    static mut MOCK_V3: AudioEffectLibraryV3 = AudioEffectLibraryV3 {
        tag: AUDIO_EFFECT_LIBRARY_TAG,
        version: EFFECT_LIBRARY_API_VERSION_3_0,
        name: b"MockV3\0".as_ptr(),
        implementor: b"Test\0".as_ptr(),
        create_effect: Some(mock_create),
        release_effect: Some(mock_release),
        get_descriptor: Some(mock_get_desc),
    };

    #[test]
    fn struct_sizes_and_mock_v3_delegation() {
        let expected_v2 = if core::mem::size_of::<usize>() == 4 { 36 } else { 64 };
        let expected_v3 = if core::mem::size_of::<usize>() == 4 { 28 } else { 48 };
        assert_eq!(core::mem::size_of::<AudioEffectLibraryV2>(), expected_v2);
        assert_eq!(core::mem::size_of::<AudioEffectLibraryV3>(), expected_v3);
        assert_eq!(AELI.tag, AUDIO_EFFECT_LIBRARY_TAG);
        assert_eq!(AELI.version, EFFECT_LIBRARY_API_VERSION_2_0);

        unsafe {
            assert!(validate_v3(core::ptr::addr_of!(MOCK_V3)));
            V3_LIB_PTR.store(core::ptr::addr_of_mut!(MOCK_V3), Ordering::Release);
            INIT_STATE.store(STATE_READY, Ordering::Release);

            // Null checks
            assert_eq!((AELI.query_num_effects)(ptr::null_mut()), EINVAL);
            assert_eq!((AELI.query_effect)(1, ptr::null_mut()), EINVAL);
            assert_eq!((AELI.release_effect)(ptr::null_mut()), EINVAL);

            let mut count = 0u32;
            assert_eq!((AELI.query_num_effects)(&mut count), 0);
            assert_eq!(count, 1);

            let mut desc = EffectDescriptor {
                type_uuid: EFFECT_DS_UUID,
                uuid: EffectUuid { time_low: 0, time_mid: 0, time_hi_and_version: 0, clock_seq: 0, node: [0; 6] },
                api_version: 0,
                flags: 0,
                cpu_load: 0,
                memory_usage: 0,
                name: [0; 64],
                implementor: [0; 64],
            };
            assert_eq!((AELI.query_effect)(1, &mut desc), EINVAL);
            assert_eq!((AELI.query_effect)(0, &mut desc), 0);
            assert_eq!(desc.uuid, EFFECT_DS_UUID);
            assert_eq!(desc.api_version, EFFECT_CONTROL_API_VERSION_2_0);
            assert_eq!(&desc.name[..2], b"Ds");

            let wrong_uuid = EffectUuid { time_low: 1, time_mid: 2, time_hi_and_version: 3, clock_seq: 4, node: [0; 6] };
            let mut h: EffectHandle = ptr::null_mut();
            assert_eq!((AELI.create_effect)(&wrong_uuid, 0, 0, &mut h), EINVAL);
            assert_eq!((AELI.get_descriptor)(&wrong_uuid, &mut desc), EINVAL);

            assert_eq!((AELI.create_effect)(&EFFECT_DS_UUID, 7, 13, &mut h), 0);
            assert_eq!(h, core::ptr::addr_of_mut!(MOCK_TOKEN) as EffectHandle);
            assert_eq!((AELI.release_effect)(h), 0);
            assert_eq!(MOCK_CREATED.load(Ordering::Relaxed), 1);
            assert_eq!(MOCK_RELEASED.load(Ordering::Relaxed), 1);
        }
    }

    #[test]
    fn sorted_vector_shim_insert_lookup_replace_clear() {
        #[repr(C)]
        #[derive(Clone, Copy, PartialEq, Eq, Debug)]
        struct Kv {
            k: i32,
            v: i32,
        }

        unsafe extern "C" fn noop_destroy(_: *const VectorImpl, _: *mut c_void, _: usize) {}
        unsafe extern "C" fn kv_copy(_: *const VectorImpl, dst: *mut c_void, src: *const c_void, n: usize) {
            core::ptr::copy_nonoverlapping(src as *const Kv, dst as *mut Kv, n);
        }
        unsafe extern "C" fn kv_move(_: *const VectorImpl, dst: *mut c_void, src: *const c_void, n: usize) {
            core::ptr::copy(src as *const Kv, dst as *mut Kv, n);
        }
        unsafe extern "C" fn kv_cmp(_: *const VectorImpl, a: *const c_void, b: *const c_void) -> i32 {
            let ka = (*(a as *const Kv)).k;
            let kb = (*(b as *const Kv)).k;
            if ka < kb { -1 } else if ka > kb { 1 } else { 0 }
        }

        let vtable: [*const c_void; 9] = [
            ptr::null(),
            ptr::null(),
            ptr::null(),
            noop_destroy as *const c_void,
            kv_copy as *const c_void,
            ptr::null(),
            kv_move as *const c_void,
            kv_move as *const c_void,
            kv_cmp as *const c_void,
        ];

        unsafe {
            let mut vec = VectorImpl {
                vptr: vtable.as_ptr(),
                m_storage: ptr::null_mut(),
                m_count: 99,
                m_flags: 0,
                m_item_size: 0,
            };
            assert_eq!(sv_ctor(&mut vec, core::mem::size_of::<Kv>(), 0), &mut vec as *mut VectorImpl);
            assert_eq!(vec.m_count, 0);

            // Insert 20 unsorted keys (forces realloc past initial cap 8 -> 16 -> 32)
            for i in (0..20).rev() {
                let kv = Kv { k: i * 10, v: i };
                assert!(sv_add(&mut vec, &kv as *const Kv as *const c_void) >= 0);
            }
            assert_eq!(vec.m_count, 20);

            // Replace existing key 50
            let repl = Kv { k: 50, v: 999 };
            assert_eq!(sv_add(&mut vec, &repl as *const Kv as *const c_void), 5);
            assert_eq!(vec.m_count, 20);

            // Verify sorted order and lookup
            let slice = core::slice::from_raw_parts(vec.m_storage as *const Kv, vec.m_count);
            assert_eq!(slice[5], Kv { k: 50, v: 999 });
            let probe = Kv { k: 130, v: 0 };
            assert_eq!(sv_index_of(&vec, &probe as *const Kv as *const c_void), 13);
            let miss = Kv { k: 55, v: 0 };
            assert_eq!(sv_index_of(&vec, &miss as *const Kv as *const c_void), NAME_NOT_FOUND);

            sv_clear(&mut vec);
            assert_eq!(vec.m_count, 0);
            assert_eq!(sv_dtor(&mut vec), &mut vec as *mut VectorImpl);
            assert!(vec.m_storage.is_null());
        }
    }
}
