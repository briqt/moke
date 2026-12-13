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
        let number = |i: usize| f[i].parse::<i64>().unwrap();
        let flag = |i: usize| f[i].parse::<bool>().unwrap();
        match f[0] {
            "download" => {
                let plan = |append| {
                    plan_download(
                        number(2),
                        append,
                        number(3),
                        number(4),
                        number(6),
                        number(7),
                        flag(8),
                    )
                };
                let mut result = plan(flag(5));
                let attempted = result.write == DownloadWrite::Append;
                assert_eq!(attempted, flag(10), "{line}");
                if attempted && !flag(9) {
                    result = plan(false);
                }
                assert_eq!(result.offset, number(11), "{line}");
                assert_eq!(
                    format!("{:?}", result.write).to_uppercase(),
                    f[12],
                    "{line}"
                );
            }
            "upload" => {
                let remote = (f[4] != "-").then(|| number(4));
                let result = plan_upload(number(1), number(2), number(3), remote, flag(5));
                assert_eq!(result.offset, number(6), "{line}");
                assert_eq!(result.rewind_from, f.get(8).map(|_| number(8)), "{line}");
                let write = match f[7] {
                    "EXCLUSIVE" => Some(UploadWrite::Exclusive),
                    "REPLACE" => Some(UploadWrite::Replace),
                    "RESUME" => Some(UploadWrite::Resume),
                    "CONFIRM" => None,
                    _ => panic!("{line}"),
                };
                assert_eq!(result.write, write, "{line}");
                if let Some(mode) = write {
                    assert_eq!(upload_write(result.offset, flag(5)), mode, "{line}");
                }
            }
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
