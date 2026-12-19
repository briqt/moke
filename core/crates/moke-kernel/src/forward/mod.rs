// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Local port forwards owned by one terminal session. Forwarding is granted
//! while the session's link is ready and revoked on every exit from it.
use crate::session::Lender;
use std::sync::{Arc, Mutex};
use tokio::sync::Semaphore;

struct Shell {
    closed: bool,
    grant: Option<u64>,
    epochs: u64,
    #[allow(dead_code)]
    auto: Vec<u16>,
}

/// The forwards of one session, created with its admission.
pub(crate) struct Registry {
    state: Mutex<Shell>,
}

impl Registry {
    pub(crate) fn new(_handle: tokio::runtime::Handle, auto: Vec<u16>) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(Shell {
                closed: false,
                grant: None,
                epochs: 0,
                auto,
            }),
        })
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Shell> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Withdraws admission at once. Later grants are ignored.
    pub(crate) fn close(&self) {
        let mut state = self.lock();
        state.closed = true;
        state.grant = None;
    }

    /// Grants forwarding through `lender` until the returned token drops.
    pub(crate) fn grant(
        self: &Arc<Self>,
        _lender: &Lender,
        _openings: Arc<Semaphore>,
    ) -> Grant {
        let mut state = self.lock();
        state.epochs += 1;
        let epoch = state.epochs;
        if !state.closed {
            state.grant = Some(epoch);
        }
        Grant {
            registry: self.clone(),
            epoch,
        }
    }

    fn revoke(&self, epoch: u64) {
        let mut state = self.lock();
        if state.grant == Some(epoch) {
            state.grant = None;
        }
    }

    #[cfg(test)]
    pub(crate) fn granted(&self) -> bool {
        self.lock().grant.is_some()
    }

    #[cfg(test)]
    pub(crate) fn closed(&self) -> bool {
        self.lock().closed
    }
}

/// Permission to forward through one ready link. Dropping it revokes that
/// permission, on every exit path including unwinding.
pub(crate) struct Grant {
    registry: Arc<Registry>,
    epoch: u64,
}
impl Drop for Grant {
    fn drop(&mut self) {
        self.registry.revoke(self.epoch);
    }
}
