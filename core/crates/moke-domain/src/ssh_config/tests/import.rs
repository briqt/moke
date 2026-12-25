// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! From a preview to the records that are stored, and back again with the next version of the file.

use super::*;
use crate::store::{Error, Record, RestoreHost, RestoreNetwork, Stored, Value, encode, json, rows};
use std::cell::Cell;
use {SshConfigAction as Action, SshConfigField as Field, SshConfigStatus as Status};

thread_local!(static NEXT: Cell<u32> = const { Cell::new(0) });

fn new_id() -> Result<String, Error> {
    NEXT.set(NEXT.get() + 1);
    Ok(format!("new{}", NEXT.get()))
}

fn stored<T: Record>(records: &Value) -> Vec<Stored<T>> {
    let raw = records.to_string();
    rows(raw.as_bytes(), |_, _| String::new(), || Err(Error::Invalid)).unwrap()
}

/// The saved hosts of a device.
struct Device {
    hosts: Vec<Stored<RestoreHost>>,
    networks: Vec<Stored<RestoreNetwork>>,
    username: &'static str,
    now: i64,
}

impl Device {
    fn new(hosts: Value) -> Self {
        NEXT.set(0);
        Self {
            hosts: stored(&hosts),
            networks: stored(&json!([{"id":"tail","name":"Home net","kind":"TAILSCALE"}])),
            username: "me",
            now: 0,
        }
    }

    fn preview(&self, text: &str) -> SshConfigPreview {
        let context = SshConfigContext {
            username: self.username.into(),
            ..Default::default()
        };
        preview_ssh_config(
            &[file("config", text)],
            &context,
            &self.hosts,
            &self.networks,
        )
        .unwrap()
    }

    fn request(&mut self, text: &str, choices: &[(&str, Action)]) -> SshConfigImport {
        self.now += 1;
        let preview = self.preview(text);
        SshConfigImport {
            files: vec![file("config", text)],
            username: self.username.into(),
            choices: choices
                .iter()
                .map(|(name, action)| SshConfigChoice {
                    row: row(&preview, name).id,
                    action: *action,
                })
                .collect(),
            revision: preview.revision,
            now: self.now,
        }
    }

    fn apply(&mut self, request: &SshConfigImport) -> Result<SshConfigImported, Error> {
        import_ssh_config(request, &mut self.hosts, &self.networks, new_id)
    }

    fn choose(&mut self, text: &str, choices: &[(&str, Action)]) -> SshConfigImported {
        let request = self.request(text, choices);
        self.apply(&request).unwrap()
    }

    /// Takes the list as it comes.
    fn accept(&mut self, text: &str) -> SshConfigImported {
        let preview = self.preview(text);
        let rows = preview.groups.iter().flat_map(|g| &g.rows);
        let checked: Vec<_> = rows
            .filter(|r| r.checked)
            .map(|r| (r.name.as_str(), r.actions[0]))
            .collect();
        self.choose(text, &checked)
    }

    /// What is on disk for a host.
    fn record(&self, label: &str) -> Value {
        let all = crate::store::parse(&encode(&self.hosts)).unwrap();
        let mut found = all
            .as_array()
            .unwrap()
            .iter()
            .filter(|h| h["label"] == label);
        let record = found
            .next()
            .unwrap_or_else(|| panic!("no host {label}"))
            .clone();
        assert!(found.next().is_none(), "two hosts {label}");
        record
    }

    /// The user edits a saved host. The editor does not know of the import.
    fn edit(&mut self, label: &str, change: impl FnOnce(&mut RestoreHost)) {
        let mut next = self
            .hosts
            .iter()
            .find(|h| h.record.label == label)
            .unwrap()
            .clone();
        next.record.ssh_config = None;
        change(&mut next.record);
        crate::store::put_host(&mut self.hosts, next, true, None).unwrap();
    }
}

fn change(field: Field, from: &str, to: &str) -> SshConfigChange {
    let (from, to) = (from.into(), to.into());
    SshConfigChange { field, from, to }
}

/// Only these fields of a record changed.
fn assert_changed(before: &Value, after: &Value, fields: &[&str]) {
    let (before, after) = (before.as_object().unwrap(), after.as_object().unwrap());
    let changed: Vec<_> = after
        .iter()
        .filter(|(k, v)| before.get(*k) != Some(v))
        .map(|(k, _)| k.as_str())
        .collect();
    assert_eq!(changed, fields);
    assert!(before.keys().all(|k| after.contains_key(k)));
}

#[test]
fn a_new_host_is_stored_with_what_the_file_says() {
    let mut device = Device::new(json!([]));
    let text = "
Host web web.example.com
  HostName 203.0.113.10
  IdentityFile ~/.ssh/%h
  RemoteCommand tmux new -A -s main
  LocalForward 8080 localhost:8080
Host box
  HostName Box.Example.com
  Port 2222
  User root
";
    assert_eq!(device.preview(text).keys[0].path, "~/.ssh/203.0.113.10");
    let done = device.accept(text);
    assert_eq!((done.added.len(), done.updated.len()), (2, 0));
    let key = SshConfigKeyUse {
        path: "~/.ssh/203.0.113.10".into(),
        name: "203.0.113.10".into(),
        hosts: vec!["new1".into()],
        names: vec!["web".into()],
    };
    assert_eq!(done.keys, [key]);
    let expected = json!({
        "id": "new1", "label": "web", "hostProtocol": "SSH", "host": "203.0.113.10", "port": 22,
        "username": "me", "authType": "KEY", "password": "", "keyId": "", "privateKeyPem": "",
        "passphrase": "", "useMosh": false, "jumpHostId": "", "networkId": "",
        "startupCommand": "tmux new -A -s main", "loginCommand": "", "group": "",
        "lastConnectedAt": 0, "persistence": "NONE", "tmuxSessionName": "", "tmuxTargetStamp": "",
        "forwardPorts": "8080", "telnetCharset": "UTF_8", "telnetBackspace": "DEL",
        "sshConfig": {
            "names": ["web", "web.example.com"], "host": "203.0.113.10", "port": 22,
            "username": "me", "via": [], "keyPath": "~/.ssh/203.0.113.10", "importedAt": 1,
        },
    });
    assert_eq!(device.record("web"), expected);
    let row = device.record("box");
    assert_eq!(
        (&row["host"], &row["port"]),
        (&json!("box.example.com"), &json!(2222))
    );
    assert_eq!(
        (&row["username"], &row["authType"]),
        (&json!("root"), &json!("PASSWORD"))
    );

    // Nothing is left to do then.
    let again = device.preview(text);
    let rows = &again.groups[0].rows;
    assert!(
        rows.iter()
            .all(|r| r.status == Status::Imported && r.actions.is_empty())
    );
    assert!(again.keys.is_empty());
}

#[test]
fn an_update_changes_how_to_connect_and_nothing_else() {
    let text = |port: i32| {
        format!(
            "Host api\n  HostName 10.0.2.{port}\n  Port {port}\n  IdentityFile ~/.ssh/k{port}\n"
        )
    };
    let mut device = Device::new(json!([]));
    device.accept(&text(10));
    device.edit("api", |h| {
        h.label = "Interface".into();
        h.group = "Work".into();
        h.password = "secret".into();
        h.key_id = "key".into();
        h.use_mosh = true;
        h.login_command = "pwd".into();
        h.startup_command = "top".into();
        h.forward_ports = "80".into();
        h.last_connected_at = 7;
    });
    device.hosts[0].extra.insert("icon".into(), json!("rocket"));
    device.hosts[0].record.last_connected_at = 7;
    let before = device.record("Interface");
    assert_eq!(before["sshConfig"]["host"], "10.0.2.10");
    assert_eq!(
        device.preview(&text(10)).groups[0].rows[0].status,
        Status::Imported
    );

    let next = text(15);
    let preview = device.preview(&next);
    let update = row(&preview, "api");
    assert_eq!((update.status, update.checked), (Status::Changed, true));
    assert_eq!(update.actions, [Action::Update]);
    assert_eq!(update.saved_name, "Interface");
    assert_eq!(
        update.changes,
        [
            change(Field::Address, "10.0.2.10", "10.0.2.15"),
            change(Field::Port, "10", "15"),
        ]
    );
    // The chosen key stays, whatever the file names now. The password was for the old place.
    assert!(preview.keys.is_empty());
    let done = device.accept(&next);
    assert_eq!((done.added.len(), done.updated.len()), (0, 1));
    assert!(done.keys.is_empty());
    let after = device.record("Interface");
    assert_changed(&before, &after, &["host", "password", "port", "sshConfig"]);
    assert_eq!(
        (&after["password"], &after["keyId"]),
        (&json!(""), &json!("key"))
    );
    assert_eq!(after["sshConfig"]["host"], "10.0.2.15");
    assert_eq!(after["sshConfig"]["keyPath"], "~/.ssh/k15");
    assert_eq!(
        device.preview(&next).groups[0].rows[0].status,
        Status::Imported
    );

    // Another key file alone changes nothing that is stored here.
    let file = next.replace("k15", "k16");
    let row = &device.preview(&file).groups[0].rows[0];
    assert_eq!(row.status, Status::Imported);
}

#[test]
fn a_password_does_not_follow_a_host_that_leads_elsewhere() {
    let text = "Host gw\n  HostName 10.0.0.1\nHost a\n  HostName 10.0.1.1\n  Port 22\n  User me\n";
    for (from, to) in [
        ("10.0.1.1", "10.0.1.2"),
        ("Port 22", "Port 23"),
        ("User me", "User you"),
        ("User me", "User me\n  ProxyJump gw"),
    ] {
        let mut device = Device::new(json!([]));
        device.accept(text);
        device.edit("a", |h| h.password = "secret".into());
        device.edit("gw", |h| h.password = "other".into());
        let next = text.replace(from, to);
        assert_eq!(device.accept(&next).updated.len(), 1, "{to}");
        assert_eq!(device.record("a")["password"], "", "{to}");
        assert_eq!(device.record("gw")["password"], "other", "{to}");
        // Asked for again and saved, it stays as long as nothing changes.
        device.edit("a", |h| h.password = "new".into());
        device.accept(&next);
        assert_eq!(device.record("a")["password"], "new", "{to}");
    }
}

/// The table for importing once more, on a device that was asked for the user name `me`.
#[test]
fn every_way_a_host_can_have_changed_since() {
    let mut device = Device::new(json!([]));
    let first = "
Host web
  HostName 10.0.0.1
Host api
  HostName 10.0.0.14
Host mine
  HostName 10.0.0.40
Host mine2
  HostName 10.0.0.41
Host both
  HostName 10.0.0.42
Host moved
  HostName 10.0.0.43
Host a
  HostName 10.0.0.50
Host box
";
    device.accept(first);
    let tailnet = |h: &mut RestoreHost| {
        h.host = "100.64.0.40".into();
        h.network_id = "tail".into();
    };
    device.edit("mine", tailnet);
    device.edit("mine2", tailnet);
    device.edit("both", |h| h.port = 2022);
    device.edit("moved", |h| h.port = 23);
    device.edit("api", |h| h.label = "Interface".into());
    let by_hand = json!([
        {"id": "h1", "label": "db", "host": "10.0.0.60", "port": 22, "username": "root"},
        {"id": "h2", "label": "Site", "host": "Site.example.com.", "port": 22, "username": "me"},
        {"id": "h3", "label": "old", "hostProtocol": "TELNET", "host": "10.0.0.70"},
    ]);
    device.hosts.extend(stored(&by_hand));
    let now = "
Host web1
  HostName 10.0.0.1
Host api
  HostName 10.0.0.15
Host mine
  HostName 10.0.0.40
  Port 2222
Host mine2
  HostName 10.0.0.41
Host both
  HostName 10.0.0.42
  Port 2022
Host moved
  HostName 10.0.0.44
Host DB
  HostName 10.0.0.60
  Port 5522
  User root
Host site
  HostName site.example.com
Host new
Host a b
  HostName 10.0.0.50
Host box
Host old
  HostName 10.0.0.70
Host helper
  ProxyCommand helper %h
";
    let preview = device.preview(now);
    let seen: Vec<_> = preview.groups[0]
        .rows
        .iter()
        .map(|r| (r.name.as_str(), r.status, r.checked, r.saved_name.as_str()))
        .collect();
    assert_eq!(
        seen,
        [
            ("web1", Status::SameAsSaved, false, "web"),
            ("api", Status::Changed, true, "Interface"),
            ("mine", Status::ChangedBoth, false, "mine"),
            ("mine2", Status::Imported, false, "mine2"),
            ("both", Status::Imported, false, "both"),
            ("moved", Status::ChangedBoth, false, "moved"),
            ("DB", Status::SameName, false, "db"),
            ("site", Status::SameAsSaved, false, "Site"),
            ("new", Status::New, true, ""),
            ("a", Status::Imported, false, "a"),
            ("box", Status::Imported, false, "box"),
            ("old", Status::New, true, ""),
            ("helper", Status::Unsupported, false, ""),
        ]
    );
    let actions = |name| row(&preview, name).actions.clone();
    assert_eq!(actions("mine"), [Action::Update, Action::Add]);
    assert_eq!(actions("DB"), [Action::Add, Action::Update]);
    assert!(actions("web1").is_empty() && actions("helper").is_empty());
    assert_eq!(
        row(&preview, "mine").changes,
        [
            change(Field::Address, "100.64.0.40", "10.0.0.40"),
            change(Field::Port, "22", "2222"),
            change(Field::Route, "Home net", ""),
        ]
    );
    assert_eq!(
        row(&preview, "DB").changes,
        [change(Field::Port, "22", "5522")]
    );

    // Another answer to the question for the user name is a change.
    device.username = "you";
    let preview = device.preview(now);
    assert_eq!(
        row(&preview, "box").changes,
        [change(Field::Username, "me", "you")]
    );
    device.username = "me";

    // Whatever is chosen, what the file says is remembered from then on.
    device.choose(now, &[("mine", Action::Update), ("DB", Action::Update)]);
    let mine = device.record("mine");
    assert_eq!(
        (&mine["host"], &mine["networkId"]),
        (&json!("10.0.0.40"), &json!(""))
    );
    assert_eq!(device.record("db")["sshConfig"]["names"], json!(["DB"]));
    let preview = device.preview(now);
    assert_eq!(row(&preview, "mine").status, Status::Imported);
    assert_eq!(row(&preview, "DB").status, Status::Imported);
}

#[test]
fn saving_as_another_host_leaves_the_first_alone() {
    let mut device = Device::new(json!([
        {"id": "h", "label": "nas", "host": "10.0.0.5", "username": "root", "password": "p"},
    ]));
    let before = device.hosts[0].value();
    let text = "Host nas\n  HostName 10.0.0.6\n  User root\n";
    let done = device.choose(text, &[("nas", Action::Add)]);
    assert_eq!(done.added.len(), 1);
    assert!(device.hosts[0].value() == before);
    assert_eq!(device.hosts[1].record.host, "10.0.0.6");
    // Both have the name now. The one that leads to the same place is meant.
    let preview = device.preview(text);
    assert_eq!(row(&preview, "nas").status, Status::Imported);
    let moved = text.replace("10.0.0.6", "10.0.0.7");
    device.choose(&moved, &[("nas", Action::Update)]);
    assert!(device.hosts[0].value() == before);
    assert_eq!(device.hosts[1].record.host, "10.0.0.7");
}

#[test]
fn entries_do_not_share_a_saved_host_unless_they_are_the_same() {
    let mut device = Device::new(json!([]));
    device.accept("Host a b\n  HostName 10.0.0.1\n");
    // One line became two. The old host stays with the one that did not move.
    let split = "Host b\n  HostName 10.0.0.2\nHost a\n  HostName 10.0.0.1\n";
    let preview = device.preview(split);
    assert_eq!(row(&preview, "a").status, Status::Imported);
    assert_eq!(row(&preview, "b").status, Status::New);
    // Two entries for one place are two hosts, and are known as such the next time.
    let mut device = Device::new(json!([]));
    let text = SAVED[0].1;
    assert_eq!(device.accept(text).added.len(), 6);
    let preview = device.preview(text);
    assert!(
        preview.groups[0]
            .rows
            .iter()
            .all(|r| r.status == Status::Imported)
    );
}

/// The example with hosts that were saved in other ways.
#[test]
fn a_place_is_the_same_only_by_the_same_way() {
    let device = Device::new(json!([
        {"id": "1", "label": "web", "host": "203.0.113.10", "username": "deploy"},
        {"id": "2", "label": "database", "host": "db.example.com", "username": "root"},
        {"id": "3", "label": "lan box", "host": "192.168.1.10", "username": "root"},
        {"id": "4", "label": "far", "host": "10.0.0.9", "username": "root", "networkId": "tail"},
        {"id": "5", "label": "lost", "host": "10.0.0.40", "username": "root", "jumpHostId": "x"},
    ]));
    let preview = device.preview(SAVED[0].1);
    let seen: Vec<_> = preview.groups[0]
        .rows
        .iter()
        .map(|r| (r.name.as_str(), r.status, r.saved_name.as_str()))
        .collect();
    assert_eq!(
        seen,
        [
            ("web", Status::SameAsSaved, "web"),
            ("web-tunnel", Status::SameAsSaved, "web"),
            ("db", Status::SameAsSaved, "database"),
            ("moved", Status::New, ""),
            ("mine", Status::New, ""),
            ("inner", Status::New, ""),
        ]
    );
}

#[test]
fn a_jump_host_comes_along_once() {
    let text = "
Host gw
  HostName 198.51.100.1
  User hop
  IdentityFile ~/.ssh/gw
Host one
  HostName 10.0.0.1
  ProxyJump gw
Host two
  HostName 10.0.0.2
  ProxyJump gw
Host three
  HostName 10.0.0.3
  ProxyJump ops@gw:2200
Host four
  HostName 10.0.0.4
  ProxyCommand ssh -W %h:%p gw
";
    let mut device = Device::new(json!([]));
    let preview = device.preview(text);
    // The key of the jump host is asked for by its own row, or by the one that brings it.
    let key = SshConfigKey {
        path: "~/.ssh/gw".into(),
        name: "gw".into(),
        rows: vec![0, 3],
    };
    assert_eq!(preview.keys, [key]);
    let brings = |name| row(&preview, name).brings;
    assert_eq!(
        ["gw", "one", "three", "four"].map(brings),
        [None, Some(0), None, Some(0)]
    );
    let add = |name| (name, Action::Add);
    let done = device.choose(text, &[add("two"), add("one"), add("three")]);
    assert_eq!(done.added.len(), 5);
    assert_eq!(done.keys[0].names, ["gw", "ops@gw:2200"]);
    let gw = device.record("gw");
    assert_eq!(gw["sshConfig"]["names"], json!(["gw"]));
    assert_eq!(device.record("one")["jumpHostId"], gw["id"]);
    assert_eq!(device.record("two")["jumpHostId"], gw["id"]);
    // Used with another name and port, it is another host.
    let other = device.record("ops@gw:2200");
    assert_eq!(
        (&other["username"], &other["port"]),
        (&json!("ops"), &json!(2200))
    );
    assert_eq!(device.record("three")["jumpHostId"], other["id"]);
    let via = json!([{"host": "198.51.100.1", "port": 2200, "username": "ops"}]);
    assert_eq!(device.record("three")["sshConfig"]["via"], via);

    let preview = device.preview(text);
    assert_eq!(row(&preview, "gw").status, Status::Imported);
    assert_eq!(row(&preview, "three").status, Status::Imported);
    let done = device.accept(text);
    assert_eq!(done.added.len(), 1);
    assert_eq!(device.record("four")["jumpHostId"], gw["id"]);

    // Moved, the jump host takes those behind it along: they go by it, wherever it is.
    let moved = text.replace("198.51.100.1", "198.51.100.2");
    let preview = device.preview(&moved);
    let status = |name| row(&preview, name).status;
    assert_eq!(
        (status("gw"), status("one")),
        (Status::Changed, Status::Imported)
    );
    // This one goes by a host that is no entry, and there is none at the new place yet.
    let route = change(
        Field::Route,
        "ops@198.51.100.1:2200",
        "ops@198.51.100.2:2200",
    );
    assert_eq!(row(&preview, "three").changes, [route]);
    let new = format!("{moved}Host five\n  HostName 10.0.0.5\n  ProxyJump gw\n");
    assert_eq!(row(&device.preview(&new), "five").brings, Some(0));
    let done = device.choose(&new, &[add("five")]);
    assert_eq!((done.added.len(), done.updated.len()), (1, 1));
    assert_eq!(device.record("five")["jumpHostId"], gw["id"]);
    assert_eq!(device.record("one")["jumpHostId"], gw["id"]);
    assert_eq!(device.record("gw")["host"], "198.51.100.2");
}

#[test]
fn a_jump_host_that_was_changed_here_still_is_the_one() {
    let text = "Host gw\n  HostName 198.51.100.1\nHost one\n  HostName 10.0.0.1\n  ProxyJump gw\n";
    let mut device = Device::new(json!([]));
    device.accept(text);
    let gw = device.record("gw")["id"].clone();
    device.edit("gw", |h| {
        h.host = "100.64.0.1".into();
        h.network_id = "tail".into();
    });
    let more = format!("{text}  Port 23\nHost two\n  HostName 10.0.0.2\n  ProxyJump gw\n");
    let preview = device.preview(&more);
    assert_eq!(row(&preview, "gw").status, Status::Imported);
    // The host behind it was not touched, so its update is as usual, and keeps the way.
    assert_eq!(row(&preview, "one").status, Status::Changed);
    assert_eq!(
        row(&preview, "one").changes,
        [change(Field::Port, "22", "23")]
    );
    let done = device.accept(&more);
    assert_eq!((done.added.len(), done.updated.len()), (1, 1));
    assert_eq!(device.record("one")["jumpHostId"], gw);
    assert_eq!(device.record("two")["jumpHostId"], gw);
    // Changed in the file as well, it is up to the user. Until then those behind it use it as it is.
    let moved = more.replace("198.51.100.1", "198.51.100.9") + "Host three\n  ProxyJump gw\n";
    let preview = device.preview(&moved);
    assert_eq!(row(&preview, "gw").status, Status::ChangedBoth);
    assert_eq!(row(&preview, "one").status, Status::Imported);
    assert_eq!(row(&preview, "three").brings, None);
    assert_eq!(device.accept(&moved).added.len(), 1);
    assert_eq!(device.record("three")["jumpHostId"], gw);
    assert_eq!(device.record("gw")["host"], "100.64.0.1");
}

#[test]
fn a_jump_host_of_the_same_name_is_not_taken_for_the_one_in_the_file() {
    let mut device = Device::new(json!([{"id": "h", "label": "gw", "host": "10.9.9.9"}]));
    let text = "Host gw\n  HostName 10.0.0.1\nHost in\n  HostName 10.0.1.1\n  ProxyJump gw\n";
    let preview = device.preview(text);
    // Only the user knows, so nothing is chosen, and the jump host has to be decided on first.
    let behind = row(&preview, "in");
    assert_eq!((behind.waits_for, behind.brings), (Some(0), None));
    assert!(!row(&preview, "gw").checked && !behind.checked);
    let request = device.request(text, &[("in", Action::Add)]);
    assert_eq!(device.apply(&request), Err(Error::Invalid));
    let mut same = Device::new(json!([{"id": "h", "label": "gw", "host": "10.9.9.9"}]));
    same.choose(text, &[("in", Action::Add), ("gw", Action::Update)]);
    assert_eq!(same.record("in")["jumpHostId"], "h");
    assert_eq!(same.record("gw")["host"], "10.0.0.1");
    device.choose(text, &[("in", Action::Add), ("gw", Action::Add)]);
    let jump = device.record("in")["jumpHostId"].clone();
    let host = device.hosts.iter().find(|h| h.record.id == jump).unwrap();
    assert_eq!(host.record.host, "10.0.0.1");
    // A saved host behind that other one does not lead to the same place either.
    let device = Device::new(json!([
        {"id": "h", "label": "gw", "host": "10.9.9.9", "username": "me"},
        {"id": "i", "label": "in", "host": "10.0.1.1", "username": "me", "jumpHostId": "h"},
    ]));
    let preview = device.preview(text);
    assert_eq!(row(&preview, "in").status, Status::SameName);
    let route = change(Field::Route, "me@10.9.9.9", "me@10.0.0.1");
    assert_eq!(row(&preview, "in").changes, [route]);
}

#[test]
fn a_jump_host_is_never_one_that_leads_elsewhere() {
    // The saved host moves away in the same import that needs its old place.
    let mut device = Device::new(json!([]));
    device.accept("Host gw\n  HostName 10.0.0.1\n");
    let text = "
Host gw
  HostName 10.0.0.2
Host in
  HostName 10.0.1.1
  ProxyJump 10.0.0.1
";
    device.accept(text);
    let jump = device.record("in")["jumpHostId"].clone();
    let host = device.hosts.iter().find(|h| h.record.id == jump).unwrap();
    assert_eq!(host.record.host, "10.0.0.1");
    // One in a network of this app, or behind another host, is not what the file means either.
    let mut device = Device::new(json!([
        {"id": "1", "label": "x", "host": "10.0.0.1", "username": "me", "networkId": "tail"},
        {"id": "2", "label": "y", "host": "10.0.0.1", "username": "me", "jumpHostId": "1"},
        {"id": "3", "label": "z", "host": "10.0.0.1", "username": "you"},
    ]));
    let done = device.choose(text, &[("in", Action::Add)]);
    assert_eq!(done.added.len(), 2);
    assert_eq!(device.record("in")["jumpHostId"], json!(done.added[0]));
}

#[test]
fn a_jump_host_is_the_one_of_the_same_configuration() {
    let gw = "Host gw\n  HostName 10.0.0.2\n";
    let files = vec![
        file("one", format!("Host edge\n{gw}  ProxyJump edge\n")),
        file("two", format!("{gw}Host db\n  ProxyJump gw\n")),
    ];
    let context = SshConfigContext {
        username: "me".into(),
        ..Default::default()
    };
    let preview = preview_ssh_config(&files, &context, &[], &[]).unwrap();
    assert_eq!(row(&preview, "db").brings, Some(2));
    let mut device = Device::new(json!([]));
    let rows = preview.groups.iter().flat_map(|g| &g.rows);
    let request = SshConfigImport {
        files,
        username: "me".into(),
        choices: rows
            .map(|r| SshConfigChoice {
                row: r.id,
                action: Action::Add,
            })
            .collect(),
        revision: preview.revision,
        now: 1,
    };
    device.apply(&request).unwrap();
    let jump = device.record("db")["jumpHostId"].clone();
    let host = device.hosts.iter().find(|h| h.record.id == jump).unwrap();
    assert_eq!(host.record.host, "10.0.0.2");
    assert_eq!(host.record.jump_host_id, "");
}

#[test]
fn a_saved_jump_host_is_shown_where_it_is_now() {
    let gw = "Host gw\n  HostName 198.51.100.1\n";
    let text = format!("{gw}Host in\n  HostName 10.0.0.1\n  ProxyJump gw\n");
    let mut device = Device::new(json!([]));
    device.accept(gw);
    let request = device.request(&text, &[("in", Action::Add)]);
    assert_eq!(row(&device.preview(&text), "in").via, ["gw"]);
    device.edit("gw", |h| {
        h.host = "100.64.0.1".into();
        h.network_id = "tail".into();
    });
    assert_eq!(device.apply(&request), Err(Error::Conflict));
    let way = "Home net · me@100.64.0.1";
    assert_eq!(row(&device.preview(&text), "in").via, [way]);
    device.accept(&text);
    let id = device.record("gw")["id"].clone();
    assert_eq!(device.record("in")["jumpHostId"], id);
    // It is where a host that went another way would go from now on.
    let mut device = Device::new(json!([]));
    device.accept(&text.replace("  ProxyJump gw\n", ""));
    device.edit("gw", |h| h.port = 2200);
    let to = change(Field::Route, "", "me@198.51.100.1:2200");
    assert_eq!(row(&device.preview(&text), "in").changes, [to]);
}

#[test]
fn a_host_without_a_key_file_any_more_does_not_wait_for_one() {
    let text = "
Host a
  IdentityFile ~/.ssh/k
Host b
  IdentityFile ~/.ssh/k
";
    let mut device = Device::new(json!([]));
    let keys = device.accept(text).keys;
    use_key(&mut device.hosts, &keys[0].hosts[1..], "key").unwrap();
    let without = text.replace("IdentityFile ~/.ssh/k", "Port 2200");
    let done = device.accept(&without);
    assert_eq!((done.updated.len(), done.keys), (2, vec![]));
    assert_eq!(device.record("a")["authType"], "PASSWORD");
    let chosen = device.record("b");
    assert_eq!(
        (&chosen["authType"], &chosen["keyId"]),
        (&json!("KEY"), &json!("key"))
    );
}

#[test]
fn one_key_serves_every_host_that_names_its_file() {
    let text = "
Host a
  IdentityFile ~/.ssh/k
Host b
  IdentityFile ~/.ssh/k
Host c
  IdentityFile ~/.ssh/other
Host d
  IdentityFile ~/.ssh/k
  PubkeyAuthentication no
";
    let mut device = Device::new(json!([]));
    let rows: Vec<_> = device
        .preview(text)
        .keys
        .into_iter()
        .map(|k| k.rows)
        .collect();
    assert_eq!(rows, [vec![0, 1], vec![2]]);
    let done = device.accept(text);
    assert_eq!(
        (&done.keys[0].names, done.keys.len()),
        (&vec!["a".into(), "b".into()], 2)
    );
    assert_eq!(device.record("d")["authType"], "PASSWORD");
    device.hosts[0].record.private_key_pem = "x".into();
    use_key(&mut device.hosts, &done.keys[0].hosts, "key").unwrap();
    let key = |name| device.record(name)["keyId"].as_str().unwrap().to_owned();
    assert_eq!(["a", "b", "c", "d"].map(key), ["key", "key", "", ""]);
    assert_eq!(device.record("a")["privateKeyPem"], "");
    // Two files of one name are told apart.
    let text = "Host a\n  IdentityFile ~/x/k\nHost b\n  IdentityFile ~/y/k\n";
    let keys = Device::new(json!([])).accept(text).keys;
    let names: Vec<_> = keys.iter().map(|k| k.name.as_str()).collect();
    assert_eq!(names, ["~/x/k", "~/y/k"]);
    let gone = use_key(&mut device.hosts, &["gone".into()], "key");
    assert_eq!(gone, Err(Error::Missing));
}

#[test]
fn nothing_is_saved_that_was_not_on_the_screen() {
    let text = "Host a\n  HostName 10.0.0.1\nHost b\n  ProxyCommand x\n";
    let mut device = Device::new(json!([]));
    let request = device.request(text, &[("a", Action::Add)]);
    let refused = |device: &mut Device, change: &dyn Fn(&mut SshConfigImport), error| {
        let before = encode(&device.hosts);
        let mut request = request.clone();
        change(&mut request);
        assert_eq!(device.apply(&request), Err(error));
        assert_eq!(encode(&device.hosts), before);
    };
    refused(&mut device, &|r| r.username = "you".into(), Error::Conflict);
    refused(&mut device, &|r| r.username = " ".into(), Error::Invalid);
    refused(&mut device, &|r| r.choices[0].row = 9, Error::Invalid);
    refused(&mut device, &|r| r.choices[0].row = 1, Error::Invalid);
    refused(
        &mut device,
        &|r| r.choices[0].action = Action::Update,
        Error::Invalid,
    );
    refused(
        &mut device,
        &|r| r.choices.push(r.choices[0].clone()),
        Error::Invalid,
    );
    device.apply(&request).unwrap();
    refused(&mut device, &|_| {}, Error::Conflict);
}

#[test]
fn a_list_holds_only_as_long_as_the_hosts_stay_where_they_are() {
    let hosts = json!([
        {"id": "gw", "label": "gw", "host": "10.0.0.1", "username": "me", "networkId": "one",
         "sshConfig": {"names": ["gw"], "host": "10.0.0.1", "port": 22, "username": "me"}},
        {"id": "x", "label": "x", "host": "10.0.0.2", "username": "me"},
    ]);
    let refused = |jump: &str, name: &str, change: &dyn Fn(&mut RestoreHost)| {
        let mut device = Device::new(hosts.clone());
        // Two networks of one name look the same in the list.
        let network = |id: &str| json!({"id": id, "name": "Home net", "kind": "TAILSCALE"});
        device.networks = stored(&json!([network("one"), network("two")]));
        let text = format!("Host gw\n  HostName 10.0.0.1\nHost in\n  ProxyJump {jump}\n");
        let request = device.request(&text, &[("in", Action::Add)]);
        device.edit(name, change);
        assert_eq!(device.apply(&request), Err(Error::Conflict));
    };
    refused("gw", "gw", &|h| h.network_id = "two".into());
    // This one is used because of where it is.
    refused("10.0.0.2", "x", &|h| h.host = "10.0.0.3".into());
    refused("10.0.0.2", "x", &|h| h.jump_host_id = "gw".into());
}

#[test]
fn what_an_import_remembers_outlives_versions_that_do_not_know_it() {
    let mut device = Device::new(json!([]));
    device.accept("Host a\n  HostName 10.0.0.1\n");
    let record = device.record("a");
    assert_eq!(stored::<RestoreHost>(&json!([record]))[0].value(), record);
    // One in a shape that is not understood is kept as it is, and the host is not an imported one.
    let mut odd = record.clone();
    odd["sshConfig"]["names"] = json!("a");
    let host = &stored::<RestoreHost>(&json!([odd]))[0];
    assert!(host.record.ssh_config.is_none());
    assert_eq!(host.value(), odd);
}
