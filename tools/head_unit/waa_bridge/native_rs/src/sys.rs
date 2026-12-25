#![allow(non_camel_case_types, dead_code, clippy::upper_case_acronyms)]

use core::ffi::c_void;

pub type c_int = i32;
pub type c_uint = u32;
pub type c_short = i16;
pub type c_ushort = u16;
pub type c_char = i8;
pub type c_uchar = u8;
pub type ssize_t = isize;
pub type size_t = usize;
pub type socklen_t = u32;
pub type sa_family_t = u16;
pub type nfds_t = usize;

// Linux (Android ARM/ARM64) constants vs macOS host constants.
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const AF_INET: c_int = 2;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const AF_UNIX: c_int = 1;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SOCK_STREAM: c_int = 1;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SOL_SOCKET: c_int = 1;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SO_REUSEADDR: c_int = 2;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SO_SNDBUF: c_int = 7;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SO_RCVBUF: c_int = 8;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const IPPROTO_IP: c_int = 0;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const IP_TOS: c_int = 1;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const IPTOS_LOWDELAY: c_int = 0x10;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const IP_TOS_VIDEO: c_int = 0xA0;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const IPPROTO_TCP: c_int = 6;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const TCP_NODELAY: c_int = 1;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const TCP_QUICKACK: c_int = 12;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const F_GETFL: c_int = 3;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const F_SETFL: c_int = 4;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const O_NONBLOCK: c_int = 0o4000;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SHUT_WR: c_int = 1;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SHUT_RDWR: c_int = 2;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const MSG_NOSIGNAL: c_int = 0x4000;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const EAGAIN: c_int = 11;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const EWOULDBLOCK: c_int = 11;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const EINTR: c_int = 4;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const EINVAL: c_int = 22;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const ENOSYS: c_int = 38;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const EOPNOTSUPP: c_int = 95;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SPLICE_F_MOVE: c_uint = 1;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub const SPLICE_F_NONBLOCK: c_uint = 2;

#[cfg(target_os = "macos")]
pub const AF_INET: c_int = 2;
#[cfg(target_os = "macos")]
pub const AF_UNIX: c_int = 1;
#[cfg(target_os = "macos")]
pub const SOCK_STREAM: c_int = 1;
#[cfg(target_os = "macos")]
pub const SOL_SOCKET: c_int = 0xffff;
#[cfg(target_os = "macos")]
pub const SO_REUSEADDR: c_int = 0x0004;
#[cfg(target_os = "macos")]
pub const SO_SNDBUF: c_int = 0x1001;
#[cfg(target_os = "macos")]
pub const SO_RCVBUF: c_int = 0x1002;
#[cfg(target_os = "macos")]
pub const SO_NOSIGPIPE: c_int = 0x1022;
#[cfg(target_os = "macos")]
pub const IPPROTO_IP: c_int = 0;
#[cfg(target_os = "macos")]
pub const IP_TOS: c_int = 3;
#[cfg(target_os = "macos")]
pub const IPTOS_LOWDELAY: c_int = 0x10;
#[cfg(target_os = "macos")]
pub const IP_TOS_VIDEO: c_int = 0xA0;
#[cfg(target_os = "macos")]
pub const IPPROTO_TCP: c_int = 6;
#[cfg(target_os = "macos")]
pub const TCP_NODELAY: c_int = 1;
#[cfg(target_os = "macos")]
pub const F_GETFL: c_int = 3;
#[cfg(target_os = "macos")]
pub const F_SETFL: c_int = 4;
#[cfg(target_os = "macos")]
pub const O_NONBLOCK: c_int = 0x0004;
#[cfg(target_os = "macos")]
pub const SHUT_WR: c_int = 1;
#[cfg(target_os = "macos")]
pub const SHUT_RDWR: c_int = 2;
#[cfg(target_os = "macos")]
pub const MSG_NOSIGNAL: c_int = 0;
#[cfg(target_os = "macos")]
pub const EAGAIN: c_int = 35;
#[cfg(target_os = "macos")]
pub const EWOULDBLOCK: c_int = 35;
#[cfg(target_os = "macos")]
pub const EINTR: c_int = 4;
#[cfg(target_os = "macos")]
pub const EINVAL: c_int = 22;
#[cfg(target_os = "macos")]
pub const ENOSYS: c_int = 78;
#[cfg(target_os = "macos")]
pub const EOPNOTSUPP: c_int = 102;

pub const POLLIN: c_short = 0x0001;
pub const POLLOUT: c_short = 0x0004;
pub const POLLERR: c_short = 0x0008;
pub const POLLHUP: c_short = 0x0010;

#[repr(C)]
#[derive(Copy, Clone)]
pub struct in_addr {
    pub s_addr: u32,
}

#[cfg(any(target_os = "android", target_os = "linux"))]
#[repr(C)]
#[derive(Copy, Clone)]
pub struct sockaddr_in {
    pub sin_family: u16,
    pub sin_port: u16,
    pub sin_addr: in_addr,
    pub sin_zero: [u8; 8],
}

#[cfg(target_os = "macos")]
#[repr(C)]
#[derive(Copy, Clone)]
pub struct sockaddr_in {
    pub sin_len: u8,
    pub sin_family: u8,
    pub sin_port: u16,
    pub sin_addr: in_addr,
    pub sin_zero: [u8; 8],
}

#[cfg(any(target_os = "android", target_os = "linux"))]
#[repr(C)]
#[derive(Copy, Clone)]
pub struct sockaddr_un {
    pub sun_family: u16,
    pub sun_path: [u8; 108],
}

#[cfg(target_os = "macos")]
#[repr(C)]
#[derive(Copy, Clone)]
pub struct sockaddr_un {
    pub sun_len: u8,
    pub sun_family: u8,
    pub sun_path: [u8; 104],
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct pollfd {
    pub fd: c_int,
    pub events: c_short,
    pub revents: c_short,
}

extern "C" {
    pub fn socket(domain: c_int, ty: c_int, protocol: c_int) -> c_int;
    pub fn bind(fd: c_int, addr: *const c_void, len: socklen_t) -> c_int;
    pub fn listen(fd: c_int, backlog: c_int) -> c_int;
    pub fn accept(fd: c_int, addr: *mut c_void, len: *mut socklen_t) -> c_int;
    pub fn connect(fd: c_int, addr: *const c_void, len: socklen_t) -> c_int;
    pub fn setsockopt(
        fd: c_int,
        level: c_int,
        name: c_int,
        val: *const c_void,
        len: socklen_t,
    ) -> c_int;
    pub fn fcntl(fd: c_int, cmd: c_int, ...) -> c_int;
    pub fn pipe(fds: *mut c_int) -> c_int;
    pub fn poll(fds: *mut pollfd, nfds: nfds_t, timeout: c_int) -> c_int;
    pub fn read(fd: c_int, buf: *mut c_void, count: size_t) -> ssize_t;
    pub fn write(fd: c_int, buf: *const c_void, count: size_t) -> ssize_t;
    pub fn recv(fd: c_int, buf: *mut c_void, len: size_t, flags: c_int) -> ssize_t;
    pub fn send(fd: c_int, buf: *const c_void, len: size_t, flags: c_int) -> ssize_t;
    pub fn shutdown(fd: c_int, how: c_int) -> c_int;
    pub fn close(fd: c_int) -> c_int;
    pub fn inet_pton(af: c_int, src: *const u8, dst: *mut c_void) -> c_int;
    pub fn inet_ntop(af: c_int, src: *const c_void, dst: *mut u8, size: socklen_t) -> *const u8;

    // Android Bionic did not export splice() until API 21; omit on 32-bit ARM (API 17 HU).
    #[cfg(all(any(target_os = "android", target_os = "linux"), not(target_arch = "arm")))]
    pub fn splice(
        fd_in: c_int,
        off_in: *mut i64,
        fd_out: c_int,
        off_out: *mut i64,
        len: size_t,
        flags: c_uint,
    ) -> ssize_t;

    #[cfg(target_os = "android")]
    fn __errno() -> *mut c_int;
    #[cfg(target_os = "linux")]
    fn __errno_location() -> *mut c_int;
    #[cfg(target_os = "macos")]
    fn __error() -> *mut c_int;

    #[cfg(not(test))]
    fn malloc(size: size_t) -> *mut c_void;
    #[cfg(not(test))]
    fn free(ptr: *mut c_void);
    #[cfg(all(not(test), any(target_os = "android", target_os = "linux")))]
    fn memalign(align: size_t, size: size_t) -> *mut c_void;
    #[cfg(not(test))]
    fn abort() -> !;
}

#[inline]
pub fn errno() -> c_int {
    unsafe {
        #[cfg(target_os = "android")]
        { *__errno() }
        #[cfg(target_os = "linux")]
        { *__errno_location() }
        #[cfg(target_os = "macos")]
        { *__error() }
    }
}

/// RAII wrapper around a POSIX file descriptor. Prevents leaks and double-close at compile time.
pub struct OwnedFd(c_int);

impl OwnedFd {
    #[inline]
    pub fn new(fd: c_int) -> Option<Self> {
        if fd >= 0 { Some(Self(fd)) } else { None }
    }

    #[inline]
    pub fn raw(&self) -> c_int {
        self.0
    }
}

impl Drop for OwnedFd {
    fn drop(&mut self) {
        if self.0 >= 0 {
            unsafe {
                close(self.0);
            }
            self.0 = -1;
        }
    }
}

// Pure bionic libc global allocator for #![no_std] cdylib builds (zero libstd / unwinder bloat).
#[cfg(not(test))]
mod no_std_rt {
    use super::*;
    use core::alloc::{GlobalAlloc, Layout};
    use core::panic::PanicInfo;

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
