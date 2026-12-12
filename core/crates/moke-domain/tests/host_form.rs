// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

fn unhex(hex: &str) -> String {
    let bytes: Vec<u8> = (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
        .collect();
    String::from_utf8(bytes).unwrap()
}

fn cases(kind: &str) -> Vec<(String, String)> {
    include_str!("fixtures/host-form/rules.tsv")
        .lines()
        .filter_map(|l| l.strip_prefix(&format!("{kind}\t")))
        .map(|rest| {
            let (input, expected) = rest.split_once('\t').unwrap();
            (unhex(input), expected.to_owned())
        })
        .collect()
}

#[test]
fn ports_match_golden_cases() {
    for (kind, minimum) in [("port1", 1), ("port1024", 1024)] {
        let all = cases(kind);
        assert!(all.len() > 20);
        for (input, expected) in all {
            let actual = form_port(&input, minimum).map_or("-".to_owned(), |p| p.to_string());
            assert_eq!(actual, expected, "{kind} {input:?}");
        }
    }
}

#[test]
fn hosts_and_usernames_match_golden_cases() {
    for (input, expected) in cases("host") {
        assert_eq!(form_host(&input), expected == "T", "{input:?}");
    }
    for (input, expected) in cases("user") {
        assert_eq!(form_username(&input), expected == "T", "{input:?}");
    }
}

#[test]
fn forward_ports_match_golden_cases() {
    for (input, expected) in cases("fwd") {
        let (ports, invalid) = expected.split_once('|').unwrap();
        let parsed = parse_forward_ports(&input);
        let actual: Vec<String> = parsed.ports.iter().map(i32::to_string).collect();
        assert_eq!(actual.join(","), ports, "{input:?}");
        let invalid: Vec<String> = invalid
            .split('.')
            .filter(|t| !t.is_empty())
            .map(unhex)
            .collect();
        assert_eq!(parsed.invalid, invalid, "{input:?}");
    }
}

fn draft() -> HostDraft {
    HostDraft {
        telnet: false,
        host: "example.com".into(),
        port: "22".into(),
        username: "root".into(),
        auth: DraftAuth::Password,
        key_id: String::new(),
        authentication_chosen: false,
        saved_auth: DraftAuth::Password,
        saved_key_id: String::new(),
        saved_inline_key: false,
        use_mosh: false,
        jump_host_id: String::new(),
        network_id: String::new(),
        forward_ports: String::new(),
        hosts: LoadState::Ready,
        keys: LoadState::Ready,
        networks: LoadState::Ready,
        key_available: None,
        jump: None,
        network: None,
    }
}

#[test]
fn valid_draft_has_no_errors() {
    let check = check_host_draft(&draft());
    assert_eq!(check.errors, vec![None; HOST_DRAFT_FIELDS]);
    assert_eq!(check.port, Some(22));
}

#[test]
fn key_errors_follow_load_state_then_missing_then_required() {
    use HostDraftError::*;
    let key = |keys, key_id: &str, available| HostDraft {
        auth: DraftAuth::Key,
        authentication_chosen: true,
        key_id: key_id.into(),
        keys,
        key_available: available,
        ..draft()
    };
    assert_eq!(
        check_host_draft(&key(LoadState::Loading, "k", None)).errors[3],
        Some(KeysLoading)
    );
    assert_eq!(
        check_host_draft(&key(LoadState::Unreadable, "k", None)).errors[3],
        Some(KeysUnreadable)
    );
    assert_eq!(
        check_host_draft(&key(LoadState::Ready, "k", Some(false))).errors[3],
        Some(KeyMissing)
    );
    assert_eq!(
        check_host_draft(&key(LoadState::Ready, "", None)).errors[3],
        Some(KeyRequired)
    );
    assert_eq!(
        check_host_draft(&key(LoadState::Ready, "k", Some(true))).errors[3],
        None
    );
    // An untouched legacy inline key still satisfies key authentication.
    let legacy = HostDraft {
        authentication_chosen: false,
        saved_auth: DraftAuth::Key,
        saved_inline_key: true,
        ..key(LoadState::Ready, "", None)
    };
    let check = check_host_draft(&legacy);
    assert!(check.keep_legacy_inline);
    assert_eq!(check.errors[3], None);
}

#[test]
fn jump_host_shadows_network_and_reports_its_own_key() {
    use HostDraftError::*;
    let jump = DraftJump {
        telnet: false,
        chained: false,
        uses_key_store: true,
        key_usable: false,
    };
    let d = HostDraft {
        jump_host_id: "j".into(),
        network_id: "missing".into(),
        jump: Some(jump.clone()),
        ..draft()
    };
    let check = check_host_draft(&d);
    assert_eq!(check.errors[4], Some(JumpKeyMissing));
    assert_eq!(check.errors[5], None);
    let chained = HostDraft {
        jump: Some(DraftJump {
            chained: true,
            ..jump.clone()
        }),
        ..d.clone()
    };
    assert_eq!(check_host_draft(&chained).errors[4], Some(JumpChain));
    let telnet = HostDraft {
        jump: Some(DraftJump {
            telnet: true,
            ..jump
        }),
        ..d.clone()
    };
    assert_eq!(check_host_draft(&telnet).errors[4], Some(JumpMissing));
    assert_eq!(
        check_host_draft(&HostDraft {
            hosts: LoadState::Loading,
            ..d
        })
        .errors[4],
        Some(RouteLoading)
    );
}

#[test]
fn mosh_needs_a_udp_capable_network_and_telnet_skips_ssh_fields() {
    use HostDraftError::*;
    let proxy = DraftNetwork {
        kind: DraftNetworkKind::Proxy,
        carries_udp: false,
    };
    let d = HostDraft {
        use_mosh: true,
        network_id: "p".into(),
        network: Some(proxy),
        ..draft()
    };
    assert_eq!(check_host_draft(&d).errors[5], Some(MoshNeedsUdp));
    let telnet = HostDraft {
        telnet: true,
        username: String::new(),
        forward_ports: "abc".into(),
        ..d
    };
    let check = check_host_draft(&telnet);
    assert_eq!(check.errors[2], None);
    assert_eq!(check.errors[5], None);
    assert_eq!(check.errors[6], None);
    assert!(check.forward.invalid.is_empty());
}

#[test]
fn tailscale_ssh_needs_a_direct_tailnet_route_on_port_22() {
    use HostDraftError::*;
    let tailnet = DraftNetwork {
        kind: DraftNetworkKind::Tailscale,
        carries_udp: false,
    };
    let d = HostDraft {
        auth: DraftAuth::TailscaleSsh,
        network_id: "t".into(),
        network: Some(tailnet),
        ..draft()
    };
    assert_eq!(check_host_draft(&d).errors[3], None);
    assert_eq!(
        check_host_draft(&HostDraft {
            port: "2222".into(),
            ..d.clone()
        })
        .errors[3],
        Some(TailnetSshRoute)
    );
    assert_eq!(
        check_host_draft(&HostDraft { network: None, ..d }).errors[3],
        Some(TailnetSshRoute)
    );
}
