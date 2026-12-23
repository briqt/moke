// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The on-disk download list is independent of the queue's live tickets.
use super::queue::{Failure, Row, Version};
use moke_domain::{
    CheckpointState as State, RouteEndpoint, TransferDestination, control_url_has_private_parts,
    store::{Object, Value, parse},
};
use moke_ssh::HostKeys;
use std::collections::HashSet;
use std::fmt::Write;

#[derive(Default)]
pub(super) struct Loaded {
    pub rows: Vec<Row>,
    pub discarded: Option<u64>,
    pub reset: bool,
}

// Only the legacy download array allows omitted elements. Keep the input
// untouched for backup, and let the normal parser validate the entire result.
fn document(bytes: &[u8]) -> Option<Value> {
    let bytes = bytes.strip_prefix(b"\xef\xbb\xbf").unwrap_or(bytes);
    if let Ok(value) = parse(bytes) {
        return Some(value);
    }
    let mut filled = Vec::with_capacity(bytes.len());
    let mut previous = None;
    let mut input = bytes.iter().copied();
    while let Some(byte) = input.next() {
        match byte {
            b'"' => {
                filled.push(byte);
                loop {
                    let ch = input.next()?;
                    filled.push(ch);
                    match ch {
                        b'\\' => filled.push(input.next()?),
                        b'"' => break,
                        _ => {}
                    }
                }
            }
            b' ' | b'\r' | b'\n' | b'\t' => {
                filled.push(byte);
                continue;
            }
            b',' | b';' => {
                if matches!(previous, Some(b'[' | b',' | b';')) {
                    filled.extend_from_slice(b"null");
                }
                filled.push(b',');
            }
            b']' if matches!(previous, Some(b',' | b';')) => filled.extend_from_slice(b"null]"),
            _ => filled.push(byte),
        }
        previous = Some(byte);
    }
    parse(&filled).ok()
}

pub(super) fn decode(bytes: &[u8], downloads: &str) -> Option<Loaded> {
    let Value::Array(items) = document(bytes)? else {
        return None;
    };
    let count = items.len();
    let mut ids = HashSet::new();
    let rows: Vec<_> = items
        .iter()
        .filter_map(|v| row(v.as_object()?, downloads))
        .filter(|r| ids.insert(r.id.clone()))
        .collect();
    Some(Loaded {
        discarded: (count > rows.len()).then_some((count - rows.len()) as u64),
        rows,
        reset: false,
    })
}

// The old integer accessors converted numeric strings through a double.
// Ownership IDs used unsigned decimal parsing instead.
fn quoted_number(value: &Value) -> Option<f64> {
    let number = value
        .as_str()?
        .trim_matches(|ch| ch <= ' ')
        .parse::<f64>()
        .ok()?;
    number.is_finite().then_some(number)
}

/// Lengths and times that decide what may be written. A number in quotes is
/// taken only if nothing of it is lost.
fn integer(value: &Value) -> Option<i64> {
    let quoted = || value.as_str()?.trim_matches(|ch| ch <= ' ').parse().ok();
    value.as_i64().or_else(quoted)
}

fn row(o: &Object, downloads: &str) -> Option<Row> {
    let required = |k| {
        o.get(k)?
            .as_str()
            .filter(|v| !v.is_empty())
            .map(str::to_owned)
    };
    let text = |k| o.get(k).map_or(Some(""), Value::as_str).map(str::to_owned);
    let length = |k| match o.get(k).map_or(Some(-1), integer)? {
        -1 => Some(None),
        n if n >= 0 => Some(Some(n)),
        _ => None,
    };
    let owner = |k| match o.get(k) {
        None => Some(None),
        Some(Value::String(v)) => Some(Some(v.parse::<u32>().ok()?)),
        Some(v) => Some(Some(v.as_u64()?.try_into().ok()?)),
    };
    let done = o.get("done").map_or(Some(0), integer).filter(|v| *v >= 0)?;
    let uri = text("localUri")?;
    let tree = text("treeUri")?;
    let actual_tree = match o.get("actualTreeUri") {
        Some(v) => Some(v.as_str()?.to_owned()),
        // Legacy rows can prove the fallback from a requested tree to public downloads.
        None if !tree.is_empty() && !downloads.is_empty() && uri.starts_with(downloads) => {
            Some(String::new())
        }
        None => None,
    };
    let error = text("error")?;
    let destination = match o.get("destination") {
        None => None,
        Some(v) => destination(v.as_object()?)?,
    };
    // Only a record without the field is one from before it was kept. What
    // cannot be made out leaves the row without anywhere to go.
    let (destination, server) = match (destination, o.get("hostKeys")) {
        (Some(d), Some(v)) => match host_keys(v, d.jump.is_some()) {
            Some(server) => (Some(d), Some(server)),
            None => (None, None),
        },
        (d, _) => (d, None),
    };
    Some(Row {
        id: required("id")?,
        host: required("hostId")?,
        path: required("remotePath")?,
        name: required("name")?,
        label: text("hostLabel")?,
        upload: match o.get("direction")?.as_str()? {
            "UPLOAD" => true,
            "DOWNLOAD" => false,
            _ => return None,
        },
        state: match o.get("state")?.as_str()? {
            "QUEUED" => State::Queued,
            "RUNNING" => State::Running,
            "DONE" => State::Done,
            "FAILED" => State::Failed,
            "CANCELLED" => State::Cancelled,
            _ => return None,
        },
        uri,
        tree,
        actual_tree,
        done,
        total: length("total")?,
        size: length("remoteSize")?,
        modified: length("remoteMtime")?,
        uid: owner("remoteUid")?,
        gid: owner("remoteGid")?,
        verified: match o.get("sourceVerified") {
            None => None,
            Some(v) => Some(v.as_bool()?),
        },
        // What is opened to go on has to support it, whatever this says.
        append: o.get("appendSupported").map_or(Some(true), Value::as_bool)?,
        created: o
            .get("createdAt")
            .and_then(|v| v.as_i64().or_else(|| quoted_number(v).map(|n| n as i64)))
            .unwrap_or_default(),
        restart: None,
        // Half of it is as good as nothing: the file is kept.
        left: o
            .get("localSize")
            .and_then(Value::as_u64)
            .zip(o.get("localModified").and_then(Value::as_i64))
            .map(|(length, modified)| Version { length, modified }),
        error: (!error.is_empty()).then_some(Failure::Text(error)),
        destination,
        server,
        folder: None,
    })
}

fn host_keys(value: &Value, jump: bool) -> Option<HostKeys> {
    let key = |v: &Value| {
        let hash = v.as_str()?.strip_prefix("SHA256:")?;
        let base64 = |b: u8| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/');
        // The last of 43 digits holds four bits of the 32 bytes, and two of nothing.
        let ends = hash.ends_with(|c| "AEIMQUYcgkosw048".contains(c));
        (hash.len() == 43 && hash.bytes().all(base64) && ends).then(|| format!("SHA256:{hash}"))
    };
    let o = value.as_object()?;
    let keys = HostKeys {
        target: key(o.get("target")?)?,
        jump: match o.get("jump") {
            None => None,
            Some(v) => Some(key(v)?),
        },
    };
    keys.complete(jump).then_some(keys)
}

fn destination(o: &Object) -> Option<Option<TransferDestination>> {
    let string = |k| match o.get(k) {
        None | Some(Value::Null) => Some(None),
        Some(v) => Some(Some(v.as_str()?.to_owned())),
    };
    let number = |k| match o.get(k) {
        None | Some(Value::Null) => Some(None),
        Some(v @ Value::String(_)) => Some(Some(quoted_number(v)? as i32)),
        Some(v) => Some(Some(i32::try_from(v.as_i64()?).ok()?)),
    };
    let endpoint = RouteEndpoint {
        address: string("host")??,
        port: number("port")??,
        username: string("username")??,
    };
    let network_kind = string("networkKind")?;
    let proxy_type = string("proxyType")?;
    if !matches!(network_kind.as_deref(), None | Some("PROXY" | "TAILSCALE"))
        || !matches!(
            proxy_type.as_deref(),
            None | Some("SOCKS4" | "SOCKS5" | "HTTP" | "HTTPS")
        )
    {
        return None;
    }
    let mut target = TransferDestination {
        endpoint,
        jump: None,
        network_kind,
        proxy_type,
        network_id: string("networkId")?,
        network_revision: number("networkRevision")?,
        proxy_host: string("proxyHost")?,
        proxy_port: number("proxyPort")?,
        control_url: string("controlUrl")?,
    };
    target.jump = match (
        string("jumpHost")?,
        number("jumpPort")?,
        string("jumpUsername")?,
    ) {
        (None, None, None) => None,
        (Some(address), Some(port), Some(username)) => Some(RouteEndpoint {
            address,
            port,
            username,
        }),
        // Keep the row but never interpret a partial jump as a direct route.
        _ => return Some(None),
    };
    Some(persistable(&target).then_some(target))
}

fn persistable(d: &TransferDestination) -> bool {
    !d.control_url
        .as_deref()
        .is_some_and(control_url_has_private_parts)
}

// Keep the legacy writer's stable field order. JSON values supply all escaping.
fn field(out: &mut String, key: &str, value: impl Into<Value>) {
    let value = value.into();
    if !value.is_null() {
        if !out.ends_with('{') {
            out.push(',');
        }
        write!(out, r#""{key}":{value}"#).unwrap();
    }
}

fn identity(out: &mut String, d: &TransferDestination) {
    out.push('{');
    field(out, "proxyPort", d.proxy_port);
    field(out, "networkKind", d.network_kind.as_deref());
    field(out, "jumpHost", d.jump.as_ref().map(|j| j.address.as_str()));
    field(out, "port", d.endpoint.port);
    field(out, "host", d.endpoint.address.as_str());
    field(out, "proxyType", d.proxy_type.as_deref());
    field(out, "jumpPort", d.jump.as_ref().map(|j| j.port));
    field(
        out,
        "jumpUsername",
        d.jump.as_ref().map(|j| j.username.as_str()),
    );
    field(out, "networkId", d.network_id.as_deref());
    field(out, "networkRevision", d.network_revision);
    field(out, "controlUrl", d.control_url.as_deref());
    field(out, "proxyHost", d.proxy_host.as_deref());
    field(out, "username", d.endpoint.username.as_str());
    out.push('}');
}

pub(super) fn encode(rows: &[Row]) -> String {
    let mut out = String::from("[");
    for (i, r) in rows.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push('{');
        field(&mut out, "remoteMtime", r.modified.unwrap_or(-1));
        field(&mut out, "remotePath", r.path.as_str());
        field(&mut out, "hostLabel", r.label.as_str());
        if let Some(d) = r.destination.as_ref().filter(|d| persistable(d)) {
            out.push_str(r#","destination":"#);
            identity(&mut out, d);
            if let Some(keys) = &r.server {
                out.push_str(r#","hostKeys":{"#);
                field(&mut out, "target", keys.target.as_str());
                field(&mut out, "jump", keys.jump.as_deref());
                out.push('}');
            }
        }
        field(&mut out, "hostId", r.host.as_str());
        field(&mut out, "actualTreeUri", r.actual_tree.as_deref());
        field(&mut out, "localUri", r.uri.as_str());
        field(
            &mut out,
            "error",
            match &r.error {
                Some(Failure::Text(text)) => text.as_str(),
                None => "",
                _ => unreachable!("checkpoint errors must be localized"),
            },
        );
        field(&mut out, "localSize", r.left.map(|v| v.length));
        field(&mut out, "localModified", r.left.map(|v| v.modified));
        field(&mut out, "done", r.done);
        field(&mut out, "remoteGid", r.gid);
        field(&mut out, "createdAt", r.created);
        field(&mut out, "total", r.total.unwrap_or(-1));
        field(&mut out, "treeUri", r.tree.as_str());
        field(&mut out, "remoteSize", r.size.unwrap_or(-1));
        field(&mut out, "name", r.name.as_str());
        field(&mut out, "sourceVerified", r.verified);
        field(&mut out, "remoteUid", r.uid);
        field(&mut out, "appendSupported", r.append);
        field(&mut out, "id", r.id.as_str());
        field(
            &mut out,
            "state",
            match r.state {
                State::Queued => "QUEUED",
                State::Running => "RUNNING",
                State::Failed => "FAILED",
                State::Done => "DONE",
                State::Cancelled => "CANCELLED",
            },
        );
        field(
            &mut out,
            "direction",
            if r.upload { "UPLOAD" } else { "DOWNLOAD" },
        );
        out.push('}');
    }
    out.push(']');
    out
}
#[cfg(test)]
mod tests {
    use super::*;
    use moke_domain::store::json;

    const DOWNLOADS: &str = "content://media/external/downloads/";
    const CURRENT: &str = r#"[{"remoteMtime":0,"remotePath":"/item","hostLabel":"name","destination":{"port":22,"host":"","username":""},"hostId":"host","actualTreeUri":"","localUri":"content://documents/item","error":"","done":12,"remoteGid":2,"createdAt":0,"total":35,"treeUri":"selected","remoteSize":35,"name":"item","sourceVerified":true,"remoteUid":0,"appendSupported":true,"id":"one","state":"FAILED","direction":"DOWNLOAD"}]"#;
    const OLD: &str = r#"[{"remoteMtime":0,"remotePath":"/item","hostLabel":"name","destination":{"port":22,"host":"","username":""},"hostId":"host","localUri":"content://documents/item","error":"","done":12,"remoteGid":2,"createdAt":0,"total":35,"treeUri":"","remoteSize":35,"name":"item","sourceVerified":false,"appendSupported":true,"id":"old","state":"FAILED","direction":"DOWNLOAD"}]"#;

    #[test]
    fn preserves_checkpoint_bytes_and_recovers_only_the_first_valid_id() {
        let loaded = decode(CURRENT.as_bytes(), DOWNLOADS).unwrap();
        assert_eq!(loaded.discarded, None);
        let first = &loaded.rows[0];
        assert_eq!(first.actual_tree.as_deref(), Some(""));
        assert_eq!(first.uid, Some(0));
        assert_eq!(first.verified, Some(true));
        assert_eq!(encode(&loaded.rows), CURRENT);

        let mut old = parse(OLD.as_bytes()).unwrap()[0].take();
        for field in ["sourceVerified", "appendSupported"] {
            old.as_object_mut().unwrap().remove(field);
        }
        let mut duplicate = old.clone();
        duplicate["done"] = json!(40);
        let mixed = json!([old, null, {}, duplicate]);
        let recovered = decode(mixed.to_string().as_bytes(), DOWNLOADS).unwrap();
        assert_eq!(recovered.discarded, Some(3));
        // It is still an old one when it is written again.
        let kept = OLD.replace(r#""sourceVerified":false,"#, "");
        assert_eq!(encode(&recovered.rows), kept);
        let said = decode(OLD.as_bytes(), DOWNLOADS).unwrap();
        assert_eq!(said.rows[0].verified, Some(false));
        assert_eq!(encode(&said.rows), OLD);
        assert!(recovered.rows[0].append);
        assert_eq!(recovered.rows[0].verified, None);
        assert_eq!(recovered.rows[0].actual_tree, None);
        for bad in ["[", "[] garbage", "{}"] {
            assert!(decode(bad.as_bytes(), DOWNLOADS).is_none());
        }
    }

    #[test]
    fn legacy_destinations_preserve_all_hops_without_private_control_urls() {
        let cases =
            include_str!("../../../moke-domain/tests/fixtures/host-contract/destinations.jsonl");
        for (index, line) in cases.lines().enumerate() {
            let raw = parse(line.as_bytes()).unwrap();
            let stored = destination(raw.as_object().unwrap()).unwrap();
            if index == 6 {
                assert!(stored.is_none());
            } else {
                let mut encoded = String::new();
                identity(&mut encoded, &stored.unwrap());
                assert_eq!(encoded, line);
            }
        }
    }

    #[test]
    fn keeps_receipts_distinct_from_requests_and_drops_unsafe_authority() {
        let mut row = parse(CURRENT.as_bytes()).unwrap()[0].take();
        row["localUri"] = json!(format!("{DOWNLOADS}7"));
        row["appendSupported"] = json!(false);
        row["remoteGid"] = json!(u32::MAX);
        row["restartId"] = json!(123);
        row.as_object_mut().unwrap().remove("actualTreeUri");
        let read = |row: &Value| {
            decode(json!([row]).to_string().as_bytes(), DOWNLOADS)
                .unwrap()
                .rows
        };
        let mut rows = read(&row);
        assert_eq!(rows[0].actual_tree.as_deref(), Some(""));
        assert_eq!(rows[0].gid, Some(u32::MAX));
        assert!(!rows[0].append);
        rows[0].restart = Some(456);
        assert!(!encode(&rows).contains("restart"));
        row["actualTreeUri"] = json!("actual");
        assert_eq!(read(&row)[0].actual_tree.as_deref(), Some("actual"));
        row["destination"]["jumpPort"] = json!(22);
        assert!(read(&row)[0].destination.is_none());
        row["destination"]
            .as_object_mut()
            .unwrap()
            .remove("jumpPort");
        row["destination"]["controlUrl"] = json!("https://private@control.example");
        assert!(read(&row)[0].destination.is_none());
        assert!(!encode(&read(&row)).contains("private"));
        for (field, value) in [
            ("remoteUid", json!(-1)),
            ("done", json!(-1)),
            ("total", json!(0.2)),
            ("name", json!("")),
            ("actualTreeUri", Value::Null),
            ("sourceVerified", json!(0)),
            ("state", json!("OTHER")),
        ] {
            let mut invalid = row.clone();
            invalid[field] = value;
            assert!(read(&invalid).is_empty(), "{field}");
        }
    }

    #[test]
    fn a_record_keeps_its_server_and_only_an_old_one_has_none() {
        let key = |c: &str| format!("SHA256:+/{}8", c.repeat(40));
        let record = |jump: bool, keys: Option<Value>| {
            let mut row = parse(CURRENT.as_bytes()).unwrap()[0].take();
            if jump {
                row["destination"]["jumpHost"] = json!("jump");
                row["destination"]["jumpPort"] = json!(22);
                row["destination"]["jumpUsername"] = json!("user");
            }
            if let Some(keys) = keys {
                row["hostKeys"] = keys;
            }
            row
        };
        for (jump, keys) in [
            (false, json!({"target": key("a")})),
            (true, json!({"target": key("a"), "jump": key("b")})),
        ] {
            let item = record(jump, Some(keys.clone()));
            let loaded = decode(json!([item]).to_string().as_bytes(), DOWNLOADS).unwrap();
            let server = loaded.rows[0].server.clone().unwrap();
            assert_eq!(server.target, key("a"));
            assert_eq!(server.jump, jump.then(|| key("b")));
            assert_eq!(rewrite(item.clone()), item);
            // Written before there was a field for it.
            let old = record(jump, None);
            let loaded = decode(json!([old]).to_string().as_bytes(), DOWNLOADS).unwrap();
            assert!(loaded.rows[0].server.is_none() && loaded.rows[0].destination.is_some());
            assert_eq!(rewrite(old.clone()), old);
        }
        // What is there but says nothing is not taken for an old record,
        // now or once it was written again. The row itself stays.
        for (jump, keys) in [
            (false, Value::Null),
            (false, json!({})),
            (false, json!(key("a"))),
            (false, json!({"target": null})),
            (false, json!({"target": ""})),
            (false, json!({"target": "SHA256:short"})),
            (false, json!({"target": key("a").replace('8', "/")})),
            (
                false,
                json!({"target": format!("SHA256:{}", "-".repeat(43))}),
            ),
            (false, json!({"target": key("a"), "jump": null})),
            (false, json!({"target": key("a"), "jump": key("b")})),
            (true, json!({"target": key("a")})),
            (true, json!({"target": key("a"), "jump": ""})),
        ] {
            let mut item = record(jump, Some(keys.clone()));
            for _ in 0..2 {
                let loaded = decode(json!([item]).to_string().as_bytes(), DOWNLOADS).unwrap();
                assert_eq!(loaded.discarded, None, "{keys}");
                assert!(loaded.rows[0].destination.is_none(), "{keys}");
                assert_eq!(loaded.rows[0].done, 12);
                item = rewrite(item);
            }
        }
    }

    #[test]
    fn a_leading_bom_does_not_discard_the_array() {
        let loaded = decode(format!("\u{feff}{CURRENT}").as_bytes(), DOWNLOADS).unwrap();
        assert_eq!(loaded.discarded, None);
        assert_eq!(encode(&loaded.rows), CURRENT);
    }

    #[test]
    fn legacy_array_gaps_count_as_discarded_rows() {
        let item = &CURRENT[1..CURRENT.len() - 1];
        for (input, count) in [
            (format!("[{item};]"), Some(1)),
            (format!("[{item},]"), Some(1)),
            (format!("[, {item},, ]"), Some(3)),
            (format!("[ , {item},, null, {{}}]"), Some(4)),
        ] {
            let loaded = decode(input.as_bytes(), DOWNLOADS).expect("recoverable array");
            assert_eq!(loaded.discarded, count);
            assert_eq!(encode(&loaded.rows), CURRENT);
        }
        let gaps = decode(b"[, ,]", DOWNLOADS).unwrap();
        assert_eq!(gaps.discarded, Some(3));
        let mut record = parse(CURRENT.as_bytes()).unwrap()[0].take();
        record["error"] = json!(r#"quoted ",] [,,] \\""#);
        let input = format!("[{record},]");
        let loaded = decode(input.as_bytes(), DOWNLOADS).unwrap();
        assert_eq!(loaded.discarded, Some(1));
        assert_eq!(parse(encode(&loaded.rows).as_bytes()).unwrap()[0], record);
        for invalid in [
            "\u{feff}[,] garbage",
            "[,,",
            "[{\"id\":,}]",
            "[,] []",
            "[,]x",
        ] {
            assert!(decode(invalid.as_bytes(), DOWNLOADS).is_none(), "{invalid}");
        }
    }

    fn rewrite(record: Value) -> Value {
        let loaded = decode(json!([record]).to_string().as_bytes(), DOWNLOADS).unwrap();
        assert_eq!(loaded.discarded, None);
        parse(encode(&loaded.rows).as_bytes()).unwrap()[0].take()
    }

    #[test]
    fn quoted_owners_are_unsigned_and_not_interchangeable_with_missing_values() {
        let original = parse(CURRENT.as_bytes()).unwrap()[0].take();
        for field in ["remoteUid", "remoteGid"] {
            let mut item = original.clone();
            for number in [0u32, u32::MAX] {
                item[field] = json!(number.to_string());
                assert_eq!(rewrite(item.clone())[field], number);
            }
            item.as_object_mut().unwrap().remove(field);
            assert!(rewrite(item.clone()).get(field).is_none());
            for invalid in [json!("4294967296"), json!("-1"), json!("0.0"), json!(null)] {
                item[field] = invalid;
                assert!(row(item.as_object().unwrap(), DOWNLOADS).is_none());
            }
        }
    }

    #[test]
    fn quoted_target_integers_are_normalized_on_write() {
        let original = parse(CURRENT.as_bytes()).unwrap()[0].take();
        for field in ["port", "jumpPort", "networkRevision", "proxyPort"] {
            let mut item = original.clone();
            if field == "jumpPort" {
                item["destination"]["jumpHost"] = json!("jump");
                item["destination"]["jumpUsername"] = json!("user");
            }
            item["destination"][field] = json!("22");
            assert_eq!(rewrite(item)["destination"][field], 22, "{field}");
        }
    }

    #[test]
    fn quoted_creation_time_preserves_the_timestamp() {
        let mut item = parse(CURRENT.as_bytes()).unwrap()[0].take();
        for (value, expected) in [("17", 17), ("1.7e2", 170), ("invalid", 0)] {
            item["createdAt"] = json!(value);
            assert_eq!(rewrite(item.clone())["createdAt"], expected);
        }
    }

    #[test]
    fn strict_receipt_fields_never_coerce_strings() {
        for field in ["sourceVerified", "appendSupported"] {
            let mut item = parse(CURRENT.as_bytes()).unwrap()[0].take();
            item[field] = json!(item[field].to_string());
            assert!(
                row(item.as_object().unwrap(), DOWNLOADS).is_none(),
                "{field}"
            );
        }
    }
    #[test]
    fn a_quoted_length_or_time_is_taken_only_if_it_is_exact() {
        for field in ["done", "total", "remoteSize", "remoteMtime"] {
            let mut item = parse(CURRENT.as_bytes()).unwrap()[0].take();
            for number in [0, 35, i64::MAX] {
                item[field] = json!(number.to_string());
                assert_eq!(rewrite(item.clone())[field], number, "{field}");
            }
            for inexact in ["", "3.5", "1e3", "9223372036854775808", "-2", "12 "] {
                item[field] = json!(inexact);
                let read = row(item.as_object().unwrap(), DOWNLOADS);
                assert_eq!(read.is_some(), inexact == "12 ", "{field} {inexact}");
            }
        }
    }

    #[test]
    fn malformed_partial_jump_does_not_claim_an_id_before_a_valid_row() {
        let valid = parse(CURRENT.as_bytes()).unwrap()[0].take();
        let mut first = valid.clone();
        first["destination"]["jumpPort"] = json!(22);
        assert!(rewrite(first.clone()).get("destination").is_none());
        for (key, invalid) in [
            ("proxyPort", json!("bad")),
            ("networkRevision", json!("bad")),
            ("proxyType", json!("UNKNOWN")),
        ] {
            let mut bad = first.clone();
            bad["destination"][key] = invalid;
            let raw = json!([bad, valid]).to_string();
            let loaded = decode(raw.as_bytes(), DOWNLOADS).unwrap();
            assert_eq!(loaded.discarded, Some(1));
            assert!(loaded.rows[0].destination.is_some(), "{key}");
            assert_eq!(encode(&loaded.rows), CURRENT);
        }
    }
}
