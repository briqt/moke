// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The roots of file owners. The host allocates each root outside the ledger
//! and admits it here before any work starts, so a lost admission receipt can
//! still be found, revoked and drained by its root.
use crate::{
    control::OperationId,
    executor::{Owner, Phase},
};
use std::{
    collections::{BTreeMap, HashMap},
    sync::Mutex,
    time::Duration,
};
use tokio::{sync::oneshot, time::Instant};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Page,
    Attempt,
    /// An attachment batch, with the session it inserts into, if any.
    Attachment {
        session: Option<OperationId>,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// A quota is full. Nothing was admitted.
    Busy,
    Duplicate,
}

pub const PAGES: usize = 4;
/// Running and draining transfer attempts together.
pub const ATTEMPTS: usize = 2;
pub const ATTACHMENTS: usize = 4;

struct Root {
    kind: Kind,
    owner: Owner,
    #[cfg(feature = "vt")]
    insertion: Option<std::sync::Arc<crate::session::AttachClaim>>,
}

/// File owners of one kernel. A root keeps its quota until it is drained.
#[derive(Default)]
pub struct Registry {
    roots: Mutex<HashMap<OperationId, Root>>,
}

impl Registry {
    /// Registers `root` and returns its owner. Registration only: no I/O.
    pub fn admit(&self, root: OperationId, kind: Kind) -> Result<Owner, Refusal> {
        let mut roots = self.roots.lock().unwrap();
        if roots.contains_key(&root) {
            return Err(Refusal::Duplicate);
        }
        let count = |f: &dyn Fn(Kind) -> bool| roots.values().filter(|r| f(r.kind)).count();
        let full = match kind {
            Kind::Page => count(&|k| k == Kind::Page) >= PAGES,
            Kind::Attempt => count(&|k| k == Kind::Attempt) >= ATTEMPTS,
            Kind::Attachment { session } => {
                count(&|k| matches!(k, Kind::Attachment { .. })) >= ATTACHMENTS
                    || session.is_some() && count(&|k| k == Kind::Attachment { session }) >= 1
            }
        };
        if full {
            return Err(Refusal::Busy);
        }
        let owner = Owner::default();
        roots.insert(
            root,
            Root {
                kind,
                owner: owner.clone(),
                #[cfg(feature = "vt")]
                insertion: None,
            },
        );
        Ok(owner)
    }
    /// Arm at most one insertion under the same lock as revocation.
    #[cfg(feature = "vt")]
    pub(crate) fn insertion(
        &self,
        root: OperationId,
    ) -> Option<std::sync::Arc<crate::session::AttachClaim>> {
        let mut roots = self.roots.lock().unwrap();
        let entry = roots.get_mut(&root)?;
        if !matches!(entry.kind, Kind::Attachment { session: Some(_) })
            || entry.owner.phase() != Phase::Open
            || entry.insertion.is_some()
        {
            return None;
        }
        let claim = crate::session::AttachClaim::new();
        entry.insertion = Some(claim.clone());
        Some(claim)
    }

    pub fn lookup(&self, root: OperationId) -> Option<Phase> {
        self.roots
            .lock()
            .unwrap()
            .get(&root)
            .map(|r| r.owner.phase())
    }
    /// Whether `root` is admitted and not yet revoked.
    pub fn live(&self, root: OperationId) -> bool {
        self.lookup(root) == Some(Phase::Open)
    }
    /// Revokes `root`. Its workers keep their quota until they exit.
    pub fn cancel(&self, root: OperationId) -> Option<Phase> {
        let roots = self.roots.lock().unwrap();
        let entry = roots.get(&root)?;
        #[cfg(feature = "vt")]
        if let Some(claim) = &entry.insertion {
            claim.withdraw();
        }
        entry.owner.revoke();
        Some(entry.owner.phase())
    }
    /// Waits until `root` is reclaimed, then forgets it and returns its
    /// quota. `false` for an unknown root.
    pub async fn drain(&self, root: OperationId) -> bool {
        let Some(owner) = self
            .roots
            .lock()
            .unwrap()
            .get(&root)
            .map(|r| r.owner.clone())
        else {
            return false;
        };
        owner.reclaimed().await;
        self.roots.lock().unwrap().remove(&root).is_some()
    }
    pub fn len(&self) -> usize {
        self.roots.lock().unwrap().len()
    }
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

/// How long an unacknowledged result is kept.
pub const RETAINED_FOR: Duration = Duration::from_secs(600);
/// Results one owner keeps at most, running ones included.
pub const RETAINED: usize = 16;

enum Slot<T> {
    Running(Vec<oneshot::Sender<T>>),
    Done { value: T, at: Instant },
}

/// Results of side effects by the caller's serial, kept until acknowledged
/// or expired, so that a repeated submission never runs twice.
pub struct Retained<T> {
    slots: BTreeMap<u64, Slot<T>>,
}

pub enum Claim<T> {
    /// The caller runs the work and reports it with [Retained::finish].
    Run,
    /// The same serial is running; its result arrives here.
    Wait(oneshot::Receiver<T>),
    Done(T),
    Busy,
}

impl<T: Clone> Default for Retained<T> {
    fn default() -> Self {
        Self {
            slots: BTreeMap::new(),
        }
    }
}

impl<T: Clone> Retained<T> {
    fn expire(&mut self) {
        let now = Instant::now();
        self.slots.retain(|_, slot| match slot {
            Slot::Done { at, .. } => now.duration_since(*at) < RETAINED_FOR,
            Slot::Running(_) => true,
        });
    }
    pub fn claim(&mut self, serial: u64) -> Claim<T> {
        if let Some(kept) = self.outcome(serial) {
            return kept;
        }
        if self.slots.len() >= RETAINED {
            return Claim::Busy;
        }
        self.slots.insert(serial, Slot::Running(Vec::new()));
        Claim::Run
    }
    pub fn finish(&mut self, serial: u64, value: T) {
        if let Some(Slot::Running(waiters)) = self.slots.remove(&serial) {
            for waiter in waiters {
                let _ = waiter.send(value.clone());
            }
        }
        self.slots.insert(
            serial,
            Slot::Done {
                value,
                at: Instant::now(),
            },
        );
    }
    /// The kept result, a waiter while it runs, or `None`.
    pub fn outcome(&mut self, serial: u64) -> Option<Claim<T>> {
        self.expire();
        match self.slots.get_mut(&serial)? {
            Slot::Done { value, .. } => Some(Claim::Done(value.clone())),
            Slot::Running(waiters) => {
                let (tx, rx) = oneshot::channel();
                waiters.push(tx);
                Some(Claim::Wait(rx))
            }
        }
    }
    pub fn ack(&mut self, serial: u64) -> bool {
        matches!(self.slots.get(&serial), Some(Slot::Done { .. }))
            && self.slots.remove(&serial).is_some()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn root(serial: u64) -> OperationId {
        OperationId {
            instance: 1,
            serial,
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_lost_admission_is_taken_over_by_its_root() {
        crate::files::fake::bounded(recover_admission()).await;
    }

    async fn recover_admission() {
        let files = Registry::default();
        // Admission ran and work started, but its receipt never arrived.
        let owner = files.admit(root(1), Kind::Page).unwrap();
        let worker = owner.enter().unwrap();
        assert_eq!(files.admit(root(1), Kind::Page).err(), Some(Refusal::Duplicate));
        // The application finds it by root, revokes it and drains it.
        assert_eq!(files.lookup(root(1)), Some(Phase::Open));
        assert_eq!(files.cancel(root(1)), Some(Phase::Revoked));
        assert!(!files.live(root(1)));
        let drain = files.drain(root(1));
        tokio::pin!(drain);
        assert!(futures_poll(&mut drain).is_none());
        // Still counted until its worker exits.
        for serial in 2..5 {
            files.admit(root(serial), Kind::Page).unwrap();
        }
        assert_eq!(files.admit(root(5), Kind::Page).err(), Some(Refusal::Busy));
        drop(worker);
        assert!(drain.await);
        assert_eq!(files.lookup(root(1)), None);
        assert!(!files.drain(root(1)).await);
        files.admit(root(5), Kind::Page).unwrap();

        // Attempts and attachments have their own quotas.
        files.admit(root(10), Kind::Attempt).unwrap();
        files.admit(root(11), Kind::Attempt).unwrap();
        assert_eq!(files.admit(root(12), Kind::Attempt).err(), Some(Refusal::Busy));
        let session = Some(root(99));
        files.admit(root(20), Kind::Attachment { session }).unwrap();
        assert_eq!(
            files.admit(root(21), Kind::Attachment { session }).err(),
            Some(Refusal::Busy)
        );
        for serial in 22..25 {
            files
                .admit(root(serial), Kind::Attachment { session: None })
                .unwrap();
        }
        assert_eq!(
            files
                .admit(root(25), Kind::Attachment { session: Some(root(98)) })
                .err(),
            Some(Refusal::Busy)
        );
        // Once every root is drained, nothing is left.
        let all: Vec<_> = files.roots.lock().unwrap().keys().copied().collect();
        for r in all {
            files.cancel(r);
            assert!(files.drain(r).await);
        }
        assert!(files.is_empty());
    }

    fn futures_poll<F: std::future::Future + Unpin>(f: &mut F) -> Option<F::Output> {
        use std::task::{Context, Poll, Waker};
        match std::pin::Pin::new(f).poll(&mut Context::from_waker(Waker::noop())) {
            Poll::Ready(v) => Some(v),
            Poll::Pending => None,
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_result_is_kept_once_per_serial_until_acknowledged_or_expired() {
        let mut kept = Retained::<u32>::default();
        assert!(matches!(kept.claim(1), Claim::Run));
        // A repeated submission while it runs waits for the same result.
        let Claim::Wait(waiter) = kept.claim(1) else {
            panic!()
        };
        kept.finish(1, 7);
        let result = tokio::time::timeout(Duration::from_secs(10), waiter)
            .await
            .expect("duplicate request never received its result");
        assert_eq!(result.unwrap(), 7);
        assert!(matches!(kept.claim(1), Claim::Done(7)));
        assert!(matches!(kept.outcome(1), Some(Claim::Done(7))));
        for serial in 2..=RETAINED as u64 {
            assert!(matches!(kept.claim(serial), Claim::Run));
        }
        assert!(matches!(kept.claim(100), Claim::Busy));
        // A running result cannot be acknowledged away.
        assert!(!kept.ack(2));
        assert!(kept.ack(1));
        assert!(kept.outcome(1).is_none());
        assert!(matches!(kept.claim(100), Claim::Run));
        kept.finish(100, 1);
        assert!(matches!(kept.claim(101), Claim::Busy));
        tokio::time::advance(RETAINED_FOR).await;
        assert!(kept.outcome(100).is_none());
        assert!(matches!(kept.claim(101), Claim::Run));
    }
}
