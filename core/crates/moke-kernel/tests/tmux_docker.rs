// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#![cfg(feature = "vt")]

use moke_domain::{
    EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost, TmuxIntent, TmuxScope, TmuxSelection,
    tmux_machine::*, tmux_target_stamp,
};
use moke_kernel::{
    Kernel,
    control::*,
    platform::{HostAnswer, HostRequest},
    session::{Start, Text},
    tmux::*,
};
use moke_vt::Size;
use std::{env, time::Duration};
include!("support/ssh.rs");
include!("support/front.rs");

/// A route that starts at `name`, a port of this device: straight at the
/// target, or at a jump host in front of it.
fn route_by(name: u16, jump: bool) -> EffectiveTarget {
    let mut route = target();
    let mut first = route.host.clone();
    first.endpoint.address = "127.0.0.1".into();
    first.endpoint.port = name.into();
    if jump {
        let behind = env::var("MOKE_SSH_IT_BEHIND").unwrap();
        let (address, port) = behind.rsplit_once(':').unwrap();
        route.host.endpoint.address = address.into();
        route.host.endpoint.port = port.parse().unwrap();
        first.id = "j".into();
        route.host.jump_id = first.id.clone();
        route.jump = Some(first);
    } else {
        route.host = first;
    }
    route
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Step {
    /// A terminal beside the one under test makes the other server reachable.
    Preparing,
    Starting,
    /// The name leads elsewhere once the session is there, before a terminal
    /// opens to show it.
    Creating,
    Opening,
    Listing,
    Killing,
    /// It leads elsewhere before the session is created.
    Refused,
    Ending,
    /// The terminal ended before that, so a connection of its own creates it.
    Borrowing,
    Done,
}

/// Runs one terminal and what is asked for in its tmux panel. The first hop's
/// name leads to another server whenever something may only happen where the
/// terminal is. The host trusts that server as well.
async fn exercise(kernel: &Kernel, base: u64, jump: bool) {
    let port = &kernel.port;
    let op = |serial| OperationId {
        instance: port.instance(),
        serial: base + serial,
    };
    let home = env::var(if jump {
        "MOKE_SSH_IT_JUMP"
    } else {
        "MOKE_SSH_IT"
    })
    .unwrap();
    let (name_of_host, leads) = tokio::sync::watch::channel(home.clone());
    let route_to = route_by(front(leads).await, jump);
    let stamp = tmux_target_stamp(&route_to.host, route_to.jump.as_ref(), None);
    let scope = |id: &str| TmuxScope {
        connection_id: format!("{base}-{id}"),
        target_stamp: stamp.clone(),
        network_epoch: 0,
    };
    let registration = |id: &str, intent, ticket| TmuxRegistration {
        scope: scope(id),
        host_id: "a".into(),
        network_id: None,
        intent,
        ready: None,
        ticket,
        persistent: false,
        uses_mosh: false,
        ssh_fallback: false,
    };
    let terminal = |id: &str, startup: Option<String>, server| {
        let mut start = spec(1);
        start.id = scope(id).connection_id;
        start.target = route_to.clone();
        start.startup = startup;
        start.observer = Some("a".repeat(32));
        start.suppress_login = true;
        start.server = server;
        start
    };
    let route = TmuxClaimRoute {
        target: TmuxRoute {
            stamp: stamp.clone(),
            epoch: 0,
        },
        lineage: 0,
    };
    let submit = async |id, action| {
        let admission = port.tmux_submit(op(id), scope("source"), action).await;
        assert_eq!(admission.unwrap(), Admission::Accepted);
    };
    let claim = async |id| {
        let claimed = port.tmux_claim(id, Some(route.clone())).await.unwrap();
        let TmuxClaim::Claimed { execution, server } = claimed else {
            panic!("claim refused")
        };
        let server = server.expect("the terminal is on a known server");
        assert_eq!(server.jump.is_some(), jump);
        (execution, server)
    };
    let open = async |serial, id, startup: Option<&str>, server| {
        let start = terminal(id, startup.map(String::from), server);
        let opened = port.open_ssh(op(serial), kernel.ssh.clone(), start).await;
        assert_eq!(opened.unwrap(), Admission::Accepted);
    };
    let register = async |id, intent, ticket| {
        let connection = registration(id, intent, ticket);
        let registered = port.tmux_fact(TmuxInput::Register { connection }).await;
        assert!(registered.unwrap().accepted);
    };
    let idle = "while read line; do :; done";
    register("beside", TmuxIntent::None, 0).await;
    let startup = format!("{OTHER_SERVER}; {idle}");
    open(1, "beside", Some(&startup), None).await;

    let name = format!("test-{}-{base}", port.instance());
    let create = |suffix: &str| TmuxAction::Create {
        name: format!("{name}{suffix}"),
    };
    let mut elsewhere = String::new();
    let mut step = Step::Preparing;
    let (mut logins, mut writes, mut finished) = (0, 0, 0);
    let mut created: Option<moke_domain::TmuxSessionRef> = None;
    let mut ended = Vec::new();
    let mut released = Vec::new();
    let mut problem = None;
    let mut other_problem = None;
    let mut source_ended = false;
    while step != Step::Done {
        let batch = port.next_control().await.unwrap();
        for item in batch.items {
            match item {
                Notice::Request { id, .. } => {
                    let (req, _) = port.host_request(id).await.unwrap().unwrap();
                    let answer = match req {
                        HostRequest::Prepare => HostAnswer::Commands {
                            startup: None,
                            login: String::new(),
                            trust_wait: false,
                        },
                        HostRequest::Route { .. } => HostAnswer::Route {
                            lineage: 0,
                            target: route_to.clone(),
                            epoch: 0,
                        },
                        HostRequest::Verify { .. } => HostAnswer::Verified {
                            trusted: true,
                            changed: false,
                            notice: None,
                        },
                        HostRequest::Authenticate { .. } => {
                            logins += 1;
                            HostAnswer::Password {
                                value: env::var("MOKE_SSH_IT_PASS").unwrap(),
                            }
                        }
                        HostRequest::Authenticated { .. } => HostAnswer::Done,
                        _ => panic!("unexpected request"),
                    };
                    let decision = port.host_answer(id, answer).await.unwrap();
                    assert_eq!(decision, Decision::Accepted);
                }
                Notice::Terminal { op, .. } => ended.push(op),
                Notice::Tmux { sequence } => {
                    let delivery = port.tmux_delivery(sequence).await.unwrap().unwrap();
                    for v in delivery.views {
                        if v.scope == scope("beside") {
                            if step == Step::Preparing && v.verified().is_some() {
                                step = Step::Starting;
                                let other = moke_kernel::forward::Target {
                                    host: "127.0.0.1".into(),
                                    port: 2222,
                                };
                                let session = port.session(op(1)).await.unwrap().unwrap();
                                let admission = session.forward_start(1, other, None);
                                assert_eq!(admission, Admission::Accepted);
                                let Some(moke_kernel::forward::Conclusion::Started {
                                    local_port,
                                    ..
                                }) = session.forward_outcome(1).await
                                else {
                                    panic!("the other server is not reachable")
                                };
                                while !banner(local_port).await {
                                    tokio::time::sleep(Duration::from_millis(20)).await;
                                }
                                elsewhere = format!("127.0.0.1:{local_port}");
                                register("source", TmuxIntent::None, 0).await;
                                open(2, "source", Some(idle), None).await;
                            }
                            continue;
                        }
                        if v.scope != scope("source") {
                            other_problem = v.problem.or(other_problem);
                            continue;
                        }
                        problem = v.problem;
                        source_ended = v.ended();
                        let Some(snapshot) = v.verified().filter(|_| !v.refreshing) else {
                            continue;
                        };
                        if step == Step::Starting {
                            step = Step::Creating;
                            submit(3, create("")).await;
                        } else if step == Step::Listing
                            && let Some(target) = &created
                            && snapshot.observation.sessions.iter().any(|s| s.name == name)
                        {
                            step = Step::Killing;
                            let selection = TmuxSelection {
                                scope: scope("source"),
                                generation: snapshot.generation,
                                session: target.clone(),
                                expected_client: None,
                            };
                            submit(5, TmuxAction::Kill { selection }).await;
                        }
                    }
                    for task in delivery.tasks {
                        match task.effect {
                            TmuxEffect::Operate { .. } => {
                                writes += 1;
                                let stale = TmuxClaimRoute {
                                    lineage: 1,
                                    ..route.clone()
                                };
                                for (at, route, expected) in [
                                    (30, stale, TmuxWrite::Stale),
                                    (10, route.clone(), TmuxWrite::Accepted),
                                ] {
                                    let root = op(at + writes);
                                    let write = port.tmux_write(task.id, root, Some(route)).await;
                                    assert_eq!(write.unwrap(), expected);
                                }
                            }
                            TmuxEffect::OpenSession { target, ticket, .. } => {
                                assert_eq!((step, &target.name), (Step::Creating, &name));
                                step = Step::Opening;
                                name_of_host.send_replace(elsewhere.clone());
                                created = Some(target.clone());
                                let (execution, server) = claim(task.id).await;
                                let intent = TmuxIntent::Open {
                                    target,
                                    take_over: true,
                                };
                                register("shown", intent, ticket).await;
                                open(20, "shown", None, Some(server)).await;
                                let answer = TmuxAnswer::Opened {
                                    connection_id: Some(scope("shown").connection_id),
                                };
                                let answered = port.tmux_answer(task.id, Some(execution), answer);
                                assert!(answered.await.unwrap());
                            }
                            TmuxEffect::OpenTemp { .. } => {
                                assert_eq!(step, Step::Borrowing);
                                let (execution, server) = claim(task.id).await;
                                let answer = TmuxAnswer::Temporary {
                                    connection: registration("temporary", TmuxIntent::None, 0),
                                };
                                let answered = port.tmux_answer(task.id, Some(execution), answer);
                                assert!(answered.await.unwrap());
                                let started = port.tmux_start_temp(task.id, scope("temporary"));
                                assert!(started.await.unwrap());
                                open(21, "temporary", None, Some(server)).await;
                            }
                            _ => panic!("unexpected platform work"),
                        }
                    }
                    for resource in delivery.resources {
                        match resource {
                            TmuxResource::Finished { .. } => finished += 1,
                            TmuxResource::Release { scope } => released.push(scope),
                            _ => {}
                        }
                    }
                }
                _ => {}
            }
        }
        port.ack(batch.instance, batch.sequence).await.unwrap();
        // Every connection for the terminal logs in at each hop, and none
        // that met the other server did.
        let hops = if jump { 2 } else { 1 };
        let refused = problem == Some(TmuxProblem::OtherServer);
        let elsewhere_shown = other_problem == Some(TmuxProblem::OtherServer);
        match step {
            Step::Opening if refused && elsewhere_shown && ended.contains(&op(20)) => {
                assert_eq!((logins, writes), (3 * hops, 1));
                let shown = port.session(op(20)).await.unwrap().unwrap();
                let snapshot = shown.next(0).await.unwrap();
                assert_eq!(snapshot.failure_key, "OtherServer");
                assert!(!snapshot.established);
                let close = TmuxInput::Close {
                    scope: scope("shown"),
                };
                port.tmux_fact(close).await.unwrap();
                port.cancel(op(20)).await.unwrap();
                assert!(port.dispose(op(20)).await.unwrap());
                // Back where the terminal is, everything goes on.
                name_of_host.send_replace(home.clone());
                step = Step::Listing;
                submit(4, TmuxAction::Refresh).await;
            }
            Step::Killing if finished == 2 => {
                assert!(matches!(
                    port.tmux_result(op(5)).await.unwrap(),
                    Some(TmuxOutcome::Success { value: true })
                ));
                assert_eq!((logins, problem), (4 * hops, None));
                name_of_host.send_replace(elsewhere.clone());
                step = Step::Refused;
                submit(6, create("-other")).await;
            }
            Step::Refused if finished == 3 && refused => {
                step = Step::Ending;
                port.cancel(op(2)).await.unwrap();
            }
            Step::Ending if source_ended => {
                assert_eq!(problem, Some(TmuxProblem::ConnectionEnded));
                step = Step::Borrowing;
                submit(7, create("-temporary")).await;
            }
            Step::Borrowing if refused && released.contains(&scope("temporary")) => {
                step = Step::Done;
            }
            _ => {}
        }
        if step == Step::Done {
            assert_eq!((logins, writes, finished), (4 * hops, 3, 3));
        }
    }
    for id in 6..=7 {
        assert!(matches!(
            port.tmux_result(op(id)).await.unwrap(),
            Some(TmuxOutcome::Session {
                connection_id: None
            })
        ));
    }
    for id in 3..=7 {
        port.tmux_retire(op(id), false).await.unwrap();
    }
    for id in ["source", "beside"] {
        let close = TmuxInput::Close { scope: scope(id) };
        assert!(port.tmux_fact(close).await.unwrap().accepted);
    }
    let terminals = [1, 2, 21].map(op);
    for op in terminals {
        port.cancel(op).await.unwrap();
    }
    while !terminals.iter().all(|op| ended.contains(op)) {
        let batch = port.next_control().await.unwrap();
        for item in batch.items {
            if let Notice::Terminal { op, .. } = item {
                ended.push(op);
            }
        }
        port.ack(batch.instance, batch.sequence).await.unwrap();
    }
    for op in terminals {
        assert!(port.dispose(op).await.unwrap());
    }
}

#[test]
#[ignore = "requires a local secure shell fixture"]
fn borrowed_observation_and_independent_mutations() {
    let kernel = Kernel::new();
    kernel.handle().block_on(async {
        kernel.port.tmux_start().await.unwrap();
        for (base, jump) in [(0, false), (100, true)] {
            tokio::time::timeout(Duration::from_secs(60), exercise(&kernel, base, jump))
                .await
                .unwrap();
        }
    });
}
