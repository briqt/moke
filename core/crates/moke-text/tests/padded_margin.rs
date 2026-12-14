// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Content-margin hard-wrap continuation, CJK prefix certainty, authority right-boundary safety,
//! zero-width/bidi controls, and `may_be_cut` vs `needs_confirm`.

mod common;

use common::*;
use moke_text::*;

fn at(lines: &[&str], columns: i32, touch: (i32, i32)) -> TextHit {
    recognize_selection(&screen(lines, &[], columns, touch), ALL).unwrap()
}

fn direct(hit: &TextHit) -> bool {
    hit.url.is_some()
        && !hit.inferred
        && !hit.may_be_cut
        && !hit.needs_confirm
        && matches!(
            hit.actions.first(),
            Some(TextAction::Open | TextAction::ForwardOpen)
        )
}

fn is_zero_width_cluster_char(c: char) -> bool {
    matches!(
        c,
        '\u{00ad}'
            | '\u{0300}'..='\u{036f}'
            | '\u{061c}'
            | '\u{070f}'
            | '\u{0890}'..='\u{0891}'
            | '\u{08e2}'
            | '\u{1160}'
            | '\u{17b4}'..='\u{17b5}'
            | '\u{180b}'..='\u{180f}'
            | '\u{200b}'..='\u{200f}'
            | '\u{2028}'..='\u{202e}'
            | '\u{2060}'..='\u{206f}'
            | '\u{fff9}'..='\u{fffb}'
            | '\u{fe00}'..='\u{fe0f}'
            | '\u{feff}'
            | '\u{110bd}'
            | '\u{110cd}'
            | '\u{13430}'..='\u{1343f}'
            | '\u{16fe4}'
            | '\u{1bca0}'..='\u{1bca3}'
            | '\u{1d173}'..='\u{1d17a}'
            | '\u{e0000}'..='\u{e0fff}'
    )
}

fn cluster_cell_width(c: char) -> u8 {
    if c.is_ascii()
        || ('\u{2500}'..='\u{257f}').contains(&c)
        || matches!(c, '…' | '•' | '·' | '◦' | '▪' | '▸')
    {
        1
    } else {
        2
    }
}

/// Builds a snapshot where zero-width format/bidi characters merge their UTF-16 length into the
/// preceding terminal cell, matching the terminal emulator's grapheme layout.
fn zero_width_screen(lines: &[&str], columns: i32, touch: (i32, i32)) -> TextSnapshot {
    let grid: Vec<TextRow> = lines
        .iter()
        .enumerate()
        .map(|(idx, line)| {
            let mut layout: Vec<u8> = Vec::new();
            let mut col = 0i32;
            for c in line.chars() {
                if is_zero_width_cluster_char(c) && !layout.is_empty() {
                    let last = layout.len() - 1;
                    layout[last] = layout[last].checked_add(c.len_utf16() as u8).unwrap();
                } else {
                    let w = cluster_cell_width(c);
                    layout.extend([w, c.len_utf16() as u8]);
                    col += i32::from(w);
                }
            }
            let padding = usize::try_from(columns - col).unwrap();
            layout.extend([1, 1].repeat(padding));
            TextRow {
                row: idx as i32,
                start_col: 0,
                wraps_next: false,
                text: format!("{line}{}", " ".repeat(padding)),
                layout,
            }
        })
        .collect();
    let t = touch.0 as usize;
    let left = if t == 0 {
        TextEdge::Start
    } else if grid[t - 1].text.ends_with(' ') {
        TextEdge::Separated
    } else {
        TextEdge::Margin
    };
    TextSnapshot {
        stamp: stamp(),
        columns,
        touch_row: touch.0,
        touch_col: touch.1,
        left,
        right: TextEdge::Margin,
        rows: vec![grid[t].clone()],
        explicit_links: None,
        grid: Some(grid),
        pane_lines: None,
        directories: Vec::new(),
    }
}

#[test]
fn real_world_56_column_tui_screen_handles_cjk_labels_and_padded_wrap() {
    let lines = [
        "• 官网首页：https://docs.example.org",
        "官方文档：https://docs.example.org/guides/getting-sta",
        "rted",
        "(…官网是",
        "https://www.example.tech 。)",
        "",
    ];

    // Row 0: host-only URL with 20 blank columns to the right opens directly in 1 tap.
    for col in 12..36 {
        let hit = at(&lines, 56, (0, col));
        assert_eq!(hit.url.as_deref(), Some("https://docs.example.org"));
        assert!(direct(&hit), "col {col}: {hit:?}");
        assert_eq!(
            hit.actions,
            [
                TextAction::Open,
                TextAction::CopyLink,
                TextAction::Share,
                TextAction::Paste,
            ]
        );
        assert_eq!(
            hit.spans,
            [GridSpan {
                row: 0,
                start_col: 12,
                end_col: 36,
            }]
        );
    }
    for non_link_col in [0, 1, 4, 10, 36, 55] {
        assert_eq!(at(&lines, 56, (0, non_link_col)).url, None);
    }

    // Rows 1 & 2: 3-column TUI right padding (`p = 3`), symmetric touch from row 1 or row 2.
    let expected_whole = "https://docs.example.org/guides/getting-started";
    let expected_first = "https://docs.example.org/guides/getting-sta";
    let expected_spans = vec![
        GridSpan {
            row: 1,
            start_col: 10,
            end_col: 53,
        },
        GridSpan {
            row: 2,
            start_col: 0,
            end_col: 4,
        },
    ];
    for touch in [(1, 10), (1, 30), (1, 52), (2, 0), (2, 3)] {
        let hit = at(&lines, 56, touch);
        assert_eq!(hit.url.as_deref(), Some(expected_whole), "{touch:?}");
        assert_eq!(hit.copy_text, expected_whole);
        assert!(hit.inferred);
        assert!(!hit.may_be_cut);
        assert!(!hit.needs_confirm);
        assert_eq!(hit.joins, [43]);
        assert_eq!(hit.spans, expected_spans);
        assert_eq!(hit.candidates.len(), 1);
        assert_eq!(hit.candidates[0].url, expected_first);
        assert_eq!(
            hit.candidates[0].spans,
            [GridSpan {
                row: 1,
                start_col: 10,
                end_col: 53,
            }]
        );
    }
    // Touching the CJK label, right padding, or blanks after `rted` never triggers the link.
    for touch in [(1, 0), (1, 8), (1, 53), (1, 55), (2, 4), (2, 20)] {
        assert_eq!(at(&lines, 56, touch).url, None, "{touch:?}");
    }

    // Row 4: trailing full-width stop and closing paren are excluded (with or without space).
    let hit = at(&lines, 56, (4, 8));
    assert_eq!(hit.url.as_deref(), Some("https://www.example.tech"));
    assert!(direct(&hit));

    let tight = ["(…官网是", "https://www.example.tech。)", ""];
    let hit_tight = at(&tight, 56, (1, 8));
    assert_eq!(hit_tight.url.as_deref(), Some("https://www.example.tech"));
    assert!(!hit_tight.may_be_cut);
    assert_eq!(
        hit_tight.actions,
        [
            TextAction::Open,
            TextAction::CopyLink,
            TextAction::Share,
            TextAction::Paste,
        ]
    );
}

#[test]
fn clean_cjk_prefixes_are_certain_while_glued_ascii_stays_rejected() {
    for (line, col, expected) in [
        (
            "请访问https://docs.example.org/start",
            8,
            "https://docs.example.org/start",
        ),
        (
            "官网首页：https://docs.example.org",
            12,
            "https://docs.example.org",
        ),
        (
            "详见，https://docs.example.org/guide",
            8,
            "https://docs.example.org/guide",
        ),
        (
            "文档:https://docs.example.org/api",
            7,
            "https://docs.example.org/api",
        ),
    ] {
        let hit = at(&[line, ""], 56, (0, col));
        assert_eq!(hit.url.as_deref(), Some(expected), "{line}");
        assert!(direct(&hit), "{line}: {hit:?}");
    }

    for bad in ["foohttps://docs.example.org", "a1HTTP://docs.example.org"] {
        let hit = at(&[bad, ""], 56, (0, 10));
        assert_eq!(hit.url, None, "{bad}: {hit:?}");
    }
}

#[test]
fn non_hyphenated_padded_wrap_and_trailing_close_punctuation_join_cleanly() {
    let lines = [
        "请阅读：https://docs.example.org/guides/cli/quickst",
        "art。)",
        "",
    ];
    // Row 0 ends at col 51 on a 54-col screen (`p = 3`).
    for touch in [(0, 12), (0, 50), (1, 0), (1, 2)] {
        let hit = at(&lines, 54, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org/guides/cli/quickstart"),
            "{touch:?}"
        );
        assert!(hit.inferred && !hit.may_be_cut);
        assert_eq!(
            hit.candidates
                .iter()
                .map(|c| c.url.as_str())
                .collect::<Vec<_>>(),
            ["https://docs.example.org/guides/cli/quickst"]
        );
        assert_eq!(
            hit.spans,
            [
                GridSpan {
                    row: 0,
                    start_col: 8,
                    end_col: 51,
                },
                GridSpan {
                    row: 1,
                    start_col: 0,
                    end_col: 3,
                },
            ]
        );
    }
}

#[test]
fn indented_list_and_paragraph_continuations_exclude_indent_blanks() {
    let bullet_lines = [
        "  • https://docs.example.org/guides/reference/cli/pa",
        "    th/to/file",
        "",
    ];
    // Row 0 ends at col 52 on a 55-col screen (`p = 3`), row 1 starts at col 4 (`i = 4`).
    for touch in [(0, 6), (0, 51), (1, 4), (1, 13)] {
        let hit = at(&bullet_lines, 55, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org/guides/reference/cli/path/to/file"),
            "{touch:?}"
        );
        assert!(hit.inferred && !hit.may_be_cut);
        assert_eq!(
            hit.spans,
            [
                GridSpan {
                    row: 0,
                    start_col: 4,
                    end_col: 52,
                },
                GridSpan {
                    row: 1,
                    start_col: 4,
                    end_col: 14,
                },
            ]
        );
    }
    // Indent spaces and padding spaces are never part of the link.
    for touch in [(0, 0), (0, 2), (0, 53), (1, 0), (1, 3), (1, 14)] {
        assert_eq!(at(&bullet_lines, 55, touch).url, None, "{touch:?}");
    }

    // Block-indented paragraph (`i = 2`).
    let para_lines = [
        "  官方文档：https://docs.example.org/guides/getting-sta",
        "  rted",
        "",
    ];
    for touch in [(0, 14), (1, 2), (1, 5)] {
        let hit = at(&para_lines, 57, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org/guides/getting-started"),
            "{touch:?}"
        );
        assert!(hit.inferred);
        assert_eq!(
            hit.spans,
            [
                GridSpan {
                    row: 0,
                    start_col: 12,
                    end_col: 55,
                },
                GridSpan {
                    row: 1,
                    start_col: 2,
                    end_col: 6,
                },
            ]
        );
    }
    assert_eq!(at(&para_lines, 57, (1, 0)).url, None);
    assert_eq!(at(&para_lines, 57, (1, 1)).url, None);
}

#[test]
fn repeated_wider_block_margin_joins_only_with_neighbor_evidence() {
    // 56-col screen where content block wraps at col 48 (`p = 8`), evidenced by row 0 also ending
    // at col 48 (`24 * 2 = 48 >= 56 * 3 / 4 = 42`).
    let with_neighbor = [
        "说明文字说明文字说明文字说明文字说明文字说明文字",
        "文档：https://docs.example.org/guides/getting-st",
        "arted",
        "",
    ];
    let hit = at(&with_neighbor, 56, (1, 10));
    assert_eq!(
        hit.url.as_deref(),
        Some("https://docs.example.org/guides/getting-started")
    );
    assert!(hit.inferred);
    assert_eq!(
        at(&with_neighbor, 56, (2, 2)).url.as_deref(),
        Some("https://docs.example.org/guides/getting-started")
    );

    // Without a neighboring line ending near col 48, `p = 8` is treated as a normal finished line.
    let isolated = [
        "标题",
        "文档：https://docs.example.org/guides/getting-st",
        "arted",
        "",
    ];
    let hit_isolated = at(&isolated, 56, (1, 10));
    assert_eq!(
        hit_isolated.url.as_deref(),
        Some("https://docs.example.org/guides/getting-st")
    );
    assert!(!hit_isolated.inferred);
    assert!(direct(&hit_isolated));
    assert_eq!(at(&isolated, 56, (2, 2)).url, None);
}

#[test]
fn standalone_next_lines_and_host_boundaries_never_falsely_join_across_padding() {
    let upper = "官方文档：https://docs.example.org/guides/getting-sta";
    for next in [
        "Done",
        "Note",
        "Error",
        "Warning",
        "Ok",
        "Total",
        "README.md",
        "readme.md",
        "src/main.rs:12",
        "$ ",
        "$ cargo test",
        "──────",
        "• next",
        "- next item",
        "https://other.example.org/page",
        "(https://other.example.org/page)",
    ] {
        let lines = [upper, next, ""];
        let hit = at(&lines, 56, (0, 15));
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org/guides/getting-sta"),
            "{next}"
        );
        assert!(!hit.inferred, "{next}: {hit:?}");
        assert!(direct(&hit), "{next}: {hit:?}");
    }

    // S1: Standalone file paths, shell commands, and status words on row 1 preserve their own
    // entity instead of being swallowed onto an upper URL without intra-word break evidence.
    let short_upper = "https://example.org/docs/a";
    for (next, expected_entity) in [
        ("src/main.rs", TextEntity::RelativePath),
        ("/etc/passwd", TextEntity::AbsolutePath),
        ("done", TextEntity::Text),
        ("ls", TextEntity::Text),
        ("whoami", TextEntity::Text),
    ] {
        let lines = [short_upper, next, ""];
        let upper_hit = at(&lines, 28, (0, 8));
        assert_eq!(upper_hit.url.as_deref(), Some(short_upper), "{next}");
        assert!(!upper_hit.inferred, "{next}: {upper_hit:?}");
        let lower_hit = at(&lines, 28, (1, 1));
        assert_eq!(lower_hit.url, None, "{next}: {lower_hit:?}");
        assert_eq!(lower_hit.entity, expected_entity, "{next}: {lower_hit:?}");
    }
    let slash_upper = ["https://example.org/docs/", "Done", ""];
    assert_eq!(
        at(&slash_upper, 27, (0, 8)).url.as_deref(),
        Some("https://example.org/docs/")
    );
    assert!(!at(&slash_upper, 27, (0, 8)).inferred);
    assert_eq!(at(&slash_upper, 27, (1, 0)).url, None);

    // Diagnostic on row 1 stays recognized as a relative path with line number.
    let diag_hit = at(&[upper, "src/main.rs:12", ""], 56, (1, 4));
    assert_eq!(diag_hit.entity, TextEntity::RelativePath);
    assert_eq!(
        diag_hit.path.as_ref().map(|p| p.spelling.as_str()),
        Some("src/main.rs")
    );
    assert_eq!(diag_hit.path.as_ref().and_then(|p| p.line), Some(12));

    // Never infer across `p > 0` when the upper row has not finished the authority.
    let host_only = [
        "请见官网首页说明文字说明文字：https://docs.example.org",
        "/docs/getting-started",
        "",
    ];
    let host_hit = at(&host_only, 56, (0, 34));
    assert_eq!(host_hit.url.as_deref(), Some("https://docs.example.org"));
    assert!(!host_hit.inferred);
}

#[test]
fn split_panes_keep_padded_inference_strictly_inside_touched_pane() {
    // Left pane `[0, 28)` (`W = 28`), divider `│` at col 28, right pane `[29, 57)`.
    // Row 0 left ends at col 26 (`p = 2 <= min(4, 28/10) = 2`).
    let lines = [
        "https://example.org/gu-sta  │right-pane-output",
        "rted                        │https://other.example.org",
        "                            │done",
    ];
    for touch in [(0, 4), (0, 25), (1, 0), (1, 3)] {
        let hit = at(&lines, 57, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://example.org/gu-started"),
            "{touch:?}"
        );
        assert!(hit.inferred);
        assert_eq!(
            hit.spans,
            [
                GridSpan {
                    row: 0,
                    start_col: 0,
                    end_col: 26,
                },
                GridSpan {
                    row: 1,
                    start_col: 0,
                    end_col: 4,
                },
            ]
        );
    }
    let right_hit = at(&lines, 57, (1, 35));
    assert_eq!(right_hit.url.as_deref(), Some("https://other.example.org"));
    assert!(!right_hit.inferred);
}

#[test]
fn may_be_cut_and_needs_confirm_are_strictly_decoupled() {
    // Glued multi-URL inside row: not cut at right end, stripped to copy-only without Open/Share.
    let glued = at(
        &[
            "see https://a.test/r?list=https://b.test/b+https://c.test/c ok",
            "",
        ],
        80,
        (0, 12),
    );
    assert!(!glued.may_be_cut);
    assert!(!glued.needs_confirm);
    assert_eq!(glued.actions, [TextAction::CopyLink, TextAction::Paste]);

    // Host-only URL with visible chained assignment (`a=b=https://...`) and clean right blank margin:
    // NOT marked cut and retains Open/Share directly.
    let host_ambiguous = at(&["a=b=https://docs.example.org   ", ""], 45, (0, 12));
    assert_eq!(
        host_ambiguous.url.as_deref(),
        Some("https://docs.example.org")
    );
    assert!(!host_ambiguous.may_be_cut);
    assert!(host_ambiguous.needs_confirm);
    assert_eq!(
        host_ambiguous.actions,
        [
            TextAction::Open,
            TextAction::CopyLink,
            TextAction::Share,
            TextAction::Paste,
        ]
    );

    // Host-only URL touching right screen edge: may be cut -> stripped to copy-only.
    let host_cut = at(&["https://docs.example.org", ""], 24, (0, 8));
    assert!(host_cut.may_be_cut);
    assert!(!host_cut.needs_confirm);
    assert_eq!(host_cut.actions, [TextAction::CopyLink, TextAction::Paste]);
}

#[test]
fn fullwidth_ports_and_unclosed_authority_right_boundaries_stay_copy_only_or_text() {
    let copy_only = [TextAction::CopyLink, TextAction::Paste];

    // M1a: Full-width colon + full-width port digits must NEVER direct-open or forward default port.
    for (line, expected_url) in [
        ("官网：http://localhost：８０８０", "http://localhost"),
        (
            "官网：https://docs.example.org：８０８０",
            "https://docs.example.org",
        ),
        ("http://localhost:80８０", "http://localhost:80"),
        (
            "https://docs.example.orgＦＯＯ.com",
            "https://docs.example.org",
        ),
        ("https://docs.example.org>", "https://docs.example.org"),
        ("https://docs.example.org)", "https://docs.example.org"),
        ("https://docs.example.org：", "https://docs.example.org"),
    ] {
        let col = line.find("http").unwrap() as i32 + 4;
        // Adjust col for wide CJK prefix characters (`官网：` = 3 * 2 = 6 cols vs 9 bytes).
        let touch_col = if line.starts_with("官网：") {
            14
        } else {
            col
        };
        let hit = at(&[line, ""], 80, (0, touch_col));
        assert_eq!(hit.url.as_deref(), Some(expected_url), "{line}");
        assert!(hit.may_be_cut, "{line}: {hit:?}");
        assert!(!hit.needs_confirm, "{line}: {hit:?}");
        assert_eq!(hit.actions, copy_only, "{line}: {hit:?}");
    }

    // M1b: Unpaired quote/path after full-width dot inside host falls back to plain Text.
    let bad_dot = at(&["https://docs.example.org。'org/path", ""], 80, (0, 14));
    assert_eq!(bad_dot.url, None);
    assert_eq!(bad_dot.entity, TextEntity::Text);

    let unpaired_dot_close = at(&["https://docs.example.org。)", ""], 80, (0, 14));
    assert_eq!(unpaired_dot_close.url, None);

    // Properly paired angle brackets and full-width parentheses remain direct-openable.
    for (line, touch_col, expected) in [
        ("<https://docs.example.org>", 8, "https://docs.example.org"),
        (
            "（https://www.example.tech。）",
            8,
            "https://www.example.tech",
        ),
    ] {
        let hit = at(&[line, ""], 80, (0, touch_col));
        assert_eq!(hit.url.as_deref(), Some(expected), "{line}");
        assert!(!hit.may_be_cut, "{line}: {hit:?}");
        assert_eq!(
            hit.actions,
            [
                TextAction::Open,
                TextAction::CopyLink,
                TextAction::Share,
                TextAction::Paste,
            ],
            "{line}"
        );
    }
    assert!(direct(&at(&["<https://docs.example.org>", ""], 80, (0, 8))));
}

#[test]
fn zero_width_and_bidi_controls_in_cjk_labeled_tokens_never_bypass_checks() {
    // M2a: U+2060 WORD JOINER merged into `'c'` inside URL path is rejected by url::parse.
    let s_in_url = zero_width_screen(
        &["官网：https://docs.example.org/abc\u{2060}def", ""],
        80,
        (0, 14),
    );
    let hit_in_url = recognize_selection(&s_in_url, ALL).unwrap();
    assert_eq!(hit_in_url.url, None);
    assert_eq!(hit_in_url.entity, TextEntity::Text);
    assert!(!direct(&hit_in_url));

    // M2b: U+2060 WORD JOINER merged into `'网'` in the same-token prefix forces copy-only without fake truncation.
    let s_in_prefix = zero_width_screen(
        &["官网\u{2060}：https://docs.example.org/abcdef", ""],
        80,
        (0, 14),
    );
    let hit_in_prefix = recognize_selection(&s_in_prefix, ALL).unwrap();
    assert_eq!(
        hit_in_prefix.url.as_deref(),
        Some("https://docs.example.org/abcdef")
    );
    assert!(!hit_in_prefix.may_be_cut);
    assert!(!hit_in_prefix.needs_confirm);
    assert_eq!(
        hit_in_prefix.actions,
        [TextAction::CopyLink, TextAction::Paste]
    );

    // M2c: U+202E RIGHT-TO-LEFT OVERRIDE merged into `'问'` in same-token suffix forces copy-only
    // with `may_be_cut = false` (spoofing, not truncation).
    for line in [
        "官网：https://docs.example.org，访问\u{202e}",
        "官网：https://docs.example.org/abcdef，访问\u{202e}",
    ] {
        let s_bidi = zero_width_screen(&[line, ""], 80, (0, 14));
        let hit_bidi = recognize_selection(&s_bidi, ALL).unwrap();
        assert!(hit_bidi.url.is_some(), "{line}");
        assert!(!hit_bidi.may_be_cut, "{line}: {hit_bidi:?}");
        assert!(!hit_bidi.needs_confirm, "{line}: {hit_bidi:?}");
        assert_eq!(
            hit_bidi.actions,
            [TextAction::CopyLink, TextAction::Paste],
            "{line}"
        );
    }

    // Bidi combined with a genuinely unclosed full-width port still flags `may_be_cut = true` + copy-only.
    let s_bidi_cut = zero_width_screen(
        &["官网：https://docs.example.org：８０８０\u{202e}", ""],
        80,
        (0, 14),
    );
    let hit_bidi_cut = recognize_selection(&s_bidi_cut, ALL).unwrap();
    assert!(hit_bidi_cut.may_be_cut);
    assert_eq!(
        hit_bidi_cut.actions,
        [TextAction::CopyLink, TextAction::Paste]
    );
}

#[test]
fn query_mark_authority_and_failed_continuation_seams_never_misclassify_first_row() {
    // M3a: 27 cols, `https://docs.example.org?` + `key=value` preserves joined query candidate
    // symmetrically from both rows.
    let query_lines = ["https://docs.example.org?", "key=value", ""];
    for touch in [(0, 12), (1, 0), (1, 8)] {
        let hit = at(&query_lines, 27, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org?key=value"),
            "{touch:?}"
        );
        assert!(hit.inferred);
        assert_eq!(
            hit.candidates
                .iter()
                .map(|c| c.url.as_str())
                .collect::<Vec<_>>(),
            ["https://docs.example.org"]
        );
    }

    // M3b: 28 cols, `https://example.org/docs/a` + full 28-col `xyz...` followed by `"a b"` or EOF:
    // even when the full chain cannot verify its right end, row 0 must NEVER upgrade to direct-open.
    let full_second = "xyz1234567890123456789012345";
    assert_eq!(full_second.len(), 28);

    let with_blank = ["https://example.org/docs/a", full_second, ""];
    let ok_hit = at(&with_blank, 28, (0, 8));
    assert_eq!(
        ok_hit.url.as_deref(),
        Some("https://example.org/docs/axyz1234567890123456789012345")
    );
    assert!(ok_hit.inferred);

    for tail_case in [
        vec!["https://example.org/docs/a", full_second, "a b"],
        vec!["https://example.org/docs/a", full_second],
    ] {
        let hit0 = at(&tail_case, 28, (0, 8));
        assert!(!direct(&hit0), "{tail_case:?}: {hit0:?}");
        assert!(hit0.may_be_cut, "{tail_case:?}: {hit0:?}");
        let hit1 = at(&tail_case, 28, (1, 5));
        assert!(!direct(&hit1), "{tail_case:?}: {hit1:?}");
    }
}

#[test]
fn unconfirmed_dividers_and_horizontal_rules_do_not_fabricate_margin_joins() {
    // S2a: 2-row unconfirmed ASCII `|` or single-row `│` divider never wraps back to col 0.
    let two_bar = ["left|right", "log | https://example.org/docs/a", "x=42", ""];
    let hit_bar = at(&two_bar, 34, (1, 12));
    assert_eq!(hit_bar.url.as_deref(), Some("https://example.org/docs/a"));
    assert!(!hit_bar.inferred);
    assert_eq!(at(&two_bar, 34, (2, 0)).url, None);

    let one_box = ["log │ https://example.org/docs/a", "x=42", ""];
    let hit_box = at(&one_box, 34, (0, 12));
    assert_eq!(hit_box.url.as_deref(), Some("https://example.org/docs/a"));
    assert!(!hit_box.inferred);
    assert_eq!(at(&one_box, 34, (1, 0)).url, None);

    // S2b: A 26-char `---` horizontal rule does not count as repeated prose margin at 33 cols (`p = 7`),
    // whereas an aligned 26-col real content line does.
    let with_rule = [
        "https://example.org/docs/a",
        "bcdef",
        "--------------------------",
        "",
    ];
    assert_eq!(
        at(&with_rule, 33, (0, 8)).url.as_deref(),
        Some("https://example.org/docs/a")
    );
    assert!(!at(&with_rule, 33, (0, 8)).inferred);
    assert_eq!(at(&with_rule, 33, (1, 0)).url, None);

    let with_prose = [
        "https://example.org/docs/a",
        "bcdef",
        "another 26-col content row",
        "",
    ];
    assert_eq!(
        at(&with_prose, 33, (0, 8)).url.as_deref(),
        Some("https://example.org/docs/abcdef")
    );
    assert!(at(&with_prose, 33, (0, 8)).inferred);
}

#[test]
fn mixed_margin_and_full_width_chains_validate_tails_and_per_candidate_actions() {
    // S3a: 28 cols, `Join::Margin` (row 0 -> row 1) + full-width row 1 + diagnostic or command on
    // row 2 never swallows row 2, and rows 0 & 1 agree symmetrically.
    let full_mid = "bxxxxxxxxxxxxxxxxxxxxxxxxxxx";
    assert_eq!(full_mid.len(), 28);
    for (row2, row2_entity) in [
        ("src/main.rs:12", TextEntity::Text),
        ("tail", TextEntity::Text),
    ] {
        let lines = ["https://example.org/docs/a", full_mid, row2, ""];
        let expected_two_row = format!("https://example.org/docs/a{full_mid}");
        for touch in [(0, 8), (1, 0), (1, 20)] {
            let hit = at(&lines, 28, touch);
            assert_eq!(
                hit.url.as_deref(),
                Some(expected_two_row.as_str()),
                "{row2} {touch:?}"
            );
            assert!(hit.inferred);
            assert!(hit.may_be_cut);
            assert_eq!(hit.joins, [26]);
        }
        let tail_hit = at(&lines, 28, (2, 2));
        assert_eq!(tail_hit.url, None, "{row2}");
        assert_eq!(tail_hit.entity, row2_entity, "{row2}");
    }

    // S3b: 24 cols, full-width bare host on row 0 + padded path on row 1 + short tail on row 2:
    // the row-0 bare-authority candidate touching col 24 is copy-only, while row 0+1 and whole open.
    let three_rows = [
        "https://docs.example.org",
        "/abcdefghijklmnopqrstu",
        "yz",
        "",
    ];
    for touch in [(0, 8), (1, 4), (2, 0)] {
        let hit = at(&three_rows, 24, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org/abcdefghijklmnopqrstuyz"),
            "{touch:?}"
        );
        assert_eq!(hit.candidates.len(), 2);
        assert_eq!(
            hit.candidates[0].url,
            "https://docs.example.org/abcdefghijklmnopqrstu"
        );
        assert_eq!(
            hit.candidates[0].actions,
            [
                TextAction::Open,
                TextAction::CopyLink,
                TextAction::Share,
                TextAction::Paste,
            ]
        );
        assert_eq!(hit.candidates[1].url, "https://docs.example.org");
        assert_eq!(
            hit.candidates[1].actions,
            [TextAction::CopyLink, TextAction::Paste]
        );
    }
}

#[test]
fn adjacent_pane_open_brackets_never_alter_authority_permissions() {
    // R2-M1: 60-column split pane with `│` at column 29. Changing the right pane from `other` to
    // `(other` must leave the left pane's recognition, uncertainty flags, and full action list
    // completely invariant.
    for right0 in ["other", "(other"] {
        let paren_rows = [
            format!("{:29}│ {right0}", ""),
            format!("{:29}│ hello", "https://docs.example.org)"),
            format!("{:29}│ ", ""),
        ];
        let refs: Vec<&str> = paren_rows.iter().map(String::as_str).collect();
        let hit = at(&refs, 60, (1, 10));
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org"),
            "{right0}"
        );
        assert!(hit.may_be_cut, "{right0}: {hit:?}");
        assert!(!hit.needs_confirm, "{right0}: {hit:?}");
        assert_eq!(
            hit.actions,
            [TextAction::CopyLink, TextAction::Paste],
            "{right0}"
        );

        // `https://docs.example.org。)` is 24 + 2 + 1 = 27 columns -> pad 2 spaces to reach col 29.
        let dot_rows = [
            format!("{:29}│ {right0}", ""),
            "https://docs.example.org。)  │ hello".to_string(),
            format!("{:29}│ ", ""),
        ];
        let dot_refs: Vec<&str> = dot_rows.iter().map(String::as_str).collect();
        let dot_hit = at(&dot_refs, 60, (1, 10));
        assert_eq!(dot_hit.url, None, "{right0}: {dot_hit:?}");
        assert_eq!(dot_hit.entity, TextEntity::Text, "{right0}");
        assert_eq!(
            dot_hit.actions,
            [TextAction::Copy, TextAction::Paste, TextAction::Share],
            "{right0}"
        );
    }

    // Single-row unconfirmed `|` also isolates prior prose brackets across the bar.
    let unconfirmed_bar = at(&["(left | https://docs.example.org)   ", ""], 60, (0, 14));
    assert_eq!(
        unconfirmed_bar.url.as_deref(),
        Some("https://docs.example.org")
    );
    assert!(unconfirmed_bar.may_be_cut);
    assert_eq!(
        unconfirmed_bar.actions,
        [TextAction::CopyLink, TextAction::Paste]
    );
}

#[test]
fn zero_width_line_separators_and_variation_selectors_never_allow_direct_open() {
    // R2-M2a: U+2028 / U+2029 merged onto preceding `'l'` must NOT split the token to manufacture
    // a clean left boundary for a second glued `https://b.test/y` -> stripped to copy-only.
    for sep in ['\u{2028}', '\u{2029}'] {
        let line = format!("https://a.test/x?url=evil{sep}https://b.test/y");
        let s = zero_width_screen(&[&line, ""], 80, (0, 33));
        let hit = recognize_selection(&s, ALL).unwrap();
        assert!(!direct(&hit), "{sep:?}: {hit:?}");
        assert!(!hit.may_be_cut, "{sep:?}: {hit:?}");
        assert_eq!(
            hit.actions,
            [TextAction::CopyLink, TextAction::Paste],
            "{sep:?}: {hit:?}"
        );
    }

    // R2-M2b: Variation selectors (U+E0100, U+FE00, U+FE0F) attached to ASCII inside or at the end
    // of a URL strip Open/ForwardOpen/Share to copy-only (or plain Text on bare host).
    for vs in ['\u{e0100}', '\u{fe00}', '\u{fe0f}'] {
        let labeled = format!("官网：https://docs.example.org/abc{vs}def");
        let s_labeled = zero_width_screen(&[&labeled, ""], 80, (0, 14));
        let hit_labeled = recognize_selection(&s_labeled, ALL).unwrap();
        assert!(!direct(&hit_labeled), "{vs:?}: {hit_labeled:?}");
        assert!(!hit_labeled.may_be_cut, "{vs:?}: {hit_labeled:?}");
        assert_eq!(
            hit_labeled.actions,
            [TextAction::CopyLink, TextAction::Paste],
            "{vs:?}: {hit_labeled:?}"
        );

        let plain = format!("https://docs.example.org/abc{vs}def");
        let s_plain = zero_width_screen(&[&plain, ""], 80, (0, 10));
        let hit_plain = recognize_selection(&s_plain, ALL).unwrap();
        assert!(!direct(&hit_plain), "{vs:?}: {hit_plain:?}");
        assert!(!hit_plain.may_be_cut, "{vs:?}: {hit_plain:?}");
        assert_eq!(
            hit_plain.actions,
            [TextAction::CopyLink, TextAction::Paste],
            "{vs:?}: {hit_plain:?}"
        );

        let host_vs = format!("https://docs.example.org{vs}");
        let s_host = zero_width_screen(&[&host_vs, ""], 80, (0, 10));
        let hit_host = recognize_selection(&s_host, ALL).unwrap();
        assert_eq!(hit_host.url, None, "{vs:?}: {hit_host:?}");
        assert_eq!(hit_host.entity, TextEntity::Text, "{vs:?}");
        assert_eq!(
            hit_host.actions,
            [TextAction::Copy, TextAction::Paste],
            "{vs:?}: {hit_host:?}"
        );
    }

    // Positive controls: normal combining acute mark and space-separated emoji still open directly.
    let s_combining =
        zero_width_screen(&["https://docs.example.org/caf\u{0301}e", ""], 80, (0, 10));
    let hit_combining = recognize_selection(&s_combining, ALL).unwrap();
    assert!(direct(&hit_combining), "{hit_combining:?}");

    let s_emoji = zero_width_screen(
        &["\u{26a0}\u{fe0f} 官网：https://docs.example.org", ""],
        80,
        (0, 14),
    );
    let hit_emoji = recognize_selection(&s_emoji, ALL).unwrap();
    assert_eq!(hit_emoji.url.as_deref(), Some("https://docs.example.org"));
    assert!(direct(&hit_emoji), "{hit_emoji:?}");
}

#[test]
fn three_row_margin_chains_with_split_percent_escapes_join_symmetrically_or_flag_uncertainty() {
    // R2-M3a: 28 cols, middle row ends in `%2` or `%`, completed by row 2 (`Fabc` / `2Fabc`).
    for (rows, expected_joins) in [
        (
            [
                "https://example.org/gu-sta",
                "rted?token=1234567891234%2",
                "Fabc",
                "",
            ],
            vec![26u32, 52],
        ),
        (
            [
                "https://example.org/gu-sta",
                "rted?token=12345678912345%",
                "2Fabc",
                "",
            ],
            vec![26u32, 52],
        ),
    ] {
        let expected_url = if rows[1].ends_with("%2") {
            "https://example.org/gu-started?token=1234567891234%2Fabc"
        } else {
            "https://example.org/gu-started?token=12345678912345%2Fabc"
        };
        for touch in [(0, 9), (1, 0), (1, 24), (2, 0), (2, 3)] {
            let hit = at(&rows, 28, touch);
            assert_eq!(hit.url.as_deref(), Some(expected_url), "{rows:?} {touch:?}");
            assert!(hit.inferred);
            assert_eq!(hit.joins, expected_joins, "{rows:?} {touch:?}");
            // Never offers an invalid `%` or `%2` intermediate string as a candidate.
            assert_eq!(
                hit.candidates
                    .iter()
                    .map(|c| c.url.as_str())
                    .collect::<Vec<_>>(),
                ["https://example.org/gu-sta"],
                "{rows:?} {touch:?}"
            );
        }
    }

    // R2-M3b: When row 2 fails to complete the escape (non-hex `ZZZ` or EOF), row 0 never upgrades
    // to a direct-open short fragment, and row 1 never offers an unparseable `%2` link.
    for broken in [
        vec![
            "https://example.org/gu-sta",
            "rted?token=1234567891234%2",
            "ZZZ",
            "",
        ],
        vec!["https://example.org/gu-sta", "rted?token=1234567891234%2"],
    ] {
        let hit0 = at(&broken, 28, (0, 9));
        assert!(!direct(&hit0), "{broken:?}: {hit0:?}");
        assert!(
            hit0.needs_confirm || hit0.may_be_cut,
            "{broken:?}: {hit0:?}"
        );
        let hit1 = at(&broken, 28, (1, 0));
        assert_eq!(hit1.url, None, "{broken:?}: {hit1:?}");
    }
}

#[test]
fn general_standalone_paths_digit_commands_unconfirmed_fullwidth_bars_and_mixed_tails_behave_cleanly()
 {
    // R2-S1a: General absolute paths, dotfiles, extensionless relative paths, and digit-bearing
    // commands stay separate and keep their own entity on row 1.
    let upper = "https://example.org/docs/a";
    for (next, expected_entity) in [
        ("/app/config", TextEntity::AbsolutePath),
        ("/.env", TextEntity::AbsolutePath),
        ("/README.md", TextEntity::AbsolutePath),
        ("src/Makefile", TextEntity::RelativePath),
        ("python3", TextEntity::Text),
    ] {
        let rows = [upper, next, ""];
        let hit0 = at(&rows, 28, (0, 8));
        assert_eq!(hit0.url.as_deref(), Some(upper), "{next}");
        assert!(!hit0.inferred, "{next}: {hit0:?}");
        let hit1 = at(&rows, 28, (1, 1));
        assert_eq!(hit1.url, None, "{next}: {hit1:?}");
        assert_eq!(hit1.entity, expected_entity, "{next}: {hit1:?}");
    }

    // R2-S1b: 33 cols, `https://example.org/getting-sta` + `rted/index.html` keeps row 1 reachable
    // as a RelativePath while holding row 0 for confirmation rather than direct-opening a fragment.
    let ambiguous_path = ["https://example.org/getting-sta", "rted/index.html", ""];
    let hit_upper = at(&ambiguous_path, 33, (0, 10));
    assert_eq!(
        hit_upper.url.as_deref(),
        Some("https://example.org/getting-sta")
    );
    assert!(!direct(&hit_upper), "{hit_upper:?}");
    assert!(hit_upper.needs_confirm, "{hit_upper:?}");
    let hit_lower = at(&ambiguous_path, 33, (1, 2));
    assert_eq!(hit_lower.entity, TextEntity::RelativePath);
    assert_eq!(
        hit_lower.path.as_ref().map(|p| p.spelling.as_str()),
        Some("rted/index.html")
    );

    // R2-S2a: 32-col full-width unconfirmed `|` never wraps across the bar back to col 0.
    let bar_32 = ["left|right", "log | https://example.org/docs/a", "x=42", ""];
    let hit_bar32 = at(&bar_32, 32, (1, 12));
    assert_ne!(
        hit_bar32.url.as_deref(),
        Some("https://example.org/docs/ax=42")
    );
    assert!(!hit_bar32.inferred);
    assert_eq!(hit_bar32.url, None);
    assert_eq!(at(&bar_32, 32, (2, 0)).url, None);

    // R2-S2b: A new list item below does not fabricate repeated-margin evidence for the paragraph above.
    let with_list = [
        "https://example.org/docs/a",
        "bcdef",
        "- a new list item for test",
        "",
    ];
    assert_eq!(
        at(&with_list, 33, (0, 8)).url.as_deref(),
        Some("https://example.org/docs/a")
    );
    assert!(!at(&with_list, 33, (0, 8)).inferred);
    assert_eq!(at(&with_list, 33, (1, 0)).url, None);

    // R2-S3: Mixed `Margin` + full-width `Inferred` chain with valid tail `rted` hits symmetrically
    // from row 0, row 1, AND row 2.
    let mixed_valid = [
        "https://example.org/docs/a",
        "bxxxxxxxxxxxxxxxxgetting-sta",
        "rted",
        "",
    ];
    for touch in [(0, 8), (1, 5), (2, 0), (2, 3)] {
        let hit = at(&mixed_valid, 28, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://example.org/docs/abxxxxxxxxxxxxxxxxgetting-started"),
            "{touch:?}"
        );
        assert!(hit.inferred);
        assert_eq!(hit.joins, [26, 54], "{touch:?}");
    }
}

#[test]
fn new_pane_appearing_below_never_truncates_upper_host_or_port() {
    // R3-M1a: 52 cols, row 0 unsplit `http://localhost:8080/docs`, rows 1..2 split at col 19.
    // Touching row 1 `?x=42` must never slice row 0 to col 19 (`http://localhost:80?x=42`, port 80).
    let localhost_lines = [
        "http://localhost:8080/docs",
        "?x=42              │right",
        "                   │other",
        "",
    ];
    for col in 0..26 {
        let hit0 = at(&localhost_lines, 52, (0, col));
        assert_eq!(
            hit0.url.as_deref(),
            Some("http://localhost:8080/docs"),
            "col={col}"
        );
        assert_eq!(
            hit0.forward,
            Some(ForwardEndpoint {
                host: "localhost".into(),
                port: 8080,
            }),
            "col={col}"
        );
        assert!(
            !hit0.inferred && !hit0.may_be_cut && !hit0.needs_confirm,
            "col={col}: {hit0:?}"
        );
        assert!(hit0.candidates.is_empty(), "col={col}: {hit0:?}");
        assert_eq!(
            hit0.actions,
            [
                TextAction::ForwardOpen,
                TextAction::CopyLink,
                TextAction::Share,
                TextAction::Paste,
            ],
            "col={col}"
        );
    }
    for col in 0..5 {
        let hit1 = at(&localhost_lines, 52, (1, col));
        assert_eq!(hit1.url, None, "col={col}: {hit1:?}");
        assert_eq!(hit1.forward, None, "col={col}: {hit1:?}");
        assert_eq!(hit1.entity, TextEntity::Text, "col={col}: {hit1:?}");
        assert!(hit1.candidates.is_empty(), "col={col}: {hit1:?}");
        assert_eq!(
            hit1.actions,
            [TextAction::Copy, TextAction::Paste, TextAction::Share],
            "col={col}"
        );
    }

    // R3-M1b: Divider at col 24 right after host (`https://docs.example.org:9999/path` -> never
    // strips `:9999` into `https://docs.example.org?x=42`).
    let remote_port_lines = [
        "https://docs.example.org:9999/path",
        "?x=42                   │right",
        "                        │other",
        "",
    ];
    let hit_remote0 = at(&remote_port_lines, 52, (0, 10));
    assert_eq!(
        hit_remote0.url.as_deref(),
        Some("https://docs.example.org:9999/path")
    );
    assert!(direct(&hit_remote0), "{hit_remote0:?}");
    assert_eq!(
        hit_remote0.actions,
        [
            TextAction::Open,
            TextAction::CopyLink,
            TextAction::Share,
            TextAction::Paste,
        ]
    );
    for col in 0..5 {
        let hit_remote1 = at(&remote_port_lines, 52, (1, col));
        assert_eq!(hit_remote1.url, None, "col={col}: {hit_remote1:?}");
        assert_eq!(
            hit_remote1.entity,
            TextEntity::Text,
            "col={col}: {hit_remote1:?}"
        );
    }

    // R3-M1c: Right-side split pane appearing on rows 1..2 also refuses to slice an unsplit upper row.
    let right_row0 = format!("{}http://127.0.0.1:8080/docs", " ".repeat(21));
    let right_split = [
        right_row0.as_str(),
        "left                │?x=42",
        "other               │     ",
        "",
    ];
    let hit_right0 = at(&right_split, 52, (0, 28));
    assert_eq!(
        hit_right0.url.as_deref(),
        Some("http://127.0.0.1:8080/docs")
    );
    assert_eq!(
        hit_right0.forward,
        Some(ForwardEndpoint {
            host: "127.0.0.1".into(),
            port: 8080,
        })
    );
    for col in 21..26 {
        let hit_right1 = at(&right_split, 52, (1, col));
        assert_eq!(hit_right1.url, None, "col={col}: {hit_right1:?}");
    }
}

#[test]
fn ambiguous_path_seams_require_confirm_in_single_left_and_right_panes_and_non_hyphen_stems() {
    // R3-M2a: 33-col `https://example.org/getting-sta` + `rted/index.html` in single pane,
    // left 33-col split pane (60 cols, `│` at 33), and right 33-col split pane (60 cols, `│` at 26).
    let single_33 = ["https://example.org/getting-sta", "rted/index.html", ""];
    for col in 0..31 {
        let hit = at(&single_33, 33, (0, col));
        assert_eq!(hit.url.as_deref(), Some("https://example.org/getting-sta"));
        assert!(
            !direct(&hit) && hit.needs_confirm && !hit.may_be_cut,
            "col={col}: {hit:?}"
        );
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
    assert_eq!(at(&single_33, 33, (1, 2)).entity, TextEntity::RelativePath);

    let left_60 = [
        "https://example.org/getting-sta  │ other",
        "rted/index.html                  │ text",
        "                                 │ bottom",
    ];
    for col in 0..31 {
        let hit = at(&left_60, 60, (0, col));
        assert_eq!(hit.url.as_deref(), Some("https://example.org/getting-sta"));
        assert!(
            !direct(&hit) && hit.needs_confirm && !hit.may_be_cut,
            "left col={col}: {hit:?}"
        );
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
    assert_eq!(at(&left_60, 60, (1, 2)).entity, TextEntity::RelativePath);

    let right_60 = [
        "left pane                 │https://example.org/getting-sta  ",
        "more text                 │rted/index.html                  ",
        "bottom                    │                                 ",
    ];
    for col in 27..58 {
        let hit = at(&right_60, 60, (0, col));
        assert_eq!(hit.url.as_deref(), Some("https://example.org/getting-sta"));
        assert!(
            !direct(&hit) && hit.needs_confirm && !hit.may_be_cut,
            "right col={col}: {hit:?}"
        );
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
    assert_eq!(at(&right_60, 60, (1, 29)).url, None);

    let right_indented_60 = [
        "left pane                │ https://example.org/getting-sta  ",
        "more text                │ rted/index.html                  ",
        "bottom                   │                                  ",
    ];
    for col in 27..58 {
        let hit = at(&right_indented_60, 60, (0, col));
        assert_eq!(hit.url.as_deref(), Some("https://example.org/getting-sta"));
        assert!(
            !direct(&hit) && hit.needs_confirm && !hit.may_be_cut,
            "right indented col={col}: {hit:?}"
        );
    }
    assert_eq!(
        at(&right_indented_60, 60, (1, 29)).entity,
        TextEntity::RelativePath
    );

    // R3-M2b: 29-col non-hyphenated `https://example.org/quickst` + `art/docs` (single, left, right)
    // vs `art` positive continuation control.
    let quick_path = ["https://example.org/quickst", "art/docs", ""];
    for col in 0..27 {
        let hit = at(&quick_path, 29, (0, col));
        assert_eq!(hit.url.as_deref(), Some("https://example.org/quickst"));
        assert!(
            !direct(&hit) && hit.needs_confirm && !hit.may_be_cut,
            "quick col={col}: {hit:?}"
        );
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
    let lower_path = at(&quick_path, 29, (1, 2));
    assert_eq!(lower_path.entity, TextEntity::RelativePath);
    assert_eq!(
        lower_path.path.as_ref().map(|p| p.spelling.as_str()),
        Some("art/docs")
    );

    let quick_left_60 = [
        "https://example.org/quickst  │ other",
        "art/docs                     │ text",
        "                             │ bottom",
    ];
    let hit_ql = at(&quick_left_60, 60, (0, 8));
    assert_eq!(hit_ql.url.as_deref(), Some("https://example.org/quickst"));
    assert!(!direct(&hit_ql) && hit_ql.needs_confirm);

    let quick_word = ["https://example.org/quickst", "art", ""];
    let joined = at(&quick_word, 29, (0, 8));
    assert_eq!(
        joined.url.as_deref(),
        Some("https://example.org/quickstart")
    );
    assert!(joined.inferred);
}

#[test]
fn complete_variation_selectors_and_default_ignorables_never_allow_direct_open() {
    // R3-M3: U+180F (Mongolian FVS4), U+17B4..U+17B5 (Khmer Vowel Inherent), U+034F (CGJ),
    // U+1160 (Hangul Jungseong Filler), U+2064 (Invisible Plus), and tag/supplemental blocks
    // merged into ASCII path cell `c` must never open directly without confirmation.
    for zw in [
        '\u{180f}',
        '\u{17b4}',
        '\u{17b5}',
        '\u{034f}',
        '\u{1160}',
        '\u{2064}',
        '\u{16fe4}',
        '\u{e0020}',
        '\u{e01f0}',
    ] {
        let line = format!("官网：https://docs.example.org/abc{zw}def");
        for col in 6..37 {
            let s = zero_width_screen(&[line.as_str()], 80, (0, col));
            let hit = recognize_selection(&s, ALL).unwrap();
            assert!(
                !direct(&hit),
                "U+{:04X} at col={col} must never direct-open: {hit:?}",
                zw as u32
            );
            if hit.url.is_some() {
                assert!(
                    !hit.may_be_cut && !hit.needs_confirm,
                    "U+{:04X} at col={col}: {hit:?}",
                    zw as u32
                );
                assert_eq!(
                    hit.actions,
                    [TextAction::CopyLink, TextAction::Paste],
                    "U+{:04X} at col={col}",
                    zw as u32
                );
            } else {
                assert_eq!(
                    hit.entity,
                    TextEntity::Text,
                    "U+{:04X} at col={col}",
                    zw as u32
                );
                assert_eq!(
                    hit.actions,
                    [TextAction::Copy, TextAction::Paste],
                    "U+{:04X} at col={col}",
                    zw as u32
                );
            }
        }
    }

    // Positive controls: combining acute accent U+0301 and space-separated warning emoji remain direct.
    let accent = zero_width_screen(
        &["官网：https://docs.example.org/caf\u{0301}e"],
        80,
        (0, 14),
    );
    let accent_hit = recognize_selection(&accent, ALL).unwrap();
    assert!(direct(&accent_hit), "{accent_hit:?}");

    let emoji = zero_width_screen(&["⚠️ 官网：https://docs.example.org"], 80, (0, 15));
    let emoji_hit = recognize_selection(&emoji, ALL).unwrap();
    assert!(direct(&emoji_hit), "{emoji_hit:?}");
}

#[test]
fn uncompleted_middle_percent_escapes_and_percent_completed_paths_and_neighbor_urls() {
    // R3-M4: 29 cols, `https://example.org/quickst` + `artx...%2` (with 22 `x`s -> p=2, and 23 `x`s -> p=1).
    for x_count in [22usize, 23] {
        let mid = format!("art{}%2", "x".repeat(x_count));
        let ok_rows = ["https://example.org/quickst", mid.as_str(), "Fabc", ""];
        let expected = format!(
            "https://example.org/quickstart{}%2Fabc",
            "x".repeat(x_count)
        );
        let expected_join2 = u32::try_from(27 + mid.len()).unwrap();
        for touch in [(0, 8), (1, 2), (2, 1)] {
            let hit = at(&ok_rows, 29, touch);
            assert_eq!(
                hit.url.as_deref(),
                Some(expected.as_str()),
                "x={x_count} {touch:?}"
            );
            assert!(hit.inferred);
            assert_eq!(hit.joins, [27, expected_join2]);
        }

        for bad_tail in ["ZZZ", ""] {
            let broken = ["https://example.org/quickst", mid.as_str(), bad_tail, ""];
            let hit0 = at(&broken, 29, (0, 8));
            assert_eq!(hit0.url.as_deref(), Some("https://example.org/quickst"));
            assert!(
                !direct(&hit0) && hit0.needs_confirm,
                "x={x_count} tail={bad_tail:?}: {hit0:?}"
            );
            assert_eq!(
                hit0.actions,
                [
                    TextAction::Open,
                    TextAction::CopyLink,
                    TextAction::Share,
                    TextAction::Paste,
                ]
            );
            let hit1 = at(&broken, 29, (1, 0));
            assert_eq!(hit1.url, None, "x={x_count} tail={bad_tail:?}: {hit1:?}");
        }
    }

    // R3-M4 in a 60-col split pane (left 29-col pane): same non-direct confirmation on row 0.
    let split_mid = format!("art{}%2  │ other", "x".repeat(22));
    let split_broken = [
        "https://example.org/quickst  │ other",
        split_mid.as_str(),
        "ZZZ                          │ other",
    ];
    let split_hit0 = at(&split_broken, 60, (0, 8));
    assert_eq!(
        split_hit0.url.as_deref(),
        Some("https://example.org/quickst")
    );
    assert!(
        !direct(&split_hit0) && split_hit0.needs_confirm,
        "{split_hit0:?}"
    );
    assert_eq!(at(&split_broken, 60, (1, 0)).url, None);

    // Minor 1: Percent-escape completion takes precedence over standalone relative path guard.
    let pct_path_2 = ["https://example.org/gu-st%2", "Fdocs/index", ""];
    for touch in [(0, 8), (1, 2)] {
        let hit = at(&pct_path_2, 29, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://example.org/gu-st%2Fdocs/index"),
            "{touch:?}"
        );
        assert!(hit.inferred && !direct(&hit), "{touch:?}: {hit:?}");
        assert_eq!(hit.joins, [27]);
        assert!(hit.candidates.is_empty(), "{touch:?}: {hit:?}");
    }

    let pct_path_3 = [
        "https://example.org/gu-sta",
        "rted?token=1234567891234%2",
        "Fnext/doc",
        "",
    ];
    for touch in [(0, 8), (1, 5), (2, 2)] {
        let hit = at(&pct_path_3, 28, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://example.org/gu-started?token=1234567891234%2Fnext/doc"),
            "{touch:?}"
        );
        assert!(hit.inferred);
        assert_eq!(hit.joins, [26, 52]);
        assert_eq!(
            hit.candidates
                .iter()
                .map(|c| c.url.as_str())
                .collect::<Vec<_>>(),
            ["https://example.org/gu-sta"]
        );
    }

    // Minor 2: Standalone neighbor URL on row 2 never supplies fake repeated-right-margin evidence.
    let neighbor_url = [
        "https://example.org/docs/a",
        "bcdef",
        "https://example.org/docs/b",
        "",
    ];
    let n0 = at(&neighbor_url, 33, (0, 8));
    assert_eq!(n0.url.as_deref(), Some("https://example.org/docs/a"));
    assert!(!n0.inferred && n0.candidates.is_empty(), "{n0:?}");
    assert_eq!(at(&neighbor_url, 33, (1, 0)).url, None);
    let n2 = at(&neighbor_url, 33, (2, 8));
    assert_eq!(n2.url.as_deref(), Some("https://example.org/docs/b"));
    assert!(!n2.inferred && n2.candidates.is_empty(), "{n2:?}");
}

#[test]
fn digit_percent_seams_keep_origin_margin_support_and_labeled_neighbor_links_do_not_bleed() {
    // Helper running a 29-col content block across single-pane (29 cols), left split pane
    // (60 cols, divider at col 29), and right split pane (36 cols, divider at col 6).
    let layouts = |r0: &str, r1: &str, r2: &str| -> Vec<(i32, i32, Vec<String>)> {
        let pad29 = |s: &str| format!("{s:<29}");
        vec![
            (
                29,
                0,
                vec![
                    r0.to_string(),
                    r1.to_string(),
                    r2.to_string(),
                    String::new(),
                ],
            ),
            (
                60,
                0,
                vec![
                    format!("{}│ other", pad29(r0)),
                    format!("{}│ other", pad29(r1)),
                    format!("{}│ other", pad29(r2)),
                    format!("{}│ other", " ".repeat(29)),
                ],
            ),
            (
                36,
                7,
                vec![
                    format!("left  │{}", pad29(r0)),
                    format!("left  │{}", pad29(r1)),
                    format!("left  │{}", pad29(r2)),
                    format!("left  │{}", " ".repeat(29)),
                ],
            ),
        ]
    };

    // R4-M1 valid completions (rows 1..3 of the R4 table):
    // 1) 24 digits + `%2` (26 cols, p=3, supported by row 0's origin margin p=2) + `Fabc`
    // 2) 25 digits + `%`  (26 cols, p=3, supported by row 0's origin margin p=2) + `2Fabc`
    // 3) 25 digits + `%2` (27 cols, p=2) + `Fabc`
    let r0 = "https://example.org/records";
    for (r1, r2, expected_url, expected_joins) in [
        (
            "123456789012345678901234%2",
            "Fabc",
            "https://example.org/records123456789012345678901234%2Fabc",
            vec![27u32, 53],
        ),
        (
            "1234567890123456789012345%",
            "2Fabc",
            "https://example.org/records1234567890123456789012345%2Fabc",
            vec![27u32, 53],
        ),
        (
            "1234567890123456789012345%2",
            "Fabc",
            "https://example.org/records1234567890123456789012345%2Fabc",
            vec![27u32, 54],
        ),
    ] {
        for (cols, base, owned_rows) in layouts(r0, r1, r2) {
            let rows: Vec<&str> = owned_rows.iter().map(String::as_str).collect();
            let expected_spans = vec![
                GridSpan {
                    row: 0,
                    start_col: base,
                    end_col: base + r0.len() as i32,
                },
                GridSpan {
                    row: 1,
                    start_col: base,
                    end_col: base + r1.len() as i32,
                },
                GridSpan {
                    row: 2,
                    start_col: base,
                    end_col: base + r2.len() as i32,
                },
            ];
            let mut touches: Vec<(i32, i32)> = (0..27).map(|c| (0, base + c)).collect();
            touches.extend([(1, base + 1), (1, base + 20), (2, base), (2, base + 2)]);
            for touch in touches {
                let hit = at(&rows, cols, touch);
                assert_eq!(
                    hit.url.as_deref(),
                    Some(expected_url),
                    "cols={cols} base={base} r1={r1} touch={touch:?}"
                );
                assert!(hit.inferred);
                assert_eq!(hit.spans, expected_spans);
                assert_eq!(hit.joins, expected_joins);
                assert_eq!(
                    hit.candidates
                        .iter()
                        .map(|c| c.url.as_str())
                        .collect::<Vec<_>>(),
                    [r0]
                );
            }
        }
    }

    // R4-M1 uncompleted percent escapes on pure-digit and alphanumeric middle rows (rows 4..5 of
    // the R4 table, plus 24-digit p=3 and short `/id` variants): row 0 must NEVER direct-open across
    // any of the 81 touch points per case, and row 1 must NEVER offer a broken `%` / `%2` candidate.
    for (upper, r1) in [
        (r0, "1234567890123456789012345%2"),
        (r0, "123456789012345678901234%2"),
        (r0, "a234567890123456789012345%2"),
        ("https://docs.example.org/id", "1234567890123456789012345%2"),
    ] {
        for bad_r2 in ["ZZZ", ""] {
            for (cols, base, owned_rows) in layouts(upper, r1, bad_r2) {
                let rows: Vec<&str> = owned_rows.iter().map(String::as_str).collect();
                for offset in 0..27 {
                    let hit0 = at(&rows, cols, (0, base + offset));
                    assert_eq!(hit0.url.as_deref(), Some(upper));
                    assert!(
                        !direct(&hit0) && hit0.needs_confirm && hit0.candidates.is_empty(),
                        "cols={cols} base={base} upper={upper} r1={r1} r2={bad_r2:?} col={offset}: {hit0:?}"
                    );
                }
                let hit1 = at(&rows, cols, (1, base + 1));
                assert_eq!(
                    hit1.url, None,
                    "cols={cols} base={base} r1={r1} r2={bad_r2:?}: {hit1:?}"
                );
                assert!(hit1.candidates.is_empty());
            }
        }
    }

    // Non-blocking polish: 33-col labeled neighbor URLs (below OR above) do not supply fake
    // repeated-right-margin evidence for an unrelated short URL + `bcdef`, while keeping their own hit.
    for (labeled, expected_labeled_url, touch_col) in [
        ("官网：https://example.org/", "https://example.org/", 12),
        ("URL: https://example.org/x", "https://example.org/x", 12),
        ("url=https://example.org/ab", "https://example.org/ab", 12),
    ] {
        let below = ["https://example.org/docs/a", "bcdef", labeled, ""];
        let hit_top = at(&below, 33, (0, 8));
        assert_eq!(
            hit_top.url.as_deref(),
            Some("https://example.org/docs/a"),
            "{labeled}"
        );
        assert!(
            !hit_top.inferred && hit_top.candidates.is_empty(),
            "{labeled}: {hit_top:?}"
        );
        assert_eq!(at(&below, 33, (1, 0)).url, None, "{labeled}");
        let hit_lbl = at(&below, 33, (2, touch_col));
        assert_eq!(
            hit_lbl.url.as_deref(),
            Some(expected_labeled_url),
            "{labeled}"
        );

        let above = [labeled, "https://example.org/docs/a", "bcdef", ""];
        let hit_mid = at(&above, 33, (1, 8));
        assert_eq!(
            hit_mid.url.as_deref(),
            Some("https://example.org/docs/a"),
            "above {labeled}"
        );
        assert!(
            !hit_mid.inferred && hit_mid.candidates.is_empty(),
            "above {labeled}: {hit_mid:?}"
        );
        assert_eq!(at(&above, 33, (2, 0)).url, None, "above {labeled}");
    }
}

#[test]
fn tight_labeled_current_links_ignore_preceding_links_across_completions_failures_and_neighbors() {
    // R5-M1a: 29-col content block in single-pane (29 cols), left split pane (60 cols, `│` at 29),
    // and right split pane (36 cols, `│` at 6). Varying row 0 between `""`,
    // `"url=https://example.org:443"`, and `"https://docs.example.org"` must NEVER alter the target,
    // risk flags, candidates, or spans of a tight-labeled link on row 1 (`url=` / `URL:`).
    let layouts_4 = |r0: &str, r1: &str, r2: &str, r3: &str| -> Vec<(i32, i32, Vec<String>)> {
        let pad29 = |s: &str| format!("{s:<29}");
        vec![
            (
                29,
                0,
                vec![
                    r0.to_string(),
                    r1.to_string(),
                    r2.to_string(),
                    r3.to_string(),
                    String::new(),
                ],
            ),
            (
                60,
                0,
                vec![
                    format!("{}│ other", pad29(r0)),
                    format!("{}│ other", pad29(r1)),
                    format!("{}│ other", pad29(r2)),
                    format!("{}│ other", pad29(r3)),
                    format!("{}│ other", " ".repeat(29)),
                ],
            ),
            (
                36,
                7,
                vec![
                    format!("left  │{}", pad29(r0)),
                    format!("left  │{}", pad29(r1)),
                    format!("left  │{}", pad29(r2)),
                    format!("left  │{}", pad29(r3)),
                    format!("left  │{}", " ".repeat(29)),
                ],
            ),
        ]
    };

    let row0_variants = [
        "",
        "url=https://example.org:443",
        "https://docs.example.org",
    ];
    let row1_variants = ["url=https://example.org/abc", "URL:https://example.org/abc"];
    let short_url = "https://example.org/abc";

    for r0 in row0_variants {
        for r1 in row1_variants {
            // 1. Valid 3-row percent completions (`24 digits + %2` + `Fabc` and `25 digits + %` + `2Fabc`).
            for (r2, r3, expected_url) in [
                (
                    "123456789012345678901234%2",
                    "Fabc",
                    "https://example.org/abc123456789012345678901234%2Fabc",
                ),
                (
                    "1234567890123456789012345%",
                    "2Fabc",
                    "https://example.org/abc1234567890123456789012345%2Fabc",
                ),
            ] {
                for (cols, base, owned_rows) in layouts_4(r0, r1, r2, r3) {
                    let rows: Vec<&str> = owned_rows.iter().map(String::as_str).collect();
                    let expected_spans = vec![
                        GridSpan {
                            row: 1,
                            start_col: base + 4,
                            end_col: base + 27,
                        },
                        GridSpan {
                            row: 2,
                            start_col: base,
                            end_col: base + r2.len() as i32,
                        },
                        GridSpan {
                            row: 3,
                            start_col: base,
                            end_col: base + r3.len() as i32,
                        },
                    ];
                    let mut touches: Vec<(i32, i32)> = (4..27).map(|c| (1, base + c)).collect();
                    touches.extend([(2, base + 1), (2, base + 20), (3, base), (3, base + 2)]);
                    for touch in touches {
                        let hit = at(&rows, cols, touch);
                        assert_eq!(
                            hit.url.as_deref(),
                            Some(expected_url),
                            "r0={r0:?} r1={r1} r2={r2} cols={cols} touch={touch:?}"
                        );
                        assert!(hit.inferred);
                        assert_eq!(hit.spans, expected_spans);
                        assert_eq!(hit.joins, [23, 49]);
                        assert_eq!(
                            hit.candidates
                                .iter()
                                .map(|c| c.url.as_str())
                                .collect::<Vec<_>>(),
                            [short_url]
                        );
                    }
                }
            }

            // 2. Uncompleted percent escapes (`ZZZ` or `""` on row 3): every touch on row 1's 23 URL
            // cells must require confirmation (`!direct`) with zero invalid `%` / `%2` candidates.
            for r2 in ["123456789012345678901234%2", "1234567890123456789012345%2"] {
                for bad_r3 in ["ZZZ", ""] {
                    for (cols, base, owned_rows) in layouts_4(r0, r1, r2, bad_r3) {
                        let rows: Vec<&str> = owned_rows.iter().map(String::as_str).collect();
                        let expected_span = vec![GridSpan {
                            row: 1,
                            start_col: base + 4,
                            end_col: base + 27,
                        }];
                        for c in 4..27 {
                            let hit1 = at(&rows, cols, (1, base + c));
                            assert_eq!(hit1.url.as_deref(), Some(short_url));
                            assert_eq!(hit1.spans, expected_span);
                            assert!(
                                !direct(&hit1) && hit1.needs_confirm && hit1.candidates.is_empty(),
                                "r0={r0:?} r1={r1} r2={r2} r3={bad_r3:?} cols={cols} col={c}: {hit1:?}"
                            );
                        }
                        let hit2 = at(&rows, cols, (2, base + 1));
                        assert_eq!(hit2.url, None);
                        assert!(hit2.candidates.is_empty());
                    }
                }
            }
        }
    }

    // R5-M1b: 33-col neighbor links above a tight-labeled link (`url=https://example.org/ab` or
    // `URL:https://example.org/ab`, 26 cols, p=7) must never supply fake repeated-right-margin
    // evidence to join `bcdef` on row 2.
    for prev_link in [
        "",
        "https://example.org/docs/b",
        "url=https://example.org:443",
        "官网：https://example.org/",
    ] {
        for cur_link in ["url=https://example.org/ab", "URL:https://example.org/ab"] {
            let rows = [prev_link, cur_link, "bcdef", ""];
            let hit1 = at(&rows, 33, (1, 12));
            assert_eq!(
                hit1.url.as_deref(),
                Some("https://example.org/ab"),
                "prev={prev_link:?} cur={cur_link}"
            );
            assert!(
                !hit1.inferred && hit1.candidates.is_empty(),
                "prev={prev_link:?} cur={cur_link}: {hit1:?}"
            );
            assert_eq!(
                hit1.spans,
                [GridSpan {
                    row: 1,
                    start_col: 4,
                    end_col: 26,
                }]
            );
            assert_eq!(
                at(&rows, 33, (2, 1)).url,
                None,
                "prev={prev_link:?} cur={cur_link}"
            );
        }
    }

    // Unjoined wide-margin URL on row 0 (`p = 7` on 33 cols) also cannot be borrowed by row 1..2.
    let unjoined_33 = [
        "https://example.org/docs/b",
        "123456789012345678901234%2",
        "Fabc",
        "",
    ];
    let hit_u0 = at(&unjoined_33, 33, (0, 8));
    assert_eq!(hit_u0.url.as_deref(), Some("https://example.org/docs/b"));
    assert!(!hit_u0.inferred);
    assert_eq!(at(&unjoined_33, 33, (1, 2)).url, None);
    assert_eq!(at(&unjoined_33, 33, (2, 0)).url, None);
}

#[test]
fn explicit_soft_wrap_and_pane_lines_preserve_word_boundaries_and_aligned_neighbors() {
    #[derive(Clone, Copy)]
    enum Row0Join {
        SoftWrap,
        HardWrap,
        PaneReport,
    }

    let first = format!("{:>27}", "/tmp/demo");
    let row1 = " 和 https://example.org/a";

    let run_at = |lines: &[&str], mode: Row0Join, touch: (i32, i32)| -> TextHit {
        let wraps: &[usize] = match mode {
            Row0Join::SoftWrap => &[0],
            Row0Join::HardWrap | Row0Join::PaneReport => &[],
        };
        let mut snap = screen(lines, wraps, 27, touch);
        if matches!(mode, Row0Join::PaneReport) {
            snap.pane_lines = Some(PaneLines {
                top_row: 0,
                left_col: 0,
                right_col: 27,
                lines: vec![format!("{first}{row1}")],
            });
        }
        recognize_selection(&snap, ALL).unwrap()
    };

    for mode in [Row0Join::SoftWrap, Row0Join::HardWrap, Row0Join::PaneReport] {
        // 1a. Short numeric tail `"12"`: all 21 link cells on row 1 (`4..25`) and both tail cells
        // on row 2 (`0..2`) offer whole `"https://example.org/a12"` and candidate `"https://example.org/a"`.
        let lines_short = [first.as_str(), row1, "12", ""];
        let expected_spans_2 = vec![
            GridSpan {
                row: 1,
                start_col: 4,
                end_col: 25,
            },
            GridSpan {
                row: 2,
                start_col: 0,
                end_col: 2,
            },
        ];
        let mut touches_2: Vec<(i32, i32)> = (4..25).map(|c| (1, c)).collect();
        touches_2.extend([(2, 0), (2, 1)]);
        for touch in touches_2 {
            let hit = run_at(&lines_short, mode, touch);
            assert_eq!(hit.url.as_deref(), Some("https://example.org/a12"));
            assert!(hit.inferred);
            assert_eq!(hit.spans, expected_spans_2);
            assert_eq!(hit.joins, [21]);
            assert_eq!(
                hit.candidates
                    .iter()
                    .map(|c| c.url.as_str())
                    .collect::<Vec<_>>(),
                ["https://example.org/a"]
            );
        }
        // Touching `/tmp/demo` on row 0 never leaks into row 1's URL (and under SoftWrap keeps its AbsolutePath).
        let row0_hit = run_at(&lines_short, mode, (0, 20));
        assert_eq!(row0_hit.url, None);
        if matches!(mode, Row0Join::SoftWrap) {
            assert_eq!(row0_hit.entity, TextEntity::AbsolutePath);
        }

        // 1b. 23 digits + `%2` + `Fabc`: joins all 3 link rows with joins `[21, 46]`.
        let lines_pct_ok = [
            first.as_str(),
            row1,
            "12345678901234567890123%2",
            "Fabc",
            "",
        ];
        let expected_spans_3 = vec![
            GridSpan {
                row: 1,
                start_col: 4,
                end_col: 25,
            },
            GridSpan {
                row: 2,
                start_col: 0,
                end_col: 25,
            },
            GridSpan {
                row: 3,
                start_col: 0,
                end_col: 4,
            },
        ];
        let mut touches_3: Vec<(i32, i32)> = (4..25).map(|c| (1, c)).collect();
        touches_3.extend([(2, 1), (2, 20), (3, 0), (3, 2)]);
        for touch in touches_3 {
            let hit = run_at(&lines_pct_ok, mode, touch);
            assert_eq!(
                hit.url.as_deref(),
                Some("https://example.org/a12345678901234567890123%2Fabc")
            );
            assert!(hit.inferred);
            assert_eq!(hit.spans, expected_spans_3);
            assert_eq!(hit.joins, [21, 46]);
            assert_eq!(
                hit.candidates
                    .iter()
                    .map(|c| c.url.as_str())
                    .collect::<Vec<_>>(),
                ["https://example.org/a"]
            );
        }

        // 1c. 23 digits + `%2` + `ZZZ` / `""`: preserves confirmation prompt (`needs_confirm = true`, `!direct`).
        for bad_tail in ["ZZZ", ""] {
            let lines_pct_bad = [
                first.as_str(),
                row1,
                "12345678901234567890123%2",
                bad_tail,
                "",
            ];
            for col in 4..25 {
                let hit = run_at(&lines_pct_bad, mode, (1, col));
                assert_eq!(hit.url.as_deref(), Some("https://example.org/a"));
                assert_eq!(
                    hit.spans,
                    [GridSpan {
                        row: 1,
                        start_col: 4,
                        end_col: 25,
                    }]
                );
                assert!(!direct(&hit) && hit.needs_confirm && hit.candidates.is_empty());
            }
            assert_eq!(run_at(&lines_pct_bad, mode, (2, 1)).url, None);
        }
    }

    // Trailing blank at the end of soft-wrapped row 0 (`"/tmp/demo "` ending at col 27) also
    // separates `/tmp/demo` from col-0 `https://example.org/a` on row 1.
    let first_trailing_space = format!("{:>26} ", "/tmp/demo");
    let trailing_space_lines = [
        first_trailing_space.as_str(),
        "https://example.org/abcde",
        "12",
        "",
    ];
    let hit_ts =
        recognize_selection(&screen(&trailing_space_lines, &[0], 27, (1, 8)), ALL).unwrap();
    assert_eq!(hit_ts.url.as_deref(), Some("https://example.org/abcde12"));
    assert!(hit_ts.inferred);

    // Positive controls: genuinely unbroken soft-wrapped col-0 query values and split schemes still join.
    let wrapped_query = ["https://a.example/go?next=x", "https://b.example/ok", ""];
    let hit_wq = recognize_selection(&screen(&wrapped_query, &[0], 27, (0, 5)), ALL).unwrap();
    assert_eq!(
        hit_wq.url.as_deref(),
        Some("https://a.example/go?next=xhttps://b.example/ok")
    );
    assert!(!hit_wq.inferred);

    let wrapped_scheme = [
        "See                   https",
        "://example.org/abcdefghij",
        "12",
        "",
    ];
    let hit_ws = recognize_selection(&screen(&wrapped_scheme, &[0], 27, (1, 5)), ALL).unwrap();
    assert_eq!(
        hit_ws.url.as_deref(),
        Some("https://example.org/abcdefghij12")
    );
    assert!(hit_ws.inferred);
}

#[test]
fn internal_variation_selectors_do_not_hide_truncation_markers_and_tainted_url_text_withholds_share()
 {
    // Truncation markers split by invisible/variation-selector characters still set may_be_cut = true.
    for cut_line in [
        "https://docs.example.org/a.\u{fe0f}.",
        "https://docs.example.org/a..\u{fe0f}",
        "(https://docs.example.org/a.\u{fe0f}.)",
        "https://docs.example.org\u{ff1a}\u{fe0f}",
        "https://docs.example.org>\u{200b}",
    ] {
        let s = zero_width_screen(&[cut_line, ""], 80, (0, 10));
        let hit = recognize_selection(&s, ALL).unwrap();
        assert!(hit.may_be_cut, "{cut_line}: {hit:?}");
        assert_eq!(
            hit.actions,
            [TextAction::CopyLink, TextAction::Paste],
            "{cut_line}"
        );
    }

    // Isolated CJK quote inside prose explanation after a clause mark stays copy-only without false cut.
    let s_prose_quote = zero_width_screen(
        &[
            "https://example.org\u{ff0c}\u{8bf4}\u{660e}\u{2060}\u{300d}",
            "",
        ],
        80,
        (0, 8),
    );
    let hit_prose_quote = recognize_selection(&s_prose_quote, ALL).unwrap();
    assert!(!hit_prose_quote.may_be_cut, "{hit_prose_quote:?}");
    assert_eq!(
        hit_prose_quote.actions,
        [TextAction::CopyLink, TextAction::Paste]
    );

    // Control/invisible characters inside URL-shaped tokens falling back to Text withhold Share,
    // while preserving verbatim copy_text and keeping Share on ordinary non-URL words.
    for tainted in [
        "https://example.org/a\u{202e}b",
        "https://example.org\u{2060}\u{ff1a}\u{ff18}\u{ff10}",
        "ht\u{200b}tps://example.org/docs",
        "https://docs.example.org:\u{fe0f}",
    ] {
        let s = zero_width_screen(&[tainted, ""], 80, (0, 5));
        let hit = recognize_selection(&s, ALL).unwrap();
        assert_eq!(hit.entity, TextEntity::Text, "{tainted}: {hit:?}");
        assert_eq!(hit.copy_text, tainted, "{tainted}");
        assert_eq!(
            hit.actions,
            [TextAction::Copy, TextAction::Paste],
            "{tainted}"
        );
    }

    for ordinary in ["hello", "\u{26a0}\u{fe0f}"] {
        let s = zero_width_screen(&[ordinary, ""], 80, (0, 0));
        let hit = recognize_selection(&s, ALL).unwrap();
        assert_eq!(hit.entity, TextEntity::Text, "{ordinary}");
        assert_eq!(
            hit.actions,
            [TextAction::Copy, TextAction::Paste, TextAction::Share],
            "{ordinary}"
        );
    }

    // Split-pane isolation: tainted continuation in left pane failing url::parse restricts left
    // single_row_chain fallback without restricting an independent clean URL in the right pane.
    let split_rows = [
        "官网\u{fe0f}：https://example.org/q  \u{2502} https://clean.example/docs",
        "uickstartxxxxxxxxxxxxxxxx%2  \u{2502} ok",
        "ZZZ                          \u{2502} other",
    ];
    let left_hit = recognize_selection(&zero_width_screen(&split_rows, 64, (0, 12)), ALL).unwrap();
    assert_eq!(left_hit.url.as_deref(), Some("https://example.org/q"));
    assert_eq!(left_hit.actions, [TextAction::CopyLink, TextAction::Paste]);
    let right_hit = recognize_selection(&zero_width_screen(&split_rows, 64, (0, 35)), ALL).unwrap();
    assert_eq!(right_hit.url.as_deref(), Some("https://clean.example/docs"));
    assert_eq!(
        right_hit.actions,
        [
            TextAction::Open,
            TextAction::CopyLink,
            TextAction::Share,
            TextAction::Paste,
        ]
    );

    // An independent plain word or path separated by a visible space from a zero-width-prefixed URL
    // keeps its own actions, while the right-hand URL retains its prefix restriction.
    for zw in ['\u{200b}', '\u{fe0f}'] {
        let row = format!("hello {zw}https://example.org/a");
        let word_hit =
            recognize_selection(&zero_width_screen(&[&row, ""], 60, (0, 2)), ALL).unwrap();
        assert_eq!(word_hit.entity, TextEntity::Text, "{zw:?}");
        assert_eq!(word_hit.copy_text, "hello", "{zw:?}");
        assert_eq!(
            word_hit.actions,
            [TextAction::Copy, TextAction::Paste, TextAction::Share],
            "{zw:?}"
        );

        let url_hit =
            recognize_selection(&zero_width_screen(&[&row, ""], 60, (0, 10)), ALL).unwrap();
        assert_eq!(
            url_hit.url.as_deref(),
            Some("https://example.org/a"),
            "{zw:?}"
        );
        assert_eq!(
            url_hit.actions,
            [TextAction::CopyLink, TextAction::Paste],
            "{zw:?}"
        );
    }

    let path_row = "/tmp/demo \u{200b}https://example.org/a";
    let path_hit =
        recognize_selection(&zero_width_screen(&[path_row, ""], 60, (0, 2)), ALL).unwrap();
    assert_eq!(path_hit.entity, TextEntity::AbsolutePath);
    assert_eq!(
        path_hit.actions,
        [TextAction::Preview, TextAction::Copy, TextAction::Paste]
    );
}
