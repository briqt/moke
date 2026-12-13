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

    /// Whether the upper row `a` continues on the next row within `pane`; otherwise the evidence
    /// for the address edge at this boundary.
    fn join(&self, a: usize, pane: &Range<i32>) -> Result<Join, TextEdge> {
        let b = a + 1;
        if b >= self.rows.len() {
            return Err(TextEdge::Cut);
        }
        if let Some(hint) = &self.hint
            && hint.pane == *pane
            && a >= hint.first
            && b - hint.first < hint.joins.len()
        {
            return if hint.joins[a - hint.first] {
                Ok(Join::Pane)
            } else {
                Err(TextEdge::Separated)
            };
        }
        let (upper, lower) = (&self.rows[a], &self.rows[b]);
        if *pane == (0..self.columns) && upper.wraps {
            return Ok(Join::Wrap);
        }
        if self.pane(b, pane.start).as_ref() != Some(pane) {
            return Err(TextEdge::Margin);
        }
        if !upper.char_at(pane.end - 1).is_some_and(url_char)
            || !lower.char_at(pane.start).is_some_and(url_char)
        {
            return Err(TextEdge::Separated);
        }
        let (run, end) = lower.leading_run(pane);
        let prompt = end < pane.end
            && lower.blank(end)
            && run.chars().count() <= 2
            && run.chars().all(|c| "$#%>".contains(c));
        if prompt || (run.chars().count() >= 2 && run.chars().all(horizontal)) {
            return Err(TextEdge::Separated);
        }
        if end < pane.end && !(end..pane.end).all(|col| lower.blank(col)) {
            // Words after the run: either the address ended on the upper row or it is cut.
            return Err(TextEdge::Margin);
        }
        if starts_web_address(&run) {
            let tail = upper.segment(pane).unwrap_or_default();
            if !opens_query_value(tail.trim_end()) {
                return Err(TextEdge::Separated);
            }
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
                break if starts_web_address(&run) {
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
                Err(edge) => break edge,
            }
        };
        let right = loop {
            if bottom - top + 1 >= MAX_CHAIN {
                break TextEdge::Cut;
            }
            match self.join(bottom, &pane) {
                Ok(kind) => {
                    joins.push((self.rows[bottom].row, kind));
                    bottom += 1;
                }
                Err(edge) => break edge,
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
        })
    }
}

fn dividers(rows: &[Row], i: usize, columns: i32) -> Vec<i32> {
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
