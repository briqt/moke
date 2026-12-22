// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Reliable, single-consumer delivery. No I/O runs during a transition.
use crate::network::bridge::{NetAnswer, Settle, Settled};
use crate::platform::{HostAnswer, HostRequest, Pending};
use crate::{executor::Phase, projection::Views};
use std::{
    collections::{BTreeMap, VecDeque},
    time::Duration,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct OperationId {
    pub instance: u64,
    pub serial: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ReplyKind {
    Handle,
    Permission,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RequestId {
    pub owner: OperationId,
    pub generation: u64,
    pub expected: ReplyKind,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlatformReply {
    Offer { resource: u64 },
    Permission { granted: bool },
    Abandoned,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Decision {
    /// The operation owns the offered resource. Wait for Release before closing.
    Accepted,
    /// The original attempt was revoked. Close the resource, then dispose the
    /// request.
    Rejected,
    /// Unrecognized identity or conflicting response. No new transfer took place.
    Invalid,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Admission {
    Accepted,
    Duplicate,
    Busy,
    Invalid,
    Retired,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Outcome {
    Pending,
    Succeeded,
    Cancelled,
    TimedOut,
    Abandoned,
    Denied,
    EngineFault,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct OperationState {
    pub outcome: Outcome,
    pub phase: Phase,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Notice {
    Tmux {
        sequence: u64,
    },
    Request {
        id: RequestId,
        source: u64,
    },
    Interrupt {
        id: RequestId,
    },
    Handoff {
        id: RequestId,
        resource: u64,
        accepted: bool,
    },
    Release {
        id: RequestId,
        resource: u64,
    },
    Result {
        op: OperationId,
        outcome: Outcome,
    },
    Terminal {
        op: OperationId,
        outcome: Outcome,
    },
}

impl Notice {
    fn owner(self) -> Option<OperationId> {
        match self {
            Self::Tmux { .. } => None,
            Self::Request { id, .. }
            | Self::Interrupt { id }
            | Self::Handoff { id, .. }
            | Self::Release { id, .. } => Some(id.owner),
            Self::Result { op, .. } | Self::Terminal { op, .. } => Some(op),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ControlBatch {
    pub instance: u64,
    pub sequence: u64,
    pub items: Vec<Notice>,
}

struct Entry {
    call: Option<Pending>,
    id: RequestId,
    deadline: Duration,
    delivered: bool,
    report: Option<PlatformReply>,
    outcome: Outcome,
    closed: bool,
    handoff_pending: bool,
    release_pending: bool,
}

impl Entry {
    fn executing(&self) -> bool {
        self.delivered && self.report.is_none()
    }
    fn state(&self) -> OperationState {
        let phase = if !self.closed {
            Phase::Open
        } else if self.executing() {
            Phase::Revoked
        } else if self.handoff_pending || self.release_pending {
            Phase::WorkersExited
        } else {
            Phase::Reclaimed
        };
        OperationState {
            outcome: self.outcome,
            phase,
        }
    }
    fn decision(&self, report: PlatformReply) -> Decision {
        if self.report != Some(report) {
            return Decision::Invalid;
        }
        if matches!(self.outcome, Outcome::Cancelled | Outcome::TimedOut) {
            Decision::Rejected
        } else {
            Decision::Accepted
        }
    }
}

pub(crate) struct Ledger {
    pub(crate) gates: crate::store::TrustGates,
    pub(crate) tmux: Option<crate::tmux::Driver>,
    instance: u64,
    high: u64,
    generation: u64,
    sequence: u64,
    slots: usize,
    entries: BTreeMap<OperationId, Entry>,
    waiting: VecDeque<Notice>,
    outstanding: Option<ControlBatch>,
    pub(crate) views: Views,
    #[cfg(feature = "vt")]
    pub(crate) sessions: BTreeMap<OperationId, crate::session::Session>,
}

// All records contain only bounded scalars. One slot covers the full lifecycle,
// including a late offer, its disposition and the final release.
const NOTICES_PER_SLOT: usize = 6;
const MAX_BATCH: usize = 32;

impl Ledger {
    pub(crate) fn new(instance: u64, slots: usize) -> Self {
        Self {
            instance,
            gates: Default::default(),
            high: 0,
            tmux: None,
            generation: 0,
            sequence: 0,
            slots,
            entries: BTreeMap::new(),
            waiting: VecDeque::with_capacity(slots * NOTICES_PER_SLOT),
            outstanding: None,
            views: Views::default(),
            #[cfg(feature = "vt")]
            sessions: BTreeMap::new(),
        }
    }
    pub(crate) fn submit(
        &mut self,
        op: OperationId,
        kind: ReplyKind,
        source: u64,
        deadline: Duration,
    ) -> Admission {
        if op.serial >= 1 << 63 {
            return Admission::Invalid;
        }
        self.insert(op, kind, source, deadline)
    }
    fn insert(
        &mut self,
        op: OperationId,
        kind: ReplyKind,
        source: u64,
        deadline: Duration,
    ) -> Admission {
        if op.instance != self.instance || op.serial == 0 {
            return Admission::Invalid;
        }
        if self.entries.contains_key(&op) {
            return Admission::Duplicate;
        }
        if op.serial <= self.high {
            return Admission::Retired;
        }
        if self.entries.len() >= self.slots {
            return Admission::Busy;
        }
        if op.serial < 1 << 63 {
            self.high = op.serial;
        }
        self.generation = self
            .generation
            .checked_add(1)
            .expect("request sequence exhausted");
        let id = RequestId {
            owner: op,
            generation: self.generation,
            expected: kind,
        };
        let entry = Entry {
            call: None,
            id,
            deadline,
            delivered: false,
            report: None,
            outcome: Outcome::Pending,
            closed: false,
            handoff_pending: false,
            release_pending: false,
        };
        self.views.open(op, entry.state());
        self.entries.insert(op, entry);
        self.waiting.push_back(Notice::Request { id, source });
        Admission::Accepted
    }

    #[cfg(feature = "vt")]
    pub(crate) fn open_screen(&mut self, op: OperationId) -> Admission {
        let result = self.submit(op, ReplyKind::Permission, 0, Duration::MAX);
        if result == Admission::Accepted {
            self.waiting.pop_back();
        }
        result
    }
    fn admissible(&self, op: OperationId) -> Admission {
        if op.instance != self.instance || op.serial == 0 || op.serial >= 1 << 63 {
            Admission::Invalid
        } else if self.entries.contains_key(&op) {
            Admission::Duplicate
        } else if op.serial <= self.high {
            Admission::Retired
        } else {
            Admission::Accepted
        }
    }
    /// Admits a terminal and the guard of its resources together or not at
    /// all: both identities are checked and two slots found in one transition.
    #[cfg(feature = "vt")]
    pub(crate) fn open_pair(&mut self, op: OperationId, guard: OperationId) -> Admission {
        if guard.instance != op.instance || guard.serial <= op.serial {
            return Admission::Invalid;
        }
        for id in [op, guard] {
            let admission = self.admissible(id);
            if admission != Admission::Accepted {
                return admission;
            }
        }
        if self.entries.len() + 2 > self.slots {
            return Admission::Busy;
        }
        let first = self.open_screen(op);
        let second = self.open_screen(guard);
        debug_assert_eq!((first, second), (Admission::Accepted, Admission::Accepted));
        Admission::Accepted
    }
    #[cfg(feature = "vt")]
    pub(crate) fn connected(&mut self, op: OperationId) {
        if self.sessions.get(&op).is_none_or(|s| s.stopped()) {
            return;
        }
        if let Some(e) = self.entries.get_mut(&op)
            && !e.closed
            && e.outcome == Outcome::Pending
        {
            e.outcome = Outcome::Succeeded;
            self.waiting.push_back(Notice::Result {
                op,
                outcome: e.outcome,
            });
            self.views.update(op, e.state());
        }
    }

    pub(crate) fn request(
        &mut self,
        root: OperationId,
        call: Pending,
        now: Duration,
    ) -> Option<OperationId> {
        if root.instance != self.instance || root.serial == 0 || root.serial >= 1 << 63 {
            return None;
        }
        let kind = call.request.kind();
        let op = OperationId {
            instance: self.instance,
            serial: (1 << 63) | self.generation,
        };
        if self.insert(
            op,
            kind,
            root.serial,
            now.saturating_add(call.request.timeout()),
        ) != Admission::Accepted
        {
            return None;
        }
        self.entries.get_mut(&op)?.call = Some(call);
        Some(op)
    }
    pub(crate) fn body(&self, id: RequestId) -> Option<(HostRequest, u64)> {
        let e = self.entries.get(&id.owner)?;
        if e.id != id || !e.delivered || e.closed || e.report.is_some() {
            return None;
        }
        Some((
            e.call.as_ref()?.request.clone(),
            e.deadline.as_millis() as u64,
        ))
    }
    pub(crate) fn answer(&mut self, id: RequestId, value: HostAnswer) -> Decision {
        let Some(e) = self.entries.get_mut(&id.owner) else {
            return Decision::Invalid;
        };
        if e.id != id || !e.delivered {
            return Decision::Invalid;
        }
        let Some(call) = e.call.as_mut() else {
            return Decision::Invalid;
        };
        if !call.request.accepts(&value) {
            return Decision::Invalid;
        }
        let Some(report) = value.report() else {
            return Decision::Invalid;
        };
        let first = e.report.is_none();
        let sink = call.sink.take();
        let decision = self.reply(id, report);
        // A network request takes its first recorded answer, closed or not,
        // as its one final settlement.
        let settle = self
            .entries
            .get_mut(&id.owner)
            .filter(|e| first && e.report.is_some())
            .and_then(|e| e.call.as_mut())
            .and_then(|c| c.settle.take());
        if let Some((due, to)) = settle {
            let answer = match value {
                HostAnswer::Net { reply } => NetAnswer::Reply(reply),
                _ => NetAnswer::Failed,
            };
            let _ = to.send(Settled {
                due,
                serial: id.owner.serial,
                settle: Settle::Answer(answer),
            });
            return decision;
        }
        // A closed request keeps its sink only when its asker awaits a late answer.
        if decision != Decision::Invalid
            && let Some(tx) = sink
        {
            let _ = tx.send(value);
        }
        decision
    }
    /// Ends a request whose offer is still open. Returns whether `consumed`
    /// moved the resource to the kernel; otherwise the close releases it.
    pub(crate) fn finish_ticket(&mut self, op: OperationId, consumed: bool) -> bool {
        let Some(e) = self.entries.get_mut(&op) else {
            return false;
        };
        if e.closed || !matches!(e.report, Some(PlatformReply::Offer { .. })) || e.call.is_none() {
            return false;
        }
        if consumed {
            // The gateway took responsibility. No Release is due.
            e.report = Some(PlatformReply::Permission { granted: true });
        }
        self.close(op, Outcome::Succeeded);
        consumed
    }

    /// Converts the open offer of `op` only if it offers `resource`.
    pub(crate) fn adopt_offer(&mut self, op: OperationId, resource: u64) -> bool {
        self.entries
            .get(&op)
            .is_some_and(|e| e.report == Some(PlatformReply::Offer { resource }))
            && self.finish_ticket(op, true)
    }

    #[cfg(test)]
    pub(crate) fn len(&self) -> usize {
        self.entries.len()
    }

    pub(crate) fn has_delivery(&self) -> bool {
        self.outstanding.is_some()
            || !self.waiting.is_empty()
            || self.tmux.as_ref().and_then(|t| t.front()).is_some()
    }
    pub(crate) fn state(&self, op: OperationId) -> Option<OperationState> {
        self.entries.get(&op).map(Entry::state)
    }

    pub(crate) fn deadline(&self) -> Option<Duration> {
        self.entries
            .values()
            .filter(|e| e.outcome == Outcome::Pending && e.deadline != Duration::MAX)
            .map(|e| e.deadline)
            .chain(self.tmux.as_ref().and_then(|t| t.deadline()))
            .min()
    }
    pub(crate) fn expire(&mut self, now: Duration) {
        if let Some(t) = self.tmux.as_mut() {
            t.advance(now);
        }
        let due: Vec<_> = self
            .entries
            .values()
            .filter(|e| e.outcome == Outcome::Pending && now >= e.deadline)
            .map(|e| e.id.owner)
            .collect();
        for op in due {
            self.close(op, Outcome::TimedOut);
        }
    }

    pub(crate) fn cancel(&mut self, op: OperationId) -> Option<OperationState> {
        #[cfg(feature = "vt")]
        if let Some(session) = self.sessions.get(&op) {
            session.stop();
            return self.state(op);
        }
        self.close(op, Outcome::Cancelled);
        self.state(op)
    }

    pub(crate) fn close(&mut self, op: OperationId, reason: Outcome) {
        #[cfg(feature = "vt")]
        if self.sessions.contains_key(&op)
            && let Some(t) = &mut self.tmux
        {
            t.lifecycle(op, None);
        }
        let Some(e) = self.entries.get_mut(&op) else {
            return;
        };
        if e.closed {
            return;
        }
        self.gates.close(op);
        e.closed = true;
        let executing = e.executing();
        if let Some(call) = &mut e.call {
            if !(executing && call.request.outlasts_close()) {
                call.sink.take();
            }
            // A late answer needs the operation kind and settlement channel only.
            if let HostRequest::Net {
                call: crate::network::bridge::NetCall::StartLocalRelay { auth, .. },
            } = &mut call.request
            {
                *auth = crate::network::bridge::RelayAuth::new(Vec::new());
            }
        }
        if e.outcome == Outcome::Pending {
            e.outcome = reason;
            if executing {
                self.waiting.push_back(Notice::Interrupt { id: e.id });
            } else {
                self.waiting
                    .retain(|n| !matches!(n,Notice::Request{id,..} if id.owner==op));
            }
            // Removing an undelivered request proves it never ran; a
            // delivered one still owes its answer.
            if let Some(call) = &mut e.call {
                let settle = if executing {
                    call.settle.clone().map(|to| (to, Settle::Overdue))
                } else {
                    call.settle.take().map(|to| (to, Settle::Undelivered))
                };
                if let Some(((due, to), settle)) = settle {
                    let _ = to.send(Settled {
                        due,
                        serial: op.serial,
                        settle,
                    });
                }
            }
            self.waiting.push_back(Notice::Result {
                op,
                outcome: reason,
            });
        }
        // Ready may already have been delivered. Its receipt is not the
        // terminal outcome of an owner that subsequently failed.
        if reason == Outcome::EngineFault {
            e.outcome = reason;
        }
        if let Some(PlatformReply::Offer { resource }) = e.report {
            e.release_pending = true;
            self.waiting
                .push_back(Notice::Release { id: e.id, resource });
        }
        self.waiting.push_back(Notice::Terminal {
            op,
            outcome: e.outcome,
        });
        self.views.update(op, e.state());
    }

    pub(crate) fn reply(&mut self, id: RequestId, reply: PlatformReply) -> Decision {
        let op = id.owner;
        let Some(e) = self.entries.get_mut(&op) else {
            return Decision::Invalid;
        };
        if e.id != id || !e.delivered {
            return Decision::Invalid;
        }
        if e.report.is_some() {
            return e.decision(reply);
        }
        let outcome = match (id.expected, reply) {
            (_, PlatformReply::Abandoned) => Outcome::Abandoned,
            (ReplyKind::Permission, PlatformReply::Permission { granted }) => {
                if granted {
                    Outcome::Succeeded
                } else {
                    Outcome::Denied
                }
            }
            (ReplyKind::Handle, PlatformReply::Offer { resource }) if resource != 0 => {
                e.handoff_pending = true;
                self.waiting.push_back(Notice::Handoff {
                    id,
                    resource,
                    accepted: !e.closed,
                });
                Outcome::Succeeded
            }
            _ => return Decision::Invalid,
        };
        e.report = Some(reply);
        if e.outcome == Outcome::Pending {
            e.outcome = outcome;
            self.waiting.push_back(Notice::Result { op, outcome });
        }
        let decision = e.decision(reply);
        self.views.update(op, e.state());
        if !matches!(reply, PlatformReply::Offer { .. }) {
            self.close(op, outcome);
        }
        decision
    }

    pub(crate) fn offer_status(&self, id: RequestId, resource: u64) -> Option<Decision> {
        let e = self.entries.get(&id.owner)?;
        if e.id != id || e.report.is_none() {
            return None;
        }
        Some(e.decision(PlatformReply::Offer { resource }))
    }

    // Once a batch can have escaped, the host may already be performing I/O.
    // Losing the receiving future does not roll delivery back.
    pub(crate) fn next(&mut self) -> Option<ControlBatch> {
        if self.outstanding.is_some() {
            return self.outstanding.clone();
        }
        let tmux = self.tmux.as_ref().and_then(|t| t.front());
        if self.waiting.is_empty() && tmux.is_none() {
            return None;
        }
        let mut items: Vec<_> = self
            .waiting
            .drain(
                ..self
                    .waiting
                    .len()
                    .min(MAX_BATCH - usize::from(tmux.is_some())),
            )
            .collect();
        if let Some(sequence) = tmux {
            items.push(Notice::Tmux { sequence });
        }
        for item in &items {
            if let Notice::Request { id, .. } = item {
                self.entries.get_mut(&id.owner).unwrap().delivered = true;
            }
        }
        self.sequence = self
            .sequence
            .checked_add(1)
            .expect("control sequence exhausted");
        self.outstanding = Some(ControlBatch {
            instance: self.instance,
            sequence: self.sequence,
            items,
        });
        self.outstanding.clone()
    }

    /// Confirms delivery of the batch, handoffs and releases included. A
    /// refused or released resource is the host's to close: the request keeps
    /// its slot until the host disposes it, which the host does only after
    /// closing, so acknowledging never waits for a close.
    pub(crate) fn ack(&mut self, instance: u64, sequence: u64) -> bool {
        if self.instance != instance || sequence == 0 || sequence > self.sequence {
            return false;
        }
        if sequence < self.sequence {
            return true;
        }
        let Some(batch) = self.outstanding.take() else {
            return true;
        };
        for item in batch.items {
            if let Notice::Tmux { sequence } = item {
                self.tmux.as_mut().unwrap().ack(sequence);
                continue;
            }
            let op = item.owner().unwrap();
            let e = self.entries.get_mut(&op).unwrap();
            match item {
                Notice::Handoff { .. } => e.handoff_pending = false,
                Notice::Release { .. } => e.release_pending = false,
                _ => continue,
            }
            self.views.update(op, e.state());
        }
        true
    }

    // Acknowledging delivery never disposes a readable owner.
    pub(crate) fn dispose(&mut self, op: OperationId) -> bool {
        if self.state(op).is_none_or(|s| s.phase != Phase::Reclaimed)
            || self
                .waiting
                .iter()
                .chain(self.outstanding.iter().flat_map(|b| &b.items))
                .any(|n| n.owner() == Some(op))
        {
            return false;
        }
        #[cfg(feature = "vt")]
        if let Some(session) = self.sessions.remove(&op) {
            session.stop();
        }
        self.entries.remove(&op);
        self.views.dispose(op);
        true
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    const OP: OperationId = OperationId {
        instance: 7,
        serial: 1,
    };
    fn start() -> (Ledger, RequestId) {
        let mut l = Ledger::new(7, 1);
        assert_eq!(
            l.submit(OP, ReplyKind::Handle, 42, Duration::from_secs(1)),
            Admission::Accepted
        );
        let batch = l.next().unwrap();
        let Notice::Request { id, .. } = batch.items[0] else {
            unreachable!()
        };
        assert_eq!(l.next(), Some(batch.clone()));
        assert!(!l.ack(8, 1));
        assert!(!l.ack(7, 2));
        assert!(l.ack(7, 1) && l.ack(7, 1));
        (l, id)
    }

    #[test]
    fn only_one_winner_and_one_cleanup_in_every_order() {
        for order in ["rct", "rtc", "crt", "ctr", "trc", "tcr"] {
            let (mut l, id) = start();
            let offer = PlatformReply::Offer { resource: 42 };
            assert_eq!(
                l.reply(
                    RequestId {
                        generation: 2,
                        ..id
                    },
                    offer
                ),
                Decision::Invalid
            );
            assert_eq!(
                l.reply(id, PlatformReply::Permission { granted: true }),
                Decision::Invalid
            );
            for event in order.chars() {
                match event {
                    'r' => {
                        let decision = l.reply(id, offer);
                        assert_eq!(decision, l.reply(id, offer));
                        assert_eq!(l.offer_status(id, 42), Some(decision));
                    }
                    'c' => {
                        l.cancel(OP);
                    }
                    _ => l.expire(Duration::from_secs(1)),
                }
            }
            let expected = match order.as_bytes()[0] {
                b'r' => Outcome::Succeeded,
                b'c' => Outcome::Cancelled,
                _ => Outcome::TimedOut,
            };
            let state = l.state(OP).unwrap();
            assert_eq!(state.outcome, expected);
            assert_eq!(state.phase, Phase::WorkersExited);
            assert!(!l.dispose(OP));
            let batch = l.next().unwrap();
            assert_eq!(
                batch
                    .items
                    .iter()
                    .filter(|i| matches!(i, Notice::Result { .. }))
                    .count(),
                1
            );
            assert_eq!(
                batch
                    .items
                    .iter()
                    .filter(|i| matches!(i, Notice::Terminal { .. }))
                    .count(),
                1
            );
            assert_eq!(
                batch
                    .items
                    .iter()
                    .filter(|i| matches!(i, Notice::Release { .. }))
                    .count(),
                usize::from(expected == Outcome::Succeeded)
            );
            assert!(l.ack(7, batch.sequence));
            assert_eq!(l.state(OP).unwrap().phase, Phase::Reclaimed);
            assert!(l.dispose(OP));
            assert_eq!(
                l.submit(OP, ReplyKind::Handle, 42, Duration::ZERO),
                Admission::Retired
            );
        }
    }
    #[test]
    fn terminal_before_late_offer_retains_the_slot_until_handoff_ack() {
        let (mut l, id) = start();
        l.cancel(OP);
        let first = l.next().unwrap();
        assert!(
            first
                .items
                .iter()
                .any(|n| matches!(n, Notice::Terminal { .. }))
        );
        assert!(l.ack(7, first.sequence));
        assert!(!l.dispose(OP));
        assert_eq!(
            l.reply(id, PlatformReply::Offer { resource: 9 }),
            Decision::Rejected
        );
        let last = l.next().unwrap();
        assert!(matches!(
            last.items.as_slice(),
            [Notice::Handoff {
                accepted: false,
                ..
            }]
        ));
        assert_eq!(l.next().unwrap(), last);
        assert!(!l.dispose(OP));
        assert!(l.ack(7, last.sequence));
        assert!(l.dispose(OP));
    }
    #[cfg(feature = "vt")]
    #[test]
    fn a_terminal_and_its_guard_are_admitted_together_or_not_at_all() {
        let id = |serial| OperationId { instance: 7, serial };
        let mut l = Ledger::new(7, 3);
        assert_eq!(l.open_pair(id(2), id(1)), Admission::Invalid);
        assert_eq!(l.open_pair(id(1), id(2)), Admission::Accepted);
        // One slot left: neither of the next pair is admitted.
        assert_eq!(l.open_pair(id(3), id(4)), Admission::Busy);
        assert_eq!(l.state(id(3)), None);
        assert_eq!(l.open_pair(id(3), id(1 << 63)), Admission::Invalid);
        assert_eq!(l.open_pair(id(2), id(5)), Admission::Duplicate);
        assert_eq!(l.state(id(5)), None);
        assert!(l.next().is_none());
        l.close(id(2), Outcome::Succeeded);
        let batch = l.next().unwrap();
        assert!(l.ack(7, batch.sequence));
        assert!(l.dispose(id(2)));
        assert_eq!(l.open_pair(id(3), id(4)), Admission::Accepted);
        assert_eq!(l.open_pair(id(4), id(6)), Admission::Duplicate);
        assert_eq!(l.open_pair(id(5), id(6)), Admission::Busy);
    }
    #[test]
    fn relay_auth_ends_at_the_first_answer_or_close_before_disposal() {
        use crate::network::bridge::{NetCall, NetReply, RelayAuth};
        for ended in [Outcome::Succeeded, Outcome::Cancelled, Outcome::TimedOut] {
            let mut ledger = Ledger::new(7, 1);
            let (send, mut reports) = tokio::sync::mpsc::unbounded_channel();
            let call = Pending {
                request: HostRequest::Net {
                    call: NetCall::StartLocalRelay {
                        relay: "relay".into(),
                        port: 1,
                        auth: RelayAuth::new(vec![7; 32]),
                    },
                },
                sink: None,
                settle: Some((42, send)),
            };
            let op = ledger.request(OP, call, Duration::ZERO).unwrap();
            let batch = ledger.next().unwrap();
            let Notice::Request { id, .. } = batch.items[0] else {
                panic!()
            };
            let auth_len = |l: &Ledger| {
                let HostRequest::Net {
                    call: NetCall::StartLocalRelay { auth, .. },
                } = &l.entries[&op].call.as_ref().unwrap().request
                else {
                    panic!()
                };
                auth.expose().len()
            };
            assert_eq!(auth_len(&ledger), 32);
            let answer = || HostAnswer::Net {
                reply: NetReply::Done,
            };
            match ended {
                Outcome::Succeeded => assert_eq!(ledger.answer(id, answer()), Decision::Accepted),
                Outcome::Cancelled => {
                    ledger.cancel(op);
                }
                _ => ledger.expire(Duration::from_secs(31)),
            }
            assert_eq!(auth_len(&ledger), 0);
            assert!(ledger.body(id).is_none());
            if ended != Outcome::Succeeded {
                assert_eq!(reports.try_recv().unwrap().settle, Settle::Overdue);
                assert!(!ledger.dispose(op));
                assert_eq!(ledger.answer(id, answer()), Decision::Rejected);
            }
            let report = reports.try_recv().unwrap();
            assert_eq!((report.due, report.serial), (42, op.serial));
            assert_eq!(
                report.settle,
                Settle::Answer(NetAnswer::Reply(NetReply::Done))
            );
            assert!(reports.try_recv().is_err());
            while let Some(batch) = ledger.next() {
                assert!(ledger.ack(7, batch.sequence));
            }
            assert!(ledger.dispose(op));
        }
    }
    #[test]
    fn finishing_a_ticket_reports_only_a_conversion() {
        let mut l = Ledger::new(7, 4);
        let mut seen = Vec::new();
        let mut drain = |l: &mut Ledger| {
            while let Some(batch) = l.next() {
                assert!(l.ack(7, batch.sequence));
                seen.extend(batch.items);
            }
            seen.clone()
        };
        let mut ask = |l: &mut Ledger| {
            let call = Pending {
                request: HostRequest::FileOpen {
                    uri: "t".into(),
                    mode: crate::files::local::OpenMode::Read,
                },
                sink: None,
                settle: None,
            };
            let op = l.request(OP, call, Duration::ZERO).unwrap();
            let id = drain(l)
                .into_iter()
                .find_map(|n| match n {
                    Notice::Request { id, .. } if id.owner == op => Some(id),
                    _ => None,
                })
                .unwrap();
            (op, id)
        };
        let (op, id) = ask(&mut l);
        assert!(!l.finish_ticket(op, true));
        assert_eq!(l.reply(id, PlatformReply::Offer { resource: 3 }), Decision::Accepted);
        assert!(l.finish_ticket(op, true));
        assert!(!l.finish_ticket(op, true));
        let (op, id) = ask(&mut l);
        assert_eq!(l.reply(id, PlatformReply::Offer { resource: 4 }), Decision::Accepted);
        assert!(!l.finish_ticket(op, false));
        let (op, id) = ask(&mut l);
        assert_eq!(l.reply(id, PlatformReply::Offer { resource: 5 }), Decision::Accepted);
        l.cancel(op);
        assert!(!l.finish_ticket(op, true));
        let mut releases: Vec<_> = drain(&mut l)
            .into_iter()
            .filter_map(|n| match n {
                Notice::Release { resource, .. } => Some(resource),
                _ => None,
            })
            .collect();
        releases.sort();
        // Only the unconsumed and the cancelled offers come back to the host.
        assert_eq!(releases, [4, 5]);
    }
    #[test]
    fn a_delivered_request_holds_capacity_until_reported() {
        let (mut l, id) = start();
        assert_eq!(l.cancel(OP).unwrap().phase, Phase::Revoked);
        let batch = l.next().unwrap();
        assert!(l.ack(7, batch.sequence));
        let next = OperationId { serial: 2, ..OP };
        assert_eq!(
            l.submit(next, ReplyKind::Handle, 1, Duration::MAX),
            Admission::Busy
        );
        assert_eq!(l.reply(id, PlatformReply::Abandoned), Decision::Rejected);
        assert!(l.dispose(OP));
        assert_eq!(
            l.submit(next, ReplyKind::Handle, 1, Duration::MAX),
            Admission::Accepted
        );
        assert_eq!(l.cancel(next).unwrap().phase, Phase::Reclaimed);
        assert!(
            !l.next()
                .unwrap()
                .items
                .iter()
                .any(|n| matches!(n, Notice::Request { .. }))
        );
    }
}
