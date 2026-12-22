// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The resource guard of one mosh session. It outlives the session and the
//! connector: once the bootstrap command may have run, it owns the remote
//! server's fate, and it settles only after every local resource is back.
use super::remote::Identity;

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Event {
    /// The bootstrap command may run from now on.
    Committed,
    /// The bootstrap task proved the server's identity, or could not.
    Witness(Option<Identity>),
    /// The bootstrap task released its connection.
    BootstrapDone,
    /// A client launch started. Its resources stay out until reclaimed.
    Launching,
    /// The terminal became ready.
    Ready,
    /// The attempt ended before the terminal became ready.
    Abandoned,
    /// The client ended: zero normally, anything else after a failure.
    Exited(i32),
    /// Every local client resource is back.
    Reclaimed,
    /// A cleanup command returned, whatever its result.
    CleanedUp,
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Effect {
    /// Terminate the server, at most once.
    Cleanup(Identity),
    /// Every resource is back. Final.
    Settle,
}

#[derive(Default, PartialEq, Eq, Clone, Copy, Debug)]
enum Cleanup {
    #[default]
    Idle,
    Issued,
    Done,
}

#[derive(Default)]
pub(crate) struct Guard {
    committed: bool,
    bootstrap_done: bool,
    witness: Option<Option<Identity>>,
    launching: bool,
    reclaimed: bool,
    /// `Some(true)` once ready, `Some(false)` once abandoned before that.
    outcome: Option<bool>,
    exit: Option<i32>,
    cleanup: Cleanup,
    settled: bool,
}

impl Guard {
    pub(crate) fn apply(&mut self, event: Event) -> Vec<Effect> {
        match event {
            Event::Committed => self.committed = true,
            Event::Witness(identity) => {
                self.witness.get_or_insert(identity);
            }
            Event::BootstrapDone => {
                self.bootstrap_done = true;
                self.witness.get_or_insert(None);
            }
            Event::Launching => self.launching = true,
            Event::Ready => {
                self.outcome.get_or_insert(true);
            }
            Event::Abandoned => {
                self.outcome.get_or_insert(false);
            }
            Event::Exited(status) => {
                self.exit.get_or_insert(status);
            }
            Event::Reclaimed => self.reclaimed = true,
            Event::CleanedUp => {
                if self.cleanup == Cleanup::Issued {
                    self.cleanup = Cleanup::Done;
                }
            }
        }
        let mut effects = Vec::new();
        if self.cleanup == Cleanup::Idle
            && self.committed
            && self.fate() == Some(true)
            && let Some(Some(identity)) = &self.witness
        {
            self.cleanup = Cleanup::Issued;
            effects.push(Effect::Cleanup(identity.clone()));
        }
        if !self.settled && self.done() {
            self.settled = true;
            effects.push(Effect::Settle);
        }
        effects
    }

    /// Whether the server must go: `Some(false)` only after a ready client
    /// exited normally.
    fn fate(&self) -> Option<bool> {
        match self.outcome? {
            false => Some(true),
            true => self.exit.map(|status| status != 0),
        }
    }

    fn done(&self) -> bool {
        self.fate().is_some()
            && (!self.committed || (self.bootstrap_done && self.witness.is_some()))
            && self.cleanup != Cleanup::Issued
            && (!self.launching || self.reclaimed)
    }

    #[cfg(test)]
    pub(crate) fn settled(&self) -> bool {
        self.settled
    }
}
