use std::env;
use std::io::{self, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::unix::io::{FromRawFd, RawFd};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

const MAX_CSTREAM_FRAME: usize = 512 * 1024;
const MAX_UDP_PKT: usize = 65536;

struct Stats {
    cstream_frames: AtomicU64,
    feed_rx: AtomicU64,
    feed_tx: AtomicU64,
    aa_sessions: AtomicU64,
}

impl Stats {
    fn new() -> Self {
        Self {
            cstream_frames: AtomicU64::new(0),
            feed_rx: AtomicU64::new(0),
            feed_tx: AtomicU64::new(0),
            aa_sessions: AtomicU64::new(0),
        }
    }

    fn health_body(&self) -> String {
        format!(
            "daemon=civic-relayd-rust\ncstream_frames={}\nfeed_rx={}\nfeed_tx={}\naa_sessions={}\n",
            self.cstream_frames.load(Ordering::Relaxed),
            self.feed_rx.load(Ordering::Relaxed),
            self.feed_tx.load(Ordering::Relaxed),
            self.aa_sessions.load(Ordering::Relaxed),
        )
    }
}

struct UnixFd(RawFd);

impl UnixFd {
    fn as_raw(&self) -> RawFd {
        self.0
    }

    fn try_clone(&self) -> io::Result<Self> {
        let fd = unsafe { libc::dup(self.0) };
        if fd < 0 {
            Err(io::Error::last_os_error())
        } else {
            Ok(UnixFd(fd))
        }
    }

    fn read_exact(&self, mut buf: &mut [u8]) -> io::Result<()> {
        while !buf.is_empty() {
            let n = unsafe { libc::read(self.0, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n < 0 {
                let e = io::Error::last_os_error();
                if e.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(e);
            }
            if n == 0 {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "eof"));
            }
            let n = n as usize;
            buf = &mut buf[n..];
        }
        Ok(())
    }

    fn write_all(&self, mut buf: &[u8]) -> io::Result<()> {
        while !buf.is_empty() {
            let n = unsafe {
                libc::send(
                    self.0,
                    buf.as_ptr() as *const libc::c_void,
                    buf.len(),
                    #[cfg(target_os = "linux")]
                    libc::MSG_NOSIGNAL,
                    #[cfg(not(target_os = "linux"))]
                    0,
                )
            };
            if n < 0 {
                let e = io::Error::last_os_error();
                if e.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(e);
            }
            if n == 0 {
                return Err(io::Error::new(io::ErrorKind::WriteZero, "write zero"));
            }
            let n = n as usize;
            buf = &buf[n..];
        }
        Ok(())
    }

    fn read_some(&self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            let n = unsafe { libc::read(self.0, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n < 0 {
                let e = io::Error::last_os_error();
                if e.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(e);
            }
            return Ok(n as usize);
        }
    }

    fn shutdown_both(&self) {
        unsafe {
            libc::shutdown(self.0, libc::SHUT_RDWR);
        }
    }
}

impl Drop for UnixFd {
    fn drop(&mut self) {
        if self.0 >= 0 {
            unsafe {
                libc::close(self.0);
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn bind_local_listener(name: &str) -> io::Result<UnixFd> {
    let bytes = name.as_bytes();
    if bytes.is_empty() || bytes.len() > 106 {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "bad socket name"));
    }
    let fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = UnixFd(fd);
    let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
    addr.sun_path[0] = 0; // Android/Linux abstract namespace
    for (i, b) in bytes.iter().enumerate() {
        addr.sun_path[1 + i] = *b as libc::c_char;
    }
    let addr_len = (std::mem::size_of::<libc::sa_family_t>() + 1 + bytes.len()) as libc::socklen_t;
    let rc = unsafe {
        libc::bind(
            fd.as_raw(),
            &addr as *const libc::sockaddr_un as *const libc::sockaddr,
            addr_len,
        )
    };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    let rc = unsafe { libc::listen(fd.as_raw(), 4) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(fd)
}

#[cfg(not(target_os = "linux"))]
fn bind_local_listener(path: &str) -> io::Result<UnixFd> {
    let _ = std::fs::remove_file(path);
    let cpath = std::ffi::CString::new(path)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul in path"))?;
    let fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = UnixFd(fd);
    let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
    let bytes = cpath.as_bytes_with_nul();
    if bytes.len() > addr.sun_path.len() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "path too long"));
    }
    for (i, b) in bytes.iter().enumerate() {
        addr.sun_path[i] = *b as libc::c_char;
    }
    let rc = unsafe {
        libc::bind(
            fd.as_raw(),
            &addr as *const libc::sockaddr_un as *const libc::sockaddr,
            std::mem::size_of::<libc::sockaddr_un>() as libc::socklen_t,
        )
    };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    let rc = unsafe { libc::listen(fd.as_raw(), 4) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(fd)
}

#[cfg(target_os = "linux")]
fn connect_local_abstract(name: &str) -> io::Result<UnixFd> {
    let bytes = name.as_bytes();
    if bytes.is_empty() || bytes.len() > 106 {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "bad socket name"));
    }
    let fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = UnixFd(fd);
    let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
    addr.sun_path[0] = 0;
    for (i, b) in bytes.iter().enumerate() {
        addr.sun_path[1 + i] = *b as libc::c_char;
    }
    let addr_len = (std::mem::size_of::<libc::sa_family_t>() + 1 + bytes.len()) as libc::socklen_t;
    let rc = unsafe {
        libc::connect(
            fd.as_raw(),
            &addr as *const libc::sockaddr_un as *const libc::sockaddr,
            addr_len,
        )
    };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(fd)
}

#[cfg(not(target_os = "linux"))]
fn connect_local_abstract(path: &str) -> io::Result<UnixFd> {
    let cpath = std::ffi::CString::new(path)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "nul in path"))?;
    let fd = unsafe { libc::socket(libc::AF_UNIX, libc::SOCK_STREAM, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = UnixFd(fd);
    let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
    addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
    let bytes = cpath.as_bytes_with_nul();
    if bytes.len() > addr.sun_path.len() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "path too long"));
    }
    for (i, b) in bytes.iter().enumerate() {
        addr.sun_path[i] = *b as libc::c_char;
    }
    let rc = unsafe {
        libc::connect(
            fd.as_raw(),
            &addr as *const libc::sockaddr_un as *const libc::sockaddr,
            std::mem::size_of::<libc::sockaddr_un>() as libc::socklen_t,
        )
    };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(fd)
}

fn accept_unix(listener: &UnixFd) -> io::Result<UnixFd> {
    loop {
        let fd = unsafe { libc::accept(listener.as_raw(), std::ptr::null_mut(), std::ptr::null_mut()) };
        if fd < 0 {
            let e = io::Error::last_os_error();
            if e.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(e);
        }
        return Ok(UnixFd(fd));
    }
}

fn bind_udp_reusable(port: u16) -> io::Result<UdpSocket> {
    let fd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let one: libc::c_int = 1;
    unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_REUSEADDR,
            &one as *const _ as *const libc::c_void,
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        );
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_BROADCAST,
            &one as *const _ as *const libc::c_void,
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        );
    }
    let mut addr: libc::sockaddr_in = unsafe { std::mem::zeroed() };
    addr.sin_family = libc::AF_INET as libc::sa_family_t;
    addr.sin_port = port.to_be();
    addr.sin_addr.s_addr = 0; // 0.0.0.0
    let rc = unsafe {
        libc::bind(
            fd,
            &addr as *const libc::sockaddr_in as *const libc::sockaddr,
            std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
        )
    };
    if rc < 0 {
        let err = io::Error::last_os_error();
        unsafe { libc::close(fd) };
        return Err(err);
    }
    Ok(unsafe { UdpSocket::from_raw_fd(fd) })
}

fn is_beacon(buf: &[u8]) -> bool {
    if buf.len() < 7 {
        return false;
    }
    let scan = &buf[..buf.len().min(64)];
    scan.windows(7).any(|w| w == b"\"t\":\"b\"")
}

// ClusterStreamRelay replacement: TCP <ip:port> -> @<sock_name> with [u32_be len][frame].
fn run_cstream(bind_addr: String, sock_name: String, stats: Arc<Stats>) {
    let meter_slot: Arc<Mutex<Option<UnixFd>>> = Arc::new(Mutex::new(None));
    let meter_for_local = Arc::clone(&meter_slot);
    let sock_name_log = sock_name.clone();

    thread::spawn(move || loop {
        let listener = match bind_local_listener(&sock_name) {
            Ok(l) => l,
            Err(e) => {
                eprintln!("civic-relayd: cstream local bind @{sock_name} failed: {e}");
                thread::sleep(Duration::from_secs(2));
                continue;
            }
        };
        eprintln!("civic-relayd: cstream local listening on @{sock_name}");
        while let Ok(client) = accept_unix(&listener) {
            let mut slot = meter_for_local.lock().unwrap();
            if let Some(old) = slot.take() {
                old.shutdown_both();
            }
            *slot = Some(client);
            eprintln!("civic-relayd: cstream meter connected");
        }
    });

    let active_gen = Arc::new(AtomicU64::new(0));
    loop {
        let listener = match TcpListener::bind(&bind_addr) {
            Ok(l) => l,
            Err(e) => {
                eprintln!("civic-relayd: cstream tcp bind {bind_addr} failed: {e}");
                thread::sleep(Duration::from_secs(3));
                continue;
            }
        };
        eprintln!("civic-relayd: cstream tcp listening on {bind_addr} -> @{sock_name_log}");
        for incoming in listener.incoming() {
            let mut stream = match incoming {
                Ok(s) => s,
                Err(_) => continue,
            };
            let _ = stream.set_nodelay(true);
            let _ = stream.set_read_timeout(Some(Duration::from_secs(8)));
            let my_gen = active_gen.fetch_add(1, Ordering::AcqRel) + 1;
            let gen_ref = Arc::clone(&active_gen);
            let meter_ref = Arc::clone(&meter_slot);
            let stats_ref = Arc::clone(&stats);
            thread::spawn(move || {
                let mut hdr = [0u8; 4];
                let mut frame = vec![0u8; MAX_CSTREAM_FRAME];
                let mut first = true;
                loop {
                    if gen_ref.load(Ordering::Acquire) != my_gen {
                        break;
                    }
                    if stream.read_exact(&mut hdr).is_err() {
                        break;
                    }
                    let len = u32::from_be_bytes(hdr) as usize;
                    if len == 0 || len > MAX_CSTREAM_FRAME {
                        eprintln!("civic-relayd: cstream bad frame len={len}");
                        break;
                    }
                    if stream.read_exact(&mut frame[..len]).is_err() {
                        break;
                    }
                    if gen_ref.load(Ordering::Acquire) != my_gen {
                        break;
                    }
                    let mut slot = meter_ref.lock().unwrap();
                    if let Some(meter) = slot.as_ref() {
                        if meter.write_all(&hdr).is_err() || meter.write_all(&frame[..len]).is_err() {
                            if let Some(old) = slot.take() {
                                old.shutdown_both();
                            }
                        }
                    }
                    drop(slot);
                    stats_ref.cstream_frames.fetch_add(1, Ordering::Relaxed);
                    if first {
                        eprintln!("civic-relayd: cstream first frame forwarded ({len} B)");
                        first = false;
                    }
                }
            });
        }
    }
}

// Relay.java replacement: @<sock_name> <-> UDP 0.0.0.0:<port> with [u16_be len][datagram].
fn run_feed(udp_port: u16, sock_name: String, stats: Arc<Stats>) {
    loop {
        let listener = match bind_local_listener(&sock_name) {
            Ok(l) => l,
            Err(e) => {
                eprintln!("civic-relayd: feed local bind @{sock_name} failed: {e}");
                thread::sleep(Duration::from_secs(2));
                continue;
            }
        };
        eprintln!("civic-relayd: feed relay listening on @{sock_name} <-> udp:{udp_port}");
        while let Ok(client) = accept_unix(&listener) {
            let udp = match bind_udp_reusable(udp_port) {
                Ok(u) => u,
                Err(e) => {
                    eprintln!("civic-relayd: feed udp bind :{udp_port} failed: {e}");
                    continue;
                }
            };
            serve_feed_client(client, udp, udp_port, &stats);
        }
    }
}

fn serve_feed_client(client: UnixFd, udp: UdpSocket, udp_port: u16, stats: &Arc<Stats>) {
    let client_down = match client.try_clone() {
        Ok(c) => c,
        Err(_) => return,
    };
    let udp_down = match udp.try_clone() {
        Ok(u) => u,
        Err(_) => return,
    };
    let _ = udp_down.set_read_timeout(Some(Duration::from_millis(250)));
    let comma: Arc<Mutex<Option<SocketAddr>>> = Arc::new(Mutex::new(None));
    let comma_down = Arc::clone(&comma);
    let stats_down = Arc::clone(stats);
    let stop = Arc::new(AtomicBool::new(false));
    let stop_down = Arc::clone(&stop);

    let down = thread::spawn(move || {
        let mut buf = vec![0u8; MAX_UDP_PKT];
        while !stop_down.load(Ordering::Acquire) {
            let (n, src) = match udp_down.recv_from(&mut buf) {
                Ok(r) => r,
                Err(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock
                            | io::ErrorKind::TimedOut
                            | io::ErrorKind::Interrupted
                    ) =>
                {
                    continue;
                }
                Err(_) => break,
            };
            if n == 0 || n > u16::MAX as usize {
                continue;
            }
            if is_beacon(&buf[..n]) || comma_down.lock().unwrap().is_none() {
                *comma_down.lock().unwrap() = Some(SocketAddr::new(src.ip(), udp_port));
            }
            let len_be = (n as u16).to_be_bytes();
            if client_down.write_all(&len_be).is_err() || client_down.write_all(&buf[..n]).is_err() {
                break;
            }
            stats_down.feed_rx.fetch_add(1, Ordering::Relaxed);
        }
        client_down.shutdown_both();
    });

    let mut hdr = [0u8; 2];
    let mut buf = vec![0u8; MAX_UDP_PKT];
    loop {
        if client.read_exact(&mut hdr).is_err() {
            break;
        }
        let n = u16::from_be_bytes(hdr) as usize;
        if n == 0 {
            continue;
        }
        if client.read_exact(&mut buf[..n]).is_err() {
            break;
        }
        let to = *comma.lock().unwrap();
        if let Some(addr) = to {
            if udp.send_to(&buf[..n], addr).is_ok() {
                stats.feed_tx.fetch_add(1, Ordering::Relaxed);
            }
        }
    }
    stop.store(true, Ordering::Release);
    client.shutdown_both();
    drop(udp);
    let _ = down.join();
}

// Optional AA TCP <-> @waa_gal relay. Preempts stale half-open TCP sessions on reconnect.
fn run_aa(bind_addr: String, sock_name: String, stats: Arc<Stats>) {
    let active: Arc<Mutex<Option<(TcpStream, UnixFd)>>> = Arc::new(Mutex::new(None));
    loop {
        let listener = match TcpListener::bind(&bind_addr) {
            Ok(l) => l,
            Err(e) => {
                eprintln!("civic-relayd: aa tcp bind {bind_addr} failed: {e}");
                thread::sleep(Duration::from_secs(3));
                continue;
            }
        };
        eprintln!("civic-relayd: aa tcp listening on {bind_addr} -> @{sock_name}");
        for incoming in listener.incoming() {
            let tcp = match incoming {
                Ok(s) => s,
                Err(_) => continue,
            };
            let _ = tcp.set_nodelay(true);
            // Preempt any stale half-open session immediately before connecting @waa_gal.
            if let Some((old_tcp, old_unix)) = active.lock().unwrap().take() {
                let _ = old_tcp.shutdown(Shutdown::Both);
                old_unix.shutdown_both();
            }
            let unix = match connect_local_abstract(&sock_name) {
                Ok(u) => u,
                Err(e) => {
                    eprintln!("civic-relayd: aa connect @{sock_name} failed: {e}");
                    continue;
                }
            };
            let (tcp_guard, unix_guard) = match (tcp.try_clone(), unix.try_clone()) {
                (Ok(t), Ok(u)) => (t, u),
                _ => continue,
            };
            *active.lock().unwrap() = Some((tcp_guard, unix_guard));
            stats.aa_sessions.fetch_add(1, Ordering::Relaxed);
            let mut tcp_rx = match tcp.try_clone() {
                Ok(t) => t,
                Err(_) => continue,
            };
            let mut tcp_tx = tcp;
            let unix_tx = match unix.try_clone() {
                Ok(u) => u,
                Err(_) => continue,
            };
            let unix_rx = unix;
            thread::spawn(move || {
                let t1 = thread::spawn(move || {
                    let mut buf = vec![0u8; 64 * 1024];
                    loop {
                        let n = match tcp_rx.read(&mut buf) {
                            Ok(0) | Err(_) => break,
                            Ok(n) => n,
                        };
                        if unix_tx.write_all(&buf[..n]).is_err() {
                            break;
                        }
                    }
                    unix_tx.shutdown_both();
                });
                let mut buf = vec![0u8; 64 * 1024];
                loop {
                    let n = match unix_rx.read_some(&mut buf) {
                        Ok(0) | Err(_) => break,
                        Ok(n) => n,
                    };
                    if tcp_tx.write_all(&buf[..n]).is_err() {
                        break;
                    }
                }
                let _ = tcp_tx.shutdown(Shutdown::Both);
                let _ = t1.join();
            });
        }
    }
}

fn run_health(bind_addr: String, stats: Arc<Stats>) {
    loop {
        let listener = match TcpListener::bind(&bind_addr) {
            Ok(l) => l,
            Err(e) => {
                eprintln!("civic-relayd: health bind {bind_addr} failed: {e}");
                thread::sleep(Duration::from_secs(2));
                continue;
            }
        };
        eprintln!("civic-relayd: health listening on http://{bind_addr}/health");
        for incoming in listener.incoming() {
            let mut stream = match incoming {
                Ok(s) => s,
                Err(_) => continue,
            };
            let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
            let mut req = [0u8; 512];
            let n = stream.read(&mut req).unwrap_or(0);
            if n == 0 {
                continue;
            }
            let body = stats.health_body();
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            let _ = stream.write_all(resp.as_bytes());
        }
    }
}

struct Config {
    cstream: Option<String>,
    cstream_sock: String,
    feed: Option<u16>,
    feed_sock: String,
    aa: Option<String>,
    aa_sock: String,
    health: Option<String>,
}

fn parse_args() -> Result<Config, String> {
    let mut cfg = Config {
        cstream: None,
        cstream_sock: "aaroad.cstream".to_string(),
        feed: None,
        feed_sock: "aaroad.feed".to_string(),
        aa: None,
        aa_sock: "waa_gal".to_string(),
        health: None,
    };
    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--cstream" => cfg.cstream = Some(args.next().ok_or("--cstream needs <ip:port>")?),
            "--cstream-sock" => cfg.cstream_sock = args.next().ok_or("--cstream-sock needs <name>")?,
            "--feed" => {
                let s = args.next().ok_or("--feed needs <udp_port>")?;
                cfg.feed = Some(s.parse::<u16>().map_err(|_| format!("bad udp port: {s}"))?);
            }
            "--feed-sock" => cfg.feed_sock = args.next().ok_or("--feed-sock needs <name>")?,
            "--aa" => cfg.aa = Some(args.next().ok_or("--aa needs <ip:port>")?),
            "--aa-sock" => cfg.aa_sock = args.next().ok_or("--aa-sock needs <name>")?,
            "--health" => cfg.health = Some(args.next().ok_or("--health needs <ip:port>")?),
            "--help" | "-h" => {
                return Err("usage: civic-relayd [--cstream ip:port] [--cstream-sock name] [--feed port] [--feed-sock name] [--aa ip:port] [--aa-sock name] [--health ip:port]".to_string());
            }
            other => return Err(format!("unknown arg: {other}")),
        }
    }
    if cfg.cstream.is_none() && cfg.feed.is_none() && cfg.aa.is_none() && cfg.health.is_none() {
        // Sensible defaults for Civic HU deployment.
        cfg.cstream = Some("192.168.77.1:5290".to_string());
        cfg.feed = Some(47312);
    }
    Ok(cfg)
}

fn ignore_sigpipe() {
    unsafe {
        libc::signal(libc::SIGPIPE, libc::SIG_IGN);
    }
}

fn main() {
    ignore_sigpipe();
    let cfg = match parse_args() {
        Ok(c) => c,
        Err(msg) => {
            eprintln!("{msg}");
            std::process::exit(2);
        }
    };
    let stats = Arc::new(Stats::new());
    let mut handles = Vec::new();
    if let Some(addr) = cfg.cstream {
        let s = Arc::clone(&stats);
        let sock = cfg.cstream_sock;
        handles.push(thread::spawn(move || run_cstream(addr, sock, s)));
    }
    if let Some(port) = cfg.feed {
        let s = Arc::clone(&stats);
        let sock = cfg.feed_sock;
        handles.push(thread::spawn(move || run_feed(port, sock, s)));
    }
    if let Some(addr) = cfg.aa {
        let s = Arc::clone(&stats);
        let sock = cfg.aa_sock;
        handles.push(thread::spawn(move || run_aa(addr, sock, s)));
    }
    if let Some(addr) = cfg.health {
        let s = Arc::clone(&stats);
        handles.push(thread::spawn(move || run_health(addr, s)));
    }
    for h in handles {
        let _ = h.join();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, SocketAddrV4, TcpStream};

    fn free_tcp_port() -> u16 {
        let l = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)).unwrap();
        l.local_addr().unwrap().port()
    }

    fn free_udp_port() -> u16 {
        let u = UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)).unwrap();
        u.local_addr().unwrap().port()
    }

    #[test]
    fn cstream_tcp_to_unix_u32be() {
        let tcp_port = free_tcp_port();
        let sock_name = format!(
            "{}/civic_cstream_{}.sock",
            std::env::temp_dir().display(),
            std::process::id()
        );
        let stats = Arc::new(Stats::new());
        let st = Arc::clone(&stats);
        let sn = sock_name.clone();
        let bind_addr = format!("127.0.0.1:{tcp_port}");
        let ba = bind_addr.clone();
        thread::spawn(move || run_cstream(ba, sn, st));
        thread::sleep(Duration::from_millis(120));

        let meter = connect_local_abstract(&sock_name).unwrap();
        thread::sleep(Duration::from_millis(50));

        let mut phone = TcpStream::connect(&bind_addr).unwrap();
        let payload = b"\x00\x00\x00\x01\x67hello-cstream-frame";
        let hdr = (payload.len() as u32).to_be_bytes();
        phone.write_all(&hdr).unwrap();
        phone.write_all(payload).unwrap();

        let mut rx_hdr = [0u8; 4];
        meter.read_exact(&mut rx_hdr).unwrap();
        let rx_len = u32::from_be_bytes(rx_hdr) as usize;
        assert_eq!(rx_len, payload.len());
        let mut rx_buf = vec![0u8; rx_len];
        meter.read_exact(&mut rx_buf).unwrap();
        assert_eq!(&rx_buf, payload);

        thread::sleep(Duration::from_millis(50));
        assert_eq!(stats.cstream_frames.load(Ordering::Relaxed), 1);
        let _ = std::fs::remove_file(&sock_name);
    }

    #[test]
    fn feed_udp_unix_bidirectional_u16be() {
        let udp_port = free_udp_port();
        let sock_name = format!(
            "{}/civic_feed_{}.sock",
            std::env::temp_dir().display(),
            std::process::id()
        );
        let stats = Arc::new(Stats::new());
        let st = Arc::clone(&stats);
        let sn = sock_name.clone();
        thread::spawn(move || run_feed(udp_port, sn, st));
        thread::sleep(Duration::from_millis(120));

        let meter = connect_local_abstract(&sock_name).unwrap();
        thread::sleep(Duration::from_millis(80));

        let comma_sender = UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)).unwrap();
        comma_sender.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let beacon = br#"{"t":"b","v":1}"#;
        comma_sender
            .send_to(beacon, SocketAddrV4::new(Ipv4Addr::LOCALHOST, udp_port))
            .unwrap();

        let mut rx_hdr = [0u8; 2];
        meter.read_exact(&mut rx_hdr).unwrap();
        let rx_len = u16::from_be_bytes(rx_hdr) as usize;
        assert_eq!(rx_len, beacon.len());
        let mut rx_buf = vec![0u8; rx_len];
        meter.read_exact(&mut rx_buf).unwrap();
        assert_eq!(&rx_buf, beacon);

        // Send upstream reply from meter -> daemon -> UDP:udp_port (loopback target)
        let reply = b"{\"t\":\"ack\"}";
        let tx_hdr = (reply.len() as u16).to_be_bytes();
        meter.write_all(&tx_hdr).unwrap();
        meter.write_all(reply).unwrap();

        // Wait for daemon to receive its own loopback packet back into meter!
        meter.read_exact(&mut rx_hdr).unwrap();
        let rx_len2 = u16::from_be_bytes(rx_hdr) as usize;
        let mut rx_buf2 = vec![0u8; rx_len2];
        meter.read_exact(&mut rx_buf2).unwrap();
        assert_eq!(&rx_buf2, reply);

        thread::sleep(Duration::from_millis(30));
        assert!(stats.feed_rx.load(Ordering::Relaxed) >= 2);
        assert_eq!(stats.feed_tx.load(Ordering::Relaxed), 1);
        let _ = std::fs::remove_file(&sock_name);
    }

    #[test]
    fn health_endpoint_reports_rust_daemon() {
        let port = free_tcp_port();
        let stats = Arc::new(Stats::new());
        stats.cstream_frames.store(7, Ordering::Relaxed);
        let addr = format!("127.0.0.1:{port}");
        let ba = addr.clone();
        thread::spawn(move || run_health(ba, stats));
        thread::sleep(Duration::from_millis(80));

        let mut s = TcpStream::connect(&addr).unwrap();
        s.write_all(b"GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n").unwrap();
        let mut resp = String::new();
        s.read_to_string(&mut resp).unwrap();
        assert!(resp.contains("200 OK"));
        assert!(resp.contains("daemon=civic-relayd-rust"));
        assert!(resp.contains("cstream_frames=7"));
    }

    #[test]
    fn feed_disconnect_when_udp_quiet_allows_reconnect() {
        let udp_port = free_udp_port();
        let sock_name = format!(
            "{}/civic_feed_quiet_{}.sock",
            std::env::temp_dir().display(),
            std::process::id()
        );
        let stats = Arc::new(Stats::new());
        let st = Arc::clone(&stats);
        let sn = sock_name.clone();
        thread::spawn(move || run_feed(udp_port, sn, st));
        thread::sleep(Duration::from_millis(100));

        // First client connects and disconnects immediately with zero UDP traffic.
        let m1 = connect_local_abstract(&sock_name).unwrap();
        thread::sleep(Duration::from_millis(40));
        drop(m1);

        // Second client must be accepted and receive UDP within <1s (not wedged on down.join()).
        let m2 = connect_local_abstract(&sock_name).unwrap();
        thread::sleep(Duration::from_millis(350));
        let sender = UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)).unwrap();
        let beacon = br#"{"t":"b","v":1}"#;
        sender
            .send_to(beacon, SocketAddrV4::new(Ipv4Addr::LOCALHOST, udp_port))
            .unwrap();
        let mut hdr = [0u8; 2];
        m2.read_exact(&mut hdr).unwrap();
        let rx_len = u16::from_be_bytes(hdr) as usize;
        assert_eq!(rx_len, beacon.len());
        let mut rx_buf = vec![0u8; rx_len];
        m2.read_exact(&mut rx_buf).unwrap();
        assert_eq!(&rx_buf, beacon);
        let _ = std::fs::remove_file(&sock_name);
    }

    #[test]
    fn aa_preempts_stale_half_open_session() {
        let tcp_port = free_tcp_port();
        let sock_name = format!(
            "{}/civic_aa_preempt_{}.sock",
            std::env::temp_dir().display(),
            std::process::id()
        );
        let ul = bind_local_listener(&sock_name).unwrap();
        let stats = Arc::new(Stats::new());
        let st = Arc::clone(&stats);
        let sn = sock_name.clone();
        let bind_addr = format!("127.0.0.1:{tcp_port}");
        let ba = bind_addr.clone();
        thread::spawn(move || run_aa(ba, sn, st));
        thread::sleep(Duration::from_millis(100));

        // Client 1 connects and goes silent (half-open).
        let _c1 = TcpStream::connect(&bind_addr).unwrap();
        let _u1 = accept_unix(&ul).unwrap();

        // Client 2 reconnects and must immediately preempt Client 1 and transfer data.
        let mut c2 = TcpStream::connect(&bind_addr).unwrap();
        let u2 = accept_unix(&ul).unwrap();
        let ping = b"aa-preempt-ok";
        c2.write_all(ping).unwrap();
        let mut got = [0u8; 13];
        u2.read_exact(&mut got).unwrap();
        assert_eq!(&got, ping);
        assert_eq!(stats.aa_sessions.load(Ordering::Relaxed), 2);
        let _ = std::fs::remove_file(&sock_name);
    }
}
