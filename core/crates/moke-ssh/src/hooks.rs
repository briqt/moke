// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The platform owns routes, trust decisions and credentials. The transport only asks for
//! authentication material after verifying the server key for the corresponding hop.

use crate::{Credential, HostKeyInfo, HostKeyVerdict, SshError};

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

/// Callbacks may block. Ticket cleanup uses a separate worker.
pub trait SshHooks: Send + Sync + 'static {
    fn before_dial(&self, hop: Hop) -> Result<(), SshError>;
    /// Only the first hop uses a socket. None selects direct TCP.
    fn open_dial(&self, _hop: Hop) -> Result<Option<DialTicket>, SshError> {
        Ok(None)
    }
    fn dial_error(&self, _ticket: &DialTicket) -> Result<Option<String>, SshError> {
        Ok(None)
    }
    fn cancel_dial(&self, _ticket: &DialTicket) -> Result<(), SshError> {
        Ok(())
    }
    fn verify_host_key(&self, hop: Hop, key: &HostKeyInfo) -> Result<HostKeyVerdict, SshError>;
    fn credentials(&self, hop: Hop) -> Result<Credential, SshError>;
    fn auth_banner(&self, _hop: Hop, _text: &str) -> Result<(), SshError> {
        Ok(())
    }
}

use crate::runtime::SshExecutor;
use std::{pin::Pin, sync::Arc};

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

pub trait AsyncHooks: Send + Sync + 'static {
    fn before_dial(&self, hop: Hop) -> Hook<()>;
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>>;
    fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>>;
    fn verify_host_key(&self, hop: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict>;
    fn credentials(&self, hop: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential>;
    fn auth_banner(&self, hop: Hop, text: String) -> Hook<()>;
}

pub(crate) struct Legacy(pub SshExecutor, pub Arc<dyn SshHooks>);
impl Legacy {
    fn call<T: Send + 'static>(
        &self,
        f: impl FnOnce(Arc<dyn SshHooks>) -> Result<T, SshError> + Send + 'static,
    ) -> Hook<T> {
        let hooks = self.1.clone();
        let work = self.0.blocking(move || f(hooks));
        Box::pin(async move { work.await.map_err(|_| SshError::Callback)? })
    }
}
impl AsyncHooks for Legacy {
    fn before_dial(&self, hop: Hop) -> Hook<()> {
        self.call(move |h| h.before_dial(hop))
    }
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
        let executor = self.0.clone();
        self.call(move |h| {
            // Construct the guard on the acquiring thread, before handing off.
            Ok(h.open_dial(hop)?.map(|ticket| {
                GatewayLease::new(
                    ticket,
                    Box::new(move |ticket, consumed| {
                        if consumed {
                            return Box::pin(async { Ok(()) });
                        }
                        let (tx, rx) = tokio::sync::oneshot::channel();
                        executor.return_ticket(move || {
                            let _ = tx.send(h.cancel_dial(&ticket));
                        });
                        Box::pin(async move { rx.await.map_err(|_| SshError::Callback)? })
                    }),
                )
            }))
        })
    }
    fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>> {
        self.call(move |h| h.dial_error(&ticket))
    }
    fn verify_host_key(&self, hop: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict> {
        self.call(move |h| h.verify_host_key(hop, &key))
    }
    fn credentials(&self, hop: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        self.call(move |h| {
            if cancelled() {
                Err(SshError::Cancelled)
            } else {
                h.credentials(hop)
            }
        })
    }
    fn auth_banner(&self, hop: Hop, text: String) -> Hook<()> {
        self.call(move |h| h.auth_banner(hop, &text))
    }
}
