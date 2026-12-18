// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#![cfg(feature = "vt")]

use moke_domain::{EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost};
use moke_kernel::{
    Kernel,
    control::*,
    platform::{SshAnswer, SshRequest},
    rules::{InputResult, Source, Stage},
    session::{Input, Start, Text},
};
use moke_vt::Size;
use std::{env, time::Duration};

fn target() -> EffectiveTarget {
    let addr = env::var("MOKE_SSH_IT").unwrap();
    let (host, port) = addr.rsplit_once(':').unwrap();
    EffectiveTarget {
        host: RouteHost {
            id: "a".into(),
            endpoint: RouteEndpoint {
                address: host.into(),
                port: port.parse().unwrap(),
                username: env::var("MOKE_SSH_IT_USER").unwrap(),
            },
            telnet: false,
            use_mosh: false,
            auth: RouteAuth::Password,
            jump_id: String::new(),
            network_id: String::new(),
        },
        jump: None,
        network: None,
    }
}

fn spec(serial: u64) -> Start {
    Start{id:serial.to_string(),target:target(),epoch:0,startup:Some(
        r#"head -c 3145728 /dev/zero | tr '\000' x; printf '\r\n'; read value; printf 'answer=%s\r\nTAIL\r\n' "$value"; exit 23"#.into()),
        observer:None,observe_default:false,suppress_login:false,
        text:Text{connecting:"connecting".into(),failed:"failed".into(),errors:Default::default(),normal:"finished".into(),interrupted:"interrupted".into(),disconnected:"lost".into(),command_exit:String::new()},
        size:Size{cols:80,rows:24,cell_width:8,cell_height:16},cursor:0,palette:None}
}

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
                                let (request, _) = port.ssh_request(id).await.unwrap().unwrap();
                                let answer = match request {
                                    SshRequest::Prepare => SshAnswer::Commands {
                                        startup: None,
                                        login: String::new(),
                                        trust_wait: false,
                                    },
                                    SshRequest::Route { jump: false } => SshAnswer::Route {
                                        target: target(),
                                        epoch: 0,
                                    },
                                    SshRequest::Verify { jump: false, .. } => SshAnswer::Verified {
                                        trusted: true,
                                        changed: false,
                                        notice: None,
                                    },
                                    SshRequest::Authenticate { jump: false } if serial == 1 => {
                                        session.stop();
                                        cancelled = true;
                                        continue;
                                    }
                                    SshRequest::Authenticate { jump: false } => {
                                        SshAnswer::Password {
                                            value: env::var("MOKE_SSH_IT_PASS").unwrap(),
                                        }
                                    }
                                    SshRequest::Authenticated => SshAnswer::Done,
                                    _ => panic!("unexpected platform request"),
                                };
                                assert_eq!(
                                    port.ssh_answer(id, answer).await.unwrap(),
                                    Decision::Accepted
                                );
                            }
                            Notice::Interrupt { id } => {
                                assert_eq!(
                                    port.ssh_answer(id, SshAnswer::Failed).await.unwrap(),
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
                                let lease = session
                                    .forward(host.to_owned(), port.parse().unwrap())
                                    .await
                                    .unwrap();
                                let stream = lease.open().await.unwrap();
                                stream.write(b"GET / HTTP/1.0\r\n\r\n").await.unwrap();
                                stream.shutdown_write().await.unwrap();
                                let mut reply = Vec::new();
                                while let moke_ssh::ChannelRead::Data(data) =
                                    stream.read(32768).await.unwrap()
                                {
                                    reply.extend(data);
                                }
                                assert!(reply.starts_with(b"HTTP/"));
                                stream.finish();
                                lease.stop();
                                lease.ended().await;
                                assert!(lease.open().await.is_err());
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
