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
            assert_eq!(hit.joins, [30, 60, 90]);
            assert_eq!(
                hit.candidates
                    .iter()
                    .map(|c| c.url.as_str())
                    .collect::<Vec<_>>(),
                // Up to the last full row ends in a broken percent escape, which is no address of its
                // own; the first row alone remains.
                [&URL[..30]]
            );
            let first = &hit.candidates[0];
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
    assert!(!hit.inferred && hit.candidates.is_empty());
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
        assert!(!hit.inferred && hit.candidates.is_empty());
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
    let lines = ["visit http", "s://e.org/", "abcdef", ""];
    let hit = at(&lines, &[], 10, (1, 3));
    assert_eq!(hit.url.as_deref(), Some("https://e.org/abcdef"));
    assert!(hit.inferred);
    // "http" alone is not an address, so only the second boundary offers an alternative.
    assert_eq!(
        hit.candidates
            .iter()
            .map(|c| c.url.as_str())
            .collect::<Vec<_>>(),
        ["https://e.org/"]
    );
}

#[test]
fn a_row_boundary_inside_the_host_is_never_crossed() {
    // The next row could extend the host to another site, or be a word of its own.
    for next in [".evil.io/login", "Done", "8080/x"] {
        let lines = ["see https://www.example.com", next, ""];
        for touch in [(0, 10), (1, 1)] {
            let hit = at(&lines, &[], 27, touch);
            assert!(
                hit.url.is_none() && hit.candidates.is_empty(),
                "{next} {touch:?}"
            );
        }
    }
    let lines = ["visit http", "s://exampl", "e.org/x", ""];
    assert!(at(&lines, &[], 10, (1, 3)).url.is_none());
    // A path starting the next row keeps the host, so the rows may still be joined by inference.
    let lines = ["see https://www.example.com", "/login/abc", ""];
    let hit = at(&lines, &[], 27, (0, 10));
    assert_eq!(
        hit.url.as_deref(),
        Some("https://www.example.com/login/abc")
    );
    assert!(hit.inferred);
    assert_eq!(
        hit.candidates
            .iter()
            .map(|c| c.url.as_str())
            .collect::<Vec<_>>(),
        ["https://www.example.com"]
    );
}

#[test]
fn a_full_row_above_an_empty_row_may_be_cut() {
    let lines = ["https://example.org/a/very/lon", "", "$ "];
    let hit = at(&lines, &[], 30, (0, 5));
    assert_eq!(hit.url.as_deref(), Some(lines[0]));
    assert!(hit.may_be_cut && !hit.inferred);
    // A soft-wrapped row is not cut, and neither is a row that ends before the edge.
    let hit = at(
        &["https://example.org/a/very/lo", "", "$ "],
        &[],
        30,
        (0, 5),
    );
    assert!(!hit.may_be_cut);
    let hit = at(&lines, &[0], 30, (0, 5));
    assert!(!hit.may_be_cut);
    // The pane's own lines say the row is a line of its own; the program may still have cut it.
    let mut s = screen(&lines, &[], 30, (0, 5));
    s.pane_lines = Some(PaneLines {
        top_row: 0,
        left_col: 0,
        right_col: 30,
        lines: lines.iter().map(|l| l.to_string()).collect(),
    });
    let hit = recognize_selection(&s, ALL).unwrap();
    assert_eq!(hit.url.as_deref(), Some(lines[0]));
    assert!(hit.may_be_cut);
}

#[test]
fn the_last_full_row_and_the_first_row_are_the_candidates() {
    let lines = [
        "https://example.com/aaaaaaaaaaa",
        "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        "Done",
        "",
    ];
    let hit = at(&lines, &[], 31, (1, 4));
    assert_eq!(
        hit.url.as_deref(),
        Some("https://example.com/aaaaaaaaaaabbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbDone")
    );
    assert_eq!(
        hit.candidates
            .iter()
            .map(|c| c.url.as_str())
            .collect::<Vec<_>>(),
        [lines[0].to_string() + lines[1], lines[0].to_string()]
    );
    assert_eq!(hit.joins, [31, 62]);
}

#[test]
fn user_and_host_prompts_end_an_address() {
    for prompt in [
        "me@box:~/src$ ",
        "me@box:~/src$ ls",
        "me@box src % ",
        "[me@box src]# ",
    ] {
        let lines = ["https://example.com/download/v1/abcdefgh", prompt];
        let hit = at(&lines, &[], 40, (0, 10));
        assert_eq!(
            hit.url.as_deref(),
            Some("https://example.com/download/v1/abcdefgh"),
            "{prompt}"
        );
        assert!(!hit.inferred, "{prompt}");
    }
}

#[test]
fn a_query_value_is_not_continued_by_an_address_of_its_own() {
    let lines = ["https://example.org/a?next=", "https://example.net/b", ""];
    let hit = at(&lines, &[], 27, (1, 4));
    assert_eq!(hit.url.as_deref(), Some("https://example.net/b"));
    assert!(!hit.inferred);
    // With a wrap marker the rows are one address.
    let hit = at(&lines, &[0], 27, (1, 4));
    assert_eq!(
        hit.url.as_deref(),
        Some("https://example.org/a?next=https://example.net/b")
    );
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
    assert!(!hit.inferred && hit.candidates.is_empty());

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

#[test]
fn inferred_multi_row_glued_schemes_withhold_external_actions_while_oauth_urls_stay_openable() {
    // Unapproved multi-scheme list continuing onto an inferred second row -> copy-only.
    let glued_r0 = "https://a.test/r?list=https://b.test/b+https://c.test/c";
    let glued_r1 = "&state=12345";
    let glued_whole = format!("{glued_r0}{glued_r1}");
    let glued_lines = [glued_r0, glued_r1, ""];
    for touch in [(0, 6), (0, 42), (1, 0), (1, 5)] {
        let hit = at(&glued_lines, &[], glued_r0.len() as i32, touch);
        assert_eq!(hit.url.as_deref(), Some(glued_whole.as_str()), "{touch:?}");
        assert!(hit.inferred && !hit.may_be_cut);
        assert_eq!(hit.actions, [TextAction::CopyLink, TextAction::Paste]);
        for cand in &hit.candidates {
            assert_eq!(cand.actions, [TextAction::CopyLink, TextAction::Paste]);
        }
    }

    // Even when the extra glued scheme itself splits `http` + `s://` across an inferred seam -> copy-only.
    let split_r0 = "https://a.test/r?list=https://b.test/b+http";
    let split_r1 = "s://c.test/c&state=1";
    let split_whole = format!("{split_r0}{split_r1}");
    let split_lines = [split_r0, split_r1, ""];
    for touch in [(0, 6), (1, 4)] {
        let hit = at(&split_lines, &[], split_r0.len() as i32, touch);
        assert_eq!(hit.url.as_deref(), Some(split_whole.as_str()), "{touch:?}");
        assert!(hit.inferred && !hit.may_be_cut);
        assert_eq!(hit.actions, [TextAction::CopyLink, TextAction::Paste]);
    }

    // Legitimate single-query-value redirect URL continuing across an inferred row stays directly openable.
    let valid_r0 = "https://auth.example.org/oauth?redirect_uri=https://app.example.org/cb";
    let valid_r1 = "&state=xyz123";
    let valid_whole = format!("{valid_r0}{valid_r1}");
    let valid_lines = [valid_r0, valid_r1, ""];
    for touch in [(0, 8), (0, 50), (1, 0), (1, 6)] {
        let hit = at(&valid_lines, &[], valid_r0.len() as i32, touch);
        assert_eq!(hit.url.as_deref(), Some(valid_whole.as_str()), "{touch:?}");
        assert!(hit.inferred && !hit.may_be_cut);
        assert_eq!(
            hit.actions,
            [
                TextAction::Open,
                TextAction::CopyLink,
                TextAction::Share,
                TextAction::Paste,
            ]
        );
    }
}

#[test]
fn mixed_wrap_failed_continuations_and_inferred_unclosed_or_non_web_schemes_withhold_external_actions()
 {
    let has_external = |actions: &[TextAction]| {
        actions.iter().any(|a| {
            matches!(
                a,
                TextAction::Open | TextAction::ForwardOpen | TextAction::Share
            )
        })
    };

    // Mixed margin + soft-wrap continuation failing url::parse must still propagate unsafe_token
    // to the single-row fallback hit on row 0 (both public and forwardable loopback).
    let r1 = "a".repeat(29);
    for r0 in [
        "https://example.org/quickst  ",
        "http://127.0.0.1:8080/abcde  ",
    ] {
        for r2 in [
            "b\u{202e}c",
            "b\u{200b}c",
            "b\u{2060}c",
            "b+https://example.org/b%",
            "b,ftp://example.org/b%",
            "b(https://example.org/b%",
        ] {
            let lines = [r0, r1.as_str(), r2, ""];
            let hit0 = at(&lines, &[1], 29, (0, 8));
            assert_eq!(hit0.url.as_deref(), Some(r0.trim_end()), "{r0} + {r2}");
            assert!(!hit0.may_be_cut, "{r0} + {r2}: {hit0:?}");
            assert!(!has_external(&hit0.actions), "{r0} + {r2}: {hit0:?}");
            assert_eq!(hit0.actions, [TextAction::CopyLink, TextAction::Paste]);
            for cand in &hit0.candidates {
                assert!(!has_external(&cand.actions));
            }

            // Touching the wrapped continuation rows never recognizes a URL; when the token
            // contains invisible/control characters, initial Text selection also withholds Share.
            let has_invisible = r2.chars().any(|c| c.is_control() || !c.is_ascii());
            for touch in [(1, 5), (2, 0)] {
                let hit_tail = at(&lines, &[1], 29, touch);
                assert_eq!(hit_tail.entity, TextEntity::Text);
                assert_eq!(hit_tail.url, None);
                if has_invisible {
                    assert!(
                        !has_external(&hit_tail.actions),
                        "{r0} + {r2} {touch:?}: {hit_tail:?}"
                    );
                    assert_eq!(hit_tail.actions, [TextAction::Copy, TextAction::Paste]);
                } else {
                    assert!(!hit_tail.actions.contains(&TextAction::Open));
                    assert!(!hit_tail.actions.contains(&TextAction::ForwardOpen));
                }
            }
        }
    }

    // Clean non-unsafe failed continuation (`%2`) does NOT strip row 0 to copy-only or mark cut.
    let clean_failed = ["https://example.org/quickst  ", r1.as_str(), "art%2", ""];
    let clean_hit = at(&clean_failed, &[1], 29, (0, 8));
    assert_eq!(
        clean_hit.url.as_deref(),
        Some("https://example.org/quickst")
    );
    assert!(!clean_hit.may_be_cut);
    assert_eq!(
        clean_hit.actions,
        [
            TextAction::Open,
            TextAction::CopyLink,
            TextAction::Share,
            TextAction::Paste,
        ]
    );

    // Inferred 2-row unclosed bracket scheme and non-web scheme withhold external actions on
    // both the whole hit and every row-prefix candidate.
    for (top, bottom) in [
        ("https://example.org/a(htt", "ps://b.example/b?x=1"),
        ("http://127.0.0.1:8080/a(h", "ttp://b.example/b?x=1"),
        ("https://example.org/a,ftp://b.example/b", "?x=1"),
        ("http://127.0.0.1:8080/a,ftp://b.example", "?x=1"),
    ] {
        let lines = [top, bottom, ""];
        for touch in [(0, 6), (1, 2)] {
            let hit = at(&lines, &[], top.len() as i32, touch);
            assert!(hit.inferred, "{top} + {bottom} {touch:?}: {hit:?}");
            assert!(!has_external(&hit.actions), "{top} + {bottom}: {hit:?}");
            assert_eq!(hit.actions, [TextAction::CopyLink, TextAction::Paste]);
            assert!(!hit.candidates.is_empty(), "{top} + {bottom}");
            for cand in &hit.candidates {
                assert!(!has_external(&cand.actions), "{cand:?}");
                assert_eq!(cand.actions, [TextAction::CopyLink, TextAction::Paste]);
            }
        }
    }
}

#[test]
fn closed_multi_row_embedded_bracket_keeps_whole_openable_while_unclosed_prefix_candidate_is_copy_only()
 {
    for (r0, expected_primary) in [
        (
            "https://example.org/a(https://b.example/b",
            TextAction::Open,
        ),
        (
            "http://127.0.0.1:8080/a(https://b.example/b",
            TextAction::ForwardOpen,
        ),
    ] {
        let r1 = ")?x=1";
        let whole = format!("{r0}{r1}");
        let lines = [r0, r1, ""];
        for touch in [(0, 5), (1, 3)] {
            let hit = at(&lines, &[], r0.len() as i32, touch);
            assert_eq!(hit.url.as_deref(), Some(whole.as_str()), "{r0} {touch:?}");
            assert_eq!(
                hit.actions,
                [
                    expected_primary,
                    TextAction::CopyLink,
                    TextAction::Share,
                    TextAction::Paste,
                ],
                "{r0} {touch:?}"
            );
            assert_eq!(hit.candidates.len(), 1, "{r0} {touch:?}");
            assert_eq!(hit.candidates[0].url, r0);
            assert_eq!(
                hit.candidates[0].actions,
                [TextAction::CopyLink, TextAction::Paste],
                "{r0} {touch:?}: candidate must not inherit outer closing bracket"
            );
        }
    }
}
