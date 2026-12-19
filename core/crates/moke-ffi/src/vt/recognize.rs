// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use moke_text::{SelectionStamp, TextAction, TextEdge, TextEntity, TextRow, TextSnapshot};
use moke_vt::{Cell, Point, Width, engine::RecognitionWindow};

fn columns(c: &Cell) -> i32 {
    if c.width == Width::Double { 2 } else { 1 }
}
fn glyph(c: &Cell) -> &str {
    match c.width {
        Width::Padding | Width::Tail => "",
        _ if c.text.is_empty() => " ",
        _ => &c.text,
    }
}
fn append(rows: &mut Vec<TextRow>, y: i32, c: &Cell, wrapped: bool) -> Result<(), VtError> {
    if rows.last().is_none_or(|r| r.row != y) {
        rows.push(TextRow {
            row: y,
            start_col: c.col.into(),
            wraps_next: wrapped,
            text: String::new(),
            layout: vec![],
        });
    }
    let row = rows.last_mut().ok_or(VtError::NativeFailure)?;
    let text = glyph(c);
    row.layout.extend([
        columns(c) as u8,
        text.encode_utf16()
            .count()
            .try_into()
            .map_err(|_| VtError::Limit)?,
    ]);
    row.text.push_str(text);
    Ok(())
}
fn evidence_bounds(e: &VtEvidence, columns: i32, rows: i32, history: i32) -> Result<(), VtError> {
    if e.directories.len() > 65536
        || e.directories.iter().map(|d| d.path.len()).sum::<usize>() > 1 << 20
    {
        return Err(VtError::Limit);
    }
    if e.directories.iter().any(|d| d.from_row >= d.until_row) {
        return Err(VtError::Bounds);
    }
    if let Some(p) = &e.pane_lines {
        if p.lines.len() > 255 || p.lines.iter().map(String::len).sum::<usize>() > 1 << 18 {
            return Err(VtError::Limit);
        }
        if !(-history..rows).contains(&p.top_row)
            || p.left_col < 0
            || p.right_col > columns
            || p.left_col >= p.right_col
        {
            return Err(VtError::Bounds);
        }
    }
    Ok(())
}

// A URI is an isolated token, independent of the label's pane and prose.
// Ask the existing classifier for actions only if it accepts the entire
// target verbatim. A shorter extracted URL must never authorize this link.
fn explicit_hit(
    stamp: SelectionStamp,
    spans: Vec<GridSpan>,
    label: String,
    target: Option<String>,
    caps: SelectionCaps,
) -> TextHit {
    if let Some(uri) = target.as_deref() {
        let layout: Vec<u8> = uri
            .chars()
            .flat_map(|ch| [1, ch.len_utf16() as u8])
            .collect();
        let snapshot = TextSnapshot {
            stamp: stamp.clone(),
            columns: (layout.len() / 2) as i32,
            touch_row: 0,
            touch_col: 0,
            left: TextEdge::Separated,
            right: TextEdge::Separated,
            rows: vec![TextRow {
                row: 0,
                start_col: 0,
                wraps_next: false,
                text: uri.into(),
                layout,
            }],
            grid: None,
            explicit_links: None,
            pane_lines: None,
            directories: vec![],
        };
        if let Some(mut hit) = moke_text::recognize_selection(&snapshot, caps)
            && hit.url.as_deref() == Some(uri)
        {
            hit.spans = spans;
            hit.copy_text = label;
            hit.actions.push(TextAction::Copy);
            return hit;
        }
    }
    let complete = target.is_some();
    TextHit {
        stamp,
        spans,
        copy_text: label,
        entity: if complete {
            TextEntity::Url
        } else {
            TextEntity::Text
        },
        path: None,
        url: target,
        forward: None,
        actions: if complete {
            vec![TextAction::CopyLink, TextAction::Copy]
        } else {
            vec![TextAction::Copy]
        },
        inferred: false,
        candidates: vec![],
        joins: vec![],
        may_be_cut: !complete,
        needs_confirm: false,
    }
}

/// What classification needs besides the window and the touch.
pub(super) struct Context {
    pub identity: SelectionStamp,
    pub columns: i32,
    pub terminal_rows: i32,
    /// Rows beyond either window edge were left out as unproven.
    pub cut_above: bool,
    pub cut_below: bool,
}

pub(super) fn hit(
    window: RecognitionWindow,
    stamp: VtFrameStamp,
    p: Point,
    caps: SelectionCaps,
    evidence: VtEvidence,
) -> Result<VtRecognition, VtError> {
    let context = Context {
        columns: stamp.columns,
        terminal_rows: stamp.terminal_rows,
        identity: SelectionStamp {
            session_id: stamp.session_id,
            binding: stamp.binding,
            alternate: stamp.alternate,
            screen_epoch: stamp.screen_epoch,
            generation: stamp.history_generation,
            shift: stamp.shift,
            version: stamp.text_version,
        },
        cut_above: false,
        cut_below: false,
    };
    classify(&window, context, p, caps, evidence)
}

/// A hit touching a row next to a cut edge may continue into rows that were
/// never shown, so it only offers copying.
pub(super) fn classify(
    window: &RecognitionWindow,
    context: Context,
    p: Point,
    caps: SelectionCaps,
    evidence: VtEvidence,
) -> Result<VtRecognition, VtError> {
    let last = window.first + window.rows.len() as i32 - 1;
    let (above, below) = (context.cut_above, context.cut_below);
    let edge = move |row: i32| (above && row == window.first) || (below && row == last);
    let mut evidence = evidence;
    if above || below {
        // Missing rows cannot show that no pane border is on screen.
        evidence.directories.retain(|d| !d.single_pane);
    }
    let mut result = recognize(window, context, p, caps, evidence)?;
    if let Some(hit) = &mut result.hit {
        let candidates = hit.candidates.iter().flat_map(|c| &c.spans);
        if hit.spans.iter().chain(candidates).any(|s| edge(s.row)) {
            let copy = |a: &TextAction| {
                !matches!(
                    a,
                    TextAction::Open | TextAction::ForwardOpen | TextAction::Preview
                )
            };
            hit.actions.retain(copy);
            for candidate in &mut hit.candidates {
                candidate.actions.retain(copy);
            }
        }
    }
    Ok(result)
}

fn recognize(
    window: &RecognitionWindow,
    context: Context,
    p: Point,
    caps: SelectionCaps,
    evidence: VtEvidence,
) -> Result<VtRecognition, VtError> {
    evidence_bounds(
        &evidence,
        context.columns,
        context.terminal_rows,
        window.history,
    )?;
    let identity = context.identity;
    let center = (p.row - window.first) as usize;
    let mut first = center;
    while first > 0 && window.rows[first - 1].wrapped {
        first -= 1
    }
    let mut last = center;
    while last + 1 < window.rows.len() && window.rows[last].wrapped {
        last += 1
    }

    // Work in native clusters, never re-compute widths from Unicode.
    let cells: Vec<_> = (first..=last)
        .flat_map(|i| {
            window.rows[i]
                .cells
                .iter()
                .filter(|c| c.width != Width::Tail)
                .map(move |c| (i, c))
        })
        .collect();
    let at = cells
        .iter()
        .position(|&(i, c)| {
            i == center
                && (i32::from(c.col)..i32::from(c.col) + columns(c)).contains(&i32::from(p.col))
        })
        .ok_or(VtError::NativeFailure)?;
    if let Some(index) = cells[at].1.link_index {
        let bytes = window.links.get(index).ok_or(VtError::NativeFailure)?;
        let target = std::str::from_utf8(bytes).ok().filter(|s| !s.is_empty());
        let linked = |c: &Cell| c.width == Width::Padding || c.link_index == Some(index);
        let (mut a, mut b) = (at, at + 1);
        while a > 0 && linked(cells[a - 1].1) {
            a -= 1
        }
        while b < cells.len() && linked(cells[b].1) {
            b += 1
        }
        let mut label = String::new();
        let mut spans: Vec<GridSpan> = vec![];
        for &(i, c) in &cells[a..b] {
            if c.width == Width::Padding {
                continue;
            }
            label.push_str(glyph(c));
            let row = window.first + i as i32;
            let start_col = i32::from(c.col);
            let end_col = start_col + columns(c);
            if let Some(span) = spans.last_mut()
                && span.row == row
                && span.end_col == start_col
            {
                span.end_col = end_col;
            } else {
                spans.push(GridSpan {
                    row,
                    start_col,
                    end_col,
                })
            }
        }
        let hit = explicit_hit(identity, spans, label, target.map(str::to_owned), caps);
        let link = match target {
            None => VtLink::Unavailable,
            Some(uri) => VtLink::Complete { target: uri.into() },
        };
        return Ok(VtRecognition {
            link,
            hit: Some(hit),
        });
    }

    // Bound each side independently in columns and UTF-16 units. A cut
    // cannot masquerade as the beginning or end of an address.
    let side = |c: &Cell| (columns(c) as usize, glyph(c).encode_utf16().count());
    let take = |iter: &mut dyn Iterator<Item = &(usize, &Cell)>| {
        let (mut cols, mut units) = (0, 0);
        iter.take_while(|(_, c)| {
            let (w, n) = side(c);
            cols += w;
            units += n;
            cols <= 2048 && units <= 2048
        })
        .count()
    };
    let a = at - take(&mut cells[..at].iter().rev());
    let b = at + 1 + take(&mut cells[at + 1..].iter());
    let mut rows = Vec::new();
    for &(i, c) in &cells[a..b] {
        append(
            &mut rows,
            window.first + i as i32,
            c,
            window.rows[i].wrapped,
        )?;
    }
    let left = if a > 0 {
        TextEdge::Cut
    } else if first > 0 {
        if window.rows[first - 1]
            .cells
            .last()
            .is_some_and(|c| glyph(c) == " ")
        {
            TextEdge::Separated
        } else {
            TextEdge::Margin
        }
    } else if window.first != -window.history {
        TextEdge::Cut
    } else if identity.shift == i64::from(window.history) {
        TextEdge::Start
    } else {
        TextEdge::Margin
    };
    let right = if b < cells.len() || window.rows[last].wrapped {
        TextEdge::Cut
    } else {
        TextEdge::Margin
    };
    let mut grid = Vec::new();
    let mut bytes = 0;
    for i in center.saturating_sub(80)..(center + 81).min(window.rows.len()) {
        let r = &window.rows[i];
        for c in r.cells.iter().filter(|c| c.width != Width::Tail) {
            bytes += glyph(c).len();
            if bytes > 1 << 18 {
                return Err(VtError::Limit);
            }
            append(&mut grid, window.first + i as i32, c, r.wrapped)?;
        }
    }
    let snapshot = TextSnapshot {
        stamp: identity,
        columns: context.columns,
        touch_row: p.row,
        touch_col: p.col.into(),
        left,
        right,
        rows,
        explicit_links: None,
        grid: Some(grid),
        pane_lines: evidence.pane_lines,
        directories: evidence.directories,
    };
    Ok(VtRecognition {
        link: VtLink::None,
        hit: moke_text::recognize_selection(&snapshot, caps),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use moke_text::TextAction;

    fn session(bytes: &[u8]) -> (std::sync::Arc<VtSession>, VtFrameStamp) {
        let session = VtSession::new(
            VtSize {
                columns: 32,
                rows: 4,
                width: 0,
                height: 0,
            },
            2000,
        )
        .unwrap();
        let s = session
            .apply_mutation(
                "demo".into(),
                VtMutation::Feed {
                    bytes: bytes.into(),
                    visible: true,
                    visibility_epoch: 1,
                },
            )
            .unwrap();
        let stamp = VtFrameStamp {
            session_id: s.session_id,
            binding: 1,
            frame_id: 1,
            alternate: s.alternate,
            screen_epoch: s.screen_epoch,
            layout_epoch: s.layout_epoch,
            history_generation: s.history_generation,
            shift: s.shift,
            text_version: s.text_version,
            view_revision: s.view_revision + 1,
            window_id: 1,
            first_row: 0,
            row_count: 4,
            columns: 32,
            terminal_rows: 4,
            fraction_q16: 0,
        };
        session
            .frame_part(VtFrameRequest {
                session_id: "demo".into(),
                binding: 1,
                window_id: 1,
                first_row: 0,
                fraction_q16: 0,
                base_id: 0,
                pending_id: 0,
                part: 0,
            })
            .unwrap();
        session.publish_frame(stamp.clone()).unwrap();
        (session, stamp)
    }
    fn recognize(
        session: &VtSession,
        stamp: &VtFrameStamp,
        forward: bool,
    ) -> Result<VtRecognition, VtError> {
        session.recognize_at(
            stamp.clone(),
            VtPoint { row: 0, col: 1 },
            SelectionCaps {
                can_open: true,
                can_forward: forward,
                can_sftp: true,
            },
            VtEvidence {
                directories: vec![],
                pane_lines: None,
                basis: None,
            },
        )
    }

    #[test]
    fn link_and_label_actions() {
        use TextAction::*;
        for (target, forward, want) in [
            ("https://example.org", true, vec![Open, CopyLink, Copy]),
            ("file:///tmp/a", true, vec![CopyLink, Copy]),
            (
                "http://127.0.0.1:8888",
                true,
                vec![ForwardOpen, CopyLink, Copy],
            ),
            ("http://127.0.0.1:8888", false, vec![CopyLink, Copy]),
            ("http://0x7f000001", true, vec![CopyLink, Copy]),
        ] {
            let (vt, stamp) = session(format!("\x1b]8;;{target}\x07文档\x1b]8;;\x07").as_bytes());
            let result = recognize(&vt, &stamp, forward).unwrap();
            assert!(matches!(result.link,VtLink::Complete{target:uri} if uri==target));
            let hit = result.hit.unwrap();
            assert_eq!(hit.copy_text, "文档");
            assert_eq!(hit.url.as_deref(), Some(target));
            assert_eq!(hit.actions, want);
            assert_eq!(
                hit.spans,
                [GridSpan {
                    row: 0,
                    start_col: 0,
                    end_col: 4
                }]
            );
            vt.detach_view(1).unwrap();
            assert!(matches!(recognize(&vt, &stamp, true), Err(VtError::Stale)));
            vt.shutdown().unwrap();
            vt.shutdown().unwrap();
            assert!(matches!(recognize(&vt, &stamp, true), Err(VtError::Closed)));
        }
        let (vt, stamp) =
            session(b"\x1b]8;;https://old.org\x07\x1b]8;;bad\x01uri\x07https://example.org");
        let r = recognize(&vt, &stamp, true).unwrap();
        assert!(matches!(r.link, VtLink::Unavailable));
        let hit = r.hit.unwrap();
        assert_eq!(hit.url, None);
        assert_eq!(hit.actions, [Copy]);
        let (vt, stamp) = session(b"https://example.org");
        let r = recognize(&vt, &stamp, true).unwrap();
        assert!(matches!(r.link, VtLink::None));
        assert!(r.hit.unwrap().actions.contains(&Open));
        vt.apply_mutation(
            "demo".into(),
            VtMutation::Feed {
                bytes: b"x".to_vec(),
                visible: true,
                visibility_epoch: 1,
            },
        )
        .unwrap();
        assert!(matches!(recognize(&vt, &stamp, true), Err(VtError::Stale)));
    }
}
