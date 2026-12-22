#[cfg(not(test))]
mod no_std_rt {
    use core::alloc::{GlobalAlloc, Layout};
    use core::ffi::c_void;
    use core::panic::PanicInfo;

    extern "C" {
        fn malloc(size: usize) -> *mut c_void;
        fn free(ptr: *mut c_void);
        #[cfg(any(target_os = "android", target_os = "linux"))]
        fn memalign(align: usize, size: usize) -> *mut c_void;
        fn abort() -> !;
    }

    struct LibcAlloc;

    unsafe impl GlobalAlloc for LibcAlloc {
        unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
            let size = layout.size().max(1);
            #[cfg(any(target_os = "android", target_os = "linux"))]
            {
                if layout.align() > 8 {
                    return memalign(layout.align(), size) as *mut u8;
                }
            }
            malloc(size) as *mut u8
        }

        unsafe fn dealloc(&self, ptr: *mut u8, _layout: Layout) {
            if !ptr.is_null() {
                free(ptr as *mut c_void);
            }
        }
    }

    #[global_allocator]
    static ALLOC: LibcAlloc = LibcAlloc;

    #[panic_handler]
    fn panic(_info: &PanicInfo) -> ! {
        unsafe { abort() }
    }

    // Precompiled core/alloc rlibs reference rust_eh_personality even with panic=abort;
    // define it locally so Android's BIND_NOW linker never sees an unresolved UND symbol.
    #[no_mangle]
    extern "C" fn rust_eh_personality() {
        unsafe { abort() }
    }
}
