// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One forwarding lease over either source a session lends: its own secure
//! shell connection or a pooled control connection held against retirement.
use crate::session::{Hold, Lend, Lender};
use moke_ssh::{ByteStream, ChannelRead, SshSession};
use std::{future::Future, pin::Pin, sync::Arc};
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

pub(crate) type Op<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// A connection that opens forwarding channels.
pub(crate) trait Tunnel: Send + Sync + 'static {
    fn alive(&self) -> bool;
    /// Completes once the connection has ended, at once if it already has.
    fn disconnected(&self) -> Op<'_, ()>;
    /// `permit` stays with a pending open until it completes or the
    /// connection ends, also after the caller stopped waiting. A late
    /// channel is closed where it arrives.
    fn open<'a>(
        &'a self,
        host: &'a str,
        port: u16,
        permit: OwnedSemaphorePermit,
    ) -> Op<'a, Result<Box<dyn Channel>, ()>>;
}

/// One forwarding channel. Dropping it before `finish` closes it.
pub(crate) trait Channel: Send + Sync + 'static {
    /// `None` at the remote end of input.
    fn read(&self, max: u32) -> Op<'_, Result<Option<Vec<u8>>, ()>>;
    fn write<'a>(&'a self, data: &'a [u8]) -> Op<'a, Result<(), ()>>;
    fn shutdown_write(&self) -> Op<'_, Result<(), ()>>;
    fn peer_closed_cleanly(&self) -> bool;
    /// Completes once the channel ended on the remote side, never at end of
    /// input alone. Data received before stays readable.
    fn closed(&self) -> Op<'_, ()>;
    fn evicted(&self) -> bool;
    /// Called once if the channel is shed for buffering too much.
    fn on_eviction(&self, notify: Box<dyn FnOnce() + Send>);
    fn finish(&self);
    fn close(&self);
}

impl Tunnel for SshSession {
    fn alive(&self) -> bool {
        SshSession::alive(self)
    }
    fn disconnected(&self) -> Op<'_, ()> {
        Box::pin(self.wait_disconnected())
    }
    fn open<'a>(
        &'a self,
        host: &'a str,
        port: u16,
        permit: OwnedSemaphorePermit,
    ) -> Op<'a, Result<Box<dyn Channel>, ()>> {
        Box::pin(async move {
            match self.open_direct_tcpip_holding(host, port, permit).await {
                Ok(stream) => Ok(Box::new(stream) as Box<dyn Channel>),
                Err(_) => Err(()),
            }
        })
    }
}

impl Channel for ByteStream {
    fn read(&self, max: u32) -> Op<'_, Result<Option<Vec<u8>>, ()>> {
        Box::pin(async move {
            match ByteStream::read(self, max).await {
                Ok(ChannelRead::Data(data)) => Ok(Some(data)),
                Ok(ChannelRead::Eof { .. }) => Ok(None),
                Err(_) => Err(()),
            }
        })
    }
    fn write<'a>(&'a self, data: &'a [u8]) -> Op<'a, Result<(), ()>> {
        Box::pin(async move { ByteStream::write(self, data).await.map_err(|_| ()) })
    }
    fn shutdown_write(&self) -> Op<'_, Result<(), ()>> {
        Box::pin(async move { ByteStream::shutdown_write(self).await.map_err(|_| ()) })
    }
    fn peer_closed_cleanly(&self) -> bool {
        ByteStream::peer_closed_cleanly(self)
    }
    fn closed(&self) -> Op<'_, ()> {
        Box::pin(ByteStream::closed(self))
    }
    fn evicted(&self) -> bool {
        ByteStream::evicted(self)
    }
    fn on_eviction(&self, notify: Box<dyn FnOnce() + Send>) {
        ByteStream::on_eviction(self, notify);
    }
    fn finish(&self) {
        ByteStream::finish(self);
    }
    fn close(&self) {
        ByteStream::close(self);
    }
}

/// A borrowed connection and what keeps it from being retired.
pub(crate) type Borrowed = (Arc<dyn Tunnel>, Option<Hold>);

/// Where leases come from while forwarding is granted.
pub(crate) trait Provider: Send + Sync + 'static {
    /// Runs in the caller's task on the provider's runtime. `None` when no
    /// connection could be borrowed.
    fn borrow(&self) -> Op<'_, Option<Borrowed>>;
}

struct Route(Arc<SshSession>);
impl Provider for Route {
    fn borrow(&self) -> Op<'_, Option<Borrowed>> {
        let route: Arc<dyn Tunnel> = self.0.clone();
        Box::pin(async move { Some((route, None)) })
    }
}

struct Pool(Arc<dyn Lend>);
impl Provider for Pool {
    fn borrow(&self) -> Op<'_, Option<Borrowed>> {
        Box::pin(async move {
            let (route, hold) = self.0.hold_here().await?;
            Some((route as Arc<dyn Tunnel>, Some(hold)))
        })
    }
}

/// The provider and channel opens of one granted source. A pooled
/// connection shares its opens with its commands.
pub(crate) fn share(lender: &Lender, own: Arc<Semaphore>) -> (Arc<dyn Provider>, Arc<Semaphore>) {
    match lender {
        Lender::Route(route) => (Arc::new(Route(route.clone())), own),
        Lender::Pool(pool) => {
            let openings = pool.openings().unwrap_or(own);
            (Arc::new(Pool(pool.clone())), openings)
        }
    }
}

/// A borrowed connection for one listener. A pooled one stays held, and so
/// is not retired as idle, until the lease drops.
pub(crate) struct Lease {
    pub(crate) tunnel: Arc<dyn Tunnel>,
    pub(crate) openings: Arc<Semaphore>,
    pub(crate) _hold: Option<Hold>,
}
