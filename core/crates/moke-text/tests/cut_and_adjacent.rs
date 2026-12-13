// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Addresses that may be cut by an edge, adjacent addresses in one token, and loopback hosts.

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

/// Nothing may be opened without an explicit choice, and a host or port that may be cut cannot be
/// opened at all.
fn never_opens_as_is(hit: &TextHit, what: &str) {
    if hit.url.is_some() {
        assert!(hit.may_be_cut || hit.inferred, "{what}: {hit:?}");
        assert!(!opens(hit), "{what}: {hit:?}");
    }
}

const HOST: &str = "https://docs.example.org";

#[test]
fn a_row_at_the_edge_is_not_complete_because_the_next_row_starts_something_else() {
    assert_eq!(HOST.len(), 24);
    for next in [
        "# Notes",
        "---",
        "$ ",
        "https://other.test/",
        "(https://other.test/)",
        "",
    ] {
        let mut s = screen(&[HOST, next, ""], &[], 24, (0, 10));
        s.stamp.alternate = true;
        let hit = recognize_selection(&s, ALL).unwrap();
        assert_eq!(hit.url.as_deref(), Some(HOST), "{next:?}");
        never_opens_as_is(&hit, next);
        assert!(hit.actions.contains(&TextAction::CopyLink), "{next:?}");
    }
    // The same in a box: the border is the pane edge.
    let lines = [
        "│https://docs.example.org│x",
        "│# section               │y",
        "│                        │z",
    ];
    never_opens_as_is(&at(&lines, 27, (0, 10)), "box");
    // With a path the host is certain; the address may still be cut, so it has to be picked.
    let path = "https://docs.example.org/guide";
    let hit = at(&[path, "$ "], path.len() as i32, (0, 5));
    assert_eq!(hit.url.as_deref(), Some(path));
    assert!(hit.may_be_cut);
    assert_eq!(hit.actions[0], TextAction::Open);
    // An address that ends before the edge is complete.
    let hit = at(&[HOST, "# Notes"], 30, (0, 5));
    assert!(!hit.may_be_cut && opens(&hit));
}

#[test]
fn pane_lines_never_prove_a_row_at_the_edge_complete() {
    let lines = [HOST, "# Notes"];
    let mut s = screen(&lines, &[], 24, (0, 5));
    s.pane_lines = Some(PaneLines {
        top_row: 0,
        left_col: 0,
        right_col: 24,
        lines: lines.iter().map(|l| l.to_string()).collect(),
    });
    let hit = recognize_selection(&s, ALL).unwrap();
    never_opens_as_is(&hit, "pane lines");
}

#[test]
fn truncation_markers_at_the_edge_count_as_a_cut() {
    for (line, below) in [
        ("https://docs.example.org>", "~"),
        ("https://docs.example.org...", ""),
        ("https://docs.example.org:", ""),
        ("https://docs.example.org:", "~"),
    ] {
        let cols = line.chars().count() as i32;
        for col in [0, 10, 23] {
            let hit = at(&[line, below, ""], cols, (0, col));
            never_opens_as_is(&hit, line);
        }
    }
    // Without a grid the same row is not taken as complete either.
    let mut s = screen(&["https://docs.example.org>", "~"], &[], 25, (0, 5));
    s.grid = None;
    never_opens_as_is(&recognize_selection(&s, ALL).unwrap(), "no grid");
}

#[test]
fn full_width_dots_in_a_host_never_open_its_prefix() {
    for dot in ['\u{3002}', '\u{ff0e}', '\u{ff61}'] {
        let line = format!("see https://docs.example{dot}org/docs today");
        let hit = at(&[&line, ""], 50, (0, 10));
        assert_ne!(hit.url.as_deref(), Some("https://docs.example"), "{dot}");
        never_opens_as_is(&hit, &line);
    }
    // A full stop after a complete address still ends it.
    let hit = at(
        &["\u{89c1} https://docs.example.org\u{3002}", ""],
        50,
        (0, 10),
    );
    assert_eq!(hit.url.as_deref(), Some(HOST));
    assert!(opens(&hit));
}

#[test]
fn apostrophes_inside_words() {
    // A path keeps the whole file name.
    for (line, spelling) in [
        ("error in src/joe's_notes.txt:3 here", "src/joe's_notes.txt"),
        ("/home/me/joe's_notes.txt", "/home/me/joe's_notes.txt"),
    ] {
        let hit = at(&[line, ""], 40, (0, 14));
        assert_eq!(
            hit.path.as_ref().map(|p| p.spelling.as_str()),
            Some(spelling)
        );
    }
    // An address is never cut short at one.
    let hit = at(&["see https://example.org/joe's_notes ok", ""], 40, (0, 10));
    assert_ne!(hit.url.as_deref(), Some("https://example.org/joe"));
    assert!(!opens(&hit));
    // Quotes around an address still delimit it.
    let hit = at(&["open 'https://example.org/a' now", ""], 40, (0, 10));
    assert_eq!(hit.url.as_deref(), Some("https://example.org/a"));
}

#[test]
fn touching_the_right_address_never_gives_the_left_one() {
    let row = "https://a.test/a|https://b.test/b";
    for below in [None, Some("                |x")] {
        let mut lines = vec![row];
        lines.extend(below);
        lines.push("");
        for col in [17, 28, 32] {
            let hit = at(&lines, 40, (0, col));
            assert_eq!(
                hit.url.as_deref(),
                Some("https://b.test/b"),
                "{below:?} {col}"
            );
        }
        // The left address ends at the bar, which may be a pane border cutting it.
        let hit = at(&lines, 40, (0, 5));
        assert_eq!(hit.url.as_deref(), Some("https://a.test/a"));
        assert!(hit.may_be_cut);
    }
    let md = "[a](https://a.test/a)[b](https://b.test/b)";
    let hit = at(&[md, ""], 50, (0, 30));
    assert_eq!(hit.url.as_deref(), Some("https://b.test/b"));
    assert!(opens(&hit));
    let hit = at(&[md, ""], 50, (0, 8));
    assert_eq!(hit.url.as_deref(), Some("https://a.test/a"));
    assert!(opens(&hit));
    // An address inside another one's path or query belongs to it.
    for embedded in [
        "https://a.test/r?next=https://b.test/b",
        "https://a.test/r?u=1&v=https://b.test/b",
        "https://archive.test/web/https://b.test/b",
    ] {
        let hit = at(&[embedded, ""], 50, (0, 35));
        assert_eq!(hit.url.as_deref(), Some(embedded));
    }
}

#[test]
fn soft_wrapped_rows_starting_with_a_bar_still_join() {
    let long = "web-1  | see https://example.com/abcdefghijklmn";
    let rows = chunks(long, 40);
    let lines = ["web-1  | ok", &rows[0], &rows[1], "web-1  | ok"];
    let hit = recognize_selection(&screen(&lines, &[1], 40, (1, 20)), ALL).unwrap();
    assert_eq!(
        hit.url.as_deref(),
        Some("https://example.com/abcdefghijklmn")
    );
    assert!(opens(&hit) && !hit.may_be_cut);
}

#[test]
fn an_independent_address_on_the_next_row_wins_over_an_open_query_value() {
    let a = "https://a.example/foo?next=";
    let b = "https://b.example/login";
    let cols = a.len() as i32;
    let hit = at(&[a, b, ""], cols, (1, 4));
    assert_eq!(hit.url.as_deref(), Some(b));
    assert!(!hit.inferred && hit.candidates.is_empty() && opens(&hit));
    let hit = at(&[a, b, ""], cols, (0, 4));
    assert_eq!(hit.url.as_deref(), Some(a));
    assert!(hit.may_be_cut && !hit.inferred);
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

#[test]
fn an_inferred_join_offers_at_most_three_addresses() {
    let url = format!("https://example.org/{}", "a".repeat(395));
    let rows = chunks(&url, 30);
    let mut lines: Vec<&str> = rows.iter().map(String::as_str).collect();
    lines.extend(["Done", ""]);
    let hit = at(&lines, 30, (3, 4));
    assert!(hit.inferred);
    let last_full = &url[..30 * (rows.len() - 1)];
    let wanted: Vec<&str> = [last_full, &url[..30]]
        .into_iter()
        .filter(|u| *u != url)
        .collect();
    assert_eq!(
        hit.candidates
            .iter()
            .map(|c| c.url.as_str())
            .collect::<Vec<_>>(),
        wanted
    );
    // Every join stays marked.
    assert_eq!(hit.joins.len(), rows.len() - 1);
}
