// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Reliable, single-consumer delivery. No I/O runs during a transition.
use crate::{executor::Phase, projection::Views};
use std::{
    collections::{BTreeMap, VecDeque},
    time::Duration,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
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
    /// The original attempt was revoked. Close before acknowledging Handoff.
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
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct OperationState {
    pub outcome: Outcome,
    pub phase: Phase,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Notice {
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
    fn owner(self) -> OperationId {
        match self {
            Self::Request { id, .. }
            | Self::Interrupt { id }
            | Self::Handoff { id, .. }
            | Self::Release { id, .. } => id.owner,
            Self::Result { op, .. } | Self::Terminal { op, .. } => op,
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
    instance: u64,
    high: u64,
    generation: u64,
    sequence: u64,
    slots: usize,
    entries: BTreeMap<OperationId, Entry>,
    waiting: VecDeque<Notice>,
    outstanding: Option<ControlBatch>,
    pub(crate) views: Views,
}

// All records contain only bounded scalars. One slot covers the full lifecycle,
// including a late offer, its disposition and the final release.
const NOTICES_PER_SLOT: usize = 6;
const MAX_BATCH: usize = 32;

impl Ledger {
    pub(crate) fn new(instance: u64, slots: usize) -> Self {
        Self {
            instance,
            high: 0,
            generation: 0,
            sequence: 0,
            slots,
            entries: BTreeMap::new(),
            waiting: VecDeque::with_capacity(slots * NOTICES_PER_SLOT),
            outstanding: None,
            views: Views::default(),
        }
    }
    pub(crate) fn submit(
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
        self.high = op.serial;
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

    pub(crate) fn has_delivery(&self) -> bool {
        self.outstanding.is_some() || !self.waiting.is_empty()
    }
    pub(crate) fn state(&self, op: OperationId) -> Option<OperationState> {
        self.entries.get(&op).map(Entry::state)
    }

    pub(crate) fn deadline(&self) -> Option<Duration> {
        self.entries
            .values()
            .filter(|e| e.outcome == Outcome::Pending)
            .map(|e| e.deadline)
            .min()
    }
    pub(crate) fn expire(&mut self, now: Duration) {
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
        self.close(op, Outcome::Cancelled);
        self.state(op)
    }

    fn close(&mut self, op: OperationId, reason: Outcome) {
        let Some(e) = self.entries.get_mut(&op) else {
            return;
        };
        if e.closed {
            return;
        }
        e.closed = true;
        if e.outcome == Outcome::Pending {
            e.outcome = reason;
            if e.executing() {
                self.waiting.push_back(Notice::Interrupt { id: e.id });
            } else {
                self.waiting
                    .retain(|n| !matches!(n,Notice::Request{id,..} if id.owner==op));
            }
            self.waiting.push_back(Notice::Result {
                op,
                outcome: reason,
            });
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
        if self.waiting.is_empty() {
            return None;
        }
        let items: Vec<_> = self
            .waiting
            .drain(..self.waiting.len().min(MAX_BATCH))
            .collect();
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

    /// Confirm handoffs with the batch. Rejecting a resource requires the host
    /// to close it before acknowledgement; Release has the same requirement.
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
            let op = item.owner();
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
                .any(|n| n.owner() == op)
        {
            return false;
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
