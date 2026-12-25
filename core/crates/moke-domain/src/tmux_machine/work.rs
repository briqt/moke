// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use TmuxMutation as Mutation;
use TmuxWireCode as Code;

impl TmuxHub {
    pub(super) fn begin(&mut self, mut j: Job) {
        let key = j.step.scope.clone();
        let Some(c) = self.get_mut(&key) else {
            return self.fail(j);
        };
        if c.terminated {
            // A detach ahead of this read can end the candidate without an EOF.
            if matches!(j.phase, Phase::Candidate(_)) {
                self.release(&mut j);
                return self.selected(j, false);
            }
            return self.fail(j);
        }
        if let Action::Track { enabled } = j.action {
            let Some(binding) = c
                .view
                .current()
                .filter(|_| c.view.verified().is_some())
                .cloned()
            else {
                return self.fail(j);
            };
            if !enabled
                || c.scroll_target.as_ref().is_some_and(|b| {
                    b.client == binding.client && tmux_same_object(&b.session, &binding.session)
                })
            {
                return self.tracked(j, binding);
            }
            // Record the attempt before validation, even if its reply is lost.
            c.scroll_target = Some(binding.clone());
            c.tracking = Some(j.step.op_id);
            j.phase = Phase::Track(Box::new(binding));
        }
        let (selection, require_current) = j.selection();
        let selection = if let Phase::Track(b) = &j.phase {
            let Some(s) = c.view.selection_for_read().filter(|s| {
                tmux_same_object(&s.session, &b.session)
                    && s.expected_client.as_ref() == Some(&b.client)
            }) else {
                return self.fail(j);
            };
            Some(s)
        } else {
            selection.cloned()
        };
        // A candidate comes from another list, and may have none of its own yet.
        let candidate = matches!(j.phase, Phase::Candidate(_));
        if let Some(s) = &selection
            && (s.scope != key
                || s.generation < 1
                || c.view
                    .snapshot
                    .as_ref()
                    .map_or(!candidate, |snap| s.generation > snap.generation))
        {
            c.view.problem = Some(Problem::ObjectChanged);
            self.publish(&key);
            return self.fail(j);
        }
        c.active = Some(j.step.op_id);
        let creating = matches!(j.phase, Phase::Creating);
        if creating && (c.view.restore_missing || c.view.ended() || c.view.target_changed) {
            return self.fail(j);
        }
        if creating
            || matches!(
                j.action,
                Action::Kill { .. } | Action::Rename { .. } | Action::Detach { .. }
            )
            || matches!(j.action, Action::EndCurrent { .. }) && matches!(j.phase, Phase::Single)
        {
            c.view.busy = true;
            if !c.view.restore_missing {
                c.view.problem = None;
            }
            j.busy = true;
            self.publish(&key);
        }
        let now = self.now;
        let plan = self.get_mut(&key).unwrap().read(now);
        self.publish(&key);
        let Some(plan) = plan else {
            return self.after_read(j, false);
        };
        j.next(Stage::Read(plan.clone()));
        self.out.effects.push(Effect::Observe {
            step: j.step.clone(),
            plan,
            selection,
            require_current: require_current || matches!(j.phase, Phase::Track(_)),
        });
        self.save(j);
    }

    pub(super) fn claim_step(&mut self, step: &TmuxStep, route: Option<&TmuxRoute>) -> bool {
        let Some(j) = self.jobs.get(&step.op_id) else {
            return false;
        };
        if j.claimed
            || j.step != *step
            || !matches!(
                j.stage,
                Stage::Read(_) | Stage::Write { .. } | Stage::Open | Stage::TempOpen | Stage::Reuse
            )
        {
            return false;
        }
        let saved_route = route
            .is_some_and(|r| r.stamp == j.source.target_stamp && r.epoch == j.source.network_epoch)
            && self.route_live(&j.source);
        let valid = self.get(&step.scope).is_some_and(|c| match &j.stage {
            Stage::Read(plan) => c.live(plan),
            Stage::Write { plan, .. } => {
                !c.terminated
                    && c.reg.ready.as_ref() == Some(&plan.ready)
                    && match &plan.mutation {
                        Mutation::Scroll { binding } => {
                            c.view.verified().is_some()
                                && c.view.current().is_some_and(|b| {
                                    b.owner == binding.owner
                                        && b.client == binding.client
                                        && tmux_same_object(&b.session, &binding.session)
                                })
                        }
                        Mutation::Create { .. } => {
                            saved_route
                                && !c.view.target_changed
                                && !c.view.ended()
                                && !c.view.restore_missing
                                && c.view.verified().is_some()
                        }
                        _ => j
                            .selection()
                            .0
                            .is_some_and(|s| c.view.matches(s, j.selection().1)),
                    }
            }
            // The source may have reached EOF after validation. Open still
            // targets the frozen session on the checked route.
            Stage::Open | Stage::TempOpen => saved_route,
            Stage::Reuse => saved_route && self.reuse_live(j),
            _ => false,
        });
        if !valid {
            if !self.skip_candidate_read(step.op_id, &step.scope) {
                self.cancel(step.op_id);
            }
            return false;
        }
        if matches!(j.stage, Stage::Reuse) {
            let job = self.jobs.remove(&step.op_id).unwrap();
            self.reuse(job);
        } else {
            self.jobs.get_mut(&step.op_id).unwrap().claimed = true;
        }
        true
    }

    pub(super) fn complete(&mut self, step: TmuxStep, reply: Reply) -> bool {
        if !self.jobs.get(&step.op_id).is_some_and(|j| {
            j.step == step && j.claimed && matches!(j.stage, Stage::Read(_) | Stage::Write { .. })
        }) {
            return false;
        }
        let mut j = self.jobs.remove(&step.op_id).unwrap();
        match std::mem::replace(&mut j.stage, Stage::Queued) {
            Stage::Read(plan) => {
                let fresh = self.read_reply(&step.scope, &plan, reply);
                if let Some(c) = self.get_mut(&step.scope) {
                    c.view.refreshing = false;
                    self.publish(&step.scope);
                }
                self.after_read(j, fresh);
            }
            Stage::Write { plan, current } => self.write_reply(j, plan, current, reply),
            _ => unreachable!(),
        }
        true
    }

    fn read_reply(&mut self, key: &TmuxScope, plan: &TmuxReadPlan, reply: Reply) -> bool {
        let Some(c) = self.get_mut(key) else {
            return false;
        };
        if c.terminated || c.generation != plan.generation || c.epoch != plan.epoch {
            return false;
        }
        if c.answered(&reply) && c.next_poll.is_some() {
            self.schedule_poll(key);
        }
        let c = self.get_mut(key).unwrap();
        let mut live = false;
        if !c.live(plan) {
            c.view.uncertain(Problem::IdentityUnknown, false);
        } else if let Reply::Observation {
            frame,
            verified,
            binding,
        } = reply
        {
            if c.peer.is_some() && frame.peer_boot_id.is_some() && c.peer != frame.peer_boot_id {
                c.view.target_changed = true;
                c.view.can_open = false;
                self.publish(key);
                self.get_mut(key)
                    .unwrap()
                    .view
                    .uncertain(Problem::TargetChanged, false);
            } else if verified {
                c.observed(frame, binding.map(|b| *b));
                live = true;
            } else {
                use TmuxWireKind::*;
                let problem = match frame.kind {
                    NotInstalled => Problem::NotInstalled,
                    Outdated => Problem::Outdated,
                    Unsupported => Problem::PlatformUnsupported,
                    Error => Problem::ProbeUnavailable,
                    _ => Problem::IdentityUnknown,
                };
                c.view.uncertain(problem, frame.kind == Pending);
            }
        } else {
            let problem = match reply {
                Reply::None | Reply::Unfinished => Problem::ProbeUnavailable,
                Reply::OtherServer => Problem::OtherServer,
                _ => Problem::InvalidResponse,
            };
            c.view.uncertain(problem, false);
        }
        self.publish(key);
        live
    }

    fn after_read(&mut self, mut j: Job, fresh: bool) {
        let key = j.step.scope.clone();
        let c = self.get(&key).unwrap();
        if matches!(j.action, Action::Refresh) {
            let state = c.view.clone();
            return self.finish(j, Outcome::Refreshed { state });
        }
        if matches!(j.action, Action::FreshPane) {
            let sample = if fresh { c.view.pane.clone() } else { None };
            return self.finish(j, Outcome::Pane { sample });
        }
        if let Phase::Ready(index) = j.phase {
            let stop = c.view.phase == TmuxPhase::NotInstalled
                || c.view.restore_missing
                || c.view.target_changed;
            self.release(&mut j);
            if fresh && !stop {
                j.phase = Phase::Creating;
                self.save(j);
            } else if stop || index >= 4 {
                self.fail(j);
            } else {
                j.phase = Phase::Ready(index + 1);
                self.wait(j, (1 << index) * SECOND);
            }
            return;
        }
        let (selection, require_current) = j.selection();
        let matches = if let Phase::Track(b) = &j.phase {
            c.view.current().is_some_and(|cur| {
                cur.client == b.client && tmux_same_object(&cur.session, &b.session)
            })
        } else {
            selection.is_none_or(|s| c.view.matches(s, require_current))
        };
        if fresh && !matches {
            self.get_mut(&key).unwrap().view.problem = Some(Problem::ObjectChanged);
            self.publish(&key);
        }
        let valid = fresh && matches;
        if matches!(
            j.phase,
            Phase::Source | Phase::Candidate(_) | Phase::Track(_) | Phase::CheckEnd
        ) {
            self.out.effects.push(Effect::Validated {
                step: j.step.clone(),
                valid,
            });
        }
        if matches!(j.phase, Phase::Candidate(_) | Phase::Source) {
            self.release(&mut j);
            return self.selected(j, valid);
        }
        if let Phase::Track(binding) = &j.phase {
            let binding = binding.as_ref().clone();
            self.release(&mut j);
            if !valid {
                return self.tracked(j, binding);
            }
            return self.write(j, Mutation::Scroll { binding }, false);
        }
        if !valid {
            return self.fail(j);
        }
        if let Action::EndCurrent {
            selection,
            only_if_alone: true,
        } = &j.action
            && !self.get(&key).unwrap().view.alone_in(selection)
        {
            return self.fail(j);
        }
        if matches!(j.phase, Phase::CheckEnd) {
            self.release(&mut j);
            j.phase = Phase::Single;
            self.save(j);
            return;
        }
        let c = self.get(&key).unwrap();
        let mutation = match &j.action {
            Action::Validate { .. } => return self.finish(j, Outcome::Success { value: true }),
            Action::Create { name } => {
                if !self.route_live(&j.source)
                    || c.view.target_changed
                    || c.view.restore_missing
                    || c.view.ended()
                {
                    return self.fail(j);
                }
                Mutation::Create {
                    name: name.clone(),
                    socket: c.socket.clone().unwrap(),
                    server: c.view.verified().unwrap().observation.server.clone(),
                }
            }
            Action::Rename { selection, name } => Mutation::Rename {
                target: selection.session.clone(),
                name: name.clone(),
            },
            Action::Kill { selection } => Mutation::Kill {
                target: selection.session.clone(),
                only_if_alone: false,
            },
            Action::EndCurrent {
                selection,
                only_if_alone,
            } => Mutation::Kill {
                target: selection.session.clone(),
                only_if_alone: *only_if_alone,
            },
            Action::Detach { selection } => Mutation::Detach {
                target: selection.session.clone(),
            },
            _ => unreachable!(),
        };
        if let Mutation::Rename { name, .. } | Mutation::Create { name, .. } = &mutation
            && !crate::tmux_wire::name(name)
        {
            self.get_mut(&key)
                .unwrap()
                .view
                .uncertain(Problem::ActionFailed, false);
            self.publish(&key);
            return self.fail(j);
        }
        let current = j.selection().0.is_some_and(|s| {
            c.view
                .current()
                .is_some_and(|b| tmux_same_object(&b.session, &s.session))
        });
        self.write(j, mutation, current);
    }

    fn write(&mut self, mut j: Job, mutation: Mutation, current: bool) {
        let c = self.get(&j.step.scope).unwrap();
        let plan = TmuxWritePlan {
            ready: c.reg.ready.clone().unwrap(),
            peer: c.peer.clone().unwrap(),
            mutation,
        };
        j.next(Stage::Write {
            plan: plan.clone(),
            current,
        });
        self.out.effects.push(Effect::Operate {
            step: j.step.clone(),
            plan,
        });
        self.save(j);
    }

    // A data EOF may have invalidated the read generation. The independent
    // command receipt still applies to its frozen object until explicit close.
    fn write_reply(&mut self, mut j: Job, plan: TmuxWritePlan, current: bool, reply: Reply) {
        let key = j.step.scope.clone();
        let c = self.get_mut(&key).unwrap();
        let elsewhere = matches!(reply, Reply::OtherServer);
        let (code, created) = match reply {
            Reply::Operation(o) => (
                o.code,
                o.server.zip(o.created).map(|(server, row)| TmuxSessionRef {
                    server,
                    id: row.id,
                    name: row.name,
                    created: row.created,
                }),
            ),
            _ => (Code::Unknown, None),
        };
        let error = match code {
            _ if elsewhere => Problem::OtherServer,
            Code::Stale => Problem::ObjectChanged,
            Code::Exists => Problem::NameExists,
            Code::Failed => Problem::ActionFailed,
            _ => Problem::ResultUnknown,
        };
        if let Mutation::Scroll { binding } = plan.mutation {
            if code != Code::Ok && c.view.current() == Some(&binding) {
                c.view.problem = Some(if code == Code::Exists {
                    Problem::ResultUnknown
                } else {
                    error
                });
                self.publish(&key);
            }
            return self.tracked(j, binding);
        }
        if code != Code::Ok
            || (created.is_some() && !matches!(plan.mutation, Mutation::Create { .. }))
        {
            c.view.uncertain(error, false);
            self.publish(&key);
            return self.fail(j);
        }
        match plan.mutation {
            Mutation::Create {
                name,
                socket,
                server,
            } => {
                let Some(target) = created.filter(|t| {
                    tmux_valid_ref(t)
                        && t.name == name
                        && t.server.socket_path == socket
                        && t.server.boot_id == plan.peer
                        && server.as_ref().is_none_or(|s| *s == t.server)
                }) else {
                    c.view.uncertain(Problem::ResultUnknown, false);
                    self.publish(&key);
                    return self.fail(j);
                };
                c.view.unverify();
                c.view.problem = None;
                self.publish(&key);
                self.release(&mut j);
                return self.open(j, target, false);
            }
            Mutation::Rename { mut target, name } => {
                c.renamed(&target, &name, false);
                self.publish(&key);
                self.release(&mut j);
                for id in self.order.clone() {
                    let local = self.connections.get_mut(&id).unwrap();
                    if local.reg.scope.target_stamp == key.target_stamp && local.known(&target) {
                        let scope = local.reg.scope.clone();
                        local.renamed(&target, &name, true);
                        self.out.effects.push(Effect::Broadcast {
                            scope: scope.clone(),
                            target: target.clone(),
                            name: name.clone(),
                        });
                        self.publish(&scope);
                    }
                }
                let previous = std::mem::replace(&mut target.name, name);
                return self.remember(
                    j,
                    target,
                    None,
                    Some(previous),
                    Outcome::Success { value: true },
                );
            }
            Mutation::Kill { target, .. } => c.removed(&target, true, current),
            Mutation::Detach { target } => c.removed(&target, false, current),
            Mutation::Scroll { .. } => unreachable!(),
        }
        self.publish(&key);
        self.finish(j, Outcome::Success { value: true });
    }
}
