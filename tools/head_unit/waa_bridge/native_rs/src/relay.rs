use alloc::boxed::Box;
use alloc::vec::Vec;
use core::ffi::c_void;
use core::mem;
use core::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, Ordering};

use crate::sys::{self, OwnedFd};

const RELAY_BUF_SIZE: usize = 64 * 1024;
const RELAY_SOCK_BUF: i32 = 512 * 1024;

pub struct WaaRelayServer {
    listen_fd: AtomicI32,
    wake_read: OwnedFd,
    wake_write: OwnedFd,
    abstract_name: [u8; 108],
    name_len: usize,

    running: AtomicBool,
    listening: AtomicBool,
    active: AtomicBool,
    splice_used: AtomicBool,
    splice_disabled: AtomicBool,
    up_bytes: AtomicI64,
    down_bytes: AtomicI64,
    sessions: AtomicI64,
}

#[inline]
fn set_nonblock(fd: i32) {
    unsafe {
        let fl = sys::fcntl(fd, sys::F_GETFL, 0);
        if fl >= 0 {
            sys::fcntl(fd, sys::F_SETFL, fl | sys::O_NONBLOCK);
        }
    }
}

#[inline]
fn setsockopt_int(fd: i32, level: i32, name: i32, val: i32) {
    unsafe {
        sys::setsockopt(
            fd,
            level,
            name,
            &val as *const i32 as *const c_void,
            mem::size_of::<i32>() as sys::socklen_t,
        );
    }
}

fn tune_tcp(fd: i32) {
    setsockopt_int(fd, sys::IPPROTO_TCP, sys::TCP_NODELAY, 1);
    setsockopt_int(fd, sys::SOL_SOCKET, sys::SO_RCVBUF, RELAY_SOCK_BUF);
    setsockopt_int(fd, sys::SOL_SOCKET, sys::SO_SNDBUF, RELAY_SOCK_BUF);
    // DSCP CS5 (0xA0) -> UP 5 -> WMM AC_VI (Video); IPTOS_LOWDELAY (0x10) maps to AC_BE.
    setsockopt_int(fd, sys::IPPROTO_IP, sys::IP_TOS, sys::IP_TOS_VIDEO);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    setsockopt_int(fd, sys::IPPROTO_TCP, sys::TCP_QUICKACK, 1);
    #[cfg(target_os = "macos")]
    setsockopt_int(fd, sys::SOL_SOCKET, sys::SO_NOSIGPIPE, 1);
}

fn tune_unix(fd: i32) {
    setsockopt_int(fd, sys::SOL_SOCKET, sys::SO_RCVBUF, RELAY_SOCK_BUF);
    setsockopt_int(fd, sys::SOL_SOCKET, sys::SO_SNDBUF, RELAY_SOCK_BUF);
    #[cfg(target_os = "macos")]
    setsockopt_int(fd, sys::SOL_SOCKET, sys::SO_NOSIGPIPE, 1);
}

fn make_pipe() -> Option<(OwnedFd, OwnedFd)> {
    let mut fds = [-1i32; 2];
    if unsafe { sys::pipe(fds.as_mut_ptr()) } != 0 {
        return None;
    }
    set_nonblock(fds[0]);
    set_nonblock(fds[1]);
    Some((OwnedFd::new(fds[0])?, OwnedFd::new(fds[1])?))
}

fn make_sockaddr_in(bind_ip: Option<&str>, port: u16) -> Option<sys::sockaddr_in> {
    let mut sa: sys::sockaddr_in = unsafe { mem::zeroed() };
    #[cfg(target_os = "macos")]
    {
        sa.sin_len = mem::size_of::<sys::sockaddr_in>() as u8;
        sa.sin_family = sys::AF_INET as u8;
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        sa.sin_family = sys::AF_INET as u16;
    }
    sa.sin_port = port.to_be();

    match bind_ip {
        None | Some("") | Some("0.0.0.0") => {
            sa.sin_addr.s_addr = 0;
        }
        Some(ip) => {
            if ip.len() >= 64 {
                return None;
            }
            let mut cstr = [0u8; 64];
            cstr[..ip.len()].copy_from_slice(ip.as_bytes());
            let rc = unsafe {
                sys::inet_pton(
                    sys::AF_INET,
                    cstr.as_ptr(),
                    &mut sa.sin_addr as *mut sys::in_addr as *mut c_void,
                )
            };
            if rc != 1 {
                return None;
            }
        }
    }
    Some(sa)
}

fn connect_local_target(name: &[u8]) -> Option<OwnedFd> {
    let fd = OwnedFd::new(unsafe { sys::socket(sys::AF_UNIX, sys::SOCK_STREAM, 0) })?;
    let mut addr: sys::sockaddr_un = unsafe { mem::zeroed() };

    #[cfg(any(target_os = "android", target_os = "linux"))]
    let alen: sys::socklen_t = {
        if name.is_empty() || name.len() >= addr.sun_path.len() - 1 {
            return None;
        }
        addr.sun_family = sys::AF_UNIX as u16;
        addr.sun_path[0] = 0;
        addr.sun_path[1..1 + name.len()].copy_from_slice(name);
        (2 + 1 + name.len()) as sys::socklen_t
    };

    #[cfg(target_os = "macos")]
    let alen: sys::socklen_t = {
        if name.is_empty() || name.len() >= addr.sun_path.len() {
            return None;
        }
        addr.sun_family = sys::AF_UNIX as u8;
        addr.sun_path[..name.len()].copy_from_slice(name);
        let len = 2 + name.len() + 1;
        addr.sun_len = len as u8;
        len as sys::socklen_t
    };

    let rc = unsafe {
        sys::connect(fd.raw(), &addr as *const sys::sockaddr_un as *const c_void, alen)
    };
    if rc != 0 {
        return None;
    }
    tune_unix(fd.raw());
    set_nonblock(fd.raw());
    Some(fd)
}

struct DirState {
    from_fd: i32,
    to_fd: i32,
    pipe: Option<(OwnedFd, OwnedFd)>,
    p_bytes: usize,
    buf: Vec<u8>,
    off: usize,
    len: usize,
    eof_in: bool,
    closed_out: bool,
    is_up: bool,
}

enum Step {
    Ok,
    Blocked,
    DisableSplice,
    Closed,
}

impl DirState {
    fn new(from_fd: i32, to_fd: i32, is_up: bool, want_splice: bool) -> Self {
        #[cfg(all(any(target_os = "android", target_os = "linux"), not(target_arch = "arm")))]
        let pipe = if want_splice { make_pipe() } else { None };
        #[cfg(not(all(any(target_os = "android", target_os = "linux"), not(target_arch = "arm"))))]
        let pipe = {
            let _ = want_splice;
            None
        };
        Self {
            from_fd,
            to_fd,
            pipe,
            p_bytes: 0,
            buf: Vec::new(),
            off: 0,
            len: 0,
            eof_in: false,
            closed_out: false,
            is_up,
        }
    }

    #[inline]
    fn ensure_buf(&mut self) {
        if self.buf.is_empty() {
            self.buf.resize(RELAY_BUF_SIZE, 0);
        }
    }

    #[inline]
    fn add_bytes(&self, srv: &WaaRelayServer, n: i64) {
        if self.is_up {
            srv.up_bytes.fetch_add(n, Ordering::Relaxed);
        } else {
            srv.down_bytes.fetch_add(n, Ordering::Relaxed);
        }
    }

    #[inline]
    fn pending(&self, use_splice: bool) -> bool {
        if use_splice { self.p_bytes > 0 } else { self.off < self.len }
    }

    fn flush_buf(&mut self, srv: &WaaRelayServer) -> Step {
        while self.off < self.len {
            let slice = &self.buf[self.off..self.len];
            let w = unsafe {
                sys::send(self.to_fd, slice.as_ptr() as *const c_void, slice.len(), sys::MSG_NOSIGNAL)
            };
            if w > 0 {
                self.off += w as usize;
                self.add_bytes(srv, w as i64);
            } else if w < 0 {
                let e = sys::errno();
                if e == sys::EAGAIN || e == sys::EWOULDBLOCK {
                    return Step::Blocked;
                }
                return Step::Closed;
            } else {
                return Step::Closed;
            }
        }
        self.off = 0;
        self.len = 0;
        Step::Ok
    }

    fn pump_buf(&mut self, srv: &WaaRelayServer) -> Step {
        self.ensure_buf();
        match self.flush_buf(srv) {
            Step::Ok => {}
            other => return other,
        }
        if self.eof_in {
            if !self.closed_out {
                unsafe { sys::shutdown(self.to_fd, sys::SHUT_WR) };
                self.closed_out = true;
            }
            return Step::Ok;
        }
        let mut got_data = false;
        let mut step = Step::Ok;
        for _ in 0..16 {
            let r = unsafe {
                sys::recv(self.from_fd, self.buf.as_mut_ptr() as *mut c_void, self.buf.len(), 0)
            };
            if r > 0 {
                got_data = true;
                self.off = 0;
                self.len = r as usize;
                match self.flush_buf(srv) {
                    Step::Ok => {}
                    other => {
                        step = other;
                        break;
                    }
                }
            } else if r == 0 {
                self.eof_in = true;
                if !self.closed_out {
                    unsafe { sys::shutdown(self.to_fd, sys::SHUT_WR) };
                    self.closed_out = true;
                }
                break;
            } else {
                let e = sys::errno();
                if e != sys::EAGAIN && e != sys::EWOULDBLOCK {
                    step = Step::Closed;
                }
                break;
            }
        }
        // Re-arm TCP_QUICKACK after recv() so Linux 3.1 never falls back to 40 ms delayed ACKs.
        #[cfg(any(target_os = "android", target_os = "linux"))]
        if self.is_up && got_data && !self.eof_in && !matches!(step, Step::Closed) {
            setsockopt_int(self.from_fd, sys::IPPROTO_TCP, sys::TCP_QUICKACK, 1);
        }
        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        let _ = got_data;
        step
    }

    #[cfg(all(any(target_os = "android", target_os = "linux"), not(target_arch = "arm")))]
    fn pump_splice(&mut self, srv: &WaaRelayServer) -> Step {
        let (pr, pw) = match self.pipe.as_ref() {
            Some((r, w)) => (r.raw(), w.raw()),
            None => return Step::DisableSplice,
        };
        let flags = sys::SPLICE_F_MOVE | sys::SPLICE_F_NONBLOCK;
        while self.p_bytes > 0 {
            let w = unsafe {
                sys::splice(pr, core::ptr::null_mut(), self.to_fd, core::ptr::null_mut(), self.p_bytes, flags)
            };
            if w > 0 {
                self.p_bytes -= w as usize;
                self.add_bytes(srv, w as i64);
            } else if w < 0 {
                let e = sys::errno();
                if e == sys::EAGAIN || e == sys::EWOULDBLOCK {
                    return Step::Blocked;
                }
                if e == sys::EINVAL || e == sys::ENOSYS || e == sys::EOPNOTSUPP {
                    return Step::DisableSplice;
                }
                return Step::Closed;
            } else {
                return Step::Closed;
            }
        }
        if self.eof_in {
            if !self.closed_out {
                unsafe { sys::shutdown(self.to_fd, sys::SHUT_WR) };
                self.closed_out = true;
            }
            return Step::Ok;
        }
        for _ in 0..16 {
            let r = unsafe {
                sys::splice(self.from_fd, core::ptr::null_mut(), pw, core::ptr::null_mut(), RELAY_BUF_SIZE, flags)
            };
            if r > 0 {
                self.p_bytes += r as usize;
                srv.splice_used.store(true, Ordering::Relaxed);
                while self.p_bytes > 0 {
                    let w = unsafe {
                        sys::splice(pr, core::ptr::null_mut(), self.to_fd, core::ptr::null_mut(), self.p_bytes, flags)
                    };
                    if w > 0 {
                        self.p_bytes -= w as usize;
                        self.add_bytes(srv, w as i64);
                    } else if w < 0 {
                        let e = sys::errno();
                        if e == sys::EAGAIN || e == sys::EWOULDBLOCK {
                            return Step::Blocked;
                        }
                        if e == sys::EINVAL || e == sys::ENOSYS || e == sys::EOPNOTSUPP {
                            return Step::DisableSplice;
                        }
                        return Step::Closed;
                    } else {
                        return Step::Closed;
                    }
                }
            } else if r == 0 {
                self.eof_in = true;
                if self.p_bytes == 0 && !self.closed_out {
                    unsafe { sys::shutdown(self.to_fd, sys::SHUT_WR) };
                    self.closed_out = true;
                }
                return Step::Ok;
            } else {
                let e = sys::errno();
                if e == sys::EAGAIN || e == sys::EWOULDBLOCK {
                    return Step::Ok;
                }
                if e == sys::EINVAL || e == sys::ENOSYS || e == sys::EOPNOTSUPP {
                    return Step::DisableSplice;
                }
                return Step::Closed;
            }
        }
        Step::Ok
    }

    #[cfg(not(all(any(target_os = "android", target_os = "linux"), not(target_arch = "arm"))))]
    fn pump_splice(&mut self, _srv: &WaaRelayServer) -> Step {
        Step::DisableSplice
    }

    fn drain_pipe_to_buf(&mut self, srv: &WaaRelayServer) -> bool {
        self.ensure_buf();
        let pr = match self.pipe.as_ref() {
            Some((r, _)) => r.raw(),
            None => return true,
        };
        while self.p_bytes > 0 {
            match self.flush_buf(srv) {
                Step::Ok => {}
                Step::Blocked => return true,
                _ => return false,
            }
            let avail = self.p_bytes.min(self.buf.len());
            let r = unsafe { sys::read(pr, self.buf.as_mut_ptr() as *mut c_void, avail) };
            if r > 0 {
                self.off = 0;
                self.len = r as usize;
                self.p_bytes -= r as usize;
            } else if r < 0 && (sys::errno() == sys::EAGAIN || sys::errno() == sys::EWOULDBLOCK) {
                break;
            } else {
                return false;
            }
        }
        !matches!(self.flush_buf(srv), Step::Closed)
    }
}

impl WaaRelayServer {
    pub fn start(bind_ip: Option<&str>, port: i32, abstract_name: &str) -> Option<Box<Self>> {
        if abstract_name.is_empty() || abstract_name.len() >= 107 || !(1..=65535).contains(&port) {
            return None;
        }
        let (wake_read, wake_write) = make_pipe()?;
        let fd = OwnedFd::new(unsafe { sys::socket(sys::AF_INET, sys::SOCK_STREAM, 0) })?;
        setsockopt_int(fd.raw(), sys::SOL_SOCKET, sys::SO_REUSEADDR, 1);
        tune_tcp(fd.raw());

        let sa = make_sockaddr_in(bind_ip, port as u16)?;
        let bound = unsafe {
            sys::bind(
                fd.raw(),
                &sa as *const sys::sockaddr_in as *const c_void,
                mem::size_of::<sys::sockaddr_in>() as sys::socklen_t,
            )
        };
        if bound != 0 || unsafe { sys::listen(fd.raw(), 4) } != 0 {
            return None;
        }
        set_nonblock(fd.raw());

        let mut name_buf = [0u8; 108];
        let nb = abstract_name.as_bytes();
        name_buf[..nb.len()].copy_from_slice(nb);

        // Transfer fd ownership into listen_fd AtomicI32 (closed by stop()/Drop).
        let raw_fd = fd.raw();
        mem::forget(fd);

        Some(Box::new(Self {
            listen_fd: AtomicI32::new(raw_fd),
            wake_read,
            wake_write,
            abstract_name: name_buf,
            name_len: nb.len(),
            running: AtomicBool::new(true),
            listening: AtomicBool::new(true),
            active: AtomicBool::new(false),
            splice_used: AtomicBool::new(false),
            splice_disabled: AtomicBool::new(false),
            up_bytes: AtomicI64::new(0),
            down_bytes: AtomicI64::new(0),
            sessions: AtomicI64::new(0),
        }))
    }

    pub fn is_listening(&self) -> bool {
        self.listening.load(Ordering::Acquire)
    }

    pub fn stats(&self) -> [i64; 5] {
        [
            self.up_bytes.load(Ordering::Relaxed),
            self.down_bytes.load(Ordering::Relaxed),
            self.sessions.load(Ordering::Relaxed),
            if self.active.load(Ordering::Relaxed) { 1 } else { 0 },
            if self.splice_used.load(Ordering::Relaxed) { 1 } else { 0 },
        ]
    }

    pub fn stop(&self) {
        self.running.store(false, Ordering::Release);
        self.listening.store(false, Ordering::Release);
        let b: u8 = 1;
        unsafe {
            sys::write(self.wake_write.raw(), &b as *const u8 as *const c_void, 1);
        }
        // Shutdown (not close) here so a concurrent accept_and_pump() never polls a reused fd;
        // Drop closes listen_fd once no references remain.
        let lfd = self.listen_fd.load(Ordering::Acquire);
        if lfd >= 0 {
            unsafe { sys::shutdown(lfd, sys::SHUT_RDWR) };
        }
    }

    fn pump_session(&self, tcp_fd: i32, unix_fd: i32) {
        #[cfg(all(any(target_os = "android", target_os = "linux"), not(target_arch = "arm")))]
        let mut try_splice = !self.splice_disabled.load(Ordering::Acquire);
        #[cfg(not(all(any(target_os = "android", target_os = "linux"), not(target_arch = "arm"))))]
        let mut try_splice = false;

        let mut up = DirState::new(tcp_fd, unix_fd, true, try_splice);
        let mut down = DirState::new(unix_fd, tcp_fd, false, try_splice);
        if up.pipe.is_none() || down.pipe.is_none() {
            try_splice = false;
            up.pipe = None;
            down.pipe = None;
        }

        while self.running.load(Ordering::Acquire) {
            let up_p = up.pending(try_splice);
            let down_p = down.pending(try_splice);
            if up.eof_in && down.eof_in && !up_p && !down_p {
                break;
            }

            let mut tcp_ev: i16 = 0;
            let mut unix_ev: i16 = 0;
            if !up.eof_in && !up_p { tcp_ev |= sys::POLLIN; }
            if down_p { tcp_ev |= sys::POLLOUT; }
            if !down.eof_in && !down_p { unix_ev |= sys::POLLIN; }
            if up_p { unix_ev |= sys::POLLOUT; }

            let lfd = self.listen_fd.load(Ordering::Acquire);
            let mut pfds = [
                sys::pollfd { fd: tcp_fd, events: tcp_ev, revents: 0 },
                sys::pollfd { fd: unix_fd, events: unix_ev, revents: 0 },
                sys::pollfd { fd: self.wake_read.raw(), events: sys::POLLIN, revents: 0 },
                sys::pollfd { fd: lfd, events: sys::POLLIN, revents: 0 },
            ];
            let nfds = if lfd >= 0 { 4 } else { 3 };
            let rc = unsafe { sys::poll(pfds.as_mut_ptr(), nfds, 250) };
            if rc < 0 {
                if sys::errno() == sys::EINTR { continue; }
                break;
            }
            if rc == 0 { continue; }
            if (pfds[2].revents & sys::POLLIN) != 0 { break; }
            // Preempt stale half-open session immediately when a new AA phone connects.
            if nfds == 4 && (pfds[3].revents & sys::POLLIN) != 0 { break; }

            let up_ready = (pfds[0].revents & (sys::POLLIN | sys::POLLHUP | sys::POLLERR)) != 0
                || (pfds[1].revents & sys::POLLOUT) != 0;
            let down_ready = (pfds[1].revents & (sys::POLLIN | sys::POLLHUP | sys::POLLERR)) != 0
                || (pfds[0].revents & sys::POLLOUT) != 0;

            if try_splice {
                let mut fallback = false;
                if up_ready {
                    match up.pump_splice(self) {
                        Step::DisableSplice => fallback = true,
                        Step::Closed => break,
                        _ => {}
                    }
                }
                if !fallback && down_ready {
                    match down.pump_splice(self) {
                        Step::DisableSplice => fallback = true,
                        Step::Closed => break,
                        _ => {}
                    }
                }
                if fallback {
                    self.splice_disabled.store(true, Ordering::Release);
                    try_splice = false;
                    if !up.drain_pipe_to_buf(self) || !down.drain_pipe_to_buf(self) {
                        break;
                    }
                    up.pipe = None;
                    down.pipe = None;
                    continue;
                }
            } else {
                if up_ready && matches!(up.pump_buf(self), Step::Closed) { break; }
                if down_ready && matches!(down.pump_buf(self), Step::Closed) { break; }
            }

            if ((pfds[0].revents | pfds[1].revents) & sys::POLLERR) != 0 {
                break;
            }
        }
    }

    pub fn accept_and_pump(&self, mut on_accept: Option<&mut dyn FnMut(&str)>) -> i32 {
        while self.running.load(Ordering::Acquire) {
            let lfd = self.listen_fd.load(Ordering::Acquire);
            if lfd < 0 {
                return 0;
            }
            let mut pfds = [
                sys::pollfd { fd: lfd, events: sys::POLLIN, revents: 0 },
                sys::pollfd { fd: self.wake_read.raw(), events: sys::POLLIN, revents: 0 },
            ];
            let rc = unsafe { sys::poll(pfds.as_mut_ptr(), 2, 500) };
            if rc < 0 {
                if sys::errno() == sys::EINTR { continue; }
                return -1;
            }
            if rc == 0 { continue; }
            if (pfds[1].revents & sys::POLLIN) != 0 || !self.running.load(Ordering::Acquire) {
                return 0;
            }
            if (pfds[0].revents & sys::POLLIN) == 0 {
                continue;
            }

            let mut peer: sys::sockaddr_in = unsafe { mem::zeroed() };
            let mut plen = mem::size_of::<sys::sockaddr_in>() as sys::socklen_t;
            let raw_tcp = unsafe {
                sys::accept(lfd, &mut peer as *mut sys::sockaddr_in as *mut c_void, &mut plen)
            };
            let tcp = match OwnedFd::new(raw_tcp) {
                Some(f) => f,
                None => {
                    let e = sys::errno();
                    if e == sys::EAGAIN || e == sys::EWOULDBLOCK || e == sys::EINTR {
                        continue;
                    }
                    return -1;
                }
            };
            tune_tcp(tcp.raw());
            set_nonblock(tcp.raw());

            if let Some(cb) = on_accept.as_deref_mut() {
                let mut ip_buf = [0u8; 64];
                let p = unsafe {
                    sys::inet_ntop(
                        sys::AF_INET,
                        &peer.sin_addr as *const sys::in_addr as *const c_void,
                        ip_buf.as_mut_ptr(),
                        ip_buf.len() as sys::socklen_t,
                    )
                };
                if !p.is_null() {
                    let n = ip_buf.iter().position(|&b| b == 0).unwrap_or(0);
                    if let Ok(s) = core::str::from_utf8(&ip_buf[..n]) {
                        cb(s);
                    }
                } else {
                    cb("");
                }
            }

            let unix = match connect_local_target(&self.abstract_name[..self.name_len]) {
                Some(u) => u,
                None => return -1,
            };

            self.sessions.fetch_add(1, Ordering::Relaxed);
            self.active.store(true, Ordering::Release);
            self.pump_session(tcp.raw(), unix.raw());
            self.active.store(false, Ordering::Release);
            // tcp and unix close automatically via OwnedFd Drop.
            return 1;
        }
        0
    }
}

impl Drop for WaaRelayServer {
    fn drop(&mut self) {
        self.stop();
        let lfd = self.listen_fd.swap(-1, Ordering::AcqRel);
        if lfd >= 0 {
            unsafe { sys::close(lfd) };
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpStream;
    use std::os::unix::net::UnixListener;
    use std::sync::Arc;
    use std::thread;
    use std::time::{Duration, Instant};

    fn test_server(port: i32, path: &str) -> (Arc<WaaRelayServer>, UnixListener) {
        let _ = std::fs::remove_file(path);
        let ul = UnixListener::bind(path).expect("bind unix");
        let srv = Arc::from(WaaRelayServer::start(Some("127.0.0.1"), port, path).expect("start"));
        (srv, ul)
    }

    #[test]
    fn round_trip_4mb_and_preempt_and_stop() {
        const BYTES: usize = 4 * 1024 * 1024;
        let path = "/tmp/test_waa_relay_rs.sock";
        let port = 19388;
        let (srv, ul) = test_server(port, path);

        // 1. 4 MB bidirectional round-trip.
        let srv_r = Arc::clone(&srv);
        let rt = thread::spawn(move || {
            let mut peer_seen = std::string::String::new();
            let mut cb = |ip: &str| peer_seen = ip.to_string();
            let rc = srv_r.accept_and_pump(Some(&mut cb));
            (rc, peer_seen)
        });
        let ul_fd = ul.try_clone().unwrap();
        let ut = thread::spawn(move || {
            let (mut s, _) = ul_fd.accept().expect("unix accept");
            let mut buf = vec![0u8; 65536];
            let mut total = 0usize;
            while total < BYTES {
                let r = s.read(&mut buf).expect("unix read");
                if r == 0 { break; }
                s.write_all(&buf[..r]).expect("unix write");
                total += r;
            }
            total
        });

        let mut c = TcpStream::connect(("127.0.0.1", port as u16)).expect("tcp connect");
        c.set_nodelay(true).unwrap();
        let mut c_r = c.try_clone().unwrap();
        let tx: Vec<u8> = (0..BYTES).map(|i| ((i.wrapping_mul(131).wrapping_add(17)) & 0xff) as u8).collect();
        let tx_clone = tx.clone();
        let reader = thread::spawn(move || {
            let mut got = Vec::with_capacity(BYTES);
            c_r.read_to_end(&mut got).expect("tcp read");
            got
        });
        let t0 = Instant::now();
        c.write_all(&tx_clone).expect("tcp write");
        c.shutdown(std::net::Shutdown::Write).unwrap();
        let got = reader.join().unwrap();
        let elapsed_ms = t0.elapsed().as_millis();
        drop(c);

        let unix_rx = ut.join().unwrap();
        let (rc, peer) = rt.join().unwrap();
        assert_eq!(rc, 1);
        assert_eq!(peer, "127.0.0.1");
        assert_eq!(unix_rx, BYTES);
        assert_eq!(got, tx);
        let st = srv.stats();
        assert_eq!(st[0], BYTES as i64);
        assert_eq!(st[1], BYTES as i64);
        assert_eq!(st[2], 1);
        assert_eq!(st[3], 0);

        // 2. Stale client 1 preempted by client 2.
        let srv_r = Arc::clone(&srv);
        let rt = thread::spawn(move || srv_r.accept_and_pump(None));
        let c1 = TcpStream::connect(("127.0.0.1", port as u16)).unwrap();
        let (u1, _) = ul.accept().unwrap();
        let tp = Instant::now();
        let mut c2 = TcpStream::connect(("127.0.0.1", port as u16)).unwrap();
        assert_eq!(rt.join().unwrap(), 1);
        let pre_ms = tp.elapsed().as_millis();
        assert!(pre_ms < 200, "preempt took {} ms", pre_ms);
        drop(u1);
        drop(c1);

        let srv_r = Arc::clone(&srv);
        let rt = thread::spawn(move || srv_r.accept_and_pump(None));
        let (mut u2, _) = ul.accept().unwrap();
        let ping = b"rust-reconnect-ok";
        let mut pong = [0u8; 17];
        c2.write_all(ping).unwrap();
        u2.read_exact(&mut pong).unwrap();
        assert_eq!(&pong, ping);
        drop(u2);
        drop(c2);
        assert_eq!(rt.join().unwrap(), 1);
        assert_eq!(srv.stats()[2], 3);

        // 3. Fast stop wakeup (<100 ms).
        let srv_r = Arc::clone(&srv);
        let rt = thread::spawn(move || srv_r.accept_and_pump(None));
        thread::sleep(Duration::from_millis(20));
        let ts = Instant::now();
        srv.stop();
        assert_eq!(rt.join().unwrap(), 0);
        let stop_ms = ts.elapsed().as_millis();
        assert!(stop_ms < 100, "stop took {} ms", stop_ms);
        assert!(!srv.is_listening());

        let _ = std::fs::remove_file(path);
        println!(
            "rust waa_relay tests PASSED (4 MB {}ms, preempt {}ms, stop {}ms)",
            elapsed_ms, pre_ms, stop_ms
        );
    }
}
