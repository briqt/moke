// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Replay both recorded calls and cross-connection contracts against the real hub.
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
                            plan.command()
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
                "fixtures/tmux-traces/",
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

// Exercise alternate interleavings at existing barriers without new wire fixtures.
fn prefix(raw: &str, lines: usize) -> Replay {
    let mut r = Replay::default();
    r.send(I::Tick { now_ns: 10 });
    for line in raw.lines().take(lines) {
        r.line(&serde_json::from_str(line).unwrap());
    }
    r
}
const CREATE: &str = include_str!("fixtures/tmux-traces/06-create.jsonl");
const CHOICE: &str = include_str!("fixtures/tmux-traces/07-choice.jsonl");
const SCROLL: &str = include_str!("fixtures/tmux-traces/08-scroll.jsonl");
const END: &str = include_str!("fixtures/tmux-traces/04-eof.jsonl");

fn frame(raw: &str, n: usize) -> String {
    let row: V = serde_json::from_str(raw.lines().nth(n - 1).unwrap()).unwrap();
    text(&event(&row)["frame"]).into()
}
fn complete(hub: &mut TmuxHub, step: TmuxStep, frame: Option<String>) -> TmuxBatch {
    let mut prepared = hub.decoder(step).unwrap().prepare(frame.as_deref());
    hub.apply(&mut prepared)
}

fn read_step(b: TmuxBatch) -> TmuxStep {
    b.effects
        .into_iter()
        .find_map(|e| {
            if let E::Observe { step, .. } = e {
                Some(step)
            } else {
                None
            }
        })
        .unwrap()
}
fn pending_write(r: &mut Replay) -> TmuxStep {
    let E::Operate { step, .. } = r.pop() else {
        panic!("missing operation")
    };
    step
}
#[test]
fn logical_end_allows_a_new_binding_but_not_after_eof() {
    let r = prefix(CREATE, 9);
    let key = r.scopes["a"].clone();
    let mut h = r.hub;
    assert!(h.snapshot(&key).unwrap().1.restore_missing);
    let step = read_step(h.dispatch(I::Request {
        scope: key.clone(),
        action: A::Refresh,
    }));
    assert!(h.claim(step.clone(), None).accepted);
    complete(&mut h, step, Some(frame(SCROLL, 24)));
    let (_, v) = h.snapshot(&key).unwrap();
    assert!(!v.restore_missing && v.current().is_some());
    h.dispatch(I::Eof { scope: key.clone() });
    let b = h.dispatch(I::Request {
        scope: key,
        action: A::Refresh,
    });
    assert!(b.effects.iter().all(|e| matches!(e, E::Done { .. })));
}

#[test]
fn harmless_refresh_keeps_confirmation_but_replaced_client_blocks_it() {
    for switched in [false, true] {
        let mut r = prefix(END, 13);
        let (_, decoder) = r.io.remove(&("a".into(), false)).unwrap();
        let mut raw = frame(END, 14).replace("first", "renamed");
        if switched {
            raw = raw.replace("CLIENT_PANE|80|", "CLIENT_PANE|81|");
        }
        let mut reply = decoder.prepare(Some(&raw));
        let b = r.hub.apply(&mut reply);
        assert_eq!(
            b.effects.iter().any(|e| matches!(e, E::Operate { .. })),
            !switched
        );
        assert!(!r.hub.apply(&mut reply).accepted);
    }
}

#[test]
fn cancel_waiter_read_or_write_separately() {
    for (line, problem) in [
        (5, TmuxProblem::ProbeUnavailable),
        (17, TmuxProblem::ResultUnknown),
    ] {
        let mut r = prefix(END, line);
        let (step, decoder) = r.io.remove(&("a".into(), false)).unwrap();
        let cancel = |waiter_only| I::Cancelled {
            scope: step.scope.clone(),
            op_id: step.op_id,
            waiter_only,
        };
        assert!(r.hub.dispatch(cancel(true)).effects.is_empty());
        assert!(!r.hub.claim(step.clone(), None).accepted);
        assert!(r.hub.dispatch(cancel(false)).accepted);
        let (_, view) = r.hub.snapshot(&step.scope).unwrap();
        assert_eq!(view.problem, Some(problem));
        assert!(!view.busy && !view.refreshing);
        assert!(!r.hub.dispatch(cancel(false)).accepted);
        assert!(r.hub.decoder(step).is_none());
        assert!(!r.hub.apply(&mut decoder.prepare(None)).accepted);
    }
}

#[test]
fn withdrawn_source_or_timeout_releases_the_temporary_owner_once() {
    for line in [13, 28] {
        let mut r = prefix(CREATE, line);
        let write = (line == 28).then(|| pending_write(&mut r));
        let stop = if line == 13 {
            I::Tick {
                now_ns: 180_000_000_010,
            }
        } else {
            I::Close {
                scope: r.scopes["a"].clone(),
            }
        };
        let b = r.hub.dispatch(stop.clone());
        assert_eq!(
            b.effects
                .iter()
                .filter(|e| matches!(e, E::DisposeTemp { .. }))
                .count(),
            1
        );
        assert!(r.hub.snapshot(&r.scopes["b"]).is_none());
        assert!(r.hub.dispatch(stop).effects.is_empty());
        if let Some(step) = write {
            let route = TmuxRoute {
                stamp: step.scope.target_stamp.clone(),
                epoch: step.scope.network_epoch,
            };
            assert!(!r.hub.claim(step, Some(route)).accepted);
        }
    }
}

#[test]
fn stale_candidate_cannot_commit_or_return_as_a_reuse() {
    let mut r = prefix(CHOICE, 32);
    let step = r.remember.take().unwrap().step;
    r.hub.dispatch(I::Eof {
        scope: step.scope.clone(),
    });
    assert!(!r.hub.commit_remember(TmuxRememberCheck {
        step: step.clone(),
        host_id: "shared".into(),
        route_stamp: step.scope.target_stamp.clone(),
        network_epoch: step.scope.network_epoch,
        persistent: true,
        saved_stamp: String::new(),
        saved_name: String::new()
    }));
    let b = r.hub.dispatch(I::Remembered {
        step,
        failure: None,
    });
    assert!(matches!(
        b.effects.last(),
        Some(E::Done {
            outcome: O::Session {
                connection_id: None
            },
            ..
        })
    ));
}

#[test]
fn scroll_claim_rechecks_client_after_an_intervening_read() {
    let mut r = prefix(SCROLL, 18);
    let write = pending_write(&mut r);
    let read = read_step(r.hub.dispatch(I::Request {
        scope: write.scope.clone(),
        action: A::Refresh,
    }));
    assert!(r.hub.claim(read.clone(), None).accepted);
    complete(
        &mut r.hub,
        read,
        Some(frame(SCROLL, 24).replace("CLIENT_PANE|80|", "CLIENT_PANE|81|")),
    );
    assert_eq!(
        r.hub
            .snapshot(&write.scope)
            .unwrap()
            .1
            .current()
            .unwrap()
            .client
            .pid,
        81
    );
    assert!(!r.hub.claim(write, None).accepted);
}

#[test]
fn polling_never_completes_an_unrequested_operation() {
    let mut r = prefix(SCROLL, 2);
    let scope = r.scopes["a"].clone();
    let visible = r.hub.dispatch(I::Visibility {
        scope: scope.clone(),
        visible: true,
        panel: false,
        close_unknown: false,
    });
    let step = read_step(visible);
    assert!(r.hub.claim(step.clone(), None).accepted);
    let tick = r.hub.dispatch(I::Tick {
        now_ns: 5_000_000_010,
    });
    assert!(matches!(tick.effects.as_slice(), [E::Schedule { .. }]));
    let (_, pending) = r.hub.snapshot(&scope).unwrap();
    assert!(pending.refreshing);
    let done = complete(&mut r.hub, step, Some(frame(SCROLL, 6)));
    let (last_seq, view) = r.hub.snapshot(&scope).unwrap();
    assert_eq!(last_seq, done.batch_seq);
    assert!(!view.refreshing && view.current().is_some());
    for batch in [tick, done] {
        assert!(batch.op_id.is_none());
        assert!(!batch.effects.iter().any(|e| matches!(e, E::Done { .. })));
    }
}

#[test]
fn interrupted_refresh_returns_the_registered_view() {
    for close in [false, true] {
        let mut r = prefix(SCROLL, 4);
        let scope = r.scopes["a"].clone();
        let batch = r.hub.dispatch(if close {
            I::Close {
                scope: scope.clone(),
            }
        } else {
            I::Eof {
                scope: scope.clone(),
            }
        });
        let Some(E::Done { outcome, .. }) = batch.effects.last() else {
            panic!()
        };
        match (r.hub.snapshot(&scope), outcome) {
            (Some((seq, view)), O::Refreshed { state }) => {
                assert_eq!(seq, batch.batch_seq);
                assert_eq!(&view, state);
            }
            (None, O::Rejected) if close => {}
            _ => panic!("unexpected refresh result"),
        }
    }
}

#[test]
fn partial_order_keeps_live_sessions_once_in_their_remaining_order() {
    let raw = include_str!("fixtures/tmux-traces/03-rename.jsonl");
    for (ids, expected) in [
        (vec!["missing", "b", "b"], ["b", "a"]),
        (vec!["a", "missing"], ["a", "b"]),
        (vec![], ["a", "b"]),
    ] {
        let mut r = prefix(raw, 15);
        r.send(I::SessionOrder {
            ids: ids.into_iter().map(String::from).collect(),
        });
        let (_, decoder) = r.io.remove(&("a".into(), false)).unwrap();
        let reply = r.hub.apply(&mut decoder.prepare(Some(&frame(raw, 16))));
        let order: Vec<_> = reply
            .effects
            .iter()
            .filter_map(|e| match e {
                E::Broadcast { scope, .. } => Some(scope.connection_id.as_str()),
                _ => None,
            })
            .collect();
        assert_eq!(order, expected);
    }
}

#[test]
fn invalidation_revokes_only_the_current_host_ticket() {
    for (lines, revoked) in [(8, true), (10, false)] {
        let mut r = prefix(CHOICE, lines);
        let old = r.hub.assigned(&r.scopes["a"]).unwrap();
        assert_eq!(r.hub.is_current("shared", old), revoked);
        r.send(I::NetworkInvalidated {
            network_id: "old".into(),
        });
        assert!(!r.hub.is_current("shared", old));
        assert!(!r.hub.claim_ticket(&r.scopes["a"], old));
        assert!(r.hub.is_current("shared", old + 1));
    }
}

#[test]
fn validated_open_survives_eof_only_on_the_original_route() {
    for matching in [true, false] {
        let mut r = prefix(CHOICE, 13);
        let (_, decoder) = r.io.remove(&("a".into(), false)).unwrap();
        let reply = r.hub.apply(&mut decoder.prepare(Some(&frame(CHOICE, 39))));
        let Some(E::OpenSession { step, .. }) = reply.effects.last() else {
            panic!()
        };
        let scope = step.scope.clone();
        let route = TmuxRoute {
            stamp: scope.target_stamp.clone(),
            epoch: scope.network_epoch + i64::from(!matching),
        };
        r.hub.dispatch(I::Eof { scope });
        assert_eq!(r.hub.claim(step.clone(), Some(route)).accepted, matching);
    }
}

#[test]
fn cancelled_creation_preserves_the_source_problem() {
    for line in [13, 17, 29] {
        let mut r = prefix(CREATE, line);
        let scope = r.scopes["a"].clone();
        let (_, before) = r.hub.snapshot(&scope).unwrap();
        let op_id = *r.requests.keys().next().unwrap();
        let cancel = I::Cancelled {
            scope: scope.clone(),
            op_id,
            waiter_only: false,
        };
        let batch = r.hub.dispatch(cancel.clone());
        assert!(batch.accepted);
        assert_eq!(
            batch
                .effects
                .iter()
                .filter(|e| matches!(e, E::DisposeTemp { .. }))
                .count(),
            1
        );
        assert!(
            !batch
                .effects
                .iter()
                .any(|e| matches!(e, E::Published { state, .. } if state.scope == scope))
        );
        assert_eq!(r.hub.snapshot(&scope).unwrap().1, before);
        assert!(r.hub.snapshot(&r.scopes["b"]).is_none());
        assert!(!r.hub.dispatch(cancel).accepted);
    }
}

#[test]
fn stale_prepared_frame_cannot_settle_a_later_step() {
    for cancelled in [false, true] {
        let mut r = prefix(END, 13);
        let (step, decoder) = r.io.remove(&("a".into(), false)).unwrap();
        let scope = step.scope.clone();
        let mut old = decoder.prepare(Some(&frame(END, 14)));
        let next = if cancelled {
            r.hub.dispatch(I::Cancelled {
                scope: scope.clone(),
                op_id: step.op_id,
                waiter_only: false,
            });
            read_step(r.hub.dispatch(I::Request {
                scope: scope.clone(),
                action: A::Refresh,
            }))
        } else {
            let batch = r.hub.apply(&mut decoder.prepare(Some(&frame(END, 14))));
            let Some(E::Operate { step: write, .. }) = batch.effects.last() else {
                panic!()
            };
            assert_eq!(write.op_id, step.op_id);
            assert_ne!(write.step_id, step.step_id);
            write.clone()
        };
        assert!(r.hub.claim(next, None).accepted);
        let (_, before) = r.hub.snapshot(&scope).unwrap();
        let rejected = r.hub.apply(&mut old);
        assert!(!rejected.accepted && rejected.effects.is_empty());
        assert_eq!(r.hub.snapshot(&scope).unwrap().1, before);
    }
}

#[test]
fn reuse_requires_a_fresh_route_before_ticket_transfer() {
    for route in [
        None,
        Some(TmuxRoute {
            stamp: "other".into(),
            epoch: 4,
        }),
        Some(TmuxRoute {
            stamp: "route".into(),
            epoch: 5,
        }),
    ] {
        let mut r = prefix(CHOICE, 30);
        let E::Reuse { step, .. } = r.pop() else {
            panic!()
        };
        let candidate = step.scope.clone();
        assert_eq!(r.hub.assigned(&candidate), Some(0));
        let batch = r.hub.claim(step.clone(), route);
        assert!(!batch.accepted);
        assert_eq!(r.hub.assigned(&candidate), Some(0));
        assert!(matches!(
            batch.effects.as_slice(),
            [E::Done {
                outcome: O::Session {
                    connection_id: None
                },
                ..
            }]
        ));
        assert!(
            !r.hub
                .claim(
                    step,
                    Some(TmuxRoute {
                        stamp: "route".into(),
                        epoch: 4
                    })
                )
                .accepted
        );
    }
}

fn ready_session(uses_mosh: bool, persistent: bool) -> (TmuxHub, TmuxScope) {
    let mut hub = TmuxHub::new();
    let scope = TmuxScope {
        target_stamp: "route".into(),
        connection_id: "a".into(),
        network_epoch: 4,
    };
    let connection = TmuxRegistration {
        scope: scope.clone(),
        host_id: "shared".into(),
        network_id: Some("network".into()),
        intent: TmuxIntent::None,
        ready: Some(TmuxReady {
            nonce: None,
            require_owner: uses_mosh,
            capability: None,
        }),
        ticket: 0,
        persistent,
        uses_mosh,
        ssh_fallback: false,
    };
    assert!(hub.dispatch(I::Register { connection }).accepted);
    (hub, scope)
}

#[test]
fn plain_ssh_distinguishes_profile_edits_from_network_invalidation() {
    for (uses_mosh, persistent) in [(false, false), (false, true), (true, false)] {
        let (mut hub, scope) = ready_session(uses_mosh, persistent);
        for stamp in ["other", "route"] {
            hub.dispatch(I::RouteChanged {
                scope: scope.clone(),
                stamp: Some(stamp.into()),
                epoch: 4,
            });
            let (_, view) = hub.snapshot(&scope).unwrap();
            assert_eq!(view.target_changed, uses_mosh || persistent);
            assert_eq!(view.can_open, stamp == "route" && !view.target_changed);
        }
        hub.dispatch(I::NetworkInvalidated {
            network_id: "network".into(),
        });
        let (_, view) = hub.snapshot(&scope).unwrap();
        assert!(view.target_changed && !view.can_open);
    }
}

#[test]
fn first_observation_rechecks_an_earlier_route_edit() {
    for restore_before_reply in [false, true] {
        let (mut hub, scope) = ready_session(false, false);
        hub.dispatch(I::Tick { now_ns: 10 });
        let change = |stamp: &str| I::RouteChanged {
            scope: scope.clone(),
            stamp: Some(stamp.into()),
            epoch: 4,
        };
        hub.dispatch(change("other"));
        assert!(!hub.snapshot(&scope).unwrap().1.target_changed);
        let step = read_step(hub.dispatch(I::Request {
            scope: scope.clone(),
            action: A::Refresh,
        }));
        assert!(hub.claim(step.clone(), None).accepted);
        if restore_before_reply {
            hub.dispatch(change("route"));
        }
        let raw = frame(SCROLL, 6)
            .lines()
            .filter(|line| !line.contains("|OWNER|"))
            .collect::<Vec<_>>()
            .join("\n")
            + "\n";
        complete(&mut hub, step, Some(raw));
        let (_, view) = hub.snapshot(&scope).unwrap();
        assert_eq!(view.can_open, restore_before_reply);
        assert_eq!(view.can_manage, restore_before_reply);
        assert_eq!(view.target_changed, !restore_before_reply);
        let snapshot = view.verified().unwrap();
        if restore_before_reply {
            continue;
        }
        assert_eq!(view.problem, Some(TmuxProblem::TargetChanged));
        let row = &snapshot.observation.sessions[0];
        let selection = TmuxSelection {
            scope: scope.clone(),
            generation: snapshot.generation,
            session: TmuxSessionRef {
                server: snapshot.observation.server.clone().unwrap(),
                id: row.id.clone(),
                created: row.created,
                name: row.name.clone(),
            },
            expected_client: None,
        };
        for action in [
            A::Rename {
                selection: selection.clone(),
                name: "other".into(),
            },
            A::Kill {
                selection: selection.clone(),
            },
            A::Detach { selection },
        ] {
            let batch = hub.dispatch(I::Request {
                scope: scope.clone(),
                action,
            });
            assert!(
                !batch
                    .effects
                    .iter()
                    .any(|e| matches!(e, E::Observe { .. } | E::Operate { .. }))
            );
            assert!(matches!(
                batch.effects.last(),
                Some(E::Done {
                    outcome: O::Success { value: false },
                    ..
                })
            ));
        }
    }
}

#[test]
fn selecting_the_creator_from_a_new_attachment_revalidates_its_client() {
    for (replaced, verified_first) in [(false, false), (true, false), (false, true)] {
        let r = prefix(SCROLL, 9);
        let mut hub = r.hub;
        let creator = r.scopes["a"].clone();
        let route = || {
            Some(TmuxRoute {
                stamp: "route".into(),
                epoch: 4,
            })
        };
        let target = hub
            .snapshot(&creator)
            .unwrap()
            .1
            .current()
            .unwrap()
            .session
            .clone();
        let mut batch = hub.dispatch(I::Request {
            scope: creator.clone(),
            action: A::Create { name: "new".into() },
        });
        for n in [2, 3] {
            let step = read_step(batch);
            assert!(hub.claim(step.clone(), None).accepted);
            batch = complete(
                &mut hub,
                step,
                Some(frame(SCROLL, 6).replace("r_1_a", &format!("r_{n}_a"))),
            );
        }
        let Some(E::Operate { step, .. }) = batch.effects.last().cloned() else {
            panic!()
        };
        assert!(hub.claim(step.clone(), route()).accepted);
        let batch = complete(&mut hub, step, Some(frame(CREATE, 30)));
        let Some(E::OpenSession {
            step,
            ticket,
            target: new,
            ..
        }) = batch.effects.last().cloned()
        else {
            panic!()
        };
        assert!(hub.claim(step.clone(), route()).accepted);
        let source = TmuxScope {
            connection_id: "b".into(),
            ..creator.clone()
        };
        let nonce = "b".repeat(32);
        let both = frame(SCROLL, 6)
            .replace("|KIND|READY", "|SESSION|$2|1100|1|1|new\n__MOKE_TMUX_V1__|CLIENT_PANE|81|901|$2|1100|/dev/pts/3|%2|title|/work|0|sh|1\n__MOKE_TMUX_V1__|KIND|READY");
        let source_frame = both
            .replace(&"a".repeat(32), &nonce)
            .replace("|70|1000|150|/dev/pts/2", "|71|1000|151|/dev/pts/3");
        let reg = TmuxRegistration {
            scope: source.clone(),
            host_id: "shared".into(),
            network_id: Some("route".into()),
            intent: TmuxIntent::Open {
                target: new,
                take_over: false,
            },
            ready: Some(TmuxReady {
                nonce: Some(nonce),
                require_owner: true,
                capability: None,
            }),
            ticket,
            persistent: true,
            uses_mosh: false,
            ssh_fallback: false,
        };
        assert!(hub.register_seeded(reg, &source_frame, "r_1_a").accepted);
        assert!(
            hub.dispatch(I::Opened {
                step,
                connection_id: Some("b".into())
            })
            .accepted
        );
        assert!(hub.snapshot(&creator).unwrap().1.verified().is_none());
        assert_eq!(
            hub.snapshot(&source)
                .unwrap()
                .1
                .current()
                .unwrap()
                .session
                .id,
            "$2"
        );
        if verified_first {
            let reg = TmuxRegistration {
                scope: TmuxScope {
                    connection_id: "verified".into(),
                    ..creator.clone()
                },
                host_id: "shared".into(),
                network_id: Some("route".into()),
                intent: TmuxIntent::None,
                ready: Some(TmuxReady {
                    nonce: Some("a".repeat(32)),
                    require_owner: true,
                    capability: None,
                }),
                ticket: 0,
                persistent: true,
                uses_mosh: false,
                ssh_fallback: false,
            };
            assert!(hub.register_seeded(reg, &both, "r_1_a").accepted);
        }
        let select = hub.dispatch(I::Request {
            scope: source.clone(),
            action: A::Select {
                selection: TmuxSelection {
                    scope: source,
                    generation: 1,
                    session: target,
                    expected_client: None,
                },
                take_over: false,
            },
        });
        let select_ticket = select.ticket;
        let step = read_step(select);
        assert!(hub.claim(step.clone(), None).accepted);
        let batch = complete(&mut hub, step, Some(source_frame.replace("r_1_a", "r_2_a")));
        assert!(
            !batch
                .effects
                .iter()
                .any(|e| matches!(e, E::OpenSession { .. })),
            "opened a duplicate without validating the existing client"
        );
        let step = read_step(batch);
        if verified_first {
            assert_eq!(step.scope.connection_id, "verified");
            continue;
        }
        assert_eq!(step.scope, creator);
        assert!(hub.claim(step.clone(), None).accepted);
        let mut proof = both.replace("r_1_a", "r_4_a");
        if replaced {
            proof = proof.replace("|80|900|", "|82|902|");
        }
        let batch = complete(&mut hub, step, Some(proof));
        if replaced {
            assert!(matches!(batch.effects.last(), Some(E::OpenSession { .. })));
        } else {
            let Some(E::Reuse { step, .. }) = batch.effects.last().cloned() else {
                panic!()
            };
            let claim = hub.claim(step, route());
            assert!(claim.accepted);
            assert_eq!(hub.assigned(&creator), select_ticket);
            let Some(E::RememberPrepare { evidence }) = claim.effects.last() else {
                panic!()
            };
            let batch = hub.dispatch(I::Remembered {
                step: evidence.step.clone(),
                failure: None,
            });
            assert!(
                matches!(batch.effects.last(),Some(E::Done{outcome:O::Session{connection_id:Some(id)},..}) if id=="a")
            );
        }
    }
}

#[test]
fn creation_waits_for_connection_then_retries_only_observations() {
    const SECOND: u64 = 1_000_000_000;
    for timeout in [false, true] {
        let mut hub = TmuxHub::new();
        let scope = TmuxScope {
            target_stamp: "route".into(),
            connection_id: "a".into(),
            network_epoch: 4,
        };
        let connection = TmuxRegistration {
            scope: scope.clone(),
            host_id: "shared".into(),
            network_id: None,
            intent: TmuxIntent::None,
            ready: None,
            ticket: 0,
            persistent: false,
            uses_mosh: false,
            ssh_fallback: false,
        };
        hub.dispatch(I::Register { connection });
        let start = hub.dispatch(I::Request {
            scope: scope.clone(),
            action: A::Create { name: "new".into() },
        });
        assert!(matches!(start.effects.as_slice(),[E::Schedule{at_ns}] if *at_ns == 180*SECOND));
        let mut now = 179 * SECOND;
        assert!(hub.dispatch(I::Tick { now_ns: now }).effects.is_empty());
        if timeout {
            let expired = hub.dispatch(I::Tick {
                now_ns: 180 * SECOND,
            });
            assert!(matches!(
                expired.effects.last(),
                Some(E::Done {
                    outcome: O::Session {
                        connection_id: None
                    },
                    ..
                })
            ));
            assert_eq!(
                hub.snapshot(&scope).unwrap().1.problem,
                Some(TmuxProblem::ProbeUnavailable)
            );
            continue;
        }
        let ready = TmuxReady {
            nonce: None,
            require_owner: false,
            capability: None,
        };
        let mut batch = hub.dispatch(I::Ready { scope, ready });
        for delay in [1, 2, 4, 8, 0] {
            let step = read_step(batch);
            assert!(hub.claim(step.clone(), None).accepted);
            let reply = complete(&mut hub, step, None);
            if delay == 0 {
                assert!(matches!(
                    reply.effects.last(),
                    Some(E::Done {
                        outcome: O::Session {
                            connection_id: None
                        },
                        ..
                    })
                ));
                break;
            }
            now += delay * SECOND;
            assert!(matches!(reply.effects.last(),Some(E::Schedule{at_ns}) if *at_ns==now));
            assert!(hub.dispatch(I::Tick { now_ns: now - 1 }).effects.is_empty());
            batch = hub.dispatch(I::Tick { now_ns: now });
        }
    }
}

#[test]
fn startup_capability_failure_only_blocks_reads_that_require_an_owner() {
    use TmuxCapability::{Failure, Unsupported};
    use TmuxProblem::{OwnerUnavailable, PlatformUnsupported};
    for (required, capability, blocked) in [
        (true, Some(Unsupported), Some(PlatformUnsupported)),
        (true, Some(Failure), Some(OwnerUnavailable)),
        (true, None, Some(OwnerUnavailable)),
        (false, Some(Failure), None),
    ] {
        let (mut hub, scope) = ready_session(required, false);
        hub.dispatch(I::Tick { now_ns: 10 });
        hub.dispatch(I::Ready {
            scope: scope.clone(),
            ready: TmuxReady {
                nonce: None,
                require_owner: required,
                capability,
            },
        });
        let read = hub.dispatch(I::Request {
            scope: scope.clone(),
            action: A::Refresh,
        });
        if let Some(problem) = blocked {
            assert!(!read.effects.iter().any(|e| matches!(e, E::Observe { .. })));
            assert_eq!(hub.snapshot(&scope).unwrap().1.problem, Some(problem));
        } else {
            let step = read_step(read);
            assert!(hub.claim(step.clone(), None).accepted);
            let raw = frame(SCROLL, 6)
                .lines()
                .filter(|line| !line.contains("|OWNER|"))
                .collect::<Vec<_>>()
                .join("\n")
                + "\n";
            complete(&mut hub, step, Some(raw));
            let view = hub.snapshot(&scope).unwrap().1;
            assert!(view.can_manage && view.current().is_none());
        }
    }
}

#[test]
fn only_a_live_reuse_reports_a_failed_preference_write() {
    for ended in [true, false] {
        let mut r = prefix(CHOICE, 32);
        let step = r.remember.take().unwrap().step;
        let scope = step.scope.clone();
        if ended {
            r.hub.dispatch(I::Eof {
                scope: scope.clone(),
            });
        }
        let b = r.hub.dispatch(I::Remembered {
            step,
            failure: Some(TmuxRememberFailure::Encryption),
        });
        let Some(E::Done {
            outcome: O::Session { connection_id },
            ..
        }) = b.effects.last()
        else {
            panic!("expected selection result")
        };
        assert_eq!(
            connection_id.as_ref(),
            (!ended).then_some(&scope.connection_id)
        );
        let expected = if ended {
            TmuxProblem::ConnectionEnded
        } else {
            TmuxProblem::RememberEncryption
        };
        assert_eq!(r.hub.snapshot(&scope).unwrap().1.problem, Some(expected));
        assert_eq!(
            b.effects.iter().any(|e| matches!(e, E::Published { .. })),
            !ended
        );
    }
}
