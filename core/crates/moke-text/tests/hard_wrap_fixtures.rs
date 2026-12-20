// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Real captures of long addresses in a shell, tmux (full width and split panes) and mosh.
//! Every cell is touched; only annotated cells may offer their exact address. A link that may be cut
//! (`may_be_cut`) has to be picked before any action, and `"action": "copy"` marks one that can only be
//! copied.

mod common;

use common::*;
use moke_text::*;
use serde_json::Value;

#[derive(Default)]
struct Counts {
    touches: usize,
    opens: usize,
    forwards: usize,
    inferred: usize,
    fixtures: usize,
}

struct ExpectedLink<'a> {
    url: &'a str,
    inferred: bool,
    candidates: Vec<&'a str>,
    may_be_cut: bool,
    needs_confirm: bool,
    spans: Vec<GridSpan>,
    touch: Vec<(i32, i32, i32)>,
    action: Option<&'a str>,
}

fn check_fixture(counts: &mut Counts, file: &std::path::Path) {
    let f: Value = serde_json::from_slice(&std::fs::read(file).unwrap()).unwrap();
    counts.fixtures += 1;
    let cols = f["columns"].as_i64().unwrap() as i32;
    let rows: Vec<&str> = f["rows"]
        .as_array()
        .unwrap()
        .iter()
        .map(|r| r.as_str().unwrap())
        .collect();
    let wraps: Vec<usize> = (0..rows.len())
        .filter(|i| rows[*i].starts_with('W'))
        .collect();
    let lines: Vec<&str> = rows.iter().map(|r| &r[2..]).collect();
    let links: Vec<ExpectedLink<'_>> = f["links"]
        .as_array()
        .unwrap()
        .iter()
        .map(|l| {
            let touch_arr = if l["touch"].is_array() {
                &l["touch"]
            } else {
                &l["cells"]
            };
            let touch = touch_arr
                .as_array()
                .unwrap()
                .iter()
                .map(|c| {
                    (
                        c[0].as_i64().unwrap() as i32,
                        c[1].as_i64().unwrap() as i32,
                        c[2].as_i64().unwrap() as i32,
                    )
                })
                .collect();
            let spans = l["cells"]
                .as_array()
                .unwrap()
                .iter()
                .map(|c| GridSpan {
                    row: c[0].as_i64().unwrap() as i32,
                    start_col: c[1].as_i64().unwrap() as i32,
                    end_col: c[2].as_i64().unwrap() as i32,
                })
                .collect();
            let candidates = l["candidates"]
                .as_array()
                .unwrap()
                .iter()
                .map(|c| c.as_str().unwrap())
                .collect();
            ExpectedLink {
                url: l["url"].as_str().unwrap(),
                inferred: l["inferred"].as_bool().unwrap(),
                candidates,
                may_be_cut: l["may_be_cut"].as_bool().unwrap_or(false),
                needs_confirm: l["needs_confirm"].as_bool().unwrap_or(false),
                spans,
                touch,
                action: l["action"].as_str(),
            }
        })
        .collect();
    let mut scr = Screen::new(&lines, &wraps, cols);
    for row in 0..rows.len() as i32 {
        for col in 0..cols {
            let hit = recognize_selection(scr.at((row, col)), ALL).unwrap();
            counts.touches += 1;
            // Touching these cells must offer the link; its spans are `cells`.
            let owner = links.iter().find(|l| {
                l.touch
                    .iter()
                    .any(|&(r, start, end)| r == row && (start..end).contains(&col))
            });
            let Some(link) = owner else {
                assert_eq!(hit.url, None, "{file:?} at {row},{col}");
                assert!(hit.candidates.is_empty());
                assert!(!hit.actions.contains(&TextAction::Open));
                assert!(!hit.actions.contains(&TextAction::ForwardOpen));
                continue;
            };
            let url = link.url;
            assert_eq!(hit.url.as_deref(), Some(url), "{file:?} at {row},{col}");
            assert_eq!(hit.copy_text, url);
            assert_eq!(hit.inferred, link.inferred);
            assert_eq!(
                hit.candidates
                    .iter()
                    .map(|c| c.url.as_str())
                    .collect::<Vec<_>>(),
                link.candidates,
                "{file:?} at {row},{col}"
            );
            assert_eq!(hit.may_be_cut, link.may_be_cut, "{file:?} at {row},{col}");
            assert_eq!(
                hit.needs_confirm, link.needs_confirm,
                "{file:?} at {row},{col}"
            );
            assert_eq!(hit.spans, link.spans);
            for cand in &hit.candidates {
                assert!(
                    !cand.spans.is_empty() && cand.spans.len() < hit.spans.len(),
                    "{file:?} at {row},{col}: {cand:?}"
                );
                for (idx, span) in cand.spans.iter().enumerate() {
                    let full = &hit.spans[idx];
                    assert_eq!(span.row, full.row, "{file:?} at {row},{col}");
                    assert_eq!(span.start_col, full.start_col, "{file:?} at {row},{col}");
                    if idx + 1 < cand.spans.len() {
                        assert_eq!(span.end_col, full.end_col, "{file:?} at {row},{col}");
                    } else {
                        assert!(
                            span.start_col < span.end_col && span.end_col <= full.end_col,
                            "{file:?} at {row},{col}: {cand:?}"
                        );
                    }
                }
                let bare_authority = cand
                    .url
                    .split_once("://")
                    .is_some_and(|(_, rest)| !rest.contains(['/', '?', '#']));
                let last_span = cand.spans.last().unwrap();
                let next_cell_is_border = lines
                    .get(last_span.row as usize)
                    .and_then(|r| {
                        let mut c_col = 0i32;
                        for ch in r.chars() {
                            let w = if ch.is_ascii()
                                || ('\u{2500}'..='\u{257f}').contains(&ch)
                                || matches!(ch, '…' | '•' | '·' | '◦' | '▪' | '▸')
                            {
                                1
                            } else {
                                2
                            };
                            if c_col == last_span.end_col {
                                return Some(ch == '|' || ('\u{2500}'..='\u{257f}').contains(&ch));
                            }
                            c_col += w;
                        }
                        None
                    })
                    .unwrap_or(false);
                let touches_pane_edge = last_span.end_col == cols || next_cell_is_border;
                if bare_authority && touches_pane_edge {
                    assert_eq!(
                        cand.actions,
                        [TextAction::CopyLink],
                        "{file:?} at {row},{col}: {cand:?}"
                    );
                } else if cand.forward.is_some() {
                    assert_eq!(
                        cand.actions,
                        [TextAction::ForwardOpen, TextAction::CopyLink],
                        "{file:?} at {row},{col}: {cand:?}"
                    );
                } else {
                    assert_eq!(
                        cand.actions,
                        [TextAction::Open, TextAction::CopyLink],
                        "{file:?} at {row},{col}: {cand:?}"
                    );
                }
            }
            if link.action == Some("copy") {
                // The host or port may be cut: it can be copied, never opened.
                assert!(hit.may_be_cut);
                assert!(!hit.actions.contains(&TextAction::Open));
                assert!(!hit.actions.contains(&TextAction::ForwardOpen));
                assert_eq!(hit.actions[0], TextAction::CopyLink);
            } else if link.action == Some("forward") {
                counts.forwards += 1;
                assert_eq!(hit.actions[0], TextAction::ForwardOpen);
            } else {
                counts.opens += 1;
                assert_eq!(hit.actions[0], TextAction::Open);
            }
            if hit.inferred {
                counts.inferred += 1;
            }
        }
    }
}

#[test]
fn every_touch_offers_only_its_annotated_address() {
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/hard-wrap");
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
    let Counts {
        touches,
        opens,
        forwards,
        inferred,
        fixtures,
    } = par_fold(
        &files,
        Counts::default,
        |counts, file| check_fixture(counts, file),
        |total, part| {
            total.touches += part.touches;
            total.opens += part.opens;
            total.forwards += part.forwards;
            total.inferred += part.inferred;
            total.fixtures += part.fixtures;
        },
    );
    assert!(fixtures >= 50 && opens > 0 && inferred > 0);
    println!(
        "{fixtures} fixtures, {touches} touches, {opens} open, {forwards} forward, {inferred} inferred"
    );
}
