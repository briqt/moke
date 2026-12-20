// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The replaceable mosh client. A session sees drawn output, input, sizes and
//! one exit; roaming stays inside the client. Process and descriptor details
//! never leave an implementation.
use super::remote::MoshKey;
use crate::session::Io;
use moke_ssh::Pty;
use std::sync::Arc;

pub(crate) type Endpoint = std::net::SocketAddr;
pub(crate) struct Launch {
    pub(crate) endpoint: Endpoint,
    pub(super) setup: Option<super::native::Setup>,
    pub(crate) key: MoshKey,
    pub(crate) size: Pty,
}

pub(crate) enum ClientEvent {
    /// What the client drew.
    Output(Vec<u8>),
    Presentation(crate::udp::Event),
    /// Exactly once and last, after all output. Negative values are signals.
    Exited(i32),
}

#[derive(Debug)]
pub(crate) struct ClientError(pub(crate) String);

/// Receives a client's local lifecycle, independently of any reader.
pub(crate) trait Lifecycle: Send + Sync + 'static {
    fn spawned(&self);
    fn exited(&self, status: i32);
    fn reclaimed(&self);
}

/// Held by an implementation until every local resource is back. Dropping it
/// reports reclamation.
pub(crate) struct Reclaim(Arc<dyn Lifecycle>);
impl Reclaim {
    pub(crate) fn new(sink: Arc<dyn Lifecycle>) -> Self {
        Self(sink)
    }
    pub(crate) fn spawned(&self) {
        self.0.spawned();
    }
    pub(crate) fn exited(&self, status: i32) {
        self.0.exited(status);
    }
}
impl Drop for Reclaim {
    fn drop(&mut self) {
        self.0.reclaimed();
    }
}

/// At most one pending `next` and one pending `send`; neither has to survive
/// cancellation. A failed `send` is fatal, a failed `resize` is not. `quit`
/// never blocks and may be called more than once: it ends the client within
/// a bounded time.
pub(crate) trait Client: Send + Sync + 'static {
    fn next(self: Arc<Self>) -> Io<Result<ClientEvent, ClientError>>;
    fn send(self: Arc<Self>, bytes: Vec<u8>) -> Io<Result<(), ClientError>>;
    fn resize(self: Arc<Self>, size: Pty) -> Io<Result<(), ClientError>>;
    fn presentation(&self) -> Option<crate::udp::Control> {
        None
    }
    fn quit(&self);
}

/// `Ok` means the client is connected locally, which makes the terminal ready.
/// Dropping the future abandons the launch; resources it produced are still
/// reclaimed before `reclaim` is released.
pub(crate) trait Launcher: Send + Sync + 'static {
    fn in_process(&self) -> bool {
        false
    }
    fn launch(&self, launch: Launch, reclaim: Reclaim) -> Io<Result<Arc<dyn Client>, ClientError>>;
}
