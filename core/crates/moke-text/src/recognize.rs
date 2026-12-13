// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::grid::{Grid, Join};
use std::ops::Range;

pub(crate) struct Glyph {
    pub span: GridSpan,
    pub bytes: Range<usize>,
}

pub(crate) struct Line {
    text: String,
    cells: Vec<Glyph>,
    touch: usize,
}

/// An address around the touch.
struct Found<'a> {
    cells: Range<usize>,
    uri: &'a str,
    forward: Option<ForwardEndpoint>,
    /// The address, or the unbroken text it ends in, runs to the end of the text, so it may continue past
    /// the edge.
    reaches_edge: bool,
    /// The address ends at a vertical bar right before another address; the bar may be a pane border that
    /// cuts it.
    bar_cut: bool,
}

fn scheme_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '+' | '.' | '-')
}

impl Line {
    pub(crate) fn new(text: String, cells: Vec<Glyph>, touch: usize) -> Self {
        Self { text, cells, touch }
    }

    fn read(snapshot: &TextSnapshot) -> Option<Self> {
        if snapshot.rows.is_empty() || snapshot.rows.len() > 255 || snapshot.columns <= 0 {
            return None;
        }
        let mut text = String::new();
        let mut cells = Vec::new();
        let mut touch = None;
        let mut units = 0usize;
        for (i, row) in snapshot.rows.iter().enumerate() {
            let more = i + 1 < snapshot.rows.len();
            if row.layout.is_empty()
                || !row.layout.len().is_multiple_of(2)
                || row.start_col < 0
                || (more && !row.wraps_next)
                || cells.len() + row.layout.len() / 2 > 4098
                || text.len().checked_add(row.text.len())? > (4096 + 255) * 4
            {
                return None;
            }
            if i > 0 && (snapshot.rows[i - 1].row.checked_add(1)? != row.row || row.start_col != 0)
            {
                return None;
            }
            let base = text.len();
            text.push_str(&row.text);
            let mut chars = row.text.char_indices().peekable();
            let mut col = row.start_col;
            for pair in row.layout.as_chunks::<2>().0 {
                let start = chars.peek().map_or(row.text.len(), |(index, _)| *index);
                let width = i32::from(pair[0]);
                let end_col = col.checked_add(width)?;
                let length = usize::from(pair[1]);
                if !(1..=2).contains(&width)
                    || end_col > snapshot.columns
                    || (length == 0
                        && !(row.wraps_next && width == 1 && end_col == snapshot.columns))
                {
                    return None;
                }
                units += length;
                if units > 4096 + 255 {
                    return None;
                }
                let mut remaining = length;
                while remaining > 0 {
                    remaining = remaining.checked_sub(chars.next()?.1.len_utf16())?;
                }
                let end = chars.peek().map_or(row.text.len(), |(index, _)| *index);
                if row.row == snapshot.touch_row && (col..end_col).contains(&snapshot.touch_col) {
                    touch = Some(cells.len());
                }
                cells.push(Glyph {
                    span: GridSpan {
                        row: row.row,
                        start_col: col,
                        end_col,
                    },
                    bytes: base + start..base + end,
                });
                col = end_col;
            }
            if chars.next().is_some() || (more && col != snapshot.columns) {
                return None;
            }
        }
        Some(Self {
            text,
            cells,
            touch: touch?,
        })
    }

    fn word(&self) -> Range<usize> {
        let row = self.cells[self.touch].span.row;
        let word_cell = |i: usize| {
            let cell = &self.cells[i];
            cell.span.row == row
                && self.text[cell.bytes.clone()]
                    .chars()
                    .next()
                    .is_some_and(|c| !c.is_whitespace())
        };
        let mut start = self.touch;
        let mut end = start + 1;
        if word_cell(start) {
            while start > 0 && word_cell(start - 1) {
                start -= 1;
            }
            while end < self.cells.len() && word_cell(end) {
                end += 1;
            }
        }
        start..end
    }

    fn link(&self, left_edge: TextEdge, right_edge: TextEdge) -> Option<Found<'_>> {
        let tap = &self.cells[self.touch].bytes;
        if tap.is_empty() || self.text[tap.clone()].chars().any(url::delimiter) {
            return None;
        }
        let left = self.text[..tap.start]
            .rfind(url::delimiter)
            .map_or(0, |i| i + self.text[i..].chars().next().unwrap().len_utf8());
        let right = self.text[tap.end..]
            .find(url::delimiter)
            .map_or(self.text.len(), |i| tap.end + i);
        // The unbroken run of text around the address. Trimming punctuation or stopping at a truncation
        // marker such as `>` or `...` does not make an address that runs into the edge complete.
        let physical_end = self.text[tap.end..]
            .find(char::is_whitespace)
            .map_or(self.text.len(), |i| tap.end + i);
        // A URI owns its entire token, including addresses embedded in its path or query
        // (`?next=https://...`). A later scheme after anything else starts an address of its own.
        let mut starts = Vec::new();
        let mut from = left;
        while let Some(i) = self.text[from..right].find("://") {
            let colon = from + i;
            let head = &self.text[left..colon];
            let scheme = left + head.trim_end_matches(scheme_char).len();
            if starts.is_empty()
                || (url::web_scheme(&self.text[scheme..colon])
                    && !self.text[..scheme].ends_with(['=', '/', '?', '&', '#', ':']))
            {
                starts.push(scheme);
            }
            from = colon + 3;
        }
        let first = *starts.first()?;
        // A pane border touching the address can hide its left-hand context.
        if self.text[left..first].ends_with(|c| matches!(c, '\u{2500}'..='\u{257f}')) {
            return None;
        }
        let owner = starts.iter().rposition(|s| *s <= tap.start).unwrap_or(0);
        let start = starts[owner];
        if owner == 0 && left == 0 && !matches!(left_edge, TextEdge::Start | TextEdge::Separated) {
            return None;
        }
        let (end, bar_cut) = match starts.get(owner + 1) {
            // Another address follows directly: this one ends where its own syntax does, at a bracket
            // it did not open or at a vertical bar.
            Some(next) => {
                let mut depth = 0i32;
                let mut end = (*next, false);
                for (i, c) in self.text[start..*next].char_indices() {
                    match c {
                        '(' | '[' => depth += 1,
                        ')' | ']' if depth > 0 => depth -= 1,
                        ')' | ']' | '|' => {
                            end = (start + i, c == '|');
                            break;
                        }
                        _ => {}
                    }
                }
                end
            }
            None => (right, false),
        };
        let reaches_edge = end == right && physical_end == self.text.len();
        if reaches_edge && !matches!(right_edge, TextEdge::Separated) {
            return None;
        }
        let uri = url::trim_end(&self.text[start..end]);
        let uri_end = start + uri.len();
        if tap.start < start || tap.end > uri_end {
            return None;
        }
        let mut after = self.text[end..].chars();
        let next = after.next();
        // An apostrophe inside a word, or a full-width dot inside the host (which browsers read as a label
        // separator), leaves only part of the address before it.
        if end == right
            && ((next == Some('\'') && uri.ends_with(char::is_alphanumeric))
                || (next.is_some_and(url::host_dot) && !url::authority_ends(uri)))
            && after.next().is_some_and(char::is_alphanumeric)
        {
            return None;
        }
        let forward = url::parse(uri)?;
        Some(Found {
            cells: self.covering_cells(start..uri_end)?,
            uri,
            forward,
            reaches_edge,
            bar_cut,
        })
    }

    fn covering_cells(&self, bytes: Range<usize>) -> Option<Range<usize>> {
        let first = self
            .cells
            .iter()
            .position(|c| !c.bytes.is_empty() && c.bytes.start == bytes.start)?;
        let last = self
            .cells
            .iter()
            .rposition(|c| !c.bytes.is_empty() && c.bytes.end == bytes.end)?;
        Some(first..last + 1)
    }

    // Only a suffix inside a single engine glyph can be a combining mark.
    fn attached_mark(&self, offset: usize) -> bool {
        let index = self.cells.partition_point(|cell| cell.bytes.end <= offset);
        self.cells
            .get(index)
            .is_some_and(|cell| cell.bytes.start < offset)
    }

    fn spans(&self, range: Range<usize>, skip_pad: bool) -> Vec<GridSpan> {
        let mut spans: Vec<GridSpan> = Vec::new();
        for glyph in &self.cells[range] {
            if skip_pad && glyph.bytes.is_empty() {
                continue;
            }
            if let Some(last) = spans.last_mut()
                && last.row == glyph.span.row
                && last.end_col == glyph.span.start_col
            {
                last.end_col = glyph.span.end_col;
            } else {
                spans.push(glyph.span.clone());
            }
        }
        spans
    }
}

fn link_actions(forward: &Option<ForwardEndpoint>, caps: SelectionCaps) -> Vec<TextAction> {
    let mut actions = Vec::new();
    if caps.can_open {
        if forward.is_none() {
            actions.push(TextAction::Open);
        } else if caps.can_forward {
            actions.push(TextAction::ForwardOpen);
        }
    }
    actions.extend([TextAction::CopyLink, TextAction::Share, TextAction::Paste]);
    actions
}

fn url_hit(
    snapshot: &TextSnapshot,
    line: &Line,
    cells: Range<usize>,
    uri: &str,
    forward: Option<ForwardEndpoint>,
    caps: SelectionCaps,
) -> TextHit {
    TextHit {
        stamp: snapshot.stamp.clone(),
        spans: line.spans(cells, true),
        copy_text: uri.into(),
        entity: TextEntity::Url,
        path: None,
        url: Some(uri.into()),
        actions: link_actions(&forward, caps),
        forward,
        inferred: false,
        candidates: Vec::new(),
        joins: Vec::new(),
        may_be_cut: false,
    }
}

/// The address may continue past an edge. The user has to pick it explicitly, and when even its host or port
/// may be cut it can only be copied.
fn mark_cut(hit: &mut TextHit) {
    hit.may_be_cut = true;
    if hit.url.as_deref().is_some_and(|u| !url::authority_ends(u)) {
        hit.actions
            .retain(|a| !matches!(a, TextAction::Open | TextAction::ForwardOpen));
    }
}

/// The address up to an inferred row boundary, when that is valid itself.
fn prefix_at(
    line: &Line,
    cells: &Range<usize>,
    boundary: i32,
    caps: SelectionCaps,
) -> Option<LinkCandidate> {
    let last = cells
        .clone()
        .rfind(|i| line.cells[*i].span.row <= boundary)?;
    let start = line.cells[cells.start].bytes.start;
    let prefix = url::trim_end(&line.text[start..line.cells[last].bytes.end]);
    let forward = url::parse(prefix)?;
    let covered = line.covering_cells(start..start + prefix.len())?;
    Some(LinkCandidate {
        url: prefix.into(),
        spans: line.spans(covered, true),
        actions: link_actions(&forward, caps),
        forward,
    })
}

pub fn recognize_selection(snapshot: &TextSnapshot, caps: SelectionCaps) -> Option<TextHit> {
    let line = Line::read(snapshot)?;
    let grid = snapshot
        .grid
        .as_deref()
        .and_then(|rows| Grid::read(rows, snapshot.columns, snapshot.pane_lines.as_ref()));
    // A row split into panes mixes unrelated text; only the touched pane can hold the address.
    let split = grid.as_ref().is_some_and(|g| g.splits(snapshot.touch_row));
    if !split && let Some(found) = line.link(snapshot.left, snapshot.right) {
        let mut hit = url_hit(snapshot, &line, found.cells, found.uri, found.forward, caps);
        if found.bar_cut {
            mark_cut(&mut hit);
        }
        return Some(hit);
    }
    if let Some(chain) = grid
        .as_ref()
        .and_then(|g| g.chain(snapshot.touch_row, snapshot.touch_col))
        && let Some(found) = chain.line.link(chain.left, chain.right)
    {
        let (cells, uri, forward) = (found.cells, found.uri, found.forward);
        let first_row = chain.line.cells[cells.start].span.row;
        let last = &chain.line.cells[cells.end - 1];
        let inferred: Vec<i32> = chain
            .joins
            .iter()
            .filter(|(row, kind)| {
                *kind == Join::Inferred && (first_row..last.span.row).contains(row)
            })
            .map(|(row, _)| *row)
            .collect();
        // The short last row of an inferred join is claimed only when it reads as address syntax
        // or the row before it ends inside the address; a word, file name or path there is most
        // likely output of its own.
        let text_of = |row: i32| {
            cells
                .clone()
                .filter(|i| chain.line.cells[*i].span.row == row)
                .map(|i| &chain.line.text[chain.line.cells[i].bytes.clone()])
                .collect::<String>()
        };
        let foreign_tail = inferred.contains(&(last.span.row - 1))
            && snapshot.touch_row == last.span.row
            && last.span.end_col < chain.pane_end
            && !text_of(last.span.row).contains(['=', '&', '%', '?', '#'])
            && !text_of(last.span.row - 1).ends_with(['/', '?', '&', '=', '#']);
        if !foreign_tail {
            // Besides the whole address, at most two shorter ones: up to the last row filled to the
            // edge, and the first row alone. A boundary between two filled rows is the least likely end,
            // and a long list of near-identical prefixes is hard to tell apart on a phone.
            let mut candidates: Vec<LinkCandidate> = Vec::new();
            for row in [inferred.last(), inferred.first()].into_iter().flatten() {
                if let Some(c) = prefix_at(&chain.line, &cells, *row, caps)
                    && c.url != uri
                    && candidates.iter().all(|p| p.url != c.url)
                {
                    candidates.push(c);
                }
            }
            let start = chain.line.cells[cells.start].bytes.start;
            let joins = inferred
                .iter()
                .filter_map(|row| {
                    let end = cells
                        .clone()
                        .filter(|i| chain.line.cells[*i].span.row <= *row)
                        .map(|i| chain.line.cells[i].bytes.end)
                        .max()?;
                    u32::try_from(chain.line.text[start..end].encode_utf16().count()).ok()
                })
                .collect();
            let mut hit = url_hit(snapshot, &chain.line, cells, uri, forward, caps);
            hit.inferred = !inferred.is_empty();
            hit.candidates = candidates;
            hit.joins = joins;
            if (chain.maybe_cut && found.reaches_edge) || found.bar_cut {
                mark_cut(&mut hit);
            }
            return Some(hit);
        }
    }
    if let Some((bytes, entity, path)) = path::at(
        &line.text,
        &line.cells[line.touch].bytes,
        snapshot.left,
        snapshot.right,
        |i| line.attached_mark(i),
    ) && let Some(cells) = line.covering_cells(bytes.clone())
    {
        let mut path = path;
        if entity == TextEntity::RelativePath {
            // Only output written while the directory was in effect, on a screen showing the pane
            // the directory belongs to, is relative to it.
            let rows = line.cells[cells.start].span.row..=line.cells[cells.end - 1].span.row;
            path.resolved = snapshot
                .directories
                .iter()
                .find(|d| {
                    d.from_row <= *rows.start()
                        && *rows.end() < d.until_row
                        && (!d.single_pane || grid.as_ref().is_some_and(|g| !g.has_panes()))
                })
                .and_then(|d| resolve_relative(&d.path, &path.spelling));
        }
        let mut actions = Vec::new();
        if caps.can_sftp && path.resolved.is_some() {
            actions.push(TextAction::Preview);
        }
        actions.extend([TextAction::Copy, TextAction::Paste]);
        return Some(TextHit {
            stamp: snapshot.stamp.clone(),
            spans: line.spans(cells, true),
            copy_text: line.text[bytes].into(),
            entity,
            path: Some(path),
            url: None,
            forward: None,
            actions,
            inferred: false,
            candidates: Vec::new(),
            joins: Vec::new(),
            may_be_cut: false,
        });
    }
    let range = line.word();
    let span = line.spans(range.clone(), false);
    let text = &line.text[line.cells[range.start].bytes.start..line.cells[range.end - 1].bytes.end];
    let row = snapshot.rows.iter().find(|r| r.row == snapshot.touch_row)?;
    let copy_text = if row.wraps_next && span.last()?.end_col == snapshot.columns {
        if line.cells[range.end - 1].bytes.is_empty() {
            format!("{text} ")
        } else {
            text.into()
        }
    } else {
        text.trim_end_matches(' ').into()
    };
    Some(TextHit {
        stamp: snapshot.stamp.clone(),
        spans: span,
        copy_text,
        entity: TextEntity::Text,
        path: None,
        url: None,
        forward: None,
        actions: free_selection_actions(),
        inferred: false,
        candidates: Vec::new(),
        joins: Vec::new(),
        may_be_cut: false,
    })
}
