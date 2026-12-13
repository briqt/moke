// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Loopback hosts.

mod common;

use common::*;
use moke_text::*;

fn at(lines: &[&str], columns: i32, touch: (i32, i32)) -> TextHit {
    recognize_selection(&screen(lines, &[], columns, touch), ALL).unwrap()
}

fn opens(hit: &TextHit) -> bool {
    hit.actions
        .iter()
        .any(|a| matches!(a, TextAction::Open | TextAction::ForwardOpen))
}

#[test]
fn every_loopback_address_needs_forwarding() {
    for (url, host) in [
        ("http://127.0.0.2:8080/", "127.0.0.2"),
        ("http://127.255.0.9/", "127.255.0.9"),
        ("http://127.0.0.1:3000/x", "127.0.0.1"),
        ("http://localhost:5173/", "localhost"),
        ("http://app.localhost:5173/", "localhost"),
        ("http://0.0.0.0:8000/", "localhost"),
        ("http://[::1]:8000/", "::1"),
        ("http://[::ffff:127.0.0.3]:8000/", "127.0.0.3"),
    ] {
        let line = format!("{url} ");
        let hit = at(&[&line, ""], 40, (0, 3));
        assert_eq!(hit.url.as_deref(), Some(url));
        assert_eq!(
            hit.forward.as_ref().map(|f| f.host.as_str()),
            Some(host),
            "{url}"
        );
        assert_eq!(hit.actions[0], TextAction::ForwardOpen, "{url}");
        let copy_only = SelectionCaps {
            can_forward: false,
            ..ALL
        };
        let hit = recognize_selection(&screen(&[&line, ""], &[], 40, (0, 3)), copy_only).unwrap();
        assert!(!opens(&hit), "{url}");
    }
    let hit = at(&["http://128.0.0.1/ ", ""], 40, (0, 3));
    assert!(hit.forward.is_none());
}
