// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#![cfg(feature = "vt")]

use moke_domain::{EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost};
use moke_kernel::{
    Kernel,
    control::*,
    platform::{HostAnswer, HostRequest},
    port::Port,
    rules::{InputResult, Source, Stage},
    session::{Input, Seed, Session, TelnetCoding, TelnetOptions, Text},
};
use moke_telnet::{Backspace, Charset};
use moke_vt::{Size, engine::Mutation};
use std::{
    env,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::oneshot;

const SIZE: Size = Size {
    cols: 80,
    rows: 24,
    cell_width: 8,
    cell_height: 16,
};

fn route_host(id: &str, var: &str, telnet: bool, username: &str) -> RouteHost {
    let addr = env::var(var).unwrap_or_else(|_| panic!("{var} is required"));
    let (address, port) = addr.rsplit_once(':').unwrap();
    RouteHost {
        id: id.into(),
        telnet,
        use_mosh: false,
        auth: RouteAuth::Password,
        network_id: String::new(),
        jump_id: String::new(),
        endpoint: RouteEndpoint {
            address: address.into(),
            port: port.parse().unwrap(),
            username: username.into(),
        },
    }
}

fn seed(target: &EffectiveTarget) -> Seed {
    Seed {
        id: "telnet".into(),
        target: target.clone(),
        epoch: 0,
        text: Text {
            connecting: "connecting".into(),
            failed: "failed".into(),
            errors: Default::default(),
            disconnected: "lost".into(),
            normal: "finished".into(),
            interrupted: "interrupted".into(),
            command_exit: String::new(),
            ended_code: String::new(),
            ended_signal: String::new(),
        },
        size: SIZE,
        cursor: 0,
        palette: None,
        forwards: Vec::new(),
    }
}

/// The application side of the control plane. Records every platform
/// request and answers it with `answer`; reports Ready and the final outcome.
fn host_plane(
    port: &Port,
    op: OperationId,
    answer: impl Fn(&HostRequest) -> HostAnswer + Send + 'static,
) -> (
    Arc<Mutex<Vec<String>>>,
    oneshot::Receiver<()>,
    tokio::task::JoinHandle<Outcome>,
) {
    let asked = Arc::new(Mutex::new(Vec::new()));
    let log = asked.clone();
    let port = port.clone();
    let (ready, ready_rx) = oneshot::channel();
    let task = tokio::spawn(async move {
        let mut ready = Some(ready);
        loop {
            let batch = port.next_control().await.unwrap();
            let mut ended = None;
            for event in batch.items {
                match event {
                    Notice::Request { id, .. } => {
                        let (request, _) = port.host_request(id).await.unwrap().unwrap();
                        log.lock().unwrap().push(match &request {
                            HostRequest::NetworkCancelLogin { .. } | HostRequest::NetworkCleanup { .. } => "network".into(),
                            HostRequest::NetworkRevoked { .. } => "revoked".into(),
                            HostRequest::Sync { .. } | HostRequest::Storage { .. } => "store".into(),
                            HostRequest::Prepare => "prepare".to_string(),
                            HostRequest::Route { jump, .. } => format!("route {jump}"),
                            HostRequest::Gateway { jump } => format!("gateway {jump}"),
                            HostRequest::Diagnostic { .. } => "diagnostic".into(),
                            HostRequest::Verify { jump, .. } => format!("verify {jump}"),
                            HostRequest::Authenticate { jump } => format!("authenticate {jump}"),
                            HostRequest::Banner { jump, .. } => format!("banner {jump}"),
                            HostRequest::Authenticated { .. } => "authenticated".into(),
                            HostRequest::Resolve => "resolve".into(),
                            HostRequest::RelayOpen { .. } => "relay open".into(),
                            HostRequest::RelayStart { .. } => "relay start".into(),
                            _ => "file".into(),
                        });
                        let answer = answer(&request);
                        assert_eq!(
                            port.host_answer(id, answer).await.unwrap(),
                            Decision::Accepted
                        );
                    }
                    Notice::Result { op: id, outcome } if id == op => {
                        assert_eq!(outcome, Outcome::Succeeded);
                        let _ = ready.take().unwrap().send(());
                    }
                    Notice::Terminal { op: id, outcome } if id == op => ended = Some(outcome),
                    _ => {}
                }
            }
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
            if let Some(outcome) = ended {
                return outcome;
            }
        }
    });
    (asked, ready_rx, task)
}

fn route(target: &EffectiveTarget) -> HostAnswer {
    HostAnswer::Route {
        lineage: 0,
        target: target.clone(),
        epoch: 0,
    }
}

async fn text(session: &Session) -> String {
    session
        .turn(|d| d.terminal().transcript_text().unwrap())
        .await
        .unwrap()
}

async fn shows(session: &Session, part: &str) {
    let mut after = 0;
    while !text(session).await.contains(part) {
        after = session.next(after).await.unwrap().through;
    }
}

/// Markers are split in the command so that its echo never matches.
async fn run(session: &Session, command: &str) {
    let bytes = format!("{command}\r").into_bytes();
    let sent = session
        .turn(move |d| d.input(Input::Bytes(bytes), Source::User))
        .await
        .unwrap();
    assert_eq!(sent, InputResult::Accepted);
}

async fn resize(session: &Session, cols: u16, rows: u16) {
    let size = Size { cols, rows, ..SIZE };
    session
        .turn(move |d| d.control(Mutation::Resize { size, anchor: None }))
        .await
        .unwrap()
        .unwrap();
}

/// The remote terminal follows the local size, then the remote shell exits.
async fn resize_and_exit(session: &Session) {
    run(session, r#"printf 'S%sZ\n' "$(stty size)""#).await;
    shows(session, "S24 80Z").await;
    resize(session, 100, 30).await;
    run(session, r#"printf 'S%sZ\n' "$(stty size)""#).await;
    shows(session, "S30 100Z").await;
    run(session, "exit").await;
    let mut after = 0;
    loop {
        let snapshot = session.next(after).await.unwrap();
        after = snapshot.through;
        if snapshot.stage.terminal() {
            assert_eq!(
                (snapshot.stage, snapshot.exit, snapshot.display_code),
                (Stage::Ended, None, 0)
            );
            break;
        }
    }
    assert!(text(session).await.trim_end().ends_with("finished"));
}

async fn finish(
    port: &Port,
    op: OperationId,
    session: &Session,
    plane: tokio::task::JoinHandle<Outcome>,
) {
    assert_eq!(plane.await.unwrap(), Outcome::Succeeded);
    session.stop();
    assert!(port.dispose(op).await.unwrap());
}

#[test]
#[ignore = "requires a local Telnet fixture"]
fn direct_telnet_negotiates_size_and_gb18030() {
    let kernel = Kernel::new();
    kernel.handle().block_on(async {
        tokio::time::timeout(Duration::from_secs(60), async {
            let port = &kernel.port;
            let op = OperationId {
                instance: port.instance(),
                serial: 1,
            };
            let target = EffectiveTarget {
                host: route_host("t", "MOKE_TELNET_IT", true, ""),
                jump: None,
                network: None,
            };
            let expected = target.clone();
            let (asked, ready, plane) = host_plane(port, op, move |request| match request {
                HostRequest::Prepare => HostAnswer::Commands {
                    startup: None,
                    login: String::new(),
                    trust_wait: false,
                },
                HostRequest::Route { jump: false, .. } => route(&expected),
                _ => panic!("a direct Telnet link asked for more than its route"),
            });
            let (membership, connector) = TelnetOptions {
                suppress_login: false,
                coding: TelnetCoding {
                    charset: Charset::Gb18030,
                    backspace: Backspace::Del,
                },
            }
            .link(kernel.ssh.clone());
            assert_eq!(
                port.open_session(op, seed(&target), membership, connector)
                    .await
                    .unwrap(),
                Admission::Accepted
            );
            let session = port.session(op).await.unwrap().unwrap();
            ready.await.unwrap();
            shows(&session, "欢迎").await;
            run(&session, r"printf 'X%sX\n' 汇聚上联").await;
            shows(&session, "X汇聚上联X").await;
            resize_and_exit(&session).await;
            finish(port, op, &session, plane).await;
            assert_eq!(*asked.lock().unwrap(), ["prepare", "route false"]);
        })
        .await
        .unwrap();
    });
}

#[test]
#[ignore = "requires a local Telnet fixture behind a secure shell jump host"]
fn jump_telnet_authenticates_only_the_jump() {
    let kernel = Kernel::new();
    kernel.handle().block_on(async {
        tokio::time::timeout(Duration::from_secs(60), async {
            let port = &kernel.port;
            let op = OperationId {
                instance: port.instance(),
                serial: 1,
            };
            let user = env::var("MOKE_SSH_IT_USER").unwrap();
            let password = env::var("MOKE_SSH_IT_PASS").unwrap();
            let target = EffectiveTarget {
                host: route_host("t", "MOKE_TELNET_IT_BEHIND", true, ""),
                jump: Some(route_host("j", "MOKE_SSH_IT_JUMP", false, &user)),
                network: None,
            };
            let expected = target.clone();
            let (asked, ready, plane) = host_plane(port, op, move |request| match request {
                HostRequest::Prepare => HostAnswer::Commands {
                    startup: None,
                    login: r"printf 'L%sN\n' OGI".into(),
                    trust_wait: false,
                },
                HostRequest::Route { .. } => route(&expected),
                HostRequest::Verify { jump: true, .. } => HostAnswer::Verified {
                    trusted: true,
                    changed: false,
                    notice: None,
                },
                HostRequest::Authenticate { jump: true } => HostAnswer::Password {
                    value: password.clone(),
                },
                HostRequest::Banner { jump: true, .. } | HostRequest::Authenticated { .. } => {
                    HostAnswer::Done
                }
                _ => panic!("a Telnet jump route asked for the Telnet target's identity"),
            });
            let (membership, connector) = TelnetOptions {
                suppress_login: false,
                coding: TelnetCoding {
                    charset: Charset::Utf8,
                    backspace: Backspace::Del,
                },
            }
            .link(kernel.ssh.clone());
            assert_eq!(
                port.open_session(op, seed(&target), membership, connector)
                    .await
                    .unwrap(),
                Admission::Accepted
            );
            let session = port.session(op).await.unwrap().unwrap();
            ready.await.unwrap();
            shows(&session, "LOGIN").await;
            resize_and_exit(&session).await;
            assert_eq!(text(&session).await.matches("LOGIN").count(), 1);
            finish(port, op, &session, plane).await;
            let asked = asked.lock().unwrap().clone();
            let at = |name: &str| asked.iter().position(|a| a == name).unwrap();
            assert!(
                at("route true") < at("verify true")
                    && at("verify true") < at("authenticate true")
                    && at("authenticate true") < at("route false")
                    && at("route false") < at("authenticated"),
                "{asked:?}"
            );
            assert!(!asked.iter().any(|a| a.starts_with("gateway")));
        })
        .await
        .unwrap();
    });
}
