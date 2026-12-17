// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Span {
    pub row: i32,
    pub start: u16,
    pub end: u16,
}

fn fold(text: &str) -> String {
    text.to_lowercase().replace('ς', "σ")
}

impl Cell {
    fn end(&self) -> u16 {
        self.col + if self.width == Width::Double { 2 } else { 1 }
    }
    fn glyph(&self) -> &str {
        if self.text.is_empty() {
            " "
        } else {
            &self.text
        }
    }
    fn printable(&self) -> bool {
        matches!(self.width, Width::Single | Width::Double)
    }
}

impl Terminal {
    pub(crate) fn text_row(&self, raw: usize, row: i32) -> Result<Row> {
        let mut budget = 8 << 20;
        self.engine()?.row(
            (raw as i64 + i64::from(row)) as u32,
            self.size.cols,
            &mut budget,
            None,
        )
    }
    /// Read the active buffer without a view binding or changing the selection.
    pub fn transcript_text(&self) -> Result<String> {
        self.select(
            self.version,
            Point {
                row: -(self.history()? as i32),
                col: 0,
            },
            Point {
                row: i32::from(self.size.rows) - 1,
                col: self.size.cols - 1,
            },
        )
    }

    /// Select inclusive physical coordinates, including both halves of a wide cell.
    pub fn select(&self, version: u64, a: Point, b: Point) -> Result<String> {
        self.check(version)?;
        let (raw, alt) = self.screen;
        if a.row < -(self.depth(raw, alt) as i32)
            || b.row >= self.size.rows.into()
            || (a.row, a.col) > (b.row, b.col)
            || a.col >= self.size.cols
            || b.col >= self.size.cols
        {
            return Err(Error::Bounds);
        }
        let mut text = String::new();
        for y in a.row..=b.row {
            let row = self.text_row(raw, y)?;
            let start = if y == a.row { a.col } else { 0 };
            let end = if y == b.row {
                b.col + 1
            } else {
                self.size.cols
            };
            let width = self.size.cols
                - u16::from(row.cells.last().is_some_and(|c| c.width == Width::Padding));
            let mut line = String::new();
            for c in row
                .cells
                .iter()
                .filter(|c| c.printable() && c.col < end && c.end() > start)
            {
                line.push_str(c.glyph());
            }
            text.push_str(if row.wrapped && end >= width {
                &line
            } else {
                line.trim_end_matches(' ')
            });
            if !row.wrapped && y < b.row {
                text.push('\n');
            }
            if text.len() > 8 << 20 {
                return Err(Error::Limit);
            }
        }
        Ok(text)
    }

    /// Map every folded byte to its original cluster. Lookup never recomputes width.
    pub fn search(&self, version: u64, query: &str) -> Result<Vec<Vec<Span>>> {
        self.check(version)?;
        if query.is_empty() {
            return Ok(Vec::new());
        }
        let mut scan = Scan::new(self, query)?;
        while !scan.advance(self)? {}
        Ok(scan.matches)
    }
}

pub(crate) struct Scan {
    // next follows the content. frontier is the distance to the live
    // screen already reached by the last completed page, independent of
    // output. Each continuation advances the latter by at least a page.
    next: i32,
    frontier: i32,
    needle: String,
    text: String,
    map: Vec<Span>,
    utf16: usize,
    pub matches: Vec<Vec<Span>>,
}

impl Scan {
    pub fn new(term: &Terminal, query: &str) -> Result<Self> {
        let oldest = -(term.history()? as i32);
        Ok(Self {
            next: oldest,
            frontier: oldest,
            needle: fold(query),
            text: String::new(),
            map: Vec::new(),
            utf16: 0,
            matches: Vec::new(),
        })
    }

    /// Only immutable history is retained between pages. A shift can
    /// evict a prefix of a wrapped line, even the entire previous page.
    pub fn translate_history(&mut self, delta: u64, depth: usize) {
        if delta == 0 {
            return;
        }
        let delta = delta.min(depth as u64) as i32;
        let oldest = -(depth as i32);
        self.next = (self.next - delta).max(oldest);
        let lost = self
            .matches
            .partition_point(|hit| hit[0].row - delta < oldest);
        self.matches.drain(..lost);
        // The byte map contains one entry per folded byte. Row boundaries
        // are always scalar boundaries, including for expanding case folds.
        let bytes = self.map.partition_point(|s| s.row - delta < oldest);
        if bytes != 0 {
            self.utf16 -= self.text[..bytes].encode_utf16().count();
            self.text.drain(..bytes);
            self.map.drain(..bytes);
        }
        for span in self.matches.iter_mut().flatten().chain(self.map.iter_mut()) {
            span.row -= delta;
        }
    }

    pub fn advance(&mut self, term: &Terminal) -> Result<bool> {
        let Self {
            next,
            frontier,
            needle,
            text,
            map,
            utf16,
            matches,
        } = self;
        let raw = term.screen.0;
        let rows = i32::from(term.size.rows);
        let cols = i32::from(term.size.cols);
        let page = (65536 / cols).min(128);
        // Cover any intervening scroll as well as a fresh page. Do not
        // split mutable rows over two versions. Bound catch-up to one
        // maximum frame of cells, surfacing excessive work explicitly.
        if *frontier - *next > 1_048_576 / cols {
            return Err(Error::Limit);
        }
        let stop = if *frontier == 0 || *frontier + page >= rows {
            rows
        } else {
            (*frontier + page).min(0)
        };
        for y in *next..stop {
            let row = term.text_row(raw, y)?;
            let wrapped = row.wrapped && y + 1 < i32::from(term.size.rows);
            let mut end = row.cells.len();
            if !wrapped {
                while end > 0 && row.cells[end - 1].glyph() == " " {
                    end -= 1;
                }
            }
            for cell in row.cells[..end].iter().filter(|c| c.printable()) {
                let part = fold(cell.glyph());
                *utf16 += part.encode_utf16().count();
                text.push_str(&part);
                map.resize(
                    text.len(),
                    Span {
                        row: y,
                        start: cell.col,
                        end: cell.end(),
                    },
                );
            }
            if wrapped && *utf16 < 32768 {
                continue;
            }
            for (pos, _) in text.match_indices(needle.as_str()) {
                let mut spans = Vec::<Span>::new();
                for &part in &map[pos..pos + needle.len()] {
                    if let Some(prev) = spans.last_mut()
                        && prev.row == part.row
                    {
                        prev.end = part.end;
                    } else {
                        spans.push(part);
                    }
                }
                matches.push(spans);
            }
            text.clear();
            map.clear();
            *utf16 = 0;
        }
        *next = stop;
        *frontier = stop;
        Ok(stop == i32::from(term.size.rows))
    }
}

#[test]
fn search_tracks_original_columns_across_wraps() {
    let mut t = Terminal::new(
        Size {
            cols: 5,
            rows: 3,
            cell_width: 8,
            cell_height: 16,
        },
        100,
    )
    .unwrap();
    let v = t.feed("İςaX界e\u{301}".as_bytes()).unwrap().version;
    for (query, expected) in [
        (
            "i\u{307}Σ",
            vec![Span {
                row: 0,
                start: 0,
                end: 2,
            }],
        ),
        (
            "x界E",
            vec![
                Span {
                    row: 0,
                    start: 3,
                    end: 4,
                },
                Span {
                    row: 1,
                    start: 0,
                    end: 3,
                },
            ],
        ),
        (
            "\u{301}",
            vec![Span {
                row: 1,
                start: 2,
                end: 3,
            }],
        ),
    ] {
        assert_eq!(t.search(v, query).unwrap(), [expected]);
    }
    assert_eq!(
        t.select(v, Point { row: 0, col: 3 }, Point { row: 1, col: 0 })
            .unwrap(),
        "X界"
    );
}
