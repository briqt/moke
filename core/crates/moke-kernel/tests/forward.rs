// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#![cfg(feature = "vt")]

use moke_domain::{EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost};
use moke_kernel::{
    Kernel,
    control::*,
    forward::{Conclusion, State, Target, View},
    platform::{HostAnswer, HostRequest},
    port::Port,
    rules::{InputResult, Source},
    session::{Input, Session, Start, Text},
};
use moke_vt::Size;
use std::{env, time::Duration};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

include!("support/ssh.rs");

/// An interactive shell with `forwards` forwarded once ready.
fn shell(serial: u64, forwards: Vec<u16>) -> Start {
    let mut start = spec(serial);
    start.startup = None;
    start.forwards = forwards;
    start
}

fn tunnel() -> Target {
    let endpoint = env::var("MOKE_SSH_IT_TUNNEL").unwrap();
    let (host, port) = endpoint.rsplit_once(':').unwrap();
    Target {
        host: host.into(),
        port: port.parse().unwrap(),
    }
}

/// Answers the platform requests of every session on `port` and reports
/// each acknowledged end.
fn answer(port: Port) -> tokio::sync::watch::Receiver<Vec<OperationId>> {
    let (ends, ended) = tokio::sync::watch::channel(Vec::new());
    tokio::spawn(async move {
        while let Ok(batch) = port.next_control().await {
            let mut finished = Vec::new();
            for item in &batch.items {
                match *item {
                    Notice::Request { id, .. } => {
                        let Ok(Some((request, _))) = port.host_request(id).await else {
                            let _ = port.host_answer(id, HostAnswer::Failed).await;
                            continue;
                        };
                        let answer = match request {
                            HostRequest::Prepare => HostAnswer::Commands {
                                startup: None,
                                login: String::new(),
                                trust_wait: false,
                            },
                            HostRequest::Route { .. } => HostAnswer::Route {
                                lineage: 0,
                                target: target(),
                                epoch: 0,
                            },
                            HostRequest::Verify { .. } => HostAnswer::Verified {
                                trusted: true,
                                changed: false,
                                notice: None,
                            },
                            HostRequest::Authenticate { .. } => HostAnswer::Password {
                                value: env::var("MOKE_SSH_IT_PASS").unwrap(),
                            },
                            HostRequest::Banner { .. } | HostRequest::Authenticated { .. } => {
                                HostAnswer::Done
                            }
                            _ => HostAnswer::Failed,
                        };
                        let _ = port.host_answer(id, answer).await;
                    }
                    Notice::Interrupt { id } => {
                        let _ = port.host_answer(id, HostAnswer::Failed).await;
                    }
                    Notice::Terminal { op, .. } => finished.push(op),
                    _ => {}
                }
            }
            if port.ack(batch.instance, batch.sequence).await != Ok(true) {
                break;
            }
            ends.send_modify(|v| v.extend(finished));
        }
    });
    ended
}

/// Stops the session and disposes it once its end was acknowledged.
async fn close(
    kernel: &Kernel,
    ended: &mut tokio::sync::watch::Receiver<Vec<OperationId>>,
    op: OperationId,
    session: &Session,
) {
    session.stop();
    ended.wait_for(|v| v.contains(&op)).await.unwrap();
    assert!(kernel.port.dispose(op).await.unwrap());
}

async fn open(kernel: &Kernel, serial: u64, forwards: Vec<u16>) -> (OperationId, Session) {
    let port = &kernel.port;
    let op = OperationId {
        instance: port.instance(),
        serial,
    };
    let spec = shell(serial, forwards);
    assert_eq!(
        port.open_ssh(op, kernel.ssh.clone(), spec).await.unwrap(),
        Admission::Accepted
    );
    let session = port.session(op).await.unwrap().unwrap();
    let mut after = 0;
    loop {
        let snapshot = session.next(after).await.unwrap();
        after = snapshot.through;
        if snapshot.established {
            return (op, session);
        }
    }
}

/// The first view whose entry for `target` is in `state`.
async fn shows(session: &Session, target: &Target, state: State) -> View {
    let mut after = 0;
    loop {
        let view = session.forwards(after).await;
        if view
            .entries
            .iter()
            .any(|e| e.target == *target && e.state == state)
        {
            return view;
        }
        assert!(!view.closed);
        after = view.revision;
    }
}

async fn started(
    session: &Session,
    request: u64,
    target: &Target,
    local: Option<u16>,
) -> (u64, u16) {
    assert_eq!(
        session.forward_start(request, target.clone(), local),
        Admission::Accepted
    );
    match session.forward_outcome(request).await {
        Some(Conclusion::Started {
            generation,
            local_port,
            ..
        }) => (generation, local_port),
        other => panic!("{other:?}"),
    }
}

/// A request whose upload ends first, answered to a clean end of input.
async fn get(local: u16) -> Vec<u8> {
    let mut stream = TcpStream::connect(("127.0.0.1", local)).await.unwrap();
    stream.write_all(b"GET / HTTP/1.0\r\n\r\n").await.unwrap();
    stream.shutdown().await.unwrap();
    let mut reply = Vec::new();
    stream.read_to_end(&mut reply).await.unwrap();
    reply
}

async fn refused(local: u16) -> bool {
    TcpStream::connect(("127.0.0.1", local)).await.is_err()
}

#[test]
#[ignore = "requires a local secure shell fixture"]
fn a_forward_serves_http_with_half_close_and_ends_with_the_session() {
    let kernel = Kernel::new();
    kernel.handle().block_on(async {
        tokio::time::timeout(Duration::from_secs(60), async {
            let mut ended = answer(kernel.port.clone());
            let (op, session) = open(&kernel, 1, Vec::new()).await;
            let target = tunnel();
            let (generation, local) = started(&session, 1, &target, None).await;
            assert!(get(local).await.starts_with(b"HTTP/1.0 200"));
            // A second start reuses the listener.
            assert_eq!(
                started(&session, 2, &target, None).await,
                (generation, local)
            );
            assert_eq!(session.forward_stop(3, target.clone()), Admission::Accepted);
            assert!(matches!(
                session.forward_outcome(3).await,
                Some(Conclusion::Removed { .. })
            ));
            assert!(refused(local).await);
            // The released port can be taken again at once.
            let (_, again) = started(&session, 4, &target, Some(local)).await;
            assert_eq!(again, local);
            assert!(get(local).await.starts_with(b"HTTP/1.0 200"));
            session.forward_close().await;
            assert!(refused(local).await);
            close(&kernel, &mut ended, op, &session).await;
            assert!(session.forwards(0).await.closed);
        })
        .await
        .unwrap();
    });
}

#[test]
#[ignore = "requires a local secure shell fixture"]
fn automatic_forwards_start_at_ready_and_fail_once_the_shell_ends() {
    let kernel = Kernel::new();
    kernel.handle().block_on(async {
        tokio::time::timeout(Duration::from_secs(60), async {
            let mut ended = answer(kernel.port.clone());
            let port = tunnel().port;
            let (op, session) = open(&kernel, 2, vec![port]).await;
            let target = Target {
                host: "localhost".into(),
                port,
            };
            let view = shows(&session, &target, State::Active).await;
            let local = view.entries[0].local_port;
            assert!(get(local).await.starts_with(b"HTTP/1.0 200"));
            let sent = session
                .turn(|d| d.input(Input::Bytes(b"exit\r".to_vec()), Source::User))
                .await
                .unwrap();
            assert_eq!(sent, InputResult::Accepted);
            shows(&session, &target, State::Failed).await;
            assert_eq!(
                session.forward_start(1, target.clone(), None),
                Admission::Accepted
            );
            assert!(matches!(
                session.forward_outcome(1).await,
                Some(Conclusion::Failed { .. })
            ));
            close(&kernel, &mut ended, op, &session).await;
        })
        .await
        .unwrap();
    });
}
