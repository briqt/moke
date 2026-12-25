// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{TmuxSessionRef, TmuxSystem, TmuxWireClientId, TmuxWireServer, tmux_plan::*};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;

const NONCE: &str = "0123456789abcdef0123456789abcdef";
const BOOT: &str = "01234567-89ab-cdef-0123-456789abcdef";
const SOCKET: &str = "/tmp/old '套接字' $1";
const NAME: &str = "工作 区 'a' $1 #{}";

fn target(birth: i64) -> TmuxSessionRef {
    TmuxSessionRef {
        server: TmuxWireServer {
            pid: 123,
            started: 456,
            socket_path: SOCKET.into(),
            boot_id: BOOT.into(),
            started_ticks: birth,
            socket_device: 7,
            socket_inode: 8,
        },
        id: "$4".into(),
        created: 789,
        name: "old".into(),
    }
}

// Compare the complete UTF-8 output, including the nested shell quoting,
// without duplicating the embedded scripts for every sample.
#[test]
fn command_bytes_match_reference() {
    let mut rows = BTreeMap::new();
    let mut record = |key: &str, command: Option<String>| {
        let bytes = command.unwrap_or_else(|| panic!("missing plan: {key}"));
        let size = bytes.len();
        let digest = Sha256::digest(bytes.as_bytes());
        assert!(
            rows.insert(key.to_string(), format!("{key}\t{size}\t{digest:x}"))
                .is_none()
        );
    };
    record("capability", Some(capability()));
    record("shell", launch(NONCE, None));
    record("empty", launch(NONCE, Some("")));
    record("command", launch(NONCE, Some("printf '你好'\necho $1")));
    record("observe", observe("r1", None, false, None, None, None));
    record("pending", observe("r1", None, true, None, None, None));
    record(
        "optional",
        observe("r1", Some(NONCE), false, Some(SOCKET), None, None),
    );
    record("create", create(NAME, None));
    record("pinned", create(NAME, Some(SOCKET)));
    record("cwd", shell_cwd(NONCE));
    record("restore", restore(NAME, None, None, false));
    record("ms", restore(NAME, Some("vt100"), Some(SOCKET), true));
    record("missing", guard_peer(None, true, Some(BOOT), "true"));
    record(
        "ssh-guard",
        guard_peer(Some(NONCE), false, Some(BOOT), "true"),
    );
    record("unknown", guard_peer(Some(NONCE), true, None, "true"));
    for (os, birth, tty) in [
        ("linux", 810, "/dev/pts/2"),
        ("darwin", -8123456, "/dev/ttys002"),
    ] {
        let t = target(birth);
        let client = TmuxWireClientId {
            pid: 24,
            created: 66,
            tty: tty.into(),
        };
        let mut case = |id: &str, value| record(&format!("{os}-{id}"), value);
        let system = Some(match os {
            "linux" => TmuxSystem::Linux,
            _ => TmuxSystem::Darwin,
        });
        case("alone", observe("r1", None, false, None, None, system));
        case(
            "read",
            observe("r2", Some(NONCE), true, None, Some(&t.server), system),
        );
        case(
            "prior",
            observe("r2", Some(NONCE), true, None, Some(&t.server), None),
        );
        case("rename", rename(&t, NAME));
        case("detach", detach(&t));
        case("kill", kill(&t, false));
        case("scroll", scroll_setup(&t, &client));
        case("open", open(&t, false, Some("bad term"), false));
        case("take", open(&t, true, Some("custom"), true));
        case(
            "guard",
            guard_peer(Some(NONCE), true, Some(BOOT), &kill(&t, false).unwrap()),
        );
    }
    for line in include_str!("fixtures/tmux-plan/commands.tsv")
        .lines()
        .skip(1)
    {
        let (name, _) = line.split_once('\t').unwrap();
        assert_eq!(rows.remove(name).as_deref(), Some(line), "{name}");
    }
    assert!(rows.is_empty());
}

// Without -N, which old versions do not know, these are what never starts a
// server by itself. Anything else has to be meant to start one.
#[test]
fn only_creation_gives_a_command_that_can_start_a_server() {
    let t = target(810);
    let client = TmuxWireClientId {
        pid: 24,
        created: 66,
        tty: "/dev/pts/2".into(),
    };
    let plans = [
        capability(),
        launch(NONCE, None).unwrap(),
        observe("r1", Some(NONCE), true, None, Some(&t.server), None).unwrap(),
        rename(&t, NAME).unwrap(),
        detach(&t).unwrap(),
        kill(&t, false).unwrap(),
        kill(&t, true).unwrap(),
        scroll_setup(&t, &client).unwrap(),
        open(&t, true, None, true).unwrap(),
        restore(NAME, None, None, true).unwrap(),
        guard_peer(Some(NONCE), true, Some(BOOT), "true").unwrap(),
        create(NAME, None).unwrap(),
    ];
    let quiet = [
        "display-message",
        "list-sessions",
        "list-clients",
        "if-shell",
        "has-session",
        "show-options",
        "set-option",
        "kill-server",
    ];
    let mut creations = 0;
    for plan in plans {
        for call in plan.split("tmux ").skip(1) {
            let mut words = call.split_whitespace();
            let (flag, rest) = (words.next().unwrap(), words.collect::<Vec<_>>());
            match flag {
                "$moke_no_start" => {
                    let socket = rest.iter().position(|w| *w == "-S").unwrap();
                    assert!(quiet.contains(&rest[socket + 2]), "{call:.80}");
                }
                "-u" if rest[0] == "-f" => {
                    assert_eq!(rest[1..3], ["/dev/null", "-S"]);
                    assert!(rest[3].starts_with("\"$moke_probe_dir/"));
                }
                "-u" => {
                    assert_eq!(rest[..3], ["-S", "\"$moke_socket\"", "new-session"]);
                    creations += 1;
                }
                "-N" | "-V" => assert!(call.starts_with("-N -V ") || call.starts_with("-V ")),
                _ => assert!(
                    !flag.starts_with('-') && !flag.starts_with('$'),
                    "{call:.80}"
                ),
            }
        }
    }
    assert_eq!(creations, 1);
}

#[test]
fn reject_invalid_inputs_before_execution() {
    let t = target(810);
    for name in ["", "line\nbreak", "bad:name", "bad.name", "bad\0name"] {
        assert!(create(name, None).is_none());
        assert!(rename(&t, name).is_none());
        assert!(restore(name, None, None, false).is_none());
    }
    assert!(observe("r\n1", None, false, None, None, None).is_none());
    assert!(observe("r1", Some("bad"), false, None, None, None).is_none());
    assert!(observe("r1", None, false, Some("/other"), Some(&t.server), None).is_none());
    assert!(launch("bad", None).is_none());
    assert!(launch("x;bad", None).is_none());
    assert!(shell_cwd("bad").is_none());
    assert!(
        guard_peer(None, false, Some("bad"), "UNREACHABLE")
            .is_some_and(|s| !s.contains("UNREACHABLE"))
    );
    for path in ["relative", "/bad\npath"] {
        assert!(observe("r1", None, false, Some(path), None, None).is_none());
        assert!(create(NAME, Some(path)).is_none());
        assert!(restore(NAME, None, Some(path), false).is_none());
    }

    let client = TmuxWireClientId {
        pid: 24,
        created: 66,
        tty: "/dev/pts/8".into(),
    };
    let bad_pid = TmuxWireClientId {
        pid: 0,
        ..client.clone()
    };
    assert!(scroll_setup(&t, &bad_pid).is_none());

    let weak_servers: &[fn(&mut TmuxWireServer)] = &[
        |s| s.pid = 1,
        |s| s.started = 0,
        |s| s.started_ticks = 0,
        |s| s.socket_inode = 0,
        |s| s.socket_device = -1,
        |s| s.boot_id.clear(),
        |s| s.boot_id = "not-a-boot".into(),
        |s| s.socket_path = "relative".into(),
        |s| s.socket_path = "/bad\npath".into(),
    ];
    for weaken in weak_servers {
        let mut bad = t.clone();
        weaken(&mut bad.server);
        assert!(
            observe("r1", None, false, None, Some(&bad.server), None).is_none(),
            "{bad:?}"
        );
        assert!(open(&bad, false, None, false).is_none(), "{bad:?}");
        assert!(scroll_setup(&bad, &client).is_none(), "{bad:?}");
    }
    let bad_id = TmuxSessionRef {
        id: "$4;other".into(),
        ..t
    };
    assert!(kill(&bad_id, false).is_none());
    assert!(kill(&bad_id, true).is_none());
}

#[test]
fn kill_only_if_alone_adds_attached_client_guard() {
    let t = target(810);
    let base = "#{&&:#{==:#{pid},123},#{&&:#{==:#{start_time},456},#{&&:#{==:#{session_id},$4},#{==:#{session_created},789}}}}";
    let unguarded = kill(&t, false).unwrap();
    assert!(unguarded.contains(base));
    assert!(!unguarded.contains("session_attached"));

    let guarded = kill(&t, true).unwrap();
    let expected = format!("#{{&&:{base},#{{==:#{{session_attached}},1}}}}");
    assert!(guarded.contains(&expected));
}
