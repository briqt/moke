// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

fn authorized(case: &str) -> bool {
    let mut endpoint = RouteEndpoint {
        address: String::new(),
        port: 22,
        username: String::new(),
    };
    let mut jump = Some(RouteEndpoint {
        port: 23,
        ..endpoint.clone()
    });
    let mut network = RouteNetwork {
        id: "n".into(),
        revision: 1,
        config: RouteNetworkConfig::Proxy {
            proxy_type: "SOCKS5".into(),
            host: String::new(),
            port: 1080,
        },
    };
    let mut saved = Some(transfer_destination(
        endpoint.clone(),
        jump.clone(),
        Some(&network),
    ));
    match case {
        "port" => endpoint.port = 24,
        "jump" => jump = None,
        "missing" => saved = None,
        "revision" => network.revision = 2,
        "invalid" => network.config = RouteNetworkConfig::InvalidControl,
        "same" | "telnet" => (),
        _ => panic!("{case}"),
    }
    transfer_authorized(
        saved.as_ref(),
        case == "telnet",
        endpoint,
        jump,
        Some(&network),
    )
}

#[test]
fn transfer_contract() {
    let mut tasks = Vec::new();
    let mut retained = Vec::new();
    for line in include_str!("fixtures/transfer/transfer.tsv")
        .lines()
        .skip(1)
    {
        let f: Vec<_> = line.split('\t').collect();
        let flag = |i: usize| f[i].parse::<bool>().unwrap();
        match f[0] {
            // Historical decisions are retained for comparison only.
            "download" | "upload" => continue,
            "checkpoint" => {
                if flag(3) {
                    assert_eq!(f[4], "FAILED");
                    retained.push(StoredDownload {
                        index: tasks.len() as u32,
                        interrupted: f[5] == "interrupted",
                    });
                }
                tasks.push(CheckpointTask {
                    download: f[1] == "DOWNLOAD",
                    state: match f[2] {
                        "QUEUED" => CheckpointState::Queued,
                        "RUNNING" => CheckpointState::Running,
                        "DONE" => CheckpointState::Done,
                        "CANCELLED" => CheckpointState::Cancelled,
                        "FAILED" => CheckpointState::Failed,
                        _ => panic!("{line}"),
                    },
                });
            }
            "authorize" => assert_eq!(authorized(f[1]), flag(2), "{line}"),
            _ => panic!("{line}"),
        }
    }
    assert_eq!(transfer_checkpoints(&tasks), retained);
}

#[test]
fn checked_plans_require_identity_before_sampling() {
    for line in include_str!("fixtures/transfer/verified.tsv")
        .lines()
        .skip(1)
    {
        let f: Vec<_> = line.split('\t').collect();
        let n = |i: usize| f[i].parse::<i64>().ok().filter(|v| *v >= 0);
        let source = TransferSource {
            path: "file".into(),
            size: n(3),
            modified: n(5),
            uid: Some(0),
            gid: Some(0),
        };
        let input = TransferInput {
            upload: f[0] == "upload",
            done: n(1).unwrap(),
            expected: n(2),
            saved: Some(TransferSource {
                size: n(2),
                ..source.clone()
            }),
            source,
            target_exists: f[4] != "absent",
            target_size: n(4),
            replace_confirmed: f[6] == "true",
            append_supported: true,
        };
        let result = plan_transfer(input.clone());
        assert_eq!(format!("{:?}", result.action), f[7], "{line}");
        if result.offset > 0 {
            assert_eq!(result.sample_size as i64, result.offset.min(65536));
            for field in 0..5 {
                let mut changed = input.clone();
                match field {
                    0 => changed.saved = None,
                    1 => changed.source.modified = Some(1),
                    2 => changed.source.uid = None,
                    3 => changed.source.gid = Some(1),
                    _ => changed.source.path = "different".into(),
                }
                assert_eq!(plan_transfer(changed).action, TransferAction::Confirm);
            }
        }
    }
}

#[test]
fn completion_requires_eof_closed_streams_and_consistent_lengths() {
    use TransferResult::*;
    let f = TransferFacts {
        start: 0,
        pos: 60,
        expected: Some(100),
        source_size: None,
        target_size: None,
        eof: true,
        closed: true,
        stop: None,
        failure: None,
        effect: TransferEffect::PossiblyPartial,
    };
    assert_eq!(
        finish_transfer(f),
        LengthMismatch {
            expected: 100,
            actual: 60
        }
    );
    assert_eq!(
        finish_transfer(TransferFacts {
            pos: 0,
            expected: None,
            ..f
        }),
        Unverifiable
    );
    for size in [0, 60, i64::MAX] {
        let done = TransferFacts {
            pos: size,
            expected: Some(size),
            target_size: Some(size),
            ..f
        };
        assert_eq!(finish_transfer(done), Completed { pos: size });
        assert_eq!(
            finish_transfer(TransferFacts {
                expected: None,
                ..done
            }),
            Completed { pos: size }
        );
        assert!(matches!(
            finish_transfer(TransferFacts {
                closed: false,
                ..done
            }),
            Failed {
                stage: TransferStage::Close,
                ..
            }
        ));
        assert!(matches!(
            finish_transfer(TransferFacts { eof: false, ..done }),
            Failed {
                stage: TransferStage::Read,
                ..
            }
        ));
        for facts in [
            TransferFacts {
                source_size: Some(101),
                ..done
            },
            TransferFacts {
                target_size: Some(101),
                ..done
            },
        ] {
            assert_eq!(
                finish_transfer(facts),
                LengthMismatch {
                    expected: size,
                    actual: 101
                }
            );
        }
    }
    assert_eq!(
        finish_transfer(TransferFacts { pos: i64::MIN, ..f }),
        Unverifiable
    );
    assert_eq!(
        finish_transfer(TransferFacts {
            stop: Some(TransferStop::Cancelled),
            ..f
        }),
        Cancelled
    );
    assert_eq!(
        finish_transfer(TransferFacts {
            stop: Some(TransferStop::Interrupted),
            ..f
        }),
        Interrupted
    );
}
