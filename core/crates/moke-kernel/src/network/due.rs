// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What the networks share: call slots per channel and the executors waiting for
//! one, the holders of tickets and relays, and the two lease objects that
//! carry a delivered resource. Each record itself lives in the executor of
//! its network, which alone applies its transitions; a lease reports
//! consumption or revocation into that executor's unbounded event queue
//! synchronously, before anything else can happen.

use super::actor::Now;
use super::bridge::{Expected, NetAnswer};
use super::bridge::{NetCall, Secret, Settle, Settled};
use crate::control::OperationId;
use moke_domain::network::due::{Channel, Quota};
use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::sync::Weak;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64};
use tokio::sync::{OwnedSemaphorePermit, mpsc::UnboundedSender, watch};

#[derive(Default)]
pub(super) struct Gates {
    pub fences: AtomicU32,
    pub removed: AtomicBool,
    pub ended: AtomicU64,
    /// The latest login attempt the kernel began for this network.
    pub latest: AtomicU64,
}

/// The caller, mailbox and any unsubmitted bridge call share one permit.
/// None of these fields owns a callback or a runtime.
pub(crate) struct Work {
    pub id: u64,
    pub root: Option<OperationId>,
    pub cancelled: AtomicBool,
    /// Set by the owning executor only. Reviews reuse this operation but
    /// must obtain fresh instance and sample claims on every submission.
    pub generation: std::sync::OnceLock<u64>,
    pub ready_until: std::sync::OnceLock<std::time::Duration>,
    #[cfg(test)]
    pub terminals: AtomicU32,
    pub _permit: OwnedSemaphorePermit,
}

impl Work {
    /// Reviews, capacity retries and stale views keep the same operation.
    pub(super) fn terminal<T>(&self, answer: T) -> T {
        #[cfg(test)]
        assert_eq!(
            self.terminals
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst),
            0,
            "second terminal answer for {}",
            self.id
        );
        answer
    }
}

/// What a holder of tickets or relays is.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HolderKind {
    /// A terminal session; revoking it stops the session.
    Session,
    /// The guard of a datagram session's remote cleanup, under whose root the
    /// session's relay is taken; revoking it stops only the paired session.
    /// The relay goes back when the session's client ends, and the guard ends
    /// after that and after its cleanup.
    Guard,
    /// A tmux write; revoking it stops a dial that has not finished.
    TmuxWrite,
    /// A file page, attachment or transfer attempt.
    Files,
}

/// The root that holds a ticket or relay, and how to revoke it. Revoking
/// must not wait: it asks the holder to finish, and the holder returns what
/// it holds as it does.
#[derive(Clone)]
pub struct Holder {
    pub root: OperationId,
    pub kind: HolderKind,
    pub revoke: Arc<dyn Fn() + Send + Sync>,
}

#[derive(Default)]
struct Held {
    sealed: bool,
    outstanding: usize,
    links: HashMap<u64, Association>,
}

struct Association {
    network: String,
    holder: Holder,
    connected: bool,
}

type Submission = (Channel, Expected);

/// A channel grant is a reservation, not an instruction to run a call.
/// Only the receiving executor knows what is still wanted.
struct Waiting {
    id: u64,
    to: UnboundedSender<Now>,
}

pub(crate) struct Table {
    quota: Quota,
    queue: [VecDeque<Waiting>; 4],
    granted: HashMap<u64, Channel>,
    /// Channels of submissions not yet admitted or refused, per record, in
    /// submission order.
    admitting: HashMap<u64, VecDeque<Submission>>,
    /// The channel of each admitted request until its final message.
    inflight: HashMap<u64, Submission>,
    holders: HashMap<OperationId, Held>,
    changed: watch::Sender<u64>,
}

impl Default for Table {
    fn default() -> Self {
        Self {
            quota: Quota::default(),
            granted: HashMap::new(),
            queue: Default::default(),
            admitting: HashMap::new(),
            inflight: HashMap::new(),
            holders: HashMap::new(),
            changed: watch::Sender::new(0),
        }
    }
}

impl Table {
    #[cfg(test)]
    pub(super) fn audit(&self) {
        for ch in [
            Channel::Normal,
            Channel::Release,
            Channel::File,
            Channel::Refresh,
        ] {
            let count = self
                .admitting
                .values()
                .flatten()
                .chain(self.inflight.values())
                .filter(|(c, _)| *c == ch)
                .count()
                + self.granted.values().filter(|c| **c == ch).count();
            assert_eq!(count, self.quota.used(ch) as usize);
            assert!(count <= ch.limit() as usize);
        }
    }

    pub(super) fn request(&mut self, channel: Channel, id: u64, to: &UnboundedSender<Now>) -> bool {
        if self.quota.take(channel) {
            return true;
        }
        self.queue[channel as usize].push_back(Waiting { id, to: to.clone() });
        false
    }

    pub(super) fn claim(&mut self, id: u64) -> Option<Channel> {
        self.granted.remove(&id)
    }

    pub(super) fn withdraw(&mut self, id: u64) {
        if let Some(channel) = self.claim(id) {
            self.give(channel);
        } else {
            for queue in &mut self.queue {
                queue.retain(|w| w.id != id);
            }
        }
    }

    pub(super) fn give(&mut self, channel: Channel) {
        while let Some(w) = self.queue[channel as usize].pop_front() {
            if w.to.send(Now::Granted(w.id)).is_ok() {
                self.granted.insert(w.id, channel);
                return;
            }
        }
        self.quota.give(channel);
    }

    pub(super) fn try_take(&mut self, channel: Channel) -> bool {
        self.quota.take(channel)
    }

    pub(super) fn register(&mut self, due: u64, call: &NetCall) {
        self.admitting
            .entry(due)
            .or_default()
            .push_back((call.channel(), Expected::for_call(call)));
    }

    /// The final receipt returns the slot even after an overdue notification.
    pub(crate) fn account(&mut self, msg: &mut Settled) {
        let channel = match msg.settle {
            Settle::Admitted => {
                if let Some(channel) = self.pop_admitting(msg.due) {
                    self.inflight.insert(msg.serial, channel);
                }
                return;
            }
            Settle::Overdue => return,
            Settle::Refused => self.pop_admitting(msg.due),
            Settle::Undelivered | Settle::Answer(_) => self.inflight.remove(&msg.serial),
        };
        if let Some((channel, expected)) = channel {
            if let Settle::Answer(NetAnswer::Reply(reply)) = &msg.settle
                && !expected.accepts(reply)
            {
                msg.settle = Settle::Answer(NetAnswer::Failed);
            }
            self.give(channel);
        }
    }

    fn pop_admitting(&mut self, due: u64) -> Option<Submission> {
        let waiting = self.admitting.get_mut(&due)?;
        let channel = waiting.pop_front();
        if waiting.is_empty() {
            self.admitting.remove(&due);
        }
        channel
    }

    #[cfg(test)]
    pub(crate) fn used(&self, channel: Channel) -> u8 {
        self.quota.used(channel)
    }

    /// No call in flight or waiting for a slot.
    pub(crate) fn idle(&self) -> bool {
        self.granted.is_empty()
            && self.admitting.is_empty()
            && self.inflight.is_empty()
            && self.queue.iter().all(VecDeque::is_empty)
    }

    /// Registers `holder` for a new record through `network`. `false` once
    /// it is sealed.
    pub(crate) fn hold(&mut self, holder: &Holder, network: &str, due: u64) -> bool {
        let held = self.holders.entry(holder.root).or_default();
        if held.sealed {
            return false;
        }
        held.outstanding += 1;
        held.links.insert(
            due,
            Association {
                network: network.to_owned(),
                holder: holder.clone(),
                connected: false,
            },
        );
        true
    }

    pub(crate) fn sealed(&self, root: OperationId) -> bool {
        self.holders.get(&root).is_some_and(|h| h.sealed)
    }

    fn connected(&mut self, root: OperationId, due: u64) {
        if let Some(link) = self
            .holders
            .get_mut(&root)
            .and_then(|h| h.links.get_mut(&due))
        {
            link.connected = true;
        }
    }

    pub(super) fn disconnected(&mut self, root: OperationId, due: u64) -> Option<Holder> {
        let removed = self.holders.get_mut(&root)?.links.remove(&due);
        self.prune(root);
        removed.map(|link| link.holder)
    }

    fn prune(&mut self, root: OperationId) {
        if self
            .holders
            .get(&root)
            .is_some_and(|h| !h.sealed && h.links.is_empty() && h.outstanding == 0)
        {
            self.holders.remove(&root);
        }
    }

    pub(crate) fn release(&mut self, root: OperationId, due: u64) -> Option<Holder> {
        let mut removed = None;
        if let Some(held) = self.holders.get_mut(&root) {
            held.outstanding -= 1;
            if held.links.get(&due).is_some_and(|l| !l.connected) {
                removed = held.links.remove(&due);
            }
        }
        self.prune(root);
        self.changed.send_modify(|v| *v += 1);
        removed.map(|link| link.holder)
    }

    pub(crate) fn seal(&mut self, root: OperationId) -> Vec<Holder> {
        let held = self.holders.entry(root).or_default();
        held.sealed = true;
        let removed = held.links.drain().map(|(_, link)| link.holder).collect();
        self.changed.send_modify(|v| *v += 1);
        removed
    }

    /// Whether `root` has no record still outstanding.
    pub(crate) fn settled(&self, root: OperationId) -> bool {
        self.holders.get(&root).is_none_or(|h| h.outstanding == 0)
    }

    pub(super) fn forget(&mut self, root: OperationId) {
        if self.settled(root) && self.sealed(root) {
            self.holders.remove(&root);
        }
    }

    pub(crate) fn watch(&self) -> watch::Receiver<u64> {
        self.changed.subscribe()
    }

    /// The revoke handles of every unsealed holder that used `network`, to
    /// be called outside the lock. They no longer count as its users.
    pub(crate) fn revoke_network(
        &mut self,
        network: &str,
    ) -> Vec<(HolderKind, Arc<dyn Fn() + Send + Sync>)> {
        let mut revoke = Vec::new();
        self.holders.retain(|_, h| {
            for (_, link) in h.links.extract_if(|_, link| link.network == network) {
                revoke.push((link.holder.kind, link.holder.revoke));
            }
            h.sealed || h.outstanding > 0 || !h.links.is_empty()
        });
        revoke
    }
}

/// Reports what happened to a delivered resource into its executor.
struct Link {
    due: u64,
    to: UnboundedSender<Now>,
    done: bool,
    owner: (Weak<super::Runtime>, OperationId),
}

impl Link {
    fn finish(&mut self, consume: bool) {
        if !std::mem::replace(&mut self.done, true) {
            if !consume && let Some(rt) = self.owner.0.upgrade() {
                rt.disconnect(self.owner.1, self.due);
            }
            let _ = self.to.send(Now::Lease {
                due: self.due,
                consume,
            });
        }
    }
}

impl Drop for Link {
    fn drop(&mut self) {
        self.finish(false);
    }
}

/// Keep this registration with the socket until it closes. Each connection
/// has its own cancellation handle, including concurrent uses of one root.
pub struct Connection {
    runtime: Weak<super::Runtime>,
    root: OperationId,
    due: u64,
}

impl Drop for Connection {
    fn drop(&mut self) {
        if let Some(rt) = self.runtime.upgrade() {
            rt.disconnect(self.root, self.due);
        }
    }
}

// A callback can own a connection whose destructor takes the table lock.
impl super::Runtime {
    pub(super) fn disconnect(&self, root: OperationId, due: u64) {
        let removed = self.table.lock().unwrap().disconnected(root, due);
        drop(removed);
    }

    pub(super) fn release_record(&self, root: OperationId, due: u64) {
        let removed = self.table.lock().unwrap().release(root, due);
        drop(removed);
    }
}

/// A delivered dial ticket. Completing it hands the connection to the
/// bridge's own count; dropping it, or completing it unused, returns the
/// ticket. Either is reported before this returns.
pub struct Lease {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: Secret,
    pub(crate) network: String,
    pub(crate) due: u64,
    link: Link,
}

impl Lease {
    pub(crate) fn new(
        due: u64,
        to: UnboundedSender<Now>,
        network: String,
        owner: (Weak<super::Runtime>, OperationId),
        dial: (String, u16, String, Secret),
    ) -> Self {
        let (host, port, username, password) = dial;
        Self {
            host,
            port,
            username,
            password,
            network,
            due,
            link: Link {
                owner,
                due,
                to,
                done: false,
            },
        }
    }

    /// The dial ended: `true` once the loopback handshake succeeded through
    /// this ticket, `false` to return it.
    /// On success retain the returned guard for the lifetime of the connection.
    pub fn complete(mut self, used: bool) -> Option<Connection> {
        let connection = used.then(|| {
            let (runtime, root) = self.link.owner.clone();
            let due = self.link.due;
            if let Some(rt) = runtime.upgrade() {
                rt.table.lock().unwrap().connected(root, due);
            }
            Connection { runtime, root, due }
        });
        self.link.finish(used);
        connection
    }

    pub(super) fn root(&self) -> OperationId {
        self.link.owner.1
    }

    pub fn network(&self) -> &str {
        &self.network
    }
}

impl std::fmt::Debug for Lease {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Lease")
            .field("network", &self.network)
            .field("port", &self.port)
            .finish_non_exhaustive()
    }
}

/// A delivered datagram relay; dropping it closes the relay.
pub struct RelayLease {
    pub relay: String,
    pub port: u16,
    pub(crate) due: u64,
    pub(crate) network: String,
    _link: Link,
}

impl RelayLease {
    pub(crate) fn new(
        due: u64,
        to: UnboundedSender<Now>,
        owner: (Weak<super::Runtime>, OperationId),
        network: String,
        relay: String,
        port: u16,
    ) -> Self {
        Self {
            relay,
            port,
            due,
            network,
            _link: Link {
                owner,
                due,
                to,
                done: false,
            },
        }
    }
}

impl RelayLease {
    pub(super) fn root(&self) -> OperationId {
        self._link.owner.1
    }
    pub(super) fn runtime(&self) -> Option<Arc<super::Runtime>> {
        self._link.owner.0.upgrade()
    }
    pub fn network(&self) -> &str {
        &self.network
    }
}

impl std::fmt::Debug for RelayLease {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("RelayLease")
            .field("relay", &self.relay)
            .field("port", &self.port)
            .finish_non_exhaustive()
    }
}
