// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;

impl TmuxHub {
    pub(super) fn issue(&mut self, host: &str) -> u64 {
        let ticket = self.tickets.entry(host.into()).or_default();
        *ticket = ticket.checked_add(1).expect("ticket overflow");
        *ticket
    }
    pub fn is_current(&self, host: &str, ticket: u64) -> bool {
        ticket > 0 && self.tickets.get(host) == Some(&ticket)
    }
    pub fn assigned(&self, scope: &TmuxScope) -> Option<u64> {
        self.get(scope).map(|c| c.reg.ticket)
    }
    pub fn claim_ticket(&mut self, scope: &TmuxScope, ticket: u64) -> bool {
        if self
            .get(scope)
            .is_none_or(|c| !self.is_current(&c.reg.host_id, ticket))
        {
            return false;
        }
        self.get_mut(scope).unwrap().reg.ticket = ticket;
        true
    }
    pub(super) fn route_live(&self, scope: &TmuxScope) -> bool {
        self.get(scope).is_some_and(|c| !c.view.target_changed)
    }
    // Freeze each candidate once. A stale list after creation is a hint only,
    // so try verified lists first, preserving session order within each group.
    // Those that were opened for it and never seen in there come last.
    fn candidates(&self, source: &TmuxScope, target: &TmuxSessionRef) -> VecDeque<TmuxSelection> {
        let origin = self.get(source).unwrap();
        let mut verified = VecDeque::new();
        let mut stale = VecDeque::new();
        let mut unseen = VecDeque::new();
        for id in &self.order {
            let c = &self.connections[id];
            if c.terminated
                || c.view.target_changed
                || c.reg.host_id != origin.reg.host_id
                || c.reg.scope.target_stamp != source.target_stamp
                || c.reg.scope.network_epoch != source.network_epoch
            {
                continue;
            }
            if let Some(s) = c
                .view
                .selection_for_read()
                .filter(|s| tmux_same_object(&s.session, target))
            {
                if c.view.verified().is_some() {
                    verified.push_back(s);
                } else {
                    stale.push_back(s);
                }
            } else if let Some(s) = c.awaited().filter(|s| tmux_same_object(&s.session, target)) {
                unseen.push_back(s);
            }
        }
        verified.append(&mut stale);
        verified.append(&mut unseen);
        verified
    }

    // Losing a candidate during its read does not withdraw the source's choice.
    // Once validated, the normal strict reuse and memory checks still apply.
    pub(super) fn skip_candidate_read(&mut self, id: u64, scope: &TmuxScope) -> bool {
        if !self.jobs.get(&id).is_some_and(|j| {
            j.step.scope == *scope
                && matches!(j.phase, Phase::Candidate(_))
                && matches!(j.stage, Stage::Queued | Stage::Read(_))
        }) {
            return false;
        }
        let mut j = self.jobs.remove(&id).unwrap();
        if matches!(j.stage, Stage::Read(_))
            && let Some(c) = self.get_mut(scope)
            && c.view.refreshing
        {
            c.view.refreshing = false;
            self.publish(scope);
        }
        self.release(&mut j);
        self.selected(j, false);
        true
    }

    pub(super) fn selected(&mut self, mut j: Job, valid: bool) {
        let Action::Select {
            selection,
            take_over,
        } = &j.action
        else {
            unreachable!()
        };
        if !self.route_live(&j.source) {
            return self.fail(j);
        }
        let target = selection.session.clone();
        let take = *take_over;
        if matches!(j.phase, Phase::Source) {
            if !valid {
                return self.fail(j);
            }
            if take {
                return self.open(j, target, true);
            }
            j.phase = Phase::Candidate(self.candidates(&j.source, &target));
        } else if valid && self.reuse_live(&j) {
            j.next(Stage::Reuse);
            self.out.effects.push(Effect::Reuse {
                step: j.step.clone(),
                source: j.source.clone(),
            });
            return self.save(j);
        } else if let Phase::Candidate(queue) = &mut j.phase {
            queue.pop_front();
        }
        let Phase::Candidate(queue) = &mut j.phase else {
            unreachable!()
        };
        while let Some(candidate) = queue.front() {
            if self
                .get(&candidate.scope)
                .is_some_and(|c| !c.terminated && !c.view.target_changed)
            {
                j.step.scope = candidate.scope.clone();
                j.stage = Stage::Queued;
                return self.save(j);
            }
            queue.pop_front();
        }
        self.open(j, target, false);
    }

    pub(super) fn reuse(&mut self, j: Job) {
        let key = &j.step.scope;
        let Some(binding) = self.get(key).and_then(|c| c.view.current()).cloned() else {
            return self.fail(j);
        };
        // A newer ticket supersedes the preference, not the validated session.
        self.claim_ticket(key, j.ticket);
        let outcome = Outcome::Session {
            connection_id: Some(key.connection_id.clone()),
        };
        self.remember(j, binding.session.clone(), Some(binding), None, outcome);
    }

    pub(super) fn reuse_live(&self, j: &Job) -> bool {
        let Phase::Candidate(queue) = &j.phase else {
            return false;
        };
        let Some(s) = queue.front() else {
            return false;
        };
        self.route_live(&j.source)
            && self
                .get(&s.scope)
                .is_some_and(|c| !c.terminated && !c.view.target_changed && c.view.matches(s, true))
    }
    pub(super) fn open(&mut self, mut j: Job, target: TmuxSessionRef, take_over: bool) {
        if !self.route_live(&j.source) {
            return self.fail(j);
        }
        let ssh_fallback = self.get(&j.source).unwrap().reg.ssh_fallback;
        j.step.scope = j.source.clone();
        j.next(Stage::Open);
        self.out.effects.push(Effect::OpenSession {
            step: j.step.clone(),
            target,
            ticket: j.ticket,
            take_over,
            ssh_fallback,
        });
        self.save(j);
    }
    pub(super) fn opened(&mut self, step: TmuxStep, connection_id: Option<String>) -> bool {
        if !self
            .jobs
            .get(&step.op_id)
            .is_some_and(|j| j.step == step && j.claimed && matches!(j.stage, Stage::Open))
        {
            return false;
        }
        let j = self.jobs.remove(&step.op_id).unwrap();
        // The host opened it before it answers, so it may even have ended.
        if let Some(id) = &connection_id
            && let Some(c) = self.connections.get_mut(id)
        {
            c.origin = Some(j.source.clone());
            self.tell_origin(id);
        }
        self.finish(j, Outcome::Session { connection_id });
        true
    }

    /// The host owns an unaccepted connection, including a late handoff after
    /// cancellation. Once accepted, all exits converge on finish().
    pub(super) fn temp_opened(
        &mut self,
        step: TmuxStep,
        connection: Option<TmuxRegistration>,
    ) -> bool {
        if !self
            .jobs
            .get(&step.op_id)
            .is_some_and(|j| j.step == step && j.claimed && matches!(j.stage, Stage::TempOpen))
        {
            return false;
        }
        let mut j = self.jobs.remove(&step.op_id).unwrap();
        let Some(reg) = connection else {
            self.fail(j);
            return false;
        };
        let source = self.get(&j.source).unwrap();
        if source.view.target_changed
            || reg.host_id != source.reg.host_id
            || reg.scope.target_stamp != j.source.target_stamp
            || reg.scope.network_epoch != j.source.network_epoch
            || reg.network_id != source.reg.network_id
            || reg.ssh_fallback != source.reg.ssh_fallback
            || reg.persistent
            || reg.ticket != 0
            || reg.intent != TmuxIntent::None
        {
            self.fail(j);
            return false;
        }
        let scope = reg.scope.clone();
        let ready = reg.ready.is_some();
        if !self.register(reg, None) {
            self.fail(j);
            return false;
        }
        j.temp = Some(scope.clone());
        j.step.scope = scope;
        if ready {
            j.phase = Phase::Ready(0);
            j.stage = Stage::Queued;
            self.save(j);
        } else {
            self.wait(j, 180 * SECOND);
        }
        true
    }

    pub(super) fn tracked(&mut self, j: Job, binding: TmuxBinding) {
        let outcome = Outcome::Tracked {
            binding: Some(binding.clone()),
        };
        self.remember(j, binding.session.clone(), Some(binding), None, outcome);
    }

    pub(super) fn remember(
        &mut self,
        mut j: Job,
        target: TmuxSessionRef,
        binding: Option<TmuxBinding>,
        previous_name: Option<String>,
        outcome: Outcome,
    ) {
        let c = self.get(&j.step.scope).unwrap();
        if !c.reg.persistent
            || c.view.target_changed
            || c.reg.ticket != j.ticket
            || !self.is_current(&c.reg.host_id, j.ticket)
            || binding
                .as_ref()
                .is_some_and(|b| c.view.current() != Some(b) || c.view.verified().is_none())
        {
            return self.finish(j, outcome);
        }
        j.step.step_id += 1;
        j.claimed = false;
        let evidence = TmuxRemember {
            step: j.step.clone(),
            host_id: c.reg.host_id.clone(),
            ticket: j.ticket,
            target,
            binding,
            previous_name,
        };
        self.out.effects.push(Effect::RememberPrepare {
            evidence: evidence.clone(),
        });
        j.stage = Stage::Remember {
            evidence: Box::new(evidence),
            checked: false,
            outcome: Box::new(outcome),
        };
        self.save(j);
    }

    /// Called once in the local storage transaction immediately before assigning
    /// the new value. The original ticket is never reconstructed from the host.
    pub fn commit_remember(&mut self, check: TmuxRememberCheck) -> bool {
        self.check_remember(check, None)
    }

    /// Bind the proposed value to the same evidence as the ticket and route.
    pub fn commit_remember_named(&mut self, check: TmuxRememberCheck, name: &str) -> bool {
        self.check_remember(check, Some(name))
    }

    fn check_remember(&mut self, check: TmuxRememberCheck, proposed: Option<&str>) -> bool {
        let Some(j) = self.jobs.get_mut(&check.step.op_id) else {
            return false;
        };
        if j.step != check.step {
            return false;
        }
        let Stage::Remember {
            evidence, checked, ..
        } = &mut j.stage
        else {
            return false;
        };
        if *checked {
            return false;
        }
        *checked = true;
        if proposed.is_some_and(|name| name != evidence.target.name) {
            return false;
        }
        let e = evidence.clone();
        let source = j.source.clone();
        let Some(c) = self.get(&e.step.scope) else {
            return false;
        };
        if !self.route_live(&source)
            || c.view.target_changed
            || !check.persistent
            || !c.reg.persistent
            || e.host_id != check.host_id
            || check.route_stamp != e.step.scope.target_stamp
            || check.network_epoch != e.step.scope.network_epoch
            || c.reg.ticket != e.ticket
            || !self.is_current(&e.host_id, e.ticket)
        {
            return false;
        }
        if let Some(old) = &e.previous_name {
            return check.saved_name == *old
                && check.saved_stamp == check.route_stamp
                && c.known(&e.target)
                && c.view
                    .snapshot
                    .as_ref()
                    .and_then(|s| {
                        s.observation
                            .sessions
                            .iter()
                            .find(|r| r.id == e.target.id && r.created == e.target.created)
                    })
                    .is_some_and(|row| row.name == e.target.name);
        }
        !c.terminated
            && e.binding.is_some()
            && c.view.current() == e.binding.as_ref()
            && c.view.verified().is_some()
            && (check.saved_stamp != check.route_stamp || check.saved_name != e.target.name)
    }

    pub(super) fn remembered(
        &mut self,
        step: TmuxStep,
        failure: Option<TmuxRememberFailure>,
    ) -> bool {
        if !self
            .jobs
            .get(&step.op_id)
            .is_some_and(|j| j.step == step && matches!(j.stage, Stage::Remember { .. }))
        {
            return false;
        }
        let mut j = self.jobs.remove(&step.op_id).unwrap();
        let Stage::Remember {
            outcome, evidence, ..
        } = std::mem::replace(&mut j.stage, Stage::Queued)
        else {
            unreachable!()
        };
        if matches!(j.phase, Phase::Candidate(_)) && !self.reuse_live(&j) {
            self.fail(j);
            return true;
        }
        if let Some(reason) = failure
            && self.is_current(&evidence.host_id, evidence.ticket)
            && let Some(c) = self.get_mut(&step.scope)
        {
            c.view.problem = Some(match reason {
                TmuxRememberFailure::Unreadable => Problem::RememberUnreadable,
                TmuxRememberFailure::Encryption => Problem::RememberEncryption,
                TmuxRememberFailure::Invalid => Problem::RememberInvalid,
                TmuxRememberFailure::Io => Problem::RememberIo,
            });
            self.publish(&step.scope);
        }
        self.finish(j, *outcome);
        true
    }

    pub(super) fn wait(&mut self, mut j: Job, delay: u64) {
        let at_ns = self.now.saturating_add(delay);
        j.next(Stage::Waiting(at_ns));
        self.out.effects.push(Effect::Schedule { at_ns });
        self.save(j);
    }
    pub(super) fn ready(&mut self, scope: TmuxScope, ready: TmuxReady) -> bool {
        let Some(c) = self.get_mut(&scope) else {
            return false;
        };
        if c.terminated {
            return false;
        }
        let first = c.reg.ready.is_none();
        let changed = !first && c.reg.ready.as_ref() != Some(&ready);
        let observe = ready.nonce.is_some()
            || ready.capability.is_some()
            || c.reg.uses_mosh
            || c.reg.intent != TmuxIntent::None;
        c.reg.ready = Some(ready);
        if changed {
            c.epoch += 1;
            c.view.uncertain(Problem::IdentityUnknown, false);
            self.publish(&scope);
            return true;
        }
        if first {
            let poll = c.polling;
            let mut creating = false;
            for j in self.jobs.values_mut() {
                if j.step.scope == scope
                    && matches!(j.stage, Stage::Waiting(_))
                    && matches!(j.phase, Phase::Single)
                {
                    j.phase = Phase::Ready(0);
                    j.stage = Stage::Queued;
                    creating = true;
                }
            }
            if poll {
                self.poll(scope, !creating);
            } else if observe && !creating {
                self.start(scope, Action::Refresh, false);
            }
        }
        true
    }
    pub(super) fn visibility(
        &mut self,
        scope: TmuxScope,
        visible: bool,
        panel: bool,
        unknown: bool,
    ) -> bool {
        let Some(c) = self.get_mut(&scope) else {
            return false;
        };
        let observe = c.reg.uses_mosh || c.reg.persistent || c.reg.intent != TmuxIntent::None;
        let on = visible && !c.terminated && session_should_poll_tmux(observe, panel, unknown);
        let start = on && !c.polling && c.reg.ready.is_some();
        c.polling = on;
        if !on {
            c.next_poll = None;
        }
        if start {
            self.poll(scope, true);
        }
        true
    }
    fn poll(&mut self, scope: TmuxScope, read: bool) {
        self.schedule_poll(&scope);
        if read {
            self.start(scope, Action::Refresh, false);
        }
    }
    pub(super) fn schedule_poll(&mut self, scope: &TmuxScope) {
        let now = self.now;
        let c = self.get_mut(scope).unwrap();
        let at_ns = now.saturating_add(c.pause());
        c.next_poll = Some(at_ns);
        self.out.effects.push(Effect::Schedule { at_ns });
    }
    pub(super) fn tick(&mut self, now: u64) -> bool {
        if now < self.now {
            return false;
        }
        self.now = now;
        let due: Vec<_> = self
            .jobs
            .iter()
            .filter_map(|(id, j)| matches!(j.stage,Stage::Waiting(at) if at<=now).then_some(*id))
            .collect();
        for id in due {
            let Some(mut j) = self.jobs.remove(&id) else {
                continue;
            };
            if matches!(j.phase, Phase::Ready(_)) {
                j.stage = Stage::Queued;
                self.save(j);
            } else {
                if j.temp.is_none()
                    && let Some(c) = self.get_mut(&j.source)
                {
                    c.view.problem = Some(Problem::ProbeUnavailable);
                    self.publish(&j.source);
                }
                self.fail(j);
            }
        }
        for id in self.order.clone() {
            let c = &self.connections[&id];
            if c.next_poll.is_some_and(|at| at <= now) {
                self.poll(c.reg.scope.clone(), true);
            }
        }
        true
    }
}
