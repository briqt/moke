// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::*;

const BOOT: &str = "0123abcd-0123-4567-89ab-0123456789ab";
const NONCE: &str = "0123456789abcdef0123456789abcdef";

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

fn frame() -> TmuxWireObservation {
    TmuxWireObservation {
        kind: TmuxWireKind::Ready,
        owner: Some(TmuxWireOwner {
            nonce: NONCE.into(),
            pid: 321,
            uid: 1000,
            started_ticks: 777,
            tty: "/dev/pts/1".into(),
        }),
        server: Some(server()),
        sessions: vec![TmuxWireSession {
            id: "$0".into(),
            name: "main".into(),
            windows: 1,
            clients: 1,
            created: 1_700_000_001,
            doing: None,
        }],
        clients: vec![TmuxWireClient {
            identity: TmuxWireClientId {
                pid: 100,
                created: 1_700_000_100,
                tty: "/dev/pts/1".into(),
            },
            session_id: "$0".into(),
            session_created: Some(1_700_000_001),
            pane: Some(TmuxWirePane {
                id: "%1".into(),
                title: "vim".into(),
                path: Some("/home/u".into()),
                command: Some("bash".into()),
                in_mode: false,
                window_panes: 1,
            }),
        }],
        term: None,
        error: None,
        peer_boot_id: Some(BOOT.into()),
        default_socket_path: None,
    }
}

fn scope() -> TmuxScope {
    TmuxScope {
        target_stamp: "stamp".into(),
        connection_id: "c1".into(),
        network_epoch: 0,
    }
}

#[test]
fn a_consistent_frame_binds_the_owner_client() {
    let o = frame();
    assert!(tmux_verified(
        &o,
        Some(NONCE),
        true,
        Some("/tmp/tmux-1000/default")
    ));
    let binding = tmux_binding(&scope(), &o).expect("binding");
    assert_eq!(binding.session.name, "main");
    assert!(tmux_binding_confirmed(&o, &binding));

    let mut other = o.clone();
    other.owner.as_mut().unwrap().nonce = "f".repeat(32);
    assert!(
        !tmux_binding_confirmed(&other, &binding),
        "a different owner proves nothing"
    );
}

#[test]
fn any_weak_identity_rejects_the_whole_frame() {
    let mut o = frame();
    o.peer_boot_id = Some("0123ABCD-0123-4567-89ab-0123456789ab".into());
    assert!(!tmux_verified(&o, Some(NONCE), true, None));

    let mut o = frame();
    o.clients[0].identity.tty = "/dev/ttys001".into(); // Darwin tty on a Linux server
    assert!(!tmux_verified(&o, Some(NONCE), true, None));

    let mut o = frame();
    o.sessions.push(o.sessions[0].clone());
    assert!(!tmux_verified(&o, Some(NONCE), true, None), "duplicate ids");

    let mut o = frame();
    o.clients[0].pane.as_mut().unwrap().title = "a\u{2028}b".into();
    assert!(!tmux_verified(&o, Some(NONCE), true, None));
}

#[test]
fn restore_and_open_never_reconcile_by_name_once_bound() {
    let o = frame();
    let binding = tmux_binding(&scope(), &o).unwrap();
    let restore = TmuxIntent::Restore {
        name: "gone".into(),
        socket_path: None,
    };
    assert!(tmux_target_missing(&restore, None, &o));
    assert!(!tmux_target_missing(&restore, Some(&binding), &o));

    let mut recreated = o.clone();
    recreated.sessions[0].created += 1; // same name and id, different object
    assert!(tmux_target_missing(
        &TmuxIntent::None,
        Some(&binding),
        &recreated
    ));
}
