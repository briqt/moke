// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use SessionTmuxPresence as Presence;
use TmuxProblem as Problem;
use TmuxUnknownReason as Reason;

pub(super) struct Connection {
    pub reg: TmuxRegistration,
    pub view: TmuxView,
    pub active: Option<u64>,
    pub terminated: bool,
    route_matches: Option<bool>,
    // A list first seen after the route changed cannot grant management
    // authority. Previously witnessed sessions retain their original proof.
    pub first_seen_off_route: bool,
    pub epoch: u64,
    pub generation: i64,
    pub socket: Option<String>,
    pub peer: Option<String>,
    /// The client and session last set up for scrolling.
    pub scroll_target: Option<TmuxBinding>,
    pub tracking: Option<u64>,
    pub polling: bool,
    pub next_poll: Option<u64>,
    /// The connection whose user's choice opened this one.
    pub origin: Option<TmuxScope>,
    /// Reads given up in a row before their command ended by itself.
    unfinished: u32,
}

impl TmuxView {
    pub fn current(&self) -> Option<&TmuxBinding> {
        if let Presence::Attached { binding } = &self.presence {
            Some(binding)
        } else {
            None
        }
    }
    pub fn verified(&self) -> Option<&TmuxSnapshot> {
        self.snapshot.as_ref().filter(|s| s.verified)
    }
    pub fn ended(&self) -> bool {
        matches!(self.presence, Presence::Ended { .. })
    }
    pub(super) fn matches(&self, selection: &TmuxSelection, current: bool) -> bool {
        self.verified().is_some_and(|s| {
            tmux_selection_matches(selection, &self.scope, s, self.current(), current)
        })
    }
    pub(super) fn alone_in(&self, selection: &TmuxSelection) -> bool {
        self.verified().is_some_and(|s| {
            matching_row(&s.observation, &selection.session).is_some_and(|r| r.clients <= 1)
        })
    }
    // CREATED invalidates the list, but the attached client is still a
    // candidate for a fresh read. Only matches() can authorize reuse.
    pub(super) fn selection_for_read(&self) -> Option<TmuxSelection> {
        let binding = self.current()?;
        let snapshot = self.snapshot.as_ref()?;
        matching_row(&snapshot.observation, &binding.session)?;
        Some(TmuxSelection {
            scope: self.scope.clone(),
            generation: snapshot.generation,
            session: binding.session.clone(),
            expected_client: Some(binding.client.clone()),
        })
    }
    pub(super) fn project(&mut self, first_seen_off_route: bool) {
        if self.target_changed || self.verified().is_none() || self.current().is_none() {
            self.pane = None;
        }
        let ready = !self.busy && self.phase == TmuxPhase::Ready;
        self.can_manage = ready
            && !first_seen_off_route
            && self
                .verified()
                .and_then(|s| s.observation.server.as_ref())
                .is_some_and(tmux_server_witnessed)
            && !matches!(
                self.presence,
                Presence::Ended {
                    remote_ended: false,
                    ..
                }
            );
        self.can_create = ready
            && !self.target_changed
            && !self.restore_missing
            && !self.ended()
            && self.verified().is_some_and(|s| {
                matches!(
                    s.observation.kind,
                    TmuxWireKind::Ready | TmuxWireKind::NoServer
                )
            });
    }
    pub(super) fn unverify(&mut self) {
        if let Some(s) = &mut self.snapshot {
            s.verified = false;
        }
        self.pane = None;
    }
    pub(super) fn uncertain(&mut self, problem: Problem, pending: bool) {
        self.phase = if pending {
            TmuxPhase::Checking
        } else if problem == Problem::NotInstalled {
            TmuxPhase::NotInstalled
        } else {
            TmuxPhase::Error
        };
        self.unverify();
        self.problem = Some(problem);
        if !self.ended() {
            self.presence = if pending {
                Presence::Pending
            } else {
                Presence::Unknown
            };
            self.reason = (!pending).then_some(match problem {
                Problem::PlatformUnsupported => Reason::Unsupported,
                Problem::NotInstalled => Reason::NotInstalled,
                Problem::OwnerUnavailable => Reason::ReconnectRequired,
                Problem::TargetChanged => Reason::TargetChanged,
                _ => Reason::Unavailable,
            });
        }
    }
}

impl Connection {
    pub fn new(reg: TmuxRegistration) -> Self {
        let (socket, peer) = match &reg.intent {
            TmuxIntent::Open { target, .. } => (
                Some(target.server.socket_path.clone()),
                Some(target.server.boot_id.clone()),
            ),
            TmuxIntent::Restore { socket_path, .. } => (socket_path.clone(), None),
            TmuxIntent::None => (None, None),
        };
        Self {
            view: TmuxView {
                scope: reg.scope.clone(),
                phase: TmuxPhase::Idle,
                presence: Presence::Pending,
                reason: None,
                problem: None,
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
            },
            reg,
            socket,
            peer,
            active: None,
            terminated: false,
            route_matches: None,
            first_seen_off_route: false,
            epoch: 0,
            generation: 0,
            scroll_target: None,
            tracking: None,
            polling: false,
            next_poll: None,
            origin: None,
            unfinished: 0,
        }
    }

    /// The session it was opened for, until it is seen in one. Its first list
    /// may be older than the attachment, so that only another read can tell.
    pub fn awaited(&self) -> Option<TmuxSelection> {
        let TmuxIntent::Open { target, .. } = &self.reg.intent else {
            return None;
        };
        (self.reg.ready.is_some() && self.view.last_binding.is_none()).then(|| TmuxSelection {
            scope: self.reg.scope.clone(),
            generation: self.view.snapshot.as_ref().map_or(1, |s| s.generation),
            session: target.clone(),
            expected_client: None,
        })
    }

    /// How long to wait before the next read that nobody asked for. Each
    /// unfinished one leaves a record for as long as the connection lasts, so
    /// after a few of them the pause doubles up to about five minutes.
    pub fn pause(&self) -> u64 {
        (5 * SECOND) << self.unfinished.saturating_sub(2).min(6)
    }
    /// Returns whether the pace of the reads has to change.
    pub fn answered(&mut self, reply: &Reply) -> bool {
        let before = self.unfinished;
        self.unfinished = match reply {
            Reply::Unfinished => before.saturating_add(1),
            // Not sent, refused by the server's identity, or ended without any
            // output. None of them leaves a record.
            Reply::None | Reply::OtherServer => before,
            _ => 0,
        };
        before != self.unfinished
    }

    pub fn route(&mut self, matches: bool) {
        self.route_matches = Some(matches);
        let observes_target = self.reg.uses_mosh
            || self.reg.persistent
            || self.reg.intent != TmuxIntent::None
            || self.view.snapshot.is_some()
            || self.view.last_binding.is_some();
        self.view.target_changed |= !matches && observes_target;
        self.view.can_open = matches && !self.view.target_changed;
    }

    pub fn end(&mut self, problem: Problem) {
        self.terminated = true;
        self.epoch += 1;
        self.next_poll = None;
        let v = &mut self.view;
        let remote_ended = matches!(
            v.presence,
            Presence::Ended {
                remote_ended: true,
                ..
            }
        );
        v.unverify();
        v.refreshing = false;
        if matches!(v.phase, TmuxPhase::Idle | TmuxPhase::Checking) {
            v.phase = TmuxPhase::Error;
        }
        v.presence = Presence::Ended {
            last_binding: v.last_binding.clone(),
            remote_ended,
        };
        v.reason = None;
        if !remote_ended {
            v.problem = Some(problem);
        }
    }

    pub fn read(&mut self, now: u64) -> Option<TmuxReadPlan> {
        let v = &mut self.view;
        let Some(ready) = self.reg.ready.clone() else {
            v.uncertain(Problem::ProbeUnavailable, true);
            return None;
        };
        if ready.capability == Some(TmuxCapability::Unsupported) {
            v.uncertain(Problem::PlatformUnsupported, false);
            return None;
        }
        if ready.require_owner
            && (ready.capability == Some(TmuxCapability::Failure) || ready.nonce.is_none())
        {
            v.uncertain(Problem::OwnerUnavailable, false);
            return None;
        }
        if ready.nonce.as_deref().is_some_and(|n| !tmux_valid_nonce(n)) {
            v.uncertain(Problem::IdentityUnknown, false);
            return None;
        }
        if v.snapshot.is_none() {
            v.phase = TmuxPhase::Checking;
        }
        v.refreshing = true;
        let previous = v
            .last_binding
            .as_ref()
            .map(|b| &b.session.server)
            .or(match &self.reg.intent {
                TmuxIntent::Open { target, .. } => Some(&target.server),
                _ => None,
            })
            .filter(|s| tmux_strong_server(s))
            .cloned();
        self.generation += 1;
        Some(TmuxReadPlan {
            request_id: format!("r_{}_{now:x}", self.generation),
            ready,
            socket: self.socket.clone(),
            previous,
            generation: self.generation,
            epoch: self.epoch,
        })
    }
    pub fn live(&self, plan: &TmuxReadPlan) -> bool {
        !self.terminated
            && self.epoch == plan.epoch
            && self.generation == plan.generation
            && self.reg.ready.as_ref() == Some(&plan.ready)
    }

    /// Only called with a complete, verified frame and a current read ticket.
    pub fn observed(&mut self, observation: TmuxWireObservation, binding: Option<TmuxBinding>) {
        self.socket = observation
            .server
            .as_ref()
            .map(|s| s.socket_path.clone())
            .or_else(|| observation.default_socket_path.clone());
        self.peer = observation.peer_boot_id.clone();
        // The route event can precede the first frame on ordinary SSH.
        if self.view.snapshot.is_none()
            && let Some(matches) = self.route_matches
        {
            self.first_seen_off_route = !matches;
            self.view.target_changed |= !matches;
            self.view.can_open = matches && !self.view.target_changed;
        }
        let v = &mut self.view;
        v.last_binding = binding.clone().or_else(|| v.last_binding.take());
        if let Some(last) = &mut v.last_binding
            && let Some(row) = matching_row(&observation, &last.session)
        {
            last.session.name = row.name.clone();
        }
        let missing = binding.is_none()
            && (v.restore_missing
                || tmux_target_missing(&self.reg.intent, v.last_binding.as_ref(), &observation));
        v.reason = None;
        v.pane = None;
        v.presence = if let Some(binding) = binding {
            if !v.target_changed {
                v.pane = observation
                    .clients
                    .iter()
                    .find(|c| {
                        c.identity == binding.client
                            && c.session_id == binding.session.id
                            && c.session_created == Some(binding.session.created)
                    })
                    .and_then(|c| c.pane.clone())
                    .map(|pane| TmuxPaneSample {
                        binding: binding.clone(),
                        generation: self.generation,
                        pane,
                    });
            }
            Presence::Attached { binding }
        } else if missing {
            Presence::Ended {
                last_binding: v.last_binding.clone(),
                remote_ended: true,
            }
        } else if let Some(owner) = &observation.owner {
            if observation
                .clients
                .iter()
                .all(|c| c.identity.tty != owner.tty)
                && (self.reg.intent == TmuxIntent::None || v.last_binding.is_some())
            {
                Presence::Shell
            } else {
                Presence::Pending
            }
        } else {
            v.reason = Some(Reason::Unavailable);
            Presence::Unknown
        };
        v.phase = TmuxPhase::Ready;
        v.snapshot = Some(TmuxSnapshot {
            scope: self.reg.scope.clone(),
            generation: self.generation,
            observation,
            verified: true,
        });
        v.restore_missing = missing;
        v.problem = if self.first_seen_off_route {
            Some(Problem::TargetChanged)
        } else {
            missing.then_some(Problem::RemoteEnded)
        };
    }

    pub fn known(&self, t: &TmuxSessionRef) -> bool {
        self.view
            .snapshot
            .as_ref()
            .is_some_and(|s| matching_row(&s.observation, t).is_some())
            || self
                .view
                .last_binding
                .as_ref()
                .is_some_and(|b| tmux_same_object(&b.session, t))
    }

    pub fn renamed(&mut self, t: &TmuxSessionRef, name: &str, broadcast: bool) {
        if broadcast {
            self.epoch += 1;
        }
        self.generation += 1;
        let v = &mut self.view;
        let change = |b: &mut TmuxBinding| {
            if tmux_same_object(&b.session, t) {
                b.session.name = name.into();
            }
        };
        if let Some(b) = &mut v.last_binding {
            change(b);
        }
        match &mut v.presence {
            Presence::Attached { binding } => change(binding),
            Presence::Ended {
                last_binding: Some(b),
                ..
            } => change(b),
            _ => {}
        }
        if let Some(s) = &mut v.snapshot
            && s.observation.server.as_ref() == Some(&t.server)
        {
            if let Some(row) = s
                .observation
                .sessions
                .iter_mut()
                .find(|r| r.id == t.id && r.created == t.created)
            {
                row.name = name.into();
            }
            s.generation = self.generation;
            for c in &mut s.observation.clients {
                c.pane = None;
            }
            v.pane = None;
        }
        if !broadcast && !v.restore_missing {
            v.problem = None;
        }
    }

    pub fn removed(&mut self, t: &TmuxSessionRef, kill: bool, current: bool) {
        if current {
            self.terminated = true;
            self.epoch += 1;
            self.next_poll = None;
        }
        self.generation += 1;
        let v = &mut self.view;
        if let Some(s) = &mut v.snapshot {
            s.verified &= !self.terminated && s.observation.server.as_ref() == Some(&t.server);
            if s.observation.server.as_ref() == Some(&t.server) {
                s.generation = self.generation;
                s.observation.sessions.retain_mut(|row| {
                    if row.id != t.id || row.created != t.created {
                        return true;
                    }
                    row.clients = 0;
                    !kill
                });
                s.observation.clients.retain(|c| c.session_id != t.id);
                for c in &mut s.observation.clients {
                    c.pane = None;
                }
            }
        }
        v.pane = None;
        if current {
            v.presence = Presence::Ended {
                last_binding: v.last_binding.clone(),
                remote_ended: kill,
            };
            v.reason = None;
            v.restore_missing = kill;
            v.problem = Some(if kill {
                Problem::RemoteEnded
            } else {
                Problem::ConnectionEnded
            });
        } else if !v.restore_missing {
            v.problem = None;
        }
    }
}

fn matching_row<'a>(o: &'a TmuxWireObservation, t: &TmuxSessionRef) -> Option<&'a TmuxWireSession> {
    if o.server.as_ref() != Some(&t.server) {
        return None;
    }
    o.sessions
        .iter()
        .find(|r| r.id == t.id && r.created == t.created)
}
