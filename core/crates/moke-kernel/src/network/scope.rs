// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The bridge's instance registry belongs to the process, so whether an
//! earlier binding left instances behind can only be answered per process.
//! One network root at a time holds the scope; it is given back only when
//! every instance it started is confirmed stopped.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

/// An occupancy bit. Production uses [GoScope::process_scope]; each test
/// kernel gets its own.
#[derive(Clone, Debug, Default)]
pub struct GoScope(Option<Arc<AtomicBool>>);

static PROCESS: AtomicBool = AtomicBool::new(false);

impl GoScope {
    /// A scope of its own, for tests.
    pub fn new() -> Self {
        Self(Some(Arc::default()))
    }

    /// The scope of this process.
    pub fn process_scope() -> Self {
        Self(None)
    }

    /// Takes the scope; `None` while another binding holds it.
    pub fn take(&self) -> Option<ScopeHold> {
        match &self.0 {
            None => Self::process(),
            Some(bit) => self
                .claim(bit)
                .then(|| ScopeHold(Some(Holder::Shared(bit.clone())))),
        }
    }

    /// The scope of this process.
    pub fn process() -> Option<ScopeHold> {
        PROCESS
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
            .then_some(ScopeHold(Some(Holder::Process)))
    }

    fn claim(&self, bit: &AtomicBool) -> bool {
        bit.compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
    }
}

#[derive(Debug)]
enum Holder {
    Process,
    Shared(Arc<AtomicBool>),
}

/// The held scope. Dropping it keeps the scope taken: only [ScopeHold::release],
/// called once every instance is confirmed stopped, gives it back.
#[derive(Debug)]
pub struct ScopeHold(Option<Holder>);

impl ScopeHold {
    pub fn release(mut self) {
        match self.0.take() {
            Some(Holder::Process) => PROCESS.store(false, Ordering::Release),
            Some(Holder::Shared(bit)) => bit.store(false, Ordering::Release),
            None => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_binding_holds_the_scope_until_it_releases_it() {
        let scope = GoScope::new();
        let first = scope.take().unwrap();
        assert!(scope.take().is_none());
        // An unconfirmed shutdown drops the hold without releasing it.
        drop(first);
        assert!(scope.take().is_none());
        let other = GoScope::new();
        let hold = other.take().unwrap();
        hold.release();
        other.take().unwrap().release();
    }
}
