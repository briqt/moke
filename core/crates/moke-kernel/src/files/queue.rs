// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Transfer decisions. Only the current attempt may publish a result.
use super::{registry::Stamp, targets::Key};
use crate::control::OperationId;
use moke_domain::{
    CheckpointState as State, TransferDestination, TransferDigest, TransferResult, TransferSource,
    remote_parent,
};
use moke_ssh::{HostKeys, SftpAttrs};
use std::{
    collections::{HashMap, HashSet, VecDeque},
    time::Duration,
};

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Failure {
    Text(String),
    Interrupted,
    Destination { upload: bool, missing: bool },
    /// Another machine was at the address. Nothing was read or written there.
    OtherServer,
    Result(TransferResult),
    /// The folder of an upload is not the one it was selected for.
    OtherFolder,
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
    /// Whether these are of the source as opened. A record from before this
    /// was kept does not say: they are good enough to go on from, together
    /// with the contents, but not to delete a file by.
    pub verified: Option<bool>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub append: bool,
    pub created: i64,
    pub destination: Option<TransferDestination>,
    /// The only server the task is for. A record from before this was kept
    /// has none, and takes the first one it reaches.
    pub server: Option<HostKeys>,
    /// Where the folder of an upload led when it was selected, or `None` if
    /// its server did not say. A download has none.
    pub folder: Option<String>,
    pub restart: Option<u64>,
    /// The file of a download as the task itself left it. `None` once
    /// something else may have written to it, or where that is not known.
    pub left: Option<Version>,
}
/// The length of a file and the time of its last change, in nanoseconds. If
/// either differs, something wrote to it. If both are the same, most likely
/// nothing did: a program may set the time back, and a file system may keep it
/// too coarsely to tell. So this never shows what the file contains.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Version {
    pub length: u64,
    pub modified: i64,
}
impl Version {
    /// Whether the file is still as it was, by what is found now. Some file
    /// systems keep the time in steps of 10 ms, 1 s or 2 s, and round it down
    /// only once the file was closed.
    pub fn holds(self, now: Self) -> bool {
        let rounded = [10_000_000, 1_000_000_000, 2_000_000_000]
            .iter()
            .any(|step| self.modified - self.modified.rem_euclid(*step) == now.modified);
        self.length == now.length && (self.modified == now.modified || rounded)
    }
}
impl Row {
    pub fn active(&self) -> bool {
        matches!(self.state, State::Queued | State::Running)
    }
    /// The length of the source as opened. A length from a directory listing
    /// is only a hint.
    fn source_length(&self) -> Option<i64> {
        self.size.filter(|_| self.verified == Some(true))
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
        self.verified = Some(false);
        self.append = true;
        if !self.upload {
            self.uri.clear();
            self.actual_tree = None;
            self.left = None;
        }
    }
}

/// What removing a failed download does with its local file.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Leftover {
    /// The task created this entry in system downloads. Removal may delete it.
    Owned,
    /// A partial file may remain, but deleting it is not provably safe.
    Kept,
    /// The file is being deleted. The row takes no retry or removal.
    Deleting,
}

/// Only a failed download that created its own entry in system downloads
/// owns its file. Its URI is assigned by that creation alone, the collection
/// never reuses an entry ID, and an app can delete only entries it inserted.
/// A document in a selected tree may be named by path, so a later file could
/// take its place. Without the length of the opened source, nothing can show
/// that the file is incomplete, and without what the task left, nothing can
/// show that it is still that.
pub fn leftover(row: &Row, downloads: &str) -> Option<Leftover> {
    if row.upload || row.state != State::Failed || row.uri.is_empty() {
        return None;
    }
    let entry = row
        .uri
        .strip_prefix(downloads)
        .filter(|id| !downloads.is_empty() && !id.is_empty());
    let owned = entry.is_some_and(|id| id.bytes().all(|b| b.is_ascii_digit()))
        && row.actual_tree.as_deref().is_none_or(str::is_empty)
        && row
            .source_length()
            .zip(row.left)
            .is_some_and(|(total, left)| i64::try_from(left.length).is_ok_and(|n| n < total));
    Some(if owned {
        Leftover::Owned
    } else {
        Leftover::Kept
    })
}

/// What became of a file whose deletion was registered.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Removal {
    /// It no longer exists.
    Gone,
    /// It is no longer as the task left it, so it was not deleted.
    Changed,
    /// It cannot be measured, or it is still there after a deletion.
    Stuck,
    /// The host certainly did not try to delete it, and never will.
    NotRun,
}

/// A registered deletion. It holds the file like an attempt does, so no
/// attempt of this or a later run opens the file before it settles.
#[derive(Debug)]
pub struct Discard {
    ticket: Ticket,
    pub uri: String,
    /// The file as the task left it. Only that may be deleted.
    pub left: Version,
}

/// How a request to delete a failed download's file and remove its row ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Discarded {
    /// The file is gone and the row was removed.
    Deleted,
    /// The file was changed since. It stays and the row was removed.
    Kept,
    /// The file was not deleted. The row stays.
    Failed,
    /// The row did not own a file at the time. Nothing changed.
    Unchanged,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Ticket {
    pub run: u64,
    pub task: String,
    pub attempt: u64,
}

/// What the server confirmed of an upload, from its start. The size and time
/// of a source that its provider streams do not show that it still holds that.
#[derive(Clone, Default)]
pub struct Sent {
    len: i64,
    digest: TransferDigest,
    /// Some of it, or of what was not confirmed yet, came from a stream.
    pub streamed: bool,
}
impl Sent {
    pub fn push(&mut self, bytes: &[u8]) {
        self.digest.update(bytes);
        self.len += bytes.len() as i64;
    }
    pub fn length(&self) -> i64 {
        self.len
    }
    pub fn same(&self, other: &Self) -> bool {
        self.len == other.len && self.digest.clone().finish() == other.digest.clone().finish()
    }
    pub fn digest(self) -> [u8; 32] {
        self.digest.finish()
    }
}

#[derive(Clone)]
pub struct Job {
    pub ticket: Ticket,
    pub stamp: Option<Stamp>,
    pub row: Row,
    pub saved: Option<TransferSource>,
    pub sent: Sent,
    pub replace: Option<SftpAttrs>,
    pub restart: bool,
}

pub struct Entry {
    pub row: Row,
    pub stamp: Option<Stamp>,
    pub ticket: Option<Ticket>,
    pub root: Option<OperationId>,
    pub saved: Option<TransferSource>,
    pub sent: Sent,
    approval: Option<SftpAttrs>,
    restart: bool,
    confirmed: i64,
    last: Option<Duration>,
    /// Deleting the file. The row takes no retry or removal until that settles.
    discarding: bool,
    /// A file whose deletion failed. Later removals keep it.
    undeletable: Option<String>,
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
            sent: Sent::default(),
            restart: false,
            last: None,
            discarding: false,
            undeletable: None,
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
    /// The URI prefix of entries in system downloads.
    pub downloads: String,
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
        // Only what an earlier version recorded may go to a server nobody named.
        if row.server.is_none() {
            row.destination = None;
        }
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
                    && other.server == row.server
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
        if e.discarding
            || !matches!(e.row.state, State::Failed | State::Cancelled)
            || e.row.restart != restart
        {
            return false;
        }
        if !valid {
            e.interrupt()
        } else {
            if restart.is_some() {
                e.row.reset();
                e.confirmed = 0;
                e.saved = None;
                e.sent = Sent::default();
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
            sent: e.sent.clone(),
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
    /// What an attempt left in `uri`, once nothing of it can write there any
    /// more. The row may have been taken up again since, or lead elsewhere.
    /// A file that something else changed is never gone on with, also after
    /// the list was read again.
    pub fn leave(&mut self, t: &Ticket, uri: &str, left: Option<Version>, changed: bool) {
        if !self.live(t.run) || uri.is_empty() {
            return;
        }
        let same = |e: &&mut Entry| e.row.id == t.task && e.row.uri == uri;
        if let Some(e) = self.entries.iter_mut().find(same) {
            let left = left.filter(|_| e.row.state != State::Done && !changed);
            if e.row.left != left || changed {
                e.row.left = left;
                if changed {
                    e.row.verified = Some(false);
                }
                self.seq += 1;
            }
        }
    }
    pub fn progress(&mut self, t: &Ticket, done: i64, now: Duration) -> bool {
        self.advance(t, done, None, now)
    }
    /// The server confirmed all of `sent`, and nothing else is known of it.
    pub fn confirm(&mut self, t: &Ticket, sent: Sent, now: Duration) -> bool {
        self.advance(t, sent.len, Some(sent), now)
    }
    fn advance(&mut self, t: &Ticket, done: i64, sent: Option<Sent>, now: Duration) -> bool {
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
        if let Some(sent) = sent {
            e.sent = sent;
        }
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
    /// Rows whose removal concerns a local file. Another row naming the same
    /// URI, or a failed deletion, leaves the file in place.
    pub fn leftovers(&self) -> HashMap<String, Leftover> {
        let mut named = HashMap::<&str, usize>::new();
        for e in self.entries.iter().filter(|e| !e.row.uri.is_empty()) {
            *named.entry(&e.row.uri).or_default() += 1;
        }
        self.entries
            .iter()
            .filter_map(|e| {
                let mut kind = leftover(&e.row, &self.downloads)?;
                if e.discarding {
                    kind = Leftover::Deleting;
                } else if named[e.row.uri.as_str()] > 1
                    || e.undeletable.as_ref() == Some(&e.row.uri)
                {
                    kind = Leftover::Kept;
                }
                Some((e.row.id.clone(), kind))
            })
            .collect()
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
    /// By row ID, for rows whose removal concerns a local file.
    pub leftovers: HashMap<String, Leftover>,
    pub discarded: Option<u64>,
    pub reset: bool,
    pub completed: u64,
    pub events: Vec<Completion>,
    /// Networks on which a retirement would end file work now.
    pub networks: Vec<String>,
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
            leftovers: q.leftovers(),
            completed: q.completed,
            events: q.completions.iter().cloned().collect(),
            discarded: q.discarded,
            reset: q.reset,
            networks: b.networks(),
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
                        Command::Remove { id } => &e.row.id == id && !e.discarding,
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
    /// Register the deletion of the file a failed download created. The row
    /// stays, taking no retry or removal, until [Self::settle_discard].
    pub fn begin_discard(&self, run: u64, id: &str) -> Result<Discard, Discarded> {
        let mut b = self.book.lock().unwrap();
        let b = &mut *b;
        if !b.queue.live(run) || b.queue.leftovers().get(id) != Some(&Leftover::Owned) {
            return Err(Discarded::Unchanged);
        }
        let Some(e) = b.queue.entries.iter_mut().find(|e| e.row.id == id) else {
            return Err(Discarded::Unchanged);
        };
        let Some(left) = e.row.left else {
            return Err(Discarded::Unchanged);
        };
        b.queue.serial += 1;
        let discard = Discard {
            ticket: Ticket {
                run,
                task: id.into(),
                attempt: b.queue.serial,
            },
            uri: e.row.uri.clone(),
            left,
        };
        // A failed attempt holds its file until every descriptor has closed.
        let key = Key::Local(discard.uri.clone());
        if b.targets.claim(&key, &discard.ticket).is_err() {
            return Err(Discarded::Failed);
        }
        e.discarding = true;
        self.notify();
        Ok(discard)
    }
    /// End a registered deletion once nothing can delete the file any more.
    /// The row goes with its file, or when the file is another by now.
    /// Otherwise it stays, so no record is lost, and after a deletion that
    /// did not work later removals keep the file.
    pub fn settle_discard(&self, discard: Discard, removal: Removal) -> Discarded {
        let Ticket { run, task, .. } = &discard.ticket;
        let mut b = self.book.lock().unwrap();
        let b = &mut *b;
        b.targets.exit(&discard.ticket);
        let row = b
            .queue
            .entries
            .iter()
            .position(|e| e.discarding && e.row.id == *task)
            .filter(|_| b.queue.live(*run));
        let outcome = match removal {
            Removal::Gone => Discarded::Deleted,
            Removal::Changed => Discarded::Kept,
            Removal::Stuck | Removal::NotRun => Discarded::Failed,
        };
        if let Some(i) = row {
            if outcome == Discarded::Failed {
                let e = &mut b.queue.entries[i];
                e.discarding = false;
                if removal == Removal::Stuck {
                    e.undeletable = Some(discard.uri);
                }
            } else {
                b.queue.entries.remove(i);
                b.queue.seq += 1;
                b.targets.forget(*run, task);
            }
        }
        self.notify();
        outcome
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
pub(crate) fn row(id: &str) -> Row {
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
        verified: Some(false),
        uid: None,
        gid: None,
        append: true,
        created: 0,
        destination: None,
        server: Some(HostKeys {
            target: "first".into(),
            jump: None,
        }),
        folder: None,
        restart: None,
        left: None,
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
                server: Some(HostKeys {
                    target: "second".into(),
                    jump: None,
                }),
                ..item.clone()
            },
            Row {
                upload: true,
                ..item.clone()
            },
        ] {
            q.add(other, None, None, true);
        }
        assert_eq!(q.entries.len(), 7);
        q.entries[0].interrupt();
        q.add(item.clone(), None, None, true);
        assert_eq!(q.entries.len(), 8);
        // A new task has to say which server it is for, or it goes nowhere.
        item.server = None;
        for upload in [false, true] {
            let row = Row {
                upload,
                ..item.clone()
            };
            q.add(row, None, None, true);
            assert!(q.entries.last().unwrap().row.destination.is_none());
        }
        assert_eq!(q.entries.len(), 10);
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
        let run = r.start_queue("").unwrap();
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
    fn a_snapshot_names_exactly_the_networks_a_cut_would_hit() {
        let r = Registry::default();
        r.rebind(op(1));
        let run = r.start_queue("").unwrap();
        let used = || r.snapshot(run).unwrap().networks;
        let queue = |id: &str, upload, stamp| {
            let row = Row { upload, ..row(id) };
            r.enqueue(run, vec![(row, None)], stamp).unwrap()
        };
        // Running, waiting for its root behind it, and without a network.
        queue("running", true, stamp("running"));
        let first = r.claim_task(run).unwrap().ticket;
        r.accept_attempt(&first, op(2), stamp("running")).unwrap();
        queue("waiting", true, stamp("waiting"));
        queue("direct", false, None);
        assert_eq!(used(), ["running", "waiting"]);
        // Attachments and pages are not rows, so each has to announce itself.
        for (serial, kind) in [
            (3, Kind::Attachment { session: None }),
            (4, Kind::Page),
        ] {
            let before = r.snapshot(run).unwrap().revision;
            r.admit(op(serial), kind, stamp("root")).unwrap();
            assert_eq!(used(), ["root", "running", "waiting"], "{kind:?}");
            let admitted = r.snapshot(run).unwrap().revision;
            assert!(admitted > before, "{kind:?}");
            r.cancel(op(serial));
            assert_eq!(used(), ["running", "waiting"], "{kind:?}");
            assert!(r.snapshot(run).unwrap().revision > admitted, "{kind:?}");
        }
        r.admit(op(5), Kind::Attachment { session: None }, stamp("root"))
            .unwrap();

        // A retry takes the route of that moment, whatever the row was for.
        let mut moved = row("moved");
        moved.destination = Some(moke_domain::transfer_destination(
            moke_domain::RouteEndpoint {
                address: "peer".into(),
                port: 22,
                username: "u".into(),
            },
            None,
            None,
        ));
        moved.destination.as_mut().unwrap().network_id = Some("before".into());
        r.enqueue(run, vec![(moved, None)], stamp("before")).unwrap();
        r.command(run, Command::Cancel { id: "moved".into() });
        assert!(!used().contains(&"before".into()));
        r.retry(run, "moved", None, stamp("after"));
        assert_eq!(used(), ["after", "root", "running", "waiting"]);
        // A finished transfer is over although its root is still closing.
        r.book.lock().unwrap().queue.settle(&first, Ok(1), None);
        assert!(r.live(op(2)));
        assert_eq!(used(), ["after", "root", "waiting"]);

        for (left, network) in used().into_iter().rev().enumerate() {
            let cut = NetworkCut {
                binding: op(1),
                network: network.clone(),
                below: Epoch(1),
            };
            assert!(r.interrupt_network(&cut) > 0, "{network}");
            assert_eq!(used().len(), 2 - left, "{network}");
        }
        for unused in ["before", "root", "elsewhere"] {
            let cut = NetworkCut {
                binding: op(1),
                network: unused.into(),
                below: Epoch(2),
            };
            assert_eq!(r.interrupt_network(&cut), 0, "{unused}");
        }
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
                let run = r.start_queue("").unwrap();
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
        let run = r.start_queue("").unwrap();
        r.enqueue(run, vec![(row("id"), None)], stamp("a")).unwrap();
        let ticket = r.claim_task(run).unwrap().ticket;
        assert!(r.accept_attempt(&ticket, op(2), stamp("b")).is_err());
        assert!(matches!(
            r.snapshot(run).unwrap().rows[0].error,
            Some(Failure::Destination { .. })
        ));
        assert!(r.is_empty());
    }

    const DOWNLOADS: &str = "content://media/external/downloads/";
    fn failed(id: &str, uri: &str) -> Row {
        Row {
            state: State::Failed,
            uri: uri.into(),
            done: 2,
            total: Some(4),
            size: Some(4),
            verified: Some(true),
            left: Some(LEFT),
            ..row(id)
        }
    }
    const LEFT: Version = Version {
        length: 2,
        modified: 7,
    };
    fn restored(rows: Vec<Row>) -> (Registry, u64) {
        let r = Registry::default();
        let run = r.start_queue(DOWNLOADS).unwrap();
        r.book.lock().unwrap().queue.restore(run, rows, None, false);
        (r, run)
    }
    fn state(r: &Registry, run: u64, id: &str) -> Option<(State, Option<Leftover>)> {
        let s = r.snapshot(run).unwrap();
        let row = s.rows.iter().find(|row| row.id == id)?;
        Some((row.state, s.leftovers.get(id).copied()))
    }

    #[test]
    fn only_a_failed_download_that_created_its_entry_in_system_downloads_owns_its_file() {
        use Leftover::*;
        let entry = format!("{DOWNLOADS}1000003485");
        let tree = "content://com.android.externalstorage.documents/tree/primary%3AMoke/document/primary%3AMoke%2Fitem";
        let cases = [
            (failed("a", &entry), Some(Owned)),
            (
                Row {
                    actual_tree: Some(String::new()),
                    ..failed("a", &entry)
                },
                Some(Owned),
            ),
            (
                Row {
                    actual_tree: Some("selected".into()),
                    ..failed("a", &entry)
                },
                Some(Kept),
            ),
            (failed("a", tree), Some(Kept)),
            (failed("a", DOWNLOADS), Some(Kept)),
            (failed("a", &format!("{entry}/1")), Some(Kept)),
            (
                failed("a", "content://media/external/images/media/1"),
                Some(Kept),
            ),
            (failed("a", ""), None),
            // Only the length of the opened source counts, not a listed one.
            (
                Row {
                    size: None,
                    ..failed("a", &entry)
                },
                Some(Kept),
            ),
            (
                Row {
                    verified: Some(false),
                    ..failed("a", &entry)
                },
                Some(Kept),
            ),
            (
                Row {
                    verified: None,
                    ..failed("a", &entry)
                },
                Some(Kept),
            ),
            // Nobody knows who wrote to it last, or it has all of the bytes.
            (
                Row {
                    left: None,
                    ..failed("a", &entry)
                },
                Some(Kept),
            ),
            (
                Row {
                    left: Some(Version { length: 4, ..LEFT }),
                    ..failed("a", &entry)
                },
                Some(Kept),
            ),
            (
                Row {
                    upload: true,
                    ..failed("a", &entry)
                },
                None,
            ),
        ];
        for (row, expected) in cases {
            assert_eq!(leftover(&row, DOWNLOADS), expected, "{row:?}");
        }
        for other in [State::Queued, State::Running, State::Done, State::Cancelled] {
            let row = Row {
                state: other,
                ..failed("a", &entry)
            };
            assert_eq!(leftover(&row, DOWNLOADS), None);
        }
        assert_eq!(leftover(&failed("a", &entry), ""), Some(Kept));
    }

    #[test]
    fn a_file_is_as_it_was_if_its_time_was_only_rounded_down() {
        const MS: i64 = 1_000_000;
        let at = |modified| Version {
            length: 2,
            modified,
        };
        let left = at(5_000 * MS + 123_456);
        for (now, holds) in [
            (left, true),
            (at(5_000 * MS), true),
            (at(4_000 * MS), true),
            // Neither what a file system makes of it, nor that far, nor later.
            (at(4_990 * MS), false),
            (at(3_000 * MS), false),
            (at(2_000 * MS), false),
            (at(5_010 * MS), false),
            (at(left.modified + 1), false),
            (Version { length: 3, ..left }, false),
        ] {
            assert_eq!(left.holds(now), holds, "{now:?}");
        }
    }

    #[test]
    fn what_an_attempt_left_belongs_to_its_file_alone() {
        let uri = format!("{DOWNLOADS}1");
        let mut unknown = failed("a", &uri);
        unknown.left = None;
        let (r, run) = restored(vec![unknown]);
        let mut b = r.book.lock().unwrap();
        let q = &mut b.queue;
        let ticket = |run| Ticket {
            run,
            task: "a".into(),
            attempt: 1,
        };
        // Another run, or a row that was begun anew since.
        q.leave(&ticket(run + 1), &uri, Some(LEFT), false);
        q.leave(&ticket(run), &format!("{DOWNLOADS}2"), Some(LEFT), false);
        assert_eq!((q.entries[0].row.left, q.seq), (None, 0));
        q.leave(&ticket(run), &uri, Some(LEFT), false);
        assert_eq!((q.entries[0].row.left, q.seq), (Some(LEFT), 1));
        // It is stored only when it changed, and not for a finished one.
        q.leave(&ticket(run), &uri, Some(LEFT), false);
        assert_eq!(q.seq, 1);
        q.entries[0].row.state = State::Done;
        q.leave(&ticket(run), &uri, Some(LEFT), false);
        assert_eq!((q.entries[0].row.left, q.seq), (None, 2));
        // One that something else changed is neither deleted nor gone on with.
        q.entries[0].row.state = State::Failed;
        q.leave(&ticket(run), &uri, Some(LEFT), true);
        assert_eq!((q.entries[0].row.left, q.seq), (None, 3));
        assert_eq!(q.entries[0].row.verified, Some(false));
        q.entries[0].row.left = Some(LEFT);
        q.entries[0].row.reset();
        assert_eq!(q.entries[0].row.left, None);
    }

    #[test]
    fn a_row_is_held_while_its_file_is_deleted_and_leaves_only_with_an_outcome() {
        let owned = format!("{DOWNLOADS}1");
        for (removal, outcome, left) in [
            (Removal::Gone, Discarded::Deleted, None),
            (Removal::Changed, Discarded::Kept, None),
            // Later removals keep the file instead of asking again.
            (Removal::Stuck, Discarded::Failed, Some(Leftover::Kept)),
            (Removal::NotRun, Discarded::Failed, Some(Leftover::Owned)),
        ] {
            let (r, run) = restored(vec![failed("a", &owned)]);
            let before = r.book.lock().unwrap().queue.seq;
            let discard = r.begin_discard(run, "a").unwrap();
            assert_eq!((&discard.uri, discard.left), (&owned, LEFT));
            r.retry(run, "a", None, None);
            r.command(run, Command::Remove { id: "a".into() });
            assert_eq!(
                state(&r, run, "a"),
                Some((State::Failed, Some(Leftover::Deleting)))
            );
            assert_eq!(r.begin_discard(run, "a").unwrap_err(), Discarded::Unchanged);
            assert_eq!(r.settle_discard(discard, removal), outcome);
            assert_eq!(
                state(&r, run, "a"),
                left.map(|kind| (State::Failed, Some(kind)))
            );
            assert_eq!(
                r.book.lock().unwrap().queue.seq > before,
                left.is_none(),
                "{removal:?}"
            );
            if left.is_some() {
                assert_eq!(
                    r.begin_discard(run, "a").is_ok(),
                    left == Some(Leftover::Owned)
                );
            }
        }
        let (r, run) = restored(vec![]);
        assert_eq!(
            r.begin_discard(run, "missing").unwrap_err(),
            Discarded::Unchanged
        );
    }

    #[test]
    fn a_network_cut_does_not_end_or_name_a_deletion() {
        let r = Registry::default();
        r.rebind(op(1));
        let run = r.start_queue(DOWNLOADS).unwrap();
        let used = || r.snapshot(run).unwrap().networks;
        // It ran on the network and failed there, then its file is deleted.
        let mut row = failed("a", &format!("{DOWNLOADS}1"));
        row.destination = Some(TransferDestination {
            network_id: Some("a".into()),
            ..moke_domain::transfer_destination(
                moke_domain::RouteEndpoint {
                    address: "peer".into(),
                    port: 22,
                    username: "u".into(),
                },
                None,
                None,
            )
        });
        r.enqueue(run, vec![(row, None)], stamp("a")).unwrap();
        let ticket = r.claim_task(run).unwrap().ticket;
        assert_eq!(used(), ["a"]);
        let failure = Err(Failure::Text("lost".into()));
        r.book.lock().unwrap().queue.settle(&ticket, failure, None);
        assert_eq!(used(), Vec::<String>::new());
        let discard = r.begin_discard(run, "a").unwrap();
        assert_eq!(used(), Vec::<String>::new());

        let cut = NetworkCut {
            binding: op(1),
            network: "a".into(),
            below: Epoch(9),
        };
        assert_eq!(r.interrupt_network(&cut), 0);
        // Neither the row nor the hold on its file was let go.
        r.retry(run, "a", None, stamp("b"));
        r.command(run, Command::Remove { id: "a".into() });
        let kept = r.snapshot(run).unwrap();
        assert_eq!(kept.leftovers.get("a"), Some(&Leftover::Deleting));
        assert_eq!(kept.rows[0].error, Some(Failure::Text("lost".into())));
        let next = Ticket {
            attempt: 99,
            ..ticket
        };
        let file = Key::Local(discard.uri.clone());
        let claim = || r.book.lock().unwrap().targets.claim(&file, &next);
        assert!(claim().is_err());
        assert_eq!(
            r.settle_discard(discard, Removal::Gone),
            Discarded::Deleted
        );
        assert!(claim().is_ok());
        assert!(r.snapshot(run).unwrap().rows.is_empty());
    }

    #[test]
    fn a_file_has_one_holder_across_attempts_deletions_and_runs() {
        let uri = format!("{DOWNLOADS}1");
        let shared = format!("{DOWNLOADS}2");
        let rows = vec![
            failed("held", &uri),
            failed("first", &shared),
            failed("second", &shared),
        ];
        let (r, run) = restored(rows.clone());
        let key = Key::Local(uri);
        let claim = |t: &Ticket| r.book.lock().unwrap().targets.claim(&key, t);
        let draining = Ticket {
            run,
            task: "held".into(),
            attempt: 100,
        };
        claim(&draining).unwrap();
        assert_eq!(r.begin_discard(run, "held").unwrap_err(), Discarded::Failed);
        assert_eq!(
            state(&r, run, "held"),
            Some((State::Failed, Some(Leftover::Owned)))
        );
        r.book.lock().unwrap().targets.exit(&draining);

        // A deletion that outlives its run still keeps the next one off the file.
        let discard = r.begin_discard(run, "held").unwrap();
        r.stop_queue(run);
        let next = r.start_queue(DOWNLOADS).unwrap();
        r.book
            .lock()
            .unwrap()
            .queue
            .restore(next, rows, None, false);
        assert_eq!(
            r.begin_discard(next, "held").unwrap_err(),
            Discarded::Failed
        );
        r.retry(next, "held", None, None);
        let attempt = r.claim_task(next).unwrap().ticket;
        assert_eq!(claim(&attempt), Err(super::super::targets::Refused::Wait));
        r.settle_discard(discard, Removal::Gone);
        claim(&attempt).unwrap();
        assert_eq!(state(&r, next, "held"), Some((State::Queued, None)));

        for id in ["first", "second"] {
            assert_eq!(
                state(&r, next, id),
                Some((State::Failed, Some(Leftover::Kept)))
            );
            assert_eq!(r.begin_discard(next, id).unwrap_err(), Discarded::Unchanged);
        }
    }
}
