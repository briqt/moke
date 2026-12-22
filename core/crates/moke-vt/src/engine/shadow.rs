// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What the peer is expected to show soon. It takes part only in drawing a
//! frame. The terminal never holds it, so nothing that reads the terminal,
//! such as history, search, selection or spoken text, can see it.

use crate::{Cell, Point, Row, Style, Width};

/// More than anyone types ahead. What is larger is not shown at all.
const CELLS: usize = 256;

/// One narrow cell shown in place of what the terminal has there.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ShadowCell {
    pub row: u16,
    pub col: u16,
    /// Nothing shows a blank.
    pub text: Option<char>,
    pub style: Style,
}

/// Positions are those of the screen. A change of its grid drops the shadow.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Shadow {
    pub cursor: Option<Point>,
    /// In any order. A later one for the same place wins.
    pub cells: Vec<ShadowCell>,
}

impl Shadow {
    pub(super) fn bounded(&self) -> bool {
        self.cells.len() <= CELLS
    }

    /// History has negative rows, so nothing ever scrolls into it from here.
    pub(super) fn row(&self, y: i32) -> Vec<ShadowCell> {
        let on = |cell: &&ShadowCell| i32::from(cell.row) == y;
        self.cells.iter().filter(on).copied().collect()
    }
}

/// Put the cells over a row. Half of a wide glyph that loses the other half
/// becomes a blank. A cell that has no place in the row is refused.
pub(super) fn lay(row: &mut Row, cells: &[ShadowCell]) -> bool {
    let blank = |cell: &mut Cell| {
        cell.text.clear();
        cell.width = Width::Single;
    };
    for over in cells {
        let x = usize::from(over.col);
        if x >= row.cells.len() || over.text.is_some_and(char::is_control) {
            return false;
        }
        match row.cells[x].width {
            Width::Tail if x > 0 => blank(&mut row.cells[x - 1]),
            Width::Double if x + 1 < row.cells.len() => blank(&mut row.cells[x + 1]),
            _ => {}
        }
        let cell = &mut row.cells[x];
        blank(cell);
        cell.text.extend(over.text);
        cell.style = over.style;
        cell.link_index = None;
    }
    true
}
