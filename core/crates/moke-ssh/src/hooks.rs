// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The platform owns routes, trust decisions and credentials. The transport only asks for
//! authentication material after verifying the server key for the corresponding hop.

use crate::{Credential, HostKeyInfo, HostKeyVerdict, HostKeys, SshError};
use std::{pin::Pin, sync::Arc};
use zeroize::Zeroizing;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Hop {
    Jump,
    Target,
}

/// One lease for a local network gateway. Never format or log its credentials.
pub struct DialTicket {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
}

pub type Hook<T> = Pin<Box<dyn Future<Output = Result<T, SshError>> + Send>>;

/// The cleanup action must schedule the transfer or return immediately, even
/// when the future carrying its receipt is dropped.
type Finish = Box<dyn FnOnce(Arc<DialTicket>, bool) -> Hook<()> + Send + Sync>;
pub struct GatewayLease {
    ticket: Arc<DialTicket>,
    finish: Option<Finish>,
}
impl GatewayLease {
    pub fn new(ticket: DialTicket, finish: Finish) -> Self {
        Self {
            ticket: Arc::new(ticket),
            finish: Some(finish),
        }
    }
    pub(crate) fn ticket(&self) -> Arc<DialTicket> {
        self.ticket.clone()
    }
    pub(crate) fn complete(mut self, consumed: bool) -> Hook<()> {
        self.finish.take().unwrap()(self.ticket(), consumed)
    }
}
impl Drop for GatewayLease {
    fn drop(&mut self) {
        if let Some(finish) = self.finish.take() {
            drop(finish(self.ticket(), false));
        }
    }
}

/// What a server wants to know to let the user in, as it words it. The text
/// is not fit to be shown before control characters are taken out.
pub struct Question {
    /// What it says before its first question of a round.
    pub lead: String,
    pub prompt: String,
    /// The answer may be shown while it is typed.
    pub echo: bool,
}

pub trait AsyncHooks: Send + Sync + 'static {
    fn before_dial(&self, hop: Hop) -> Hook<()>;
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>>;
    fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>>;
    fn verify_host_key(&self, hop: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict>;
    fn credentials(&self, hop: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential>;
    fn auth_banner(&self, hop: Hop, text: String) -> Hook<()>;
    /// Whether there is a terminal to ask the user in. By default there is
    /// none, so a wrapper has to pass this and `ask_user` on like the others.
    fn asks(&self) -> bool {
        false
    }
    /// The user's answer.
    fn ask_user(&self, _: Hop, _: Question) -> Hook<Zeroizing<String>> {
        Box::pin(async { Err(SshError::AuthInput) })
    }
}

/// Keeps a route to the servers it is for. A hop that shows another key ends
/// it before the host is asked to trust that key or for anything to
/// authenticate with.
pub struct Expecting {
    pub server: HostKeys,
    pub hooks: Arc<dyn AsyncHooks>,
}
impl Expecting {
    /// `hooks` for a route to `server`, or as they are for one to any server
    /// the host trusts.
    pub fn over(server: Option<HostKeys>, hooks: Arc<dyn AsyncHooks>) -> Arc<dyn AsyncHooks> {
        match server {
            Some(server) => Arc::new(Self { server, hooks }),
            None => hooks,
        }
    }
}
impl AsyncHooks for Expecting {
    fn verify_host_key(&self, hop: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict> {
        if !self.server.shown_by(hop, &key.fingerprint()) {
            return Box::pin(async { Err(SshError::OtherHostKey) });
        }
        self.hooks.verify_host_key(hop, key)
    }
    fn before_dial(&self, hop: Hop) -> Hook<()> {
        self.hooks.before_dial(hop)
    }
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
        self.hooks.open_dial(hop)
    }
    fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>> {
        self.hooks.dial_error(ticket)
    }
    fn credentials(&self, hop: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        self.hooks.credentials(hop, cancelled)
    }
    fn auth_banner(&self, hop: Hop, text: String) -> Hook<()> {
        self.hooks.auth_banner(hop, text)
    }
    fn asks(&self) -> bool {
        self.hooks.asks()
    }
    fn ask_user(&self, hop: Hop, question: Question) -> Hook<Zeroizing<String>> {
        self.hooks.ask_user(hop, question)
    }
}
