// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

const BOOT: &str = "0123abcd-0123-4567-89ab-0123456789ab";
const NONCE: &str = "0123456789abcdef0123456789abcdef";

fn scope() -> TmuxScope {
    TmuxScope {
        target_stamp: "target".into(),
        connection_id: "connection".into(),
        network_epoch: 2,
    }
}

fn server() -> TmuxWireServer {
    TmuxWireServer {
        pid: 4242,
        started: 1_700_000_000,
        socket_path: "/tmp/tmux-1000/default".into(),
        boot_id: BOOT.into(),
        started_ticks: 12345,
        socket_device: 64769,
        socket_inode: 99,
    }
}

fn owner() -> TmuxWireOwner {
    TmuxWireOwner {
        nonce: NONCE.into(),
        pid: 321,
        uid: 1000,
        started_ticks: 777,
        tty: "/dev/pts/1".into(),
    }
}

fn client() -> TmuxWireClientId {
    TmuxWireClientId {
        pid: 100,
        created: 1_700_000_100,
        tty: "/dev/pts/1".into(),
    }
}

fn row(id: &str, name: &str, clients: i32, created: i64) -> TmuxWireSession {
    TmuxWireSession {
        id: id.into(),
        name: name.into(),
        windows: 1,
        clients,
        created,
        doing: None,
    }
}

fn binding(session: &TmuxWireSession) -> TmuxBinding {
    TmuxBinding {
        scope: scope(),
        owner: owner(),
        client: client(),
        session: TmuxSessionRef {
            server: server(),
            id: session.id.clone(),
            created: session.created,
            name: session.name.clone(),
        },
    }
}

fn attached() -> SessionTmuxState {
    let main = row("$0", "main", 3, 1_700_000_001);
    let other = row("$1", "other", 1, 1_700_000_002);
    let observation = TmuxWireObservation {
        kind: TmuxWireKind::Ready,
        owner: Some(owner()),
        server: Some(server()),
        sessions: vec![main.clone(), other.clone()],
        clients: vec![TmuxWireClient {
            identity: client(),
            session_id: main.id.clone(),
            session_created: None,
            pane: None,
        }],
        term: None,
        error: None,
        peer_boot_id: Some(BOOT.into()),
        default_socket_path: Some("/tmp/tmux-1000/default".into()),
    };
    SessionTmuxState {
        snapshot: Some(TmuxSnapshot {
            scope: scope(),
            generation: 1,
            observation,
            verified: true,
        }),
        presence: SessionTmuxPresence::Attached {
            binding: binding(&main),
        },
        last_binding: Some(binding(&main)),
        sessions: vec![main, other],
        restore_missing: false,
        target_changed: false,
        not_installed: false,
        can_manage: true,
    }
}

fn plain() -> SessionTmuxState {
    SessionTmuxState {
        snapshot: None,
        presence: SessionTmuxPresence::Pending,
        last_binding: None,
        sessions: vec![],
        restore_missing: false,
        target_changed: false,
        not_installed: false,
        can_manage: false,
    }
}

#[test]
fn safe_text_counts_utf16_and_rejects_controls_and_separators() {
    assert!(session_safe_text(
        &"x".repeat(SESSION_TITLE_LIMIT),
        SESSION_TITLE_LIMIT
    ));
    assert!(!session_safe_text(
        &"x".repeat(SESSION_TITLE_LIMIT + 1),
        SESSION_TITLE_LIMIT
    ));
    assert!(session_safe_text(&"😀".repeat(2048), SESSION_TITLE_LIMIT));
    assert!(!session_safe_text(
        &format!("x{}", "😀".repeat(2048)),
        SESSION_TITLE_LIMIT
    ));
    assert!(session_safe_text("名前 tab", 10));
    for bad in [
        "a\u{7}b",
        "a\u{85}b",
        "a\u{9f}b",
        "a\u{2028}b",
        "a\u{2029}b",
        "a\tb",
        "\u{7f}",
    ] {
        assert!(!session_safe_text(bad, 100), "{bad:?}");
    }
}

#[test]
fn user_values_trim_like_the_app_and_blank_restores_automatic() {
    assert_eq!(session_user_value(None), None);
    assert_eq!(session_user_value(Some(" \n\t\u{3000}\u{a0}")), None);
    assert_eq!(
        session_user_value(Some("\u{2007} title \u{1f}")),
        Some("title".into())
    );
    // Not whitespace for the app: NEL and the zero-width space stay.
    assert_eq!(session_user_value(Some("\u{85}")), Some("\u{85}".into()));
    assert_eq!(
        session_user_value(Some("\u{200b}")),
        Some("\u{200b}".into())
    );
}

#[test]
fn display_keeps_prefix_and_title_independent() {
    let d = |p, t, ap, at| session_display_title(p, t, ap, at, None, false);
    assert_eq!(
        d(Some("user prefix"), None, "tmux", "pane"),
        "user prefix · pane"
    );
    assert_eq!(
        d(None, Some("user title"), "tmux", "pane"),
        "tmux · user title"
    );
    assert_eq!(
        d(Some("  "), Some("user title"), "tmux", "pane"),
        "tmux · user title"
    );
    assert_eq!(
        d(Some("user prefix"), Some(" "), "tmux", "pane"),
        "user prefix · pane"
    );
    assert_eq!(d(None, None, "", "pane"), "pane");
    assert_eq!(d(None, Some(" user title "), "", "pane"), "user title");
    assert_eq!(d(None, None, " ", "pane"), "  · pane");
}

#[test]
fn copy_mark_decorates_only_a_colliding_automatic_title() {
    assert_eq!(
        session_main_title("work", None, Some("(2)"), true),
        "work (2)"
    );
    assert_eq!(session_main_title("work", None, Some("(2)"), false), "work");
    assert_eq!(session_main_title("work", None, Some(" "), true), "work");
    assert_eq!(session_main_title("work", None, None, true), "work");
    assert_eq!(
        session_main_title("work", Some("API"), Some("(2)"), true),
        "API"
    );
    assert_eq!(
        session_display_title(Some("p"), None, "tmux", "work", Some("(2)"), true),
        "p · work (2)"
    );
}

#[test]
fn mosh_prefixes_are_removed_in_any_case_and_spacing() {
    for (raw, want) in [
        ("[mosh] root@server", "root@server"),
        ("[MOSH]root@server", "root@server"),
        ("[Mosh] · [mosh].. task", "task"),
        ("[moſh] task", "task"),
        ("[mosh]\u{b}\u{c}\r\ntask", "task"),
        ("[mosh]", ""),
        ("[mosh] ", ""),
        ("  [mosh] task", "[mosh] task"),
        ("[mosh]\u{a0}task", "task"),
        ("[mosh]\u{3000}task", "task"),
        ("task [mosh]", "task [mosh]"),
        ("[mosh] bad\u{1b}title", ""),
        ("[mos] task", "[mos] task"),
    ] {
        assert_eq!(session_osc_title(true, raw), want, "{raw:?}");
    }
    assert_eq!(session_osc_title(false, "[mosh] task"), "[mosh] task");
    assert_eq!(session_osc_title(false, &"x".repeat(4097)), "");
    assert_eq!(
        session_osc_title(true, &format!("[mosh] {}", "x".repeat(4096))),
        "x".repeat(4096)
    );
}

#[test]
fn verified_pane_title_wins_over_terminal_title() {
    assert_eq!(
        session_automatic_title(false, Some("host"), "OSC"),
        Some("host".into())
    );
    assert_eq!(
        session_automatic_title(true, Some("[mosh] literal"), "OSC"),
        Some("[mosh] literal".into())
    );
    assert_eq!(session_automatic_title(false, Some(""), "OSC"), None);
    assert_eq!(
        session_automatic_title(false, Some(" \u{3000}"), "OSC"),
        None
    );
    assert_eq!(
        session_automatic_title(false, Some("a\u{2028}b"), "OSC"),
        None
    );
    assert_eq!(
        session_automatic_title(true, None, "[mosh] OSC task"),
        Some("OSC task".into())
    );
    assert_eq!(session_automatic_title(true, None, "[mosh] "), None);
    assert_eq!(session_automatic_title(false, None, "bad\u{1b}title"), None);
    assert_eq!(session_title_fallback("Work", None), "Work");
    assert_eq!(
        session_title_fallback("Work", Some(("peer", "/p"))),
        "peer /p"
    );
}

#[test]
fn overrides_follow_only_the_same_target_and_network() {
    let source = scope();
    let copy = TmuxScope {
        connection_id: "copy".into(),
        ..scope()
    };
    assert!(session_same_target(Some(&source), &copy, false));
    assert!(!session_same_target(Some(&source), &copy, true));
    assert!(!session_same_target(None, &copy, false));
    for other in [
        TmuxScope {
            target_stamp: "other".into(),
            ..scope()
        },
        TmuxScope {
            network_epoch: 3,
            ..scope()
        },
    ] {
        assert!(!session_same_target(Some(&source), &other, false));
    }
    let o = SessionTitleOverrides {
        prefix: Some(" prefix ".into()),
        title: Some("  ".into()),
    };
    let none = SessionTitleOverrides {
        prefix: None,
        title: None,
    };
    assert_eq!(
        session_inherit_titles(Some(&o), true),
        SessionTitleOverrides {
            prefix: Some("prefix".into()),
            title: None
        }
    );
    assert_eq!(session_inherit_titles(Some(&o), false), none);
    assert_eq!(session_inherit_titles(None, true), none);
}

#[test]
fn automatic_prefix_needs_a_confirmed_binding_or_a_witnessed_ended_one() {
    let state = attached();
    assert_eq!(session_automatic_prefix(&scope(), &state, true), "main");
    assert_eq!(session_automatic_prefix(&scope(), &state, false), "");
    let other_scope = TmuxScope {
        connection_id: "other".into(),
        ..scope()
    };
    assert_eq!(session_automatic_prefix(&other_scope, &state, true), "");
    let mut unverified = state.clone();
    unverified.snapshot.as_mut().unwrap().verified = false;
    assert_eq!(session_automatic_prefix(&scope(), &unverified, true), "");
    let mut moved = state.clone();
    moved
        .snapshot
        .as_mut()
        .unwrap()
        .observation
        .owner
        .as_mut()
        .unwrap()
        .started_ticks = 999;
    assert_eq!(session_automatic_prefix(&scope(), &moved, true), "");
    let changed = SessionTmuxState {
        target_changed: true,
        ..state.clone()
    };
    assert_eq!(session_automatic_prefix(&scope(), &changed, true), "");
    let shell = SessionTmuxState {
        presence: SessionTmuxPresence::Shell,
        ..state.clone()
    };
    assert_eq!(session_automatic_prefix(&scope(), &shell, true), "");

    let ended = SessionTmuxState {
        presence: SessionTmuxPresence::Ended {
            last_binding: state.last_binding.clone(),
            remote_ended: false,
        },
        snapshot: None,
        ..state.clone()
    };
    assert_eq!(session_automatic_prefix(&scope(), &ended, false), "main");
    assert_eq!(session_automatic_prefix(&other_scope, &ended, false), "");
    let mut unwitnessed = ended.clone();
    if let SessionTmuxPresence::Ended {
        last_binding: Some(b),
        ..
    } = &mut unwitnessed.presence
    {
        b.session.server.socket_inode = 0;
    }
    assert_eq!(session_automatic_prefix(&scope(), &unwitnessed, false), "");
}

#[test]
fn collisions_are_counted_per_target_on_the_main_title() {
    let entry = |stamp: &str, custom: Option<&str>, automatic: &str, mark: Option<&str>| {
        SessionTitleEntry {
            target_stamp: stamp.into(),
            custom_prefix: None,
            custom_title: custom.map(Into::into),
            automatic_prefix: String::new(),
            automatic_title: automatic.into(),
            copy_mark: mark.map(Into::into),
        }
    };
    let titles = session_display_titles(&[
        entry("a", None, "work", None),
        entry("a", None, "work", Some("(2)")),
        entry("b", None, "work", Some("(3)")),
        entry("a", Some(" work "), "build", Some("(4)")),
        entry("a", None, "build", Some("(5)")),
    ]);
    assert_eq!(titles, ["work", "work (2)", "work", "work", "build"]);
    assert!(session_display_titles(&[]).is_empty());
}

#[test]
fn next_copy_mark_takes_the_smallest_free_number() {
    assert_eq!(session_next_copy_mark([]), "(2)");
    assert_eq!(
        session_next_copy_mark([None, Some("(2)"), Some("(3)")]),
        "(4)"
    );
    assert_eq!(session_next_copy_mark([Some("(3)")]), "(2)");
    assert_eq!(
        session_next_copy_mark([Some("2"), Some("(+3)"), Some("(04)")]),
        "(5)"
    );
    assert_eq!(
        session_next_copy_mark([Some("(2"), Some("()"), Some("(x)")]),
        "(2)"
    );
}

#[test]
fn preview_trims_and_never_adds_an_empty_separator() {
    assert_eq!(
        session_title_preview("", "", "first", "building"),
        "first · building"
    );
    assert_eq!(
        session_title_preview("  manual  ", "", "first", "b"),
        "manual · b"
    );
    assert_eq!(
        session_title_preview(" \t", "  ", " first ", " building "),
        "first · building"
    );
    assert_eq!(session_title_preview("", "", "", ""), "");
    assert_eq!(session_title_preview("", "x", "", ""), "x");
}

#[test]
fn close_target_freezes_the_witnessed_current_session() {
    let state = attached();
    let decision = session_close_target(&state, true);
    let selection = decision.selection.expect("current selection");
    assert_eq!(selection.session.name, "main");
    assert_eq!(selection.expected_client, Some(client()));
    assert_eq!(decision.other_clients, 2);
    assert!(!decision.unknown);
    assert!(tmux_is_current_row(&state, &state.sessions[0]));
    assert!(!tmux_is_current_row(&state, &state.sessions[1]));

    // A renamed row no longer equals the bound session object by name.
    let mut renamed = state.clone();
    renamed.sessions[0].name = "renamed".into();
    let decision = session_close_target(&renamed, true);
    assert_eq!(decision.selection, None);
    assert!(decision.unknown);

    let mut duplicate = state.clone();
    duplicate.sessions.push(duplicate.sessions[0].clone());
    assert_eq!(tmux_current_selection(&duplicate), None);
}

#[test]
fn close_choice_and_polling_follow_tmux_context() {
    let p = plain();
    assert_eq!(
        session_close_action(&p, false, RemoteCloseAction::Ask, false, true),
        SessionCloseAction::Close
    );
    assert_eq!(
        session_close_action(&p, true, RemoteCloseAction::Ask, false, true),
        SessionCloseAction::Ask
    );
    assert_eq!(
        session_close_action(&p, false, RemoteCloseAction::Ask, true, true),
        SessionCloseAction::Ask
    );
    assert_eq!(
        session_close_action(&p, true, RemoteCloseAction::Ask, true, false),
        SessionCloseAction::Close
    );
    let decision = session_close_target(&p, false);
    assert!(!decision.unknown);
    assert!(session_close_hides_message(
        &p,
        false,
        decision.unknown,
        false
    ));
    assert!(session_close_target(&p, true).unknown);

    // Without tmux on the server there is nothing to choose or to say, only the setting counts.
    let none = SessionTmuxState {
        presence: SessionTmuxPresence::Unknown,
        not_installed: true,
        ..plain()
    };
    assert_eq!(
        session_close_action(&none, false, RemoteCloseAction::Ask, true, true),
        SessionCloseAction::Close
    );
    assert_eq!(
        session_close_action(&none, true, RemoteCloseAction::Ask, true, true),
        SessionCloseAction::Ask
    );
    assert!(!session_close_target(&none, true).unknown);
    assert!(session_close_hides_message(&none, false, false, true));
    // It was in tmux before: that one may go on, whatever became of the program.
    let removed = SessionTmuxState {
        last_binding: attached().last_binding,
        ..none
    };
    assert_eq!(
        session_close_action(&removed, false, RemoteCloseAction::Ask, true, true),
        SessionCloseAction::Ask
    );
    assert!(session_close_target(&removed, true).unknown);
    assert!(!session_close_hides_message(&removed, false, true, true));

    let remote_ended = SessionTmuxState {
        presence: SessionTmuxPresence::Ended {
            last_binding: None,
            remote_ended: true,
        },
        ..plain()
    };
    assert_eq!(
        session_close_action(&remote_ended, false, RemoteCloseAction::Ask, false, false),
        SessionCloseAction::Ask
    );
    assert!(!session_close_target(&remote_ended, true).unknown);
    let missing = SessionTmuxState {
        restore_missing: true,
        ..plain()
    };
    assert!(!session_close_target(&missing, true).unknown);
    let changed = SessionTmuxState {
        target_changed: true,
        ..plain()
    };
    assert!(session_close_target(&changed, false).unknown);
    assert!(!session_close_hides_message(&changed, false, false, false));

    let mut overflow = attached();
    overflow.sessions[0].clients = i32::MIN;
    assert_eq!(
        session_close_target(&overflow, true).other_clients,
        i32::MAX
    );

    assert!(!session_should_poll_tmux(false, false, false));
    assert!(session_should_poll_tmux(true, false, false));
    assert!(session_should_poll_tmux(false, true, false));
    assert!(session_should_poll_tmux(false, false, true));
}

fn attached_alone() -> SessionTmuxState {
    let mut state = attached();
    state.sessions[0].clients = 1;
    if let Some(snapshot) = state.snapshot.as_mut() {
        snapshot.observation.sessions[0].clients = 1;
    }
    state
}

#[test]
fn remote_close_action_twelve_cell_matrix_and_safety_guards() {
    use RemoteCloseAction as Pref;
    use SessionCloseAction as Act;

    let known_alone = attached_alone();
    let unconfirmed = SessionTmuxState {
        presence: SessionTmuxPresence::Unknown,
        ..attached_alone()
    };
    let with_others = attached(); // clients = 3 => other_clients = 2
    let disconnected = SessionTmuxState {
        presence: SessionTmuxPresence::Ended {
            last_binding: known_alone.last_binding.clone(),
            remote_ended: false,
        },
        can_manage: false,
        ..known_alone.clone()
    };

    // 4 remote states x 3 preferences (Ask, Disconnect, End).
    let matrix = [
        ("known_alone", &known_alone, true, [Act::Ask, Act::Close, Act::EndRemote]),
        ("unconfirmed", &unconfirmed, true, [Act::Ask, Act::Ask, Act::Ask]),
        ("with_others", &with_others, true, [Act::Ask, Act::Close, Act::Ask]),
        ("disconnected", &disconnected, false, [Act::Ask, Act::Close, Act::Ask]),
    ];
    let prefs = [Pref::Ask, Pref::Disconnect, Pref::End];
    for confirm_close in [false, true] {
        for (name, state, alive, expected) in matrix {
            for (pref, want) in prefs.into_iter().zip(expected) {
                assert_eq!(
                    session_close_action(state, confirm_close, pref, true, alive),
                    want,
                    "{name} / {pref:?} / confirm_close={confirm_close}"
                );
            }
        }
    }

    // Extra safety: pending observation, !alive with lingering Attached, !can_manage, target_changed.
    for pref in prefs {
        assert_eq!(
            session_close_action(&plain(), false, pref, true, true),
            Act::Ask
        );
    }
    assert_eq!(
        session_close_action(&known_alone, false, Pref::End, true, false),
        Act::Ask
    );
    let busy = SessionTmuxState {
        can_manage: false,
        ..known_alone.clone()
    };
    assert_eq!(
        session_close_action(&busy, false, Pref::End, true, true),
        Act::Ask
    );
    let target_changed = SessionTmuxState {
        target_changed: true,
        ..known_alone
    };
    assert_eq!(
        session_close_action(&target_changed, false, Pref::End, true, true),
        Act::Ask
    );

    // Plain sessions remain governed solely by confirm_close, regardless of remote_close.
    let plain_shell = SessionTmuxState {
        presence: SessionTmuxPresence::Shell,
        last_binding: None,
        ..plain()
    };
    for pref in prefs {
        assert_eq!(session_close_action(&plain_shell, false, pref, true, true), Act::Close);
        assert_eq!(session_close_action(&plain_shell, true, pref, true, true), Act::Ask);
        assert_eq!(session_close_action(&plain_shell, true, pref, true, false), Act::Close);
    }
}
