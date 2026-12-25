// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

// Replay both recorded calls and cross-connection contracts against the real hub.
use TmuxAction as A;
use TmuxEffect as E;
use TmuxInput as I;
use TmuxOutcome as O;
use moke_domain::{tmux_machine::*, *};
use serde_json::{Value as V, json};
use std::collections::{HashMap, VecDeque};

fn text(v: &V) -> &str {
    v.as_str().unwrap()
}
fn server(s: &TmuxWireServer) -> String {
    format!(
        "{}|{}|{}|{}|{}|{}|{}",
        s.pid,
        s.started,
        s.started_ticks,
        s.socket_device,
        s.socket_inode,
        s.boot_id,
        s.socket_path
    )
}
fn target(t: &TmuxSessionRef) -> V {
    json!([server(&t.server), t.id, t.created, t.name])
}
fn binding(b: &TmuxBinding) -> V {
    let o = &b.owner;
    json!([
        target(&b.session),
        o.nonce,
        o.pid,
        o.uid,
        o.started_ticks,
        o.tty,
        b.client.pid,
        b.client.created,
        b.client.tty
    ])
}
fn pane(p: &TmuxPaneSample) -> V {
    let a = &p.pane;
    json!([
        p.generation,
        a.id,
        a.title,
        a.path,
        a.command,
        a.in_mode,
        a.window_panes
    ])
}
fn code(v: impl std::fmt::Debug) -> String {
    let mut s = String::new();
    for c in format!("{v:?}").chars() {
        if c.is_uppercase() && !s.is_empty() {
            s.push('_');
        }
        s.push(c.to_ascii_uppercase());
    }
    s
}
fn state(v: &TmuxView) -> V {
    use SessionTmuxPresence::*;
    let presence = match v.presence {
        Pending => "Pending",
        Shell => "Shell",
        Unknown => "Unknown",
        Attached { .. } => "Attached",
        Ended { .. } => "Ended",
    };
    let flags = [
        (v.busy, "busy"),
        (v.refreshing, "refreshing"),
        (v.verified().is_some(), "verified"),
        (v.restore_missing, "missing"),
        (v.target_changed, "changed"),
        (v.can_open, "canOpen"),
        (v.can_manage, "canManage"),
        (v.can_create, "canCreate"),
        (
            matches!(
                v.presence,
                Ended {
                    remote_ended: true,
                    ..
                }
            ),
            "remoteEnded",
        ),
    ]
    .into_iter()
    .filter_map(|(yes, s)| yes.then_some(s))
    .collect::<Vec<_>>();
    let mut value = json!({"phase":code(v.phase),"presence":presence,"flags":flags,"sessions":[]});
    if let Some(reason) = v.reason {
        value["reason"] = json!(code(reason));
    }
    if let Some(problem) = v.problem {
        value["problem"] = json!(code(problem));
    }
    if let Some(s) = &v.snapshot {
        value["generation"] = json!(s.generation);
        if let Some(peer) = &s.observation.server {
            value["server"] = json!(server(peer));
        }
        value["sessions"] = V::Array(
            s.observation
                .sessions
                .iter()
                .map(|r| json!([r.id, r.created, r.name, r.windows, r.clients]))
                .collect(),
        );
    }
    if let Some(b) = v.current() {
        value["current"] = binding(b);
    }
    if let Some(b) = &v.last_binding {
        value["last"] = binding(b);
    }
    if let Some(p) = &v.pane {
        value["pane"] = pane(p);
    }
    value
}

fn selection(scope: TmuxScope, v: &V) -> TmuxSelection {
    let t = &v["target"];
    let parts: Vec<_> = text(&t[0]).splitn(7, '|').collect();
    let server = TmuxWireServer {
        pid: parts[0].parse().unwrap(),
        started: parts[1].parse().unwrap(),
        started_ticks: parts[2].parse().unwrap(),
        socket_device: parts[3].parse().unwrap(),
        socket_inode: parts[4].parse().unwrap(),
        boot_id: parts[5].into(),
        socket_path: parts[6].into(),
    };
    let session = TmuxSessionRef {
        server,
        id: text(&t[1]).into(),
        created: t[2].as_i64().unwrap(),
        name: text(&t[3]).into(),
    };
    let expected_client = v["client"].as_array().map(|c| TmuxWireClientId {
        pid: c[0].as_i64().unwrap(),
        created: c[1].as_i64().unwrap(),
        tty: text(&c[2]).into(),
    });
    TmuxSelection {
        scope,
        generation: v["generation"].as_i64().unwrap(),
        session,
        expected_client,
    }
}

type Returns = HashMap<(String, String), Vec<V>>;
#[derive(Default)]
struct Replay {
    hub: TmuxHub,
    audit: BatchAudit,
    batch: u64,
    seq: u64,
    scopes: HashMap<String, TmuxScope>,
    ready: HashMap<String, TmuxReady>,
    revisions: HashMap<String, (Option<(TmuxBinding, String)>, u64)>,
    effects: VecDeque<E>,
    requests: HashMap<u64, (String, String)>,
    actual: Returns,
    expected: Returns,
    io: HashMap<(String, bool), (TmuxStep, TmuxDecoder)>,
    temp: Option<TmuxStep>,
    creator: Option<String>,
    creating_name: Option<String>,
    remember: Option<TmuxRemember>,
    ticket: Option<u64>,
    counts: HashMap<String, u64>,
    last: HashMap<String, V>,
}
impl Replay {
    fn count(&mut self, key: &str) {
        *self.counts.entry(key.into()).or_default() += 1;
    }
    fn answer(&mut self, id: &str, key: &str, value: V) {
        self.actual
            .entry((id.into(), key.into()))
            .or_default()
            .push(value);
    }
    fn accept(&mut self, batch: TmuxBatch) {
        self.audit.batch(&batch);
        self.batch += 1;
        assert_eq!(batch.batch_seq, self.batch);
        let mut panes = VecDeque::new();
        let mut rank = 0;
        for effect in batch.effects {
            let next = match effect {
                E::PanePublished { .. } => 0,
                E::Done { .. } => 2,
                _ => 1,
            };
            assert!(next >= rank);
            rank = next;
            match effect {
                E::PanePublished { seq, scope, sample } => panes.push_back((seq, scope, sample)),
                E::Published { seq, ref state } => {
                    assert_eq!(
                        panes.pop_front(),
                        Some((seq, state.scope.clone(), state.pane.clone()))
                    );
                    self.effects.push_back(effect);
                }
                E::Validated { step, valid } => {
                    self.answer(&step.scope.connection_id, "validate", json!(valid))
                }
                E::Done { op_id, outcome } => {
                    let key = self
                        .requests
                        .remove(&op_id)
                        .expect("unmatched or repeated completion");
                    let value = match outcome {
                        O::Refreshed { state: v } => state(&v),
                        O::Success { value } => json!(value),
                        O::Pane { sample } => json!(sample.as_ref().map(pane)),
                        O::Tracked { binding: b } => json!(b.as_ref().map(binding)),
                        O::Session { connection_id } => json!(connection_id),
                        O::Rejected => panic!("unexpected rejection {key:?}"),
                    };
                    self.actual.entry(key).or_default().push(value);
                }
                E::Schedule { at_ns } => assert!(at_ns > 10),
                E::OpenSession { ref target, .. } => {
                    if let Some(id) = self.creator.clone() {
                        self.answer(&id, "create", self::target(target));
                    }
                    self.effects.push_back(effect);
                }
                _ => self.effects.push_back(effect),
            }
        }
        assert!(panes.is_empty());
    }
    fn send(&mut self, input: I) {
        let b = self.hub.dispatch(input);
        assert!(b.accepted, "{b:?}");
        self.accept(b);
    }
    fn request(&mut self, id: &str, name: &str, action: A) {
        let b = self.hub.dispatch(I::Request {
            scope: self.scopes[id].clone(),
            action,
        });
        assert!(b.accepted);
        self.requests
            .insert(b.op_id.unwrap(), (id.into(), name.into()));
        self.ticket = b.ticket;
        self.accept(b);
    }
    fn claim(&mut self, step: &TmuxStep, accepted: bool) {
        let b = self.hub.claim(
            step.clone(),
            Some(TmuxRoute {
                stamp: step.scope.target_stamp.clone(),
                epoch: step.scope.network_epoch,
            }),
        );
        assert_eq!(b.accepted, accepted);
        self.accept(b);
    }
    fn pop(&mut self) -> E {
        self.effects.pop_front().expect("missing effect")
    }
    fn pending_read(&self, id: &str) -> Option<(&TmuxStep, &Option<TmuxSelection>, bool)> {
        self.effects.iter().find_map(|e| {
            if let E::Observe {
                step,
                selection,
                require_current,
                ..
            } = e
                && step.scope.connection_id == id
            {
                Some((step, selection, *require_current))
            } else {
                None
            }
        })
    }
    fn publication(&mut self, id: &str, e: &V) {
        let E::Published { seq, state: v } = self.pop() else {
            panic!("expected publication")
        };
        assert_eq!(v.scope, self.scopes[id]);
        self.seq += 1;
        assert_eq!(seq, self.seq);
        let (prev, revision) = self.revisions.entry(id.into()).or_default();
        let key = v
            .pane
            .as_ref()
            .map(|p| (p.binding.clone(), p.pane.id.clone()));
        if *prev != key {
            *prev = key;
            *revision += 1;
        }
        let directory = v.pane.as_ref().is_some_and(|p| {
            let x = &p.pane;
            x.path
                .as_ref()
                .is_some_and(|s| s.starts_with('/') && !s.starts_with("//"))
                && !x.in_mode
                && x.window_panes == 1
                && x.command
                    .as_ref()
                    .is_some_and(|s| s.trim_start_matches('-').rsplit('/').next() == Some("sh"))
        });
        let view = state(&v);
        self.last.insert(id.into(), view.clone());
        assert_eq!(
            json!({"type":"published","seq":seq,"directory":directory,"revision":revision,"state":view}),
            *e
        );
    }
    fn line(&mut self, row: &V) {
        let id = text(&row["id"]);
        let e = event(row);
        let k = text(&e["type"]);
        let key = self.scopes.get(id).cloned();
        let selected = || selection(key.clone().unwrap(), &e["selection"]);
        match k {
            "register" => {
                let scope = TmuxScope {
                    target_stamp: text(&e["stamp"]).into(),
                    connection_id: id.into(),
                    network_epoch: e["epoch"].as_i64().unwrap(),
                };
                self.scopes.insert(id.into(), scope.clone());
                let ready = TmuxReady {
                    nonce: Some(text(&e["nonce"]).into()),
                    require_owner: true,
                    capability: Some(TmuxCapability::Supported),
                };
                self.ready.insert(id.into(), ready.clone());
                let temporary = self.temp.is_some();
                let connection = TmuxRegistration {
                    scope,
                    host_id: "shared".into(),
                    network_id: Some(text(&e["stamp"]).into()),
                    intent: TmuxIntent::None,
                    ready: (!temporary).then_some(ready),
                    ticket: 0,
                    persistent: !temporary,
                    uses_mosh: true,
                    ssh_fallback: false,
                };
                if let Some(step) = self.temp.take() {
                    self.send(I::TempOpened {
                        step,
                        connection: Some(connection),
                    });
                } else if let Some(seed) = e["seed"].as_str() {
                    let b = self.hub.register_seeded(connection, seed, "seed");
                    assert!(b.accepted);
                    self.accept(b);
                } else {
                    self.send(I::Register { connection });
                }
            }
            "published" => self.publication(id, e),
            "refresh" if e["request"] == "ready" => assert!(self.pending_read(id).is_some()),
            "refresh" => self.request(id, text(&e["request"]), A::Refresh),
            "freshPane" => self.request(id, k, A::FreshPane),
            "validate" => {
                let current = e["requireCurrent"].as_bool().unwrap();
                if let Some((_, s, required)) = self.pending_read(id) {
                    assert_eq!(s.as_ref(), Some(&selected()));
                    assert_eq!(required, current);
                } else {
                    self.request(
                        id,
                        k,
                        A::Validate {
                            selection: selected(),
                            require_current: current,
                        },
                    );
                }
            }
            "rename" => self.request(
                id,
                k,
                A::Rename {
                    selection: selected(),
                    name: text(&e["name"]).into(),
                },
            ),
            "kill" => self.request(
                id,
                k,
                A::Kill {
                    selection: selected(),
                },
            ),
            "detach" => self.request(
                id,
                k,
                A::Detach {
                    selection: selected(),
                },
            ),
            "track" => self.request(
                id,
                k,
                A::Track {
                    enabled: e["enabled"].as_bool().unwrap(),
                },
            ),
            "scrollAttempt" | "canReuse" => {
                let (_, Some(s), true) = self.pending_read(id).unwrap() else {
                    panic!("expected current validation")
                };
                assert_eq!(target(&s.session), e["target"]);
                if k == "canReuse" {
                    assert_eq!(e["value"], true);
                }
            }
            "selectRequested" => {
                assert_eq!(e["mode"], "reuseOrOpen");
                assert_eq!(e["host"], "shared");
                self.request(
                    id,
                    "select",
                    A::Select {
                        selection: selected(),
                        take_over: false,
                    },
                );
            }
            "createRequested" => self.request(
                id,
                k,
                A::Create {
                    name: text(&e["name"]).into(),
                },
            ),
            "openTemp" => {
                let E::OpenTemp {
                    step,
                    columns,
                    rows,
                    ..
                } = self.pop()
                else {
                    panic!()
                };
                assert_eq!(json!(step.scope.connection_id), e["source"]);
                assert_eq!(json!([columns, rows]), json!([e["columns"], e["rows"]]));
                self.claim(&step, true);
                self.temp = Some(step);
                self.creator = Some(id.into());
                self.count("tempOpen");
            }
            "ready" => {
                assert_eq!(e["capability"], "Supported");
                self.count("preflight");
                self.send(I::Ready {
                    scope: key.unwrap(),
                    ready: self.ready[id].clone(),
                });
            }
            "create" => {
                assert_eq!(self.creator.as_deref(), Some(id));
                self.creating_name = Some(text(&e["name"]).into());
                assert!(self.pending_read(id).is_some());
                let v = self.last[id].clone();
                self.answer(id, "ready", v);
                assert!(self.hub.snapshot(&self.scopes[id]).unwrap().1.busy);
            }
            "openSession" => {
                let E::OpenSession {
                    step,
                    target: t,
                    take_over,
                    ..
                } = self.pop()
                else {
                    panic!()
                };
                assert_eq!(step.scope, key.unwrap());
                assert!(!take_over);
                assert_eq!(target(&t), e["target"]);
                self.claim(&step, true);
                self.send(I::Opened {
                    step,
                    connection_id: Some(text(&e["destination"]).into()),
                });
            }
            "cancel" => {
                let op_id = self.temp.as_ref().unwrap().op_id;
                self.send(I::Cancelled {
                    scope: key.unwrap(),
                    op_id,
                    waiter_only: false,
                });
            }
            "lateOpen" => {
                let step = self.temp.take().unwrap();
                let mut reg = TmuxRegistration {
                    scope: step.scope.clone(),
                    host_id: "shared".into(),
                    network_id: Some(step.scope.target_stamp.clone()),
                    intent: TmuxIntent::None,
                    ready: None,
                    ticket: 0,
                    persistent: false,
                    uses_mosh: true,
                    ssh_fallback: false,
                };
                reg.scope.connection_id = id.into();
                let b = self.hub.dispatch(I::TempOpened {
                    step,
                    connection: Some(reg),
                });
                assert!(!b.accepted);
                self.accept(b);
            }
            "disposeTemp" => {
                if e["owner"] == "host" {
                    assert!(self.temp.is_none() && self.effects.is_empty());
                } else {
                    let E::DisposeTemp { scope } = self.pop() else {
                        panic!()
                    };
                    assert_eq!(scope, key.unwrap());
                }
                self.count("tempClose");
            }
            "observe" | "operate" | "scrollWrite" => {
                let step = match self.pop() {
                    E::Observe { step, plan, .. } => {
                        assert_eq!(k, "observe");
                        self.count("read");
                        assert!(
                            plan.command(None)
                                .unwrap()
                                .contains(&format!("BEGIN|{}", plan.request_id))
                        );
                        step
                    }
                    E::Operate { step, plan } => {
                        assert!(plan.command().is_some());
                        if let TmuxMutation::Scroll { binding } = plan.mutation {
                            assert_eq!(k, "scrollWrite");
                            assert_eq!(target(&binding.session), e["target"]);
                            self.count("scroll");
                        } else {
                            assert_eq!(k, "operate");
                            self.count("write");
                            let kind = match plan.mutation {
                                TmuxMutation::Create { name, .. } => {
                                    assert_eq!(Some(name), self.creating_name.take());
                                    "create"
                                }
                                TmuxMutation::Rename { .. } => "rename",
                                TmuxMutation::Detach { .. } => "detach",
                                TmuxMutation::Kill { .. } => "kill",
                                _ => unreachable!(),
                            };
                            assert_eq!(e["kind"], kind);
                        }
                        step
                    }
                    other => panic!("expected work, got {other:?}"),
                };
                assert_eq!(step.scope, key.unwrap());
                assert!(self.hub.decoder(step.clone()).is_none());
                self.claim(&step, true);
                let decoder = self.hub.decoder(step.clone()).unwrap();
                assert!(
                    self.io
                        .insert((id.into(), k == "scrollWrite"), (step, decoder))
                        .is_none()
                );
            }
            "observed" | "operated" | "scrollReply" => {
                let (step, decoder) = self.io.remove(&(id.into(), k == "scrollReply")).unwrap();
                let b = self.hub.apply(&mut decoder.prepare(e["frame"].as_str()));
                assert!(self.hub.decoder(step).is_none());
                assert!(b.accepted || self.hub.snapshot(&key.unwrap()).is_none());
                self.accept(b);
            }
            "releaseRead" => assert!(self.io.contains_key(&(id.into(), false))),
            "eof" => self.send(I::Eof {
                scope: key.unwrap(),
            }),
            "close" => self.send(I::Close {
                scope: key.unwrap(),
            }),
            "claim" => {
                let E::Operate { step, .. } = self.pop() else {
                    panic!()
                };
                self.claim(&step, e["accepted"].as_bool().unwrap());
            }
            "finalState" => {
                let mut last = None;
                while let Some(effect) = self.effects.pop_front() {
                    let E::Published { state: v, .. } = effect else {
                        panic!("unexpected branch effect")
                    };
                    assert_eq!(v.scope.connection_id, id);
                    last = Some(state(&v));
                }
                assert_eq!(last.unwrap(), e["state"]);
            }
            "managementDuringScroll" => {
                assert_eq!(
                    json!(self.io.contains_key(&(id.into(), true))),
                    e["scrollPending"]
                );
                assert_eq!(
                    self.actual[&(id.into(), "detach".into())].last().unwrap(),
                    &e["completed"]
                );
            }
            "scrollFailure" => assert_eq!(
                code(self.hub.snapshot(&key.unwrap()).unwrap().1.problem.unwrap()),
                e["problem"]
            ),
            "routeChanged" => self.send(I::RouteChanged {
                scope: key.unwrap(),
                stamp: None,
                epoch: 0,
            }),
            "broadcast" => {
                let E::Broadcast {
                    scope,
                    target: t,
                    name,
                } = self.pop()
                else {
                    panic!()
                };
                assert_eq!(scope, key.unwrap());
                assert_eq!(target(&t), e["target"]);
                assert_eq!(name, e["name"]);
            }
            "issue" => {
                let host = text(&e["host"]);
                let ticket = if let Some(t) = self.ticket.take() {
                    t
                } else {
                    let b = self.hub.dispatch(I::Issue {
                        host_id: host.into(),
                    });
                    let t = b.ticket.unwrap();
                    self.accept(b);
                    t
                };
                assert_eq!(e["ticket"], ticket);
                assert!(self.hub.is_current(host, ticket));
            }
            "claimTicket" => {
                let key = key.unwrap();
                let t = e["ticket"].as_u64().unwrap();
                let ok = if let Some(E::Reuse { .. }) = self.effects.front() {
                    let E::Reuse { step, source } = self.pop() else {
                        unreachable!()
                    };
                    assert_eq!(step.scope, key);
                    assert_eq!(source.connection_id, self.requests[&step.op_id].0);
                    self.claim(&step, true);
                    self.hub.assigned(&key) == Some(t)
                } else {
                    self.hub.claim_ticket(&key, t)
                };
                assert_eq!(e["accepted"], ok);
                assert_eq!(e["assigned"], self.hub.assigned(&key).unwrap());
            }
            "isCurrent" => assert_eq!(
                self.hub.is_current("shared", e["ticket"].as_u64().unwrap()),
                e["value"]
            ),
            "invalidateTicket" => {
                let t = self.hub.assigned(&key.unwrap()).unwrap();
                assert_eq!(e["ticket"], t);
                assert_eq!(e["revoked"], self.hub.is_current("shared", t));
            }
            "networkInvalidated" => self.send(I::NetworkInvalidated {
                before_epoch: e["beforeEpoch"].as_i64(),
                network_id: key.unwrap().target_stamp,
            }),
            "rememberPrepare" => {
                let E::RememberPrepare { evidence } = self.pop() else {
                    panic!()
                };
                assert_eq!(evidence.step.scope, key.unwrap());
                assert_eq!(target(&evidence.target), e["target"]);
                assert_eq!(evidence.ticket, e["ticket"]);
                self.remember = Some(evidence);
            }
            "rememberCommit" => {
                let r = self.remember.take().unwrap();
                let scope = key.unwrap();
                let check = TmuxRememberCheck {
                    step: r.step.clone(),
                    host_id: r.host_id,
                    route_stamp: scope.target_stamp,
                    network_epoch: scope.network_epoch,
                    persistent: true,
                    saved_name: String::new(),
                    saved_stamp: String::new(),
                };
                let ok = self.hub.commit_remember(check.clone());
                assert_eq!(e["accepted"], ok);
                assert!(!self.hub.commit_remember(check));
                if ok {
                    self.count("remember");
                }
                self.send(I::Remembered {
                    step: r.step,
                    failure: None,
                });
            }
            "return" => self
                .expected
                .entry((id.into(), text(&e["request"]).into()))
                .or_default()
                .push(e["value"].clone()),
            "fork" => {}
            _ => panic!("unknown event {k}"),
        }
        assert_eq!(json!(self.counts), row["counts"], "counts after {k}");
    }
}
fn event(row: &V) -> &V {
    row.get("recorded").or_else(|| row.get("expected")).unwrap()
}

fn replay(raw: &str) {
    let rows: Vec<V> = raw
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    let fork = rows
        .iter()
        .position(|r| event(r)["type"] == "fork")
        .unwrap_or(rows.len());
    let run = |prefix: usize, branch: bool| {
        let mut r = Replay::default();
        r.send(I::Tick { now_ns: 10 });
        for (i, row) in rows
            .iter()
            .enumerate()
            .filter(|(i, _)| *i < prefix || branch && *i >= fork)
        {
            eprintln!("{} {} {}", i + 1, row["id"], event(row)["type"]);
            r.line(row);
        }
        r.audit.finish();
        assert!(r.effects.is_empty(), "{:?}", r.effects);
        assert_eq!(r.actual, r.expected);
        if !branch {
            assert!(r.requests.is_empty() && r.io.is_empty());
        }
    };
    run(fork, false);
    if fork < rows.len() {
        run(event(&rows[fork])["after"].as_u64().unwrap() as usize, true);
    }
}

macro_rules! trace {
    ($name:ident,$file:literal) => {
        #[test]
        fn $name() {
            replay(include_str!(concat!(
                "../fixtures/tmux-traces/",
                $file,
                ".jsonl"
            )));
        }
    };
}
trace!(pane_loss, "01-pane");
trace!(refresh, "02-refresh");
trace!(rename, "03-rename");
trace!(eof, "04-eof");
trace!(close, "05-close");
trace!(create, "06-create");
trace!(choice, "07-choice");
trace!(scroll, "08-scroll");
