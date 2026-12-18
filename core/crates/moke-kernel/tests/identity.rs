// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;
use moke_kernel::identity::*;
use serde_json::Value;

#[test]
fn routing_has_distinct_comparisons() {
    let host = RouteHost {
        id: "h".into(),
        endpoint: RouteEndpoint {
            address: "Server".into(),
            port: 22,
            username: "user".into(),
        },
        network_id: "n".into(),
        telnet: false,
        use_mosh: false,
        auth: RouteAuth::Password,
        jump_id: String::new(),
    };
    let mut original = None;
    for row in
        include_str!("../../moke-domain/tests/fixtures/host-contract/identity-cases.jsonl").lines()
    {
        let v: Value = serde_json::from_str(row).unwrap();
        let raw = v["raw"].as_str().unwrap();
        let private = control_url_has_private_parts(raw);
        assert_eq!(private, v["private"].as_bool().unwrap_or(false));
        let net = RouteNetwork {
            id: "n".into(),
            revision: 1,
            config: RouteNetworkConfig::Tailscale {
                control_url: raw.into(),
                parts: v["host"].as_str().map(|name| RouteUriParts {
                    scheme: raw.split(':').next().unwrap().into(),
                    host: name.into(),
                    port: v["port"].as_i64().unwrap() as i32,
                    path: v["path"].as_str().unwrap().into(),
                    query: None,
                }),
            },
        };
        let target = EffectiveTarget {
            host: host.clone(),
            jump: None,
            network: Some(net.clone()),
        };
        let base = original.get_or_insert_with(|| target.clone());
        let dest = transfer_destination(host.endpoint.clone(), None, base.network.as_ref());
        let allowed =
            transfer_authorized(Some(&dest), false, host.endpoint.clone(), None, Some(&net));
        assert_eq!(allowed, v["destination"].as_bool().unwrap_or(false));
        let epoch = SessionNetworkEpoch(1);
        assert_eq!(current_route(base, epoch, &target, epoch), allowed);
        assert!(!current_route(base, epoch, &target, SessionNetworkEpoch(2)));
        if private {
            assert!(matches!(
                resolve_host_route(
                    "h",
                    CatalogState::Ready,
                    std::slice::from_ref(&host),
                    CatalogState::Ready,
                    &[net],
                    CatalogState::Ready,
                    &[]
                ),
                RouteDecision::InvalidNetwork { .. }
            ));
        } else {
            assert_eq!(
                tmux_target_stamp(&host, None, Some(&net))
                    == tmux_target_stamp(&host, None, base.network.as_ref()),
                v["stamp"].as_bool().unwrap()
            );
        }
    }
}

#[test]
fn stale_attempts_do_not_gain_authority() {
    let n = NetworkInstance {
        network_id: "n".into(),
        revision: NetworkRevision(1),
        generation: RuntimeGeneration(1),
    };
    for other in [
        NetworkInstance {
            network_id: "m".into(),
            ..n.clone()
        },
        NetworkInstance {
            revision: NetworkRevision(2),
            ..n.clone()
        },
        NetworkInstance {
            generation: RuntimeGeneration(2),
            ..n.clone()
        },
    ] {
        assert!(!n.owns_login(&other, LoginAttempt(1), Some(LoginAttempt(1))));
        assert!(!StopResult::Stopped.may_delete(&n, Some(&other)));
    }
    assert!(!n.owns_login(&n, LoginAttempt(1), Some(LoginAttempt(2))));
    for outcome in [StopResult::Busy, StopResult::Refused, StopResult::Unknown] {
        assert!(!outcome.may_delete(&n, Some(&n)));
    }
    let key = TransferKey {
        task_id: "t".into(),
        attempt: TransferAttempt(1),
    };
    let next = TransferKey {
        attempt: TransferAttempt(2),
        ..key.clone()
    };
    assert!(!key.can_write(Some(&next), PriorWrite::Stopped, true));
    for state in [PriorWrite::Unknown, PriorWrite::InFlight] {
        assert!(!next.can_write(Some(&next), state, true));
    }
    assert!(next.can_write(Some(&next), PriorWrite::Stopped, true));
}
