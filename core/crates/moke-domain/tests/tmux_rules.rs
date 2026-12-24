// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use SessionTmuxPresence as Presence;
use TmuxAction as A;
use TmuxEffect as E;
use TmuxInput as I;
use TmuxProblem as P;
use moke_domain::{tmux_machine::*, *};

const BOOT: &str = "12345678-1234-1234-1234-123456789abc";
const OTHER: &str = "87654321-1234-1234-1234-123456789abc";
const OWNER: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
const PREFIX: &str = "__MOKE_TMUX_V1__|";
const CLIENT: &str = "CLIENT|80|900|$0|/dev/pts/2";

fn register(h: &mut TmuxHub, id: &str, intent: TmuxIntent, owner: bool) -> TmuxScope {
    let scope = TmuxScope {
        target_stamp: "route".into(),
        connection_id: id.into(),
        network_epoch: 4,
    };
    let connection = TmuxRegistration {
        scope: scope.clone(),
        host_id: "shared".into(),
        network_id: None,
        intent,
        ready: Some(TmuxReady {
            nonce: owner.then(|| OWNER.into()),
            require_owner: owner,
            capability: None,
        }),
        ticket: 0,
        persistent: false,
        uses_mosh: false,
        ssh_fallback: false,
    };
    assert!(h.dispatch(I::Register { connection }).accepted);
    scope
}

fn restore() -> TmuxIntent {
    TmuxIntent::Restore {
        name: "first".into(),
        socket_path: Some("/tmp/s".into()),
    }
}

fn observation(kind: &str, client: &str) -> String {
    let mut rows = format!("{PREFIX}PEER|{BOOT}\n{PREFIX}DEFAULT_SOCKET|/tmp/s\n");
    if kind != "PENDING" {
        rows += &format!("{PREFIX}OWNER|{OWNER}|70|1000|150|/dev/pts/2\n");
    }
    if kind == "READY" {
        rows += &format!(
            "{PREFIX}SERVER|90|100|200|7|800|{BOOT}|/tmp/s\n{PREFIX}SESSION|$0|1000|1|1|first\n{PREFIX}SESSION|$1|1001|1|0|second\n"
        );
        if !client.is_empty() {
            rows += &format!("{PREFIX}{client}\n");
        }
    }
    rows + &format!("{PREFIX}KIND|{kind}\n")
}

fn request(h: &mut TmuxHub, scope: &TmuxScope, action: A) -> TmuxBatch {
    h.dispatch(I::Request {
        scope: scope.clone(),
        action,
    })
}
fn view(h: &TmuxHub, scope: &TmuxScope) -> TmuxView {
    h.snapshot(scope).unwrap().1
}
fn route() -> TmuxRoute {
    TmuxRoute {
        stamp: "route".into(),
        epoch: 4,
    }
}
fn read(h: &mut TmuxHub, b: TmuxBatch, scope: &TmuxScope, rows: &str) -> TmuxBatch {
    let Some(E::Observe { step, plan, .. }) = b.effects.last() else {
        panic!("expected read: {:?}", b.effects.last())
    };
    assert_eq!(&step.scope, scope);
    assert!(h.claim(step.clone(), None).accepted);
    let id = &plan.request_id;
    let raw = format!("{PREFIX}BEGIN|{id}\n{rows}{PREFIX}END|{id}|0\n");
    let decoder = h.decoder(step.clone()).unwrap();
    h.apply(&mut decoder.prepare((!rows.is_empty()).then_some(raw.as_str())))
}
fn refresh(h: &mut TmuxHub, scope: &TmuxScope, rows: &str) -> TmuxView {
    let b = request(h, scope, A::Refresh);
    read(h, b, scope, rows);
    view(h, scope)
}
fn write(h: &mut TmuxHub, b: TmuxBatch, reply: Option<&str>) -> TmuxBatch {
    let Some(E::Operate { step, .. }) = b.effects.last() else {
        panic!("expected write")
    };
    assert!(h.claim(step.clone(), Some(route())).accepted);
    let decoder = h.decoder(step.clone()).unwrap();
    h.apply(&mut decoder.prepare(reply))
}
fn selection(v: &TmuxView) -> TmuxSelection {
    let binding = v.current().unwrap();
    TmuxSelection {
        scope: v.scope.clone(),
        generation: v.verified().unwrap().generation,
        session: binding.session.clone(),
        expected_client: None,
    }
}
fn ack(code: &str) -> String {
    format!("{PREFIX}OP_BEGIN\n{PREFIX}RESULT|{code}\n{PREFIX}OP_END|0\n")
}

#[test]
fn missing_restore_cannot_create_on_the_old_connection_but_manual_attach_recovers() {
    for missing in [
        observation("NO_SERVER", ""),
        observation("READY", "").replace("|first", "|other"),
    ] {
        let mut h = TmuxHub::new();
        let s = register(&mut h, "a", restore(), true);
        let create = || A::Create { name: "new".into() };
        let b = request(&mut h, &s, create());
        let b = read(&mut h, b, &s, &missing);
        assert!(matches!(
            b.effects.last(),
            Some(E::Done {
                outcome: TmuxOutcome::Session {
                    connection_id: None
                },
                ..
            })
        ));
        let v = view(&h, &s);
        assert!(v.restore_missing && !v.can_create && v.verified().is_some());
        assert!(matches!(
            v.presence,
            Presence::Ended {
                remote_ended: true,
                ..
            }
        ));
        assert_eq!(h.reconnect_intent(&s), Some(restore()));
        let b = request(&mut h, &s, create());
        assert!(matches!(b.effects.as_slice(), [E::OpenTemp { .. }]));
        h.dispatch(I::Cancelled {
            scope: s.clone(),
            op_id: b.op_id.unwrap(),
            waiter_only: false,
        });
        let manual = observation("READY", &CLIENT.replace("$0", "$1"));
        assert!(refresh(&mut h, &s, &manual.replace(OWNER, &"b".repeat(32))).restore_missing);
        let v = refresh(&mut h, &s, &manual);
        assert!(!v.restore_missing && v.can_create);
        let target = v.current().unwrap().session.clone();
        assert_eq!(target.name, "second");
        assert_eq!(
            h.reconnect_intent(&s),
            Some(TmuxIntent::Open {
                target,
                take_over: false
            })
        );
    }
}

#[test]
fn peer_change_never_replaces_the_witnessed_session() {
    for kind in ["READY", "NO_SERVER"] {
        let mut h = TmuxHub::new();
        let s = register(&mut h, "a", restore(), true);
        h.dispatch(I::RouteChanged {
            scope: s.clone(),
            stamp: Some("route".into()),
            epoch: 4,
        });
        let old = refresh(&mut h, &s, &observation("READY", CLIENT));
        let changed = observation(kind, CLIENT).replace(BOOT, OTHER);
        let v = refresh(&mut h, &s, &changed);
        assert_eq!(v.reason, Some(TmuxUnknownReason::TargetChanged));
        assert!(v.target_changed && !v.can_open && !v.restore_missing && v.verified().is_none());
        assert_eq!(v.last_binding, old.last_binding);
        assert_eq!(
            v.snapshot.unwrap().observation,
            old.snapshot.as_ref().unwrap().observation
        );
        let b = request(
            &mut h,
            &s,
            A::Kill {
                selection: selection(&old),
            },
        );
        let b = read(&mut h, b, &s, &changed);
        assert!(!b.effects.iter().any(|e| matches!(e, E::Operate { .. })));
    }
}

#[test]
fn only_a_verified_owner_without_a_pending_attachment_proves_a_shell() {
    let mut h = TmuxHub::new();
    let s = register(&mut h, "a", restore(), true);
    let v = refresh(&mut h, &s, &observation("NOT_INSTALLED", ""));
    assert_eq!(v.phase, TmuxPhase::NotInstalled);
    assert!(v.presence == Presence::Unknown && !v.restore_missing && v.verified().is_none());
    // It stays the last answer while the next is awaited, and only until that comes.
    assert_eq!(v.reason, Some(TmuxUnknownReason::NotInstalled));
    let b = request(&mut h, &s, A::Refresh);
    assert!(view(&h, &s).refreshing);
    assert_eq!(view(&h, &s).reason, Some(TmuxUnknownReason::NotInstalled));
    read(&mut h, b, &s, "");
    assert_eq!(view(&h, &s).reason, Some(TmuxUnknownReason::Unavailable));
    assert_eq!(h.reconnect_intent(&s), Some(restore()));
    for (kind, expected) in [
        ("PENDING", Presence::Pending),
        ("ERROR", Presence::Unknown),
        ("UNKNOWN", Presence::Unknown),
        ("READY", Presence::Pending),
    ] {
        assert_eq!(
            refresh(&mut h, &s, &observation(kind, "")).presence,
            expected
        );
    }
    let attached = refresh(&mut h, &s, &observation("READY", CLIENT));
    let detached = refresh(&mut h, &s, &observation("READY", ""));
    assert_eq!(detached.presence, Presence::Shell);
    assert_eq!(detached.last_binding, attached.last_binding);
    for owner in [true, false] {
        let s = register(
            &mut h,
            if owner { "shell" } else { "ssh" },
            TmuxIntent::None,
            owner,
        );
        for kind in ["READY", "NO_SERVER"] {
            let rows = observation(kind, "");
            let rows = rows
                .lines()
                .filter(|line| owner || !line.contains("|OWNER|"))
                .collect::<Vec<_>>()
                .join("\n")
                + "\n";
            let v = refresh(&mut h, &s, &rows);
            assert!(v.verified().is_some() && v.current().is_none());
            assert_eq!(
                v.presence,
                if owner {
                    Presence::Shell
                } else {
                    Presence::Unknown
                }
            );
        }
    }
}

#[test]
fn scrolling_is_set_up_once_for_each_client_of_a_session() {
    let mut h = TmuxHub::new();
    let s = register(&mut h, "a", TmuxIntent::None, true);
    let mut writes = 0;
    // The terminal's client is seen twice, then leaves, and another one comes.
    for (client, expected) in [(CLIENT, 1), (CLIENT, 1), ("CLIENT|81|901|$0|/dev/pts/2", 2)] {
        let rows = observation("READY", client);
        assert!(refresh(&mut h, &s, &rows).current().is_some());
        let b = request(&mut h, &s, A::Track { enabled: true });
        if matches!(b.effects.last(), Some(E::Observe { .. })) {
            let b = read(&mut h, b, &s, &rows);
            write(&mut h, b, Some(&ack("OK")));
            writes += 1;
        }
        assert_eq!(writes, expected, "{client}");
    }
}

#[test]
fn creation_requires_an_exact_receipt_and_never_retries_a_write() {
    let ok = format!(
        "{PREFIX}OP_BEGIN\n{PREFIX}SERVER|90|100|200|7|800|{BOOT}|/tmp/s\n{PREFIX}CREATED|$2|1100|1|0|new\n{PREFIX}RESULT|OK\n{PREFIX}OP_END|0\n"
    );
    for (reply, problem) in [
        (Some(ok.replace(BOOT, OTHER)), P::ResultUnknown),
        (Some(ok.replace("/tmp/s", "/tmp/other")), P::ResultUnknown),
        (Some(ok.replace("|800|", "|801|")), P::ResultUnknown),
        (Some(ack("OK")), P::ResultUnknown),
        (None, P::ResultUnknown),
        (Some(ack("EXISTS")), P::NameExists),
        (Some(ack("FAILED")), P::ActionFailed),
        (Some(ack("STALE")), P::ObjectChanged),
        (Some(ack("UNKNOWN")), P::ResultUnknown),
    ] {
        let mut h = TmuxHub::new();
        let s = register(&mut h, "a", TmuxIntent::None, true);
        let mut b = request(&mut h, &s, A::Create { name: "new".into() });
        for _ in 0..2 {
            b = read(&mut h, b, &s, &observation("READY", CLIENT));
        }
        let b = write(&mut h, b, reply.as_deref());
        assert_eq!(view(&h, &s).problem, Some(problem));
        assert!(matches!(
            b.effects.last(),
            Some(E::Done {
                outcome: TmuxOutcome::Session {
                    connection_id: None
                },
                ..
            })
        ));
        assert!(!b.effects.iter().any(|e| matches!(
            e,
            E::Operate { .. } | E::OpenSession { .. } | E::Observe { .. }
        )));
    }
}

#[test]
fn rename_broadcast_updates_only_witnessed_objects_without_reviving_them() {
    let mut h = TmuxHub::new();
    let a = register(&mut h, "actor", TmuxIntent::None, true);
    let rows = observation("READY", CLIENT);
    let selected = selection(&refresh(&mut h, &a, &rows));
    let mut receivers = Vec::new();
    for id in [
        "current", "other", "ended", "unknown", "foreign", "replaced", "intent", "closed",
    ] {
        let b = register(
            &mut h,
            id,
            TmuxIntent::Open {
                target: selected.session.clone(),
                take_over: false,
            },
            true,
        );
        if id != "intent" {
            let frame = match id {
                "foreign" => rows.replace("|800|", "|900|"),
                "replaced" => rows.replace("|$0|1000|", "|$0|1200|"),
                "other" => rows.replace("|900|$0|", "|900|$1|"),
                _ => rows.clone(),
            };
            refresh(&mut h, &b, &frame);
        }
        match id {
            "ended" => {
                h.dispatch(I::Eof { scope: b.clone() });
            }
            "unknown" => {
                refresh(&mut h, &b, "");
            }
            "closed" => {
                h.dispatch(I::Close { scope: b.clone() });
                continue;
            }
            "other" => {
                h.dispatch(I::RouteChanged {
                    scope: b.clone(),
                    stamp: None,
                    epoch: 0,
                });
            }
            _ => {}
        }
        receivers.push((id, view(&h, &b)));
    }
    let b = request(
        &mut h,
        &a,
        A::Rename {
            selection: selected,
            name: "renamed".into(),
        },
    );
    let b = read(&mut h, b, &a, &rows);
    let b = write(&mut h, b, Some(&ack("OK")));
    let ids: Vec<_> = b
        .effects
        .iter()
        .filter_map(|e| match e {
            E::Broadcast { scope, .. } => Some(scope.connection_id.as_str()),
            _ => None,
        })
        .collect();
    assert_eq!(ids, ["actor", "current", "other", "ended", "unknown"]);
    for (id, old) in receivers {
        let v = view(&h, &old.scope);
        if !ids.contains(&id) {
            assert_eq!(v, old);
            continue;
        }
        assert_eq!(v.problem, old.problem);
        assert_eq!(v.target_changed, old.target_changed);
        assert_eq!(v.restore_missing, old.restore_missing);
        let snap = v.snapshot.as_ref().unwrap();
        assert_eq!(snap.verified, old.verified().is_some());
        assert!(snap.generation > old.snapshot.unwrap().generation);
        assert_eq!(snap.observation.sessions[0].name, "renamed");
        if id == "other" {
            assert_eq!(v.current(), old.last_binding.as_ref());
            assert_eq!(v.last_binding, old.last_binding);
        } else {
            assert_eq!(v.last_binding.as_ref().unwrap().session.name, "renamed");
            match v.presence {
                Presence::Ended {
                    last_binding: Some(last),
                    remote_ended: false,
                } if id == "ended" => assert_eq!(last.session.name, "renamed"),
                Presence::Unknown if id == "unknown" => {}
                Presence::Attached { binding } if id == "current" => {
                    assert_eq!(binding.session.name, "renamed")
                }
                _ => panic!("unexpected presence on {id}"),
            }
        }
    }
}

#[test]
fn selection_falls_through_distinct_candidates_before_opening() {
    let rows = observation("READY", CLIENT);
    let source_rows = observation("READY", "");
    let changed = rows.replace("|80|900|", "|81|901|");
    for event in [
        "failed",
        "switched",
        "all failed",
        "eof",
        "closed",
        "source closed",
    ] {
        let mut h = TmuxHub::new();
        let source = register(&mut h, "source", TmuxIntent::None, true);
        let first = register(&mut h, "first", TmuxIntent::None, true);
        let next = register(&mut h, "next", TmuxIntent::None, true);
        let source_view = refresh(&mut h, &source, &source_rows);
        let mut selected = selection(&refresh(&mut h, &first, &rows));
        selected.scope = source.clone();
        selected.generation = source_view.verified().unwrap().generation;
        if matches!(event, "failed" | "switched" | "all failed") {
            refresh(&mut h, &next, &rows);
        }
        let b = request(
            &mut h,
            &source,
            A::Select {
                selection: selected,
                take_over: false,
            },
        );
        let ticket = b.ticket;
        let b = read(&mut h, b, &source, &source_rows);
        let b = match event {
            "failed" | "switched" | "all failed" => {
                let b = read(
                    &mut h,
                    b,
                    &first,
                    if event == "switched" { &changed } else { "" },
                );
                read(
                    &mut h,
                    b,
                    &next,
                    if event == "all failed" { "" } else { &rows },
                )
            }
            _ => {
                let Some(E::Observe { step, .. }) = b.effects.last() else {
                    panic!()
                };
                assert_eq!(step.scope, first);
                assert!(h.claim(step.clone(), None).accepted);
                let decoder = h.decoder(step.clone()).unwrap();
                let b = h.dispatch(match event {
                    "closed" => I::Close {
                        scope: first.clone(),
                    },
                    "source closed" => I::Close {
                        scope: source.clone(),
                    },
                    _ => I::Eof {
                        scope: first.clone(),
                    },
                });
                assert!(!h.apply(&mut decoder.prepare(None)).accepted);
                b
            }
        };
        match event {
            "failed" | "switched" => {
                let Some(E::Reuse { step, .. }) = b.effects.last() else {
                    panic!()
                };
                assert_eq!(step.scope, next);
                assert!(h.claim(step.clone(), Some(route())).accepted);
                assert_eq!(h.assigned(&next), ticket);
                assert_eq!(h.assigned(&first), Some(0));
            }
            "source closed" => assert!(matches!(
                b.effects.last(),
                Some(E::Done {
                    outcome: TmuxOutcome::Session {
                        connection_id: None
                    },
                    ..
                })
            )),
            _ => {
                let Some(E::OpenSession {
                    step,
                    ticket: opened,
                    ..
                }) = b.effects.last()
                else {
                    panic!("{event}")
                };
                assert_eq!(step.scope, source);
                assert_eq!(Some(*opened), ticket);
                assert!(h.claim(step.clone(), Some(route())).accepted);
            }
        }
    }
}

#[test]
fn selection_queued_behind_detach_skips_the_terminated_client() {
    let rows = observation("READY", CLIENT);
    let next_rows = rows
        .replace("|80|900|", "|81|901|")
        .replace("/dev/pts/2", "/dev/pts/3");
    let list = observation("READY", "");
    for another in [false, true] {
        let mut h = TmuxHub::new();
        let source = register(&mut h, "source", TmuxIntent::None, true);
        let first = register(&mut h, "first", TmuxIntent::None, true);
        let next = register(&mut h, "next", TmuxIntent::None, true);
        let source_view = refresh(&mut h, &source, &list);
        let target = selection(&refresh(&mut h, &first, &rows));
        if another {
            refresh(&mut h, &next, &next_rows);
        }
        let detach = request(
            &mut h,
            &first,
            A::Detach {
                selection: target.clone(),
            },
        );
        let detach_id = detach.op_id.unwrap();
        let write_pending = read(&mut h, detach, &first, &rows);
        let select = request(
            &mut h,
            &source,
            A::Select {
                selection: TmuxSelection {
                    scope: source.clone(),
                    generation: source_view.verified().unwrap().generation,
                    ..target
                },
                take_over: false,
            },
        );
        let ticket = select.ticket;
        let queued = read(&mut h, select, &source, &list);
        assert!(!queued.effects.iter().any(|e| matches!(
            e,
            E::Observe { .. } | E::OpenSession { .. } | E::Done { .. }
        )));
        let mut b = write(&mut h, write_pending, Some(&ack("OK")));
        assert!(view(&h, &first).ended());
        b.effects
            .retain(|e| !matches!(e, E::Done { op_id, .. } if *op_id == detach_id));
        if another {
            let b = read(&mut h, b, &next, &next_rows);
            let Some(E::Reuse { step, .. }) = b.effects.last() else {
                panic!("expected reuse")
            };
            assert_eq!(step.scope, next);
            assert!(h.claim(step.clone(), Some(route())).accepted);
            assert_eq!(h.assigned(&next), ticket);
        } else {
            let Some(E::OpenSession {
                step,
                ticket: opened,
                ..
            }) = b.effects.last()
            else {
                panic!("expected open")
            };
            assert_eq!(step.scope, source);
            assert_eq!(Some(*opened), ticket);
            assert!(h.claim(step.clone(), Some(route())).accepted);
        }
    }
}
