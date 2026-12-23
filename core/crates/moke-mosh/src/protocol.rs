// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Ordered state synchronization. The store confirms a complete candidate
//! before the peer acknowledges it. A transport acknowledgment never implies
//! delivery to a display or approval for a terminal effect.

use crate::{
    Error, Grid, Input, Receipt, Reception, Result, Time, Transport, Update, Visibility,
    input::{Journal, Reservation},
    payload,
};
use std::collections::{BTreeMap, BTreeSet};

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

/// A validated instruction with its display operations decoded off the I/O path.
#[cfg_attr(test, derive(Debug, PartialEq))]
pub struct Decoded {
    reception: Reception,
    changes: Vec<crate::Change>,
}

impl crate::Assembly {
    pub fn expand(self) -> Result<Decoded> {
        Decoded::new(self.decode()?)
    }

    /// Expands a small datagram that holds little, which takes a short time
    /// whatever a peer puts in. Everything else comes back for `expand`.
    pub fn glance(self) -> std::result::Result<Result<Decoded>, Self> {
        match self.peek() {
            Some(reception) => Ok(reception.and_then(Decoded::new)),
            None => Err(self),
        }
    }
}

impl Decoded {
    fn new(reception: Reception) -> Result<Self> {
        let changes = payload::host(&reception.instruction.diff)?;
        Ok(Self { reception, changes })
    }
}

/// One store transaction. Finish this before starting the next instruction.
/// Time, path changes, sends and cancellation can still advance independently.
pub struct Pending {
    candidate: Candidate,
    fresh: bool,
    retry_tail: bool,
    ack_due: Option<u64>,
}

impl Pending {
    pub fn base(&self) -> u64 {
        self.candidate.base
    }
    pub fn changes(&self) -> &[crate::Change] {
        &self.candidate.changes
    }
}

struct Screens {
    retained: BTreeSet<u64>,
    latest: u64,
    floor: u64,
    pending: Option<Candidate>,
    full_since: Option<u64>,
    // A rejected candidate may return with a different base or visibility.
    evidence: BTreeMap<u64, Visibility>,
    revoked_through: u64,
}

impl Screens {
    fn new() -> Self {
        Self {
            retained: BTreeSet::from([0]),
            latest: 0,
            floor: 0,
            pending: None,
            full_since: None,
            evidence: BTreeMap::new(),
            revoked_through: 0,
        }
    }

    fn eligibility(&mut self, number: u64, seen: Visibility) -> Visibility {
        if number <= self.revoked_through {
            return Visibility(None);
        }
        if !self.evidence.contains_key(&number) && self.evidence.len() >= 128 {
            // Retire a whole prefix rather than granting a fresh epoch
            // to a retry whose original evidence can no longer be kept.
            let (oldest, _) = self.evidence.pop_first().unwrap();
            self.revoked_through = oldest;
            if number <= oldest {
                return Visibility(None);
            }
        }
        let first = self.evidence.entry(number).or_insert(seen);
        if *first != seen {
            *first = Visibility(None);
        }
        *first
    }

    fn apply(
        &mut self,
        mut c: Candidate,
        now: Time,
        store: &mut impl FnMut(Update<'_>) -> Receipt,
    ) -> Result<bool> {
        if c.number < self.floor || self.retained.contains(&c.number) {
            return Ok(false);
        }
        c.visibility = self.eligibility(c.number, c.visibility);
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
                self.evidence.retain(|&n, _| n >= floor && n != c.number);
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

enum Flight {
    State(Reservation),
    Request,
    Reply { terminal: bool },
}

struct Retry {
    batch: Reservation,
    failed_at: u64,
}

// Probes always allocate a fresh state number. Keep their scheduling
// separate from the ordinary input prefix awaiting retransmission.
enum Probe {
    Ready,
    FailedAt(u64),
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
    probe: Option<Probe>,
    /// When the way to the peer may have opened again.
    woken: u64,
    last_send: Option<u64>,
    dirty: Option<u64>,
    ack_due: Option<u64>,
    last_input: Option<u64>,
    retry: Option<Retry>,
    flight: Option<Flight>,
    fault: Option<Error>,
    local_close: bool,
    local_confirmed: bool,
    request_sent: bool,
    reply_deadline: Option<u64>,
    replies: u8,
    remote_deadline: Option<u64>,
    local_deadline: Option<u64>,
    requests: u8,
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
            probe: None,
            woken: now.elapsed,
            last_send: None,
            dirty: None,
            ack_due: None,
            last_input: None,
            retry: None,
            flight: None,
            fault: None,
            local_close: false,
            local_confirmed: false,
            request_sent: false,
            reply_deadline: None,
            replies: 0,
            remote_deadline: None,
            local_deadline: None,
            requests: 0,
            linger_until: 0,
        })
    }

    /// Identifier of the most recently sealed datagram group.
    pub fn last_group(&self) -> u64 {
        self.transport.group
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

    /// Elapsed time since the missing progress, not time since the hint appeared.
    pub fn status_with_age(&self, now: Time) -> (Status, u64) {
        let status = self.status(now);
        let since = match status {
            Status::Waiting => self.start,
            Status::NoContact => self.contact,
            Status::NoReply => self.replied,
            Status::Connecting | Status::Online | Status::Closing => now.elapsed,
        };
        (status, now.elapsed.saturating_sub(since))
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
            self.probe = Some(Probe::Ready);
            self.first_on_path = FIN;
        }
    }

    /// The network or the application has just come back. For a while a send
    /// that fails is repeated soon, however long there was no reply.
    pub fn woken(&mut self, now: Time) {
        self.woken = now.elapsed;
    }

    pub fn close(&mut self, now: Time) {
        self.tick(now);
        if self.phase == Phase::Active {
            self.phase = Phase::Draining;
            self.local_close = true;
            self.local_deadline = Some(now.runnable.saturating_add(BUDGET));
            self.retry = None;
            self.ack_due = Some(now.runnable);
        }
    }

    /// Stops waiting for a repeated shutdown to answer. The outcome is the one
    /// the wait would have ended with.
    pub fn settle(&mut self) {
        if self.phase == Phase::Linger {
            self.phase = if self.local_close && !self.local_confirmed {
                Phase::Interrupted
            } else {
                Phase::Finished
            };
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
                    self.settle();
                }
                return;
            }
            Phase::Active if now.elapsed >= self.retention_deadline() => {
                if self.latest() == 0 {
                    self.fault = Some(Error::NoAnswer);
                }
                self.phase = Phase::Interrupted
            }
            _ => {}
        }
        if self.drain_delay(now) == Some(0) {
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
        if let Some(group) = self.collect(now, current_path, visibility, packet)? {
            let mut work = self.begin(now, true, group.expand())?;
            while let Some(item) = work {
                work = self.finish(now, item, true, &mut store)?;
            }
        }
        Ok(())
    }

    /// The key bytes the peer had passed on for some time when it made the
    /// echo report `number`: their effect should show on the screen that
    /// carries it. Never too many, and never fewer than before. Ask once a
    /// screen is about to be shown, in the order of the screens. None is a
    /// report no correct peer makes. It changes nothing here.
    pub fn echoed(&mut self, number: u64) -> Option<u64> {
        self.input.echoed(number, self.phase == Phase::Active)
    }

    /// Pause between sends: half the smoothed round trip, within limits.
    pub fn interval_ms(&self) -> u64 {
        self.transport.interval_ms()
    }

    pub fn last_reply(&self) -> u64 {
        self.replied
    }

    pub fn interrupt(&mut self, error: Error) {
        if !matches!(self.phase, Phase::Finished | Phase::Interrupted) {
            self.fault = Some(error);
            self.phase = Phase::Interrupted;
            self.screens.pending = None;
        }
    }

    fn failure<T>(&mut self, now: Time, error: Error) -> Result<Option<T>> {
        if error == Error::Limit {
            self.screens.full_since.get_or_insert(now.runnable);
            return Ok(None);
        }
        if self.phase != Phase::Linger {
            self.interrupt(error);
        }
        Err(error)
    }

    /// Sample visibility when taking the datagram, before queuing any work.
    pub fn collect(
        &mut self,
        now: Time,
        current_path: bool,
        visibility: Visibility,
        packet: &[u8],
    ) -> Result<Option<crate::Assembly>> {
        self.tick(now);
        if matches!(self.phase, Phase::Interrupted | Phase::Finished) {
            return Ok(None);
        }
        match self
            .transport
            .collect(now, current_path, visibility, packet)
        {
            Ok(group) => Ok(group),
            Err(error) => self.failure(now, error),
        }
    }

    fn schedule_ack(&mut self, deadline: u64) {
        self.ack_due = Some(self.ack_due.map_or(deadline, |d| d.min(deadline)));
    }

    #[cfg(test)]
    fn accept(
        &mut self,
        now: Time,
        r: Reception,
        store: &mut impl FnMut(Update<'_>) -> Receipt,
    ) -> Result<()> {
        let mut work = self.begin(now, true, Decoded::new(r))?;
        while let Some(item) = work {
            work = self.finish(now, item, true, &mut *store)?;
        }
        Ok(())
    }

    /// Recheck the path after expansion. A valid shutdown closes input
    /// immediately, even if restoring its base will require another worker.
    pub fn begin(
        &mut self,
        now: Time,
        same_path: bool,
        decoded: Result<Decoded>,
    ) -> Result<Option<Pending>> {
        self.tick(now);
        if matches!(self.phase, Phase::Interrupted | Phase::Finished) {
            return Ok(None);
        }
        let Decoded {
            reception: mut r,
            changes,
        } = match decoded {
            Ok(item) => item,
            Err(error) => return self.failure(now, error),
        };
        r.fresh &= same_path;
        let msg = r.instruction;
        let shutdown = msg.new == FIN;
        if self.local_close && self.request_sent && msg.ack == FIN {
            self.local_confirmed = true;
        }
        if self.phase == Phase::Linger {
            if shutdown {
                self.schedule_ack(now.runnable);
            }
            return Ok(None);
        }
        if self.input.acknowledge(msg.ack) {
            if self
                .retry
                .as_ref()
                .is_some_and(|r| self.input.covered(r.batch))
            {
                self.retry = None;
            }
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
            self.retry = None;
        }
        if self.latest() == FIN {
            return Ok(None);
        }
        if self.local_close && self.remote_deadline.is_none() {
            if self.local_confirmed {
                self.phase = Phase::Finished;
            }
            return Ok(None);
        }
        let candidate = Candidate {
            base: msg.old,
            number: msg.new,
            discard: msg.discard,
            changes,
            visibility: r.visibility,
        };
        let deadline = now.runnable.saturating_add(100);
        if shutdown || !msg.diff.is_empty() || !self.screens.retained.contains(&msg.old) {
            self.schedule_ack(deadline);
        }
        Ok(Some(Pending {
            candidate,
            ack_due: (!msg.diff.is_empty()).then_some(deadline),
            fresh: r.fresh,
            retry_tail: !shutdown || msg.old == FIN,
        }))
    }

    /// Discard late work before the atomic store callback. One ordinary
    /// state can unblock a retained final state, never a chain of jobs.
    pub fn finish(
        &mut self,
        now: Time,
        work: Pending,
        same_path: bool,
        mut store: impl FnMut(Update<'_>) -> Receipt,
    ) -> Result<Option<Pending>> {
        self.tick(now);
        if !matches!(self.phase, Phase::Active | Phase::Draining)
            || self.local_close && self.remote_deadline.is_none()
        {
            return Ok(None);
        }
        let seen = work.candidate.visibility;
        let number = work.candidate.number;
        let advanced = match self.screens.apply(work.candidate, now, &mut store) {
            Ok(advanced) => advanced,
            Err(error) => return self.failure(now, error),
        };
        // A send during restoration could only acknowledge the old screen.
        if advanced && let Some(deadline) = work.ack_due {
            self.schedule_ack(deadline);
        }
        if advanced && work.fresh && same_path {
            self.contact = now.elapsed;
        }
        if !self.screens.retained.contains(&number) {
            self.schedule_ack(now.runnable.saturating_add(100));
        }
        if work.retry_tail
            && let Some(mut tail) = self.screens.pending.take()
        {
            if tail.visibility != seen {
                tail.visibility = Visibility(None);
            }
            return Ok(Some(Pending {
                candidate: tail,
                fresh: false,
                retry_tail: false,
                ack_due: None,
            }));
        }
        if self.latest() == FIN {
            self.screens.pending = None;
            self.remote_deadline = None;
            self.reply_deadline = Some(now.runnable.saturating_add(BUDGET));
            self.retry = None;
            self.schedule_ack(now.runnable);
        }
        Ok(None)
    }

    // Once a remote shutdown is observed, its recovery and final reply
    // deadlines are independent of the remaining local request budget.
    fn drain_delay(&self, now: Time) -> Option<u64> {
        if let Some(by) = self.remote_deadline {
            return Some(by.saturating_sub(now.elapsed));
        }
        self.reply_deadline
            .or(self.local_deadline)
            .map(|by| by.saturating_sub(now.runnable))
    }

    fn input_due(&self) -> u64 {
        let Some(last) = self.last_input else {
            return 0;
        };
        if let Some(dirty) = self.dirty
            && self.input.changed()
        {
            dirty
                .saturating_add(1)
                .max(last.saturating_add(self.transport.interval_ms()))
        } else {
            FIN
        }
    }

    fn due(&self, now: Time) -> u64 {
        let ack = self.ack_due.unwrap_or(FIN);
        let last = self.last_send.unwrap_or(0);
        match self.phase {
            Phase::Active => {
                let failed_at = match &self.probe {
                    Some(Probe::Ready) => return 0,
                    Some(Probe::FailedAt(at)) => Some(*at),
                    None => self.retry.as_ref().map(|r| r.failed_at),
                };
                let stalled = now.elapsed.saturating_sub(self.replied) >= BUDGET;
                if let Some(at) = failed_at {
                    let quiet = now.elapsed.saturating_sub(self.woken) >= BUDGET;
                    let backoff = if stalled && quiet {
                        HEARTBEAT
                    } else {
                        self.transport.interval_ms()
                    };
                    return ack.min(at.saturating_add(backoff));
                }
                let again = if !self.input.pending() || stalled {
                    last.saturating_add(HEARTBEAT)
                } else {
                    // If any state was overdue at the last send, it is unknown
                    // whether anything arrives. Input is then repeated at the
                    // pace of new input. After a pause that state is the last
                    // heartbeat or empty acknowledgment, which the peer does
                    // not answer by itself.
                    let pause = self.transport.rto_ms() + 100;
                    let since = self.input.waiting_since().unwrap_or(last);
                    last.saturating_add(if since.saturating_add(pause) <= last {
                        self.transport.interval_ms()
                    } else {
                        pause
                    })
                };
                ack.min(self.input_due()).min(again)
            }
            Phase::Draining if self.remote_deadline.is_some() => {
                ack.min(last.saturating_add(HEARTBEAT))
            }
            Phase::Draining if self.latest() == FIN || self.requests < RETRIES => {
                ack.min(last.saturating_add(self.transport.interval_ms()))
            }
            Phase::Linger => ack,
            _ => FIN,
        }
    }

    /// Delay to the next protocol action. Re-evaluate after every event or wake.
    pub fn delay_ms(&self, now: Time) -> Option<u64> {
        let timer = self.timer_ms(now)?;
        Some(if self.flight.is_none() {
            timer.min(self.due(now).saturating_sub(now.runnable))
        } else {
            timer
        })
    }

    /// Deadlines that remain active while the path cannot send.
    pub fn timer_ms(&self, now: Time) -> Option<u64> {
        let mut delay = match self.phase {
            Phase::Active => self.retention_deadline().saturating_sub(now.elapsed),
            Phase::Draining => self.drain_delay(now).unwrap_or(FIN),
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
        let (frame, flight) = if self.phase == Phase::Active {
            let extend = now.runnable >= self.input_due();
            let retry = self.retry.as_ref().map(|r| r.batch);
            let (frame, batch) = self
                .input
                .prepare(ack, extend, self.probe.is_some(), retry)?;
            (frame, Flight::State(batch))
        } else if self.local_close && self.remote_deadline.is_none() && ack != FIN {
            (self.input.closing(ack, true)?, Flight::Request)
        } else {
            (
                self.input.closing(ack, false)?,
                Flight::Reply {
                    terminal: ack == FIN,
                },
            )
        };
        let packets = self.transport.seal(now, &frame, chaff)?;
        self.ack_due = None;
        self.last_send = Some(now.runnable);
        match flight {
            Flight::State(_) => self.probe = None,
            Flight::Request => self.requests += 1,
            Flight::Reply { terminal: true } if self.phase == Phase::Draining => self.replies += 1,
            _ => {}
        }
        self.flight = Some(flight);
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
        let success = result == SendResult::Sent;
        match flight {
            Flight::State(batch) => {
                if success {
                    // A new path may have been requested while this batch
                    // was in flight. Only its own probe or first-ever send
                    // can establish the round-trip threshold.
                    if self.probe.is_none() && (batch.probe || !self.input.has_sent()) {
                        self.first_on_path = batch.number();
                    }
                    let at = self.last_send.unwrap_or(now.runnable);
                    if self.input.sent(batch, at) {
                        self.last_input = self.last_send;
                    }
                    // A probe can replace the retry timer, never the
                    // acknowledgment that releases the journal prefix.
                    self.retry = self.retry.take().filter(|r| !batch.covers(r.batch));
                    if !self.input.changed() {
                        self.dirty = None;
                    }
                } else if self.phase == Phase::Active {
                    if batch.probe {
                        // A newer path change takes precedence over this failure.
                        self.probe.get_or_insert(Probe::FailedAt(now.runnable));
                    } else if !self.input.covered(batch) {
                        self.retry = Some(Retry {
                            batch,
                            failed_at: now.runnable,
                        });
                    }
                }
            }
            Flight::Request => {
                self.request_sent |= success;
                if self.requests >= RETRIES {
                    let limit = now.runnable.saturating_add(self.transport.interval_ms());
                    self.local_deadline = Some(self.local_deadline.unwrap_or(limit).min(limit));
                }
            }
            Flight::Reply { terminal: true } => {
                if success {
                    self.phase = Phase::Linger;
                    self.linger_until = now.elapsed.saturating_add(1000);
                } else if self.replies >= RETRIES {
                    self.phase = Phase::Interrupted;
                }
            }
            Flight::Reply { terminal: false } => {}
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
    fn closing_evidence_precedes_restoration_and_expiry_beats_a_late_worker() {
        let mut p = peer();
        let tail = p
            .begin(at(7), true, Decoded::new(packet(0, FIN, 0)))
            .unwrap()
            .unwrap();
        assert_eq!(p.phase(), Phase::Draining);
        assert_eq!(p.input(at(8), Input::Keys(b"late")), Err(Error::Closed));
        assert_eq!(p.latest(), 0);
        let wake = Time {
            elapsed: 10007,
            runnable: 9,
        };
        assert!(
            p.finish(wake, tail, true, |_| panic!("late commit"))
                .unwrap()
                .is_none()
        );
        assert_eq!(p.phase(), Phase::Interrupted);
        assert_eq!(p.latest(), 0);
    }

    #[test]
    fn deadlines_keep_suspend_separate_from_pacing() {
        let mut p = peer();
        sent(&mut p, at(0));
        assert_eq!(p.delay_ms(at(0)), Some(250));
        assert_eq!(p.status_with_age(at(249)), (Status::Connecting, 0));
        assert_eq!(p.status_with_age(at(250)), (Status::Waiting, 250));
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
        assert_eq!(p.status_with_age(at(6600)), (Status::Online, 0));
        assert_eq!(p.status_with_age(at(6601)), (Status::NoContact, 6501));
        p.accept(at(14000), packet(1, 2, 3), &mut |_| Receipt::Stored)
            .unwrap();
        assert_eq!(p.status_with_age(at(14000)), (Status::NoReply, 10970));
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
        // The synchronous entry point treats the 8193rd operation as
        // capacity pressure. A subsequent screen can still make progress.
        let mut p = peer();
        let mut sender = peer();
        let mut frame = packet(0, 1, 0).instruction;
        frame.diff = data;
        let wire = sender.transport.seal(at(1), &frame, &[]).unwrap();
        for part in wire {
            let part = crate::transport::tests::from_server(&sender.transport, &part);
            p.receive(at(1), true, Visibility(None), &part, |_| {
                panic!("oversized update")
            })
            .unwrap();
        }
        assert_eq!((p.latest(), p.screens.full_since), (0, Some(1)));
        p.accept(at(10_000), packet(0, 2, 0), &mut |_| Receipt::Stored)
            .unwrap();
        p.tick(at(10_001));
        assert_eq!(
            (p.phase(), p.latest(), p.screens.full_since),
            (Phase::Active, 2, None)
        );
        assert!(matches!(
            Instruction::decode(&[8, 1, 16, 0, 24, 1, 32, 0, 40, 0]),
            Err(Error::Version)
        ));
    }

    fn emit(p: &mut Peer, ms: u64, result: SendResult) -> Instruction {
        let batch = p.poll(at(ms), &[]).unwrap().expect("transmission due");
        let frame = p.transport.inspect(&batch);
        p.sent(at(ms), result);
        frame
    }

    #[test]
    fn input_held_back_by_failed_sends_leaves_once_and_soon_after_a_wake() {
        let mut p = peer();
        emit(&mut p, 0, SendResult::Sent);
        advance(&mut p, 10, 1, 1);
        p.input(at(100), Input::Keys(b"on")).unwrap();
        // Nothing leaves for a long time, in which the process also stands still.
        let mut tries = Vec::new();
        for ms in (100..20_000).chain(1_800_000..1_803_001) {
            if p.delay_ms(at(ms)) == Some(0) {
                emit(&mut p, ms, SendResult::Lost);
                tries.push(ms);
            }
        }
        assert!(tries.len() < 500, "{}", tries.len());
        assert!(tries.last() > Some(&1_800_000));
        p.input(at(1_803_100), Input::Keys(b"ce")).unwrap();
        // The wake is known before the way is open.
        let wake = 1_803_200;
        p.path_changed(at(wake));
        p.woken(at(wake));
        emit(&mut p, wake, SendResult::Lost);
        let again = wake + p.delay_ms(at(wake)).unwrap();
        assert!(again <= wake + 250, "{again}");
        // The first one that leaves only asks for a reply. The keys follow.
        let probe = emit(&mut p, again, SendResult::Sent);
        assert!(probe.diff.is_empty());
        let next = again + p.delay_ms(at(again)).unwrap();
        assert!(next <= again + 250, "{next}");
        let sent = emit(&mut p, next, SendResult::Sent);
        assert_eq!(sent.old, probe.old);
        assert_eq!(
            sent.diff,
            b"\x0a\x06\x12\x04\x22\x02on\x0a\x06\x12\x04\x22\x02ce"
        );
        advance(&mut p, next + 50, 2, sent.new);
        assert!(!p.input.pending());
        // Without a reply the usual pace is back some time after the wake.
        p.input(at(next + 60), Input::Keys(b"x")).unwrap();
        let mut last = 0;
        for ms in next + 60..next + 30_000 {
            if p.delay_ms(at(ms)) == Some(0) {
                emit(&mut p, ms, SendResult::Lost);
                last = ms;
            }
        }
        assert!(p.delay_ms(at(last)).unwrap() > 1_000);
    }

    fn advance(p: &mut Peer, ms: u64, n: u64, ack: u64) {
        let mut r = packet(n - 1, n, ack);
        r.instruction.diff = vec![10, 5, 18, 3, 34, 1, b'x'];
        p.accept(at(ms), r, &mut |_| Receipt::Stored).unwrap();
    }

    #[test]
    fn an_old_ack_cannot_settle_a_screen_still_being_restored() {
        let mut p = peer();
        assert_eq!(emit(&mut p, 0, SendResult::Sent).new, 1);
        let mut r = packet(0, 1, 1);
        r.instruction.diff = vec![10, 5, 18, 3, 34, 1, b'x'];
        let work = p.begin(at(1), true, Decoded::new(r)).unwrap().unwrap();
        assert_eq!(emit(&mut p, 101, SendResult::Sent).ack, 0);
        p.finish(at(102), work, true, |_| Receipt::Stored).unwrap();
        let ack = emit(&mut p, 102, SendResult::Sent);
        assert_eq!(ack.ack, 1);
        p.accept(at(103), packet(1, 2, ack.new), &mut |_| Receipt::Stored)
            .unwrap();
        assert!(p.poll(at(203), &[]).unwrap().is_none());
    }

    #[test]
    fn screen_acks_never_postpone_input() {
        let mut p = peer();
        let mut ack = emit(&mut p, 0, SendResult::Sent).new;
        p.input(at(5), Input::Keys(b"A")).unwrap();
        let mut typed = None;
        for i in 0..100 {
            let ms = 6 + 101 * i;
            advance(&mut p, ms, i + 1, ack);
            let delay = p.delay_ms(at(ms)).unwrap();
            assert!(delay <= 100);
            let out = emit(&mut p, ms + delay, SendResult::Sent);
            assert_eq!(out.ack, i + 1);
            if !out.diff.is_empty() {
                assert_eq!(out.diff, [10, 5, 18, 3, 34, 1, b'A']);
                assert!(typed.replace(ms + delay).is_none());
            }
            ack = out.new;
        }
        assert_eq!(typed, Some(250));
    }

    fn failed_third() -> Peer {
        let mut p = peer();
        sent(&mut p, at(0));
        advance(&mut p, 5, 1, 1);
        assert_eq!(emit(&mut p, 105, SendResult::Sent).new, 2);
        p.input(at(110), Input::Keys(b"A")).unwrap();
        let failed = emit(&mut p, 400, SendResult::TooLarge);
        assert_eq!((failed.new, failed.old), (3, 1));
        p
    }

    #[test]
    fn failed_reservation_cannot_retire_input_or_anchor_shutdown() {
        let mut p = failed_third();
        advance(&mut p, 410, 2, 3);
        p.close(at(420));
        assert_eq!(emit(&mut p, 420, SendResult::Sent).old, 2);
        let mut p = failed_third();
        p.input(at(401), Input::Keys(b"B")).unwrap();
        p.accept(at(402), packet(0, 1, 3), &mut |_| panic!())
            .unwrap();
        p.accept(at(403), packet(0, 1, 2), &mut |_| panic!())
            .unwrap();
        let retry = emit(&mut p, 650, SendResult::Sent);
        assert_eq!((retry.old, retry.new), (2, 3));
        assert_eq!(retry.diff, [10, 5, 18, 3, 34, 1, b'A']);
        p.accept(at(660), packet(0, 1, 3), &mut |_| panic!())
            .unwrap();
        assert_eq!(
            emit(&mut p, 900, SendResult::Sent).diff,
            [10, 5, 18, 3, 34, 1, b'B']
        );
        let replay = emit(&mut p, 2000, SendResult::Lost);
        assert_eq!(replay.new, 4);
        p.accept(at(2001), packet(0, 1, 4), &mut |_| panic!())
            .unwrap();
        assert!(!p.input.pending());
        assert!(p.poll(at(2250), &[]).unwrap().is_none());
    }

    #[test]
    fn repeated_send_failures_back_off_without_delaying_real_acks() {
        let mut p = peer();
        sent(&mut p, at(0));
        p.accept(at(1), packet(0, 1, 1), &mut |_| Receipt::Stored)
            .unwrap();
        p.input(at(2), Input::Keys(b"A")).unwrap();
        sent(&mut p, at(250));
        for ms in (1350..=10601).step_by(250) {
            if p.poll(at(ms), &[]).unwrap().is_some() {
                p.sent(at(ms), SendResult::Lost);
            }
        }
        assert!(p.delay_ms(at(10601)).unwrap() >= 2000);
        advance(&mut p, 10700, 2, 1);
        assert!(p.delay_ms(at(10700)).unwrap() <= 100);
        assert_eq!(emit(&mut p, 10800, SendResult::Lost).ack, 2);
        assert_eq!(p.delay_ms(at(10800)), Some(3000));
        p.path_changed(at(10801));
        assert!(p.poll(at(10801), &[]).unwrap().is_some());
    }

    #[test]
    fn retransmits_can_only_reduce_visibility() {
        for missing in [true, false] {
            let mut p = peer();
            let base = u64::from(missing);
            p.accept(at(1), packet(base, 2, 0), &mut |u| {
                assert!(!missing);
                assert_eq!(u.visibility, Visibility(Some(1)));
                Receipt::Full
            })
            .unwrap();
            if missing {
                p.accept(at(2), packet(0, 1, 0), &mut |_| Receipt::Stored)
                    .unwrap();
            }
            let mut r = packet(base, 2, 0);
            r.visibility = Visibility(Some(3));
            p.accept(at(3), r, &mut |u| {
                assert_eq!(u.visibility, Visibility(None));
                Receipt::Stored
            })
            .unwrap();
            assert_eq!(p.latest(), 2);
        }
        let mut p = peer();
        for n in 1..=150 {
            p.accept(at(n), packet(0, n, 0), &mut |_| Receipt::Full)
                .unwrap();
        }
        p.accept(at(160), packet(0, 1, 0), &mut |u| {
            assert_eq!(u.visibility, Visibility(None));
            Receipt::Stored
        })
        .unwrap();
        assert_eq!(p.latest(), 1);
    }

    fn exhausted_close() -> Peer {
        let mut p = peer();
        p.close(at(0));
        for i in 0..16 {
            assert_eq!(emit(&mut p, i * 250, SendResult::Sent).new, FIN);
        }
        p
    }

    #[test]
    fn simultaneous_shutdown_keeps_local_and_remote_budgets_separate() {
        for (confirmed, early) in [(false, false), (true, false), (false, true), (true, true)] {
            let mut p = exhausted_close();
            p.accept(at(3800), packet(0, FIN, 0), &mut |_| Receipt::Stored)
                .unwrap();
            let reply = emit(&mut p, 3800, SendResult::Sent);
            assert_eq!(reply.ack, FIN);
            assert_ne!(reply.new, FIN);
            assert_eq!(p.phase(), Phase::Linger);
            let mut truncated = packet(0, FIN, FIN);
            truncated.instruction.diff = vec![10, 4, 58, 2, 64];
            let deadline = p.linger_until;
            assert_eq!(
                p.accept(at(3850), truncated, &mut |_| panic!("late screen")),
                Err(Error::Malformed)
            );
            assert!(!p.local_confirmed);
            assert_eq!((p.ack_due, p.linger_until), (None, deadline));
            assert!(p.poll(at(3850), &[]).unwrap().is_none());
            p.accept(
                at(3900),
                packet(FIN, FIN, if confirmed { FIN } else { 0 }),
                &mut |_| panic!(),
            )
            .unwrap();
            assert_ne!(emit(&mut p, 3900, SendResult::Sent).new, FIN);
            if early {
                p.settle();
            } else {
                p.tick(at(4800));
            }
            assert_eq!(
                p.phase(),
                if confirmed {
                    Phase::Finished
                } else {
                    Phase::Interrupted
                }
            );
        }
        let mut p = exhausted_close();
        p.accept(at(3800), packet(3, FIN, 0), &mut |_| panic!())
            .unwrap();
        p.tick(at(4000));
        assert_eq!(p.phase(), Phase::Draining);
        assert_ne!(emit(&mut p, 4000, SendResult::Sent).new, FIN);
        p.tick(at(13799));
        assert_eq!(p.phase(), Phase::Draining);
        p.tick(at(13800));
        assert_eq!(p.phase(), Phase::Interrupted);
    }

    #[test]
    fn failed_probe_never_credits_a_pre_change_retransmission() {
        for successor in [false, true] {
            let mut p = peer();
            sent(&mut p, at(0));
            p.accept(at(1), packet(0, 1, 1), &mut |_| Receipt::Stored)
                .unwrap();
            p.input(at(2), Input::Keys(b"A")).unwrap();
            assert_eq!(emit(&mut p, 250, SendResult::Sent).new, 2);
            assert_eq!(emit(&mut p, 1350, SendResult::Lost).new, 2);
            p.path_changed(at(1351));
            assert_eq!(emit(&mut p, 1351, SendResult::Lost).new, 3);
            assert!(p.poll(at(1600), &[]).unwrap().is_none());
            let probe = emit(&mut p, 1601, SendResult::Sent);
            assert!(p.poll(at(1601), &[]).unwrap().is_none());
            assert!(p.input.pending());
            p.accept(at(1602), packet(0, 1, 2), &mut |_| panic!())
                .unwrap();
            assert!(!p.input.pending());
            assert_eq!(p.replied, 1);
            assert!(probe.new > 3);
            assert_eq!(probe.diff, [10, 5, 18, 3, 34, 1, b'A']);
            let ack = if successor {
                p.input(at(1603), Input::Keys(b"B")).unwrap();
                let next = emit(&mut p, 1604, SendResult::Sent);
                assert!(next.new > probe.new);
                assert_eq!(next.diff, [10, 5, 18, 3, 34, 1, b'B']);
                next.new
            } else {
                probe.new
            };
            p.accept(at(1605), packet(0, 1, ack), &mut |_| panic!())
                .unwrap();
            assert_eq!(p.replied, 1605);
        }

        // The failed input can also be a never-sent prefix. Probing must
        // neither publish it nor replace it with later input.
        let mut p = failed_third();
        p.input(at(401), Input::Keys(b"B")).unwrap();
        p.path_changed(at(402));
        assert!(emit(&mut p, 402, SendResult::Lost).diff.is_empty());
        let probe = emit(&mut p, 652, SendResult::Sent);
        assert!(probe.diff.is_empty());
        p.accept(at(653), packet(0, 1, probe.new), &mut |_| panic!())
            .unwrap();
        let first = emit(&mut p, 653, SendResult::Sent);
        assert_eq!(first.old, probe.new);
        assert!(first.new > probe.new);
        assert_eq!(first.diff, [10, 5, 18, 3, 34, 1, b'A']);
        p.accept(at(654), packet(0, 1, first.new), &mut |_| panic!())
            .unwrap();
        assert_eq!(
            emit(&mut p, 903, SendResult::Sent).diff,
            [10, 5, 18, 3, 34, 1, b'B']
        );
    }

    #[test]
    fn path_probe_uses_only_the_confirmed_or_sent_prefix() {
        let mut p = peer();
        p.path_changed(at(0));
        assert_eq!(
            emit(&mut p, 0, SendResult::Sent).diff,
            [10, 6, 26, 4, 40, 80, 48, 24]
        );
        p.accept(at(1), packet(0, 1, 1), &mut |_| Receipt::Stored)
            .unwrap();
        p.input(at(2), Input::Keys(b"A")).unwrap();
        p.path_changed(at(300));
        let probe = emit(&mut p, 300, SendResult::Sent);
        assert_eq!(probe.new, 2);
        assert!(probe.diff.is_empty());
        p.accept(at(301), packet(0, 1, 2), &mut |_| panic!())
            .unwrap();
        let key = emit(&mut p, 301, SendResult::Sent);
        assert_eq!((key.new, key.old), (3, 2));
        assert_eq!(key.diff, [10, 5, 18, 3, 34, 1, b'A']);
    }

    /// Every send of an established peer as time and state, while keys are
    /// typed at the given times. Sends are 250 ms apart and a state is
    /// overdue after 1100 ms, as no round trip was measured. Only input is
    /// answered, like by a server that has nothing to show.
    fn traffic(typed: &[(u64, &[u8])], until: u64, answer: Option<u64>) -> (Peer, Vec<(u64, u64)>) {
        let mut p = peer();
        sent(&mut p, at(0));
        p.accept(at(1), packet(0, 1, 1), &mut |_| Receipt::Stored)
            .unwrap();
        let (mut seen, mut acks) = (Vec::new(), std::collections::VecDeque::new());
        for ms in 2..until {
            for (_, keys) in typed.iter().filter(|(time, _)| *time == ms) {
                p.input(at(ms), Input::Keys(keys)).unwrap();
            }
            while let Some((_, n)) = acks.pop_front_if(|(time, _)| *time <= ms) {
                p.accept(at(ms), packet(0, 1, n), &mut |_| panic!())
                    .unwrap();
            }
            if p.delay_ms(at(ms)) == Some(0) {
                let number = emit(&mut p, ms, SendResult::Sent).new;
                seen.push((ms, number));
                acks.extend(
                    answer
                        .filter(|_| p.input.pending())
                        .map(|wait| (ms + wait, number)),
                );
            }
        }
        (p, seen)
    }

    #[test]
    fn input_is_repeated_soon_while_an_older_state_is_overdue() {
        let key: &[u8] = b"A";
        for (typed, answer, expected) in [
            // The heartbeat sent at 3000 is overdue from 4100 on. It is
            // unknown then whether anything arrives.
            (4099, 600, vec![(4100, 3), (4350, 3), (4600, 3)]),
            // It was not yet when the key was sent, only when it was repeated.
            (4098, 9000, vec![(4099, 3), (5199, 3), (5449, 3)]),
            // Nothing else is under way, neither at first nor later on.
            (
                500,
                9000,
                vec![(501, 2), (1601, 2), (2701, 2), (3801, 2), (4901, 2)],
            ),
        ] {
            let (_, mut seen) = traffic(&[(typed, key)], 5600, Some(answer));
            seen.retain(|(ms, _)| *ms > typed);
            assert_eq!(seen, expected, "{typed} {answer}");
        }
        // A probe of another path is a state of its own. The input before it
        // is no younger for that.
        let (mut p, _) = traffic(&[(500, key)], 1500, None);
        p.path_changed(at(1500));
        for ms in [1500, 2600, 2850] {
            assert_eq!(p.delay_ms(at(ms - 1)), Some(u64::from(ms != 1500)));
            assert_eq!(emit(&mut p, ms, SendResult::Sent).new, 3);
        }
        // What follows goes along, and brings what the first packets lost.
        let (mut p, seen) = traffic(&[(4200, key), (4210, key)], 5000, Some(600));
        assert_eq!(seen[1..], [(4201, 3), (4451, 4), (4701, 4)]);
        // A state that came more than once stands for the same keys.
        for (number, keys) in [(3, 1), (3, 1), (4, 2), (4, 2)] {
            assert_eq!(p.echoed(number), Some(keys));
        }
    }

    #[test]
    fn only_very_slow_typing_repeats_each_key() {
        // The empty state that acknowledges a screen is sent 401 ms after the
        // key, so it is overdue when the next key follows after 1501 ms.
        for (gap, repeated) in [(1500, true), (1499, false), (800, false)] {
            let (mut p, _) = traffic(&[], 3001, None);
            let mut last = 0;
            for n in 0..4 {
                let start = 4200 + gap * n;
                p.input(at(start), Input::Keys(b"A")).unwrap();
                let key = emit(&mut p, start + 1, SendResult::Sent).new;
                assert!(key > last);
                if n == 0 || repeated {
                    assert_eq!(emit(&mut p, start + 251, SendResult::Sent).new, key);
                }
                assert!(p.poll(at(start + 300), &[]).unwrap().is_none());
                advance(&mut p, start + 301, n + 2, key);
                last = emit(&mut p, start + 401, SendResult::Sent).new;
                assert!(last > key && !p.input.pending());
            }
        }
        // Without an answer the first state is overdue while typing goes on.
        // A late answer leaves one that was not overdue at the last send.
        let typed: Vec<_> = (0..30).map(|n| (500 + 60 * n, &b"A"[..])).collect();
        let (mut p, seen) = traffic(&typed, 2510, None);
        assert_eq!(seen[7..], [(2251, 9), (2501, 9)]);
        assert_eq!(p.delay_ms(at(2510)), Some(241));
        p.accept(at(2520), packet(0, 1, 5), &mut |_| panic!())
            .unwrap();
        assert_eq!(p.delay_ms(at(2520)), Some(1081));
        p.accept(at(2530), packet(0, 1, 9), &mut |_| panic!())
            .unwrap();
        assert!(p.delay_ms(at(2530)).unwrap() > 2000);
    }

    #[test]
    fn typing_a_paste_and_a_dead_link_keep_their_pace() {
        let key: &[u8] = b"A";
        let typed: Vec<_> = (0..100).map(|n| (4200 + 60 * n, key)).collect();
        let (_, seen) = traffic(&typed, 13_000, Some(300));
        let paced = |n: usize| (4201 + 250 * n as u64, 3 + n as u64);
        assert_eq!(seen[1..], (0..25).map(paced).collect::<Vec<_>>());
        // Only the first part of a paste follows a heartbeat.
        let mut state = 1u32;
        let noise: Vec<u8> = (0..40_000)
            .map(|_| {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (state >> 24) as u8
            })
            .collect();
        let (_, seen) = traffic(&[(4200, &noise)], 7000, Some(600));
        let parts = [(4201, 3), (4451, 3), (4701, 3), (4802, 4), (5403, 5)];
        assert_eq!(seen[1..], parts);
        // Without any answer the pace ends with the retry budget, counted
        // from the last answer. Later it goes out with each heartbeat.
        let (_, seen) = traffic(&[(4200, key)], 30_000, None);
        let mut due: Vec<_> = (0..24).map(|n| 4201 + 250 * n).collect();
        due.extend((1..=6).map(|n| 9951 + HEARTBEAT * n));
        let times: Vec<_> = seen[1..].iter().map(|(ms, _)| *ms).collect();
        assert_eq!(times, due);
    }
}
