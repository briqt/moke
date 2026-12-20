// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Network rules against samples frozen from the platform implementation
//! they replace: the URI parser and form check, the error recovery table,
//! the device listing and the generated device name.

use moke_domain::control_url_has_private_parts;
use moke_domain::network::codes::{NetCode, NetError, Recovery};
use moke_domain::network::devices::{filter_devices, parse_devices};
use moke_domain::network::names::{DEVICE_NAME_BYTES, default_device_name};
use moke_domain::network::url;
use serde_json::{Value, json};

fn rows(text: &str) -> impl Iterator<Item = &str> {
    text.lines()
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
}

fn json_rows(text: &str) -> impl Iterator<Item = Value> + '_ {
    rows(text).map(|l| serde_json::from_str(l).unwrap())
}

// The platform trim: white space and the separators U+001C to U+001F, not U+0085.
fn trim(s: &str) -> &str {
    s.trim_matches(|c: char| {
        (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)
    })
}

#[test]
fn control_urls_split_compare_and_validate_as_the_platform_did() {
    for row in json_rows(include_str!("fixtures/network/control-urls.jsonl")) {
        let raw = row["raw"].as_str().unwrap();
        let parts = url::parse(trim(raw)).map(|u| {
            json!({
                "scheme": u.scheme, "userInfo": u.user_info, "host": u.host, "port": u.port,
                "authority": u.authority, "path": u.path, "query": u.query, "fragment": u.fragment,
            })
        });
        // An input the platform could not parse never yields parts here either.
        assert_eq!(parts.unwrap_or(Value::Null), row["uri"], "{raw:?}");
        assert_eq!(url::normalize(raw), row["normalized"], "{raw:?}");
        assert_eq!(url::valid(raw), row["form"], "{raw:?}");
        assert_eq!(
            control_url_has_private_parts(raw),
            row["private"],
            "{raw:?}"
        );
    }
}

/// The one code in the samples that the bridge does not define.
const UNKNOWN_CODE: &str = "FUTURE_CODE";

/// The code a sample's code string must read as.
fn code_name(code: &str) -> &str {
    if code == UNKNOWN_CODE {
        "INTERNAL"
    } else {
        code
    }
}

#[test]
fn every_code_has_one_recovery_and_retry_rule() {
    for line in rows(include_str!("fixtures/network/codes.tsv")) {
        let [code, recovery, retry] = line.split('\t').collect::<Vec<_>>()[..] else {
            panic!("{line}");
        };
        let parsed = NetCode::parse(code);
        // A known code keeps its name; an unknown one is an internal failure.
        assert_eq!(parsed.as_str(), code_name(code), "{line}");
        let name = match parsed.recovery() {
            Some(Recovery::LoginNetwork) => "LOGIN_NETWORK",
            Some(Recovery::ViewNetwork) => "VIEW_NETWORK",
            Some(Recovery::EditNetwork) => "EDIT_NETWORK",
            Some(Recovery::EditHost) => "EDIT_HOST",
            Some(Recovery::Retry) => "RETRY",
            None => "-",
        };
        assert_eq!(name, recovery, "{line}");
        assert_eq!(parsed.retryable(), retry == "1", "{line}");
        let shown = if code == "LIMIT" { "BUSY" } else { code_name(code) };
        assert_eq!(parsed.shown().as_str(), shown, "{line}");
    }
    assert_eq!(NetCode::Limit.shown(), NetCode::Busy);
    for row in json_rows(include_str!("fixtures/network/errors.jsonl")) {
        let error = NetError::parse(row["message"].as_str().unwrap());
        assert_eq!(
            error.code.as_str(),
            code_name(row["code"].as_str().unwrap()),
            "{row}"
        );
        assert_eq!(error.detail, row["detail"], "{row}");
    }
}

#[test]
fn device_listings_and_generated_names_match_the_samples() {
    for row in json_rows(include_str!("fixtures/network/devices.jsonl")) {
        let devices = parse_devices(row["input"].as_str().unwrap());
        let listed = devices.as_ref().map(|list| {
            list.iter()
                .map(|d| {
                    json!({
                        "id": d.id, "hostname": d.hostname, "dnsName": d.dns_name, "ips": d.ips, "os": d.os,
                        "online": d.online, "tailscaleSsh": d.tailscale_ssh, "address": d.address(), "name": d.name(),
                    })
                })
                .collect::<Vec<_>>()
        });
        assert_eq!(json!(listed), row["devices"], "{row}");
        for (query, ids) in row["filters"].as_object().unwrap() {
            let found: Vec<_> = filter_devices(devices.as_deref().unwrap(), query)
                .iter()
                .map(|d| d.id.as_str())
                .collect();
            assert_eq!(json!(found), *ids, "{query:?} in {row}");
        }
    }
    for row in json_rows(include_str!("fixtures/network/device-names.jsonl")) {
        let name = default_device_name(row["model"].as_str().unwrap());
        assert_eq!(name, row["name"], "{row}");
        assert!(name.len() <= DEVICE_NAME_BYTES, "{row}");
    }
}
