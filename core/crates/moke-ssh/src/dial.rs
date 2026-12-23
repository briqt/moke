// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Direct TCP or a single use of a loopback SOCKS lease. Only direct TCP resolves names here.

use std::io;
use std::net::{IpAddr, Ipv6Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use crate::hooks::{AsyncHooks, GatewayLease, Hook};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpSocket, TcpStream, lookup_host};
use tokio::time::timeout;

use crate::{DialTicket, Hop, IoKind, SshError};

pub(crate) const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
// The system asks its name servers in turn and gives up by itself, usually
// sooner. This bounds the wait where it does not.
const RESOLVE_TIMEOUT: Duration = Duration::from_secs(30);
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

/// The address in a URL-style `[IPv6]`. Any other host stays as it is.
fn unbracketed(host: &str) -> &str {
    host.strip_prefix('[')
        .and_then(|inner| inner.strip_suffix(']'))
        .filter(|inner| inner.parse::<Ipv6Addr>().is_ok())
        .unwrap_or(host)
}

/// The caller selects a route. Only an explicit direct route resolves locally.
async fn dial(
    host: &str,
    port: u16,
    lease: Option<GatewayLease>,
    keepalive: bool,
    diagnose: impl FnOnce(Arc<DialTicket>) -> Hook<Option<String>>,
) -> Result<TcpStream, SshError> {
    let host = unbracketed(host);
    let Some(lease) = lease else {
        return direct(host, port, keepalive).await;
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
    let connect = |addr: SocketAddr| async move {
        let socket = if addr.is_ipv4() {
            TcpSocket::new_v4()
        } else {
            TcpSocket::new_v6()
        }?;
        if keepalive {
            socket.set_keepalive(true)?;
        }
        socket.connect(addr).await
    };
    let lookup = lookup_host((host, port));
    resolved(lookup, RESOLVE_TIMEOUT, connect, CONNECT_TIMEOUT).await
}

/// Connects to the first address that answers. A name that is slow to resolve
/// takes nothing from the time all of them have for that.
async fn resolved<A: IntoIterator<Item = SocketAddr>, T, C: Future<Output = io::Result<T>>>(
    lookup: impl Future<Output = io::Result<A>>,
    lookup_limit: Duration,
    connect: impl Fn(SocketAddr) -> C,
    connect_limit: Duration,
) -> Result<T, SshError> {
    let unknown = SshError::Io {
        kind: IoKind::UnknownHost,
    };
    let Ok(Ok(addrs)) = timeout(lookup_limit, lookup).await else {
        return Err(unknown);
    };
    timeout(connect_limit, async {
        let mut last = unknown;
        for addr in addrs {
            match connect(addr).await {
                Ok(stream) => return Ok(stream),
                Err(e) => last = e.into(),
            }
        }
        Err(last)
    })
    .await?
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

    #[test]
    fn a_slow_name_takes_nothing_from_the_time_to_connect() {
        use std::future::pending;
        let address = SocketAddr::from(([127, 0, 0, 1], 22));
        let io = |kind| SshError::Io { kind };
        let (none, ample) = (Duration::ZERO, Duration::from_secs(60));
        let test = async {
            // The name takes longer than there is to connect, which an address
            // that answers at once does not need.
            let slow = async {
                for _ in 0..3 {
                    let _ = timeout(none, pending::<()>()).await;
                }
                Ok([address])
            };
            let at_once = |to| async move { Ok(to) };
            assert_eq!(resolved(slow, ample, at_once, none).await, Ok(address));
            let never = pending::<io::Result<[SocketAddr; 1]>>();
            let unresolved = resolved(never, none, at_once, ample).await;
            assert_eq!(unresolved, Err(io(IoKind::UnknownHost)));
            // All of the addresses share one limit.
            let known = async { Ok([address, address]) };
            let silent = |_| pending::<io::Result<()>>();
            let unanswered = resolved(known, ample, silent, none).await;
            assert_eq!(unanswered, Err(io(IoKind::Timeout)));
        };
        crate::runtime::block_on(async { timeout(Duration::from_secs(5), test).await.unwrap() });
    }

    /// Leases one loopback gateway and dials only through it.
    struct Gateway {
        port: u16,
        events: Arc<Mutex<Vec<&'static str>>>,
    }
    impl AsyncHooks for Gateway {
        fn before_dial(&self, _: Hop) -> Hook<()> {
            Box::pin(async { Ok(()) })
        }
        fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
            let ticket = DialTicket {
                host: "127.0.0.1".into(),
                port: self.port,
                username: "u".into(),
                password: "p".into(),
            };
            let events = self.events.clone();
            let finish = Box::new(move |_, consumed| -> Hook<()> {
                events
                    .lock()
                    .unwrap()
                    .push(if consumed { "consumed" } else { "returned" });
                Box::pin(async { Ok(()) })
            });
            Box::pin(async move { Ok(Some(GatewayLease::new(ticket, finish))) })
        }
        fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>> {
            assert_eq!(ticket.port, self.port);
            let events = self.events.clone();
            Box::pin(async move {
                events.lock().unwrap().push("diagnosed");
                Ok(Some("TARGET_REFUSED".into()))
            })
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

    fn gateway_exchange(
        host: &str,
        port: u16,
        request: &[u8],
        status: u8,
        expected_events: &[&str],
    ) -> Result<(TcpStream, Option<SocketAddr>), SshError> {
        crate::runtime::block_on(async {
            let listener = tokio::net::TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0))
                .await
                .unwrap();
            let gateway = Gateway {
                port: listener.local_addr().unwrap().port(),
                events: Arc::default(),
            };
            let serve = async {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut buf = [0u8; 64];
                socket.read_exact(&mut buf[..3]).await.unwrap();
                assert_eq!(&buf[..3], &[5, 1, 2]);
                socket.write_all(&[5, 2]).await.unwrap();
                socket.read_exact(&mut buf[..5]).await.unwrap();
                assert_eq!(&buf[..5], &[1, 1, b'u', 1, b'p']);
                socket.write_all(&[1, 0]).await.unwrap();
                socket.read_exact(&mut buf[..request.len()]).await.unwrap();
                assert_eq!(&buf[..request.len()], request);
                socket
                    .write_all(&[5, status, 0, 1, 0, 0, 0, 0, 0, 0])
                    .await
                    .unwrap();
                socket
            };
            let dial = first_hop_peer(&gateway, Hop::Target, host, port, false);
            let (result, _socket) =
                timeout(Duration::from_secs(5), async { tokio::join!(dial, serve) })
                    .await
                    .expect("gateway exchange timed out");
            assert_eq!(*gateway.events.lock().unwrap(), expected_events);
            result
        })
    }

    #[test]
    fn only_a_direct_socket_names_its_peer() {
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
        let mut request = vec![5, 1, 0, 1, 127, 0, 0, 1];
        request.extend_from_slice(&port.to_be_bytes());
        let (stream, peer) =
            gateway_exchange("127.0.0.1", port, &request, 0, &["consumed"]).unwrap();
        assert_ne!(stream.peer_addr().unwrap().port(), port);
        assert_eq!(peer, None);
    }

    #[test]
    fn gateway_refusal_is_diagnosed_before_returning_the_lease_once() {
        let error = gateway_exchange(
            "service.invalid",
            2222,
            b"\x05\x01\0\x03\x0fservice.invalid\x08\xae",
            5,
            &["diagnosed", "returned"],
        )
        .unwrap_err();
        assert_eq!(
            error,
            SshError::Dial {
                code: "TARGET_REFUSED".into()
            }
        );
    }

    #[test]
    fn a_bracketed_ipv6_address_is_dialed_without_its_brackets() {
        let mut request = vec![5, 1, 0, 4];
        request.extend("2001:db8::1".parse::<Ipv6Addr>().unwrap().octets());
        request.extend([1, 187]);
        gateway_exchange("[2001:db8::1]", 443, &request, 0, &["consumed"]).unwrap();
        // Anything else in brackets is no address and stays as it is.
        let named = b"\x05\x01\0\x03\x05[srv]\0\x16";
        gateway_exchange("[srv]", 22, named, 0, &["consumed"]).unwrap();
        for host in ["[[::1]]", "[::1", "::1]", "[a:b]"] {
            assert_eq!(unbracketed(host), host);
        }
        // Directly too, wherever there is an IPv6 loopback.
        let Ok(listener) = std::net::TcpListener::bind("[::1]:0") else {
            return;
        };
        let address = listener.local_addr().unwrap();
        let hooks = Recorder {
            asked: Mutex::new(Vec::new()),
            refuse: false,
        };
        let direct = first_hop_peer(&hooks, Hop::Jump, "[::1]", address.port(), false);
        let (_stream, peer) = crate::runtime::block_on(direct).unwrap();
        assert_eq!(peer, Some(address));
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
