// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

fn host(id: &str) -> RouteHost {
    RouteHost {
        id: id.into(),
        endpoint: RouteEndpoint {
            address: " FE80::AB%Lan ".into(),
            port: 2222,
            username: "u😀".into(),
        },
        telnet: false,
        use_mosh: true,
        auth: RouteAuth::Password,
        jump_id: String::new(),
        network_id: String::new(),
    }
}

#[test]
fn direct_identity_preserves_each_consumers_spelling() {
    let target = host("target");
    assert_eq!(
        transfer_destination(target.endpoint.clone(), None, None).endpoint,
        target.endpoint
    );
    assert_eq!(fingerprint_namespace(true, "", "net"), None);
    assert_eq!(fingerprint_namespace(false, "jump", "net"), None);
    assert_eq!(
        fingerprint_namespace(false, "", "net").as_deref(),
        Some("net")
    );
}

#[test]
fn first_hop_network_precedes_key_checks() {
    let mut target = host("target");
    target.jump_id = "jump".into();
    target.network_id = "unused".into();
    target.auth = RouteAuth::Key {
        id: "k".into(),
        inline_available: false,
    };
    let mut jump = host("jump");
    jump.auth = target.auth.clone();
    jump.network_id = "active".into();
    let hosts = [target, jump];
    let network = RouteNetwork {
        id: "active".into(),
        revision: 7,
        config: RouteNetworkConfig::Proxy {
            proxy_type: "SOCKS5".into(),
            host: "proxy.example".into(),
            port: 1080,
        },
    };
    let resolve = |state, networks: &[RouteNetwork], keys: &[RouteKey]| {
        resolve_host_route(
            "target",
            CatalogState::Ready,
            &hosts,
            state,
            networks,
            CatalogState::Ready,
            keys,
        )
    };
    assert_eq!(
        resolve(CatalogState::Unreadable, &[], &[]),
        RouteDecision::Unreadable {
            catalog: RouteCatalogKind::Networks
        }
    );
    let networks = [network];
    assert_eq!(
        resolve(CatalogState::Ready, &networks, &[]),
        RouteDecision::Missing {
            kind: MissingReference::JumpKey,
            target_host_id: Some("jump".into())
        }
    );
    assert_eq!(
        resolve(
            CatalogState::Ready,
            &networks,
            &[RouteKey {
                id: "k".into(),
                available: true
            }]
        ),
        RouteDecision::Ready {
            target: EffectiveTarget {
                host: hosts[0].clone(),
                jump: Some(hosts[1].clone()),
                network: Some(networks[0].clone())
            }
        }
    );
    assert_eq!(count_network_users("active", &hosts, &networks), 2);
}

#[test]
fn inline_key_does_not_require_an_available_key_store() {
    let mut target = host("target");
    target.auth = RouteAuth::Key {
        id: "\u{a0}".into(),
        inline_available: true,
    };
    let result = resolve_host_route(
        "target",
        CatalogState::Ready,
        std::slice::from_ref(&target),
        CatalogState::Unreadable,
        &[],
        CatalogState::Loading,
        &[],
    );
    assert!(matches!(result, RouteDecision::Ready { .. }));
    target.auth = RouteAuth::Key {
        id: String::new(),
        inline_available: false,
    };
    assert_eq!(
        resolve_host_route(
            "target",
            CatalogState::Ready,
            &[target],
            CatalogState::Loading,
            &[],
            CatalogState::Loading,
            &[]
        ),
        RouteDecision::Loading
    );
}

#[test]
fn persisted_identity_vectors() {
    let target = host("target");
    let mut routed = target.clone();
    routed.jump_id = "jump".into();
    routed.network_id = "unused".into();
    let mut jump = host("jump");
    jump.endpoint = RouteEndpoint {
        address: "JUMP.example".into(),
        username: "j".into(),
        port: 22,
    };
    jump.network_id = "net".into();
    let tailnet = |raw: &str, parts| RouteNetwork {
        id: "net".into(),
        revision: 9,
        config: RouteNetworkConfig::Tailscale {
            control_url: raw.into(),
            parts,
        },
    };
    let parts = RouteUriParts {
        scheme: "HTTPS".into(),
        host: "Control.example".into(),
        port: 443,
        path: "/".into(),
        query: None,
    };
    let network = tailnet("HTTPS://Control.example:443/", Some(parts.clone()));
    let escaped = tailnet(
        "HTTP://Control.example:80/a%2Fb?q=x#part",
        Some(RouteUriParts {
            scheme: "HTTP".into(),
            port: 80,
            path: "/a%2Fb".into(),
            query: Some("q=x".into()),
            ..parts
        }),
    );
    let invalid = tailnet(" not an absolute URI ", None);
    let proxy = RouteNetwork {
        config: RouteNetworkConfig::Proxy {
            proxy_type: "SOCKS5".into(),
            host: "Proxy.example".into(),
            port: 1080,
        },
        ..network.clone()
    };
    let telnet = RouteHost {
        telnet: true,
        ..target.clone()
    };
    let cases = [
        (&target, None, None),
        (&routed, Some(&jump), Some(&network)),
        (&routed, None, None),
        (&routed, Some(&jump), None),
        (&telnet, None, None),
        (&routed, Some(&jump), Some(&proxy)),
        (&routed, Some(&jump), Some(&escaped)),
        (&routed, Some(&jump), Some(&invalid)),
    ];
    let stamps = cases.map(|(h, j, n)| tmux_target_stamp(h, j, n));
    assert_eq!(
        stamps.join("\n"),
        include_str!("fixtures/host-contract/tmux-stamps.txt").trim_end()
    );
    let keys = [&target, &routed, &jump].map(|h| {
        let namespace = fingerprint_namespace(h.telnet, &h.jump_id, &h.network_id);
        fingerprint_key(&h.endpoint.address, h.endpoint.port, namespace.as_deref())
    });
    assert_eq!(
        keys.join("\n"),
        include_str!("fixtures/host-contract/trust-keys.txt").trim_end()
    );
}

#[test]
fn unsafe_control_address_is_refused_before_checking_keys() {
    let mut target = host("target");
    target.auth = RouteAuth::Key {
        id: "deleted".into(),
        inline_available: false,
    };
    target.network_id = "net".into();
    let network = RouteNetwork {
        id: target.network_id.clone(),
        revision: 1,
        config: RouteNetworkConfig::Tailscale {
            control_url: "https://name@control.example/".into(),
            parts: None,
        },
    };
    let decision = resolve_host_route(
        "target",
        CatalogState::Ready,
        &[target],
        CatalogState::Ready,
        &[network],
        CatalogState::Unreadable,
        &[],
    );
    assert_eq!(decision, RouteDecision::InvalidNetwork { id: "net".into() });
}
