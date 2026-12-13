// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

mod common;

use common::*;
use moke_text::*;

const URL: &str = "https://example.org/auth?client_id=1234567890&redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb&state=abcdefghij";

fn at(lines: &[&str], wraps: &[usize], columns: i32, touch: (i32, i32)) -> TextHit {
    recognize_selection(&screen(lines, wraps, columns, touch), ALL).unwrap()
}

fn rows_of(text: &str, columns: usize) -> Vec<String> {
    chunks(text, columns)
}

#[test]
fn full_rows_without_wrap_marker_join_by_inference_with_a_first_row_alternative() {
    let mut lines = vec!["Open this URL to sign in:".to_string()];
    lines.extend(rows_of(URL, 30));
    lines.extend(["".into(), "Waiting for authorization...".into()]);
    let lines: Vec<&str> = lines.iter().map(String::as_str).collect();
    let url_rows = URL.len().div_ceil(30);
    for r in 1..=url_rows {
        for c in [0usize, 13, 29] {
            if r == url_rows && c > (URL.len() - 1) % 30 {
                continue;
            }
            let hit = at(&lines, &[], 30, (r as i32, c as i32));
            assert_eq!(hit.url.as_deref(), Some(URL), "row {r} col {c}");
            assert!(hit.inferred);
            assert_eq!(hit.join_at, Some(30));
            let first = hit.first_line.unwrap();
            assert_eq!(first.url, &URL[..30]);
            assert_eq!(first.spans.len(), 1);
            assert_eq!(
                first.actions,
                [
                    TextAction::Open,
                    TextAction::CopyLink,
                    TextAction::Share,
                    TextAction::Paste
                ]
            );
            assert_eq!(hit.spans.len(), url_rows);
        }
    }
    // The same rows with wrap markers are certain and carry no alternative.
    let wraps: Vec<usize> = (1..url_rows).collect();
    let hit = at(&lines, &wraps, 30, (2, 3));
    assert_eq!(hit.url.as_deref(), Some(URL));
    assert!(!hit.inferred && hit.first_line.is_none());
}

#[test]
fn consecutive_full_rows_with_two_addresses_stay_apart() {
    let a = "https://example.org/first/aaaaaaaaaaaaaaaaaaaaaaaaaa";
    let b = "https://example.net/second/bbbbbbbbbbbbbbbbbbbbbbbbb";
    assert_eq!(a.len(), b.len());
    let cols = a.len() as i32;
    for (row, expected) in [(0, a), (1, b)] {
        let hit = at(&[a, b, "$ "], &[], cols, (row, 10));
        assert_eq!(hit.url.as_deref(), Some(expected));
        assert!(!hit.inferred && hit.first_line.is_none());
    }
}

#[test]
fn prose_after_a_full_row_is_neither_joined_nor_guessed() {
    let a = "https://example.org/path/aaaaaaaaaaaaaaaaaaaaaaaaaa";
    let cols = a.len() as i32;
    let prose = &"Hello there, this text is unrelated and fills its row"[..cols as usize];
    for touch in [(0, 5), (1, 2)] {
        let hit = at(&[a, prose, ""], &[], cols, touch);
        assert!(hit.url.is_none(), "{touch:?}");
    }
    // A prompt or an empty row ends the address at the margin.
    for next in ["$ ", "# ls", ""] {
        let hit = at(&[a, next], &[], cols, (0, 5));
        assert_eq!(hit.url.as_deref(), Some(a), "{next:?}");
    }
}

#[test]
fn a_continuation_row_with_other_words_is_not_joined() {
    let lines = [
        "see https://example.org/aaaaaa",
        "bbbbbb (expires in 5 minutes)",
    ];
    for touch in [(0, 10), (1, 2)] {
        assert!(at(&lines, &[], 30, touch).url.is_none());
    }
}

#[test]
fn a_scheme_split_over_rows_still_starts_the_address() {
    let lines = ["visit http", "s://exampl", "e.org/x", ""];
    let hit = at(&lines, &[], 10, (1, 3));
    assert_eq!(hit.url.as_deref(), Some("https://example.org/x"));
    assert!(hit.inferred);
    // "http" alone is not an address, so there is no first-row alternative.
    assert!(hit.first_line.is_none());
}

#[test]
fn a_query_value_may_start_with_a_scheme() {
    let lines = ["https://example.org/a?next=", "https://example.net/b", ""];
    let hit = at(&lines, &[], 27, (1, 4));
    assert_eq!(
        hit.url.as_deref(),
        Some("https://example.org/a?next=https://example.net/b")
    );
    assert!(hit.inferred);
}

#[test]
fn vertical_panes_join_within_the_touched_pane_only() {
    let left = rows_of(URL, 20);
    let right = [
        "-rw-r--r-- 1 root ro",
        "/usr/share/doc/aaaaa",
        "bbbbbbbbbbbbbbbbbbbb",
        "total 48",
        "drwxr-xr-x 2 root ro",
        "lrwxrwxrwx 1 root ro",
        "https://example.net/",
    ];
    let lines: Vec<String> = (0..left.len() + 1)
        .map(|i| {
            let l = left.get(i).map_or("", String::as_str);
            let r = right.get(i).copied().unwrap_or("");
            format!("{l:<20}│{r}")
        })
        .collect();
    let lines: Vec<&str> = lines.iter().map(String::as_str).collect();
    for r in 0..left.len() as i32 {
        let hit = at(&lines, &[], 41, (r, 3));
        assert_eq!(hit.url.as_deref(), Some(URL), "row {r}");
        assert!(hit.inferred);
        for span in &hit.spans {
            assert!(span.end_col <= 20);
        }
    }
    // The right pane keeps its own content; its rows never join the left address.
    let hit = at(&lines, &[], 41, (1, 25));
    assert!(hit.url.is_none());
    let hit = at(&lines, &[], 41, (6, 25));
    assert!(
        hit.url.is_none(),
        "an address cut by the pane edge is not completed"
    );
}

#[test]
fn ascii_pane_borders_need_three_rows() {
    let lines = [
        "https://example.org/aaaa|x",
        "bbbbbbbbbbbbbbbbbbbbbbbb|y",
        "cc                      |z",
    ];
    let hit = at(&lines, &[], 26, (1, 3));
    assert_eq!(
        hit.url.as_deref(),
        Some("https://example.org/aaaabbbbbbbbbbbbbbbbbbbbbbbbcc")
    );
    let two = &lines[..2];
    assert!(at(two, &[], 26, (0, 3)).url.is_none());
}

#[test]
fn verified_pane_lines_confirm_or_refuse_a_join() {
    let rows = rows_of(URL, 30);
    let mut lines: Vec<&str> = rows.iter().map(String::as_str).collect();
    lines.push("next");
    let mut s = screen(&lines, &[], 30, (1, 4));
    s.pane_lines = Some(PaneLines {
        top_row: 0,
        left_col: 0,
        right_col: 30,
        lines: vec![URL.into(), "next".into()],
    });
    let hit = recognize_selection(&s, ALL).unwrap();
    assert_eq!(hit.url.as_deref(), Some(URL));
    assert!(!hit.inferred && hit.first_line.is_none());

    // The program says each row is its own line: no join, and the cut row is not an address.
    s.pane_lines = Some(PaneLines {
        top_row: 0,
        left_col: 0,
        right_col: 30,
        lines: lines.iter().map(|l| l.to_string()).collect(),
    });
    assert!(recognize_selection(&s, ALL).unwrap().url.is_none());

    // A stale report that does not match the screen is ignored.
    s.pane_lines = Some(PaneLines {
        top_row: 0,
        left_col: 0,
        right_col: 30,
        lines: vec!["something else".into()],
    });
    let hit = recognize_selection(&s, ALL).unwrap();
    assert_eq!(hit.url.as_deref(), Some(URL));
    assert!(hit.inferred);
}

#[test]
fn bounded_rows_and_invalid_grids_degrade_safely() {
    let long = format!("https://example.org/{}", "a".repeat(200 * 10));
    let rows = rows_of(&long, 10);
    let mut lines: Vec<&str> = rows.iter().map(String::as_str).collect();
    lines.push("");
    // More rows than one address may cover: the far end is cut, so nothing opens.
    assert!(at(&lines, &[], 10, (100, 3)).url.is_none());
    let mut s = screen(&["https://x.org/aa", "bb"], &[], 16, (0, 3));
    s.grid.as_mut().unwrap()[1].row = 5;
    assert!(recognize_selection(&s, ALL).unwrap().url.is_none());
}
