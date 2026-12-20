// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What the networks share: call slots per channel and the calls waiting for
//! one, the holders of tickets and relays, and the two lease objects that
//! carry a delivered resource. Each record itself lives in the executor of
//! its network, which alone applies its transitions; a lease reports
//! consumption or revocation into that executor's unbounded event queue
//! synchronously, before anything else can happen.

use super::actor::Now;
use super::bridge::{Expected, NetAnswer};
use super::bridge::{NetBridge, NetCall, Secret, Settle, Settled};
use crate::control::OperationId;
use moke_domain::network::due::{Channel, Quota};
use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::sync::Weak;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use tokio::sync::{OwnedSemaphorePermit, mpsc::UnboundedSender, watch};

#[derive(Default)]
pub(super) struct Gates {
    pub fences: AtomicU32,
    pub ended: AtomicU64,
}

impl Gates {
    pub fn fenced(&self) -> bool {
        self.fences.load(Ordering::SeqCst) > 0
    }
}

/// The caller, mailbox and any unsubmitted bridge call share one permit.
/// None of these fields owns a callback or a runtime.
pub(crate) struct Work {
    pub id: u64,
    pub root: Option<OperationId>,
    pub attempt: Option<u64>,
    pub(super) gates: Arc<Gates>,
    pub cancelled: AtomicBool,
    pub candidate: AtomicU64,
    pub _permit: OwnedSemaphorePermit,
}

impl Work {
    pub fn blocked(&self) -> bool {
        self.cancelled.load(Ordering::SeqCst)
            || self.gates.fenced()
            || self
                .attempt
                .is_some_and(|a| a <= self.gates.ended.load(Ordering::SeqCst))
    }
}

/// What a holder of tickets or relays is.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HolderKind {
    /// A terminal session; revoking it stops the session.
    Session,
    /// The guard of a datagram session's remote cleanup; revoking it stops
    /// only the paired session, and the guard returns its relay when its
    /// cleanup ends.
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

struct Queued {
    work: Option<Arc<Work>>,
    due: u64,
    call: NetCall,
    settle: UnboundedSender<Settled>,
}

/// Slots, the calls waiting for one, and holders. Every call goes through
/// [Table::send]; every message about it passes [Table::account] once.
pub(crate) struct Table {
    quota: Quota,
    closed: bool,
    queue: [VecDeque<Queued>; 3],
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
            closed: false,
            queue: Default::default(),
            admitting: HashMap::new(),
            inflight: HashMap::new(),
            holders: HashMap::new(),
            changed: watch::Sender::new(0),
        }
    }
}

impl Table {
    /// Sends `call` for record `due` when its channel has a free slot and no
    /// earlier call waits; otherwise queues it.
    pub(crate) fn send(
        &mut self,
        bridge: &dyn NetBridge,
        due: u64,
        call: NetCall,
        settle: &UnboundedSender<Settled>,
        work: Option<Arc<Work>>,
    ) {
        let channel = call.channel();
        let q = Queued {
            due,
            call,
            settle: settle.clone(),
            work,
        };
        if self.blocked(&q) {
            Self::reject(&q);
        } else if self.queue[channel as usize].is_empty() && self.quota.take(channel) {
            self.submit(bridge, q, channel);
        } else {
            // Background calls have no caller permit. Bound their waiting
            // room separately per executor and lane, including retries.
            let queue = &mut self.queue[channel as usize];
            if q.work.is_none()
                && queue
                    .iter()
                    .filter(|e| e.work.is_none() && e.settle.same_channel(&q.settle))
                    .count()
                    >= super::actor::MAILBOX
            {
                Self::reject(&q);
            } else {
                queue.push_back(q);
            }
        }
    }

    fn blocked(&self, q: &Queued) -> bool {
        q.work.as_ref().is_some_and(|w| {
            self.closed || w.blocked() || w.root.is_some_and(|root| self.sealed(root))
        })
    }

    fn reject(q: &Queued) {
        let _ = q.settle.send(Settled {
            due: q.due,
            serial: 0,
            settle: Settle::Refused,
        });
    }

    pub(super) fn close(&mut self) {
        self.closed = true;
        self.cancel_blocked();
    }

    /// Retirement has taken ownership of this network. Leave the submitted
    /// calls alone and reject only the caller work still waiting for a slot.
    pub(super) fn cancel_network(&mut self, gates: &Arc<Gates>) {
        for q in self.queue.iter().flatten() {
            if let Some(work) = &q.work
                && Arc::ptr_eq(&work.gates, gates)
            {
                work.cancelled.store(true, Ordering::SeqCst);
            }
        }
        self.cancel_blocked();
    }

    pub(super) fn cancel_blocked(&mut self) {
        for i in 0..self.queue.len() {
            let mut queue = std::mem::take(&mut self.queue[i]);
            queue.retain(|q| {
                if self.blocked(q) {
                    Self::reject(q);
                    false
                } else {
                    true
                }
            });
            self.queue[i] = queue;
        }
    }

    fn submit(&mut self, bridge: &dyn NetBridge, q: Queued, channel: Channel) {
        // A different network can be the one returning this slot.
        if self.blocked(&q) {
            self.quota.give(channel);
            return Self::reject(&q);
        }
        let Queued {
            due, call, settle, ..
        } = q;
        self.admitting
            .entry(due)
            .or_default()
            .push_back((channel, Expected::for_call(&call)));
        if bridge.submit(due, call, settle.clone()).is_err() {
            let _ = settle.send(Settled {
                due,
                serial: 0,
                settle: Settle::Refused,
            });
        }
    }

    /// Frees the slot of a request at its final message and sends the next
    /// call waiting for that channel. A superseded request frees only its
    /// own slot.
    pub(crate) fn account(&mut self, bridge: &dyn NetBridge, msg: &mut Settled) {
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
        let Some((channel, expected)) = channel else {
            return;
        };
        if let Settle::Answer(NetAnswer::Reply(reply)) = &msg.settle
            && !expected.accepts(reply)
        {
            msg.settle = Settle::Answer(NetAnswer::Failed);
        }
        self.quota.give(channel);
        while !self.queue[channel as usize].is_empty() && self.quota.take(channel) {
            let q = self.queue[channel as usize].pop_front().unwrap();
            self.submit(bridge, q, channel);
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
        self.admitting.is_empty()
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

    pub(super) fn linked(&self, root: OperationId, due: u64) -> bool {
        self.holders
            .get(&root)
            .is_some_and(|h| h.links.contains_key(&due))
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
        self.cancel_blocked();
        self.changed.send_modify(|v| *v += 1);
        removed
    }

    /// Whether `root` has no record still outstanding.
    pub(crate) fn settled(&self, root: OperationId) -> bool {
        self.holders.get(&root).is_none_or(|h| h.outstanding == 0)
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
    fn disconnect(&self, root: OperationId, due: u64) {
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
    pub(crate) generation: u64,
    link: Link,
}

impl Lease {
    pub(crate) fn new(
        due: u64,
        to: UnboundedSender<Now>,
        network: String,
        generation: u64,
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
            generation,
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
