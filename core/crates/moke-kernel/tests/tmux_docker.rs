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

#[test]
#[ignore = "requires a local secure shell fixture"]
fn borrowed_observation_and_independent_mutations() {
    let kernel = Kernel::new();
    kernel.handle().block_on(async {
        tokio::time::timeout(Duration::from_secs(90), async {
            let port = &kernel.port;
            let op = |serial| OperationId {
                instance: port.instance(),
                serial,
            };
            let mut start = spec(1);
            let (name_of_host, leads) =
                tokio::sync::watch::channel(env::var("MOKE_SSH_IT").unwrap());
            start.target.host.endpoint.address = "127.0.0.1".into();
            start.target.host.endpoint.port = front(leads).await.into();
            let route_to = start.target.clone();
            start.startup = Some(format!("{OTHER_SERVER}; while read line; do :; done"));
            start.observer = Some("a".repeat(32));
            start.suppress_login = true;
            let stamp = tmux_target_stamp(&start.target.host, None, None);
            let scope = TmuxScope {
                connection_id: start.id.clone(),
                target_stamp: stamp.clone(),
                network_epoch: 0,
            };
            let route = TmuxClaimRoute {
                target: TmuxRoute { stamp, epoch: 0 },
                lineage: 0,
            };
            port.tmux_start().await.unwrap();
            assert!(
                port.tmux_fact(TmuxInput::Register {
                    connection: TmuxRegistration {
                        scope: scope.clone(),
                        host_id: "a".into(),
                        network_id: None,
                        intent: TmuxIntent::None,
                        ready: None,
                        ticket: 0,
                        persistent: false,
                        uses_mosh: false,
                        ssh_fallback: false,
                    }
                })
                .await
                .unwrap()
                .accepted
            );
            assert_eq!(
                port.open_ssh(op(1), kernel.ssh.clone(), start)
                    .await
                    .unwrap(),
                Admission::Accepted
            );
            let name = format!("test-{}", port.instance());
            let mut logins = 0;
            let mut writes = 0;
            let mut finished = 0;
            let mut created: Option<moke_domain::TmuxSessionRef> = None;
            let mut started = false;
            let mut killed = false;
            let mut moved = false;
            let mut refused = false;
            let mut ended = false;
            loop {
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
                                HostRequest::Route { jump: false, .. } => HostAnswer::Route {
                                    lineage: 0,
                                    target: route_to.clone(),
                                    epoch: 0,
                                },
                                HostRequest::Verify { jump: false, .. } => HostAnswer::Verified {
                                    trusted: true,
                                    changed: false,
                                    notice: None,
                                },
                                HostRequest::Authenticate { jump: false } => {
                                    logins += 1;
                                    HostAnswer::Password {
                                        value: env::var("MOKE_SSH_IT_PASS").unwrap(),
                                    }
                                }
                                HostRequest::Authenticated { .. } => HostAnswer::Done,
                                _ => panic!("unexpected request"),
                            };
                            assert_eq!(
                                port.host_answer(id, answer).await.unwrap(),
                                Decision::Accepted
                            );
                        }
                        Notice::Terminal { op: id, .. } if id == op(1) => ended = true,
                        Notice::Tmux { sequence } => {
                            let delivery = port.tmux_delivery(sequence).await.unwrap().unwrap();
                            for v in delivery.views {
                                refused |= v.problem == Some(TmuxProblem::OtherServer);
                                if v.refreshing {
                                    continue;
                                }
                                let Some(snapshot) = v.verified() else {
                                    continue;
                                };
                                if !started {
                                    started = true;
                                    assert_eq!(
                                        port.tmux_submit(
                                            op(2),
                                            scope.clone(),
                                            TmuxAction::Create { name: name.clone() }
                                        )
                                        .await
                                        .unwrap(),
                                        Admission::Accepted
                                    );
                                } else if let Some(ref target) = created
                                    && !killed
                                    && snapshot.observation.sessions.iter().any(|s| s.name == name)
                                {
                                    killed = true;
                                    let selection = TmuxSelection {
                                        scope: scope.clone(),
                                        generation: snapshot.generation,
                                        session: target.clone(),
                                        expected_client: None,
                                    };
                                    assert_eq!(
                                        port.tmux_submit(
                                            op(4),
                                            scope.clone(),
                                            TmuxAction::Kill { selection }
                                        )
                                        .await
                                        .unwrap(),
                                        Admission::Accepted
                                    );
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
                                        assert_eq!(
                                            port.tmux_write(task.id, op(30 + writes), Some(stale))
                                                .await
                                                .unwrap(),
                                            TmuxWrite::Stale
                                        );
                                        assert_eq!(
                                            port.tmux_write(
                                                task.id,
                                                op(10 + writes),
                                                Some(route.clone())
                                            )
                                            .await
                                            .unwrap(),
                                            TmuxWrite::Accepted
                                        );
                                    }
                                    TmuxEffect::OpenSession { target, .. } => {
                                        assert_eq!(target.name, name);
                                        created = Some(target);
                                        let TmuxClaim::Claimed { execution } = port
                                            .tmux_claim(task.id, Some(route.clone()))
                                            .await
                                            .unwrap()
                                        else {
                                            panic!("opening refused")
                                        };
                                        assert!(
                                            port.tmux_answer(
                                                task.id,
                                                Some(execution),
                                                TmuxAnswer::Opened {
                                                    connection_id: Some("other".into())
                                                }
                                            )
                                            .await
                                            .unwrap()
                                        );
                                        assert_eq!(
                                            port.tmux_submit(
                                                op(3),
                                                scope.clone(),
                                                TmuxAction::Refresh
                                            )
                                            .await
                                            .unwrap(),
                                            Admission::Accepted
                                        );
                                    }
                                    _ => panic!("unexpected platform work"),
                                }
                            }
                            for resource in delivery.resources {
                                if matches!(resource, TmuxResource::Finished { .. }) {
                                    finished += 1;
                                }
                            }
                        }
                        _ => {}
                    }
                }
                port.ack(batch.instance, batch.sequence).await.unwrap();
                if finished == 2 && !moved {
                    moved = true;
                    assert!(matches!(
                        port.tmux_result(op(4)).await.unwrap(),
                        Some(TmuxOutcome::Success { value: true })
                    ));
                    // The name leads to another server now, which the host
                    // trusts as well. The terminal stays where it is, and
                    // nothing is changed on the other one.
                    let other = moke_kernel::forward::Target {
                        host: "127.0.0.1".into(),
                        port: 2222,
                    };
                    let session = port.session(op(1)).await.unwrap().unwrap();
                    assert_eq!(session.forward_start(1, other, None), Admission::Accepted);
                    let Some(moke_kernel::forward::Conclusion::Started { local_port, .. }) =
                        session.forward_outcome(1).await
                    else {
                        panic!("the other server is not reachable")
                    };
                    while !banner(local_port).await {
                        tokio::time::sleep(Duration::from_millis(20)).await;
                    }
                    name_of_host.send_replace(format!("127.0.0.1:{local_port}"));
                    let create = TmuxAction::Create {
                        name: format!("{name}-other"),
                    };
                    assert_eq!(
                        port.tmux_submit(op(5), scope.clone(), create)
                            .await
                            .unwrap(),
                        Admission::Accepted
                    );
                }
                if finished == 3 && refused {
                    assert!(!matches!(
                        port.tmux_result(op(5)).await.unwrap(),
                        None | Some(TmuxOutcome::Success { .. })
                    ));
                    for id in 2..=5 {
                        port.tmux_retire(op(id), false).await.unwrap();
                    }
                    port.tmux_fact(TmuxInput::Close {
                        scope: scope.clone(),
                    })
                    .await
                    .unwrap();
                    port.cancel(op(1)).await.unwrap();
                    finished += 1;
                }
                if ended {
                    break;
                }
            }
            assert_eq!((logins, writes, finished), (3, 3, 4));
            assert!(port.dispose(op(1)).await.unwrap());
        })
        .await
        .unwrap();
    });
}
