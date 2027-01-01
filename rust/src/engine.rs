//! Android owns VPN policy and setup. A single worker owns the TUN descriptor,
//! protected UDP sockets and all protocol state. No JVM calls on the packet path.
use crate::config::Config;
use awgtun::noise::{Tunn, TunnResult};
use awgtun::x25519::{PublicKey, StaticSecret};
use ipnet::IpNet;
use socket2::{Domain, Protocol, Socket, Type};
use std::fs::File;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, ToSocketAddrs, UdpSocket};
use std::os::fd::{AsRawFd, OwnedFd};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const TICK: Duration = Duration::from_millis(100);
const BATCH: usize = 32;

#[derive(Default)]
struct Counters {
    stop: AtomicBool,
    session: AtomicBool,
    rx: AtomicU64,
    tx: AtomicU64,
}

pub struct Running {
    counters: Arc<Counters>,
    worker: Option<JoinHandle<io::Result<()>>>,
}

impl Running {
    pub fn stats(&self) -> (u64, u64, bool, bool) {
        let alive = self.worker.as_ref().is_some_and(|w| !w.is_finished());
        (
            self.counters.rx.load(Relaxed),
            self.counters.tx.load(Relaxed),
            alive,
            alive && self.counters.session.load(Relaxed),
        )
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        self.counters.stop.store(true, Relaxed);
        if let Some(worker) = self.worker.take() {
            // Only the worker closes descriptors. No close-vs-poll or fd reuse race.
            let _ = worker.join();
        }
    }
}

struct Link {
    endpoint: SocketAddr,
    socket: usize,
    tunnel: Tunn,
    last_tx: usize,
}

impl Link {
    fn send(&mut self, socket: &UdpSocket, data: &[u8]) {
        // AWG I-packets and junk precede the initiation, including timer retries.
        // A nonblocking UDP drop must not tear down every peer on network loss.
        while let Some(prelude) = self.tunnel.poll_outgoing_packet() {
            let _ = socket.send_to(&prelude, self.endpoint);
        }
        let _ = socket.send_to(data, self.endpoint);
    }
}

pub struct Prepared {
    sockets: Vec<UdpSocket>,
    links: Vec<Link>,
    routes: Vec<(IpNet, usize)>,
}

// The same longest-prefix decision governs outbound destinations and the
// permitted sources of authenticated inbound traffic, including overlapping nets.
fn owner(routes: &[(IpNet, usize)], address: IpAddr) -> Option<usize> {
    routes.iter().find(|(net, _)| net.contains(&address)).map(|r| r.1)
}

fn bind(port: u16, v6: bool, protect: &mut impl FnMut(i32) -> bool) -> io::Result<UdpSocket> {
    let local = if v6 {
        SocketAddr::from((Ipv6Addr::UNSPECIFIED, port))
    } else {
        SocketAddr::from((Ipv4Addr::UNSPECIFIED, port))
    };
    let socket = Socket::new(Domain::for_address(local), Type::DGRAM, Some(Protocol::UDP))?;
    if v6 {
        socket.set_only_v6(true)?;
    }
    if !protect(socket.as_raw_fd()) {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "VpnService.protect failed"));
    }
    socket.bind(&local.into())?;
    socket.set_nonblocking(true)?;
    Ok(socket.into())
}

/// Complete all DNS lookups and socket protection before VpnService.establish.
pub fn prepare(config: Config, mut protect: impl FnMut(i32) -> bool) -> Result<Prepared, String> {
    let mut sockets = Vec::new();
    let mut by_family = [None, None];
    let mut links = Vec::new();
    let mut routes = Vec::new();
    if config.peers.is_empty() || config.peers.len() > 0x00ff_ffff {
        return Err("Invalid peer count".into());
    }
    for (i, peer) in config.peers.into_iter().enumerate() {
        let endpoint = peer.endpoint.to_socket_addrs()
            .map_err(|e| format!("Peer {} DNS: {e}", i + 1))?
            .next().ok_or_else(|| format!("Peer {} has no address", i + 1))?;
        let family = &mut by_family[usize::from(endpoint.is_ipv6())];
        let socket = match *family {
            Some(index) => index,
            None => {
                let udp = bind(config.listen_port, endpoint.is_ipv6(), &mut protect)
                    .map_err(|e| format!("VPN UDP: {e}"))?;
                let index = sockets.len();
                sockets.push(udp);
                *family = Some(index);
                index
            }
        };
        let mut awg = config.awg.clone();
        if let Some(range) = peer.keepalive_range {
            awg.timing_ranges.persistent_keepalive = range;
        }
        let tunnel = Tunn::new_with_amnezia3(
            StaticSecret::from(config.private_key),
            PublicKey::from(peer.public_key),
            peer.preshared_key,
            peer.keepalive,
            (i + 1) as u32,
            None,
            awg,
        ).map_err(|e| format!("Peer {}: {e:?}", i + 1))?;
        links.push(Link { endpoint, socket, tunnel, last_tx: 0 });
        routes.extend(peer.allowed.into_iter().map(|net| (net, i)));
    }
    routes.sort_by_key(|r| std::cmp::Reverse(r.0.prefix_len()));
    Ok(Prepared { sockets, links, routes })
}

impl Prepared {
    pub fn start(self, tun: OwnedFd) -> Result<Running, String> {
        let fd = tun.as_raw_fd();
        // SAFETY: tun owns a live fd; preserve existing file status flags.
        let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
        if flags < 0 || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
            return Err(format!("TUN: {}", io::Error::last_os_error()));
        }
        let counters = Arc::new(Counters::default());
        let state = Arc::clone(&counters);
        let worker = thread::Builder::new().name("awg-pump".into())
            .spawn(move || self.run(File::from(tun), &state))
            .map_err(|e| format!("VPN worker: {e}"))?;
        Ok(Running { counters, worker: Some(worker) })
    }

    fn run(mut self, mut tun: File, state: &Counters) -> io::Result<()> {
        let mut input = vec![0; 65536];
        let mut output = vec![0; 65536];
        let mut fds: Vec<_> = std::iter::once(tun.as_raw_fd())
            .chain(self.sockets.iter().map(AsRawFd::as_raw_fd))
            .map(|fd| libc::pollfd { fd, events: libc::POLLIN, revents: 0 })
            .collect();
        for link in &mut self.links {
            if state.stop.load(Relaxed) {
                return Ok(());
            }
            if let TunnResult::WriteToNetwork(packet) =
                link.tunnel.format_handshake_initiation(&mut output, false)
            {
                link.send(&self.sockets[link.socket], packet);
            }
        }
        let mut next_tick = Instant::now() + TICK;
        while !state.stop.load(Relaxed) {
            if Instant::now() >= next_tick {
                let mut session = false;
                for link in &mut self.links {
                    if let TunnResult::WriteToNetwork(packet) = link.tunnel.update_timers(&mut output) {
                        link.send(&self.sockets[link.socket], packet);
                    }
                    let (age, tx, ..) = link.tunnel.stats();
                    session |= age.is_some();
                    state.tx.fetch_add(tx.wrapping_sub(link.last_tx) as u64, Relaxed);
                    link.last_tx = tx;
                }
                state.session.store(session, Relaxed);
                next_tick = Instant::now() + TICK;
            }
            let wait = next_tick.saturating_duration_since(Instant::now()).as_millis() as i32 + 1;
            // SAFETY: all descriptors are owned by this worker; the slice is
            // exclusively borrowed and not resized during the poll call.
            let ready = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as libc::nfds_t, wait) };
            if ready < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            if state.stop.load(Relaxed) {
                break;
            }
            for (slot, fd) in fds.iter().enumerate() {
                if fd.revents & (libc::POLLNVAL | libc::POLLHUP) != 0
                    || (slot == 0 && fd.revents & libc::POLLERR != 0)
                {
                    return Err(io::Error::other("VPN descriptor closed"));
                }
                if fd.revents & (libc::POLLIN | libc::POLLERR) == 0 {
                    continue;
                }
                // Bound bursts so neither direction can starve timers or shutdown.
                for _ in 0..BATCH {
                    if slot == 0 {
                        let size = match tun.read(&mut input) {
                            Ok(0) => return Ok(()),
                            Ok(n) => n,
                            Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                            Err(e) => return Err(e),
                        };
                        let packet = &input[..size];
                        if let Some(i) = Tunn::dst_address(packet).and_then(|ip| owner(&self.routes, ip)) {
                            let link = &mut self.links[i];
                            if let TunnResult::WriteToNetwork(data) = link.tunnel.encapsulate(packet, &mut output) {
                                link.send(&self.sockets[link.socket], data);
                            }
                        }
                    } else {
                        let socket = &self.sockets[slot - 1];
                        match socket.recv_from(&mut input) {
                            Ok((0, _)) => continue, // an empty datagram is a library drain sentinel
                            Ok((n, remote)) => self.receive(remote, &input[..n], &mut output, &mut tun, state)?,
                            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                            Err(_) => break, // nonblocking or transient UDP error
                        }
                    }
                }
            }
        }
        Ok(())
    }

    fn receive(&mut self, remote: SocketAddr, data: &[u8], output: &mut [u8],
               tun: &mut File, state: &Counters) -> io::Result<()> {
        // Client mode pins each peer to its resolved endpoint. The library
        // authenticates the messages, including peers that share an endpoint.
        for (i, link) in self.links.iter_mut().enumerate() {
            if link.endpoint != remote {
                continue;
            }
            let (packet, source) = match link.tunnel.decapsulate(Some(remote.ip()), data, output) {
                TunnResult::Err(_) => continue,
                TunnResult::Done => break,
                TunnResult::WriteToNetwork(packet) => {
                    let socket = &self.sockets[link.socket];
                    link.send(socket, packet);
                    // Flush plaintext queued while the handshake was in flight.
                    while let TunnResult::WriteToNetwork(next) = link.tunnel.decapsulate(None, &[], output) {
                        link.send(socket, next);
                    }
                    break;
                }
                TunnResult::WriteToTunnelV4(packet, src) => (packet, IpAddr::V4(src)),
                TunnResult::WriteToTunnelV6(packet, src) => (packet, IpAddr::V6(src)),
            };
            if owner(&self.routes, source) == Some(i) && Tunn::dst_address(packet).is_some() {
                // One write is one IP packet. Never retry a partial tail as a new packet.
                match tun.write(packet) {
                    Ok(n) if n == packet.len() => { state.rx.fetch_add(n as u64, Relaxed); }
                    Ok(_) => return Err(io::Error::other("Short TUN write")),
                    Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted) => {}
                    Err(e) => return Err(e),
                }
            }
            break;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Peer;
    use awgtun::amnezia::{Amnezia3Config, JunkConfig, PaddingConfig};
    use std::os::unix::net::UnixDatagram;

    const WAIT: Duration = Duration::from_secs(4);

    fn client(remote: SocketAddr) -> Config {
        let mut awg = Amnezia3Config::default();
        awg.paddings = PaddingConfig::new(13, 18, 15, 17).unwrap();
        awg.junk = JunkConfig::new(1, 25, 26).unwrap();
        Config {
            private_key: [17; 32],
            awg,
            peers: vec![Peer {
                public_key: PublicKey::from(&StaticSecret::from([42; 32])).to_bytes(),
                endpoint: remote.to_string(),
                allowed: vec!["10.0.0.0/24".parse().unwrap(), "fd12::/64".parse().unwrap()],
                ..Peer::default()
            }],
            ..Config::default()
        }
    }

    #[test]
    fn protection_is_mandatory_and_longest_prefix_wins() {
        let mut cfg = client("127.0.0.1:12345".parse().unwrap());
        cfg.peers.push(Peer {
            endpoint: "127.0.0.1:12346".into(),
            public_key: PublicKey::from(&StaticSecret::from([91; 32])).to_bytes(),
            allowed: vec!["0.0.0.0/0".parse().unwrap(), "fd12::4/128".parse().unwrap()],
            ..Peer::default()
        });
        let mut calls = 0;
        let prepared = prepare(cfg, |_| { calls += 1; true }).unwrap();
        assert_eq!(calls, 1);
        let lookup = |s: &str| owner(&prepared.routes, s.parse().unwrap());
        assert_eq!(lookup("10.0.0.4"), Some(0));
        assert_eq!(lookup("192.0.2.1"), Some(1));
        assert_eq!(lookup("fd12::4"), Some(1));
        assert_eq!(lookup("fd12::1"), Some(0));
        assert_eq!(lookup("fd13::4"), None);
        assert!(prepare(client("127.0.0.1:12345".parse().unwrap()), |_| false).is_err());
    }

    #[test]
    fn loopback_awg_handshake_packets_source_filter_and_shutdown() {
        // Real protected-socket boundary (loopback), simulated packet-oriented TUN.
        let udp = UdpSocket::bind("127.0.0.1:0").unwrap();
        udp.set_read_timeout(Some(WAIT)).unwrap();
        let cfg = client(udp.local_addr().unwrap());
        let mut responder = Tunn::new_with_amnezia3(
            StaticSecret::from([42; 32]),
            PublicKey::from(&StaticSecret::from(cfg.private_key)),
            None, None, 19, None, cfg.awg.clone(),
        ).unwrap();
        let (tun, device) = UnixDatagram::pair().unwrap();
        device.set_read_timeout(Some(WAIT)).unwrap();
        let prepared = prepare(cfg, |_| true).unwrap();
        let running = prepared.start(tun.into()).unwrap();
        let mut buf = [0; 2048];
        let mut out = [0; 2048];
        let (junk_len, _) = udp.recv_from(&mut buf).unwrap();
        assert!((25..=26).contains(&junk_len));
        let (n, remote) = udp.recv_from(&mut buf).unwrap();
        let send = |r: TunnResult<'_>| match r {
            TunnResult::WriteToNetwork(packet) => { udp.send_to(packet, remote).unwrap(); }
            _ => panic!("expected a datagram"),
        };
        send(responder.decapsulate(Some(remote.ip()), &buf[..n], &mut out));
        let n = udp.recv_from(&mut buf).unwrap().0;
        assert!(matches!(
            responder.decapsulate(Some(remote.ip()), &buf[..n], &mut out), TunnResult::Done
        ));

        let mut v4 = [0_u8; 20];
        v4[0] = 0x45;
        v4[3] = 20;
        v4[12..].copy_from_slice(&[10, 0, 0, 1, 10, 0, 0, 2]);
        device.send(&v4).unwrap();
        let n = udp.recv_from(&mut buf).unwrap().0;
        match responder.decapsulate(Some(remote.ip()), &buf[..n], &mut out) {
            TunnResult::WriteToTunnelV4(data, _) => assert_eq!(&*data, &v4),
            _ => panic!("expected the client's IP packet"),
        }

        v4[12] = 192; // authenticated peer, unauthorized inner source
        send(responder.encapsulate(&v4, &mut out));
        let mut v6 = [0_u8; 40];
        v6[0] = 0x60;
        v6[8..10].copy_from_slice(&[0xfd, 0x12]);
        v6[23] = 2;
        v6[24..26].copy_from_slice(&[0xfd, 0x12]);
        v6[39] = 1;
        send(responder.encapsulate(&v6, &mut out));
        let n = device.recv(&mut buf).unwrap();
        assert_eq!(&buf[..n], &v6);

        let deadline = Instant::now() + WAIT;
        while running.stats() != (40, 20, true, true) && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(20));
        }
        assert_eq!(running.stats(), (40, 20, true, true));
        drop(running);
        // Drop joins the pump; the same local UDP port is immediately reusable.
        UdpSocket::bind(remote).unwrap();
    }
}
