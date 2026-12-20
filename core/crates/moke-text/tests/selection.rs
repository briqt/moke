// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

mod common;

use moke_text::*;
use serde_json::Value;

fn stamp() -> SelectionStamp {
    SelectionStamp {
        session_id: "test".into(),
        binding: 1,
        alternate: false,
        screen_epoch: 0,
        generation: 1,
        shift: 0,
        version: 1,
    }
}

fn snapshot(lines: &[&str], columns: i32) -> TextSnapshot {
    let mut rows = Vec::new();
    for (i, line) in lines.iter().enumerate() {
        let mut col = 0;
        let mut layout = Vec::new();
        for c in line.chars() {
            let width = if c.is_ascii() { 1 } else { 2 };
            layout.extend([width, c.len_utf16() as u8]);
            col += i32::from(width);
        }
        let padding = usize::try_from(columns - col).unwrap();
        layout.extend([1, 1].repeat(padding));
        rows.push(TextRow {
            row: i as i32,
            start_col: 0,
            wraps_next: i + 1 < lines.len(),
            text: format!("{line}{}", " ".repeat(padding)),
            layout,
        });
    }
    TextSnapshot {
        stamp: stamp(),
        columns,
        touch_row: 0,
        touch_col: 0,
        left: TextEdge::Start,
        right: TextEdge::Margin,
        rows,
        explicit_links: None,
        grid: None,
        pane_lines: None,
        directories: Vec::new(),
    }
}

#[test]
fn annotated_actions_and_spans() {
    let dir =
        std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/smart-selection");
    let mut files: Vec<_> = std::fs::read_dir(dir)
        .unwrap()
        .map(|entry| {
            let entry = entry.unwrap();
            let len = entry.metadata().unwrap().len();
            (std::cmp::Reverse(len), entry.path())
        })
        .collect();
    files.sort();
    let files: Vec<_> = files.into_iter().map(|(_, path)| path).collect();
    let (opened, forwarded) = common::par_fold(
        &files,
        || (0usize, 0usize),
        |(opened, forwarded), file| {
            let f: Value = serde_json::from_slice(&std::fs::read(file).unwrap()).unwrap();
            let lines = f["rows"]
                .as_array()
                .unwrap()
                .iter()
                .map(|s| s.as_str().unwrap())
                .collect::<Vec<_>>();
            let cols = f["columns"].as_i64().unwrap() as i32;
            // The replayed screen has two empty rows below the annotated line.
            let mut screen_lines = lines.clone();
            screen_lines.extend(["", ""]);
            let wraps: Vec<usize> = (0..lines.len() - 1).collect();
            let start = f["start"].as_i64().unwrap_or(-1) as i32;
            let end = f["end"].as_i64().unwrap_or(-1) as i32;
            let url = f["target"].as_str();
            let mut scr = common::Screen::new(&screen_lines, &wraps, cols);
            for point in 0..cols * lines.len() as i32 {
                let s = scr.at((point / cols, point % cols));
                let hit = recognize_selection(
                    s,
                    SelectionCaps {
                        can_open: true,
                        can_forward: true,
                        can_sftp: true,
                    },
                )
                .unwrap();
                let expected = url.filter(|_| (start..end).contains(&point));
                assert_eq!(hit.url.as_deref(), expected, "{file:?} at {point}");
                if let Some(uri) = expected {
                    assert_eq!(hit.copy_text, uri);
                    assert_eq!(
                        hit.may_be_cut,
                        f["may_be_cut"].as_bool().unwrap_or(false),
                        "{file:?} at {point}"
                    );
                    assert_eq!(
                        hit.needs_confirm,
                        f["needs_confirm"].as_bool().unwrap_or(false),
                        "{file:?} at {point}"
                    );
                    let spans: Vec<GridSpan> = (start / cols..=(end - 1) / cols)
                        .map(|row| GridSpan {
                            row,
                            start_col: (start - row * cols).max(0),
                            end_col: (end - row * cols).min(cols),
                        })
                        .collect();
                    assert_eq!(spans, hit.spans);
                    if f["action"] == "copy" {
                        // The host may be cut: copy only.
                        assert!(hit.may_be_cut);
                        assert_eq!(hit.actions, [TextAction::CopyLink]);
                        continue;
                    }
                    let action = if f["action"] == "forward" {
                        *forwarded += 1;
                        assert_eq!(
                            hit.forward,
                            Some(ForwardEndpoint {
                                host: "localhost".into(),
                                port: 5173
                            })
                        );
                        TextAction::ForwardOpen
                    } else {
                        *opened += 1;
                        TextAction::Open
                    };
                    assert_eq!(hit.actions, [action, TextAction::CopyLink]);
                } else if let Some(path) =
                    f["path"].as_str().filter(|_| (start..end).contains(&point))
                {
                    let abs = path.starts_with('/');
                    assert_eq!(
                        hit.entity,
                        if abs {
                            TextEntity::AbsolutePath
                        } else {
                            TextEntity::RelativePath
                        }
                    );
                    assert_eq!(hit.copy_text, f["copy"].as_str().unwrap_or(path));
                    assert_eq!(
                        hit.path,
                        Some(PathTarget {
                            spelling: path.into(),
                            line: f["line"].as_u64().map(|n| n as u32),
                            column: f["column"].as_u64().map(|n| n as u32),
                            resolved: abs.then(|| path.into()),
                        })
                    );
                    let first = hit.spans.first().unwrap();
                    let last = hit.spans.last().unwrap();
                    assert_eq!(
                        (
                            first.row * cols + first.start_col,
                            last.row * cols + last.end_col
                        ),
                        (start, end)
                    );
                    let copy = [TextAction::Copy];
                    if abs {
                        assert_eq!(hit.actions, [TextAction::Preview, TextAction::Copy]);
                    } else {
                        assert_eq!(hit.actions, copy);
                    }
                    assert_eq!(
                        recognize_selection(
                            s,
                            SelectionCaps {
                                can_open: true,
                                can_forward: true,
                                can_sftp: false
                            }
                        )
                        .unwrap()
                        .actions,
                        copy
                    );
                } else {
                    assert_eq!(hit.entity, TextEntity::Text);
                    let expected: &[TextAction] =
                        if hit.copy_text.chars().all(char::is_whitespace) {
                            &[TextAction::Paste]
                        } else {
                            &[TextAction::Copy, TextAction::Paste]
                        };
                    assert_eq!(
                        hit.actions, expected,
                        "unexpected action at {point} in {file:?}"
                    );
                }
            }
        },
        |total, part| {
            total.0 += part.0;
            total.1 += part.1;
        },
    );
    assert!(opened > 0 && forwarded > 0);
}

#[test]
fn boundaries_authorities_and_capabilities() {
    let caps = SelectionCaps {
        can_open: true,
        can_forward: true,
        can_sftp: true,
    };
    for bad in [
        "ftp://x/https://example.org",
        "http://",
        "http://0x7f000001",
        "http://127.1",
        "https://user@example.org",
        "https://[::1",
        "http://x:65536",
        "http://x:/",
        "http://x/%az",
        "https://x/a\\b",
        "prefixhttps://x",
        "│https://example.org",
        "http://x/a\u{202e}b",
    ] {
        let s = snapshot(&[bad], 80);
        for col in 0..bad.len() as i32 {
            let mut at = s.clone();
            at.touch_col = col;
            assert!(
                recognize_selection(&at, caps).unwrap().url.is_none(),
                "{bad}"
            );
        }
    }
    let mut s = snapshot(&["HTTP://LOCALHOST/a_(b))"], 50);
    // Without forwarding a loopback address can only be copied.
    for (open, forward, len) in [(true, true, 2), (true, false, 1), (false, true, 1)] {
        let hit = recognize_selection(
            &s,
            SelectionCaps {
                can_open: open,
                can_forward: forward,
                can_sftp: true,
            },
        )
        .unwrap();
        assert_eq!(hit.copy_text, "HTTP://LOCALHOST/a_(b)");
        assert_eq!(hit.actions.len(), len);
    }
    s.left = TextEdge::Cut;
    assert!(recognize_selection(&s, caps).unwrap().url.is_none());
    s.rows[0].layout.pop();
    assert!(recognize_selection(&s, caps).is_none());
}

#[test]
fn pad_is_skipped_but_both_halves_of_a_wide_glyph_hit() {
    let mut s = snapshot(&["去 http://x/", "文件 OK"], 13);
    let first = &mut s.rows[0];
    first.text.pop();
    *first.layout.last_mut().unwrap() = 0;
    let caps = SelectionCaps {
        can_open: true,
        can_forward: false,
        can_sftp: true,
    };
    s.touch_row = 1;
    for col in 0..4 {
        s.touch_col = col;
        let hit = recognize_selection(&s, caps).unwrap();
        assert_eq!(hit.copy_text, "http://x/文件");
        assert_eq!(
            hit.spans[0],
            GridSpan {
                row: 0,
                start_col: 3,
                end_col: 12
            }
        );
        assert_eq!(
            hit.spans[1],
            GridSpan {
                row: 1,
                start_col: 0,
                end_col: 4
            }
        );
    }
    s.touch_row = 0;
    s.touch_col = 12;
    let pad = recognize_selection(&s, caps).unwrap();
    assert!(pad.url.is_none());
    assert_eq!(pad.copy_text, "");
    assert_eq!(pad.actions, [TextAction::Paste]);
}

#[test]
fn fallback_word_is_physical_and_nested_links_belong_to_outer_uri() {
    let caps = SelectionCaps {
        can_open: false,
        can_forward: false,
        can_sftp: true,
    };
    let mut s = snapshot(&["词，语word", "rest ok"], 10);
    s.touch_col = 4;
    assert_eq!(
        recognize_selection(&s, caps).unwrap().copy_text,
        "词，语word"
    );
    let uri = "https://example.org/?next=http://localhost:80";
    let mut s = snapshot(&[uri], 64);
    s.touch_col = 35;
    let hit = recognize_selection(&s, caps).unwrap();
    assert_eq!(hit.url.as_deref(), Some(uri));
    assert_eq!(hit.actions, [TextAction::CopyLink]);
}

#[test]
fn clipped_or_ambiguous_paths_cannot_offer_preview() {
    let caps = SelectionCaps {
        can_open: true,
        can_forward: true,
        can_sftp: true,
    };
    let mut s = snapshot(&["/work/report"], 12);
    let hit = |s: &TextSnapshot| recognize_selection(s, caps).unwrap();
    assert_eq!(hit(&s).entity, TextEntity::Text);
    s.right = TextEdge::Separated;
    assert_eq!(hit(&s).entity, TextEntity::AbsolutePath);
    s.left = TextEdge::Cut;
    assert_eq!(hit(&s).entity, TextEntity::Text);
    for text in [
        "(..//work/x)",
        "host:/work/x",
        "/work/file.",
        r#""/work/name"#,
        "`cat /work/x `",
        "│/work/x",
        "C:\\work/file",
    ] {
        let mut s = snapshot(&[text], 64);
        for col in 0..64 {
            s.touch_col = col;
            assert!(hit(&s).path.is_none(), "{text} at {col}");
        }
    }
}

#[test]
fn quoted_colons_and_combining_suffixes_are_copied_verbatim() {
    let caps = SelectionCaps {
        can_open: false,
        can_forward: false,
        can_sftp: true,
    };
    let mut s = snapshot(&[r#""/work/a%2Fb (old):12""#], 32);
    s.touch_col = 4;
    let hit = recognize_selection(&s, caps).unwrap();
    let path = hit.path.unwrap();
    assert_eq!(path.spelling, "/work/a%2Fb (old):12");
    assert_eq!(path.line, None);
    let mut s = snapshot(&["/tmp/e.txt"], 20);
    s.rows[0].text.insert(6, '\u{0301}');
    s.rows[0].layout[5 * 2 + 1] = 2;
    s.touch_col = 5;
    assert_eq!(
        recognize_selection(&s, caps).unwrap().copy_text,
        "/tmp/e\u{0301}.txt"
    );
}

#[test]
fn relative_paths_preview_only_with_a_directory() {
    let dir = |path: &str, from_row: i32, single_pane: bool| {
        vec![DirectoryEvidence {
            path: path.into(),
            from_row,
            until_row: i32::MAX,
            single_pane,
        }]
    };
    let lines = ["$ make", "error in src/main.rs:12:5: oops", "$ "];
    let mut s = common::screen(&lines, &[], 40, (1, 12));
    let hit = recognize_selection(&s, common::ALL).unwrap();
    assert_eq!(hit.entity, TextEntity::RelativePath);
    assert_eq!(hit.path.as_ref().unwrap().resolved, None);
    assert_eq!(hit.actions, [TextAction::Copy]);
    s.directories = dir("/work/demo/", 0, false);
    let hit = recognize_selection(&s, common::ALL).unwrap();
    assert_eq!(
        hit.path.unwrap().resolved.as_deref(),
        Some("/work/demo/src/main.rs")
    );
    assert_eq!(hit.actions, [TextAction::Preview, TextAction::Copy]);
    let no_sftp = SelectionCaps {
        can_sftp: false,
        ..common::ALL
    };
    assert_eq!(
        recognize_selection(&s, no_sftp).unwrap().actions,
        [TextAction::Copy]
    );
    // Output written after the next directory report belongs to whatever came next.
    s.directories = vec![DirectoryEvidence {
        path: "/work/demo".into(),
        from_row: 0,
        until_row: 1,
        single_pane: false,
    }];
    assert_eq!(
        recognize_selection(&s, common::ALL)
            .unwrap()
            .path
            .unwrap()
            .resolved,
        None
    );
    // Output written before the directory took effect belongs to an earlier directory.
    s.directories = dir("/work/demo", 2, false);
    assert_eq!(
        recognize_selection(&s, common::ALL)
            .unwrap()
            .path
            .unwrap()
            .resolved,
        None
    );
    // A multiplexer pane's directory needs a screen without other panes.
    s.directories = dir("/work/demo", 0, true);
    assert!(
        recognize_selection(&s, common::ALL)
            .unwrap()
            .path
            .unwrap()
            .resolved
            .is_some()
    );
    let split = [
        "$ make                │$ top",
        "error src/main.rs:12  │load 0.1",
        "$                     │",
    ];
    let mut s = common::screen(&split, &[], 40, (1, 8));
    s.directories = dir("/work/demo", 0, true);
    assert_eq!(
        recognize_selection(&s, common::ALL)
            .unwrap()
            .path
            .unwrap()
            .resolved,
        None
    );
    let stacked = [
        "error in src/main.rs:1 x",
        "────────────────────────",
        "$ top",
    ];
    let mut s = common::screen(&stacked, &[], 40, (0, 12));
    s.directories = dir("/work/demo", 0, true);
    assert_eq!(
        recognize_selection(&s, common::ALL)
            .unwrap()
            .path
            .unwrap()
            .resolved,
        None
    );
    s.directories = dir("/work/demo", 0, false);
    assert!(
        recognize_selection(&s, common::ALL)
            .unwrap()
            .path
            .unwrap()
            .resolved
            .is_some()
    );

    let mut home = common::screen(&["cat ~/notes.txt now"], &[], 40, (0, 6));
    home.directories = dir("/work", 0, false);
    let hit = recognize_selection(&home, common::ALL).unwrap();
    assert_eq!(hit.entity, TextEntity::RelativePath);
    assert_eq!(hit.path.unwrap().resolved, None);

    for (dir, spelling, expected) in [
        ("/", "a/b", Some("/a/b")),
        ("/w", "./a", Some("/w/a")),
        ("/w", ".//a", Some("/w/a")),
        ("/w", "../a", Some("/w/../a")),
        ("/w", "~/a", None),
        ("w", "a/b", None),
        ("//srv/w", "a/b", None),
        ("/w", "/abs", None),
        ("/w", "./", None),
    ] {
        assert_eq!(
            resolve_relative(dir, spelling).as_deref(),
            expected,
            "{dir} {spelling}"
        );
    }
}

#[test]
fn dead_cells_trailing_spaces_blanks_and_free_selection_actions() {
    assert_eq!(free_selection_actions(), vec![TextAction::Copy]);

    // 5-col wrapped row "abc " + dead cell followed by "中   ":
    // touching col 3 (real space before dead cell) preserves " " with Paste-only;
    // touching col 4 (dead cell) returns "" with Paste-only;
    // touching cols 0..3 ("abc") returns "abc" with [Copy, Paste].
    let mut s = snapshot(&["abc ", "中"], 5);
    s.rows[0].text = "abc ".into();
    s.rows[0].layout = vec![1, 1, 1, 1, 1, 1, 1, 1, 1, 0];

    s.touch_row = 0;
    s.touch_col = 1;
    let word = recognize_selection(&s, common::ALL).unwrap();
    assert_eq!(word.copy_text, "abc");
    assert_eq!(word.actions, [TextAction::Copy, TextAction::Paste]);

    s.touch_col = 3;
    let real_space = recognize_selection(&s, common::ALL).unwrap();
    assert_eq!(real_space.copy_text, " ");
    assert_eq!(real_space.actions, [TextAction::Paste]);

    s.touch_col = 4;
    let dead_cell = recognize_selection(&s, common::ALL).unwrap();
    assert_eq!(dead_cell.copy_text, "");
    assert_eq!(dead_cell.actions, [TextAction::Paste]);

    // Blank / non-ASCII whitespace / invisible-only cells offer Paste only.
    for (text, layout) in [
        ("     ", vec![1, 1, 1, 1, 1, 1, 1, 1, 1, 1]),
        ("\u{3000}   ", vec![2, 1, 1, 1, 1, 1, 1, 1]),
        ("\u{00a0}    ", vec![1, 1, 1, 1, 1, 1, 1, 1, 1, 1]),
        (" \u{200b}    ", vec![1, 2, 1, 1, 1, 1, 1, 1, 1, 1]),
        (" \u{fe0f}    ", vec![1, 2, 1, 1, 1, 1, 1, 1, 1, 1]),
    ] {
        let snap = TextSnapshot {
            stamp: stamp(),
            columns: 5,
            touch_row: 0,
            touch_col: 0,
            left: TextEdge::Start,
            right: TextEdge::Margin,
            rows: vec![TextRow {
                row: 0,
                start_col: 0,
                wraps_next: false,
                text: text.into(),
                layout,
            }],
            explicit_links: None,
            grid: None,
            pane_lines: None,
            directories: Vec::new(),
        };
        let hit = recognize_selection(&snap, common::ALL).unwrap();
        assert_eq!(hit.entity, TextEntity::Text, "{text:?}");
        assert_eq!(hit.actions, [TextAction::Paste], "{text:?}");
    }

    // Visible words with combining marks or embedded invisible characters offer [Copy, Paste]
    // and preserve verbatim copy_text.
    for (text, layout, expected_copy) in [
        (
            "e\u{0301}    ",
            vec![1, 2, 1, 1, 1, 1, 1, 1, 1, 1],
            "e\u{0301}",
        ),
        (
            "a\u{200b}b   ",
            vec![1, 2, 1, 1, 1, 1, 1, 1, 1, 1],
            "a\u{200b}b",
        ),
    ] {
        let snap = TextSnapshot {
            stamp: stamp(),
            columns: 5,
            touch_row: 0,
            touch_col: 0,
            left: TextEdge::Start,
            right: TextEdge::Margin,
            rows: vec![TextRow {
                row: 0,
                start_col: 0,
                wraps_next: false,
                text: text.into(),
                layout,
            }],
            explicit_links: None,
            grid: None,
            pane_lines: None,
            directories: Vec::new(),
        };
        let hit = recognize_selection(&snap, common::ALL).unwrap();
        assert_eq!(hit.entity, TextEntity::Text);
        assert_eq!(hit.copy_text, expected_copy);
        assert_eq!(hit.actions, [TextAction::Copy, TextAction::Paste]);
    }
}
