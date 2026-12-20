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
}

#[derive(Default)]
pub(super) struct Refresh {
    serial: u64,
    handled: u64,
    next: u64,
    pending: Option<Request>,
}

impl Refresh {
    pub fn due(&self, path: u64, replied: u64) -> Option<u64> {
        if self.pending.is_some() {
            return None;
        }
        Some(if self.handled != path {
            self.next
        } else {
            self.next.max(replied.saturating_add(INTERVAL))
        })
    }

    pub fn start(&mut self, now: u64, path: u64, replied: u64) -> Option<Request> {
        if now < self.due(path, replied)? {
            return None;
        }
        self.serial += 1;
        let request = Request {
            id: self.serial,
            path,
        };
        self.next = now.saturating_add(INTERVAL);
        self.pending = Some(request);
        Some(request)
    }

    pub fn finish(&mut self, request: Request, path: u64, success: bool) -> bool {
        if self.pending != Some(request) {
            return false;
        }
        self.pending = None;
        if success && path == request.path {
            self.handled = path;
            return true;
        }
        false
    }
}

pub(super) struct Sockets {
    pub current: UdpSocket,
    pub old: Option<(UdpSocket, u64)>,
    pub target: SocketAddr,
    pub changed: u64,
    pub generation: u64,
}

impl Sockets {
    pub fn new(mut target: SocketAddr, now: u64) -> io::Result<Self> {
        if let SocketAddr::V6(addr) = target
            && let Some(ip) = addr.ip().to_ipv4_mapped()
        {
            target = (ip, target.port()).into();
        }
        Ok(Self {
            current: bind(target)?,
            old: None,
            target,
            changed: now,
            generation: 0,
        })
    }

    pub fn switch(&mut self, now: u64) -> io::Result<()> {
        self.old = None;
        let next = bind(self.target)?;
        let old = std::mem::replace(&mut self.current, next);
        self.old = Some((old, now.saturating_add(INTERVAL)));
        self.changed = now;
        self.generation += 1;
        Ok(())
    }

    pub fn expire(&mut self, now: u64) {
        if self.old.as_ref().is_some_and(|(_, until)| now >= *until) {
            self.old = None;
        }
    }
}

// Keep the destination fixed but let routing recover from a temporarily
// unavailable network. Receive only from this exact peer, including scope.
fn bind(target: SocketAddr) -> io::Result<UdpSocket> {
    let any = if target.is_ipv4() {
        IpAddr::V4(Ipv4Addr::UNSPECIFIED)
    } else {
        IpAddr::V6(Ipv6Addr::UNSPECIFIED)
    };
    let socket = std::net::UdpSocket::bind((any, 0))?;
    socket.set_nonblocking(true)?;
    UdpSocket::from_std(socket)
}
