// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{
    RouteAuth, RouteEndpoint, RouteHost, RouteNetwork, RouteNetworkConfig, blank, whitespace,
};
use std::collections::HashMap;

pub fn preserve<T: Record>(old: &[Stored<T>], next: &mut [Stored<T>]) {
    let index: HashMap<_, _> = old.iter().map(|v| (v.record.id(), &v.extra)).collect();
    for row in next {
        if let Some(extra) = index.get(row.record.id()) {
            row.extra.clone_from(extra);
        }
    }
}

fn check_edit<T: Record>(
    rows: &[Stored<T>],
    id: &str,
    editing: bool,
) -> Result<Option<usize>, Error> {
    if blank(id) {
        return Err(Error::Invalid);
    }
    match (rows.iter().position(|v| v.record.id() == id), editing) {
        (None, true) => Err(Error::Missing),
        (Some(_), false) => Err(Error::Conflict),
        (index, _) => Ok(index),
    }
}
fn put<T: Record>(rows: &mut Vec<Stored<T>>, index: Option<usize>, mut next: Stored<T>) -> Value {
    let row = if let Some(i) = index {
        next.extra = std::mem::take(&mut rows[i].extra);
        rows[i] = next;
        &rows[i]
    } else {
        rows.push(next);
        rows.last().unwrap()
    };
    row.value()
}
fn auth_matches(a: &RestoreHost, b: &RestoreHost) -> bool {
    a.host_protocol == b.host_protocol
        && a.auth_type == b.auth_type
        && a.key_id == b.key_id
        && a.private_key_pem == b.private_key_pem
        && a.passphrase == b.passphrase
}
fn merge_credentials(
    base: &RestoreHost,
    draft: &mut RestoreHost,
    live: &RestoreHost,
) -> Result<(), Error> {
    if base.id != draft.id || base.host_protocol != live.host_protocol {
        return Err(Error::Conflict);
    }
    if auth_matches(base, draft) {
        draft.host_protocol = live.host_protocol;
        draft.auth_type = live.auth_type;
        draft.key_id.clone_from(&live.key_id);
        draft.private_key_pem.clone_from(&live.private_key_pem);
        draft.passphrase.clone_from(&live.passphrase);
    } else if !auth_matches(base, live) && !auth_matches(live, draft) {
        return Err(Error::Conflict);
    }
    if draft.password == base.password {
        draft.password.clone_from(&live.password)
    } else if live.password != base.password && draft.password != live.password {
        return Err(Error::Conflict);
    }
    if draft.host_protocol == RestoreHostProtocol::Telnet {
        draft.password.clear()
    }
    Ok(())
}
pub fn route_host(h: &RestoreHost) -> RouteHost {
    RouteHost {
        id: h.id.clone(),
        endpoint: RouteEndpoint {
            address: h.host.clone(),
            port: h.port,
            username: h.username.clone(),
        },
        telnet: h.host_protocol == RestoreHostProtocol::Telnet,
        use_mosh: h.use_mosh,
        auth: match h.auth_type {
            RestoreAuthType::Key => RouteAuth::Key {
                id: h.key_id.clone(),
                inline_available: blank(&h.key_id) && !blank(&h.private_key_pem),
            },
            RestoreAuthType::Password => RouteAuth::Password,
            RestoreAuthType::TailscaleSsh => RouteAuth::TailscaleSsh,
        },
        jump_id: h.jump_host_id.clone(),
        network_id: h.network_id.clone(),
    }
}
pub fn route_network(n: &RestoreNetwork) -> RouteNetwork {
    let config = match n.kind {
        RestoreNetworkKind::Proxy => RouteNetworkConfig::Proxy {
            proxy_type: n.proxy_type.code().to_owned(),
            host: n.proxy_host.clone(),
            port: n.proxy_port,
        },
        RestoreNetworkKind::Tailscale if crate::control_url_has_private_parts(&n.control_url) => {
            RouteNetworkConfig::InvalidControl
        }
        RestoreNetworkKind::Tailscale => RouteNetworkConfig::Tailscale {
            control_url: n.control_url.clone(),
        },
    };
    RouteNetwork {
        id: n.id.clone(),
        revision: n.revision,
        config,
    }
}
pub fn same_tmux_target(a: &RouteHost, b: &RouteHost) -> bool {
    a.id == b.id
        && a.endpoint == b.endpoint
        && a.jump_id == b.jump_id
        && (!blank(&a.jump_id) || a.network_id == b.network_id)
}
fn clear_memory(h: &mut RestoreHost) {
    h.tmux_target_stamp.clear();
    h.tmux_session_name.clear()
}
pub fn put_host(
    rows: &mut Vec<Stored<RestoreHost>>,
    mut next: Stored<RestoreHost>,
    editing: bool,
    base: Option<RestoreHost>,
) -> Result<Value, Error> {
    let draft = &mut next.record;
    let index = check_edit(rows, &draft.id, editing)?;
    if let Some(i) = index {
        let live = &rows[i].record;
        if let Some(base) = base {
            merge_credentials(&base, draft, live)?
        }
        draft.last_connected_at = live.last_connected_at;
        // The editor does not know of it.
        if draft.ssh_config.is_none() {
            draft.ssh_config.clone_from(&live.ssh_config);
        }
        if draft.persistence == RestoreSessionPersistence::Tmux
            && live.persistence == draft.persistence
            && same_tmux_target(&route_host(live), &route_host(draft))
        {
            draft.tmux_target_stamp.clone_from(&live.tmux_target_stamp);
            draft.tmux_session_name.clone_from(&live.tmux_session_name);
        } else {
            clear_memory(draft)
        }
    } else if draft.persistence != RestoreSessionPersistence::Tmux {
        clear_memory(draft)
    }
    Ok(put(rows, index, next))
}
pub fn forget(rows: &mut [Stored<RestoreHost>], network: &str) -> Result<(), Error> {
    if blank(network) {
        return Err(Error::Invalid);
    }
    let direct: std::collections::HashSet<_> = rows
        .iter()
        .map(|r| &r.record)
        .filter(|h| blank(&h.jump_host_id) && h.network_id == network)
        .map(|h| h.id.clone())
        .collect();
    for row in rows {
        let h = &mut row.record;
        if direct.contains(&h.id) || (!blank(&h.jump_host_id) && direct.contains(&h.jump_host_id)) {
            clear_memory(h)
        }
    }
    Ok(())
}

/// A name the way names are compared: without outer blanks and case.
pub(crate) fn folded(name: &str) -> impl Iterator<Item = char> {
    fn fold(c: char) -> char {
        let mut upper = c.to_uppercase();
        let first = upper.next().unwrap_or(c);
        let single = if upper.next().is_none() { first } else { c };
        single.to_lowercase().next().unwrap_or(single)
    }
    name.trim_matches(whitespace).chars().map(fold)
}
pub(super) fn same_name(a: &str, b: &str) -> bool {
    folded(a).eq(folded(b))
}
pub fn put_network(
    rows: &mut Vec<Stored<RestoreNetwork>>,
    mut next: Stored<RestoreNetwork>,
    editing: bool,
) -> Result<Value, Error> {
    let draft = &mut next.record;
    let index = check_edit(rows, &draft.id, editing)?;
    draft.name = draft.name.trim_matches(whitespace).to_owned();
    let old = index.map(|i| &rows[i].record);
    if draft.name.is_empty() || old.is_some_and(|n| n.kind != draft.kind) {
        return Err(Error::Invalid);
    }
    let peers = rows
        .iter()
        .map(|r| &r.record)
        .filter(|n| n.kind == draft.kind && n.id != draft.id);
    if peers.clone().any(|n| same_name(&n.name, &draft.name)) {
        return Err(Error::DuplicateName);
    }
    if old.is_none() && draft.kind == RestoreNetworkKind::Tailscale && peers.count() >= 8 {
        return Err(Error::TailnetLimit);
    }
    draft.revision = match old {
        None => 1,
        Some(n) => {
            let changed = n.kind == RestoreNetworkKind::Proxy
                && (n.proxy_type != draft.proxy_type
                    || n.proxy_host != draft.proxy_host
                    || n.proxy_port != draft.proxy_port
                    || n.username != draft.username
                    || n.password != draft.password
                    || n.extra_ca_pem != draft.extra_ca_pem);
            n.revision
                .checked_add(i32::from(changed))
                .ok_or(Error::Invalid)?
        }
    };
    Ok(put(rows, index, next))
}
pub fn put_key(
    rows: &mut Vec<Stored<RestoreKey>>,
    mut next: Stored<RestoreKey>,
    editing: bool,
    base: Option<RestoreKey>,
) -> Result<Value, Error> {
    let draft = &mut next.record;
    let index = check_edit(rows, &draft.id, editing)?;
    if let Some(i) = index {
        let old = &rows[i].record;
        if let Some(base) = base {
            if base.id != draft.id {
                return Err(Error::Conflict);
            }
            let mut renamed = base.clone();
            renamed.name.clone_from(&draft.name);
            if renamed == *draft {
                let name = std::mem::take(&mut draft.name);
                draft.clone_from(old);
                draft.name = name
            } else if old.private_key_pem != base.private_key_pem
                || old.passphrase != base.passphrase
            {
                return Err(Error::Conflict);
            }
        }
        draft.created_at = old.created_at;
    }
    draft.name = draft.name.trim_matches(whitespace).to_owned();
    if draft.name.is_empty() || blank(&draft.private_key_pem) {
        return Err(Error::Invalid);
    }
    if rows
        .iter()
        .any(|r| r.record.id != draft.id && same_name(&r.record.name, &draft.name))
    {
        return Err(Error::DuplicateName);
    }
    Ok(put(rows, index, next))
}

/// Where backups go unless the user names another directory.
pub const BACKUP_DIRECTORY: &str = "/moke-terminal/";
/// The same up to 0.3.0-rc.1. An entry that names it, or none, means the default.
pub const EARLIER_BACKUP_DIRECTORY: &str = "/moke/";

pub fn config(bytes: &[u8]) -> Result<Object, Error> {
    let Value::Object(mut map) = parse(bytes)? else {
        return Err(Error::Invalid);
    };
    for name in ["url", "username", "password", "directory", "syncPassword"] {
        let mut s = text(&mut map, name);
        if name == "directory" && (s.is_empty() || s == EARLIER_BACKUP_DIRECTORY) {
            s = BACKUP_DIRECTORY.to_owned();
        }
        if name == "url" && blank(&s) {
            return Err(Error::Invalid);
        }
        map.insert(name.into(), s.into());
    }
    if let Some(at) = integer(map.remove("lastBackupMillis")).filter(|v| *v > 0) {
        map.insert("lastBackupMillis".into(), at.into());
    }
    Ok(map)
}
pub fn sync_edit(old: Option<Object>, mut draft: Object, at: Option<i64>) -> Option<Object> {
    let same = old.as_ref().is_some_and(|o| {
        ["url", "username", "directory"]
            .iter()
            .all(|k| o.get(*k) == draft.get(*k))
    });
    if let Some(time) = at {
        if !same {
            return None;
        }
        let mut next = old?;
        next.insert("lastBackupMillis".into(), time.into());
        return Some(next);
    }
    draft.remove("lastBackupMillis");
    if let Some(mut saved) = old {
        if !same {
            saved.remove("lastBackupMillis");
        }
        saved.extend(draft);
        Some(saved)
    } else {
        Some(draft)
    }
}
