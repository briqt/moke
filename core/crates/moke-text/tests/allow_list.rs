// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Context certainty, authority completeness, and external action authorization invariants.

mod common;

use common::*;
use moke_text::*;

fn at(lines: &[&str], columns: i32, touch: (i32, i32)) -> TextHit {
    recognize_selection(&screen(lines, &[], columns, touch), ALL).unwrap()
}

/// Single-line canonical context certainty with immediate open/forward authorization.
fn direct(hit: &TextHit) -> bool {
    hit.url.is_some()
        && !hit.may_be_cut
        && !hit.needs_confirm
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

fn has_external_action(hit: &TextHit) -> bool {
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
        ("\u{2502} https://docs.example.org...   \u{2502}", 40),
        ("see https://docs.example.org:80...  ok", 40),
        ("see https://docs.example.org...", 40),
        ("see https://docs.example.org/guide... ok", 50),
        ("https://docs.example.org:   ", 40),
        ("\u{2502} https://docs.example.org:   \u{2502}", 40),
        ("http://[::1]:   ", 40),
    ] {
        let hit = at(&[line, ""], cols, (0, 10));
        assert!(!direct(&hit), "{line}: {hit:?}");
        if hit
            .url
            .as_deref()
            .is_some_and(|u| !u.split_once("://").unwrap().1.contains('/'))
        {
            // Even the host or port may be cut: copy only.
            assert!(!has_external_action(&hit), "{line}: {hit:?}");
            assert_eq!(hit.actions, [TextAction::CopyLink], "{line}");
        }
    }
    // Sentence colons after a path or an explicit port still open directly.
    for (line, expected) in [
        (
            "See https://docs.example.org/path: details",
            "https://docs.example.org/path",
        ),
        (
            "See https://docs.example.org:8080/path details",
            "https://docs.example.org:8080/path",
        ),
        (
            "See https://docs.example.org:8080: details",
            "https://docs.example.org:8080",
        ),
    ] {
        let hit = at(&[line, ""], 60, (0, 10));
        assert_eq!(hit.url.as_deref(), Some(expected), "{line}");
        assert!(direct(&hit), "{line}: {hit:?}");
    }
    // A border right after the address, with or without one blank; two or more blanks mean the
    // address ended before the pane or box margin.
    for line in [
        "\u{2502}https://docs.example.org/x\u{2502} y",
        "\u{2502} https://docs.example.org/x \u{2502} y",
        "| https://docs.example.org/x | y",
    ] {
        assert!(!direct(&at(&[line, ""], 40, (0, 8))), "{line}");
    }
    assert!(direct(&at(
        &["\u{2502} https://docs.example.org/x   \u{2502} y", ""],
        45,
        (0, 8)
    )));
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
    for outer in [
        "https://a.test/r?next=(https://b.test/b)",
        "https://a.test/r?url=https://b.test/b",
        "https://a.test/r?x=1&url=https://b.test/b",
    ] {
        let line = format!("see {outer} ok");
        for col in [4, 10, 28, (4 + outer.len() - 2) as i32] {
            let hit = at(&[&line, ""], 60, (0, col));
            assert_eq!(hit.url.as_deref(), Some(outer), "{outer} at {col}");
            assert!(direct(&hit), "{outer} at {col}: {hit:?}");
        }
    }
    // A list of addresses in one value is kept whole, and external open/share actions are withheld.
    for list in [
        "https://a.test/r?urls=https://b.test/b,https://c.test/c",
        "https://a.test/r?list=https://b.test/b+https://c.test/c",
        "https://a.test/r?next=(https://b.test/b+https://c.test/c)",
        "https://a.test/r?a=1url=https://b.test/b",
    ] {
        let line = format!("see {list} ok");
        for col in [6, 25, line.len() as i32 - 6] {
            let hit = at(&[&line, ""], 80, (0, col));
            assert_eq!(hit.url.as_deref(), Some(list), "{list} at {col}");
            assert!(!direct(&hit), "{list} at {col}: {hit:?}");
            assert!(!hit.may_be_cut, "{list} at {col}: {hit:?}");
            assert!(!has_external_action(&hit), "{list} at {col}: {hit:?}");
            assert_eq!(hit.actions, [TextAction::CopyLink]);
        }
    }
    // Two addresses glued together by a scheme character (`.`, `+`, `-`, letter, digit), or a
    // second address after `#`, a second `?`, or a nested query's `&name=`, withhold external
    // open/share actions at every width, including soft-wrapped rows.
    for glued in [
        "https://a.test/a.https://b.test/b",
        "https://a.test/a+https://b.test/b",
        "https://a.test/a-https://b.test/b",
        "https://a.test/axhttps://b.test/b",
        "https://a.test/a1HTTP://b.test/b",
        "https://a.test/#frag?url=https://b.test/b",
        "https://a.test/#frag?x=1&url=https://b.test/b",
        "https://a.test/x?page=1#frag?url=https://b.test/b",
        "https://a.test/r?a=1?url=https://b.test/b",
        "https://a.test/r?a=https://b.test/x?k=1&url=https://c.test/c",
        "https://a.test/r?a=https://b.test/b&url=https://c.test/c",
    ] {
        for width in [20usize, 24, 40, 70, 120] {
            let rows = chunks(glued, width);
            let wraps: Vec<usize> = (0..rows.len() - 1).collect();
            let mut lines: Vec<&str> = rows.iter().map(String::as_str).collect();
            lines.push("$ ");
            let mut scr = Screen::new(&lines, &wraps, width as i32);
            for i in 0..glued.len() {
                let touch = ((i / width) as i32, (i % width) as i32);
                let hit = recognize_selection(scr.at(touch), ALL).unwrap();
                assert_eq!(
                    hit.url.as_deref(),
                    Some(glued),
                    "{glued} w={width} {touch:?}"
                );
                assert!(!direct(&hit), "{glued} w={width} {touch:?}: {hit:?}");
                assert_eq!(
                    hit.may_be_cut,
                    glued.len().is_multiple_of(width),
                    "{glued} w={width} {touch:?}: {hit:?}"
                );
                assert!(
                    !has_external_action(&hit),
                    "{glued} w={width} {touch:?}: {hit:?}"
                );
                assert_eq!(hit.actions, [TextAction::CopyLink]);
            }
        }
    }
    // Shared middle quote `"url1"url2"` is not a paired wrapper around either address.
    for col in [6, 28] {
        let hit = at(
            &[r#"see "https://a.test/a"https://b.test/b" ok"#, ""],
            60,
            (0, col),
        );
        assert!(!has_external_action(&hit), "col={col}: {hit:?}");
        assert_eq!(hit.actions, [TextAction::CopyLink]);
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
    assert_eq!(hit.actions, [TextAction::CopyLink]);
    let no_forward = SelectionCaps {
        can_forward: false,
        ..ALL
    };
    let hit = recognize_selection(
        &screen(&["http://127.0.0.2:8080/ ", ""], &[], 40, (0, 3)),
        no_forward,
    )
    .unwrap();
    assert_eq!(hit.actions, [TextAction::CopyLink]);

    // Headless fallback without open or forward callbacks still withholds Share on loopback URLs,
    // while keeping Share on public URLs.
    let no_callbacks = SelectionCaps {
        can_open: false,
        can_forward: false,
        can_sftp: false,
    };
    for loopback in ["http://127.0.0.1:8080 ", "http://[::1]:8080 "] {
        let hit =
            recognize_selection(&screen(&[loopback, ""], &[], 40, (0, 5)), no_callbacks).unwrap();
        assert_eq!(hit.actions, [TextAction::CopyLink], "{loopback}");
    }
    let public_hit = recognize_selection(
        &screen(&["https://example.org/docs ", ""], &[], 40, (0, 5)),
        no_callbacks,
    )
    .unwrap();
    assert_eq!(public_hit.actions, [TextAction::CopyLink]);
}

#[test]
fn ambiguous_multi_query_or_bracket_plus_query_withholds_external_actions() {
    for line in [
        "https://a.test/r?a=1?x=2&url=https://b.test/b",
        "https://a.test/r(https://b.test/x)?url=https://c.test/c",
        "https://a.test/r(https://b.test/x?x=1&url=https://c.test/c)",
    ] {
        for width in [20usize, 24, 40, 70, 120] {
            let rows = chunks(line, width);
            let wraps: Vec<usize> = (0..rows.len() - 1).collect();
            let mut lines: Vec<&str> = rows.iter().map(String::as_str).collect();
            lines.push("$ ");
            let mut scr = Screen::new(&lines, &wraps, width as i32);
            for i in 0..line.len() {
                let touch = ((i / width) as i32, (i % width) as i32);
                let hit = recognize_selection(scr.at(touch), ALL).unwrap();
                assert!(
                    !direct(&hit),
                    "{line} width={width} touch={touch:?}: {hit:?}"
                );
                assert_eq!(hit.url.as_deref(), Some(line));
                assert_eq!(
                    hit.may_be_cut,
                    line.len().is_multiple_of(width),
                    "{line} width={width} touch={touch:?}"
                );
                assert!(
                    !has_external_action(&hit),
                    "{line} width={width} touch={touch:?}: {hit:?}"
                );
                assert_eq!(hit.actions, [TextAction::CopyLink]);
            }
        }
    }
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
                let mut scr = Screen::new(&lines, &wraps, width as i32);
                for i in offset..offset + url.len() {
                    let touch = ((i / width) as i32, (i % width) as i32);
                    let hit = recognize_selection(scr.at(touch), ALL).unwrap();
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

fn bracket_depth(text: &str) -> Option<usize> {
    let pairs = [
        ('(', ')'),
        ('[', ']'),
        ('{', '}'),
        ('<', '>'),
        ('\u{ff08}', '\u{ff09}'),
        ('\u{300c}', '\u{300d}'),
        ('\u{300a}', '\u{300b}'),
        ('\u{3010}', '\u{3011}'),
    ];
    let mut open = Vec::new();
    for c in text.chars() {
        if let Some((_, close)) = pairs.iter().find(|(o, _)| *o == c) {
            open.push(*close);
        } else if pairs.iter().any(|(_, close)| *close == c) && open.pop() != Some(c) {
            return None;
        }
    }
    Some(open.len())
}

fn balanced(text: &str) -> bool {
    bracket_depth(text) == Some(0)
}

fn all_scheme_offsets(text: &str) -> Vec<usize> {
    let lower = text.to_ascii_lowercase();
    let mut out = Vec::new();
    for pat in ["http://", "https://"] {
        let mut from = 0;
        while let Some(i) = lower[from..].find(pat) {
            out.push(from + i);
            from += i + pat.len();
        }
    }
    let mut from = 0;
    while let Some(i) = text[from..].find("://") {
        let colon = from + i;
        let run_start = text[..colon]
            .trim_end_matches(|c: char| c.is_ascii_alphanumeric() || matches!(c, '+' | '.' | '-'))
            .len();
        if let Some(rel) = text[run_start..colon].find(|c: char| c.is_ascii_alphabetic()) {
            out.push(run_start + rel);
        }
        from = colon + 3;
    }
    out.sort_unstable();
    out.dedup();
    out
}

/// Independent RFC-3986 component check for an unbracketed embedded URL prefix: the prefix must
/// contain only the outer URL's own `://`, have no `#` fragment at all, and have its query (from
/// the sole `?` before the embedded URL) end with `&name=` (or start with `name=`).
fn is_top_level_query_param_prefix(head: &str) -> bool {
    if head.matches("://").count() != 1 {
        return false;
    }
    // In RFC 3986, `#` starts the fragment regardless of whether `?` appeared earlier or appears later.
    if head.split_once('#').is_some() {
        return false;
    }
    let parts: Vec<&str> = head.split('?').collect();
    if parts.len() != 2 {
        return false;
    }
    let last_param = parts[1].split('&').next_back().unwrap_or("");
    match last_param.split_once('=') {
        Some((name, "")) => {
            !name.is_empty()
                && name
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
        }
        _ => false,
    }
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
        "https://a.test/r?x=1&url=https://b.test/b",
        "https://example.com",
        "https://docs.example\u{3002}org/x",
        "https://docs.example\u{3002}%6frg/x",
        "https://ex%61mple.com/x",
        "https://a.test/a|https://b.test/b",
        "https://a.test/r?next=(https://b.test/b)",
        "https://a.test/a.https://b.test/b",
        "https://a.test/a+https://b.test/b",
        "https://a.test/a-http://b.test/b",
        "https://a.test/a9HTTPS://b.test/b",
        "https://a.test/r?list=https://b.test/b+https://c.test/c",
        "https://a.test/#frag?url=https://b.test/b",
        "https://a.test/#frag?x=1&url=https://b.test/b",
        "https://a.test/r?a=1?url=https://b.test/b",
        "https://a.test/r?a=https://b.test/x?k=1&url=https://c.test/c",
        "https://a.test/a(https://b.test/b",
        "https://a.test/a(https://b.test/b]",
        "https://a.test/a?next=https://b.test/b(https://c.test/c)",
        "https://a.test/a,ftp://b.test/b",
        "https://a.test/a+SSH://b.test/b",
        "https://a.test/a((https://b.test/b))",
        "https://a.test/a([https://b.test/b])",
        "https://a.test/a?next=((https://b.test/b))",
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
        ":   \u{2502}",
        "...   \u{2502}",
        ".https://b.test/b",
        "+https://b.test/b",
        "-http://b.test/b",
        "xHTTPS://b.test/b",
        "#frag?url=https://b.test/b",
        "?a=1?url=https://b.test/b",
        ")[b](https://b.test/b)",
    ];
    let lead = ["", "see ", "  ", "\u{2502} ", "| "];
    let pad = ["", " ", "  ", "   "];
    let below = ["", "$ ", "x", "~", "https://other.test/"];
    let mut rng = Rng(0x9e37_79b9_7f4a_7c15);
    let cases: Vec<(String, &str, usize, i32)> = (0..3000)
        .map(|_| {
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
            let below_line = rng.pick(&below);
            (row, below_line, shown, width)
        })
        .collect();
    let directs = par_fold(
        &cases,
        || 0usize,
        |directs, (row, below_line, shown, width)| {
            let lines = [row.as_str(), *below_line, ""];
            let mut scr = Screen::new(&lines, &[], *width);
            for col in 0..*shown as i32 {
                let hit = recognize_selection(scr.at((0, col)), ALL).unwrap();
                // Every URL hit offering Open, ForwardOpen, or Share (even when needs_confirm,
                // may_be_cut, or inferred) must obey the multi-scheme and authority-cut rules.
                if hit.entity == TextEntity::Url && has_external_action(&hit) {
                    let url = hit.url.as_deref().unwrap();
                    if hit.may_be_cut {
                        assert!(
                            url.split_once("://").unwrap().1.contains(['/', '?', '#']),
                            "{row:?} at {col}: cut URL {url} must have terminated authority"
                        );
                    }
                    let schemes = all_scheme_offsets(url);
                    assert!(schemes.len() <= 2, "{row:?} at {col}: {url}");
                    if schemes.len() == 2 {
                        assert!(balanced(url), "{row:?} at {col}: {url}");
                        let head = &url[..schemes[1]];
                        let depth = bracket_depth(head);
                        assert!(
                            (depth == Some(0) && is_top_level_query_param_prefix(head))
                                || (depth == Some(1)
                                    && head.matches("://").count() == 1
                                    && head.ends_with([
                                        '(', '[', '{', '<', '\u{300c}', '\u{300a}', '\u{3010}',
                                        '\u{ff08}',
                                    ])),
                            "{row:?} at {col}: {url} (head={head:?}, depth={depth:?})"
                        );
                    }
                }
                if hit.entity == TextEntity::Url && has_external_action(&hit) && hit.spans.len() == 1
                {
                    let url = hit.url.as_deref().unwrap();
                    let start = offset_at(row, hit.spans[0].start_col);
                    let end = start + url.len();
                    assert_eq!(row.get(start..end), Some(url), "{row:?}");
                    let token_start = row[..start].rfind(' ').map_or(0, |i| i + 1);
                    let token_end = row[end..].find(' ').map_or(row.len(), |i| end + i);
                    let sub_start = row[token_start..start]
                        .rfind('|')
                        .map_or(token_start, |i| token_start + i + 1);
                    let sub_end = row[end..token_end].find('|').map_or(token_end, |i| end + i);
                    let subtoken = &row[sub_start..sub_end];
                    let what = format!("{row:?} at {col}: {url}");
                    if hit.may_be_cut {
                        assert!(
                            url.split_once("://").unwrap().1.contains(['/', '?', '#']),
                            "{what}: cut URL with external action must have terminated authority"
                        );
                    }
                    let before_sub = &row[sub_start..start];
                    let after_sub = &row[end..sub_end];
                    let wrapped_sub = [
                        ('(', ')'),
                        ('[', ']'),
                        ('{', '}'),
                        ('<', '>'),
                        ('\u{ff08}', '\u{ff09}'),
                        ('\u{300c}', '\u{300d}'),
                    ]
                    .iter()
                    .any(|(o, c)| {
                        before_sub.ends_with(*o) && after_sub.starts_with(*c) && balanced(subtoken)
                    }) || ["\"", "'", "`"].iter().any(|q| {
                        before_sub.ends_with(q)
                            && after_sub.starts_with(q)
                            && before_sub.matches(q).count() % 2 == 1
                            && after_sub.matches(q).count() % 2 == 1
                    });
                    let addr_rel = (start - sub_start)..(end - sub_start);
                    let mut embedded = 0usize;
                    for pos in all_scheme_offsets(subtoken) {
                        if pos == addr_rel.start {
                            continue;
                        }
                        if addr_rel.contains(&pos) {
                            embedded += 1;
                            assert_eq!(embedded, 1, "{what}: multiple embedded schemes");
                            assert!(balanced(url), "{what}: unbalanced url with embedded scheme");
                            let head = &url[..pos - addr_rel.start];
                            let depth = bracket_depth(head);
                            let top_query =
                                depth == Some(0) && is_top_level_query_param_prefix(head);
                            let in_brackets = depth == Some(1)
                                && balanced(subtoken)
                                && head.matches("://").count() == 1
                                && head.ends_with([
                                    '(', '[', '{', '<', '\u{300c}', '\u{300a}', '\u{3010}',
                                    '\u{ff08}',
                                ]);
                            assert!(
                                top_query || in_brackets,
                                "{what} embedded scheme at {pos} (head={head:?}, depth={depth:?})"
                            );
                        } else {
                            assert!(wrapped_sub, "{what} outside scheme at {pos}");
                        }
                    }
                }
                for cand in &hit.candidates {
                    let cand_ext = cand
                        .actions
                        .iter()
                        .any(|a| matches!(a, TextAction::Open | TextAction::ForwardOpen));
                    if cand_ext {
                        let schemes = all_scheme_offsets(&cand.url);
                        assert!(schemes.len() <= 2, "{row:?}: {cand:?}");
                        if schemes.len() == 2 {
                            assert!(balanced(&cand.url), "{row:?}: {cand:?}");
                            let head = &cand.url[..schemes[1]];
                            let depth = bracket_depth(head);
                            assert!(
                                (depth == Some(0) && is_top_level_query_param_prefix(head))
                                    || (depth == Some(1)
                                        && head.matches("://").count() == 1
                                        && head.ends_with(['(', '[', '{', '<'])),
                                "{row:?}: {cand:?}"
                            );
                        }
                    }
                }
                if !direct(&hit) {
                    continue;
                }
                *directs += 1;
                let url = hit.url.as_deref().unwrap();
                assert_eq!(hit.spans.len(), 1);
                let start = offset_at(row, hit.spans[0].start_col);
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
                    row[..token_end].chars().map(width_of).sum::<usize>() < *width as usize,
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
                    host.chars().all(|c| {
                        c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | ':' | '[' | ']')
                    }),
                    "{what}"
                );
                // A bare colon glued right after a host without port is never opened directly.
                let after_scheme = url.split_once("://").unwrap().1;
                if !after_scheme.contains(['/', '?', '#', ':']) {
                    assert!(!row[end..].starts_with(':'), "{what}");
                }
            }
        },
        |total, part| *total += part,
    );
    assert!(directs > 1000, "{directs}");
}

#[test]
fn visible_prose_assignments_brackets_and_pipes_keep_open_and_share_actions() {
    let open_actions = [TextAction::Open, TextAction::CopyLink];
    for (lines, cols, touch, expected_url, expected_cut) in [
        (
            vec!["a=b=https://docs.example.org   ", ""],
            45,
            (0, 12),
            "https://docs.example.org",
            false,
        ),
        (
            vec![
                "https://example.com/download/v1/abcdefgh",
                "<https://b.example/x>",
                "",
            ],
            40,
            (1, 5),
            "https://b.example/x",
            false,
        ),
        (
            vec!["https://a.test/a|https://b.test/b", ""],
            45,
            (0, 22),
            "https://b.test/b",
            false,
        ),
        (
            vec!["https://a.test/a|https://b.test/b", ""],
            45,
            (0, 5),
            "https://a.test/a",
            true,
        ),
        (
            vec!["[a](https://a.test/a)[b](https://b.test/b)", ""],
            50,
            (0, 8),
            "https://a.test/a",
            false,
        ),
        (
            vec!["[a](https://a.test/a)[b](https://b.test/b)", ""],
            50,
            (0, 30),
            "https://b.test/b",
            false,
        ),
        (
            vec!["(https://example.org/docs", ""],
            40,
            (0, 10),
            "https://example.org/docs",
            false,
        ),
        (
            vec!["[a](https://a.example)[b](https://b.example)", ""],
            80,
            (0, 10),
            "https://a.example",
            false,
        ),
        (
            vec!["[a](https://a.example)[b](https://b.example)", ""],
            80,
            (0, 34),
            "https://b.example",
            false,
        ),
        (
            vec!["https://a.test/login?redirect_uri=https://b.test/cb", ""],
            64,
            (0, 12),
            "https://a.test/login?redirect_uri=https://b.test/cb",
            false,
        ),
    ] {
        let hit = at(&lines, cols, touch);
        assert_eq!(
            hit.url.as_deref(),
            Some(expected_url),
            "{lines:?} {touch:?}"
        );
        assert_eq!(hit.may_be_cut, expected_cut, "{lines:?} {touch:?}: {hit:?}");
        assert_eq!(hit.actions, open_actions, "{lines:?} {touch:?}: {hit:?}");
    }
}

#[test]
fn unclosed_or_nested_bracket_schemes_and_non_web_schemes_withhold_external_actions() {
    for (token, cols) in [
        ("https://example.org/a(https://example.org/b", 60),
        ("https://example.org/a(https://example.org/b]", 60),
        ("(https://example.org/a(https://example.org/b)", 60),
        ("https://example.org/a?next=(https://example.org/b", 64),
        ("https://example.org/a((https://example.org/b))", 64),
        ("https://example.org/a([https://example.org/b])", 64),
        ("https://example.org/a?next=((https://example.org/b))", 68),
        ("https://example.org/a(foo?url=https://example.org/b)", 68),
        (
            "https://example.org/a?next=https://example.org/b(https://example.org/c)",
            84,
        ),
        (
            "https://example.org/a(https://example.org/b)(https://example.org/c)",
            84,
        ),
        ("https://example.org/a,ftp://example.org/b", 60),
        ("http://127.0.0.1:8080/a,ftp://example.org/b", 60),
        ("https://example.org/a,FTP://example.org/b", 60),
        ("https://example.org/a+ssh://example.org/b", 60),
        ("https://example.org/a.file://example.org/b", 60),
        ("https://example.org/a1custom+v1://example.org/b", 64),
        (
            "https://example.org/r?urls=https://b.example/b,ftp://c.example/c",
            80,
        ),
    ] {
        let line = format!("see {token} ok");
        for col in [6, 18, (4 + token.len() - 4) as i32] {
            let hit = at(&[&line, ""], cols, (0, col));
            assert!(!has_external_action(&hit), "{token} col={col}: {hit:?}");
            assert_eq!(hit.actions, [TextAction::CopyLink], "{token} col={col}");
            for cand in &hit.candidates {
                assert_eq!(cand.actions, [TextAction::CopyLink]);
            }
        }
    }

    // Bare-host adjacent wrapper guards: port colons, unpaired closers, and nearby borders still flag cut.
    for (bad, cols, touch) in [
        ("<https://a.example>:8080   ", 45, (0, 10)),
        ("https://a.example)[b](https://b.example)   ", 55, (0, 8)),
        (
            "[a](https://a.example)[b](https://b.example) \u{2502}",
            55,
            (0, 10),
        ),
    ] {
        let hit = at(&[bad, ""], cols, touch);
        assert!(hit.may_be_cut, "{bad}: {hit:?}");
        assert!(!has_external_action(&hit), "{bad}: {hit:?}");
        assert_eq!(hit.actions, [TextAction::CopyLink]);
    }

    // Single-level embedded bracket inside outer wrapper or after IPv6 authority remains openable.
    let outer_wrapped = at(
        &[
            "see (https://example.org/a?next=(https://example.org/b)) ok",
            "",
        ],
        80,
        (0, 12),
    );
    assert_eq!(
        outer_wrapped.url.as_deref(),
        Some("https://example.org/a?next=(https://example.org/b)")
    );
    assert_eq!(
        outer_wrapped.actions,
        [TextAction::Open, TextAction::CopyLink]
    );

    let ipv6_nested = at(
        &[
            "see http://[::1]:8080/a?next=(https://example.org/b) ok",
            "",
        ],
        80,
        (0, 12),
    );
    assert_eq!(
        ipv6_nested.url.as_deref(),
        Some("http://[::1]:8080/a?next=(https://example.org/b)")
    );
    assert_eq!(
        ipv6_nested.actions,
        [TextAction::ForwardOpen, TextAction::CopyLink]
    );
}
