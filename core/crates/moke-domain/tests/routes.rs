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
fn a_key_that_was_never_chosen_is_told_from_one_that_is_gone() {
    use MissingReference::*;
    let key = |id: &str| RouteAuth::Key {
        id: id.into(),
        inline_available: false,
    };
    let missing = |auth: RouteAuth, jump: Option<RouteAuth>| {
        let mut hosts = vec![host("target")];
        hosts[0].auth = auth;
        if let Some(auth) = jump {
            hosts[0].jump_id = "jump".into();
            hosts.push(host("jump"));
            hosts[1].auth = auth;
        }
        let ready = CatalogState::Ready;
        match resolve_host_route("target", ready, &hosts, ready, &[], ready, &[]) {
            RouteDecision::Missing {
                kind,
                target_host_id,
            } => (kind, target_host_id),
            other => panic!("{other:?}"),
        }
    };
    assert_eq!(missing(key(""), None), (KeyUnset, None));
    assert_eq!(missing(key("gone"), None), (Key, None));
    let jump = || Some("jump".to_owned());
    assert_eq!(missing(key(""), Some(key(""))), (JumpKeyUnset, jump()));
    assert_eq!(missing(key(""), Some(key("gone"))), (JumpKey, jump()));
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
    let tailnet = |raw: &str| RouteNetwork {
        id: "net".into(),
        revision: 9,
        config: RouteNetworkConfig::Tailscale {
            control_url: raw.into(),
        },
    };
    let network = tailnet("HTTPS://Control.example:443/");
    let escaped = tailnet("HTTP://Control.example:80/a%2Fb?q=x#part");
    let invalid = tailnet(" not an absolute URI ");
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

/// Every login counts as a revision of the network. Nothing else may differ.
#[test]
fn a_login_is_the_only_difference_let_pass() {
    let tailnet = |revision, control: &str| RouteNetwork {
        id: "net".into(),
        revision,
        config: RouteNetworkConfig::Tailscale {
            control_url: control.into(),
        },
    };
    let proxy = |revision| RouteNetwork {
        id: "net".into(),
        revision,
        config: RouteNetworkConfig::Proxy {
            proxy_type: "SOCKS5".into(),
            host: "proxy.example".into(),
            port: 1080,
        },
    };
    let target = |network| EffectiveTarget {
        host: host("target"),
        jump: Some(host("jump")),
        network: Some(network),
    };
    let before = target(tailnet(1, "https://control.example"));
    let after = target(tailnet(3, "https://control.example"));
    assert!(!same_connection_target(&before, &after));
    assert!(same_target_but_for_login(&before, &after));
    assert!(same_target_but_for_login(&after, &before));

    let mut others = vec![
        target(tailnet(1, "https://other.example")),
        target(proxy(1)),
        EffectiveTarget {
            network: None,
            ..after.clone()
        },
        EffectiveTarget {
            jump: None,
            ..after.clone()
        },
    ];
    others[0].network.as_mut().unwrap().revision = 3;
    let changes: [fn(&mut EffectiveTarget); 8] = [
        |t| t.network.as_mut().unwrap().id = "another".into(),
        |t| t.host.endpoint.address = "another".into(),
        |t| t.host.endpoint.port = 22,
        |t| t.host.endpoint.username = "another".into(),
        |t| t.host.auth = RouteAuth::TailscaleSsh,
        |t| t.host.use_mosh = false,
        |t| t.jump.as_mut().unwrap().endpoint.port = 22,
        |t| t.jump.as_mut().unwrap().auth = RouteAuth::TailscaleSsh,
    ];
    for change in changes {
        let mut other = after.clone();
        change(&mut other);
        others.push(other);
    }
    for other in others {
        assert!(!same_target_but_for_login(&before, &other), "{other:?}");
    }
    // The revision of a proxy is a change of the proxy.
    assert!(!same_target_but_for_login(
        &target(proxy(1)),
        &target(proxy(2))
    ));
    assert!(same_target_but_for_login(
        &target(proxy(2)),
        &target(proxy(2))
    ));
}
