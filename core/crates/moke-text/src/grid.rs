// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Continues a touched address over complete physical rows that carry no wrap marker.
//!
//! A row boundary is crossed in three ways, strongest first: pane lines reported by the
//! program that drew the pane, a wrap marker on a full-width row, or inference. Inference
//! requires the upper row to be filled to the pane edge with an address character and the
//! lower row to continue the address from the pane edge with nothing else on it, and it never
//! swallows a row that starts a new address.

use crate::recognize::{Glyph, Line};
use crate::{GridSpan, PaneLines, TextEdge, TextRow};
use std::ops::Range;

const MAX_ROWS: usize = 255;
const MAX_TEXT: usize = 1 << 18;
/// Rows a single address may cover, above and below the touch together.
const MAX_CHAIN: usize = 160;

fn vertical(c: char) -> bool {
    "│┃║├┤┼┠┨╂╟╢╫┝┥┿".contains(c)
}

fn horizontal(c: char) -> bool {
    matches!(c, '-' | '=' | '─' | '━' | '═')
}

pub(crate) fn url_char(c: char) -> bool {
    c.is_alphanumeric() || "/:@!$&'()*+,;=-._~%?#[]".contains(c)
}

fn starts_web_address(run: &str) -> bool {
    ["http://", "https://"].iter().any(|scheme| {
        run.get(..scheme.len())
            .is_some_and(|s| s.eq_ignore_ascii_case(scheme))
    })
}

/// The upper row ends inside a query value whose content starts on the next row.
fn opens_query_value(tail: &str) -> bool {
    let Some(body) = tail.strip_suffix('=') else {
        return false;
    };
    let name_start = body.rfind(['?', '&']).map(|i| i + 1);
    name_start.is_some_and(|i| i < body.len() && !body[i..].contains(['?', '&', '#', '=']))
}

/// A shell prompt at the pane edge: up to three prompt characters, or a `user@host` prompt such
/// as `user@host:~/src$` or `[user@host src]#`, followed by nothing or a command after a blank.
fn is_prompt(segment: &str) -> bool {
    let ends_prompt = |s: &str| s.chars().next().is_none_or(char::is_whitespace);
    let sigils: String = segment
        .chars()
        .take_while(|c| "$#%>❯›»λ".contains(*c))
        .collect();
    let count = sigils.chars().count();
    if (1..=3).contains(&count) && ends_prompt(&segment[sigils.len()..]) {
        return true;
    }
    // `user@host` prompts: the sigil ends the first or second word and an `@` comes before it.
    let mut seen = 0;
    for (i, c) in segment.char_indices() {
        if c.is_whitespace() {
            seen += 1;
            if seen > 2 || segment[..i].trim().is_empty() {
                return false;
            }
            continue;
        }
        if "$#%".contains(c) && ends_prompt(&segment[i + 1..]) {
            let head = &segment[..i];
            return head.contains('@')
                && !head.contains("://")
                && !head.starts_with(char::is_whitespace);
        }
    }
    false
}

fn horizontal_rule(segment: &str) -> bool {
    let line = segment.trim();
    line.chars().count() >= 2 && line.chars().all(horizontal)
}

/// The address characters that end the upper row at the pane edge.
fn upper_tail(row: &Row, pane: &Range<i32>) -> String {
    let mut chars = Vec::new();
    let mut col = pane.end - 1;
    while col >= pane.start {
        let Some(cell) = row.cell(col) else { break };
        match row.text[cell.bytes.clone()].chars().next() {
            Some(c) if c.is_ascii() && url_char(c) => chars.push(c),
            _ => break,
        }
        col = cell.start - 1;
    }
    chars.iter().rev().collect()
}

/// `http` / `https` split by the row boundary: the upper row ends with the start of the scheme and
/// the next row starts with its rest.
fn splits_scheme(tail: &str, rest: &str) -> bool {
    let letters = tail.len()
        - tail
            .trim_end_matches(|c: char| c.is_ascii_alphabetic())
            .len();
    let scheme = format!("{}{rest}", &tail[tail.len() - letters..]);
    ["http", "https"].iter().any(|s| {
        scheme.len() >= s.len()
            && scheme[scheme.len() - s.len()..].eq_ignore_ascii_case(s)
            && (scheme.len() == s.len()
                || !scheme[..scheme.len() - s.len()]
                    .ends_with(|c: char| c.is_ascii_alphanumeric() || "+-.".contains(c)))
    }) && rest.chars().all(|c| c.is_ascii_alphabetic())
}

struct Cell {
    start: i32,
    end: i32,
    bytes: Range<usize>,
}

struct Row<'a> {
    row: i32,
    wraps: bool,
    text: &'a str,
    cells: Vec<Cell>,
    /// Cell index covering each column.
    at: Vec<usize>,
}

impl Row<'_> {
    fn cell(&self, col: i32) -> Option<&Cell> {
        self.at
            .get(usize::try_from(col).ok()?)
            .map(|i| &self.cells[*i])
    }

    fn char_at(&self, col: i32) -> Option<char> {
        let cell = self.cell(col)?;
        self.text[cell.bytes.clone()].chars().next()
    }

    fn blank(&self, col: i32) -> bool {
        self.char_at(col).is_none_or(char::is_whitespace)
    }

    /// Text of the pane columns; None when a glyph straddles the pane edge.
    fn segment(&self, pane: &Range<i32>) -> Option<String> {
        let first = self.cell(pane.start)?;
        let last = self.cell(pane.end - 1)?;
        if first.start != pane.start || last.end != pane.end {
            return None;
        }
        let mut text = String::new();
        let mut col = pane.start;
        while col < pane.end {
            let cell = self.cell(col)?;
            text.push_str(&self.text[cell.bytes.clone()]);
            col = cell.end;
        }
        Some(text)
    }

    /// The run of address characters from the pane's left edge, and whether it fills the pane.
    fn leading_run(&self, pane: &Range<i32>) -> (String, i32) {
        let mut run = String::new();
        let mut col = pane.start;
        while col < pane.end {
            let Some(cell) = self.cell(col) else { break };
            let text = &self.text[cell.bytes.clone()];
            if text.is_empty() || !text.chars().next().is_some_and(url_char) {
                break;
            }
            run.push_str(text);
            col = cell.end;
        }
        (run, col)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Join {
    Wrap,
    Pane,
    Inferred,
}

struct Hint {
    pane: Range<i32>,
    first: usize,
    joins: Vec<bool>,
}

pub(crate) struct Grid<'a> {
    columns: i32,
    rows: Vec<Row<'a>>,
    dividers: Vec<Vec<i32>>,
    hint: Option<Hint>,
}

/// A logical line assembled from one pane of consecutive rows.
pub(crate) struct Chain {
    pub line: Line,
    pub left: TextEdge,
    pub right: TextEdge,
    /// Kind of each crossed boundary, keyed by the upper row.
    pub joins: Vec<(i32, Join)>,
    pub pane_end: i32,
    /// The right edge is a full row followed by an empty one: the address may be cut there.
    pub maybe_cut: bool,
}

/// Why a row boundary is not crossed: edge evidence for an address ending on the upper row and
/// for one starting on the lower row.
struct Stop {
    upper: TextEdge,
    lower: TextEdge,
    maybe_cut: bool,
}

impl Stop {
    fn new(upper: TextEdge, lower: TextEdge) -> Self {
        Self {
            upper,
            lower,
            maybe_cut: false,
        }
    }
}

impl<'a> Grid<'a> {
    pub fn read(rows: &'a [TextRow], columns: i32, hint: Option<&PaneLines>) -> Option<Self> {
        if rows.is_empty() || rows.len() > MAX_ROWS || columns <= 0 {
            return None;
        }
        let mut parsed = Vec::with_capacity(rows.len());
        let mut total = 0usize;
        for (i, source) in rows.iter().enumerate() {
            total = total.checked_add(source.text.len())?;
            if total > MAX_TEXT
                || source.start_col != 0
                || source.layout.is_empty()
                || !source.layout.len().is_multiple_of(2)
                || (i > 0 && rows[i - 1].row.checked_add(1)? != source.row)
            {
                return None;
            }
            let mut chars = source.text.char_indices().peekable();
            let mut cells = Vec::with_capacity(source.layout.len() / 2);
            let mut at = Vec::with_capacity(usize::try_from(columns).ok()?);
            let mut col = 0i32;
            for pair in source.layout.as_chunks::<2>().0 {
                let width = i32::from(pair[0]);
                let end = col.checked_add(width)?;
                let length = usize::from(pair[1]);
                if !(1..=2).contains(&width)
                    || end > columns
                    || (length == 0 && !(source.wraps_next && width == 1 && end == columns))
                {
                    return None;
                }
                let start_byte = chars.peek().map_or(source.text.len(), |(i, _)| *i);
                let mut remaining = length;
                while remaining > 0 {
                    remaining = remaining.checked_sub(chars.next()?.1.len_utf16())?;
                }
                let end_byte = chars.peek().map_or(source.text.len(), |(i, _)| *i);
                for _ in col..end {
                    at.push(cells.len());
                }
                cells.push(Cell {
                    start: col,
                    end,
                    bytes: start_byte..end_byte,
                });
                col = end;
            }
            if chars.next().is_some() || col != columns {
                return None;
            }
            parsed.push(Row {
                row: source.row,
                wraps: source.wraps_next,
                text: &source.text,
                cells,
                at,
            });
        }
        let dividers = (0..parsed.len())
            .map(|i| dividers(&parsed, i, columns))
            .collect();
        let mut grid = Self {
            columns,
            rows: parsed,
            dividers,
            hint: None,
        };
        grid.hint = hint.and_then(|h| grid.verify(h));
        Some(grid)
    }

    fn index(&self, row: i32) -> Option<usize> {
        let offset = row.checked_sub(self.rows.first()?.row)?;
        usize::try_from(offset)
            .ok()
            .filter(|i| *i < self.rows.len())
    }

    /// Whether any row shows a vertical pane border or a horizontal rule that may be one.
    pub fn has_panes(&self) -> bool {
        !self.dividers.iter().all(Vec::is_empty)
            || self.rows.iter().any(|row| {
                let mut run = 0;
                row.cells.iter().any(|cell| {
                    let c = row.text[cell.bytes.clone()].chars().next();
                    run = if c.is_some_and(|c| matches!(c, '─' | '━' | '═')) {
                        run + 1
                    } else {
                        0
                    };
                    run >= 4
                })
            })
    }

    pub fn splits(&self, row: i32) -> bool {
        self.index(row)
            .is_some_and(|i| !self.dividers[i].is_empty())
    }

    fn pane(&self, i: usize, col: i32) -> Option<Range<i32>> {
        let dividers = &self.dividers[i];
        if dividers.contains(&col) {
            return None;
        }
        let left = dividers
            .iter()
            .rev()
            .find(|d| **d < col)
            .map_or(0, |d| d + 1);
        let right = dividers
            .iter()
            .find(|d| **d > col)
            .copied()
            .unwrap_or(self.columns);
        Some(left..right)
    }

    /// Lays the reported lines over the grid; any mismatch discards the whole hint.
    fn verify(&self, hint: &PaneLines) -> Option<Hint> {
        let pane = hint.left_col..hint.right_col;
        if pane.start < 0 || pane.end > self.columns || pane.is_empty() {
            return None;
        }
        let first = self.index(hint.top_row)?;
        let mut joins = Vec::new();
        let mut i = first;
        'lines: for line in &hint.lines {
            let mut rest = line.as_str();
            loop {
                let Some(row) = self.rows.get(i) else {
                    break 'lines;
                };
                let segment = row.segment(&pane)?;
                let continues = rest.len() > segment.len()
                    && rest.starts_with(segment.as_str())
                    && !rest[segment.len()..].trim_end().is_empty();
                i += 1;
                if continues {
                    joins.push(true);
                    rest = &rest[segment.len()..];
                } else {
                    if segment.trim_end() != rest.trim_end() {
                        return None;
                    }
                    joins.push(false);
                    break;
                }
            }
        }
        Some(Hint { pane, first, joins })
    }

    /// The address text that ends at the upper row's pane edge, followed up through earlier rows
    /// filled with address characters.
    fn address_before(&self, a: usize, pane: &Range<i32>) -> String {
        let width = usize::try_from(pane.end - pane.start).unwrap_or(0);
        let mut parts = vec![upper_tail(&self.rows[a], pane)];
        let mut i = a;
        while i > 0 && parts.len() < MAX_CHAIN && parts.last().is_some_and(|t| t.len() == width) {
            i -= 1;
            let tail = upper_tail(&self.rows[i], pane);
            if tail.is_empty() {
                break;
            }
            parts.push(tail);
        }
        parts.reverse();
        parts.concat()
    }

    /// Whether the row boundary after row `a` falls inside an address's host or port.
    fn inside_authority(&self, a: usize, pane: &Range<i32>) -> bool {
        let text = self.address_before(a, pane);
        text.rfind("://")
            .is_some_and(|i| !text[i + 3..].contains(['/', '?', '#']))
    }

    /// Whether the upper row `a` continues on the next row within `pane`. Otherwise the evidence
    /// for the edge of an address that ends at the upper row's pane edge, and for one that starts
    /// at the lower row's pane edge.
    fn join(&self, a: usize, pane: &Range<i32>) -> Result<Join, Stop> {
        use TextEdge::{Cut, Margin, Separated};
        let b = a + 1;
        if b >= self.rows.len() {
            return Err(Stop::new(Cut, Cut));
        }
        if let Some(hint) = &self.hint
            && hint.pane == *pane
            && a >= hint.first
            && b - hint.first < hint.joins.len()
        {
            if hint.joins[a - hint.first] {
                return Ok(Join::Pane);
            }
            // Its own line, though the program may still have cut it at the edge.
            let at_edge = self.rows[a]
                .char_at(pane.end - 1)
                .is_some_and(|c| c.is_ascii() && url_char(c));
            let blank_below = self.rows[b]
                .segment(pane)
                .unwrap_or_default()
                .trim()
                .is_empty();
            return Err(Stop {
                maybe_cut: at_edge && blank_below,
                ..Stop::new(Separated, Separated)
            });
        }
        let (upper, lower) = (&self.rows[a], &self.rows[b]);
        if *pane == (0..self.columns) && upper.wraps {
            return Ok(Join::Wrap);
        }
        if self.pane(b, pane.start).as_ref() != Some(pane) {
            return Err(Stop::new(Margin, Margin));
        }
        match upper.char_at(pane.end - 1) {
            Some(c) if c.is_ascii() && url_char(c) => {}
            // A letter outside ASCII may still be part of an address cut by the edge, but such
            // rows are never joined by inference.
            Some(c) if url_char(c) => return Err(Stop::new(Margin, Separated)),
            // Nothing that could be a cut address touches the edge.
            _ => return Err(Stop::new(Separated, Separated)),
        }
        let segment = lower.segment(pane).unwrap_or_default();
        let content = segment.trim_start_matches(char::is_whitespace);
        if segment.trim().is_empty() {
            // The row below is empty: the address may have ended, or been cut by the edge.
            return Err(Stop {
                maybe_cut: true,
                ..Stop::new(Separated, Separated)
            });
        }
        if is_prompt(&segment) || horizontal_rule(&segment) {
            return Err(Stop::new(Separated, Separated));
        }
        let (run, end) = lower.leading_run(pane);
        let tail = upper_tail(upper, pane);
        let opener = content.trim_start_matches(['(', '[', '<', '{', '"', '\'', '`']);
        if starts_web_address(opener) && !(starts_web_address(&segment) && opens_query_value(&tail))
        {
            // The next row starts a new address.
            return Err(Stop::new(Separated, Separated));
        }
        if run.is_empty() || !run.is_ascii() || content.len() != segment.len() {
            // Not an address continuation, but the upper address may still be cut by the edge.
            return Err(Stop::new(Margin, Separated));
        }
        if end < pane.end && !(end..pane.end).all(|col| lower.blank(col)) {
            // Words after the run: either the address ended on the upper row or it is cut.
            return Err(Stop::new(Margin, Margin));
        }
        if self.inside_authority(a, pane) && !run.starts_with(['/', '?', '#']) {
            // Joining here would change the host or port; a path, query or fragment starting the
            // next row leaves them as they are.
            return Err(Stop::new(Margin, Margin));
        }
        if let Some(i) = run.find("://")
            && !splits_scheme(&tail, &run[..i])
        {
            // An address of its own inside the next row's run.
            return Err(Stop::new(Margin, Separated));
        }
        // An upper row ending in sentence punctuation continues only into a full row or into
        // query syntax.
        let continues = crate::url::trim_end(&tail).len() == tail.len()
            || tail.ends_with(['/', '?', '&', '=', '#'])
            || run.starts_with(['?', '&', '#'])
            || end == pane.end
            || run.contains(['=', '&', '%']);
        if !continues {
            return Err(Stop::new(Margin, Margin));
        }
        Ok(Join::Inferred)
    }

    pub fn chain(&self, touch_row: i32, touch_col: i32) -> Option<Chain> {
        let t = self.index(touch_row)?;
        let pane = self.pane(t, touch_col)?;
        let (mut top, mut bottom) = (t, t);
        let mut joins = Vec::new();
        let left = loop {
            if bottom - top + 1 >= MAX_CHAIN {
                break TextEdge::Cut;
            }
            if top == 0 {
                // Nothing above is known, but a row starting with an address starts it.
                let (run, _) = self.rows[0].leading_run(&pane);
                break if run.contains("://") {
                    TextEdge::Separated
                } else {
                    TextEdge::Cut
                };
            }
            match self.join(top - 1, &pane) {
                Ok(kind) => {
                    top -= 1;
                    joins.push((self.rows[top].row, kind));
                }
                Err(stop) => break stop.lower,
            }
        };
        let mut maybe_cut = false;
        let right = loop {
            if bottom - top + 1 >= MAX_CHAIN {
                break TextEdge::Cut;
            }
            match self.join(bottom, &pane) {
                Ok(kind) => {
                    joins.push((self.rows[bottom].row, kind));
                    bottom += 1;
                }
                Err(stop) => {
                    maybe_cut = stop.maybe_cut;
                    break stop.upper;
                }
            }
        };
        joins.sort_by_key(|(row, _)| *row);
        let mut text = String::new();
        let mut cells = Vec::new();
        let mut touch = None;
        for row in &self.rows[top..=bottom] {
            let first = row.cell(pane.start)?;
            let last = row.cell(pane.end - 1)?;
            if first.start != pane.start || last.end != pane.end {
                return None;
            }
            for cell in &row.cells[row.at[pane.start as usize]..=row.at[(pane.end - 1) as usize]] {
                if row.row == touch_row && (cell.start..cell.end).contains(&touch_col) {
                    touch = Some(cells.len());
                }
                let start = text.len();
                text.push_str(&row.text[cell.bytes.clone()]);
                cells.push(Glyph {
                    span: GridSpan {
                        row: row.row,
                        start_col: cell.start,
                        end_col: cell.end,
                    },
                    bytes: start..text.len(),
                });
            }
        }
        Some(Chain {
            line: Line::new(text, cells, touch?),
            left,
            right,
            joins,
            pane_end: pane.end,
            maybe_cut,
        })
    }
}

fn dividers(rows: &[Row], i: usize, columns: i32) -> Vec<i32> {
    // The terminal wrapped this row across its full width, so it cannot be split into panes;
    // a `|` or box column here is log or tree decoration.
    if rows[i].wraps || i.checked_sub(1).is_some_and(|p| rows[p].wraps) {
        return Vec::new();
    }
    let at = |r: Option<usize>, col: i32| r.and_then(|r| rows.get(r)).and_then(|r| r.char_at(col));
    (0..columns)
        .filter(|&col| match at(Some(i), col) {
            Some('|') => (0..=2).any(|start| {
                (0..3).all(|k| {
                    (i + k)
                        .checked_sub(start)
                        .is_some_and(|r| at(Some(r), col) == Some('|'))
                })
            }),
            Some(c) if vertical(c) => {
                at(i.checked_sub(1), col).is_some_and(vertical)
                    || at(Some(i + 1), col).is_some_and(vertical)
            }
            _ => false,
        })
        .collect()
}
