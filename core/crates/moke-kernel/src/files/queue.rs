// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Transfer decisions. Only the current attempt may publish a result.
use super::registry::Stamp;
use crate::control::OperationId;
use moke_domain::{
    CheckpointState as State, TransferDestination, TransferResult, TransferSource, remote_parent,
};
use moke_ssh::SftpAttrs;
use std::{
    collections::{HashSet, VecDeque},
    time::Duration,
};

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Failure {
    Text(String),
    Interrupted,
    Destination { upload: bool, missing: bool },
    Result(TransferResult),
}

#[derive(Clone, Debug)]
pub struct Row {
    pub id: String,
    pub host: String,
    pub label: String,
    pub upload: bool,
    pub path: String,
    pub name: String,
    pub uri: String,
    pub tree: String,
    /// Directory used at creation. Empty means system downloads, absent means unknown.
    pub actual_tree: Option<String>,
    pub total: Option<i64>,
    pub done: i64,
    pub state: State,
    pub error: Option<Failure>,
    pub size: Option<i64>,
    pub modified: Option<i64>,
    pub verified: bool,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub append: bool,
    pub created: i64,
    pub destination: Option<TransferDestination>,
    pub restart: Option<u64>,
}
impl Row {
    pub fn active(&self) -> bool {
        matches!(self.state, State::Queued | State::Running)
    }
    fn compatible_source(&self, other: &Self) -> bool {
        let size = self.size.or(self.total);
        let other_size = other.size.or(other.total);
        size.zip(other_size).is_none_or(|(a, b)| a == b)
            && self
                .modified
                .zip(other.modified)
                .is_none_or(|(a, b)| a == b)
    }
    pub fn changed(&self) -> Failure {
        Failure::Destination {
            upload: self.upload,
            missing: self.destination.is_none(),
        }
    }
    fn reset(&mut self) {
        self.done = 0;
        self.total = None;
        self.size = None;
        self.modified = None;
        self.uid = None;
        self.gid = None;
        self.verified = false;
        self.append = true;
        if !self.upload {
            self.uri.clear();
            self.actual_tree = None;
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Ticket {
    pub run: u64,
    pub task: String,
    pub attempt: u64,
}

#[derive(Clone)]
pub struct Job {
    pub ticket: Ticket,
    pub stamp: Option<Stamp>,
    pub row: Row,
    pub saved: Option<TransferSource>,
    pub replace: Option<SftpAttrs>,
    pub restart: bool,
}

pub struct Entry {
    pub row: Row,
    pub stamp: Option<Stamp>,
    pub ticket: Option<Ticket>,
    pub root: Option<OperationId>,
    pub saved: Option<TransferSource>,
    approval: Option<SftpAttrs>,
    restart: bool,
    confirmed: i64,
    last: Option<Duration>,
}
impl Entry {
    fn new(row: Row, stamp: Option<Stamp>, approval: Option<SftpAttrs>) -> Self {
        Self {
            confirmed: row.done,
            row,
            stamp,
            approval,
            ticket: None,
            root: None,
            saved: None,
            restart: false,
            last: None,
        }
    }
    fn end(&mut self, state: State, error: Option<Failure>) {
        self.row.state = state;
        self.row.error = error;
        self.row.done = self.confirmed;
        self.row.restart = None;
        self.approval = None;
        self.restart = false;
        self.ticket = None;
        self.root = None;
        self.stamp = None;
        self.last = None;
    }
    pub fn interrupt(&mut self) {
        self.end(State::Failed, Some(Failure::Interrupted));
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Storage {
    #[default]
    Loading,
    ReadFailed,
    Ready(u64),
    Pending {
        seq: u64,
        io: bool,
    },
}
#[derive(Clone, Debug)]
pub struct Completion {
    pub sequence: u64,
    pub host: String,
    pub directory: String,
}
#[derive(Default)]
pub struct Queue {
    pub run: u64,
    pub stopped: bool,
    pub entries: Vec<Entry>,
    pub storage: Storage,
    pub discarded: Option<u64>,
    pub reset: bool,
    pub seq: u64,
    pub retry_storage: u64,
    pub completions: VecDeque<Completion>,
    pub completed: u64,
    pub(super) serial: u64,
}
impl Queue {
    pub fn live(&self, run: u64) -> bool {
        run != 0 && self.run == run && !self.stopped
    }
    pub fn add(
        &mut self,
        mut row: Row,
        stamp: Option<Stamp>,
        approval: Option<SftpAttrs>,
        valid: bool,
    ) {
        // The provider assigns a URI after admission. Match the requested
        // directory until creation reports where the file was actually placed.
        if !row.upload
            && row.destination.is_some()
            && self.entries.iter().any(|entry| {
                let other = &entry.row;
                !other.upload
                    && other.active()
                    && entry.stamp == stamp
                    && other.host == row.host
                    && other.destination == row.destination
                    && other.path == row.path
                    && other.compatible_source(&row)
                    && other.name == row.name
                    && other.actual_tree.as_ref().unwrap_or(&other.tree) == &row.tree
            })
        {
            return;
        }
        row.state = State::Queued;
        row.error = None;
        row.restart = None;
        let mut entry = Entry::new(row, stamp, approval);
        if !valid {
            entry.interrupt()
        }
        self.entries.push(entry);
        self.seq += 1;
    }
    /// True only when an approved restart begins a new source version.
    pub fn retry(
        &mut self,
        id: &str,
        restart: Option<u64>,
        stamp: Option<Stamp>,
        valid: bool,
    ) -> bool {
        let Some(e) = self.entries.iter_mut().find(|e| e.row.id == id) else {
            return false;
        };
        if !matches!(e.row.state, State::Failed | State::Cancelled) || e.row.restart != restart {
            return false;
        }
        if !valid {
            e.interrupt()
        } else {
            if restart.is_some() {
                e.row.reset();
                e.confirmed = 0;
                e.saved = None;
                e.restart = true
            } else {
                e.approval = None;
            }
            e.row.state = State::Queued;
            e.row.error = None;
            e.row.restart = None;
            e.stamp = stamp;
        }
        self.seq += 1;
        valid && restart.is_some()
    }
    pub fn claim(&mut self) -> Option<Job> {
        if self.stopped || self.entries.iter().any(|e| e.ticket.is_some()) {
            return None;
        }
        let e = self
            .entries
            .iter_mut()
            .find(|e| e.row.state == State::Queued)?;
        self.serial += 1;
        let ticket = Ticket {
            run: self.run,
            task: e.row.id.clone(),
            attempt: self.serial,
        };
        e.ticket = Some(ticket.clone());
        Some(Job {
            ticket,
            row: e.row.clone(),
            stamp: e.stamp.clone(),
            saved: e.saved.clone(),
            replace: e.approval.take(),
            restart: e.restart,
        })
    }
    pub fn current(&self, t: &Ticket) -> Option<&Entry> {
        self.entries.iter().find(|e| e.ticket.as_ref() == Some(t))
    }
    pub fn update(&mut self, t: &Ticket, edit: impl FnOnce(&mut Entry)) -> bool {
        let Some(e) = self
            .entries
            .iter_mut()
            .find(|e| e.ticket.as_ref() == Some(t))
        else {
            return false;
        };
        edit(e);
        self.seq += 1;
        true
    }
    pub fn progress(&mut self, t: &Ticket, done: i64, now: Duration) -> bool {
        let Some(e) = self
            .entries
            .iter_mut()
            .find(|e| e.ticket.as_ref() == Some(t))
        else {
            return false;
        };
        if e.row.state != State::Running {
            return false;
        }
        e.confirmed = done;
        if e.last
            .is_some_and(|at| now.saturating_sub(at) < Duration::from_millis(250))
            && done - e.row.done < 1_000_000
        {
            return false;
        }
        e.last = Some(now);
        e.row.done = done;
        self.seq += 1;
        true
    }
    pub fn settle(
        &mut self,
        t: &Ticket,
        result: Result<i64, Failure>,
        observed: Option<SftpAttrs>,
    ) -> bool {
        let mut complete = None;
        let ok = self.update(t, |e| match result {
            Ok(pos) => {
                e.confirmed = pos;
                e.end(State::Done, None);
                if e.row.upload {
                    complete = Some((e.row.host.clone(), remote_parent(&e.row.path)));
                    e.row.destination = None;
                    e.saved = None;
                }
            }
            Err(err) => {
                let confirm = matches!(err, Failure::Result(TransferResult::NeedsConfirmation));
                e.end(State::Failed, Some(err));
                if confirm {
                    e.row.restart = Some(t.attempt);
                    e.approval = observed;
                }
            }
        });
        if let Some((host, directory)) = complete {
            self.completed += 1;
            self.completions.push_back(Completion {
                sequence: self.completed,
                host,
                directory,
            });
            while self.completions.len() > 64
                || self
                    .completions
                    .iter()
                    .map(|e| e.host.len() + e.directory.len() + 8)
                    .sum::<usize>()
                    > 65536
            {
                self.completions.pop_front();
            }
        }
        ok
    }
    /// A returned root must be revoked under the same admission lock.
    pub fn stop_matching(
        &mut self,
        cancel: bool,
        match_entry: impl Fn(&Entry) -> bool,
    ) -> (usize, Vec<OperationId>) {
        let mut roots = Vec::new();
        let mut count = 0;
        for e in &mut self.entries {
            if e.row.active() && match_entry(e) {
                if let Some(root) = e.root {
                    roots.push(root)
                }
                if cancel {
                    e.end(State::Cancelled, None)
                } else {
                    e.interrupt()
                }
                count += 1;
            }
        }
        if count > 0 {
            self.seq += 1
        }
        (count, roots)
    }
    pub fn restore(&mut self, run: u64, rows: Vec<Row>, discarded: Option<u64>, reset: bool) {
        if !self.live(run) || !matches!(self.storage, Storage::Loading | Storage::ReadFailed) {
            return;
        }
        let mut dirty = reset || discarded.is_some();
        let mut older = Vec::new();
        let mut ids: HashSet<_> = self.entries.iter().map(|e| e.row.id.clone()).collect();
        for mut row in rows {
            if row.upload
                || matches!(row.state, State::Done | State::Cancelled)
                || !ids.insert(row.id.clone())
            {
                dirty = true;
                continue;
            }
            if row.active() {
                row.state = State::Failed;
                row.error = Some(Failure::Interrupted);
                dirty = true;
            }
            row.restart = None;
            older.push(Entry::new(row, None, None));
        }
        older.append(&mut self.entries);
        self.entries = older;
        self.storage = Storage::Ready(0);
        self.discarded = discarded;
        self.reset = reset;
        if dirty {
            self.seq += 1
        }
    }
    pub fn checkpoint(&self) -> Option<(u64, Vec<Row>)> {
        if self.stopped
            || match self.storage {
                Storage::Loading | Storage::ReadFailed => true,
                Storage::Ready(seq) => seq == self.seq,
                Storage::Pending { .. } => false,
            }
        {
            return None;
        }
        Some((
            self.seq,
            self.entries
                .iter()
                .filter(|e| !e.row.upload && !matches!(e.row.state, State::Done | State::Cancelled))
                .map(|e| {
                    let mut row = e.row.clone();
                    row.done = e.confirmed;
                    row.restart = None;
                    row
                })
                .collect(),
        ))
    }
    pub fn saved(&mut self, run: u64, seq: u64, result: Result<(), bool>) {
        if self.live(run) && seq <= self.seq && !matches!(self.storage,Storage::Ready(n) if n>=seq)
        {
            self.storage = match result {
                Ok(()) => Storage::Ready(seq),
                Err(io) => Storage::Pending { seq, io },
            };
        }
    }
}

#[derive(Clone, Debug)]
pub enum Command {
    Cancel { id: String },
    Interrupt,
    Remove { id: String },
    Clear,
    RetryStorage,
}
#[derive(Clone, Debug)]
pub struct Snapshot {
    pub revision: u64,
    pub storage: Storage,
    pub rows: Vec<Row>,
    pub discarded: Option<u64>,
    pub reset: bool,
    pub completed: u64,
    pub events: Vec<Completion>,
}
impl super::Registry {
    pub fn snapshot(&self, run: u64) -> Option<Snapshot> {
        let b = self.book.lock().unwrap();
        let q = &b.queue;
        if !q.live(run) {
            return None;
        }
        Some(Snapshot {
            revision: *self.changes().borrow(),
            storage: q.storage,
            rows: q.entries.iter().map(|e| e.row.clone()).collect(),
            completed: q.completed,
            events: q.completions.iter().cloned().collect(),
            discarded: q.discarded,
            reset: q.reset,
        })
    }
    pub fn command(&self, run: u64, command: Command) {
        let mut b = self.book.lock().unwrap();
        if !b.queue.live(run) {
            return;
        }
        match command {
            Command::RetryStorage => b.queue.retry_storage += 1,
            Command::Cancel { id } => {
                b.stop_matching(true, |e| e.row.id == id);
            }
            Command::Interrupt => {
                b.stop_matching(false, |_| true);
            }
            Command::Remove { .. } | Command::Clear => {
                if let Command::Remove { id } = &command {
                    b.stop_matching(true, |e| &e.row.id == id);
                }
                let mut removed = Vec::new();
                b.queue.entries.retain(|e| {
                    let remove = match &command {
                        Command::Remove { id } => &e.row.id == id,
                        _ => matches!(e.row.state, State::Cancelled | State::Done),
                    };
                    if remove {
                        removed.push(e.row.id.clone())
                    }
                    !remove
                });
                if !removed.is_empty() {
                    b.queue.seq += 1;
                }
                for id in removed {
                    b.targets.forget(run, &id)
                }
            }
        }
        self.notify();
    }
    pub fn stop_queue(&self, run: u64) {
        let mut b = self.book.lock().unwrap();
        if b.queue.live(run) {
            b.stop_matching(false, |_| true);
            b.queue.stopped = true;
            self.notify();
        }
    }
}

#[cfg(test)]
pub(super) fn row(id: &str) -> Row {
    Row {
        id: id.into(),
        host: "host".into(),
        label: String::new(),
        upload: false,
        path: "/item".into(),
        name: "item".into(),
        uri: String::new(),
        tree: String::new(),
        actual_tree: None,
        total: None,
        done: 0,
        state: State::Queued,
        error: None,
        size: None,
        modified: None,
        verified: false,
        uid: None,
        gid: None,
        append: true,
        created: 0,
        destination: None,
        restart: None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        files::{
            Registry,
            registry::{Kind, NetworkCut, Refusal},
        },
        identity::SessionNetworkEpoch as Epoch,
    };
    fn op(serial: u64) -> OperationId {
        OperationId {
            instance: 1,
            serial,
        }
    }
    fn stamp(network: &str) -> Option<Stamp> {
        Some(Stamp {
            binding: op(1),
            network: network.into(),
            epoch: Epoch(0),
        })
    }

    #[test]
    fn only_active_downloads_with_the_same_route_path_and_directory_coalesce() {
        use moke_domain::{RouteEndpoint, transfer_destination};
        let mut q = Queue::default();
        let mut item = row("first");
        item.destination = Some(transfer_destination(
            RouteEndpoint {
                address: "server".into(),
                port: 22,
                username: String::new(),
            },
            None,
            None,
        ));
        q.add(item.clone(), None, None, true);
        item.id = "next".into();
        q.add(item.clone(), None, None, true);
        assert_eq!(q.entries.len(), 1);
        q.entries[0].row.state = State::Running;
        q.entries[0].row.uri = "document".into();
        q.add(item.clone(), None, None, true);
        assert_eq!(q.entries.len(), 1);
        let mut changed = item.clone();
        changed.destination.as_mut().unwrap().endpoint.port += 1;
        q.add(changed, None, None, true);
        for other in [
            Row {
                host: "other".into(),
                ..item.clone()
            },
            Row {
                path: "/other/item".into(),
                ..item.clone()
            },
            Row {
                tree: "other".into(),
                ..item.clone()
            },
            Row {
                upload: true,
                ..item.clone()
            },
        ] {
            q.add(other, None, None, true);
        }
        assert_eq!(q.entries.len(), 6);
        q.entries[0].interrupt();
        q.add(item, None, None, true);
        assert_eq!(q.entries.len(), 7);
    }

    #[test]
    fn queued_downloads_keep_conflicting_source_versions_and_network_stamps() {
        use moke_domain::{RouteEndpoint, transfer_destination};
        let mut item = row("first");
        item.destination = Some(transfer_destination(
            RouteEndpoint {
                address: "server".into(),
                port: 22,
                username: String::new(),
            },
            None,
            None,
        ));
        item.total = Some(4);
        item.size = Some(4);
        item.modified = Some(100);
        let network = stamp("net").unwrap();
        for (size, modified, epoch, binding, distinct) in [
            (Some(4), Some(100), 0, 1, false),
            (None, None, 0, 1, false),
            (Some(8), Some(100), 0, 1, true),
            (Some(4), Some(101), 0, 1, true),
            (Some(4), Some(100), 1, 1, true),
            (Some(4), Some(100), 0, 2, true),
        ] {
            let mut q = Queue::default();
            q.add(row("busy"), None, None, true);
            assert_eq!(q.claim().unwrap().row.id, "busy");
            q.add(item.clone(), Some(network.clone()), None, true);
            let mut next = item.clone();
            next.id = "next".into();
            next.size = size;
            next.total = size;
            next.modified = modified;
            let mut current = network.clone();
            current.epoch = Epoch(epoch);
            current.binding = op(binding);
            q.add(next, Some(current), None, true);
            assert_eq!(q.entries[1].row.id, "first");
            assert_eq!(
                q.entries.len(),
                2 + usize::from(distinct),
                "size {size:?}, mtime {modified:?}, epoch {epoch}, binding {binding}"
            );
        }
    }

    #[test]
    fn checkpoints_wait_for_the_first_read_and_stay_within_their_round() {
        let mut q = Queue {
            run: 2,
            storage: Storage::ReadFailed,
            ..Default::default()
        };
        q.add(row("new"), None, None, true);
        assert!(q.checkpoint().is_none());
        q.restore(1, vec![], None, false);
        assert!(q.checkpoint().is_none());
        q.restore(2, vec![row("old")], None, false);
        let (seq, rows) = q.checkpoint().unwrap();
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0].error, Some(Failure::Interrupted));
        q.saved(2, seq, Err(true));
        q.add(row("later"), None, None, true);
        let (next, rows) = q.checkpoint().unwrap();
        assert_eq!(rows.len(), 3);
        assert!(next > seq);
        q.saved(1, next, Ok(()));
        assert!(q.checkpoint().is_some());
        q.saved(2, next, Ok(()));
        q.saved(2, seq, Err(false));
        assert!(q.checkpoint().is_none());
    }

    #[test]
    fn a_late_attempt_cannot_change_its_successor() {
        let r = Registry::default();
        let run = r.start_queue().unwrap();
        r.enqueue(run, vec![(row("a"), None), (row("b"), None)], None)
            .unwrap();
        let first = r.claim_task(run).unwrap().ticket;
        let owner = r.accept_attempt(&first, op(2), None).unwrap();
        {
            let mut b = r.book.lock().unwrap();
            b.queue.progress(&first, 10, Duration::ZERO);
            assert!(!b.queue.progress(&first, 20, Duration::ZERO));
        }
        r.command(run, Command::Interrupt);
        assert_ne!(owner.phase(), crate::executor::Phase::Open);
        let rows = r.snapshot(run).unwrap().rows;
        assert!(rows.iter().all(|r| r.error == Some(Failure::Interrupted)));
        assert_eq!(rows[0].done, 20);
        r.retry(run, "a", None, None);
        let next = r.claim_task(run).unwrap().ticket;
        let mut b = r.book.lock().unwrap();
        b.queue.restore(run, vec![], None, false);
        assert_eq!(b.queue.checkpoint().unwrap().1[0].done, 20);
        assert!(!b.queue.progress(&first, 99, Duration::ZERO));
        assert!(!b.queue.settle(&first, Ok(200), None));
        assert!(!b.queue.settle(&first, Err(Failure::Interrupted), None));
        assert!(b.queue.settle(
            &next,
            Err(Failure::Result(TransferResult::NeedsConfirmation)),
            None
        ));
        b.queue.retry("a", Some(first.attempt), None, true);
        assert!(b.queue.claim().is_none());
        b.queue.retry("a", Some(next.attempt), None, true);
        assert_eq!(b.queue.claim().unwrap().row.done, 0);
        let pending = b.queue.checkpoint().unwrap().1[0].done;
        drop(b);
        r.command(run, Command::Interrupt);
        let interrupted = r.snapshot(run).unwrap().rows[0].done;
        assert_eq!((pending, interrupted), (0, 0));
    }

    #[test]
    fn network_cuts_are_fenced_at_admission_and_rebinding() {
        let cut = NetworkCut {
            binding: op(1),
            network: "a".into(),
            below: Epoch(2),
        };
        for running in [false, true] {
            for active in ["a", "b"] {
                let r = Registry::default();
                r.rebind(op(1));
                let run = r.start_queue().unwrap();
                r.enqueue(run, vec![(row("active"), None)], stamp(active))
                    .unwrap();
                let t = r.claim_task(run).unwrap().ticket;
                if running {
                    r.accept_attempt(&t, op(4), stamp(active)).unwrap();
                }
                for net in ["a", "b"] {
                    r.enqueue(run, vec![(row(net), None)], stamp(net)).unwrap();
                }
                r.admit(op(2), Kind::Page, stamp("a")).unwrap();
                r.admit(op(3), Kind::Attachment { session: None }, stamp("b"))
                    .unwrap();
                let mut fresh = stamp("a").unwrap();
                fresh.epoch = Epoch(2);
                r.admit(op(5), Kind::Page, Some(fresh)).unwrap();
                assert_eq!(r.interrupt_network(&cut), 2 + usize::from(active == "a"));
                assert_eq!(r.interrupt_network(&cut), 0);
                assert!(!r.live(op(2)));
                assert!(r.live(op(3)) && r.live(op(5)));
                if !running {
                    assert_eq!(
                        r.accept_attempt(&t, op(4), stamp(active)).is_ok(),
                        active == "b"
                    );
                }
                assert_eq!(r.live(op(4)), active == "b");
                r.enqueue(run, vec![(row("late"), None)], stamp("a"))
                    .unwrap();
                r.retry(run, "a", None, stamp("a"));
                let rows = r.snapshot(run).unwrap().rows;
                assert_eq!(rows[1].error, Some(Failure::Interrupted));
                assert!(rows[2].active());
                assert_eq!(rows[3].error, Some(Failure::Interrupted));
                r.rebind(op(1));
                assert_eq!(
                    r.admit(op(6), Kind::Page, stamp("a")).err(),
                    Some(Refusal::Revoked)
                );
                r.rebind(op(10));
                let mut new = stamp("a").unwrap();
                new.binding = op(10);
                r.admit(op(6), Kind::Page, Some(new)).unwrap();
                assert_eq!(r.interrupt_network(&cut), 0);
                assert!(r.live(op(6)));
                assert_eq!(
                    r.admit(op(7), Kind::Page, stamp("a")).err(),
                    Some(Refusal::Revoked)
                );
            }
        }
        let r = Registry::default();
        r.rebind(op(1));
        let run = r.start_queue().unwrap();
        r.enqueue(run, vec![(row("id"), None)], stamp("a")).unwrap();
        let ticket = r.claim_task(run).unwrap().ticket;
        assert!(r.accept_attempt(&ticket, op(2), stamp("b")).is_err());
        assert!(matches!(
            r.snapshot(run).unwrap().rows[0].error,
            Some(Failure::Destination { .. })
        ));
        assert!(r.is_empty());
    }
}
