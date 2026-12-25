// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

mod import;
mod oracle;
mod samples;

use super::*;
use samples::*;

fn file(name: &str, content: impl AsRef<[u8]>) -> SshConfigFile {
    SshConfigFile {
        name: name.to_owned(),
        content: content.as_ref().to_vec(),
    }
}

fn load(files: Files, username: &str) -> (Vec<SshConfigFile>, SshConfigContext) {
    let (system, own) = files
        .iter()
        .map(|(name, text)| file(name, text))
        .partition(|f| f.name.starts_with("/etc/ssh/"));
    let context = SshConfigContext {
        username: username.to_owned(),
        system,
        ..Default::default()
    };
    (own, context)
}

fn look(files: Files, username: &str) -> SshConfigPreview {
    let (files, context) = load(files, username);
    preview_ssh_config(&files, &context, &[], &[]).unwrap()
}

fn look_at(files: &[SshConfigFile]) -> SshConfigPreview {
    preview_ssh_config(files, &SshConfigContext::default(), &[], &[]).unwrap()
}

/// A row in one line: what it is called and where it leads.
fn show(row: &SshConfigRow) -> String {
    let aliases: String = row.aliases.iter().map(|a| format!("/{a}")).collect();
    let mut line = format!(
        "{}{aliases} {}@{}:{}",
        row.name, row.username, row.address, row.port
    );
    if !row.via.is_empty() {
        line += &format!(" via {}", row.via.join(" "));
    }
    if row.status != SshConfigStatus::New {
        line += &format!(" {:?}", row.status);
    }
    line
}

fn shown(preview: &SshConfigPreview) -> Vec<String> {
    let mut out = Vec::new();
    for group in &preview.groups {
        out.push(format!("[{}]", group.name));
        out.extend(group.rows.iter().map(show));
    }
    out
}

fn row<'a>(preview: &'a SshConfigPreview, name: &str) -> &'a SshConfigRow {
    let rows = preview.groups.iter().flat_map(|g| &g.rows);
    rows.chain(&preview.code_hosts)
        .find(|r| r.name == name)
        .unwrap_or_else(|| panic!("no row {name}"))
}

fn setting(name: &str) -> Option<SshConfigProblem> {
    problem(SshConfigReason::Setting { name: name.into() })
}

fn problem(reason: SshConfigReason) -> Option<SshConfigProblem> {
    let jump = String::new();
    Some(SshConfigProblem { jump, reason })
}

#[test]
fn hosts_are_listed_with_what_applies_to_them() {
    assert_eq!(
        shown(&look(PLAIN, "me")),
        [
            "[config]",
            "web deploy@203.0.113.10:22",
            "DB root@db.example.com:2222",
            "nas.lan admin@nas.lan:22",
        ]
    );
    // One row for names that mean the same, and one for each that does not.
    assert_eq!(
        shown(&look(NAMES, "me")),
        [
            "[config]",
            "web/web.example.com/203.0.113.10 me@203.0.113.10:22",
            "node1 ops@node1:22",
            "node2 ops@node2:22",
            "node3 ops@node3:22",
            "api me@api.example.com:22",
            "api-old me@api-old.example.com:22",
        ]
    );
    assert_eq!(
        shown(&look(WILDCARDS, "me")),
        [
            "[config]",
            "gw.corp corp@198.51.100.1:22",
            "app.corp corp@app.corp:2200 via gw.corp",
            "db.corp me@db.corp:2200",
        ]
    );
    assert_eq!(
        shown(&look(ORDER, "me")),
        [
            "[config]",
            "dup me@10.8.0.1:2022",
            "only me@only:22",
            "reach me@10.8.0.3:22",
        ]
    );
    assert_eq!(shown(&look(ONE_FILE, "me")).len(), 6);
}

#[test]
fn files_with_several_hosts_are_groups() {
    let preview = look(FOLDERS, "me");
    assert_eq!(
        shown(&preview),
        [
            "[acme]",
            "acme-web me@10.1.0.1:22",
            "acme-db me@10.1.0.2:22",
            "[globex]",
            "globex-1 me@10.2.0.1:22",
            "globex-2 me@10.2.0.2:22",
            "[config]",
            "lonely me@10.3.0.1:22",
            "box me@127.0.0.1:32222 Unsupported",
            "home me@192.168.1.5:22",
        ]
    );
    assert_eq!(row(&preview, "box").problem, setting("ProxyCommand"));
    assert_eq!(preview.missing_includes, 0);
}

#[test]
fn files_known_only_by_name_find_their_place() {
    let bare = |names: &[&str]| {
        let files: Vec<_> = FOLDERS
            .iter()
            .map(|(name, text)| file(name.rsplit('/').next().unwrap(), text))
            .filter(|f| names.contains(&f.name.as_str()))
            .collect();
        preview_ssh_config(&files, &SshConfigContext::default(), &[], &[]).unwrap()
    };
    // The two files called `config` are not taken for each other.
    let all = bare(&["config", "10-acme.conf", "20-globex.conf"]);
    assert_eq!(all.missing_includes, 0);
    let names: Vec<_> = all.groups.iter().map(|g| g.name.as_str()).collect();
    assert_eq!(names, ["acme", "globex", "config"]);

    let text = [file("config", FOLDERS[0].1)];
    let alone = preview_ssh_config(&text, &SshConfigContext::default(), &[], &[]).unwrap();
    assert_eq!(alone.missing_includes, 2);
    assert_eq!(
        shown(&alone),
        ["[config]", "home @192.168.1.5:22 NeedsUsername"]
    );
    // Files that do not belong together are read one by one, and the same host is shown once.
    let two = [file("", ONE_FILE[0].1), file("other", ONE_FILE[0].1)];
    let two = preview_ssh_config(&two, &SshConfigContext::default(), &[], &[]).unwrap();
    assert_eq!(shown(&two).len(), 6);
}

#[test]
fn hosts_that_only_keep_code_are_set_aside() {
    let preview = look(CODE, "");
    assert_eq!(
        shown(&preview),
        ["[config]", "gitlab-box root@10.0.0.30:22"]
    );
    let names: Vec<_> = preview.code_hosts.iter().map(|r| r.name.as_str()).collect();
    assert_eq!(
        names,
        ["github.com", "gh-work", "github-443", "git.corp.example"]
    );
    assert!(preview.code_hosts.iter().all(|r| !r.checked));
    // Nobody is asked for a user name on their account.
    assert!(preview.without_username.is_empty());
}

#[test]
fn a_host_behind_more_than_one_other_is_not_imported() {
    let preview = look(JUMPS, "me");
    assert_eq!(
        shown(&preview),
        [
            "[config]",
            "edge hop@198.51.100.7:22",
            "bastion ops@10.9.0.1:22 via edge",
            "inner app@10.9.1.5:22 via edge bastion Unsupported",
            "inner2 app@10.9.1.6:22 via edge admin@bastion:2200 mid Unsupported",
            "oldstyle app@10.9.1.7:22 via edge bastion Unsupported",
            "oldnc app@10.9.1.10:22 via edge ops2@bastion Unsupported",
            "socks me@10.9.1.8:22 Unsupported",
            "selfloop me@10.9.1.9:22 Unsupported",
        ]
    );
    let reason = |name| row(&preview, name).problem.clone();
    let chain = |count| problem(SshConfigReason::JumpChain { count });
    assert_eq!((reason("inner"), reason("inner2")), (chain(2), chain(3)));
    assert_eq!(reason("selfloop"), problem(SshConfigReason::JumpLoop));
    assert_eq!(reason("socks"), setting("ProxyCommand"));
}

#[test]
fn a_condition_that_needs_a_command_only_matters_where_it_decides() {
    let preview = look(EXEC, "");
    assert_eq!(row(&preview, "office").problem, setting("Match exec"));
    assert_eq!(row(&preview, "pub").status, SshConfigStatus::New);
    // What an open condition includes is no more certain than the condition.
    let files = [
        file(
            "~/.ssh/config",
            "Host a\n  Port 1\nMatch exec x\n  Include more\nHost b\n",
        ),
        file("~/.ssh/more", "Host a\n  Port 2\n  User u\n"),
    ];
    let context = SshConfigContext::default();
    let preview = preview_ssh_config(&files, &context, &[], &[]).unwrap();
    assert_eq!(row(&preview, "a").problem, setting("Match exec"));
    assert_eq!(row(&preview, "b").status, SshConfigStatus::NeedsUsername);
}

#[test]
fn what_cannot_be_carried_out_is_told_apart_from_what_has_no_effect() {
    let keys = look(KEYS, "me");
    assert_eq!(row(&keys, "cert").problem, setting("CertificateFile"));
    assert_eq!(row(&keys, "token").problem, setting("PKCS11Provider"));
    let files: Vec<_> = keys.keys.iter().map(|k| k.path.as_str()).collect();
    assert_eq!(files, ["~/.ssh/work.pub", "~/.ssh/k1"]);
    assert_eq!(keys.unused, ["IdentityAgent", "IdentityFile"]);
    // Each is named once, and only for hosts that can be imported.
    let ignored = ["StrictHostKeyChecking", "UserKnownHostsFile"];
    assert_eq!(look(MACHINE, "").unused, ignored);
    let ignored = [
        "LocalForward",
        "RemoteForward",
        "DynamicForward",
        "SessionType",
        "ForwardAgent",
        "SetEnv",
    ];
    assert_eq!(look(EXTRAS, "").unused, ignored);

    // What a distribution sets for every host is no news.
    let system = look(SYSTEM, "");
    assert_eq!(shown(&system), ["[config]", "srv me@srv.example.com:22"]);
    assert!(system.unused.is_empty());
    assert!(system.skipped.is_empty());
}

#[test]
fn lines_that_make_no_sense_cost_no_more_than_they_have_to() {
    let preview = look(BROKEN, "me");
    assert_eq!(
        shown(&preview),
        [
            "[config]",
            "first me@10.0.0.1:22",
            "second me@10.0.0.2:22",
            "fourth me@10.0.0.4:22"
        ]
    );
    let skipped = SshConfigSkipped {
        file: "~/.ssh/config".into(),
        lines: vec![4, 7],
    };
    assert_eq!(preview.skipped, [skipped]);
    assert_eq!(preview.missing_includes, 1);

    // A host is not imported when the line that is lost could have led it elsewhere.
    let read = |text: &str| {
        let files = [file("config", text)];
        let context = SshConfigContext {
            username: "me".into(),
            ..Default::default()
        };
        preview_ssh_config(&files, &context, &[], &[]).unwrap()
    };
    let lost = |name: &str, line| {
        problem(SshConfigReason::Line {
            name: name.into(),
            file: "config".into(),
            line,
        })
    };
    for (line, name) in [
        ("Port 22x", "Port"),
        ("Port 22 23", "Port"),
        ("HostName 10.0.0.1 10.0.0.2", "HostName"),
        ("HostName \"10.0.0.1", "HostName"),
        ("HostName %n.example", "HostName"),
        ("User ${LOGNAME}", "User"),
        ("ProxyJump @b", "ProxyJump"),
    ] {
        let preview = read(&format!("Host a\n  {line}\nHost b\n  Port 23\n"));
        assert_eq!(row(&preview, "a").problem, lost(name, 2), "{line}");
        assert_eq!(row(&preview, "b").problem, None, "{line}");
        assert_eq!(preview.skipped[0].lines, [2], "{line}");
    }
    let preview = read("Host \"x*\n  ProxyJump gw\nHost a\nHost b\n  ProxyJump none\n");
    assert_eq!(row(&preview, "a").problem, lost("Match", 1));
    let preview = read("Host \"x y\n  ProxyJump gw\nHost a\n");
    assert_eq!(row(&preview, "a").problem, None);
    // Something after the first value of a setting does not matter.
    let preview = read("Host a\n  Port 23\nHost *\n  Port x\n");
    assert_eq!(row(&preview, "a").problem, None);
    assert!(
        read("IgnoreUnknown Fut*\nFuture yes\nHost a\n")
            .skipped
            .is_empty()
    );
}

#[test]
fn the_user_name_is_asked_for_once_for_all_that_need_it() {
    let files = [file(
        "config",
        "
Host gw
  HostName 198.51.100.1
Host behind
  User app
  ProxyJump gw
Match user bob
  Port 2200
Host known
  User bob
Host open
",
    )];
    let read = |username: &str| {
        let context = SshConfigContext {
            username: username.into(),
            ..Default::default()
        };
        preview_ssh_config(&files, &context, &[], &[]).unwrap()
    };
    let asked = read("");
    // `known` says its user name too late for the condition, which then goes by the usual one.
    let names = ["gw", "known", "open"];
    assert_eq!(asked.without_username, names);
    assert_eq!(read("bob").without_username, names);
    assert_eq!(row(&asked, "behind").status, SshConfigStatus::NeedsUsername);
    assert!(row(&asked, "open").actions.is_empty());
    assert_eq!(
        shown(&read("bob")),
        [
            "[config]",
            "gw bob@198.51.100.1:2200",
            "behind app@behind:22 via gw",
            "known bob@known:2200",
            "open bob@open:2200",
        ]
    );
}

#[test]
fn a_verdict_that_depends_on_the_user_name_waits_for_it() {
    const TEXT: &str = "
Host web
Host own
  User app
  ProxyCommand nc %h %p
Host in
  User app
  ProxyJump gw
Host far
  User app
  ProxyJump %r@web
Host named
  ProxyJump %r@web
Host gw
Match originalhost web !user deploy
  ProxyCommand nc %h %p
Match originalhost gw !user deploy
  ProxyJump web
";
    let state = |username: &str| {
        let preview = look(&[("config", TEXT)], username);
        let rows = preview.groups.into_iter().flat_map(|g| g.rows);
        let states = rows.map(|r| (r.name, r.status, r.problem.is_some()));
        (preview.without_username, states.collect::<Vec<_>>())
    };
    use SshConfigStatus::{NeedsUsername, New, Unsupported};
    let states = |all: [(SshConfigStatus, bool); 6]| {
        let names = ["web", "own", "in", "far", "named", "gw"];
        let all = names.into_iter().zip(all);
        all.map(|(n, (s, p))| (n.to_owned(), s, p))
            .collect::<Vec<_>>()
    };
    let (asked, open) = state("");
    assert_eq!(asked, ["web", "named", "gw"]);
    let waits = (NeedsUsername, false);
    let never = (Unsupported, true);
    // `far` goes by a host with a user name of its own, for which the condition is settled.
    assert_eq!(open, states([waits, never, waits, never, waits, waits]));
    let fine = (New, false);
    let deploy = state("deploy").1;
    assert_eq!(deploy, states([fine, never, fine, never, fine, fine]));
    assert_eq!(state("bob").1, states([never; 6]));

    // Somebody has to be named, also if the jump host is not in the list.
    let hidden = look(
        &[(
            "config",
            "
Host in
  User app
  ProxyJump 10.0.0.9
Match host 10.0.0.9 !user deploy
  ProxyCommand nc %h %p
",
        )],
        "",
    );
    assert_eq!(hidden.without_username, ["in"]);
}

#[test]
fn a_file_too_deep_to_be_read_is_said_to_be_missing() {
    let read = |files: usize| {
        let name = |i: usize| {
            if i == 0 {
                "config".to_owned()
            } else {
                format!("f{i}")
            }
        };
        let files: Vec<_> = (0..files)
            .map(|i| file(&name(i), format!("Host web\nInclude f{}\n", i + 1)))
            .chain([file(&name(files), "Port 2200\n")])
            .collect();
        look_at(&files)
    };
    let all = read(15);
    assert_eq!((all.missing_includes, row(&all, "web").port), (0, 2200));
    let cut = read(16);
    assert_eq!((cut.missing_includes, row(&cut, "web").port), (1, 22));
}

#[test]
fn unusual_input_is_read_in_reasonable_time() {
    let context = SshConfigContext {
        username: "me".into(),
        ..Default::default()
    };
    let read = |files: &[SshConfigFile]| preview_ssh_config(files, &context, &[], &[]);
    let one = |content: Vec<u8>| read(&[file("config", content)]);

    let crlf = one(PLAIN[0].1.replace('\n', "\r\n").into()).unwrap();
    assert_eq!(shown(&crlf), shown(&look(PLAIN, "me")));
    let torn = one(b"Host a\n  User \xff\xfe\n  # \xe5\nHost b\n  HostName 10.0.0.1\n".to_vec());
    assert_eq!(shown(&torn.unwrap()).len(), 3);
    let (word, words) = ("x".repeat(400_000), "a ".repeat(500_000));
    assert!(
        one(format!("Host {word}\n  HostName {word}\n").into())
            .unwrap()
            .groups
            .is_empty()
    );
    assert_eq!(
        shown(&one(format!("Host {words}\n").into()).unwrap()).len(),
        2
    );
    let names: String = (0..150_000).map(|i| format!("{i} ")).collect();
    assert_eq!(
        one(format!("Host {names}\n").into()),
        Err(SshConfigError::TooLarge)
    );
    assert_eq!(one(vec![b'x'; 2_000_000]), Err(SshConfigError::TooLarge));
    assert!(
        one((0..=255).cycle().take(100_000).collect())
            .unwrap()
            .groups
            .is_empty()
    );

    let many: String = (0..3_000)
        .map(|i| {
            format!(
                "Host h{i}\n  HostName 10.0.{}.{}\n  ProxyJump gw\n",
                i / 250,
                i % 250
            )
        })
        .collect();
    let many = one(format!("{many}Host gw\nHost *\n  ServerAliveInterval 5\n").into()).unwrap();
    assert_eq!(many.groups[0].rows.len(), 3_001);

    // Each host goes by the next. No route is followed that far.
    let chain: String = (0..500)
        .map(|i| format!("Host c{i}\n  ProxyJump c{}\n", i + 1))
        .collect();
    let chain = one(chain.into()).unwrap();
    assert_eq!(
        row(&chain, "c0").problem,
        problem(SshConfigReason::JumpChain { count: 9 })
    );

    let circle = [
        file("a", "Include b\nHost one\n"),
        file("b", "Include a\nHost two\n"),
        file("c", "Include c\nHost three\n"),
    ];
    let circle = read(&circle).unwrap();
    assert_eq!(shown(&circle).len(), 4);
    let every: Vec<_> = (0..16)
        .map(|i| file(&format!("f{i}"), "Include *\nInclude *\n"))
        .collect();
    assert_eq!(read(&every), Err(SshConfigError::TooLarge));
}
