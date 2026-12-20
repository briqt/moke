// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#![cfg(feature = "vt")]

use moke_domain::{EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost};
use moke_kernel::{
    Kernel,
    control::*,
    forward::{Conclusion, Target},
    platform::{HostAnswer, HostRequest},
    rules::{InputResult, Source, Stage},
    session::{Input, Start, Text},
};
use moke_vt::Size;
use std::{env, time::Duration};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

include!("support/ssh.rs");

#[test]
#[ignore = "requires a local secure shell fixture"]
fn cancellation_then_a_fresh_unobserved_terminal_drains_through_exit() {
    let kernel = Kernel::new();
    kernel.handle().block_on(async {
        tokio::time::timeout(Duration::from_secs(90), async {
            let port = &kernel.port;
            for serial in [1, 2] {
                let op = OperationId {
                    instance: port.instance(),
                    serial,
                };
                assert_eq!(
                    port.open_ssh(op, kernel.ssh.clone(), spec(serial))
                        .await
                        .unwrap(),
                    Admission::Accepted
                );
                let session = port.session(op).await.unwrap().unwrap();
                let mut ready = false;
                let mut cancelled = false;
                let mut terminal = false;
                while !terminal {
                    let batch = port.next_control().await.unwrap();
                    for event in batch.items {
                        match event {
                            Notice::Request { id, source } => {
                                assert_eq!(source, serial);
                                let (request, _) = port.host_request(id).await.unwrap().unwrap();
                                let answer = match request {
                                    HostRequest::Prepare => HostAnswer::Commands {
                                        startup: None,
                                        login: String::new(),
                                        trust_wait: false,
                                    },
                                    HostRequest::Route { jump: false, .. } => HostAnswer::Route {
                                        lineage: 0,
                                        target: target(),
                                        epoch: 0,
                                    },
                                    HostRequest::Verify { jump: false, .. } => {
                                        HostAnswer::Verified {
                                            trusted: true,
                                            changed: false,
                                            notice: None,
                                        }
                                    }
                                    HostRequest::Authenticate { jump: false } if serial == 1 => {
                                        session.stop();
                                        cancelled = true;
                                        continue;
                                    }
                                    HostRequest::Authenticate { jump: false } => {
                                        HostAnswer::Password {
                                            value: env::var("MOKE_SSH_IT_PASS").unwrap(),
                                        }
                                    }
                                    HostRequest::Authenticated { .. } => HostAnswer::Done,
                                    _ => panic!("unexpected platform request"),
                                };
                                assert_eq!(
                                    port.host_answer(id, answer).await.unwrap(),
                                    Decision::Accepted
                                );
                            }
                            Notice::Interrupt { id } => {
                                assert_eq!(
                                    port.host_answer(id, HostAnswer::Failed).await.unwrap(),
                                    Decision::Rejected
                                );
                            }
                            Notice::Result {
                                op: id,
                                outcome: Outcome::Succeeded,
                            } if id == op => {
                                assert!(!ready && serial == 2);
                                ready = true;
                                let endpoint = env::var("MOKE_SSH_IT_TUNNEL").unwrap();
                                let (host, port) = endpoint.rsplit_once(':').unwrap();
                                let target = Target {
                                    host: host.into(),
                                    port: port.parse().unwrap(),
                                };
                                assert_eq!(
                                    session.forward_start(1, target, None),
                                    Admission::Accepted
                                );
                                let Some(Conclusion::Started { local_port, .. }) =
                                    session.forward_outcome(1).await
                                else {
                                    panic!("forward not started");
                                };
                                session.forward_forget(1);
                                let local = ("127.0.0.1", local_port);
                                let mut stream = TcpStream::connect(local).await.unwrap();
                                stream.write_all(b"GET / HTTP/1.0\r\n\r\n").await.unwrap();
                                stream.shutdown().await.unwrap();
                                let mut reply = Vec::new();
                                stream.read_to_end(&mut reply).await.unwrap();
                                assert!(reply.starts_with(b"HTTP/"));
                                session.forward_close().await;
                                assert!(TcpStream::connect(local).await.is_err());
                                let sent = session
                                    .turn(|d| {
                                        d.input(Input::Bytes(b"hello\r".to_vec()), Source::User)
                                    })
                                    .await
                                    .unwrap();
                                assert_eq!(sent, InputResult::Accepted);
                            }
                            Notice::Terminal { op: id, .. } if id == op => terminal = true,
                            _ => {}
                        }
                    }
                    assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
                }
                if serial == 1 {
                    assert!(cancelled && !ready);
                } else {
                    assert!(ready);
                    let end = session.next(0).await.unwrap();
                    assert_eq!(
                        (end.stage, end.exit, end.display_code),
                        (Stage::Ended, Some(23), 0)
                    );
                    let text = session
                        .turn(|d| d.terminal().transcript_text().unwrap())
                        .await
                        .unwrap();
                    assert!(
                        text.contains("answer=hello")
                            && text.contains("TAIL")
                            && text.trim_end().ends_with("finished")
                    );
                    session.stop();
                }
                assert!(port.dispose(op).await.unwrap());
            }
        })
        .await
        .unwrap();
    });
}
