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

#[test]
fn every_touch_offers_only_its_annotated_address() {
    let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/hard-wrap");
    let (mut touches, mut opens, mut forwards, mut inferred, mut fixtures) = (0, 0, 0, 0, 0);
    for file in std::fs::read_dir(dir).unwrap() {
        let file = file.unwrap().path();
        let f: Value = serde_json::from_slice(&std::fs::read(&file).unwrap()).unwrap();
        fixtures += 1;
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
        let links = f["links"].as_array().unwrap();
        for row in 0..rows.len() as i32 {
            for col in 0..cols {
                let s = screen(&lines, &wraps, cols, (row, col));
                let hit = recognize_selection(&s, ALL).unwrap();
                touches += 1;
                // Touching these cells must offer the link; its spans are `cells`.
                let owner = links.iter().find(|l| {
                    let touch = if l["touch"].is_array() {
                        &l["touch"]
                    } else {
                        &l["cells"]
                    };
                    touch.as_array().unwrap().iter().any(|c| {
                        c[0].as_i64() == Some(row.into())
                            && (c[1].as_i64().unwrap()..c[2].as_i64().unwrap())
                                .contains(&col.into())
                    })
                });
                let Some(link) = owner else {
                    assert_eq!(hit.url, None, "{file:?} at {row},{col}");
                    assert!(hit.candidates.is_empty());
                    assert!(!hit.actions.contains(&TextAction::Open));
                    assert!(!hit.actions.contains(&TextAction::ForwardOpen));
                    continue;
                };
                let url = link["url"].as_str().unwrap();
                assert_eq!(hit.url.as_deref(), Some(url), "{file:?} at {row},{col}");
                assert_eq!(hit.copy_text, url);
                assert_eq!(hit.inferred, link["inferred"].as_bool().unwrap());
                let candidates: Vec<&str> = link["candidates"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|c| c.as_str().unwrap())
                    .collect();
                assert_eq!(
                    hit.candidates
                        .iter()
                        .map(|c| c.url.as_str())
                        .collect::<Vec<_>>(),
                    candidates,
                    "{file:?} at {row},{col}"
                );
                assert_eq!(
                    hit.may_be_cut,
                    link["may_be_cut"].as_bool().unwrap_or(false),
                    "{file:?} at {row},{col}"
                );
                assert_eq!(
                    hit.needs_confirm,
                    link["needs_confirm"].as_bool().unwrap_or(false),
                    "{file:?} at {row},{col}"
                );
                let spans: Vec<GridSpan> = link["cells"]
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|c| GridSpan {
                        row: c[0].as_i64().unwrap() as i32,
                        start_col: c[1].as_i64().unwrap() as i32,
                        end_col: c[2].as_i64().unwrap() as i32,
                    })
                    .collect();
                assert_eq!(hit.spans, spans);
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
                                    return Some(
                                        ch == '|' || ('\u{2500}'..='\u{257f}').contains(&ch),
                                    );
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
                            [TextAction::CopyLink, TextAction::Paste],
                            "{file:?} at {row},{col}: {cand:?}"
                        );
                    } else if cand.forward.is_some() {
                        assert_eq!(
                            cand.actions,
                            [
                                TextAction::ForwardOpen,
                                TextAction::CopyLink,
                                TextAction::Share,
                                TextAction::Paste,
                            ],
                            "{file:?} at {row},{col}: {cand:?}"
                        );
                    } else {
                        assert_eq!(
                            cand.actions,
                            [
                                TextAction::Open,
                                TextAction::CopyLink,
                                TextAction::Share,
                                TextAction::Paste,
                            ],
                            "{file:?} at {row},{col}: {cand:?}"
                        );
                    }
                }
                if link["action"] == "copy" {
                    // The host or port may be cut: it can be copied, never opened.
                    assert!(hit.may_be_cut);
                    assert!(!hit.actions.contains(&TextAction::Open));
                    assert!(!hit.actions.contains(&TextAction::ForwardOpen));
                    assert_eq!(hit.actions[0], TextAction::CopyLink);
                } else if link["action"] == "forward" {
                    forwards += 1;
                    assert_eq!(hit.actions[0], TextAction::ForwardOpen);
                } else {
                    opens += 1;
                    assert_eq!(hit.actions[0], TextAction::Open);
                }
                if hit.inferred {
                    inferred += 1;
                }
            }
        }
    }
    assert!(fixtures >= 50 && opens > 0 && inferred > 0);
    println!(
        "{fixtures} fixtures, {touches} touches, {opens} open, {forwards} forward, {inferred} inferred"
    );
}
