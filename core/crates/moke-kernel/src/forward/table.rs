// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Who may publish what: rows, generations, grants and request outcomes.
//! No I/O and no clock. Resources are released by their tasks, not here.
use super::{Conclusion, Entry, State, Target, View};
use crate::control::Admission;
use std::collections::{BTreeMap, BTreeSet};

/// Rows per session, including hidden attempts, failures and automatic ones.
pub(crate) const ROWS: usize = 64;
/// Outcomes kept per session until forgotten. The last one is only for a stop.
pub(crate) const OUTCOMES: usize = 32;
const HOST: usize = 255;

struct Attempt {
    generation: u64,
    epoch: u64,
    local: Option<u16>,
    requests: Vec<u64>,
}

struct Active {
    generation: u64,
    local: u16,
}

struct Row {
    target: Target,
    /// Placed from the automatic list, launched at the first grant.
    auto: bool,
    shown: Option<(u64, u16, State)>,
    attempt: Option<Attempt>,
    active: Option<Active>,
}

enum Slot {
    /// A start waiting for its attempt, or a stop waiting for generations to end.
    Pending(BTreeSet<u64>),
    Done(Conclusion),
}

/// One generation the executor starts. Its task reports back with `settle`
/// and, once it has released everything, with `finished`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Launch {
    pub(crate) generation: u64,
    pub(crate) epoch: u64,
    pub(crate) target: Target,
    pub(crate) local: Option<u16>,
}

/// What a bound listener or a failed attempt reports.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Settled {
    Bound {
        local: u16,
        alive: bool,
    },
    /// Another server than the session's answered.
    OtherServer,
    Failed,
}

/// Effects of the inputs since the last flush.
#[derive(Debug, Default)]
pub(crate) struct Out {
    pub(crate) launches: Vec<Launch>,
    pub(crate) aborts: Vec<u64>,
    /// Present when the revision moved. Never after the closed view.
    pub(crate) view: Option<View>,
    /// Some outcome stopped pending.
    pub(crate) concluded: bool,
}

pub(crate) struct Table {
    closed: bool,
    closed_published: bool,
    grant: Option<u64>,
    auto_pending: bool,
    overflow: Option<u16>,
    overflow_shown: bool,
    revision: u64,
    dirty: bool,
    evictions: u64,
    rows: Vec<Row>,
    outcomes: BTreeMap<u64, Slot>,
    last_request: u64,
    generations: u64,
    /// Generations launched and not yet finished, with their target.
    running: BTreeMap<u64, Target>,
    out: Out,
}

fn valid(target: &Target) -> bool {
    !target.host.is_empty() && target.host.len() <= HOST && target.port != 0
}

impl Table {
    /// The automatic list keeps its first 64 distinct ports, in order, as
    /// hidden rows. The first port beyond them is reported once granted.
    pub(crate) fn new(auto: &[u16]) -> Self {
        let mut rows: Vec<Row> = Vec::new();
        let mut overflow = None;
        for &port in auto.iter().filter(|p| **p != 0) {
            let target = Target {
                host: "localhost".into(),
                port,
            };
            if rows.iter().any(|r| r.target == target) {
                continue;
            }
            if rows.len() == ROWS {
                overflow = Some(port);
                break;
            }
            rows.push(Row {
                target,
                auto: true,
                shown: None,
                attempt: None,
                active: None,
            });
        }
        Self {
            closed: false,
            closed_published: false,
            grant: None,
            auto_pending: true,
            overflow,
            overflow_shown: false,
            revision: 0,
            dirty: false,
            evictions: 0,
            rows,
            outcomes: BTreeMap::new(),
            last_request: 0,
            generations: 0,
            running: BTreeMap::new(),
            out: Out::default(),
        }
    }

    /// The revision the next view carries.
    fn touch(&mut self) -> u64 {
        if !self.dirty {
            self.revision += 1;
            self.dirty = true;
        }
        self.revision
    }

    fn conclude(&mut self, request: u64, conclusion: Conclusion) {
        if let Some(slot) = self.outcomes.get_mut(&request) {
            *slot = Slot::Done(conclusion);
            self.out.concluded = true;
        }
    }

    fn fail(&mut self, requests: Vec<u64>) {
        let revision = self.revision;
        for request in requests {
            self.conclude(request, Conclusion::Failed { revision });
        }
    }

    fn launch(&mut self, index: usize, requests: Vec<u64>, local: Option<u16>) {
        let epoch = self.grant.expect("launch needs a grant");
        self.generations += 1;
        let generation = self.generations;
        let row = &mut self.rows[index];
        row.attempt = Some(Attempt {
            generation,
            epoch,
            local,
            requests,
        });
        self.running.insert(generation, row.target.clone());
        self.out.launches.push(Launch {
            generation,
            epoch,
            target: row.target.clone(),
            local,
        });
    }

    /// Checks a request before its input runs. The order of the checks is
    /// part of the contract with the host.
    pub(crate) fn admit(&mut self, request: u64, target: &Target, stop: bool) -> Admission {
        if self.closed {
            return Admission::Retired;
        }
        if !valid(target) {
            return Admission::Invalid;
        }
        if request <= self.last_request {
            return if self.outcomes.contains_key(&request) {
                Admission::Duplicate
            } else {
                Admission::Invalid
            };
        }
        let capacity = if stop { OUTCOMES } else { OUTCOMES - 1 };
        if self.outcomes.len() >= capacity {
            return Admission::Busy;
        }
        self.last_request = request;
        self.outcomes
            .insert(request, Slot::Pending(BTreeSet::new()));
        Admission::Accepted
    }

    /// Starts or joins the forward to `target` for an admitted request.
    /// `alive` tells whether the connection of an active generation still works.
    pub(crate) fn start(
        &mut self,
        request: u64,
        target: Target,
        local: Option<u16>,
        alive: &dyn Fn(u64) -> bool,
    ) {
        let local = local.filter(|p| *p != 0);
        let index = match self.rows.iter().position(|r| r.target == target) {
            Some(index) => index,
            None if self.rows.len() >= ROWS => {
                let revision = self.revision;
                self.conclude(request, Conclusion::Failed { revision });
                return;
            }
            None => {
                self.rows.push(Row {
                    target,
                    auto: false,
                    shown: None,
                    attempt: None,
                    active: None,
                });
                self.rows.len() - 1
            }
        };
        let row = &mut self.rows[index];
        if let Some(active) = row.active.as_ref().filter(|a| alive(a.generation)) {
            let conclusion = Conclusion::Started {
                generation: active.generation,
                local_port: active.local,
                revision: self.revision,
            };
            self.conclude(request, conclusion);
            return;
        }
        if let Some(attempt) = &mut row.attempt {
            attempt.requests.push(request);
            return;
        }
        if self.grant.is_none() {
            row.shown = Some((0, local.unwrap_or(0), State::Failed));
            self.touch();
            self.fail(vec![request]);
            return;
        }
        // A dead active generation retires before its row starts again, and
        // its port is no longer shown as usable while the new one starts.
        if let Some(old) = row.active.take() {
            row.shown = Some((old.generation, old.local, State::Failed));
            self.touch();
            self.out.aborts.push(old.generation);
        }
        self.launch(index, vec![request], local);
    }

    /// Removes the row of `target`. The outcome waits until every generation
    /// of that target has finished, so that its port is free again.
    pub(crate) fn stop(&mut self, request: u64, target: &Target) {
        if let Some(index) = self.rows.iter().position(|r| r.target == *target) {
            let row = self.rows.remove(index);
            if row.shown.is_some() {
                self.touch();
            }
            if let Some(attempt) = row.attempt {
                self.fail(attempt.requests);
            }
        }
        let waiting: BTreeSet<u64> = self
            .running
            .iter()
            .filter(|(_, t)| *t == target)
            .map(|(g, _)| *g)
            .collect();
        self.out.aborts.extend(waiting.iter().copied());
        if waiting.is_empty() {
            let revision = self.revision;
            self.conclude(request, Conclusion::Removed { revision });
        } else if let Some(slot) = self.outcomes.get_mut(&request) {
            *slot = Slot::Pending(waiting);
        }
    }

    /// The attempt of `generation` bound a listener or failed. Only the
    /// current attempt under the current grant may publish; `false` tells the
    /// executor to release everything.
    pub(crate) fn settle(&mut self, generation: u64, settled: Settled) -> bool {
        if self.closed {
            return false;
        }
        let grant = self.grant;
        let Some(index) = self.rows.iter().position(|r| {
            r.attempt
                .as_ref()
                .is_some_and(|a| a.generation == generation && Some(a.epoch) == grant)
        }) else {
            return false;
        };
        let attempt = self.rows[index].attempt.take().unwrap();
        let revision = self.touch();
        let row = &mut self.rows[index];
        match settled {
            Settled::Bound { local, alive: true } => {
                row.active = Some(Active { generation, local });
                row.shown = Some((generation, local, State::Active));
                for request in attempt.requests {
                    let conclusion = Conclusion::Started {
                        generation,
                        local_port: local,
                        revision,
                    };
                    self.conclude(request, conclusion);
                }
                true
            }
            Settled::Bound { alive: false, .. } | Settled::Failed | Settled::OtherServer => {
                let state = match settled {
                    Settled::OtherServer => State::OtherServer,
                    _ => State::Failed,
                };
                row.shown = Some((generation, attempt.local.unwrap_or(0), state));
                self.fail(attempt.requests);
                false
            }
        }
    }

    /// The task of `generation` has released its listener and its lease. An
    /// attempt that never settled fails; an active listener is lost.
    pub(crate) fn finished(&mut self, generation: u64) {
        self.running.remove(&generation);
        if !self.closed {
            if self.rows.iter().any(|r| {
                r.attempt
                    .as_ref()
                    .is_some_and(|a| a.generation == generation)
            }) {
                self.settle(generation, Settled::Failed);
            }
            self.lost(generation);
        }
        let revision = self.revision;
        let mut removed = Vec::new();
        for (request, slot) in &mut self.outcomes {
            if let Slot::Pending(waiting) = slot
                && waiting.remove(&generation)
                && waiting.is_empty()
            {
                removed.push(*request);
            }
        }
        for request in removed {
            self.conclude(request, Conclusion::Removed { revision });
        }
    }

    /// The listener of `generation` accepts no more: its connection ended or
    /// accepting failed. It is not reused from now on and its row fails in
    /// place; the generation still reports `finished` once it has released
    /// everything.
    pub(crate) fn lost(&mut self, generation: u64) {
        if self.closed {
            return;
        }
        if let Some(index) = self.rows.iter().position(|r| {
            r.active
                .as_ref()
                .is_some_and(|a| a.generation == generation)
        }) {
            let active = self.rows[index].active.take().unwrap();
            self.rows[index].shown = Some((generation, active.local, State::Failed));
            self.touch();
        }
    }

    /// Forwarding is allowed under `epoch`. The automatic rows start once.
    pub(crate) fn grant(&mut self, epoch: u64) {
        if self.closed {
            return;
        }
        self.grant = Some(epoch);
        if !std::mem::take(&mut self.auto_pending) {
            return;
        }
        for index in 0..self.rows.len() {
            let row = &self.rows[index];
            if row.auto && row.attempt.is_none() && row.active.is_none() {
                self.launch(index, Vec::new(), None);
            }
        }
        if self.overflow.is_some() {
            self.overflow_shown = true;
            self.touch();
        }
    }

    /// The link that granted `epoch` is gone. Every row fails in place and
    /// every pending start fails in this same round.
    pub(crate) fn revoke(&mut self, epoch: u64) {
        if self.grant != Some(epoch) || self.closed {
            return;
        }
        self.grant = None;
        let mut failed = Vec::new();
        for index in 0..self.rows.len() {
            let row = &mut self.rows[index];
            let mut changed = false;
            if let Some(active) = row.active.take() {
                row.shown = Some((active.generation, active.local, State::Failed));
                self.out.aborts.push(active.generation);
                changed = true;
            }
            if let Some(attempt) = row.attempt.take() {
                let port = attempt.local.unwrap_or(0);
                row.shown = Some((attempt.generation, port, State::Failed));
                self.out.aborts.push(attempt.generation);
                failed.extend(attempt.requests);
                changed = true;
            }
            if changed {
                self.touch();
            }
        }
        self.fail(failed);
    }

    /// The session is gone. Everything stops; pending outcomes fail.
    pub(crate) fn close(&mut self) {
        if self.closed {
            return;
        }
        self.closed = true;
        self.grant = None;
        self.rows.clear();
        self.out.aborts.extend(self.running.keys().copied());
        // The empty final view always moves the revision, even with no rows.
        let revision = self.touch();
        let mut concluded = false;
        for slot in self.outcomes.values_mut() {
            if matches!(slot, Slot::Pending(_)) {
                *slot = Slot::Done(Conclusion::Failed { revision });
                concluded = true;
            }
        }
        self.out.concluded |= concluded;
    }

    /// A remote stream was shed for buffering too much.
    pub(crate) fn evicted(&mut self) {
        if !self.closed {
            self.evictions += 1;
            self.touch();
        }
    }

    /// Requests waiting on attempts, across rows.
    #[cfg(test)]
    pub(crate) fn waiting(&self) -> usize {
        self.rows
            .iter()
            .filter_map(|r| r.attempt.as_ref())
            .map(|a| a.requests.len())
            .sum()
    }

    #[cfg(test)]
    pub(crate) fn is_closed(&self) -> bool {
        self.closed
    }

    /// `None` for an unknown request, `Some(None)` while it is pending.
    pub(crate) fn outcome(&self, request: u64) -> Option<Option<Conclusion>> {
        self.outcomes.get(&request).map(|slot| match slot {
            Slot::Pending(_) => None,
            Slot::Done(conclusion) => Some(*conclusion),
        })
    }

    /// Drops the outcome of `request`. A pending start leaves its shared
    /// attempt, which goes on for the others, and a waiter rechecks and finds
    /// nothing.
    pub(crate) fn forget(&mut self, request: u64) {
        if let Some(Slot::Pending(_)) = self.outcomes.remove(&request) {
            for row in &mut self.rows {
                if let Some(attempt) = &mut row.attempt {
                    attempt.requests.retain(|r| *r != request);
                }
            }
            self.out.concluded = true;
        }
    }

    pub(crate) fn view(&self) -> View {
        View {
            revision: self.revision,
            entries: self
                .rows
                .iter()
                .filter_map(|r| {
                    r.shown.map(|(generation, local_port, state)| Entry {
                        target: r.target.clone(),
                        generation,
                        local_port,
                        state,
                    })
                })
                .collect(),
            evictions: self.evictions,
            auto_overflow: self.overflow.filter(|_| self.overflow_shown),
            closed: self.closed,
        }
    }

    /// Takes the effects since the last flush.
    pub(crate) fn flush(&mut self) -> Out {
        let mut out = std::mem::take(&mut self.out);
        if self.dirty && !self.closed_published {
            out.view = Some(self.view());
            self.closed_published = self.closed;
        }
        self.dirty = false;
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn t(host: &str, port: u16) -> Target {
        Target {
            host: host.into(),
            port,
        }
    }
    fn alive(_: u64) -> bool {
        true
    }
    fn dead(_: u64) -> bool {
        false
    }
    /// A granted table, with `request` admitted and started for `target`.
    fn granted() -> Table {
        let mut table = Table::new(&[]);
        table.grant(1);
        table.flush();
        table
    }
    fn start(table: &mut Table, request: u64, target: Target, local: Option<u16>) -> Admission {
        let admission = table.admit(request, &target, false);
        if admission == Admission::Accepted {
            table.start(request, target, local, &alive);
        }
        admission
    }
    fn stop(table: &mut Table, request: u64, target: Target) -> Admission {
        let admission = table.admit(request, &target, true);
        if admission == Admission::Accepted {
            table.stop(request, &target);
        }
        admission
    }
    fn shown(table: &Table) -> Vec<(String, u16, u64, u16, State)> {
        table
            .view()
            .entries
            .into_iter()
            .map(|e| {
                (
                    e.target.host,
                    e.target.port,
                    e.generation,
                    e.local_port,
                    e.state,
                )
            })
            .collect()
    }
    fn generation(out: &Out) -> u64 {
        assert_eq!(out.launches.len(), 1, "{out:?}");
        out.launches[0].generation
    }
    fn started(table: &Table, request: u64) -> Option<(u64, u16)> {
        match table.outcome(request) {
            Some(Some(Conclusion::Started {
                generation,
                local_port,
                ..
            })) => Some((generation, local_port)),
            _ => None,
        }
    }
    fn failed(table: &Table, request: u64) -> bool {
        matches!(
            table.outcome(request),
            Some(Some(Conclusion::Failed { .. }))
        )
    }

    #[test]
    fn rows_keep_their_place_and_targets_on_one_port_stay_apart() {
        let mut table = granted();
        start(&mut table, 1, t("localhost", 80), None);
        let a = generation(&table.flush());
        start(&mut table, 2, t("127.0.0.1", 80), None);
        let b = generation(&table.flush());
        assert!(table.settle(
            a,
            Settled::Bound {
                local: 5000,
                alive: true
            }
        ));
        assert!(!table.settle(b, Settled::Failed));
        // A retry of the failed one does not replace its neighbour.
        start(&mut table, 3, t("127.0.0.1", 80), Some(6000));
        let c = generation(&table.flush());
        assert!(table.settle(
            c,
            Settled::Bound {
                local: 6000,
                alive: true
            }
        ));
        assert_eq!(
            shown(&table),
            [
                ("localhost".into(), 80, a, 5000, State::Active),
                ("127.0.0.1".into(), 80, c, 6000, State::Active)
            ]
        );
        // Stopping one leaves the other.
        stop(&mut table, 4, t("localhost", 80));
        assert_eq!(table.flush().aborts, [a]);
        table.finished(a);
        assert!(matches!(
            table.outcome(4),
            Some(Some(Conclusion::Removed { .. }))
        ));
        assert_eq!(
            shown(&table),
            [("127.0.0.1".into(), 80, c, 6000, State::Active)]
        );
    }

    #[test]
    fn concurrent_starts_join_and_the_first_chooses_the_port() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), Some(7000));
        start(&mut table, 2, t("h", 1), Some(7001));
        let out = table.flush();
        assert_eq!(out.launches[0].local, Some(7000));
        let g = generation(&out);
        assert_eq!(table.outcome(1), Some(None));
        assert!(table.settle(
            g,
            Settled::Bound {
                local: 7000,
                alive: true
            }
        ));
        assert_eq!(started(&table, 1), Some((g, 7000)));
        assert_eq!(started(&table, 2), Some((g, 7000)));
        // An active and working listener is reused.
        start(&mut table, 3, t("h", 1), Some(9));
        assert!(table.flush().launches.is_empty());
        assert_eq!(started(&table, 3), Some((g, 7000)));
    }

    fn active_shown(view: &View) -> bool {
        view.entries.iter().any(|e| e.state == State::Active)
    }

    #[test]
    fn a_dead_active_listener_retires_and_its_row_starts_again_in_place() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), None);
        let g = generation(&table.flush());
        table.settle(
            g,
            Settled::Bound {
                local: 5000,
                alive: true,
            },
        );
        assert!(active_shown(&table.flush().view.unwrap()));
        let admission = table.admit(2, &t("h", 1), false);
        assert_eq!(admission, Admission::Accepted);
        table.start(2, t("h", 1), None, &dead);
        let out = table.flush();
        assert_eq!(out.aborts, [g]);
        let next = generation(&out);
        assert!(next > g);
        // The old port is no longer offered while the retry starts.
        let view = out.view.expect("the old port fails at once");
        assert_eq!(view.entries[0].state, State::Failed);
        assert_eq!(view.entries[0].local_port, 5000);
        // The old one ending late does not touch the new attempt.
        table.finished(g);
        assert!(!active_shown(&table.view()));
        assert_eq!(table.outcome(2), Some(None));
        assert!(table.settle(
            next,
            Settled::Bound {
                local: 5001,
                alive: true
            }
        ));
        assert_eq!(shown(&table), [("h".into(), 1, next, 5001, State::Active)]);
    }

    #[test]
    fn a_stop_while_starting_removes_the_row_and_a_late_settle_is_discarded() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), None);
        start(&mut table, 2, t("h", 1), None);
        let g = generation(&table.flush());
        stop(&mut table, 3, t("h", 1));
        let out = table.flush();
        assert_eq!(out.aborts, [g]);
        assert!(failed(&table, 1) && failed(&table, 2));
        // The stop waits for the generation to release its port.
        assert_eq!(table.outcome(3), Some(None));
        assert!(!table.settle(
            g,
            Settled::Bound {
                local: 5000,
                alive: true
            }
        ));
        assert!(shown(&table).is_empty());
        table.finished(g);
        assert!(matches!(
            table.outcome(3),
            Some(Some(Conclusion::Removed { .. }))
        ));
        // A stop of an unknown target concludes at once.
        stop(&mut table, 4, t("x", 1));
        assert!(matches!(
            table.outcome(4),
            Some(Some(Conclusion::Removed { .. }))
        ));
    }

    #[test]
    fn a_late_finish_or_revoke_of_an_older_owner_changes_nothing() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), None);
        let g = generation(&table.flush());
        table.settle(
            g,
            Settled::Bound {
                local: 5000,
                alive: true,
            },
        );
        table.flush();
        table.finished(g + 7);
        table.revoke(0);
        assert!(table.flush().view.is_none());
        assert_eq!(shown(&table), [("h".into(), 1, g, 5000, State::Active)]);
    }

    #[test]
    fn a_listener_that_stops_accepting_is_not_reused_before_it_finishes() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), None);
        let g = generation(&table.flush());
        let bound = Settled::Bound {
            local: 5000,
            alive: true,
        };
        table.settle(g, bound);
        table.flush();
        table.lost(g);
        let view = table.flush().view.expect("the row fails at once");
        assert!(!active_shown(&view));
        // Even with a working connection, the next start launches anew.
        start(&mut table, 2, t("h", 1), None);
        let out = table.flush();
        assert!(generation(&out) > g);
        assert!(out.aborts.is_empty());
        table.finished(g);
        assert!(table.flush().view.is_none());
    }

    #[test]
    fn a_forgotten_start_leaves_its_attempt_and_wakes_its_waiter() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), None);
        let g = generation(&table.flush());
        for request in 2..200 {
            start(&mut table, request, t("h", 1), None);
            table.forget(request);
            assert!(table.flush().concluded);
        }
        assert_eq!(table.rows[0].attempt.as_ref().unwrap().requests, [1]);
        table.forget(1);
        assert!(table.flush().concluded);
        assert!(table.rows[0].attempt.as_ref().unwrap().requests.is_empty());
        // The shared attempt goes on and still publishes.
        let bound = Settled::Bound {
            local: 9,
            alive: true,
        };
        assert!(table.settle(g, bound));
        // Forgetting a concluded outcome wakes nobody.
        start(&mut table, 300, t("h", 1), None);
        table.flush();
        table.forget(300);
        assert!(!table.flush().concluded);
    }

    #[test]
    fn a_dead_connection_at_binding_fails_every_joined_request() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), Some(4000));
        start(&mut table, 2, t("h", 1), None);
        let g = generation(&table.flush());
        assert!(!table.settle(
            g,
            Settled::Bound {
                local: 4000,
                alive: false
            }
        ));
        assert!(failed(&table, 1) && failed(&table, 2));
        assert_eq!(shown(&table), [("h".into(), 1, g, 4000, State::Failed)]);
        // Nothing to reuse: the next start launches again.
        start(&mut table, 3, t("h", 1), None);
        assert!(generation(&table.flush()) > g);
    }

    #[test]
    fn a_revoke_fails_pending_starts_at_once_and_a_late_bind_is_discarded() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), None);
        start(&mut table, 2, t("h", 1), None);
        let pending = generation(&table.flush());
        start(&mut table, 3, t("a", 2), None);
        let active = generation(&table.flush());
        table.settle(
            active,
            Settled::Bound {
                local: 5000,
                alive: true,
            },
        );
        table.flush();
        table.revoke(1);
        let out = table.flush();
        assert_eq!(out.aborts, [pending, active]);
        assert!(out.concluded && failed(&table, 1) && failed(&table, 2));
        assert!(!table.settle(
            pending,
            Settled::Bound {
                local: 1,
                alive: true
            }
        ));
        assert_eq!(
            shown(&table),
            [
                ("h".into(), 1, pending, 0, State::Failed),
                ("a".into(), 2, active, 5000, State::Failed)
            ]
        );
    }

    #[test]
    fn a_lost_listener_can_retry_under_its_grant_but_nothing_starts_after_a_revoke() {
        let mut table = granted();
        start(&mut table, 1, t("h", 1), None);
        let g = generation(&table.flush());
        table.settle(
            g,
            Settled::Bound {
                local: 5000,
                alive: true,
            },
        );
        table.finished(g);
        assert_eq!(shown(&table), [("h".into(), 1, g, 5000, State::Failed)]);
        start(&mut table, 2, t("h", 1), None);
        let retry = generation(&table.flush());
        table.settle(
            retry,
            Settled::Bound {
                local: 5001,
                alive: true,
            },
        );
        table.revoke(1);
        table.flush();
        // Without a grant a start neither reuses nor launches.
        start(&mut table, 3, t("h", 1), None);
        let out = table.flush();
        assert!(out.launches.is_empty() && failed(&table, 3));
        assert_eq!(shown(&table), [("h".into(), 1, 0, 0, State::Failed)]);
    }

    #[test]
    fn requests_are_admitted_once_kept_until_forgotten_and_failed_by_close() {
        let mut table = granted();
        assert_eq!(start(&mut table, 0, t("h", 1), None), Admission::Invalid);
        assert_eq!(start(&mut table, 2, t("", 1), None), Admission::Invalid);
        assert_eq!(start(&mut table, 2, t("h", 0), None), Admission::Invalid);
        let long = "h".repeat(256);
        assert_eq!(start(&mut table, 2, t(&long, 1), None), Admission::Invalid);
        assert_eq!(
            start(&mut table, 2, t(&long[1..], 1), None),
            Admission::Accepted
        );
        assert_eq!(start(&mut table, 2, t("h", 1), None), Admission::Duplicate);
        assert_eq!(start(&mut table, 1, t("h", 1), None), Admission::Invalid);
        let g = generation(&table.flush());
        table.settle(
            g,
            Settled::Bound {
                local: 5,
                alive: true,
            },
        );
        assert!(started(&table, 2).is_some());
        assert!(started(&table, 2).is_some());
        table.forget(2);
        assert_eq!(table.outcome(2), None);
        assert_eq!(start(&mut table, 2, t("h", 1), None), Admission::Invalid);
        // Thirty-one starts fill the table; a stop still fits once.
        for request in 10..41 {
            assert_eq!(
                start(&mut table, request, t("q", 1), None),
                Admission::Accepted
            );
        }
        assert_eq!(start(&mut table, 41, t("q", 1), None), Admission::Busy);
        assert_eq!(stop(&mut table, 42, t("z", 1)), Admission::Accepted);
        assert_eq!(stop(&mut table, 43, t("z", 1)), Admission::Busy);
        table.forget(42);
        assert_eq!(start(&mut table, 44, t("q", 1), None), Admission::Busy);
        table.forget(10);
        assert_eq!(start(&mut table, 44, t("q", 1), None), Admission::Accepted);
        table.close();
        assert!(failed(&table, 11) && failed(&table, 44));
        assert_eq!(start(&mut table, 45, t("q", 1), None), Admission::Retired);
    }

    #[test]
    fn revisions_only_rise_and_nothing_is_published_after_the_closed_view() {
        let mut table = Table::new(&[]);
        let mut last = 0;
        let mut check = |table: &mut Table| {
            if let Some(view) = table.flush().view {
                assert!(view.revision > last);
                last = view.revision;
            }
        };
        table.grant(1);
        check(&mut table);
        start(&mut table, 1, t("h", 1), None);
        check(&mut table);
        table.settle(
            1,
            Settled::Bound {
                local: 9,
                alive: true,
            },
        );
        check(&mut table);
        table.evicted();
        check(&mut table);
        table.close();
        let out = table.flush();
        let view = out.view.unwrap();
        assert!(view.closed && view.entries.is_empty() && view.revision > last);
        table.finished(1);
        table.evicted();
        table.grant(2);
        assert!(table.flush().view.is_none());
        // Closing a table that never had a row still publishes once.
        let mut empty = Table::new(&[]);
        empty.close();
        assert_eq!(
            empty.flush().view.map(|v| (v.revision, v.closed)),
            Some((1, true))
        );
    }

    #[test]
    fn target_rules() {
        let mut table = Table::new(&[]);
        table.admit(1, &t("h", 1), false);
        table.start(1, t("h", 1), Some(0), &alive);
        assert_eq!(shown(&table), [("h".into(), 1, 0, 0, State::Failed)]);
        table.grant(1);
        table.admit(2, &t("h", 1), false);
        table.start(2, t("h", 1), Some(0), &alive);
        assert_eq!(table.flush().launches[0].local, None);
    }

    #[test]
    fn automatic_rows_wait_hidden_and_start_once_at_the_first_grant() {
        let ports: Vec<u16> = [8080, 8080, 0].into_iter().chain(1..=70).collect();
        let mut table = Table::new(&ports);
        assert_eq!(table.rows.len(), ROWS);
        assert!(table.view().entries.is_empty() && table.view().auto_overflow.is_none());
        // A manual start before the grant fails on the automatic row itself.
        start(&mut table, 1, t("localhost", 8080), None);
        assert_eq!(
            shown(&table),
            [("localhost".into(), 8080, 0, 0, State::Failed)]
        );
        table.flush();
        table.grant(1);
        let out = table.flush();
        let launched: Vec<u16> = out.launches.iter().map(|l| l.target.port).collect();
        assert_eq!(
            launched,
            [8080].into_iter().chain(1..=63).collect::<Vec<_>>()
        );
        assert_eq!(out.view.unwrap().auto_overflow, Some(64));
        // Only the first grant applies the list.
        table.revoke(1);
        table.grant(2);
        assert!(table.flush().launches.is_empty());
        // Never granted: the rows are never shown.
        let mut table = Table::new(&[1, 2]);
        table.close();
        assert!(table.flush().view.unwrap().entries.is_empty());
        assert!(table.running.is_empty());
    }

    #[test]
    fn a_full_table_reports_failures_without_adding_or_dropping_rows() {
        let mut table = granted();
        for port in 1..=64 {
            start(&mut table, u64::from(port), t("h", port), None);
            let g = generation(&table.flush());
            table.settle(
                g,
                Settled::Bound {
                    local: port,
                    alive: true,
                },
            );
            table.forget(u64::from(port));
        }
        table.flush();
        let before = table.view();
        start(&mut table, 100, t("h", 65), None);
        let out = table.flush();
        assert!(out.launches.is_empty() && out.view.is_none() && failed(&table, 100));
        assert_eq!(table.view(), before);
        // Existing rows are still reused and retried.
        start(&mut table, 101, t("h", 3), None);
        assert_eq!(started(&table, 101), Some((3, 3)));
        table.finished(5);
        start(&mut table, 102, t("h", 5), None);
        assert_eq!(table.flush().launches.len(), 1);
        // A removed row frees its place.
        stop(&mut table, 103, t("h", 7));
        table.flush();
        start(&mut table, 104, t("h", 65), None);
        assert_eq!(table.flush().launches.len(), 1);
        // Without a grant new targets still stop at the bound.
        let mut table = Table::new(&[]);
        for port in 1..=70 {
            start(&mut table, u64::from(port), t("h", port), None);
            table.forget(u64::from(port));
        }
        assert_eq!(table.view().entries.len(), ROWS);
    }
}
