// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A panic while tmux is coordinated costs that coordination, never the
//! terminals. The ledger reaches the driver only through here. A panic in what
//! the ledger keeps itself still ends the process.

use super::*;
use moke_domain::SessionTmuxPresence;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{PoisonError, Weak};

/// Where the storage finds the hub that is in use.
pub(crate) type Published = Arc<Mutex<Weak<Mutex<TmuxHub>>>>;

#[derive(Default)]
pub(crate) struct Contained(Option<Driver>);

impl Contained {
    /// `None` without a driver, and when it panicked. Then another one has
    /// taken its place, which has answered whoever waited for something.
    pub(crate) fn run<R>(&mut self, work: impl FnOnce(&mut Driver) -> R) -> Option<R> {
        let driver = self.0.as_mut()?;
        let done = catch_unwind(AssertUnwindSafe(|| work(driver)));
        if done.is_err() {
            self.0 = self.0.take().map(Driver::replaced);
        }
        done.ok()
    }
    /// The host answers a step once. What it keeps for the step ends with that,
    /// also when the driver panics over the answer. Nothing runs again.
    pub(crate) fn answer(
        &mut self,
        id: OperationId,
        execution: Option<u64>,
        answer: TmuxAnswer,
        prepared: Option<TmuxPrepared>,
    ) -> bool {
        #[cfg(feature = "vt")]
        let root = self.0.as_ref().and_then(|t| {
            let step = t.lookup(id).filter(|p| p.execution == execution)?;
            Some(step.write.as_ref()?.root)
        });
        let temporary = answer.temporary();
        let accepted = self.run(|t| t.answer(id, execution, answer, prepared));
        if accepted.is_none() {
            self.run(|t| {
                #[cfg(feature = "vt")]
                t.lost.writes.extend(root.map(|root| (id.serial, root)));
                t.late(id, temporary);
            });
        }
        accepted == Some(true)
    }
    pub(crate) fn start(
        &mut self,
        instance: u64,
        now: Duration,
        published: Published,
    ) -> Arc<Mutex<TmuxHub>> {
        let driver = self.0.get_or_insert_with(|| Driver::new(instance));
        driver.time = now;
        driver.publish(published);
        driver.hub.clone()
    }
    pub(crate) fn stop(&mut self) {
        self.0 = None;
    }
    pub(crate) fn started(&self) -> bool {
        self.0.is_some()
    }
    pub(crate) fn front(&self) -> Option<u64> {
        self.0.as_ref()?.front()
    }
    pub(crate) fn deadline(&self) -> Option<Duration> {
        self.0.as_ref()?.deadline()
    }
    #[cfg(test)]
    pub(crate) fn driver(&self) -> &Driver {
        self.0.as_ref().unwrap()
    }
    /// The state machine panics once it has taken so many more turns.
    #[cfg(test)]
    pub(crate) fn fail_after(&mut self, turns: usize) {
        self.0.as_mut().unwrap().fault = Some(turns);
    }
}

/// The last step of a choice, taken by the storage while it writes. After a
/// panic the hub is poisoned, and the next turn of the ledger replaces it.
pub(crate) fn remember(hub: &Mutex<TmuxHub>, check: TmuxRememberCheck, name: &str) -> bool {
    let commit = || hub.lock().unwrap().commit_remember_named(check, name);
    catch_unwind(AssertUnwindSafe(commit)).unwrap_or(false)
}

/// What is left of the connections of a driver that panicked.
#[derive(Default)]
pub(super) struct Lost {
    /// Connections that go on without tmux until they are closed, with what
    /// the next one like them should open.
    links: HashMap<String, (TmuxScope, Option<TmuxIntent>)>,
    /// Writes that may still run, and the owners of their sign-ins.
    #[cfg(feature = "vt")]
    writes: HashMap<u64, OperationId>,
}

impl Lost {
    pub fn listed(&self, id: &str) -> bool {
        self.links.contains_key(id)
    }
    pub fn intent(&self, scope: &TmuxScope) -> Option<TmuxIntent> {
        let (lost, intent) = self.links.get(&scope.connection_id)?;
        intent.clone().filter(|_| lost == scope)
    }
    pub fn close(&mut self, id: &str) -> bool {
        self.links.remove(id).is_some()
    }
    pub fn writing(&self) -> bool {
        #[cfg(feature = "vt")]
        return !self.writes.is_empty();
        #[cfg(not(feature = "vt"))]
        false
    }
}

impl TmuxAnswer {
    /// The connection that the host opened for the step, and only for it.
    pub(super) fn temporary(&self) -> Option<TmuxScope> {
        match self {
            Self::Temporary { connection } => Some(connection.scope.clone()),
            _ => None,
        }
    }
}

/// Nothing is known of it any more, and there is nothing to choose.
fn unchecked(scope: TmuxScope) -> TmuxView {
    TmuxView {
        scope,
        phase: TmuxPhase::Error,
        presence: SessionTmuxPresence::Unknown,
        reason: Some(TmuxUnknownReason::Unavailable),
        problem: Some(TmuxProblem::ProbeUnavailable),
        snapshot: None,
        last_binding: None,
        pane: None,
        busy: false,
        refreshing: false,
        restore_missing: false,
        target_changed: false,
        can_open: false,
        can_manage: false,
        can_create: false,
    }
}

impl Driver {
    fn publish(&mut self, published: Published) {
        *published.lock().unwrap_or_else(PoisonError::into_inner) = Arc::downgrade(&self.hub);
        self.published = published;
    }

    /// Another driver in place of this one, which panicked. It counts on from
    /// here, so nothing that is still under way is taken for something new.
    fn replaced(self) -> Self {
        let mut next = Self::new(self.instance);
        let hub = self.hub.lock().unwrap_or_else(PoisonError::into_inner);
        next.hub = Arc::new(Mutex::new(hub.successor()));
        next.publish(self.published);
        (next.next, next.high, next.time) = (self.next, self.high, self.time);
        // Whoever waits for these goes on doing so.
        next.delivered = self.delivered;
        next.observations = self.observations;
        next.lost = self.lost;
        #[cfg(feature = "vt")]
        for (serial, pending) in self.pending {
            if let Some(write) = pending.write {
                // It ends before it changes anything, if it still can.
                write.approval.send_replace(true);
                next.lost.writes.insert(serial, write.root);
            }
        }
        // The host may hold the first of these. Their work would be refused.
        next.out = self.out;
        for packet in &mut next.out {
            packet.delivery.tasks.clear();
            packet.done.clear();
        }
        next.base = self.last + 1;
        next.last = next.base;
        for mut link in self.links.into_values() {
            let intent = catch_unwind(AssertUnwindSafe(|| hub.reconnect_intent(&link.scope)));
            next.lose(&mut link, intent.ok().flatten());
        }
        next
    }

    /// Lets a connection go on without tmux, and says so.
    fn lose(&mut self, link: &mut Link, intent: Option<TmuxIntent>) {
        let scope = link.scope.clone();
        let view = unchecked(scope.clone());
        link.observe_attachment(&view);
        let sample = link.sample;
        self.append(|d| {
            d.views.push(view);
            d.samples.push(sample);
            if link.temporary {
                d.resources.push(TmuxResource::Release {
                    scope: scope.clone(),
                });
            }
        });
        // The host closes a temporary one without another word of it.
        if !link.temporary {
            let id = scope.connection_id.clone();
            self.lost.links.insert(id, (scope, intent));
        }
    }

    /// What `input` comes to when the driver panicked over it. A terminal
    /// opens without tmux, and a choice still gets a ticket.
    pub(super) fn again(&mut self, input: I) -> TmuxReceipt {
        let accepted = match input {
            I::Issue { .. } => return self.input(input),
            I::Register { connection } => {
                self.tick();
                let intent = connection.intent.clone().for_reconnect();
                self.lose(&mut Link::registered_link(&connection, None), Some(intent));
                true
            }
            I::Close { scope } => self.lost.close(&scope.connection_id),
            _ => false,
        };
        TmuxReceipt {
            accepted,
            ticket: None,
        }
    }

    /// An answer to a step of the driver before this one still ends what the
    /// host keeps for it.
    pub(super) fn late(&mut self, id: OperationId, temporary: Option<TmuxScope>) {
        #[cfg(feature = "vt")]
        if let Some(root) = self.lost.writes.remove(&id.serial) {
            self.resource(TmuxResource::Finished { root });
        }
        #[cfg(not(feature = "vt"))]
        let _ = id;
        if let Some(scope) = temporary {
            self.resource(TmuxResource::Release { scope });
        }
    }
}
