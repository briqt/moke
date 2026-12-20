// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Ordered state synchronization. The store confirms a complete candidate
//! before the peer acknowledges it. A transport acknowledgment never implies
//! delivery to a display or approval for a terminal effect.

use crate::{
    Error, Grid, Input, Receipt, Reception, Result, Time, Transport, Update, Visibility,
    input::Journal, payload,
};
use std::collections::BTreeSet;

const FIN: u64 = u64::MAX;
const IDLE: u64 = 86_400_000;
const BUDGET: u64 = 10_000;
const RETRIES: u8 = 16;
const HEARTBEAT: u64 = 3000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    Active,
    Draining,
    /// The last committed screen is final. Keep answering duplicate
    /// shutdowns until the short linger expires.
    Linger,
    Finished,
    Interrupted,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Status {
    Connecting,
    Waiting,
    Online,
    NoContact,
    NoReply,
    Closing,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SendResult {
    Sent,
    Lost,
    TooLarge,
}

struct Candidate {
    base: u64,
    number: u64,
    discard: u64,
    changes: Vec<crate::Change>,
    visibility: Visibility,
}

struct Screens {
    retained: BTreeSet<u64>,
    latest: u64,
    floor: u64,
    pending: Option<Candidate>,
    full_since: Option<u64>,
}

impl Screens {
    fn new() -> Self {
        Self {
            retained: BTreeSet::from([0]),
            latest: 0,
            floor: 0,
            pending: None,
            full_since: None,
        }
    }

    fn apply(
        &mut self,
        c: Candidate,
        now: Time,
        store: &mut impl FnMut(Update<'_>) -> Receipt,
    ) -> Result<bool> {
        if c.number < self.floor || self.retained.contains(&c.number) {
            return Ok(false);
        }
        if !self.retained.contains(&c.base) {
            if c.number == FIN && c.base != FIN {
                self.pending = Some(c);
            }
            return Ok(false);
        }
        let floor = self.floor.max(c.discard);
        let publish = c.number > self.latest;
        let receipt = if self.retained.range(floor..).count() >= 128 {
            Receipt::Full
        } else {
            store(Update {
                base: c.base,
                number: c.number,
                discard: floor,
                publish,
                visibility: c.visibility,
                changes: &c.changes,
            })
        };
        match receipt {
            Receipt::Stored => {
                self.retained.retain(|n| *n >= floor);
                self.retained.insert(c.number);
                self.floor = floor;
                self.latest = self.latest.max(c.number);
                if publish {
                    self.full_since = None;
                }
                Ok(publish)
            }
            Receipt::Invalid => Err(Error::Malformed),
            Receipt::Full => {
                self.full_since.get_or_insert(now.runnable);
                if c.number == FIN {
                    self.pending = Some(c);
                }
                Ok(false)
            }
        }
    }
}

struct Flight {
    ack: u64,
}

pub struct Peer {
    transport: Transport,
    input: Journal,
    screens: Screens,
    phase: Phase,
    start: u64,
    contact: u64,
    replied: u64,
    first_on_path: u64,
    probe: bool,
    last_send: Option<u64>,
    dirty: Option<u64>,
    ack_due: Option<u64>,
    retry_after: u64,
    flight: Option<Flight>,
    fault: Option<Error>,
    local_close: bool,
    local_confirmed: bool,
    remote_deadline: Option<u64>,
    stop_at: Option<u64>,
    tries: u8,
    linger_until: u64,
}

impl Peer {
    /// The caller provides a blank Grid::INITIAL in its screen store.
    pub fn new(transport: Transport, size: Grid, now: Time) -> Result<Self> {
        let mut input = Journal::default();
        input.append(Input::Resize(size))?;
        Ok(Self {
            transport,
            input,
            screens: Screens::new(),
            phase: Phase::Active,
            start: now.elapsed,
            contact: now.elapsed,
            replied: now.elapsed,
            first_on_path: 1,
            probe: false,
            last_send: None,
            dirty: None,
            ack_due: None,
            retry_after: 0,
            flight: None,
            fault: None,
            local_close: false,
            local_confirmed: false,
            remote_deadline: None,
            stop_at: None,
            tries: 0,
            linger_until: 0,
        })
    }

    pub fn phase(&self) -> Phase {
        self.phase
    }
    /// Present when an interruption has a protocol or capacity cause.
    pub fn fault(&self) -> Option<Error> {
        self.fault
    }

    pub fn latest(&self) -> u64 {
        self.screens.latest
    }

    pub fn status(&self, now: Time) -> Status {
        if self.phase != Phase::Active {
            return Status::Closing;
        }
        if self.latest() == 0 {
            return if now.elapsed.saturating_sub(self.start) < 250 {
                Status::Connecting
            } else {
                Status::Waiting
            };
        }
        if now.elapsed.saturating_sub(self.contact) > 6500 {
            return Status::NoContact;
        }
        if now.elapsed.saturating_sub(self.replied) > BUDGET {
            return Status::NoReply;
        }
        Status::Online
    }

    pub fn input(&mut self, now: Time, event: Input<'_>) -> Result<()> {
        self.tick(now);
        if self.phase != Phase::Active {
            return Err(Error::Closed);
        }
        self.input.append(event)?;
        if self.input.changed() {
            self.dirty.get_or_insert(now.runnable);
        }
        Ok(())
    }

    /// Call only after permission and lease reconciliation. Old acknowledgments
    /// may release journal space but cannot prove a round trip on the new path.
    pub fn path_changed(&mut self, now: Time) {
        self.tick(now);
        self.transport.path_changed(now);
        if self.phase == Phase::Active {
            self.probe = true;
            self.first_on_path = FIN;
            self.retry_after = 0;
        }
    }

    pub fn close(&mut self, now: Time) {
        self.tick(now);
        if self.phase == Phase::Active {
            self.phase = Phase::Draining;
            self.local_close = true;
            self.stop_at = Some(now.runnable.saturating_add(BUDGET));
            self.retry_after = now.runnable;
            self.ack_due = Some(now.runnable);
        }
    }

    fn retention_deadline(&self) -> u64 {
        if self.latest() == 0 {
            self.start.saturating_add(15000)
        } else {
            self.contact.max(self.replied).saturating_add(IDLE)
        }
    }

    /// Expiration wins ties with arriving packets. Missing shutdown bases
    /// have a fixed elapsed-time bound independent of the send retry budget.
    pub fn tick(&mut self, now: Time) {
        self.transport.expire(now);
        match self.phase {
            Phase::Finished | Phase::Interrupted => return,
            Phase::Linger => {
                if now.elapsed >= self.linger_until {
                    self.phase = Phase::Finished;
                }
                return;
            }
            Phase::Active if now.elapsed >= self.retention_deadline() => {
                self.phase = Phase::Interrupted
            }
            _ => {}
        }
        if self.remote_deadline.is_some_and(|by| now.elapsed >= by)
            || self.stop_at.is_some_and(|by| now.runnable >= by)
        {
            self.phase = Phase::Interrupted;
        }
        if self
            .screens
            .full_since
            .is_some_and(|at| now.runnable.saturating_sub(at) >= BUDGET)
        {
            self.fault = Some(Error::Limit);
            self.phase = Phase::Interrupted;
        }
        if self.phase == Phase::Interrupted {
            self.screens.pending = None;
        }
    }

    /// The callback must atomically reserve storage and delivery before
    /// returning Stored. It may be called twice when a missing base arrives.
    pub fn receive(
        &mut self,
        now: Time,
        current_path: bool,
        visibility: Visibility,
        packet: &[u8],
        mut store: impl FnMut(Update<'_>) -> Receipt,
    ) -> Result<()> {
        self.tick(now);
        if matches!(self.phase, Phase::Interrupted | Phase::Finished) {
            return Ok(());
        }
        let result = match self
            .transport
            .receive(now, current_path, visibility, packet)
        {
            Ok(Some(r)) => self.accept(now, r, &mut store),
            Ok(None) => Ok(()),
            Err(Error::Limit) => {
                self.screens.full_since.get_or_insert(now.runnable);
                Ok(())
            }
            Err(e) => Err(e),
        };
        if let Err(error) = result
            && self.phase != Phase::Linger
        {
            self.fault = Some(error);
            self.phase = Phase::Interrupted;
            self.screens.pending = None;
        }
        result
    }

    fn schedule_ack(&mut self, deadline: u64) {
        self.ack_due = Some(self.ack_due.map_or(deadline, |d| d.min(deadline)));
    }

    fn accept(
        &mut self,
        now: Time,
        r: Reception,
        store: &mut impl FnMut(Update<'_>) -> Receipt,
    ) -> Result<()> {
        let msg = r.instruction;
        let shutdown = msg.new == FIN;
        if self.phase == Phase::Linger {
            if shutdown {
                self.schedule_ack(now.runnable);
            }
            return Ok(());
        }
        let changes = payload::host(&msg.diff)?;
        if self.input.acknowledge(msg.ack) {
            if r.fresh && msg.ack >= self.first_on_path {
                self.replied = now.elapsed;
            }
            if self.input.changed() {
                self.dirty.get_or_insert(now.runnable);
            }
        }
        if shutdown && self.latest() != FIN {
            self.phase = Phase::Draining;
            self.remote_deadline
                .get_or_insert(now.elapsed.saturating_add(BUDGET));
            // A retransmission must not restore eligibility lost while
            // waiting for an earlier screen or storage reservation.
            if let Some(tail) = &mut self.screens.pending
                && tail.visibility != r.visibility
            {
                tail.visibility = Visibility(None);
            }
        }
        if self.local_close && self.tries > 0 && msg.ack == FIN {
            self.local_confirmed = true;
            if self.remote_deadline.is_none() && self.latest() != FIN {
                self.phase = Phase::Finished;
                return Ok(());
            }
        }
        if self.latest() == FIN || self.local_close && self.remote_deadline.is_none() {
            return Ok(());
        }
        let candidate = Candidate {
            base: msg.old,
            number: msg.new,
            discard: msg.discard,
            changes,
            visibility: if shutdown {
                self.screens
                    .pending
                    .as_ref()
                    .map_or(r.visibility, |c| c.visibility)
            } else {
                r.visibility
            },
        };
        let advanced = self.screens.apply(candidate, now, store)?;
        if advanced && r.fresh {
            self.contact = now.elapsed;
        }
        if shutdown || !msg.diff.is_empty() || !self.screens.retained.contains(&msg.new) {
            self.schedule_ack(now.runnable.saturating_add(100));
        }
        if (!shutdown || msg.old == FIN)
            && let Some(mut tail) = self.screens.pending.take()
        {
            if tail.visibility != r.visibility {
                tail.visibility = Visibility(None);
            }
            self.screens.apply(tail, now, store)?;
        }
        if self.latest() == FIN {
            self.screens.pending = None;
            self.remote_deadline = None;
            self.stop_at = Some(now.runnable.saturating_add(BUDGET));
            self.tries = 0;
            self.retry_after = now.runnable;
            self.schedule_ack(now.runnable);
        }
        Ok(())
    }

    fn due(&self, now: Time) -> u64 {
        let mut due = self.ack_due.unwrap_or(FIN);
        match self.phase {
            Phase::Active => {
                let Some(last) = self.last_send else {
                    return 0;
                };
                if self.probe {
                    return 0;
                }
                due = due.min(last.saturating_add(HEARTBEAT));
                if let Some(dirty) = self.dirty
                    && self.input.changed()
                {
                    due = due.min(
                        dirty
                            .saturating_add(1)
                            .max(last.saturating_add(self.transport.interval_ms())),
                    );
                }
                if self.input.pending() && now.elapsed.saturating_sub(self.replied) < BUDGET {
                    due = due.min(last.saturating_add(self.transport.rto_ms() + 100));
                }
            }
            Phase::Draining => {
                if self.tries >= RETRIES {
                    return FIN;
                }
                if let Some(last) = self.last_send {
                    let interval = if self.local_close || self.latest() == FIN {
                        self.transport.interval_ms()
                    } else {
                        HEARTBEAT
                    };
                    due = due.min(last.saturating_add(interval));
                }
            }
            Phase::Linger => {}
            _ => return FIN,
        }
        due.max(self.retry_after)
    }

    /// Delay to the next protocol action. Re-evaluate after every event or wake.
    pub fn delay_ms(&self, now: Time) -> Option<u64> {
        let mut delay = match self.phase {
            Phase::Active => self.retention_deadline().saturating_sub(now.elapsed),
            Phase::Draining => self
                .remote_deadline
                .map_or(FIN, |by| by.saturating_sub(now.elapsed))
                .min(
                    self.stop_at
                        .map_or(FIN, |by| by.saturating_sub(now.runnable)),
                ),
            Phase::Linger => self.linger_until.saturating_sub(now.elapsed),
            _ => return None,
        };
        if self.phase == Phase::Active {
            let next = if self.latest() == 0 {
                self.start.saturating_add(250)
            } else {
                [
                    self.contact.saturating_add(6501),
                    self.replied.saturating_add(BUDGET + 1),
                ]
                .into_iter()
                .filter(|t| *t > now.elapsed)
                .min()
                .unwrap_or(FIN)
            };
            if next > now.elapsed {
                delay = delay.min(next - now.elapsed);
            }
        }
        if let Some(start) = self.screens.full_since
            && self.phase != Phase::Linger
        {
            delay = delay.min(start.saturating_add(BUDGET).saturating_sub(now.runnable));
        }
        if self.flight.is_none() {
            delay = delay.min(self.due(now).saturating_sub(now.runnable));
        }
        Some(delay)
    }

    /// Supply 0..=16 bytes of fresh padding. Report the outcome of this
    /// batch before polling for another. Sequence numbers are never returned.
    pub fn poll(&mut self, now: Time, chaff: &[u8]) -> Result<Option<Vec<Vec<u8>>>> {
        self.tick(now);
        let due = self.due(now);
        if self.flight.is_some() || due == FIN || due > now.runnable {
            return Ok(None);
        }
        if chaff.len() > 16 {
            return Err(Error::Limit);
        }
        let ack = self.latest();
        let frame = if self.phase == Phase::Active {
            let can_extend = self.last_send.is_none()
                || self.dirty.is_some_and(|t| now.runnable > t)
                    && self.last_send.is_some_and(|s| {
                        now.runnable >= s.saturating_add(self.transport.interval_ms())
                    });
            let inst = self.input.frame(ack, can_extend, self.probe)?;
            if self.probe {
                self.first_on_path = inst.new;
                self.probe = false;
            }
            if can_extend {
                self.dirty = None;
            }
            inst
        } else {
            let request = self.local_close && !self.local_confirmed;
            self.input.closing(ack, request)?
        };
        let packets = self.transport.seal(now, &frame, chaff)?;
        self.ack_due = None;
        self.last_send = Some(now.runnable);
        if self.phase == Phase::Draining && (frame.new == FIN || ack == FIN) {
            self.tries += 1;
        }
        self.flight = Some(Flight { ack });
        Ok(Some(packets))
    }

    pub fn sent(&mut self, now: Time, result: SendResult) {
        let Some(flight) = self.flight.take() else {
            return;
        };
        self.tick(now);
        if matches!(
            self.phase,
            Phase::Finished | Phase::Interrupted | Phase::Linger
        ) {
            return;
        }
        if result == SendResult::TooLarge {
            self.transport.reduce_mtu();
        }
        if result != SendResult::Sent
            && (self.phase == Phase::Active || flight.ack == FIN || self.latest() != FIN)
        {
            self.retry_after = now.runnable.saturating_add(self.transport.interval_ms());
            self.schedule_ack(self.retry_after);
        }
        if flight.ack == FIN && result == SendResult::Sent {
            self.phase = Phase::Linger;
            self.linger_until = now.elapsed.saturating_add(1000);
            return;
        }
        // Allow the last request a reply interval before giving up.
        if self.tries >= RETRIES && self.remote_deadline.is_none() {
            let limit = now.runnable.saturating_add(self.transport.interval_ms());
            self.stop_at = Some(self.stop_at.unwrap_or(limit).min(limit));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{Change, Instruction};
    use zeroize::Zeroizing;

    fn at(ms: u64) -> Time {
        Time {
            elapsed: ms,
            runnable: ms,
        }
    }
    fn peer() -> Peer {
        let t = Transport::new(Zeroizing::new(vec![b'A'; 22]), at(0)).unwrap();
        Peer::new(t, Grid::INITIAL, at(0)).unwrap()
    }
    fn packet(base: u64, number: u64, ack: u64) -> Reception {
        Reception {
            instruction: Instruction {
                old: base,
                new: number,
                ack,
                discard: 0,
                diff: vec![],
            },
            visibility: Visibility(Some(1)),
            fresh: true,
        }
    }
    fn sent(p: &mut Peer, at: Time) {
        assert!(p.poll(at, &[]).unwrap().is_some());
        p.sent(at, SendResult::Sent);
    }

    #[test]
    fn commit_before_ack_and_only_exact_sent_prefixes_retire() {
        let mut p = peer();
        sent(&mut p, at(0));
        p.accept(at(1), packet(0, 3, 2), &mut |_| Receipt::Full)
            .unwrap();
        assert_eq!(p.latest(), 0);
        assert!(p.input.pending());
        p.accept(at(2), packet(0, 3, 0), &mut |_| Receipt::Stored)
            .unwrap();
        let mut update = packet(0, 5, 0);
        update.instruction.diff = vec![10, 5, 18, 3, 34, 1, b'A'];
        p.accept(at(3), update, &mut |u| {
            assert!(u.publish && u.base == 0);
            assert!(matches!(u.changes,[Change::Draw(s)] if s==b"A"));
            Receipt::Stored
        })
        .unwrap();
        p.accept(at(4), packet(0, 4, 0), &mut |u| {
            assert!(!u.publish);
            Receipt::Stored
        })
        .unwrap();
        assert_eq!(p.latest(), 5);
        p.accept(at(5), packet(0, 5, 1), &mut |_| panic!("duplicate"))
            .unwrap();
        assert!(!p.input.pending());
        p.input(at(6), Input::Keys(b"abc")).unwrap();
        sent(&mut p, at(101));
        assert!(!p.input.pending());
        sent(&mut p, at(351));
        assert!(p.input.pending());
        p.accept(at(352), packet(7, 8, 3), &mut |_| panic!("missing base"))
            .unwrap();
        assert!(!p.input.pending());
        assert_eq!(p.latest(), 5);
        let mut advance = packet(5, 8, 3);
        advance.instruction.discard = 5;
        p.accept(at(353), advance, &mut |_| Receipt::Stored)
            .unwrap();
        assert!(!p.screens.retained.contains(&4));
        p.accept(at(354), packet(4, 9, 3), &mut |_| panic!("discarded base"))
            .unwrap();
        assert_eq!(p.latest(), 8);
    }

    #[test]
    fn missing_shutdown_base_has_one_deadline_and_never_fakes_an_ack() {
        for first in [FIN, 3] {
            let mut p = peer();
            sent(&mut p, at(0));
            p.accept(at(10), packet(0, 1, 1), &mut |_| Receipt::Stored)
                .unwrap();
            p.accept(at(20), packet(first, FIN, 1), &mut |_| panic!())
                .unwrap();
            assert_eq!(p.phase(), Phase::Draining);
            assert_eq!(p.input(at(21), Input::Keys(b"late")), Err(Error::Closed));
            sent(&mut p, at(120));
            assert_eq!(p.latest(), 1);
            p.accept(at(500), packet(FIN, FIN, 1), &mut |_| panic!())
                .unwrap();
            p.tick(Time {
                elapsed: 10020,
                runnable: 501,
            });
            assert_eq!(p.phase(), Phase::Interrupted);
            assert_eq!(p.latest(), 1);
        }
        for first in [FIN, 3] {
            let mut p = peer();
            let mut committed = vec![];
            let mut store = |u: Update<'_>| {
                committed.push(u.number);
                Receipt::Stored
            };
            p.accept(at(1), packet(first, FIN, 0), &mut store).unwrap();
            p.accept(at(2), packet(FIN, FIN, 0), &mut store).unwrap();
            p.accept(at(3), packet(0, 3, 0), &mut store).unwrap();
            if first == FIN {
                p.accept(at(4), packet(3, FIN, 0), &mut store).unwrap();
            }
            assert_eq!(p.latest(), FIN);
            sent(&mut p, at(5));
            assert_eq!(p.phase(), Phase::Linger);
            p.accept(at(6), packet(3, FIN, 0), &mut store).unwrap();
            sent(&mut p, at(6));
            p.tick(at(1005));
            assert_eq!(p.phase(), Phase::Finished);
            assert_eq!(committed, [3, FIN]);
        }
    }

    #[test]
    fn deadlines_keep_suspend_separate_from_pacing() {
        let mut p = peer();
        sent(&mut p, at(0));
        assert_eq!(p.delay_ms(at(0)), Some(250));
        assert_eq!(p.status(at(250)), Status::Waiting);
        assert_eq!(p.delay_ms(at(250)), Some(850));
        sent(&mut p, at(1100));
        p.tick(at(15000));
        assert_eq!(p.phase(), Phase::Interrupted);
        let mut p = peer();
        sent(&mut p, at(0));
        p.accept(at(100), packet(0, 1, 1), &mut |_| Receipt::Stored)
            .unwrap();
        assert_eq!(p.delay_ms(at(100)), Some(2900));
        sent(&mut p, at(3000));
        p.path_changed(at(3010));
        sent(&mut p, at(3010));
        p.accept(at(3020), packet(0, 1, 2), &mut |_| panic!())
            .unwrap();
        assert_eq!(p.replied, 100);
        p.accept(at(3030), packet(0, 1, 3), &mut |_| panic!())
            .unwrap();
        assert_eq!(p.replied, 3030);
        assert_eq!(p.status(at(6601)), Status::NoContact);
        p.accept(at(14000), packet(1, 2, 3), &mut |_| Receipt::Stored)
            .unwrap();
        assert_eq!(p.status(at(14000)), Status::NoReply);
        p.tick(Time {
            elapsed: IDLE + 13999,
            runnable: 14000,
        });
        assert_eq!(p.phase(), Phase::Active);
        p.tick(Time {
            elapsed: IDLE + 14000,
            runnable: 14000,
        });
        assert_eq!(p.phase(), Phase::Interrupted);
        let mut p = peer();
        p.close(at(0));
        for i in 0..16 {
            sent(&mut p, at(i * 250));
        }
        assert_eq!(p.phase(), Phase::Draining);
        p.accept(at(3999), packet(0, 1, FIN), &mut |_| panic!())
            .unwrap();
        assert_eq!(p.phase(), Phase::Finished);
    }

    #[test]
    fn operation_envelopes_are_bounded_and_unambiguous() {
        let mut data = vec![10, 4, 58, 2, 64, 4, 10, 6, 26, 4, 40, 80, 48, 24];
        assert!(matches!(
            payload::host(&data).unwrap().as_slice(),
            [Change::Echo(4), Change::Resize(Grid::INITIAL)]
        ));
        for bad in [
            &[10, 2, 34, 0][..],
            &[10, 4, 58, 2, 64],
            &[10, 4, 18, 0, 26, 0],
        ] {
            assert!(payload::host(bad).is_err());
        }
        data.extend([10, 4, 58, 2, 64, 1].repeat(8191));
        assert!(matches!(payload::host(&data), Err(Error::Limit)));
        assert!(matches!(
            Instruction::decode(&[8, 1, 16, 0, 24, 1, 32, 0, 40, 0]),
            Err(Error::Version)
        ));
    }
}
