// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::{
    io,
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr},
};
use tokio::net::UdpSocket;

pub(super) const INTERVAL: u64 = 10_000;

/// A refresh request belongs to one path observation. The resource owner
/// resolves an unknown outcome under the same id before reporting a result.
#[derive(Debug, Clone, Copy, Eq, PartialEq)]
pub struct Request {
    pub id: u64,
    pub path: u64,
    /// Nothing is sent until a refresh succeeds, so the current backend is
    /// of no more use to this end.
    pub needed: bool,
}

#[derive(Default)]
pub(super) struct Refresh {
    serial: u64,
    handled: u64,
    /// The latest reply when the refresh that failed last was asked for.
    failed: Option<u64>,
    next: u64,
    pending: Option<(Request, u64)>,
}

impl Refresh {
    /// A refresh that failed left the backend in place. A reply since then
    /// shows that it carries datagrams after all, so the wait starts over. It
    /// shows nothing while sending is `blocked`: then only a refresh helps.
    fn needed_at(&self, path: u64, replied: u64, blocked: bool) -> u64 {
        let silent = self.failed.is_some_and(|before| replied <= before);
        if blocked || self.handled != path || silent {
            0
        } else {
            replied.saturating_add(INTERVAL)
        }
    }

    pub fn blocks_resume(&self, now: u64, path: u64, replied: u64) -> bool {
        self.pending.is_some() || now >= self.needed_at(path, replied, false)
    }

    pub fn due(&self, path: u64, replied: u64, blocked: bool) -> Option<u64> {
        self.pending
            .is_none()
            .then(|| self.next.max(self.needed_at(path, replied, blocked)))
    }

    pub fn start(&mut self, now: u64, path: u64, replied: u64, needed: bool) -> Option<Request> {
        if now < self.due(path, replied, needed)? {
            return None;
        }
        self.serial += 1;
        let request = Request {
            id: self.serial,
            path,
            needed,
        };
        self.next = now.saturating_add(INTERVAL);
        self.pending = Some((request, replied));
        Some(request)
    }

    pub fn finish(&mut self, request: Request, path: u64, success: bool) -> bool {
        let Some((_, replied)) = self.pending.take_if(|(asked, _)| *asked == request) else {
            return false;
        };
        if success && path == request.path {
            self.failed = None;
            self.handled = path;
            return true;
        }
        self.failed = Some(replied);
        false
    }
}

pub(super) struct Sockets {
    pub current: UdpSocket,
    /// The local port of `current`.
    pub port: u16,
    pub old: Option<(UdpSocket, u64)>,
    pub target: SocketAddr,
    local: IpAddr,
    pub changed: u64,
    pub generation: u64,
    #[cfg(test)]
    pub trace: Option<std::sync::Arc<super::Trace>>,
}

impl Sockets {
    // Keep the destination fixed but let routing recover from a temporarily
    // unavailable network: bind the wildcard address of the target's family.
    pub fn new(mut target: SocketAddr, now: u64) -> io::Result<Self> {
        if let SocketAddr::V6(addr) = target
            && let Some(ip) = addr.ip().to_ipv4_mapped()
        {
            target = (ip, target.port()).into();
        }
        let local = if target.is_ipv4() {
            IpAddr::V4(Ipv4Addr::UNSPECIFIED)
        } else {
            IpAddr::V6(Ipv6Addr::UNSPECIFIED)
        };
        Self::bound(local, target, now)
    }

    /// The loopback end of a relay listening on loopback `port`.
    pub fn relay(port: u16, now: u64) -> io::Result<Self> {
        let loopback = IpAddr::V4(Ipv4Addr::LOCALHOST);
        Self::bound(loopback, (loopback, port).into(), now)
    }

    fn bound(local: IpAddr, target: SocketAddr, now: u64) -> io::Result<Self> {
        let (current, port) = bind(local)?;
        Ok(Self {
            current,
            port,
            old: None,
            target,
            local,
            changed: now,
            generation: 0,
            #[cfg(test)]
            trace: None,
        })
    }

    /// Without a new port the one in use stays until the next try.
    pub fn switch(&mut self, now: u64) {
        self.changed = now;
        self.generation += 1;
        self.old = None;
        let next = bind(self.local);
        #[cfg(test)]
        let next = match self.trace.as_ref().and_then(|t| t.bind.next()) {
            Some(error) => Err(error),
            None => next,
        };
        if let Ok((next, port)) = next {
            self.port = port;
            let old = std::mem::replace(&mut self.current, next);
            self.old = Some((old, now.saturating_add(INTERVAL)));
        }
    }

    pub fn expire(&mut self, now: u64) {
        if self.old.as_ref().is_some_and(|(_, until)| now >= *until) {
            self.old = None;
        }
    }
}

// A fresh port on `local`. The driver receives only from the exact target,
// including scope.
fn bind(local: IpAddr) -> io::Result<(UdpSocket, u16)> {
    let socket = std::net::UdpSocket::bind((local, 0))?;
    socket.set_nonblocking(true)?;
    let port = socket.local_addr()?.port();
    Ok((UdpSocket::from_std(socket)?, port))
}
