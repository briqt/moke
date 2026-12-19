// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Direct TCP or a single use of a loopback SOCKS lease. Only direct TCP resolves names here.

use std::net::{IpAddr, Ipv6Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use crate::hooks::{AsyncHooks, GatewayLease, Hook};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpSocket, TcpStream, lookup_host};
use tokio::time::timeout;

use crate::{DialTicket, Hop, IoKind, SshError};

pub(crate) const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
// Let the network provider's 30-second dial return its classified error first.
const SOCKS_TIMEOUT: Duration = Duration::from_secs(35);

/// The first socket of any connection: the route is checked, a gateway lease
/// is taken if the route selects one, then the socket is dialed. `keepalive`
/// applies to direct TCP only.
pub async fn first_hop(
    hooks: &dyn AsyncHooks,
    hop: Hop,
    host: &str,
    port: u16,
    keepalive: bool,
) -> Result<TcpStream, SshError> {
    let (stream, _) = first_hop_peer(hooks, hop, host, port, keepalive).await?;
    Ok(stream)
}

/// The first socket, and its peer when that is the host itself: dialed
/// directly, not through a gateway.
pub(crate) async fn first_hop_peer(
    hooks: &dyn AsyncHooks,
    hop: Hop,
    host: &str,
    port: u16,
    keepalive: bool,
) -> Result<(TcpStream, Option<SocketAddr>), SshError> {
    hooks.before_dial(hop).await?;
    let lease = hooks.open_dial(hop).await?;
    let direct = lease.is_none();
    let stream = dial(host, port, lease, keepalive, |t| hooks.dial_error(t)).await?;
    stream.set_nodelay(true)?;
    let peer = if direct {
        stream.peer_addr().ok()
    } else {
        None
    };
    Ok((stream, peer))
}

/// The caller selects a route. Only an explicit direct route resolves locally.
async fn dial(
    host: &str,
    port: u16,
    lease: Option<GatewayLease>,
    keepalive: bool,
    diagnose: impl FnOnce(Arc<DialTicket>) -> Hook<Option<String>>,
) -> Result<TcpStream, SshError> {
    let Some(lease) = lease else {
        return timeout(CONNECT_TIMEOUT, direct(host, port, keepalive)).await?;
    };
    let ticket = lease.ticket();
    match through_gateway(host, port, &ticket).await {
        Ok(stream) => {
            lease.complete(true).await?;
            Ok(stream)
        }
        Err(error) => {
            let code = diagnose(ticket).await;
            lease.complete(false).await?;
            Err(code?.map_or(error, |code| SshError::Dial { code }))
        }
    }
}

async fn direct(host: &str, port: u16, keepalive: bool) -> Result<TcpStream, SshError> {
    let unknown = SshError::Io {
        kind: IoKind::UnknownHost,
    };
    let addrs = lookup_host((host, port))
        .await
        .map_err(|_| unknown.clone())?;
    let mut last = unknown;
    for addr in addrs {
        let socket = if addr.is_ipv4() {
            TcpSocket::new_v4()
        } else {
            TcpSocket::new_v6()
        };
        let attempt = async {
            let socket = socket?;
            if keepalive {
                socket.set_keepalive(true)?;
            }
            socket.connect(addr).await
        };
        match attempt.await {
            Ok(stream) => return Ok(stream),
            Err(e) => last = e.into(),
        }
    }
    Err(last)
}

async fn through_gateway(
    host: &str,
    port: u16,
    ticket: &DialTicket,
) -> Result<TcpStream, SshError> {
    let addr = ticket
        .host
        .parse::<IpAddr>()
        .ok()
        .filter(IpAddr::is_loopback)
        .ok_or_else(|| SshError::protocol("invalid local gateway"))?;
    let mut stream = timeout(CONNECT_TIMEOUT, TcpStream::connect((addr, ticket.port))).await??;
    timeout(SOCKS_TIMEOUT, handshake(&mut stream, host, port, ticket)).await??;
    Ok(stream)
}

fn append_string(buf: &mut Vec<u8>, s: &str) -> Result<(), SshError> {
    if s.is_empty() || s.len() > 255 {
        return Err(SshError::protocol("invalid SOCKS field length"));
    }
    buf.push(s.len() as u8);
    buf.extend_from_slice(s.as_bytes());
    Ok(())
}

fn socks_target(host: &str, port: u16) -> Result<Vec<u8>, SshError> {
    let mut request = vec![5, 1, 0];
    let invalid = || SshError::protocol("invalid SOCKS target");
    if host.contains(':') {
        let ip = host.parse::<Ipv6Addr>().map_err(|_| invalid())?;
        if ip.to_ipv4_mapped().is_some() {
            return Err(invalid());
        }
        request.push(4);
        request.extend_from_slice(&ip.octets());
    } else if host.split('.').count() == 4
        && host
            .split('.')
            .all(|s| (1..=3).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_digit()))
    {
        request.push(1);
        for part in host.split('.') {
            request.push(part.parse::<u8>().map_err(|_| invalid())?);
        }
    } else {
        request.push(3);
        append_string(&mut request, host)?;
    }
    request.extend_from_slice(&port.to_be_bytes());
    Ok(request)
}

async fn handshake(
    stream: &mut TcpStream,
    host: &str,
    port: u16,
    ticket: &DialTicket,
) -> Result<(), SshError> {
    stream.write_all(&[5, 1, 2]).await?;
    let mut reply = [0; 2];
    stream.read_exact(&mut reply).await?;
    if reply != [5, 2] {
        return Err(SshError::protocol("SOCKS method refused"));
    }
    let mut auth = vec![1];
    append_string(&mut auth, &ticket.username)?;
    append_string(&mut auth, &ticket.password)?;
    stream.write_all(&auth).await?;
    stream.read_exact(&mut reply).await?;
    if reply != [1, 0] {
        return Err(SshError::protocol("SOCKS authentication refused"));
    }
    stream.write_all(&socks_target(host, port)?).await?;
    let mut header = [0; 4];
    stream.read_exact(&mut header).await?;
    if header[0] != 5 || header[2] != 0 {
        return Err(SshError::protocol("invalid SOCKS reply"));
    }
    if header[1] != 0 {
        return Err(SshError::Dial {
            code: "INTERNAL".into(),
        });
    }
    let len = match header[3] {
        1 => 4,
        4 => 16,
        3 => stream.read_u8().await? as usize,
        _ => return Err(SshError::protocol("invalid SOCKS address type")),
    };
    stream.read_exact(&mut [0; 257][..len + 2]).await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{Credential, HostKeyInfo, HostKeyVerdict};
    use std::sync::Mutex;

    /// Records the hooks a first hop asks, in order.
    struct Recorder {
        asked: Mutex<Vec<&'static str>>,
        refuse: bool,
    }
    impl AsyncHooks for Recorder {
        fn before_dial(&self, hop: Hop) -> Hook<()> {
            assert_eq!(hop, Hop::Jump);
            self.asked.lock().unwrap().push("before_dial");
            let refuse = self.refuse;
            Box::pin(async move {
                if refuse {
                    Err(SshError::Callback)
                } else {
                    Ok(())
                }
            })
        }
        fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
            assert_eq!(hop, Hop::Jump);
            self.asked.lock().unwrap().push("open_dial");
            Box::pin(async { Ok(None) })
        }
        fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
            unreachable!("a direct dial has no ticket")
        }
        fn verify_host_key(&self, _: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
            unreachable!()
        }
        fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
            unreachable!()
        }
        fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
            unreachable!()
        }
    }

    #[test]
    fn first_hop_asks_before_dialing() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let port = listener.local_addr().unwrap().port();
        let hooks = Recorder {
            asked: Mutex::new(Vec::new()),
            refuse: true,
        };
        let refused =
            crate::runtime::block_on(first_hop(&hooks, Hop::Jump, "127.0.0.1", port, true));
        assert_eq!(refused.err(), Some(SshError::Callback));
        assert_eq!(*hooks.asked.lock().unwrap(), ["before_dial"]);
        // Nothing was dialed after the refusal.
        assert!(listener.accept().is_err());
        let hooks = Recorder {
            asked: Mutex::new(Vec::new()),
            refuse: false,
        };
        let stream =
            crate::runtime::block_on(first_hop(&hooks, Hop::Jump, "127.0.0.1", port, true))
                .unwrap();
        assert!(stream.nodelay().unwrap());
        assert_eq!(*hooks.asked.lock().unwrap(), ["before_dial", "open_dial"]);
        listener.set_nonblocking(false).unwrap();
        assert_eq!(listener.accept().unwrap().1, stream.local_addr().unwrap());
    }

    /// Leases one loopback gateway and dials only through it.
    struct Gateway(u16);
    impl AsyncHooks for Gateway {
        fn before_dial(&self, _: Hop) -> Hook<()> {
            Box::pin(async { Ok(()) })
        }
        fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
            let ticket = DialTicket {
                host: "127.0.0.1".into(),
                port: self.0,
                username: "u".into(),
                password: "p".into(),
            };
            let finish = Box::new(|_, _| -> Hook<()> { Box::pin(async { Ok(()) }) });
            Box::pin(async move { Ok(Some(GatewayLease::new(ticket, finish))) })
        }
        fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
            Box::pin(async { Ok(None) })
        }
        fn verify_host_key(&self, _: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
            unreachable!()
        }
        fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
            unreachable!()
        }
        fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
            unreachable!()
        }
    }

    #[test]
    fn only_a_direct_socket_names_its_peer() {
        use std::io::{Read, Write};
        let target = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = target.local_addr().unwrap().port();
        let hooks = Recorder {
            asked: Mutex::new(Vec::new()),
            refuse: false,
        };
        let (_stream, peer) =
            crate::runtime::block_on(first_hop_peer(&hooks, Hop::Jump, "localhost", port, false))
                .unwrap();
        assert_eq!(peer, Some(target.local_addr().unwrap()));
        // A gateway that accepts the request: its socket is not the host.
        let gateway = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let lease = Gateway(gateway.local_addr().unwrap().port());
        let socks = std::thread::spawn(move || {
            let (mut s, _) = gateway.accept().unwrap();
            let mut buf = [0u8; 64];
            s.read_exact(&mut buf[..3]).unwrap();
            s.write_all(&[5, 2]).unwrap();
            s.read_exact(&mut buf[..1 + 1 + 1 + 1 + 1]).unwrap();
            s.write_all(&[1, 0]).unwrap();
            s.read_exact(&mut buf[..4 + 4 + 2]).unwrap();
            s.write_all(&[5, 0, 0, 1, 0, 0, 0, 0, 0, 0]).unwrap();
            s
        });
        let (stream, peer) = crate::runtime::block_on(first_hop_peer(
            &lease,
            Hop::Target,
            "127.0.0.1",
            port,
            false,
        ))
        .unwrap();
        let _held = socks.join().unwrap();
        assert_ne!(stream.peer_addr().unwrap().port(), port);
        assert_eq!(peer, None);
    }

    #[test]
    fn names_stay_unresolved_and_literals_use_binary_addresses() {
        assert_eq!(
            socks_target("srv", 2222).unwrap(),
            b"\x05\x01\0\x03\x03srv\x08\xae"
        );
        assert_eq!(
            socks_target("010.0.0.42", 22).unwrap(),
            [5, 1, 0, 1, 10, 0, 0, 42, 0, 22]
        );
        let v6 = socks_target("2001:db8::1", 443).unwrap();
        assert_eq!(&v6[..4], &[5, 1, 0, 4]);
        assert_eq!(
            &v6[4..20],
            &"2001:db8::1".parse::<Ipv6Addr>().unwrap().octets()
        );
        assert_eq!(&v6[20..], &[1, 187]);
        for invalid in ["", "999.0.0.1", "a:b", "::ffff:127.0.0.1", &"界".repeat(86)] {
            assert!(socks_target(invalid, 22).is_err());
        }
    }
}
