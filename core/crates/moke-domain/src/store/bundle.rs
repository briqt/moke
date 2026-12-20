// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use std::collections::HashSet;

pub struct Bundle {
    pub snapshot: RestoreSnapshot,
    pub meta: Value,
    pub settings: Value,
    pub language: Option<String>,
}

#[derive(Debug)]
pub enum BundleError {
    Newer,
    Corrupt,
}

pub fn fields_of(row: &impl Record) -> Object {
    let mut o = Object::new();
    row.encode(&mut o);
    o
}

fn portable_network(n: &RestoreNetwork) -> Object {
    let mut o = fields_of(n);
    o.remove("revision");
    if n.kind == RestoreNetworkKind::Tailscale {
        o.retain(|k, _| matches!(k.as_str(), "id" | "name" | "kind" | "controlUrl"));
    }
    o
}

impl Bundle {
    pub fn encode(&self) -> Value {
        let s = &self.snapshot;
        let hosts = s
            .hosts
            .iter()
            .map(|h| {
                let mut o = fields_of(h);
                for key in ["lastConnectedAt", "tmuxSessionName", "tmuxTargetStamp"] {
                    o.remove(key);
                }
                if crate::blank(&h.private_key_pem)
                    && !crate::blank(&h.key_id)
                    && let Some(key) = s.keys.iter().rev().find(|k| k.id == h.key_id)
                {
                    o.insert("privateKeyPem".into(), json!(key.private_key_pem));
                    o.insert("passphrase".into(), json!(key.passphrase));
                }
                o
            })
            .collect::<Vec<_>>();
        let mut out = json!({
            "format":1,"meta":self.meta,
            "hosts":{"items":hosts,"groupOrder":s.group_order,"collapsedGroups":s.collapsed_groups},
            "keys":s.keys.iter().map(fields_of).collect::<Vec<_>>(),
            "networks":s.networks.iter().map(portable_network).collect::<Vec<_>>(),
            "knownHosts":s.fingerprints.iter().map(|f|(f.key.clone(),json!(f.value))).collect::<Object>(),
            "settings": self.settings
        });
        if let Some(language) = &self.language {
            out["language"] = json!(language);
        }
        out
    }
}

pub fn strings(v: &Value) -> Vec<String> {
    v.as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .collect()
}
pub fn fingerprints(v: &Value) -> Vec<RestoreFingerprint> {
    v.as_object()
        .into_iter()
        .flatten()
        .filter_map(|(k, v)| {
            Some(RestoreFingerprint {
                key: k.clone(),
                value: v.as_str()?.to_owned(),
            })
        })
        .collect()
}

fn decode_rows<T: Record>(value: &Value, id: KeyId) -> Vec<Stored<T>> {
    value
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|v| {
            let mut row = Stored::<T>::decode(v.clone(), id, || Err(Error::Invalid)).ok()?;
            row.extra.clear();
            (!crate::blank(row.record.id())).then_some(row)
        })
        .collect()
}

pub fn decode_bundle(
    raw: &[u8],
    default_control: &str,
    id: KeyId,
    inspect: impl FnMut(&str, &str) -> KeyDescription,
    public: impl FnMut(&str, &str, &str) -> String,
) -> Result<Bundle, BundleError> {
    let Value::Object(mut o) = parse(raw).map_err(|_| BundleError::Corrupt)? else {
        return Err(BundleError::Corrupt);
    };
    if integer(o.remove("format")).unwrap_or(0) > 1 {
        return Err(BundleError::Newer);
    }
    let mut meta = json!({"app":"moke"});
    for k in ["version", "platform", "device", "createdAt"] {
        meta[k] = json!(
            o.get("meta")
                .and_then(|m| m[k].as_str())
                .unwrap_or_default()
        );
    }
    if let Some(rows) = o.get_mut("networks").and_then(Value::as_array_mut) {
        for row in rows.iter_mut().filter_map(Value::as_object_mut) {
            row.entry("controlUrl")
                .or_insert_with(|| json!(default_control));
        }
    }
    let h = o.get("hosts").unwrap_or(&Value::Null);
    let mut hosts = decode_rows::<RestoreHost>(&h["items"], id);
    let explicit = o.get("keys").is_some_and(Value::is_array);
    let mut keys = decode_rows::<RestoreKey>(o.get("keys").unwrap_or(&Value::Null), id);
    let mut seen = HashSet::new();
    keys.retain_mut(|row| {
        let key = &mut row.record;
        key.private_key_pem = pem(&key.private_key_pem);
        !crate::blank(&key.name) && !key.private_key_pem.is_empty() && seen.insert(key.id.clone())
    });
    for row in &mut hosts {
        let host = &mut row.record;
        host.last_connected_at = 0;
        host.tmux_session_name.clear();
        host.tmux_target_stamp.clear();
        if explicit && !crate::blank(&host.key_id) {
            host.private_key_pem.clear();
            host.passphrase.clear();
        }
    }
    let now = timestamp(meta["createdAt"].as_str().unwrap_or_default()).unwrap_or_default();
    let (selected, _) = select_keys(&hosts, &mut keys, now, id, inspect, public);
    link_keys(&hosts.clone(), &mut hosts, &keys, &selected);
    let networks = decode_rows::<RestoreNetwork>(o.get("networks").unwrap_or(&Value::Null), id)
        .into_iter()
        .filter(|n| !crate::blank(&n.record.name))
        .filter_map(|n| {
            RestoreNetwork::decode(&mut portable_network(&n.record), id, || Err(Error::Invalid))
                .ok()
        })
        .collect();
    let mut trust = fingerprints(o.get("knownHosts").unwrap_or(&Value::Null));
    trust.retain(|f| !f.value.is_empty());
    let snapshot = RestoreSnapshot {
        hosts: hosts.into_iter().map(|h| h.record).collect(),
        keys: keys.into_iter().map(|k| k.record).collect(),
        networks,
        fingerprints: trust,
        group_order: strings(&h["groupOrder"]),
        collapsed_groups: strings(&h["collapsedGroups"]),
    };
    let mut settings = o
        .remove("settings")
        .filter(Value::is_object)
        .unwrap_or_else(|| json!({}));
    if let Some(map) = settings.as_object_mut() {
        map.retain(|_, v| {
            matches!(v["t"].as_str(), Some("s" | "b" | "f" | "i")) && v.get("v").is_some()
        });
    }
    Ok(Bundle {
        snapshot,
        meta,
        settings,
        language: o.contains_key("language").then(|| text(&mut o, "language")),
    })
}

// Offset date-times in old backups supply the creation time for adopted keys.
pub fn local_stamp(s: &str) -> Option<[i32; 6]> {
    let (date, time) = s.split_once('T')?;
    let mut date = date.split('-');
    let mut time = time.split(['Z', '+', '-', '.']).next()?.split(':');
    let stamp = [
        date.next()?.parse().ok()?,
        date.next()?.parse().ok()?,
        date.next()?.parse().ok()?,
        time.next()?.parse().ok()?,
        time.next()?.parse().ok()?,
        time.next().unwrap_or("0").parse().ok()?,
    ];
    if date.next().is_some() || time.next().is_some() {
        return None;
    }
    Some(stamp)
}
fn timestamp(s: &str) -> Option<i64> {
    let [y, m, d, h, min, sec] = local_stamp(s)?;
    let leap = y % 4 == 0 && (y % 100 != 0 || y % 400 == 0);
    let months = [
        31,
        28 + i32::from(leap),
        31,
        30,
        31,
        30,
        31,
        31,
        30,
        31,
        30,
        31,
    ];
    if !(1..=9999).contains(&y)
        || !(1..=12).contains(&m)
        || !(1..=months[m as usize - 1]).contains(&d)
        || !(0..24).contains(&h)
        || !(0..60).contains(&min)
        || !(0..60).contains(&sec)
    {
        return None;
    }
    let time = s.split_once('T')?.1;
    let zone = time.find(['Z', '+', '-'])?;
    let (clock, offset) = time.split_at(zone);
    let offset = if offset == "Z" {
        0
    } else {
        let (hours, minutes) = offset.get(1..)?.split_once(':')?;
        let (hours, minutes) = (hours.parse::<i32>().ok()?, minutes.parse::<i32>().ok()?);
        if !(0..60).contains(&minutes)
            || !(0..=1080).contains(&(hours.checked_mul(60)?.checked_add(minutes)?))
        {
            return None;
        }
        (hours * 60 + minutes) * if offset.starts_with('-') { -1 } else { 1 }
    };
    let millis = if let Some((_, digits)) = clock.split_once('.') {
        if digits.len() > 9 || !digits.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        format!("{digits}000")[..3].parse::<i64>().ok()?
    } else {
        0
    };
    let y = y - 1;
    let days =
        365 * y + y / 4 - y / 100 + y / 400 + months[..m as usize - 1].iter().sum::<i32>() + d
            - 1
            - 719162;
    Some((i64::from(days) * 86400 + i64::from((h * 60 + min - offset) * 60 + sec)) * 1000 + millis)
}
