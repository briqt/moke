// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Content-margin hard-wrap continuation, CJK prefix certainty, and `may_be_cut` vs `needs_confirm`.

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
        let hit = at(&para_lines, 58, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://docs.example.org/guides/getting-started")
        );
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
}

#[test]
fn repeated_wider_block_margin_joins_only_with_neighbor_evidence() {
    // `W = 56`, `E = 48` (`p = 8`): row 0 also wraps at col 48, confirming the 8-column box margin.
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
        "https://example.org/docs/a  │right-pane-output",
        "bcdef                       │https://other.example.org",
        "                            │done",
    ];
    for touch in [(0, 4), (0, 25), (1, 0), (1, 4)] {
        let hit = at(&lines, 57, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some("https://example.org/docs/abcdef"),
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
                    end_col: 5,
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
    // Glued multi-URL inside row: not cut at right end, requires context confirmation.
    let glued = at(
        &[
            "see https://a.test/r?list=https://b.test/b+https://c.test/c ok",
            "",
        ],
        80,
        (0, 12),
    );
    assert!(!glued.may_be_cut);
    assert!(glued.needs_confirm);
    assert!(glued.actions.contains(&TextAction::Open));

    // Host-only URL with ambiguous left prefix (`a=b=https://...`) but clean right blank margin:
    // requires confirmation, NOT falsely marked cut and NOT stripped to copy-only.
    let host_ambiguous = at(&["a=b=https://docs.example.org   ", ""], 45, (0, 12));
    assert_eq!(
        host_ambiguous.url.as_deref(),
        Some("https://docs.example.org")
    );
    assert!(!host_ambiguous.may_be_cut);
    assert!(host_ambiguous.needs_confirm);
    assert!(host_ambiguous.actions.contains(&TextAction::Open));

    // Host-only URL touching right screen edge: may be cut -> stripped to copy-only.
    let host_cut = at(&["https://docs.example.org", ""], 24, (0, 8));
    assert!(host_cut.may_be_cut);
    assert!(!host_cut.needs_confirm);
    assert_eq!(host_cut.actions, [TextAction::CopyLink, TextAction::Paste]);
}
