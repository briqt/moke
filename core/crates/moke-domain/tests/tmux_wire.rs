// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

const P: &str = "__MOKE_TMUX_V1__|";
const BOOT: &str = "0123abcd-0123-4567-89ab-0123456789ab";
const NONCE: &str = "0123456789abcdef0123456789abcdef";

fn wrap(begin: &str, rows: &[&str], end: &str) -> String {
    let mut s = String::from("motd line\n");
    s += &format!("{P}{begin}\n");
    for r in rows {
        s += &format!("{P}{r}\n");
    }
    s += &format!("{P}{end}\n");
    s
}

fn ready_rows() -> Vec<String> {
    vec![
        format!("PEER|{BOOT}"),
        format!("OWNER|{NONCE}|4242|1000|777|/dev/pts/3"),
        "DEFAULT_SOCKET|/tmp/tmux-1000/default".into(),
        format!("SERVER|100|1700000000|555|2049|9876|{BOOT}|/tmp/tmux-1000/default"),
        "SESSION|$0|1700000001|2|1|main".into(),
        "CLIENT|300|1700000002|$0|/dev/pts/4".into(),
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|a%7Cb%25|/home/u|1|-bash|1".into(),
        "TERM|xterm-256color".into(),
        "KIND|READY".into(),
    ]
}

fn observation(rows: &[String]) -> Option<TmuxWireObservation> {
    let refs: Vec<&str> = rows.iter().map(String::as_str).collect();
    tmux_parse_observation(&wrap("BEGIN|req", &refs, "END|req|0"), "req")
}

#[test]
fn ready_observation_decodes_every_record() {
    let o = observation(&ready_rows()).expect("valid frame");
    assert_eq!(o.kind, TmuxWireKind::Ready);
    assert_eq!(o.server.as_ref().unwrap().started_ticks, 555);
    assert_eq!(o.sessions.len(), 1);
    let pane = o.clients[1].pane.as_ref().unwrap();
    assert_eq!(pane.title, "a|b%");
    assert_eq!(pane.path.as_deref(), Some("/home/u"));
    assert_eq!(pane.command.as_deref(), Some("-bash"));
    assert!(pane.in_mode);
    assert_eq!(pane.window_panes, 1);
    assert_eq!(o.owner.unwrap().pid, 4242);
}

#[test]
fn a_session_tells_what_goes_on_in_it() {
    let doing = |title: &str, path: &str, command: &str| {
        let mut rows = ready_rows();
        rows.insert(
            5,
            format!("SESSION_PANE|$0|1700000001|{title}|{path}|{command}"),
        );
        let seen = observation(&rows).expect("the list stands");
        seen.sessions[0].doing.clone()
    };
    let long = "x".repeat(300);
    for (title, path, command, expected) in [
        ("⚠ a%7Cb 50%25", "/srv", "node", Some("⚠ a|b 50%")),
        ("", "/srv", "make", Some("make")),
        ("  ", "/srv", "/usr/bin/psql", Some("psql")),
        ("", "/srv/docs", "bash", Some("/srv/docs")),
        ("", "/srv/docs", "-zsh", Some("/srv/docs")),
        ("", "", "fish", None),
        ("", "", "", None),
        // What cannot be shown gives way to the next.
        ("a\u{2028}b", "/srv", "make", Some("make")),
        ("a%zz", "/srv", "make", Some("make")),
        ("", "relative", "sh", None),
        (&long, "/srv", "make", Some(&long[..200])),
    ] {
        let told = doing(title, path, command);
        assert_eq!(told.as_deref(), expected, "{title:?} {path:?} {command:?}");
    }
    assert_eq!(observation(&ready_rows()).unwrap().sessions[0].doing, None);
}

#[test]
fn what_goes_on_never_costs_the_list() {
    // Another session, the same one born again, too few fields and too many.
    for row in [
        "SESSION_PANE|$9|1700000001|t|/srv|make",
        "SESSION_PANE|$0|1700000009|t|/srv|make",
        "SESSION_PANE|$0|1700000001|t",
        "SESSION_PANE|$0|1700000001|t|/srv|make|1",
        "SESSION_PANE|$0||t|/srv|make",
        "SESSION_PANE",
    ] {
        let mut rows = ready_rows();
        rows.insert(5, row.into());
        assert_eq!(observation(&rows).expect(row).sessions[0].doing, None);
    }
}

#[test]
fn any_inconsistency_rejects_the_whole_frame() {
    let base = ready_rows();
    let mutate = |i: usize, row: &str| {
        let mut rows = base.clone();
        rows[i] = row.into();
        rows
    };
    // KIND must be last, records are unique, sessions must back every client.
    let mut late = base.clone();
    late.push("TERM|vt100".into());
    assert!(observation(&late).is_none());
    assert!(observation(&mutate(4, "SESSION|$1|1700000001|2|1|main")).is_none());
    assert!(observation(&mutate(5, "CLIENT|300|1700000002|$0|/dev/ttys4")).is_none());
    assert!(
        observation(&mutate(
            6,
            "CLIENT_PANE|301|1|$0|1700000001|/dev/pts/5|%1|a%7|/x|0|sh|1"
        ))
        .is_none()
    );
    assert!(observation(&mutate(0, "PEER|0123abcd-0123-4567-89ab-0123456789ac")).is_none());
    // The mode flag and the pane count are wire syntax, and the row has exactly its fields.
    for row in [
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|2|sh|1",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0|sh",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0|sh|0",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0|sh|",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0|sh|-1",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0|sh|1|x",
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0|s%h|1",
    ] {
        assert!(observation(&mutate(6, row)).is_none(), "{row}");
    }
    let o = observation(&mutate(
        6,
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|t|/x|0||2",
    ))
    .unwrap();
    let pane = o.clients[1].pane.as_ref().unwrap();
    assert_eq!(
        (pane.command.as_deref(), pane.in_mode, pane.window_panes),
        (None, false, 2)
    );
    // Unsafe optional pane text withdraws only the pane sample.
    let o = observation(&mutate(
        6,
        "CLIENT_PANE|301|1700000003|$0|1700000001|/dev/pts/5|%1|bad\u{2028}|/home/u|0|sh|1",
    ))
    .unwrap();
    assert!(o.clients[1].pane.is_none());
    // The end marker must be followed by a newline, and controls are rejected.
    let refs: Vec<&str> = base.iter().map(String::as_str).collect();
    let framed = wrap("BEGIN|req", &refs, "END|req|0");
    assert!(tmux_parse_observation(framed.trim_end(), "req").is_none());
    assert!(tmux_parse_observation(&framed.replace("motd", "mo\u{7}td"), "req").is_none());
    assert!(tmux_parse_observation(&framed.replace('\n', "\r\n"), "req").is_some());
    assert!(tmux_parse_observation(&framed, "bad id").is_none());
}

#[test]
fn non_ready_kinds_carry_no_server_state() {
    let rows = vec![
        format!("PEER|{BOOT}"),
        "DEFAULT_SOCKET|/tmp/tmux-1000/default".into(),
        "KIND|NO_SERVER".into(),
    ];
    assert_eq!(observation(&rows).unwrap().kind, TmuxWireKind::NoServer);
    assert!(observation(&rows[1..]).is_none());
    let mut with_term = rows.clone();
    with_term.insert(2, "TERM|xterm".into());
    assert!(observation(&with_term).is_none());
    let darwin = vec![
        format!("PEER|{BOOT}"),
        format!("OWNER|{NONCE}|42|501|-1700000000000|/dev/ttys001"),
        "KIND|UNSUPPORTED".into(),
    ];
    assert!(observation(&darwin).is_some());
}

#[test]
fn operations_and_directories() {
    let created = wrap(
        "OP_BEGIN",
        &[
            "RESULT|OK",
            &format!("SERVER|100|1700000000|555|2049|9876|{BOOT}|/tmp/s"),
            "CREATED|$3|1700000009|1|0|work",
            "DETAIL|made",
        ],
        "OP_END|0",
    );
    let op = tmux_parse_operation(&created).unwrap();
    assert_eq!(op.code, TmuxWireCode::Ok);
    assert_eq!(op.created.unwrap().name, "work");
    assert!(tmux_parse_operation(&created.replace("RESULT|OK", "RESULT|STALE")).is_none());
    assert_eq!(
        tmux_parse_operation(&wrap(
            "OP_BEGIN",
            &["RESULT|EXISTS", "DETAIL|a", "DETAIL|b"],
            "OP_END|0"
        ))
        .unwrap()
        .output,
        "a\nb"
    );

    let owner = format!("OWNER|{NONCE}|4242|1000|777|/dev/pts/3");
    let shell = wrap(
        "SHELL_CWD_BEGIN",
        &[&owner, "PATH|/home/u"],
        "SHELL_CWD_END|0",
    );
    assert_eq!(
        tmux_parse_shell_cwd(&shell, NONCE, None).as_deref(),
        Some("/home/u")
    );
    let expected = TmuxWireOwner {
        nonce: NONCE.into(),
        pid: 4242,
        uid: 1000,
        started_ticks: 777,
        tty: "/dev/pts/3".into(),
    };
    assert!(tmux_parse_shell_cwd(&shell, NONCE, Some(&expected)).is_some());
    let other = TmuxWireOwner {
        pid: 4243,
        ..expected
    };
    assert!(tmux_parse_shell_cwd(&shell, NONCE, Some(&other)).is_none());
    assert!(tmux_parse_shell_cwd(&shell, &NONCE.replace('0', "1"), None).is_none());
}
