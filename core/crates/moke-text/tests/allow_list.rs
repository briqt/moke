// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Only an address whose extent and host are certain is offered to open without asking.

mod common;

use common::*;
use moke_text::*;

fn at(lines: &[&str], columns: i32, touch: (i32, i32)) -> TextHit {
    recognize_selection(&screen(lines, &[], columns, touch), ALL).unwrap()
}

/// Offered to open without a choice.
fn direct(hit: &TextHit) -> bool {
    hit.url.is_some()
        && !hit.may_be_cut
        && !hit.inferred
        && matches!(
            hit.actions.first(),
            Some(TextAction::Open | TextAction::ForwardOpen)
        )
}

fn opens(hit: &TextHit) -> bool {
    hit.actions
        .iter()
        .any(|a| matches!(a, TextAction::Open | TextAction::ForwardOpen))
}

#[test]
fn a_short_split_never_joins_the_right_column() {
    for right in ["log=https://b.test/b", "URL:https://b.test/b", "other"] {
        let row = format!("https://a.test/a|{right}");
        let lines = [row.as_str(), "                |x", ""];
        for col in 0..row.len() as i32 {
            let hit = at(&lines, 40, (0, col));
            if let Some(url) = &hit.url {
                assert!(!url.contains('|'), "{row} {col}: {url}");
                assert!(!direct(&hit), "{row} {col}: {hit:?}");
            }
        }
        assert_eq!(
            at(&lines, 40, (0, 5)).url.as_deref(),
            Some("https://a.test/a")
        );
    }
}

#[test]
fn an_ellipsis_before_padding_or_a_border_is_a_cut() {
    for (line, cols) in [
        ("\u{2502} https://docs.example.org... \u{2502}", 40),
        ("see https://docs.example.org:80...  ok", 40),
        ("see https://docs.example.org...", 40),
        ("see https://docs.example.org/guide... ok", 50),
    ] {
        let hit = at(&[line, ""], cols, (0, 10));
        assert!(!direct(&hit), "{line}: {hit:?}");
        if hit
            .url
            .as_deref()
            .is_some_and(|u| !u.trim_start_matches("https://").contains('/'))
        {
            // Even the host or port may be cut: copy only.
            assert!(!opens(&hit), "{line}: {hit:?}");
        }
    }
    // A border right after the address, with or without one blank.
    for line in [
        "\u{2502}https://docs.example.org/x\u{2502} y",
        "\u{2502} https://docs.example.org/x \u{2502} y",
        "| https://docs.example.org/x | y",
    ] {
        assert!(!direct(&at(&[line, ""], 40, (0, 8))), "{line}");
    }
}

#[test]
fn a_host_that_does_not_round_trip_is_never_opened() {
    for host in [
        "docs.example\u{3002}%6frg",
        "docs.example\u{ff0e}org",
        "docs.example\u{3002}org",
        "docs.ex%61mple.org",
        "d\u{f6}cs.example.org",
    ] {
        let line = format!("see https://{host}/path ok");
        let hit = at(&[&line, ""], 50, (0, 8));
        assert!(!opens(&hit), "{host}: {hit:?}");
    }
}

#[test]
fn an_address_inside_another_is_never_cut_after_an_open_bracket() {
    let outer = "https://a.test/r?next=(https://b.test/b)";
    let line = format!("see {outer} ok");
    for col in [4, 10, 30, 40] {
        let hit = at(&[&line, ""], 60, (0, col));
        assert_eq!(hit.url.as_deref(), Some(outer), "{col}");
        assert!(direct(&hit));
    }
    // A list of addresses in one value is kept whole, but not opened without asking.
    let list = "https://a.test/r?urls=https://b.test/b,https://c.test/c";
    let line = format!("see {list} ok");
    for col in [6, 30, 50] {
        let hit = at(&[&line, ""], 70, (0, col));
        assert_eq!(hit.url.as_deref(), Some(list), "{col}");
        assert!(!direct(&hit));
    }
}

#[test]
fn text_glued_after_an_address_makes_it_uncertain() {
    for (line, col, expected) in [
        (
            "see https://a.test/a\u{ff08}1\u{ff09}.txt ok",
            8,
            "https://a.test/a",
        ),
        (
            "see https://a.test/a\u{3002}\u{5907}\u{4efd}.txt ok",
            8,
            "https://a.test/a",
        ),
        (
            "see https://a.test/1\u{3001}\u{65b9}\u{6848}.docx ok",
            8,
            "https://a.test/1",
        ),
    ] {
        let hit = at(&[line, ""], 50, (0, col));
        assert_eq!(hit.url.as_deref(), Some(expected), "{line}");
        assert!(!direct(&hit), "{line}: {hit:?}");
    }
    // Normal Chinese sentence punctuation and full-width brackets still open directly.
    for (line, col) in [
        ("\u{8bf7}\u{8bbf}\u{95ee} https://a.test/path\u{3002}", 10),
        (
            "\u{8bf7}\u{8bbf}\u{95ee} https://a.test/path\u{3002}\u{7136}\u{540e}",
            10,
        ),
        ("\u{ff08}https://a.test/path\u{ff09}", 6),
    ] {
        let hit = at(&[line, ""], 50, (0, col));
        assert_eq!(hit.url.as_deref(), Some("https://a.test/path"), "{line}");
        assert!(direct(&hit), "{line}: {hit:?}");
    }
}

#[test]
fn copy_only_offers_no_share() {
    let mut s = screen(&["https://docs.example.org", "# Notes"], &[], 24, (0, 5));
    s.stamp.alternate = true;
    let hit = recognize_selection(&s, ALL).unwrap();
    assert_eq!(hit.actions, [TextAction::CopyLink, TextAction::Paste]);
    let no_forward = SelectionCaps {
        can_forward: false,
        ..ALL
    };
    let hit = recognize_selection(
        &screen(&["http://127.0.0.2:8080/ ", ""], &[], 40, (0, 3)),
        no_forward,
    )
    .unwrap();
    assert_eq!(hit.actions, [TextAction::CopyLink, TextAction::Paste]);
}

const URLS: [&str; 2] = [
    "https://docs.example.org/guide/getting-started/install?lang=en#linux",
    "https://example.com/download/release/v1.2.3/package-linux-arm64.tar.gz",
];

/// Common forms of links in output stay offered to open directly at every width.
#[test]
fn common_links_open_directly_at_every_width() {
    let forms: [fn(&str) -> String; 5] = [
        |u| format!("Read {u} for details"),
        |u| format!("Docs ({u}) here"),
        |u| format!("Docs: {u} ok"),
        |u| format!("Link \"{u}\" here"),
        |u| format!("Link <{u}> here"),
    ];
    let mut touches = 0;
    for url in URLS {
        for form in forms {
            let line = form(url);
            let offset = line.find(url).unwrap();
            for width in [20usize, 33, 45, 61, 80, 120, 200] {
                let rows = chunks(&line, width);
                let wraps: Vec<usize> = (0..rows.len() - 1).collect();
                let mut lines: Vec<&str> = rows.iter().map(String::as_str).collect();
                lines.push("$ ");
                for i in offset..offset + url.len() {
                    let touch = ((i / width) as i32, (i % width) as i32);
                    let hit =
                        recognize_selection(&screen(&lines, &wraps, width as i32, touch), ALL)
                            .unwrap();
                    assert_eq!(hit.url.as_deref(), Some(url), "{line:?} {width} {touch:?}");
                    assert!(direct(&hit), "{line:?} {width} {touch:?}: {hit:?}");
                    touches += 1;
                }
            }
        }
    }
    assert!(touches > 4000);
}

/// A small deterministic generator, so the property test needs no extra crate.
struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        self.0
    }

    fn pick<'a>(&mut self, items: &[&'a str]) -> &'a str {
        items[(self.next() % items.len() as u64) as usize]
    }
}

/// Display width in the test screen's columns.
fn width_of(c: char) -> usize {
    if c.is_ascii() || ('\u{2500}'..='\u{257f}').contains(&c) || c == '\u{2026}' {
        1
    } else {
        2
    }
}

/// The byte offset of the glyph at display column `col`.
fn offset_at(row: &str, col: i32) -> usize {
    let mut x = 0;
    for (i, c) in row.char_indices() {
        if x as i32 >= col {
            return i;
        }
        x += width_of(c);
    }
    row.len()
}

fn balanced(text: &str) -> bool {
    let pairs = [
        ('(', ')'),
        ('[', ']'),
        ('{', '}'),
        ('<', '>'),
        ('\u{ff08}', '\u{ff09}'),
        ('\u{300c}', '\u{300d}'),
    ];
    let mut open = Vec::new();
    for c in text.chars() {
        if let Some((_, close)) = pairs.iter().find(|(o, _)| *o == c) {
            open.push(*close);
        } else if pairs.iter().any(|(_, close)| *close == c) && open.pop() != Some(c) {
            return false;
        }
    }
    open.is_empty()
}

/// Any address offered to open directly is a contiguous part of the source and meets the allow-list,
/// whatever surrounds it.
#[test]
fn every_direct_address_meets_the_allow_list() {
    let cores = [
        "https://example.com/a",
        "https://docs.example.org/guide/install",
        "https://example.com/p?q=1&r=2#f",
        "https://en.wikipedia.org/wiki/Foo_(bar)",
        "http://127.0.0.1:8080/x",
        "https://a.test/r?next=https://b.test/b",
        "https://example.com",
        "https://docs.example\u{3002}org/x",
        "https://docs.example\u{3002}%6frg/x",
        "https://ex%61mple.com/x",
        "https://a.test/a|https://b.test/b",
        "https://a.test/r?next=(https://b.test/b)",
    ];
    let before = [
        "", "", "(", "[", "<", "\"", "'", "url=", "|", "\u{2502}", "x", "see:", "\u{ff08}", "a|",
    ];
    let after = [
        "",
        "",
        ")",
        "]",
        ">",
        "\"",
        "'",
        ".",
        ",",
        "...",
        "\u{2026}",
        "~",
        "|",
        "|x",
        "\u{2502}",
        " \u{2502}",
        " |",
        "\u{3002}",
        "\u{3002}%6f",
        "\u{ff08}1\u{ff09}",
        ":80",
        ":",
        ")[b](https://b.test/b)",
    ];
    let lead = ["", "see ", "  ", "\u{2502} ", "| "];
    let pad = ["", " ", "  ", "   "];
    let below = ["", "$ ", "x", "~", "https://other.test/"];
    let mut rng = Rng(0x9e37_79b9_7f4a_7c15);
    let mut directs = 0;
    for _ in 0..3000 {
        let core = rng.pick(&cores);
        let row = format!(
            "{}{}{}{}{}",
            rng.pick(&lead),
            rng.pick(&before),
            core,
            rng.pick(&after),
            rng.pick(&pad)
        );
        let shown: usize = row.chars().map(width_of).sum();
        let width = (shown + (rng.next() % 3) as usize) as i32;
        let lines = [row.as_str(), rng.pick(&below), ""];
        for col in 0..shown as i32 {
            let hit = at(&lines, width, (0, col));
            if !direct(&hit) {
                continue;
            }
            directs += 1;
            let url = hit.url.as_deref().unwrap();
            assert_eq!(hit.spans.len(), 1);
            let start = offset_at(&row, hit.spans[0].start_col);
            let end = start + url.len();
            assert_eq!(row.get(start..end), Some(url), "{row:?}");
            // The unbroken token around it.
            let token_start = row[..start].rfind(' ').map_or(0, |i| i + 1);
            let token_end = row[end..].find(' ').map_or(row.len(), |i| end + i);
            let token = &row[token_start..token_end];
            let what = format!("{row:?} at {col}: {url}");
            assert!(!token.contains('|'), "{what}");
            assert!(balanced(token), "{what}");
            assert!(
                !token.ends_with("..") && !token.ends_with('\u{2026}') && !token.ends_with('~'),
                "{what}"
            );
            // It ends before a blank, not at the edge, and no border follows closely.
            let tail = &row[token_end..];
            assert!(
                row[..token_end].chars().map(width_of).sum::<usize>() < width as usize,
                "{what}"
            );
            let next = tail.trim_start_matches(' ');
            if tail.len() - next.len() <= 1 {
                assert!(!next.starts_with(['|', '\u{2502}']), "{what}");
            }
            // The host is plain ASCII and round-trips.
            let host = url.split_once("://").unwrap().1;
            let host = host.split(['/', '?', '#']).next().unwrap();
            assert!(
                host.chars()
                    .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | ':' | '[' | ']')),
                "{what}"
            );
            // Any other scheme in the token sits inside brackets or a query value, or the address is
            // wrapped in a pair of its own.
            let wrapped = row[token_start..start].ends_with(['(', '[', '<', '"', '\''])
                && row[end..].starts_with([')', ']', '>', '"', '\'']);
            let others = token.matches("://").count();
            if others > url.matches("://").count() {
                assert!(wrapped, "{what}");
            }
        }
    }
    assert!(directs > 1000, "{directs}");
}
