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
use tokio::sync::{mpsc::UnboundedSender, watch};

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
    due: u64,
    call: NetCall,
    settle: UnboundedSender<Settled>,
}

/// Slots, the calls waiting for one, and holders. Every call goes through
/// [Table::send]; every message about it passes [Table::account] once.
pub(crate) struct Table {
    quota: Quota,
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
    ) {
        let channel = call.channel();
        if self.queue[channel as usize].is_empty() && self.quota.take(channel) {
            self.submit(bridge, due, call, settle.clone(), channel);
        } else {
            self.queue[channel as usize].push_back(Queued {
                due,
                call,
                settle: settle.clone(),
            });
        }
    }

    /// A call waiting for a slot has not entered the ledger.
    pub(crate) fn cancel_queued(&mut self, due: u64) {
        for queue in &mut self.queue {
            if let Some(pos) = queue.iter().position(|q| q.due == due) {
                let q = queue.remove(pos).unwrap();
                let _ = q.settle.send(Settled {
                    due,
                    serial: 0,
                    settle: Settle::Refused,
                });
                break;
            }
        }
    }

    fn submit(
        &mut self,
        bridge: &dyn NetBridge,
        due: u64,
        call: NetCall,
        settle: UnboundedSender<Settled>,
        channel: Channel,
    ) {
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
            self.submit(bridge, q.due, q.call, q.settle, channel);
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

    fn connected(&mut self, root: OperationId, due: u64) {
        if let Some(link) = self
            .holders
            .get_mut(&root)
            .and_then(|h| h.links.get_mut(&due))
        {
            link.connected = true;
        }
    }

    fn disconnected(&mut self, root: OperationId, due: u64) {
        if let Some(h) = self.holders.get_mut(&root) {
            h.links.remove(&due);
        }
        self.prune(root);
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

    pub(crate) fn release(&mut self, root: OperationId, due: u64) {
        if let Some(held) = self.holders.get_mut(&root) {
            held.outstanding -= 1;
            if held.links.get(&due).is_some_and(|l| !l.connected) {
                held.links.remove(&due);
            }
        }
        self.prune(root);
        self.changed.send_modify(|v| *v += 1);
    }

    pub(crate) fn seal(&mut self, root: OperationId) {
        let held = self.holders.entry(root).or_default();
        held.sealed = true;
        held.links.clear();
        self.changed.send_modify(|v| *v += 1);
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
            h.links.retain(|_, link| {
                if link.network != network {
                    return true;
                }
                revoke.push((link.holder.kind, link.holder.revoke.clone()));
                false
            });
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
}

impl Link {
    fn finish(&mut self, consume: bool) {
        if !std::mem::replace(&mut self.done, true) {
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
            rt.table.lock().unwrap().disconnected(self.root, self.due);
        }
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
    owner: (Weak<super::Runtime>, OperationId),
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
            owner,
            link: Link {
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
            let (runtime, root) = self.owner;
            let due = self.link.due;
            if let Some(rt) = runtime.upgrade() {
                rt.table.lock().unwrap().connected(root, due);
            }
            Connection { runtime, root, due }
        });
        self.link.finish(used);
        connection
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
    pub(crate) slots: Arc<tokio::sync::Semaphore>,
    pub(crate) ops: tokio::sync::mpsc::Sender<super::actor::Op>,
    _link: Link,
}

impl RelayLease {
    pub(crate) fn new(
        due: u64,
        to: UnboundedSender<Now>,
        ops: tokio::sync::mpsc::Sender<super::actor::Op>,
        slots: Arc<tokio::sync::Semaphore>,
        network: String,
        relay: String,
        port: u16,
    ) -> Self {
        Self {
            relay,
            port,
            due,
            network,
            ops,
            slots,
            _link: Link {
                due,
                to,
                done: false,
            },
        }
    }
}

impl RelayLease {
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
