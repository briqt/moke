// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{blank, dangling_jump_rows, whitespace};

/// A selection refers back to the immutable source snapshot. It contains no key material.
pub struct Selection {
    pub host: String,
    pub key: Option<String>,
}

pub struct KeyDescription {
    pub comment: String,
    pub public_key: String,
    pub fingerprint: String,
    pub algorithm: String,
}

pub fn display_name(h: &RestoreHost) -> String {
    if !blank(&h.label) {
        h.label.clone()
    } else if h.host_protocol == RestoreHostProtocol::Telnet || blank(&h.username) {
        h.host.clone()
    } else if blank(&h.host) {
        h.username.clone()
    } else {
        format!("{}@{}", h.username, h.host)
    }
}

fn matches(key: &RestoreKey, normalized: &str, pass: &str) -> bool {
    pem(&key.private_key_pem) == normalized && key.passphrase == pass
}

/// Select once, preferring the first existing record for the same material.
/// Parsing is supplied by the caller running on the bounded worker.
pub fn select_keys(
    hosts: &[Stored<RestoreHost>],
    keys: &mut Vec<Stored<RestoreKey>>,
    now: i64,
    id: KeyId,
    mut inspect: impl FnMut(&str, &str) -> KeyDescription,
    mut public: impl FnMut(&str, &str, &str) -> String,
) -> (Vec<Selection>, Vec<String>) {
    let mut selected = Vec::new();
    let mut conflicts = Vec::new();
    for h in hosts.iter().map(|v| &v.record) {
        if h.private_key_pem.is_empty() && h.passphrase.is_empty() {
            continue;
        }
        let normalized = pem(&h.private_key_pem);
        let target = if normalized.is_empty() {
            None
        } else if let Some(row) = keys
            .iter()
            .find(|row| matches(&row.record, &normalized, &h.passphrase))
        {
            Some(row.record.id.clone())
        } else {
            let target = id(&normalized, &h.passphrase);
            if keys.iter().any(|row| row.record.id == target) {
                conflicts.push(h.id.clone());
                continue;
            }
            let info = inspect(&normalized, &h.passphrase);
            let display = display_name(h);
            let base = [&info.comment, &display, &info.algorithm]
                .into_iter()
                .map(|s| s.trim_matches(whitespace))
                .find(|s| !s.is_empty())
                .unwrap_or("SSH");
            let mut name = base.to_owned();
            let mut n = 2;
            while keys
                .iter()
                .any(|k| super::edits::same_name(&k.record.name, &name))
            {
                name = format!("{base} ({n})");
                n += 1;
            }
            let public_key = if info.public_key.is_empty() {
                String::new()
            } else {
                public(&info.public_key, &info.comment, &name)
            };
            keys.push(Stored {
                record: RestoreKey {
                    id: target.clone(),
                    name,
                    private_key_pem: normalized,
                    passphrase: h.passphrase.clone(),
                    public_key,
                    fingerprint: info.fingerprint,
                    algorithm_label: info.algorithm,
                    created_at: now,
                },
                extra: Object::new(),
            });
            Some(target)
        };
        selected.push(Selection {
            host: h.id.clone(),
            key: target,
        });
    }
    (selected, conflicts)
}

/// Recheck only the chosen pairs. An unrelated edit must not select a new destination.
pub fn link_keys(
    original: &[Stored<RestoreHost>],
    hosts: &mut [Stored<RestoreHost>],
    keys: &[Stored<RestoreKey>],
    selected: &[Selection],
) -> Vec<String> {
    let mut conflicts = Vec::new();
    for choice in selected {
        let id = &choice.host;
        let old = original
            .iter()
            .find(|r| &r.record.id == id)
            .map(|r| &r.record);
        let live = hosts
            .iter_mut()
            .find(|r| &r.record.id == id)
            .map(|r| &mut r.record);
        let (Some(old), Some(live)) = (old, live) else {
            conflicts.push(id.clone());
            continue;
        };
        let source = pem(&old.private_key_pem);
        if pem(&live.private_key_pem) != source
            || live.passphrase != old.passphrase
            || choice.key.as_ref().is_some_and(|target| {
                !keys.iter().any(|row| {
                    &row.record.id == target && matches(&row.record, &source, &old.passphrase)
                })
            })
        {
            conflicts.push(id.clone());
            continue;
        }
        if let Some(key) = &choice.key {
            live.key_id.clone_from(key);
        }
        live.private_key_pem.clear();
        live.passphrase.clear();
    }
    conflicts
}

fn legacy_login(command: &str) -> bool {
    let space = |c: char| c.is_ascii_whitespace() || c == '\u{b}';
    let mut fields = command.split(space).filter(|s| !s.is_empty());
    if fields.next() != Some("tmux")
        || fields.next() != Some("attach-session")
        || fields.next() != Some("-t")
    {
        return false;
    }
    let Some(value) = fields.next() else {
        return false;
    };
    let value = value.strip_prefix(['\'', '"']).unwrap_or(value);
    let value = value.strip_suffix(['\'', '"']).unwrap_or(value);
    fields.next().is_none()
        && value
            .strip_prefix('$')
            .is_some_and(|id| !id.is_empty() && id.bytes().all(|b| b.is_ascii_digit()))
}

/// The stored list, read the way its writer meant it.
///
/// Until `networkId` was added, a host whose jump host was gone connected directly. Since then it
/// is refused, and every write puts that field on every record. So a missing jump host may be
/// dropped only from a record without the field. In any other the reference stays, whatever else
/// was lost: dropping it could lead to another machine at the same address.
///
/// Such a record stays without the field here, unlike the ones that are written, so that
/// maintenance finds it has something to write.
pub fn host_document(raw: &[u8], key_id: KeyId, new_id: NewId) -> Result<Vec<u8>, Error> {
    let mut hosts = rows::<RestoreHost>(raw, key_id, new_id)?;
    let profiles = hosts
        .iter()
        .map(|h| route_host(&h.record))
        .collect::<Vec<_>>();
    let mut direct = dangling_jump_rows(&profiles);
    if !direct.is_empty() {
        let stored = parse(raw)?;
        direct.retain(|index| stored[*index as usize].get("networkId").is_none());
    }
    for index in &direct {
        hosts[*index as usize].record.jump_host_id.clear();
    }
    let mut document = Value::Array(hosts.iter().map(Stored::value).collect());
    for index in direct {
        if let Some(fields) = document[index as usize].as_object_mut() {
            fields.remove("networkId");
        }
    }
    Ok(document.to_string().into_bytes())
}

pub fn maintain_hosts(hosts: &mut [Stored<RestoreHost>]) {
    for row in hosts {
        if legacy_login(&row.record.login_command) {
            row.record.login_command.clear();
        }
    }
}
