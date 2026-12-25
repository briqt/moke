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

#[test]
fn migration_selects_once_and_does_not_recreate_removed_or_rotated_keys() {
    let hosts: Vec<Stored<RestoreHost>> = vec![
        sample(json!({"id":"a","privateKeyPem":"\u{feff}x\r\n","passphrase":" p ","label":"Key"})),
        sample(json!({"id":"b","privateKeyPem":"x","passphrase":" p "})),
        sample(json!({"id":"c","privateKeyPem":"y","passphrase":"p"})),
        sample(json!({"id":"d","privateKeyPem":"z"})),
    ];
    let mut keys: Vec<Stored<RestoreKey>> = vec![
        sample(json!({"id":"manual","name":"key","privateKeyPem":"y","passphrase":"p"})),
        sample(json!({"id":"z","name":"changed","privateKeyPem":"other"})),
    ];
    let (selected, conflicts) = select_keys(
        &hosts,
        &mut keys,
        99,
        |pem, _| pem.to_owned(),
        |_, _| KeyDescription {
            comment: String::new(),
            public_key: "pub".into(),
            fingerprint: "f".into(),
            algorithm: "type".into(),
        },
        |_, _, name| name.to_string(),
    );
    assert_eq!(conflicts, ["d"]);
    assert_eq!(keys.len(), 3);
    assert_eq!(keys[2].record.name, "Key (2)");
    assert_eq!(keys[2].record.passphrase, " p ");
    assert_eq!(selected[2].key.as_deref(), Some("manual"));
    let mut next = hosts.clone();
    next[0].record.label = "edited".into();
    next[1].record.passphrase = "p".into();
    keys[0].record.name = "renamed".into();
    assert_eq!(link_keys(&hosts, &mut next, &keys, &selected), ["b"]);
    assert_eq!(next[0].record.key_id, "x");
    assert_eq!(next[0].record.label, "edited");
    assert_eq!(next[2].record.key_id, "manual");
    assert_eq!(next[1].record.private_key_pem, "x");
    assert_eq!(next[3].record.private_key_pem, "z");
    keys[2].record.private_key_pem = "rotated".into();
    keys.remove(0);
    let mut intact = hosts.clone();
    assert_eq!(
        link_keys(&hosts, &mut intact, &keys, &selected),
        ["a", "b", "c"]
    );
    assert!(intact == hosts);
}

#[test]
fn maintenance_only_clears_legacy_commands() {
    let mut rows: Vec<Stored<RestoreHost>> = vec![
        sample(
            json!({"id":"a","loginCommand":" tmux attach-session -t '$42' ","jumpHostId":"gone"}),
        ),
        sample(json!({"id":"b","loginCommand":"tmux attach-session -t name"})),
        sample(json!({"id":"c","loginCommand":"tmux attach-session -t $4; exit"})),
    ];
    maintain_hosts(&mut rows);
    assert!(rows[0].record.login_command.is_empty());
    assert_eq!(rows[0].record.jump_host_id, "gone");
    assert_eq!(rows[1].record.login_command, "tmux attach-session -t name");
    assert!(rows[2].record.login_command.ends_with("exit"));
}

#[test]
fn a_missing_jump_host_is_dropped_only_from_records_that_predate_its_refusal() {
    let read = |rows: Value| {
        let raw = rows.to_string();
        parse(&host_document(raw.as_bytes(), |_, _| panic!(), || Err(Error::Invalid)).unwrap())
            .unwrap()
    };
    let old = read(json!([
        {"id":"a","jumpHostId":"gone"},
        {"id":"b","jumpHostId":"a"},
        {"id":"c","jumpHostId":"c","future":1},
        {"id":"d","jumpHostId":"gone","networkId":""},
        {"id":"e","jumpHostId":"gone","networkId":null},
    ]));
    let jumps = |rows: &Value| {
        let rows = rows.as_array().unwrap().iter();
        rows.map(|h| h["jumpHostId"].as_str().unwrap().to_owned())
            .collect::<Vec<_>>()
    };
    assert_eq!(jumps(&old), ["", "a", "", "gone", "gone"]);
    assert_eq!(old[2]["future"], 1);
    // Only what is still to be written shows as such.
    let written = |rows: &Value| {
        let rows = rows.as_array().unwrap().iter();
        rows.map(|h| h.get("networkId").is_some())
            .collect::<Vec<_>>()
    };
    assert_eq!(written(&old), [false, true, false, true, true]);
    assert_eq!(jumps(&read(old.clone())), jumps(&old));
}

#[test]
fn portable_bundle_matches_the_frozen_body_and_strips_local_fields() {
    let frozen = parse(include_bytes!(
        "../../../../../app/src/test/resources/storage/backup.json"
    ))
    .unwrap();
    let decode = |v: &Value| {
        decode_bundle(
            v.to_string().as_bytes(),
            "",
            |_, _| "adopted".into(),
            |_, _| KeyDescription {
                comment: String::new(),
                public_key: String::new(),
                algorithm: "SSH".into(),
                fingerprint: String::new(),
            },
            |_, _, _| String::new(),
        )
    };
    let contract = parse(include_bytes!(
        "../../../../../app/src/test/resources/host-contract/backup-v1.json"
    ))
    .unwrap();
    let imported = decode(&contract).unwrap();
    assert_eq!(imported.encode(), contract);
    let entry = &imported.snapshot.hosts[0];
    assert!(entry.private_key_pem.is_empty() && entry.passphrase.is_empty());
    assert_eq!(entry.last_connected_at, 0);
    assert!(entry.tmux_session_name.is_empty() && entry.tmux_target_stamp.is_empty());
    let legacy = parse(include_bytes!(
        "../../../../../app/src/test/resources/storage/no-keys.json"
    ))
    .unwrap();
    assert_eq!(
        decode(&legacy).unwrap().snapshot.keys[0].private_key_pem,
        "replacement"
    );
    let empty = parse(include_bytes!(
        "../../../../../app/src/test/resources/storage/empty-keys.json"
    ))
    .unwrap();
    assert!(decode(&empty).unwrap().snapshot.keys.is_empty());
    let newer = parse(include_bytes!(
        "../../../../../app/src/test/resources/storage/future.json"
    ))
    .unwrap();
    assert!(matches!(decode(&newer), Err(BundleError::Newer)));
    let mut input = frozen.clone();
    input["hosts"]["items"][0]["unknown"] = json!("local");
    input["hosts"]["items"][0]["lastConnectedAt"] = json!(10);
    input["networks"][0]["revision"] = json!(23);
    let file = decode(&input).unwrap();
    assert!(file.snapshot.hosts[0].private_key_pem.is_empty());
    assert_eq!(file.encode(), frozen);
    input.as_object_mut().unwrap().remove("keys");
    input["hosts"]["items"][0]["keyId"] = json!("");
    let legacy = decode(&input).unwrap();
    assert_eq!(legacy.snapshot.hosts[0].key_id, "adopted");
    assert_eq!(legacy.snapshot.keys[0].created_at, 946684800000);
    input["format"] = json!(2);
    assert!(matches!(decode(&input), Err(BundleError::Newer)));
}

#[test]
fn what_an_import_remembers_travels_in_backups() {
    let place = json!({"host":"10.0.0.2","port":22,"username":"u"});
    let mut origin = json!({"names":["a","b"],"via":[place],"keyPath":"~/k","importedAt":5});
    let fields = place.as_object().unwrap().clone();
    origin.as_object_mut().unwrap().extend(fields);
    let host = sample::<RestoreHost>(json!({"id":"h","host":"10.0.0.2","sshConfig":origin}));
    let snapshot = |host: &RestoreHost| RestoreSnapshot {
        hosts: vec![host.clone()],
        networks: vec![],
        keys: vec![],
        fingerprints: vec![],
        group_order: vec![],
        collapsed_groups: vec![],
    };
    let bundle = Bundle {
        snapshot: snapshot(&host.record),
        meta: json!({}),
        settings: json!({}),
        language: None,
    };
    let raw = bundle.encode();
    // Known to be absent or present without a new format: older versions pass over it.
    assert_eq!(
        (&raw["format"], &raw["hosts"]["items"][0]["sshConfig"]),
        (&json!(1), &origin)
    );
    let describe = |_: &str, _: &str| unreachable!();
    let read = |raw: &Value| {
        let raw = raw.to_string();
        let id = |_: &str, _: &str| String::new();
        decode_bundle(raw.as_bytes(), "", id, describe, |_, _, _| unreachable!()).unwrap()
    };
    assert!(read(&raw).snapshot.hosts == [host.record.clone()]);

    // A backup from such a version does not make this device forget it.
    let mut old = raw;
    old["hosts"]["items"][0]
        .as_object_mut()
        .unwrap()
        .remove("sshConfig");
    old["hosts"]["items"][0]["label"] = json!("renamed");
    let options = RestoreOptions {
        replace: true,
        hosts: true,
        networks: true,
        keys: true,
        fingerprints: true,
        default_device_name: String::new(),
    };
    let plan = restore_plan(&read(&old).snapshot, &snapshot(&host.record), &options);
    let result = &plan.hosts.unwrap().result[0];
    assert_eq!(result.label, "renamed");
    assert!(result.ssh_config == host.record.ssh_config);
}
