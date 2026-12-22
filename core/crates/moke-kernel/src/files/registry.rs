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
    collections::{BTreeMap, BTreeSet, HashMap},
    sync::{Arc, Mutex},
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
    Revoked,
}

pub const PAGES: usize = 4;
/// Running and draining transfer attempts together.
pub const ATTEMPTS: usize = 2;
pub const ATTACHMENTS: usize = 4;

struct Root {
    stamp: Option<Stamp>,
    kind: Kind,
    owner: Owner,
    #[cfg(feature = "vt")]
    insertion: Option<std::sync::Arc<crate::session::AttachClaim>>,
}

use super::{
    queue::{Job, Queue, Row, Ticket},
    targets::Targets,
};
use crate::identity::SessionNetworkEpoch;
use tokio::sync::watch;

pub type StoreBinding = OperationId;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Stamp {
    pub binding: StoreBinding,
    pub network: String,
    pub epoch: SessionNetworkEpoch,
}
#[derive(Debug, Clone)]
pub struct NetworkCut {
    pub binding: StoreBinding,
    pub network: String,
    pub below: SessionNetworkEpoch,
}
impl NetworkCut {
    fn includes(&self, s: Option<&Stamp>) -> bool {
        s.is_some_and(|s| {
            s.binding == self.binding && s.network == self.network && s.epoch.0 < self.below.0
        })
    }
}

impl Root {
    fn revoke(&self) {
        #[cfg(feature = "vt")]
        if let Some(claim) = &self.insertion {
            claim.withdraw();
        }
        self.owner.revoke();
    }
}

#[derive(Default)]
pub(super) struct Book {
    network: Option<crate::network::Network>,
    roots: HashMap<OperationId, Root>,
    binding: Option<StoreBinding>,
    below: HashMap<String, u64>,
    pub queue: Queue,
    pub targets: Targets,
    pub errors: HashMap<OperationId, super::FileError>,
}
impl Book {
    pub fn allowed(&self, stamp: Option<&Stamp>) -> bool {
        stamp.is_none_or(|s| {
            Some(s.binding) == self.binding
                && self.below.get(&s.network).is_none_or(|v| s.epoch.0 >= *v)
        })
    }
    pub fn admit(
        &mut self,
        root: OperationId,
        kind: Kind,
        stamp: Option<Stamp>,
    ) -> Result<Owner, Refusal> {
        if !self.allowed(stamp.as_ref()) {
            return Err(Refusal::Revoked);
        }
        let roots = &mut self.roots;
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
                stamp,
                owner: owner.clone(),
                #[cfg(feature = "vt")]
                insertion: None,
            },
        );
        Ok(owner)
    }

    /// Networks a cut would end something on. Reads the stamps that
    /// [Registry::interrupt_network] compares, of the same owners: where a
    /// row was first meant to go says nothing about a later retry. An
    /// attempt counts through its row, which ends before its root does.
    pub fn networks(&self) -> Vec<String> {
        let queued = self.queue.entries.iter().filter(|e| e.row.active());
        let open = self
            .roots
            .values()
            .filter(|r| r.kind != Kind::Attempt && r.owner.phase() == Phase::Open);
        let used: BTreeSet<_> = queued
            .map(|e| &e.stamp)
            .chain(open.map(|r| &r.stamp))
            .flatten()
            .filter(|s| Some(s.binding) == self.binding)
            .map(|s| s.network.clone())
            .collect();
        used.into_iter().collect()
    }

    // Queue cancellation and dial registration must agree before workers
    // observe revocation, even if their cancellation futures have not run.
    fn revoke(&self, id: OperationId, root: &Root) {
        if let Some(net) = &self.network {
            net.seal_holder(id);
        }
        root.revoke();
    }

    pub fn stop_matching(
        &mut self,
        cancel: bool,
        filter: impl Fn(&super::queue::Entry) -> bool,
    ) -> usize {
        let (count, ids) = self.queue.stop_matching(cancel, filter);
        for id in ids {
            if let Some(root) = self.roots.get(&id) {
                self.revoke(id, root);
            }
        }
        count
    }
}

/// Roots, admission fences and the queue share a single linearization point.
#[derive(Default)]
pub struct Registry {
    pub(super) book: Mutex<Book>,
    signal: watch::Sender<u64>,
}
impl Registry {
    /// The registry seals its roots in `network`, whose retirements in turn
    /// interrupt what this registry admitted.
    pub(crate) fn with_network(network: crate::network::Network) -> Arc<Self> {
        let files = Arc::new(Self {
            book: Mutex::new(Book {
                network: Some(network.clone()),
                ..Default::default()
            }),
            ..Default::default()
        });
        network.attach_files(&files);
        files
    }
    pub fn rebind(&self, binding: StoreBinding) {
        let mut b = self.book.lock().unwrap();
        if b.binding != Some(binding) {
            b.binding = Some(binding);
            b.below.clear();
        }
    }
    pub fn admit(
        &self,
        root: OperationId,
        kind: Kind,
        stamp: Option<Stamp>,
    ) -> Result<Owner, Refusal> {
        let mut b = self.book.lock().unwrap();
        let owner = b.admit(root, kind, stamp)?;
        // The queue's observers also see which networks have file work.
        self.notify();
        Ok(owner)
    }
    pub fn interrupt_network(&self, cut: &NetworkCut) -> usize {
        let mut b = self.book.lock().unwrap();
        if b.binding != Some(cut.binding) {
            return 0;
        }
        let below = b.below.entry(cut.network.clone()).or_default();
        if *below >= cut.below.0 {
            return 0;
        }
        *below = cut.below.0;
        let mut count = b.stop_matching(false, |e| cut.includes(e.stamp.as_ref()));
        for (&id, root) in &b.roots {
            if cut.includes(root.stamp.as_ref()) && root.owner.phase() == Phase::Open {
                b.revoke(id, root);
                count += 1;
            }
        }
        if count != 0 {
            self.notify()
        }
        count
    }
    pub fn notify(&self) {
        self.signal.send_modify(|v| *v += 1)
    }
    pub fn changes(&self) -> watch::Receiver<u64> {
        self.signal.subscribe()
    }
    pub fn running(&self, run: u64) -> bool {
        self.book.lock().unwrap().queue.live(run)
    }
    /// `downloads` is the URI prefix of entries in system downloads.
    pub fn start_queue(&self, downloads: &str) -> Option<u64> {
        let mut b = self.book.lock().unwrap();
        if b.queue.live(b.queue.run) {
            return None;
        }
        let run = b.queue.run + 1;
        b.queue = Queue {
            run,
            downloads: downloads.into(),
            ..Queue::default()
        };
        self.notify();
        Some(run)
    }
    pub fn enqueue(
        &self,
        run: u64,
        rows: Vec<(Row, Option<moke_ssh::SftpAttrs>)>,
        stamp: Option<Stamp>,
    ) -> Result<(), Refusal> {
        let mut b = self.book.lock().unwrap();
        if !b.queue.live(run) {
            return Err(Refusal::Revoked);
        }
        let mut ids: std::collections::HashSet<_> =
            b.queue.entries.iter().map(|e| e.row.id.as_str()).collect();
        if rows.iter().any(|(row, _)| !ids.insert(row.id.as_str())) {
            return Err(Refusal::Duplicate);
        }
        let valid = b.allowed(stamp.as_ref());
        for (row, approval) in rows {
            b.queue.add(row, stamp.clone(), approval, valid)
        }
        self.notify();
        Ok(())
    }
    pub fn retry(&self, run: u64, task: &str, restart: Option<u64>, stamp: Option<Stamp>) {
        let mut b = self.book.lock().unwrap();
        if b.queue.live(run) {
            let valid = b.allowed(stamp.as_ref());
            if b.queue.retry(task, restart, stamp, valid) {
                b.targets.forget(run, task);
            }
            self.notify();
        }
    }
    pub fn claim_task(&self, run: u64) -> Option<Job> {
        let mut b = self.book.lock().unwrap();
        if !b.queue.live(run)
            || b.roots.values().filter(|r| r.kind == Kind::Attempt).count() >= ATTEMPTS
        {
            return None;
        }
        b.queue.claim()
    }
    pub fn accept_attempt(
        &self,
        t: &Ticket,
        root: OperationId,
        stamp: Option<Stamp>,
    ) -> Result<Owner, Refusal> {
        use moke_domain::CheckpointState;
        let mut b = self.book.lock().unwrap();
        let e = b
            .queue
            .current(t)
            .filter(|e| e.root.is_none())
            .ok_or(Refusal::Revoked)?;
        if e.stamp != stamp || !b.allowed(stamp.as_ref()) {
            let error = e.row.changed();
            b.queue.settle(t, Err(error), None);
            self.notify();
            return Err(Refusal::Revoked);
        }
        let owner = b.admit(root, Kind::Attempt, stamp)?;
        b.queue.update(t, |e| {
            e.row.state = CheckpointState::Running;
            e.root = Some(root)
        });
        self.notify();
        Ok(owner)
    }
    /// Arm at most one insertion under the same lock as revocation.
    #[cfg(feature = "vt")]
    pub(crate) fn insertion(
        &self,
        root: OperationId,
    ) -> Option<std::sync::Arc<crate::session::AttachClaim>> {
        let mut book = self.book.lock().unwrap();
        let roots = &mut book.roots;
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
        self.book
            .lock()
            .unwrap()
            .roots
            .get(&root)
            .map(|r| r.owner.phase())
    }
    /// Whether `root` is admitted and not yet revoked.
    pub fn live(&self, root: OperationId) -> bool {
        self.lookup(root) == Some(Phase::Open)
    }
    /// Revokes `root`. Its workers keep their quota until they exit.
    pub fn cancel(&self, root: OperationId) -> Option<Phase> {
        self.cancel_after(root, || {})
    }
    pub(crate) fn cancel_after(&self, root: OperationId, seal: impl FnOnce()) -> Option<Phase> {
        let book = self.book.lock().unwrap();
        let roots = &book.roots;
        let entry = roots.get(&root)?;
        if book.network.is_none() {
            seal();
        }
        book.revoke(root, entry);
        self.notify();
        Some(entry.owner.phase())
    }
    /// Waits until `root` is reclaimed, then forgets it and returns its
    /// quota. `false` for an unknown root.
    pub async fn drain(&self, root: OperationId) -> bool {
        let Some(owner) = self
            .book
            .lock()
            .unwrap()
            .roots
            .get(&root)
            .map(|r| r.owner.clone())
        else {
            return false;
        };
        owner.reclaimed().await;
        let removed = self.book.lock().unwrap().roots.remove(&root).is_some();
        self.notify();
        removed
    }
    pub fn len(&self) -> usize {
        self.book.lock().unwrap().roots.len()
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
        let owner = files.admit(root(1), Kind::Page, None).unwrap();
        let worker = owner.enter().unwrap();
        assert_eq!(
            files.admit(root(1), Kind::Page, None).err(),
            Some(Refusal::Duplicate)
        );
        // The application finds it by root, revokes it and drains it.
        assert_eq!(files.lookup(root(1)), Some(Phase::Open));
        assert_eq!(files.cancel(root(1)), Some(Phase::Revoked));
        assert!(!files.live(root(1)));
        let drain = files.drain(root(1));
        tokio::pin!(drain);
        assert!(futures_poll(&mut drain).is_none());
        // Still counted until its worker exits.
        for serial in 2..5 {
            files.admit(root(serial), Kind::Page, None).unwrap();
        }
        assert_eq!(
            files.admit(root(5), Kind::Page, None).err(),
            Some(Refusal::Busy)
        );
        drop(worker);
        assert!(drain.await);
        assert_eq!(files.lookup(root(1)), None);
        assert!(!files.drain(root(1)).await);
        files.admit(root(5), Kind::Page, None).unwrap();

        // Attempts and attachments have their own quotas.
        files.admit(root(10), Kind::Attempt, None).unwrap();
        files.admit(root(11), Kind::Attempt, None).unwrap();
        assert_eq!(
            files.admit(root(12), Kind::Attempt, None).err(),
            Some(Refusal::Busy)
        );
        let session = Some(root(99));
        files
            .admit(root(20), Kind::Attachment { session }, None)
            .unwrap();
        assert_eq!(
            files
                .admit(root(21), Kind::Attachment { session }, None)
                .err(),
            Some(Refusal::Busy)
        );
        for serial in 22..25 {
            files
                .admit(root(serial), Kind::Attachment { session: None }, None)
                .unwrap();
        }
        assert_eq!(
            files
                .admit(
                    root(25),
                    Kind::Attachment {
                        session: Some(root(98))
                    },
                    None
                )
                .err(),
            Some(Refusal::Busy)
        );
        // Once every root is drained, nothing is left.
        let all: Vec<_> = files.book.lock().unwrap().roots.keys().copied().collect();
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
