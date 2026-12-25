// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};
use moke_ssh::HostKeys;

#[uniffi::remote(Record)]
pub struct RouteEndpoint {
    pub address: String,
    pub port: i32,
    pub username: String,
}

#[uniffi::remote(Enum)]
pub enum RouteAuth {
    Password,
    Key { id: String, inline_available: bool },
    TailscaleSsh,
}

#[uniffi::remote(Record)]
pub struct RouteHost {
    pub id: String,
    pub endpoint: RouteEndpoint,
    pub telnet: bool,
    pub use_mosh: bool,
    pub auth: RouteAuth,
    pub jump_id: String,
    pub network_id: String,
}

#[uniffi::remote(Enum)]
pub enum RouteNetworkConfig {
    InvalidControl,
    Proxy {
        proxy_type: String,
        host: String,
        port: i32,
    },
    Tailscale {
        control_url: String,
    },
}

#[uniffi::remote(Record)]
pub struct RouteNetwork {
    pub id: String,
    pub revision: i32,
    pub config: RouteNetworkConfig,
}

#[uniffi::remote(Record)]
pub struct RouteKey {
    pub id: String,
    pub available: bool,
}

#[uniffi::remote(Enum)]
pub enum CatalogState {
    Ready,
    Loading,
    Unreadable,
}

#[uniffi::remote(Enum)]
pub enum RouteCatalogKind {
    Hosts,
    Networks,
    Keys,
}

#[uniffi::remote(Enum)]
pub enum MissingReference {
    Host,
    JumpHost,
    JumpChain,
    Network,
    Key,
    JumpKey,
    KeyUnset,
    JumpKeyUnset,
}

#[uniffi::remote(Record)]
pub struct EffectiveTarget {
    pub host: RouteHost,
    pub jump: Option<RouteHost>,
    pub network: Option<RouteNetwork>,
}

#[uniffi::remote(Enum)]
pub enum RouteDecision {
    InvalidNetwork {
        id: String,
    },
    Ready {
        target: EffectiveTarget,
    },
    Loading,
    Unreadable {
        catalog: RouteCatalogKind,
    },
    Missing {
        kind: MissingReference,
        target_host_id: Option<String>,
    },
}

#[uniffi::remote(Record)]
pub struct TransferDestination {
    pub endpoint: RouteEndpoint,
    pub jump: Option<RouteEndpoint>,
    pub network_id: Option<String>,
    pub network_kind: Option<String>,
    pub network_revision: Option<i32>,
    pub proxy_type: Option<String>,
    pub proxy_host: Option<String>,
    pub proxy_port: Option<i32>,
    pub control_url: Option<String>,
}

#[uniffi::export]
pub fn resolve_host_route(
    id: String,
    host_state: CatalogState,
    hosts: Vec<RouteHost>,
    network_state: CatalogState,
    networks: Vec<RouteNetwork>,
    key_state: CatalogState,
    keys: Vec<RouteKey>,
) -> RouteDecision {
    domain::resolve_host_route(
        &id,
        host_state,
        &hosts,
        network_state,
        &networks,
        key_state,
        &keys,
    )
}

#[uniffi::export]
pub fn route_uses_key_store(auth: RouteAuth, telnet: bool) -> bool {
    domain::stored_key_id(&auth, telnet).is_some()
}

#[uniffi::export]
pub fn count_network_users(
    network_id: String,
    hosts: Vec<RouteHost>,
    networks: Vec<RouteNetwork>,
) -> i32 {
    domain::count_network_users(&network_id, &hosts, &networks)
}

#[uniffi::export]
pub fn count_key_users(key_id: String, hosts: Vec<RouteHost>) -> i32 {
    domain::count_key_users(&key_id, &hosts)
}

#[uniffi::export]
pub fn fingerprint_namespace(telnet: bool, jump_id: String, network_id: String) -> Option<String> {
    domain::fingerprint_namespace(telnet, &jump_id, &network_id)
}

#[uniffi::export]
pub fn fingerprint_key(host: String, port: i32, network_id: Option<String>) -> String {
    domain::fingerprint_key(&host, port, network_id.as_deref())
}

#[uniffi::export]
pub fn tmux_target_stamp(
    host: RouteHost,
    jump: Option<RouteHost>,
    network: Option<RouteNetwork>,
) -> String {
    domain::tmux_target_stamp(&host, jump.as_ref(), network.as_ref())
}

#[uniffi::export]
pub fn transfer_destination(
    endpoint: RouteEndpoint,
    jump: Option<RouteEndpoint>,
    network: Option<RouteNetwork>,
) -> TransferDestination {
    domain::transfer_destination(endpoint, jump, network.as_ref())
}

#[uniffi::export]
pub fn control_url_has_private_parts(url: String) -> bool {
    domain::control_url_has_private_parts(&url)
}

#[uniffi::export]
pub fn same_connection_target(expected: EffectiveTarget, current: EffectiveTarget) -> bool {
    domain::same_connection_target(&expected, &current)
}

/// Whether what `server` holds under `expected` may be used under `current`. A
/// login since is let pass only here, and only if the keys of all hops are
/// known: the page has to be given `server` too, and turns away from any other
/// before it logs in there.
#[uniffi::export]
pub fn same_target_but_for_login(
    expected: EffectiveTarget,
    current: EffectiveTarget,
    server: HostKeys,
) -> bool {
    if server.complete(current.jump.is_some()) {
        domain::same_target_but_for_login(&expected, &current)
    } else {
        domain::same_connection_target(&expected, &current)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_login_is_let_pass_only_for_known_servers() {
        let target = |revision| EffectiveTarget {
            host: RouteHost {
                id: "host".into(),
                endpoint: RouteEndpoint {
                    address: "host.example".into(),
                    port: 22,
                    username: "user".into(),
                },
                telnet: false,
                use_mosh: false,
                auth: RouteAuth::Password,
                jump_id: String::new(),
                network_id: "net".into(),
            },
            jump: None,
            network: Some(RouteNetwork {
                id: "net".into(),
                revision,
                config: RouteNetworkConfig::Tailscale {
                    control_url: "https://control.example".into(),
                },
            }),
        };
        let keys = |target: &str, jump: Option<&str>| HostKeys {
            target: target.into(),
            jump: jump.map(Into::into),
        };
        let passes = |server| same_target_but_for_login(target(1), target(2), server);
        assert!(passes(keys("SHA256:key", None)));
        assert!(!passes(keys("", None)));
        assert!(!passes(keys("SHA256:key", Some("SHA256:jump"))));
        assert!(same_target_but_for_login(
            target(2),
            target(2),
            keys("", None)
        ));
    }
}
