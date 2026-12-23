// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What happens to the rows of the primary screen as its height alone
//! changes, as a keyboard makes it do. Rows leave a lower screen for history
//! and come back to a higher one. The engine goes by the cursor for both:
//! blank rows below it leave first and for good, and rows only come back to a
//! cursor in the last row. That is what a shell needs, and it stays so.
//!
//! Two kinds of peers draw their screen again for each height, and would
//! repeat or cover what the engine moves:
//!
//! - A program that has drawn below its cursor. Its screen moves as a whole,
//!   with the blank row that ends its last line. It gets back as many rows as
//!   left it if it draws from the top, or as long as it has not drawn at all.
//!   Others know their part by its row, which has to stay. No program gets
//!   more, as it may cover what it has not drawn itself.
//! - A console host on Windows, whatever runs in it. It has no history. It
//!   keeps the rows down to its cursor and leaves the rest of a higher screen
//!   blank. Rows come back only while the host still has them.
//!
//! A row shown twice is better than one lost. A screen that `replica` draws
//! takes no part in this.

use crate::{
    Error, Result, Size, Terminal,
    native::{Mark, Native},
};

#[derive(Clone, Copy, Default)]
pub(crate) struct Height {
    /// Rows that left the primary screen for history and come back with a
    /// higher one.
    gone: u16,
    /// The column and row of the primary cursor before the first of them left,
    /// as it may have left with them. Until something is drawn.
    at: Option<(u16, u16)>,
    /// A program went to the top of the screen since they left. So it draws all
    /// of it for a new height, and not only a part that it knows by its row.
    homed: bool,
    defers: bool,
    /// The peer is a console host. The number is that of the rows of the
    /// primary screen down to its cursor, while a program shows the alternate
    /// one.
    pub console: Option<u16>,
}

impl Height {
    /// The other screen is shown. The alternate one starts with the cursor of
    /// the primary one.
    pub fn switched(&mut self, row: u16) {
        if let Some(used) = &mut self.console {
            (self.gone, *used) = (0, row + 1);
        }
    }
    /// So many rows went to history as the screen became lower. Those of a
    /// shell stay there, or whatever it starts next might cover them.
    pub fn left(&mut self, rows: usize, program: bool) {
        self.homed &= self.gone > 0;
        self.gone = if program || self.console.is_some() {
            self.gone + rows as u16
        } else {
            0
        };
    }
}

impl Terminal {
    pub(crate) fn set_console(&mut self, console: bool) -> Result<()> {
        if console == self.height.console.is_some() {
            return Ok(());
        }
        self.height = Height {
            console: console.then_some(0),
            ..Height::default()
        };
        // Such a host leaves the rows blank that the engine would fill.
        let native = self.native.as_mut().ok_or(Error::Closed)?;
        native.pull_history(!console)
    }

    /// The peer heard of the last size, or drew something. A console host has
    /// dropped the rows that left, unless a program shows the alternate screen.
    pub fn heard(&mut self) {
        if self.height.console.is_some() && !self.screen.1 {
            self.height.gone = 0;
        }
    }
    pub(crate) fn drew(&mut self, bytes: &[u8]) {
        self.heard();
        let height = &mut self.height;
        height.at = None;
        if height.gone > 0 && !height.homed {
            height.homed = bytes.windows(3).any(|part| part == b"\x1b[H");
        }
    }

    /// Whether the peer should hear of the last size only once it stays. What
    /// it draws for a higher screen than this one scrolls, or takes the rows
    /// at the bottom out of view.
    pub fn defers(&self) -> bool {
        self.height.defers
    }

    /// Whether a program covers the screen, so that rows below the last size
    /// that it knows are blank. A console host draws in place of its programs
    /// and is left to its own pace, the only one it was tried at.
    pub fn covered(&self) -> bool {
        self.screen.1 && self.height.console.is_none()
    }

    /// Rows of the primary screen down to the last that a program has drawn
    /// below its cursor, if that matters for the new size.
    pub(crate) fn drawn_below(&mut self, size: Size) -> Result<Option<u16>> {
        let same = (size.cols, size.rows) == (self.size.cols, self.size.rows);
        if same || self.screen.1 || self.drawn.is_some() || self.height.console.is_some() {
            return Ok(None);
        }
        let cursor = self.native.as_mut().ok_or(Error::Closed)?.view()?;
        for y in (cursor.y + 1..self.size.rows).rev() {
            let row = self.text_row(self.screen.0, y.into())?;
            if row.cells.iter().any(|cell| !cell.text.is_empty()) {
                return Ok(Some(y + 1));
            }
        }
        Ok(None)
    }

    /// Prepare for a size that the engine takes next. Rows come back here, as
    /// far as a higher screen has them. For a lower one, a mark holds the row
    /// that ends the last line of a program.
    pub(crate) fn prepare(
        &mut self,
        native: &mut Native,
        size: Size,
        program: Option<u16>,
    ) -> Result<Option<Mark>> {
        let (old, alternate) = (self.size, self.screen.1);
        let h = &mut self.height;
        let console = h.console.is_some();
        let (more, lower) = (size.rows.saturating_sub(old.rows), size.rows < old.rows);
        let cursor = native.view()?;
        let reflows = size.cols != old.cols;
        if reflows {
            // Other rows now, as lines wrap elsewhere.
            h.gone = 0;
            h.console = h.console.map(|_| 0);
        }
        // What a program draws by its row stays where it is.
        let whole = program.is_some() && h.gone > 0 && (h.at.is_some() || h.homed);
        h.defers = if alternate {
            // A lower screen drops rows at the top first, so what is at the
            // bottom stays in view until a drawing for a height on the way
            // pushes it out. Only a cursor in the upper half needs one soon.
            !console && lower && !reflows && cursor.y >= old.rows / 2
        } else {
            // A drawing for a height on the way covers rows that came back,
            whole
                // or scrolls, and leaves rows in history once more. For each
                // width a program may print all of its history again.
                || program.is_some() && (lower || reflows)
                || console && lower
        };
        if alternate && let Some(used) = &mut h.console {
            // The host keeps its primary screen until the program ends.
            let left = used.saturating_sub(size.rows);
            *used -= left;
            h.gone += left;
        }
        if h.gone == 0 {
            h.at = Some((cursor.x, cursor.y));
        }
        if lower {
            let end = program.filter(|rows| !reflows && *rows < old.rows);
            let end = end.map(|rows| native.track(0, self.screen.0 as u32 + u32::from(rows)));
            return end.transpose();
        }
        let (x, y) = h.at.unwrap_or((cursor.x, cursor.y + h.gone));
        let back = h.gone.min(more);
        h.gone -= back;
        if back == 0 || !(console || whole) {
            return Ok(None);
        }
        // The engine takes rows back only under a cursor at the bottom. Moving
        // it would lose that the next character has to wrap. Such a cursor
        // above the bottom stays, and the rows in history.
        let moves = !alternate && native.ground();
        if moves && cursor.y + 1 < old.rows && cursor.pending == 0 {
            native.local(format!("\x1b[r\x1b[{}H", old.rows).as_bytes());
        }
        let rows = old.rows + back;
        native.pull_history(true)?;
        native.resize(Size { rows, ..old }, &mut Vec::new())?;
        native.pull_history(!console)?;
        if let Some(used) = h.console.as_mut().filter(|_| alternate) {
            *used += back;
        }
        let moved = self.screen.0.saturating_sub(native.screen()?.0) as u16;
        let y = (y + moved).saturating_sub(h.gone + back);
        let now = native.view()?;
        if moves && (now.x, now.y) != (x, y) {
            native.local(format!("\x1b[{};{}H", y + 1, x + 1).as_bytes());
        }
        Ok(None)
    }
}

#[cfg(test)]
#[path = "height_tests.rs"]
mod tests;
