// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::RouteNetworkConfig;

fn sample<T: Record>(value: Value) -> Stored<T> {
    Stored::decode(value, |_, _| panic!(), || Err(Error::Invalid)).unwrap()
}
#[test]
fn host_edits_merge_untouched_credentials_and_preserve_memory_only_on_the_same_target() {
    let old = sample::<RestoreHost>(
        json!({"id":"h","jumpHostId":"j","password":"old","persistence":"TMUX","tmuxSessionName":"s","lastConnectedAt":17,"extra":123}),
    );
    let mut current = old.clone();
    current.record.password = "rotated".into();
    let mut rows = vec![current];
    let mut next = old.clone();
    next.extra.clear();
    next.record.network_id = "shadowed".into();
    next.record.last_connected_at = 0;
    let saved = put_host(&mut rows, next.clone(), true, Some(old.record.clone())).unwrap();
    assert_eq!(saved["password"], "rotated");
    assert_eq!(saved["lastConnectedAt"], 17);
    assert_eq!(saved["extra"], 123);
    assert_eq!(saved["tmuxSessionName"], "s");
    next.record.password = "draft".into();
    assert_eq!(
        put_host(&mut rows, next.clone(), true, Some(old.record.clone())),
        Err(Error::Conflict)
    );
    next.record.port += 1;
    let saved = put_host(&mut rows, next, true, None).unwrap();
    assert_eq!(saved["tmuxSessionName"], "");
    rows[0] = old;
    rows.push(sample(json!({"id":"j","networkId":"n"})));
    forget(&mut rows, "other").unwrap();
    assert_eq!(rows[0].record.tmux_session_name, "s");
    forget(&mut rows, "n").unwrap();
    assert!(rows[0].record.tmux_session_name.is_empty());
}
#[test]
fn identity_and_name_rules_run_against_current_records() {
    let mut list = vec![sample::<RestoreNetwork>(
        json!({"id":"n","name":"Network","revision":2}),
    )];
    let mut next = list[0].clone();
    next.record.password = "edited".into();
    assert_eq!(
        put_network(&mut list, next.clone(), true).unwrap()["revision"],
        3
    );
    list[0].record.revision = i32::MAX;
    next.record.proxy_port = 443;
    assert_eq!(put_network(&mut list, next, true), Err(Error::Invalid));
    let mut keys = vec![sample::<RestoreKey>(
        json!({"id":"a","name":"İ","privateKeyPem":"one"}),
    )];
    let mut k = keys[0].clone();
    k.record.id = "b".into();
    k.record.name = "i".into();
    assert_eq!(
        put_key(&mut keys, k, false, None),
        Err(Error::DuplicateName)
    );
    let mut rename = keys[0].clone();
    let base = rename.record.clone();
    keys[0].record.private_key_pem = "rotated".into();
    rename.record.name = "new".into();
    assert_eq!(
        put_key(&mut keys, rename, true, Some(base)).unwrap()["privateKeyPem"],
        "rotated"
    );
    let mut many = (0..8)
        .map(|i| sample::<RestoreNetwork>(json!({"id":i,"name":i,"kind":"TAILSCALE"})))
        .collect();
    assert_eq!(
        put_network(
            &mut many,
            sample(json!({"id":"9","name":"9","kind":"TAILSCALE"})),
            false
        ),
        Err(Error::TailnetLimit)
    );
}
#[test]
fn a_stored_tailnet_routes_by_its_own_control_address() {
    let route = |url: &str| {
        let n = sample::<RestoreNetwork>(json!({"id":"n","kind":"TAILSCALE","controlUrl":url}));
        route_network(&n.record).config
    };
    let raw = " HTTPS://Control.example:443/ ";
    assert_eq!(
        route(raw),
        RouteNetworkConfig::Tailscale {
            control_url: raw.into()
        }
    );
    assert_eq!(
        route("https://user@control.example/"),
        RouteNetworkConfig::InvalidControl
    );
}
#[test]
fn backup_history_follows_the_destination() {
    let current = config(br#"{"url":"a","lastBackupMillis":5,"future":true}"#).unwrap();
    let same = config(br#"{"url":"a","password":"new"}"#).unwrap();
    let other = config(br#"{"url":"a","directory":"other"}"#).unwrap();
    assert_eq!(
        sync_edit(Some(current.clone()), same, None).unwrap()["lastBackupMillis"],
        5
    );
    assert!(sync_edit(Some(current.clone()), other.clone(), Some(6)).is_none());
    let next = sync_edit(Some(current), other, None).unwrap();
    assert!(!next.contains_key("lastBackupMillis"));
    assert_eq!(next["future"], true);
}
