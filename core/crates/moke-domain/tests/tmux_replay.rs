// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Replay both recorded calls and cross-connection contracts against the real hub.
include!("support/traces.rs");

#[derive(Default)]
struct BatchAudit;
impl BatchAudit {
    fn batch(&mut self, _: &TmuxBatch) {}
    fn finish(&self) {}
}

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
fn a_step_that_met_another_server_says_so_without_an_unknown_result() {
    for line in [5, 17] {
        let mut r = prefix(END, line);
        let (step, decoder) = r.io.remove(&("a".into(), false)).unwrap();
        assert!(r.hub.apply(&mut decoder.other_server()).accepted);
        let (_, view) = r.hub.snapshot(&step.scope).unwrap();
        assert_eq!(view.problem, Some(TmuxProblem::OtherServer));
        assert!(!view.busy && !view.refreshing && !view.target_changed);
        assert!(!r.hub.apply(&mut decoder.other_server()).accepted);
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

/// What the user started from tells why, whichever connection was opened for
/// it: one to create a session with, or the terminal that shows the result.
#[test]
fn a_derived_connection_that_met_another_server_says_so_at_its_origin() {
    let mut r = prefix(CREATE, 13);
    let (a, b) = (r.scopes["a"].clone(), r.scopes["b"].clone());
    let batch = r.hub.dispatch(I::OtherServer { scope: b.clone() });
    assert!(matches!(
        batch.effects.last(),
        Some(E::Done {
            outcome: O::Session {
                connection_id: None
            },
            ..
        })
    ));
    assert!(r.hub.snapshot(&b).is_none());
    let view = r.hub.snapshot(&a).unwrap().1;
    assert_eq!(view.problem, Some(TmuxProblem::OtherServer));

    for early in [false, true] {
        let mut r = prefix(CHOICE, 13);
        let (_, decoder) = r.io.remove(&("a".into(), false)).unwrap();
        let reply = r.hub.apply(&mut decoder.prepare(Some(&frame(CHOICE, 39))));
        let Some(E::OpenSession {
            step,
            target,
            ticket,
            ..
        }) = reply.effects.last().cloned()
        else {
            panic!()
        };
        let origin = step.scope.clone();
        let route = TmuxRoute {
            stamp: origin.target_stamp.clone(),
            epoch: origin.network_epoch,
        };
        assert!(r.hub.claim(step.clone(), Some(route)).accepted);
        let scope = TmuxScope {
            connection_id: "derived".into(),
            ..origin.clone()
        };
        let connection = TmuxRegistration {
            scope: scope.clone(),
            host_id: "shared".into(),
            network_id: None,
            intent: TmuxIntent::Open {
                target,
                take_over: true,
            },
            ready: None,
            ticket,
            persistent: true,
            uses_mosh: false,
            ssh_fallback: false,
        };
        assert!(r.hub.dispatch(I::Register { connection }).accepted);
        let opened = I::Opened {
            step,
            connection_id: Some("derived".into()),
        };
        let ended = I::OtherServer {
            scope: scope.clone(),
        };
        let mut order = [opened, ended];
        if early {
            order.reverse();
        }
        for input in order {
            assert!(r.hub.dispatch(input).accepted);
        }
        for scope in [&scope, &origin] {
            let view = r.hub.snapshot(scope).unwrap().1;
            assert_eq!(view.problem, Some(TmuxProblem::OtherServer));
        }
        let view = r.hub.snapshot(&origin).unwrap().1;
        assert!(!view.ended() && view.current().is_some());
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

/// The first read that this asks for finds what the seed `n` has.
fn look(hub: &mut TmuxHub, b: TmuxBatch, n: usize, change: impl Fn(&str) -> bool) -> TmuxBatch {
    let Some((step, plan)) = b.effects.into_iter().find_map(|e| match e {
        E::Observe { step, plan, .. } => Some((step, plan)),
        _ => None,
    }) else {
        panic!("nothing is read")
    };
    assert!(hub.claim(step.clone(), None).accepted);
    let raw = seed(n, change).replace("|seed", &format!("|{}", plan.request_id));
    complete(hub, step, Some(raw))
}
fn seed(n: usize, keep: impl Fn(&str) -> bool) -> String {
    let row: V = serde_json::from_str(CHOICE.lines().nth(n - 1).unwrap()).unwrap();
    let lines = text(&event(&row)["seed"]).lines().filter(|l| keep(l));
    lines.map(|l| format!("{l}\n")).collect()
}

#[test]
fn one_opened_for_a_session_is_asked_whether_it_got_there() {
    let all = |_: &str| true;
    let away = |l: &str| !l.contains("|CLIENT_PANE|82|");
    let early = |l: &str| away(l) && !l.contains("|OWNER|");
    // The list it has already, if any, may be older than its own terminal. The
    // next one tells whether it is inside.
    let before = [None, Some(seed(5, away)), Some(seed(5, early))];
    for (list, inside) in before.iter().flat_map(|l| [(l, true), (l, false)]) {
        for (ready, wanted, changed) in [
            (true, "$0", false),
            (false, "$0", false),
            (true, "$1", false),
            (true, "$0", true),
        ] {
            if list.is_some() && !ready {
                continue;
            }
            let mut r = prefix(CHOICE, 4);
            let (a, b) = (r.scopes["a"].clone(), r.scopes["b"].clone());
            r.hub.dispatch(I::Eof { scope: a });
            let (_, view) = r.hub.snapshot(&b).unwrap();
            let snapshot = view.verified().unwrap();
            let session = |id: &str| {
                let o = &snapshot.observation;
                let row = o.sessions.iter().find(|s| s.id == id).unwrap();
                TmuxSessionRef {
                    server: o.server.clone().unwrap(),
                    id: row.id.clone(),
                    created: row.created,
                    name: row.name.clone(),
                }
            };
            let selection = TmuxSelection {
                scope: b.clone(),
                generation: snapshot.generation,
                session: session("$0"),
                expected_client: None,
            };
            let late = TmuxScope {
                connection_id: "late".into(),
                ..b.clone()
            };
            let connection = TmuxRegistration {
                scope: late.clone(),
                host_id: "shared".into(),
                network_id: None,
                intent: TmuxIntent::Open {
                    target: session(wanted),
                    take_over: false,
                },
                ready: ready.then(|| TmuxReady {
                    nonce: Some("c".repeat(32)),
                    require_owner: false,
                    capability: None,
                }),
                ticket: 0,
                persistent: true,
                uses_mosh: false,
                ssh_fallback: false,
            };
            let registered = if let Some(list) = list {
                r.hub.register_seeded(connection, list, "seed")
            } else {
                r.hub.dispatch(I::Register { connection })
            };
            assert!(registered.accepted);
            assert!(r.hub.snapshot(&late).unwrap().1.current().is_none());
            if changed {
                r.hub.dispatch(I::RouteChanged {
                    scope: late.clone(),
                    stamp: Some("other".into()),
                    epoch: b.network_epoch,
                });
            }
            let mut done = r.hub.dispatch(I::Request {
                scope: b.clone(),
                action: A::Select {
                    selection,
                    take_over: false,
                },
            });
            done = look(&mut r.hub, done, 3, all);
            let asked = ready && wanted == "$0" && !changed;
            if asked {
                done = look(&mut r.hub, done, 5, |l| inside || away(l));
            }
            match done.effects.last() {
                Some(E::Reuse { step, source }) => {
                    assert!(asked && inside);
                    assert_eq!((&step.scope, source), (&late, &b));
                }
                Some(E::OpenSession { step, target, .. }) => {
                    assert!(!asked || !inside);
                    assert_eq!((&step.scope, target.id.as_str()), (&b, "$0"));
                }
                other => panic!("{other:?}"),
            }
        }
    }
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

/// A connection on the screen. The clock only moves to what is due next.
struct Watched {
    hub: TmuxHub,
    scope: TmuxScope,
    now: u64,
}
#[derive(Clone, Copy)]
enum Answer {
    Frame,
    Failure,
    OtherServer,
    Unfinished,
}
impl Watched {
    fn dispatch(&mut self, input: I, reads: &mut VecDeque<(TmuxStep, TmuxReadPlan)>) {
        for effect in self.hub.dispatch(input).effects {
            if let E::Observe { step, plan, .. } = effect {
                assert!(self.hub.claim(step.clone(), None).accepted);
                reads.push_back((step, plan));
            }
        }
    }
    /// Lets `seconds` pass after `input`. Every read ends after `takes`
    /// seconds. Returns when each one started, counted from `input`.
    fn after(&mut self, input: I, seconds: u64, takes: u64, answer: Answer) -> Vec<u64> {
        const SECOND: u64 = 1_000_000_000;
        let from = self.now;
        let mut reads = VecDeque::new();
        self.dispatch(input, &mut reads);
        let mut starts = Vec::new();
        let mut ends = None;
        loop {
            if ends.is_none() && !reads.is_empty() {
                starts.push((self.now - from) / SECOND);
                ends = Some(self.now + takes * SECOND);
            }
            let due = self.hub.deadline().into_iter().chain(ends).min();
            let Some(due) = due.filter(|at| *at < from + seconds * SECOND) else {
                self.now = from + seconds * SECOND;
                return starts;
            };
            self.now = due;
            self.dispatch(I::Tick { now_ns: due }, &mut reads);
            if ends == Some(due) {
                ends = None;
                let (step, plan) = reads.pop_front().unwrap();
                let decoder = self.hub.decoder(step).unwrap();
                let raw: String = frame(SCROLL, 6)
                    .replace("r_1_a", &plan.request_id)
                    .split_inclusive('\n')
                    .filter(|line| !line.contains("|OWNER|"))
                    .collect();
                let mut reply = match answer {
                    Answer::Frame => decoder.prepare(Some(&raw)),
                    Answer::Failure => decoder.prepare(None),
                    Answer::OtherServer => decoder.other_server(),
                    Answer::Unfinished => decoder.unfinished(),
                };
                assert!(self.hub.apply(&mut reply).accepted);
            }
        }
    }
    fn visible(&self, visible: bool) -> I {
        I::Visibility {
            scope: self.scope.clone(),
            visible,
            panel: false,
            close_unknown: false,
        }
    }
    fn refresh(&self) -> I {
        I::Request {
            scope: self.scope.clone(),
            action: A::Refresh,
        }
    }
}
fn watched() -> Watched {
    let (hub, scope) = ready_session(false, true);
    Watched { hub, scope, now: 0 }
}

/// Every read that does not end costs a record for as long as the connection
/// lasts, so the reads that nobody asked for become rare.
#[test]
fn reads_that_never_end_slow_the_polling_until_one_does() {
    let mut w = watched();
    let show = w.visible(true);
    let starts = w.after(show, 3600, 10, Answer::Unfinished);
    assert_eq!(starts[..3], [0, 15, 30], "a short outage changes nothing");
    assert!(starts.len() <= 20, "{starts:?}");
    let gaps: Vec<_> = starts.windows(2).map(|w| w[1] - w[0]).collect();
    assert!(gaps.is_sorted(), "{gaps:?}");
    assert!(*gaps.last().unwrap() < 360, "it is never given up");

    // Whoever comes back to the page or asks for it is answered at once.
    let hide = w.visible(false);
    assert!(w.after(hide, 60, 10, Answer::Unfinished).is_empty());
    let show = w.visible(true);
    assert_eq!(w.after(show, 60, 10, Answer::Unfinished), [0]);
    // Another server says nothing about how this one answers.
    let refresh = w.refresh();
    assert_eq!(w.after(refresh, 60, 1, Answer::OtherServer), [0]);
    let refresh = w.refresh();
    let starts = w.after(refresh, 60, 1, Answer::Frame);
    assert_eq!(starts[0], 0);
    assert!(starts.len() >= 10, "its answer brings the pace back");
    let (_, view) = w.hub.snapshot(&w.scope).unwrap();
    assert!(view.verified().is_some() && view.problem.is_none());
}

#[test]
fn reads_that_end_without_a_result_keep_their_pace() {
    for answer in [Answer::Failure, Answer::OtherServer] {
        let mut w = watched();
        let show = w.visible(true);
        assert_eq!(w.after(show, 3600, 1, answer).len(), 720);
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
            before_epoch: None,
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
            before_epoch: None,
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
fn an_outdated_tmux_is_named_and_can_be_looked_at_again() {
    let (mut hub, scope) = ready_session(false, false);
    let read = hub.dispatch(I::Request {
        scope: scope.clone(),
        action: A::Refresh,
    });
    let id = read.effects.iter().find_map(|e| match e {
        E::Observe { plan, .. } => Some(plan.request_id.clone()),
        _ => None,
    });
    let id = id.unwrap();
    let step = read_step(read);
    assert!(hub.claim(step.clone(), None).accepted);
    let p = "__MOKE_TMUX_V1__|";
    let boot = "01234567-89ab-cdef-0123-456789abcdef";
    let raw = format!("{p}BEGIN|{id}\n{p}PEER|{boot}\n{p}KIND|OUTDATED\n{p}END|{id}|0\n");
    complete(&mut hub, step, Some(raw));
    let view = hub.snapshot(&scope).unwrap().1;
    assert_eq!(view.problem, Some(TmuxProblem::Outdated));
    assert_eq!(view.reason, Some(TmuxUnknownReason::Unavailable));
    assert!(!view.can_create && !view.can_manage);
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

#[test]
fn delayed_invalidation_does_not_close_the_replacement() {
    let (mut hub, old) = ready_session(false, true);
    let scope = TmuxScope {
        connection_id: "replacement".into(),
        network_epoch: old.network_epoch + 1,
        ..old.clone()
    };
    let connection = TmuxRegistration {
        scope: scope.clone(),
        host_id: "new".into(),
        network_id: Some("network".into()),
        intent: TmuxIntent::None,
        ready: None,
        ticket: 0,
        persistent: true,
        uses_mosh: false,
        ssh_fallback: false,
    };
    assert!(hub.dispatch(I::Register { connection }).accepted);
    for _ in 0..2 {
        let batch = hub.dispatch(I::NetworkInvalidated {
            network_id: "network".into(),
            before_epoch: Some(scope.network_epoch),
        });
        assert!(!batch.effects.iter().any(|e| matches!(e, E::CloseSession { scope: s } if s == &scope)));
        assert!(!hub.snapshot(&scope).unwrap().1.target_changed);
        assert!(hub.snapshot(&old).unwrap().1.target_changed);
    }
}

#[test]
fn end_current_only_if_alone_checks_the_last_read_before_killing() {
    fn run(only_if_alone: bool, final_clients: i32) -> (TmuxBatch, TmuxView) {
        let r = prefix(END, 2);
        let scope = r.scopes["a"].clone();
        let mut hub = r.hub;
        let view = hub.snapshot(&scope).unwrap().1;
        let binding = view.current().unwrap().clone();
        let selection = TmuxSelection {
            scope: scope.clone(),
            generation: view.snapshot.as_ref().unwrap().generation,
            session: binding.session,
            expected_client: Some(binding.client),
        };
        let check = hub.dispatch(I::Request {
            scope: scope.clone(),
            action: A::EndCurrent {
                selection,
                only_if_alone,
            },
        });
        let (check_step, check_id) = check
            .effects
            .into_iter()
            .find_map(|e| match e {
                E::Observe { step, plan, .. } => Some((step, plan.request_id)),
                _ => None,
            })
            .unwrap();
        assert!(hub.claim(check_step.clone(), None).accepted);
        let one_client = frame(END, 6).replace("r_2_a", &check_id);
        let after_check = complete(&mut hub, check_step, Some(one_client));
        let (single_step, single_id) = after_check
            .effects
            .into_iter()
            .find_map(|e| match e {
                E::Observe { step, plan, .. } => Some((step, plan.request_id)),
                _ => None,
            })
            .unwrap();
        assert!(hub.claim(single_step.clone(), None).accepted);
        let mut final_frame = frame(END, 14).replace("r_3_a", &single_id);
        if final_clients > 1 {
            final_frame = final_frame.replace(
                "SESSION|$0|1000|1|1|first",
                &format!("SESSION|$0|1000|1|{final_clients}|first"),
            );
        }
        let result = complete(&mut hub, single_step, Some(final_frame));
        let final_view = hub.snapshot(&scope).unwrap().1;
        (result, final_view)
    }

    // Another client attached before the final read -> auto-end stops without killing or blaming ObjectChanged.
    let (blocked, view) = run(true, 2);
    assert!(!blocked.effects.iter().any(|e| matches!(e, E::Operate { .. })));
    assert!(blocked.effects.iter().any(|e| matches!(
        e,
        E::Done {
            outcome: O::Success { value: false },
            ..
        }
    )));
    assert_eq!(view.problem, None);
    assert!(!view.busy);
    assert_eq!(view.snapshot.unwrap().observation.sessions[0].clients, 2);

    // Still alone on the final read -> auto-end proceeds to kill with the alone guard.
    let (allowed, _) = run(true, 1);
    assert!(allowed.effects.iter().any(|e| matches!(
        e,
        E::Operate {
            plan: TmuxWritePlan {
                mutation: TmuxMutation::Kill {
                    only_if_alone: true,
                    ..
                },
                ..
            },
            ..
        }
    )));

    // Explicit user click from the dialog (only_if_alone = false) kills without the alone guard.
    let (manual, _) = run(false, 2);
    assert!(manual.effects.iter().any(|e| matches!(
        e,
        E::Operate {
            plan: TmuxWritePlan {
                mutation: TmuxMutation::Kill {
                    only_if_alone: false,
                    ..
                },
                ..
            },
            ..
        }
    )));
}
