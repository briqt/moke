// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use std::collections::{HashMap, HashSet};

enum Blocked {
    InvalidNetwork(String),
    Loading,
    Unreadable(RouteCatalogKind),
    Missing(MissingReference, Option<String>),
}

impl From<Blocked> for RouteDecision {
    fn from(error: Blocked) -> Self {
        match error {
            Blocked::InvalidNetwork(id) => Self::InvalidNetwork { id },
            Blocked::Loading => Self::Loading,
            Blocked::Unreadable(catalog) => Self::Unreadable { catalog },
            Blocked::Missing(kind, target_host_id) => Self::Missing {
                kind,
                target_host_id,
            },
        }
    }
}

impl CatalogState {
    fn check(self, catalog: RouteCatalogKind) -> Result<(), Blocked> {
        match self {
            Self::Loading => Err(Blocked::Loading),
            Self::Unreadable => Err(Blocked::Unreadable(catalog)),
            Self::Ready => Ok(()),
        }
    }
}

pub fn stored_key_id(auth: &RouteAuth, telnet: bool) -> Option<&str> {
    match auth {
        RouteAuth::Key {
            id,
            inline_available,
        } if !telnet && !(blank(id) && *inline_available) => Some(id),
        _ => None,
    }
}

fn check_key(
    host: &RouteHost,
    state: CatalogState,
    keys: &[RouteKey],
    jump: bool,
) -> Result<(), Blocked> {
    let Some(id) = stored_key_id(&host.auth, host.telnet) else {
        return Ok(());
    };
    state.check(RouteCatalogKind::Keys)?;
    if !blank(id)
        && keys
            .iter()
            .find(|key| key.id == id)
            .is_some_and(|key| key.available)
    {
        return Ok(());
    }
    let kind = match (blank(id), jump) {
        (false, false) => MissingReference::Key,
        (false, true) => MissingReference::JumpKey,
        (true, false) => MissingReference::KeyUnset,
        (true, true) => MissingReference::JumpKeyUnset,
    };
    Err(Blocked::Missing(kind, jump.then(|| host.id.clone())))
}

fn effective_jump<'a>(
    host: &RouteHost,
    lookup: impl FnOnce(&str) -> Option<&'a RouteHost>,
) -> Result<Option<&'a RouteHost>, Blocked> {
    if blank(&host.jump_id) {
        return Ok(None);
    }
    let jump = lookup(&host.jump_id)
        .filter(|j| j.id != host.id && !j.telnet)
        .ok_or(Blocked::Missing(MissingReference::JumpHost, None))?;
    if !blank(&jump.jump_id) {
        return Err(Blocked::Missing(MissingReference::JumpChain, None));
    }
    Ok(Some(jump))
}

pub fn resolve_host_route(
    id: &str,
    host_state: CatalogState,
    hosts: &[RouteHost],
    network_state: CatalogState,
    networks: &[RouteNetwork],
    key_state: CatalogState,
    keys: &[RouteKey],
) -> RouteDecision {
    let resolve = || {
        host_state.check(RouteCatalogKind::Hosts)?;
        let host = hosts
            .iter()
            .find(|h| h.id == id)
            .ok_or(Blocked::Missing(MissingReference::Host, None))?;
        let jump = effective_jump(host, |id| hosts.iter().find(|h| h.id == id))?;
        let network_id = &jump.unwrap_or(host).network_id;
        let network = if blank(network_id) {
            None
        } else {
            network_state.check(RouteCatalogKind::Networks)?;
            Some(
                networks
                    .iter()
                    .find(|n| n.id == *network_id)
                    .ok_or(Blocked::Missing(MissingReference::Network, None))?,
            )
        };
        if let Some(n) = network
            && match &n.config {
                RouteNetworkConfig::InvalidControl => true,
                RouteNetworkConfig::Tailscale { control_url, .. } => {
                    control_url_has_private_parts(control_url)
                }
                RouteNetworkConfig::Proxy { .. } => false,
            }
        {
            return Err(Blocked::InvalidNetwork(n.id.clone()));
        }
        if let Some(j) = jump {
            check_key(j, key_state, keys, true)?;
        }
        check_key(host, key_state, keys, false)?;
        Ok::<_, Blocked>(EffectiveTarget {
            host: host.clone(),
            jump: jump.cloned(),
            network: network.cloned(),
        })
    };
    match resolve() {
        Ok(target) => RouteDecision::Ready { target },
        Err(blocked) => blocked.into(),
    }
}

pub fn count_network_users(
    network_id: &str,
    hosts: &[RouteHost],
    networks: &[RouteNetwork],
) -> i32 {
    if blank(network_id) || !networks.iter().any(|n| n.id == network_id) {
        return 0;
    }
    // Resolve duplicate IDs to the first stored entry, just like an individual lookup.
    let mut by_id = HashMap::with_capacity(hosts.len());
    for host in hosts {
        by_id.entry(host.id.as_str()).or_insert(host);
    }
    hosts
        .iter()
        .filter(|entry| {
            let host = by_id[entry.id.as_str()];
            effective_jump(host, |id| by_id.get(id).copied())
                .is_ok_and(|jump| jump.unwrap_or(host).network_id == network_id)
        })
        .count() as i32
}

pub fn count_key_users(id: &str, hosts: &[RouteHost]) -> i32 {
    if blank(id) {
        return 0;
    }
    let by_id: HashMap<_, _> = hosts.iter().map(|h| (&h.id, h)).collect();
    hosts
        .iter()
        .filter(|h| {
            let jump = by_id
                .get(&h.jump_id)
                .filter(|j| !blank(&h.jump_id) && h.id != j.id && !j.telnet && blank(&j.jump_id));
            stored_key_id(&h.auth, h.telnet) == Some(id)
                || jump.is_some_and(|j| stored_key_id(&j.auth, j.telnet) == Some(id))
        })
        .count() as i32
}

pub fn dangling_jump_rows(hosts: &[RouteHost]) -> Vec<u32> {
    let ids: HashSet<_> = hosts.iter().map(|h| &h.id).collect();
    hosts
        .iter()
        .enumerate()
        .filter(|(_, h)| !blank(&h.jump_id) && (h.jump_id == h.id || !ids.contains(&h.jump_id)))
        .map(|(i, _)| i as u32)
        .collect()
}

/// Bound to the actual endpoints and active authentication references, independent of display metadata.
pub fn same_connection_target(expected: &EffectiveTarget, current: &EffectiveTarget) -> bool {
    fn same_hop(a: &RouteHost, b: &RouteHost) -> bool {
        a.id == b.id && a.endpoint == b.endpoint && a.telnet == b.telnet && a.auth == b.auth
    }
    expected.host.use_mosh == current.host.use_mosh
        && same_hop(&expected.host, &current.host)
        && match (&expected.jump, &current.jump) {
            (None, None) => true,
            (Some(a), Some(b)) => same_hop(a, b),
            _ => false,
        }
        && expected.network == current.network
}

/// [same_connection_target], or nothing differs but that the tailnet was logged in to or out of since. That raises the
/// revision of the network and may lead to another account, where the same address can be another machine. So it is not
/// enough by itself, only for a use that is turned away from any server but the one it is meant for.
pub fn same_target_but_for_login(expected: &EffectiveTarget, current: &EffectiveTarget) -> bool {
    let mut current = current.clone();
    if let (Some(then), Some(now)) = (&expected.network, &mut current.network)
        && then.id == now.id
        && matches!(then.config, RouteNetworkConfig::Tailscale { .. })
        && then.config == now.config
    {
        now.revision = then.revision;
    }
    same_connection_target(expected, &current)
}
