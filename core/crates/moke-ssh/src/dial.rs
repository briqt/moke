// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Direct TCP or a single use of a loopback SOCKS lease. Only direct TCP resolves names here.

use std::net::{IpAddr, Ipv6Addr};
use std::sync::Arc;
use std::time::Duration;

use crate::runtime::SshExecutor;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpStream, lookup_host};
use tokio::time::timeout;

use crate::{DialTicket, Hop, IoKind, SshError, SshHooks, Target};

// Let the network provider's 30-second dial return its classified error first.
const SOCKS_TIMEOUT: Duration = Duration::from_secs(35);

struct Lease {
    executor: SshExecutor,
    hooks: Arc<dyn SshHooks>,
    ticket: Option<Arc<DialTicket>>,
}

impl Drop for Lease {
    fn drop(&mut self) {
        // Cancellation can race with the blocking open_dial callback itself.
        if let Some(ticket) = self.ticket.take() {
            let hooks = self.hooks.clone();
            self.executor.return_ticket(move || {
                let _ = hooks.cancel_dial(&ticket);
            });
        }
    }
}

pub(crate) async fn dial(
    executor: &SshExecutor,
    target: &Target,
    hop: Hop,
    hooks: Arc<dyn SshHooks>,
    connect_timeout: Duration,
) -> Result<TcpStream, SshError> {
    let origin = executor.clone();
    let mut lease = executor
        .blocking(move || {
            let ticket = hooks.open_dial(hop)?;
            Ok::<_, SshError>(Lease {
                executor: origin,
                hooks,
                ticket: ticket.map(Arc::new),
            })
        })
        .await
        .map_err(|_| SshError::Callback)??;
    let Some(ticket) = lease.ticket.as_ref() else {
        return timeout(connect_timeout, direct(target)).await?;
    };
    match through_gateway(target, ticket, connect_timeout).await {
        Ok(stream) => {
            // From this point the gateway owns the lease.
            lease.ticket.take();
            Ok(stream)
        }
        Err(error) => {
            // Diagnostic lookups may block. Keep them off the return lane and
            // leave the lease armed if this waiter is cancelled during lookup.
            let hooks = lease.hooks.clone();
            let lookup = ticket.clone();
            let code = executor
                .blocking(move || hooks.dial_error(&lookup))
                .await
                .map_err(|_| SshError::Callback)?;
            let ticket = lease.ticket.take().expect("lease has not been consumed");
            let hooks = lease.hooks.clone();
            let (tx, rx) = tokio::sync::oneshot::channel();
            executor.return_ticket(move || {
                let _ = tx.send(hooks.cancel_dial(&ticket));
            });
            rx.await.map_err(|_| SshError::Callback)??;
            Err(code?.map_or(error, |code| SshError::Dial { code }))
        }
    }
}

async fn direct(target: &Target) -> Result<TcpStream, SshError> {
    let unknown = SshError::Io {
        kind: IoKind::UnknownHost,
    };
    let addrs = lookup_host((target.host.as_str(), target.port))
        .await
        .map_err(|_| unknown.clone())?;
    let mut last = unknown;
    for addr in addrs {
        match TcpStream::connect(addr).await {
            Ok(stream) => return Ok(stream),
            Err(e) => last = e.into(),
        }
    }
    Err(last)
}

async fn through_gateway(
    target: &Target,
    ticket: &DialTicket,
    connect_timeout: Duration,
) -> Result<TcpStream, SshError> {
    let addr = ticket
        .host
        .parse::<IpAddr>()
        .ok()
        .filter(IpAddr::is_loopback)
        .ok_or_else(|| SshError::protocol("invalid local gateway"))?;
    let mut stream = timeout(connect_timeout, TcpStream::connect((addr, ticket.port))).await??;
    timeout(SOCKS_TIMEOUT, handshake(&mut stream, target, ticket)).await??;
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
    target: &Target,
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
    stream
        .write_all(&socks_target(&target.host, target.port)?)
        .await?;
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
