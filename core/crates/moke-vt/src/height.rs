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
//!   with the blank row that ends its last line. Rows come back if two things
//!   are known, as it may cover them: they are its own, printed since it began,
//!   and it has drawn from the top of the screen for the last size that it was
//!   told of. Others know their part by its row, which has to stay. A program
//!   is gone as soon as nothing is below the cursor.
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

#[derive(Default)]
pub(crate) struct Height {
    /// A program on the primary screen has drawn below its cursor, from the
    /// row that `Native::begins` marks.
    program: bool,
    /// Sizes that the peer was told of and that no program has drawn from the
    /// top for. One that has draws all of the screen for a new height, and not
    /// only a part that it knows by its row.
    waits: u8,
    pub console: Option<Console>,
    defers: bool,
}

/// What a console host on Windows still has of the rows that left.
#[derive(Clone, Copy, Default)]
pub(crate) struct Console {
    /// Rows that went from the primary screen to history with a lower height.
    gone: u16,
    /// The column and row of the primary cursor before the first of them left,
    /// as it may have left with them.
    at: (u16, u16),
    /// Rows of the primary screen down to its cursor, while a program shows
    /// the alternate one.
    used: u16,
}

impl Height {
    /// The other screen is shown. The alternate one starts with the cursor of
    /// the primary one.
    pub fn switched(&mut self, row: u16) {
        if let Some(console) = &mut self.console {
            (console.gone, console.used) = (0, row + 1);
        }
    }
    /// So many rows went to history as the screen became lower.
    pub fn left(&mut self, rows: usize) {
        if let Some(console) = &mut self.console {
            console.gone += rows as u16;
        }
    }
    /// The peer heard of the last size, or drew something. A console host has
    /// dropped the rows that left, unless a program shows the alternate screen.
    pub fn heard(&mut self, alternate: bool) {
        if let Some(console) = self.console.as_mut().filter(|_| !alternate) {
            console.gone = 0;
        }
    }
}

impl Terminal {
    pub(crate) fn set_console(&mut self, console: bool) -> Result<()> {
        if console == self.height.console.is_some() {
            return Ok(());
        }
        self.height = Height {
            console: console.then(Console::default),
            ..Height::default()
        };
        // Such a host leaves the rows blank that the engine would fill.
        let native = self.native.as_mut().ok_or(Error::Closed)?;
        native.pull_history(!console)
    }

    /// The peer is told of the last size, and `soon` after another one. What it
    /// draws next may be for that one still, and it may draw once for both.
    pub fn told(&mut self, soon: bool) {
        let waits = if soon { self.height.waits } else { 0 };
        self.height.waits = waits.saturating_add(1);
        self.height.heard(self.screen.1);
    }

    /// Whether what a program draws decides over the rows of this screen.
    fn follows(&self) -> bool {
        !self.screen.1 && self.drawn.is_none() && self.height.console.is_none()
    }
    /// Where a program would begin that is not there yet, and that row.
    pub(crate) fn begins(&self) -> Result<Option<(Mark, usize)>> {
        if !self.follows() || self.height.program {
            return Ok(None);
        }
        let native = self.native.as_ref().ok_or(Error::Closed)?;
        let (x, y, _) = native.cursor()?;
        let row = self.screen.0 + usize::from(y);
        Ok(Some((native.track(x, row as u32)?, row)))
    }
    /// The peer has drawn all of `bytes`, on the primary screen if `primary`.
    /// A program is there from its first row below the cursor until there is
    /// none, which is how it leaves the screen to a shell.
    pub(crate) fn drew(
        &mut self,
        bytes: &[u8],
        primary: bool,
        begins: Option<(Mark, usize)>,
    ) -> Result<()> {
        if bytes.is_empty() || !self.follows() {
            return Ok(());
        }
        let h = &mut self.height;
        if h.program && primary && bytes.windows(3).any(|part| part == b"\x1b[H") {
            h.waits = h.waits.saturating_sub(1);
        }
        let native = self.native.as_ref().ok_or(Error::Closed)?;
        let (_, y, updates) = native.cursor()?;
        // One that begins leaves the row of its cursor. To look for it after
        // each write to the same row would cost more than the write.
        let stays = |(_, row): &(Mark, usize)| *row == self.screen.0 + usize::from(y);
        if updates || begins.as_ref().is_some_and(stays) {
            return Ok(());
        }
        let program = self.below(y)?.is_some();
        let native = self.native.as_mut().ok_or(Error::Closed)?;
        let h = &mut self.height;
        if !program {
            (h.program, native.begins) = (false, None);
        } else if let Some((begins, _)) = begins {
            (h.program, native.begins) = (true, Some(begins));
            h.waits = h.waits.max(1);
        }
        Ok(())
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

    /// Whether blank rows leave a lower screen first even below a program: a
    /// console host keeps the rows down to its cursor, and so does `replica`.
    pub(crate) fn drops_blank_rows(&self) -> bool {
        self.height.console.is_some() || self.drawn.is_some()
    }

    /// Rows of the primary screen down to the last that a program has drawn
    /// below its cursor, if that matters for a new size.
    pub(crate) fn drawn_below(&self, size: Size) -> Result<Option<u16>> {
        let same = (size.cols, size.rows) == (self.size.cols, self.size.rows);
        if same || !self.follows() {
            return Ok(None);
        }
        let native = self.native.as_ref().ok_or(Error::Closed)?;
        self.below(native.cursor()?.1)
    }
    fn below(&self, cursor: u16) -> Result<Option<u16>> {
        for y in (cursor + 1..self.size.rows).rev() {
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
        let (old, (history, alternate)) = (self.size, self.screen);
        let h = &mut self.height;
        let (more, lower) = (size.rows.saturating_sub(old.rows), size.rows < old.rows);
        let cursor = native.view()?;
        let reflows = size.cols != old.cols;
        // What a program draws by its row stays where it is.
        let whole = program.is_some() && h.program && h.waits == 0;
        h.defers = if alternate {
            // A lower screen drops rows at the top first, so what is at the
            // bottom stays in view until a drawing for a height on the way
            // pushes it out. Only a cursor in the upper half needs one soon.
            h.console.is_none() && lower && !reflows && cursor.y >= old.rows / 2
        } else {
            // A drawing for a height on the way covers rows that came back,
            whole
                // or scrolls, and leaves rows in history once more. For each
                // width a program may print all of its history again.
                || program.is_some() && (lower || reflows)
                || h.console.is_some() && lower
        };
        let mut back = 0;
        let (x, mut y) = if let Some(c) = &mut h.console {
            if reflows {
                // Other rows now, as lines wrap elsewhere.
                (c.gone, c.used) = (0, 0);
            }
            if alternate {
                // The host keeps its primary screen until the program ends.
                let left = c.used.saturating_sub(size.rows);
                c.used -= left;
                c.gone += left;
            }
            if c.gone == 0 {
                c.at = (cursor.x, cursor.y);
            }
            back = c.gone.min(more);
            c.gone -= back;
            c.used += if alternate { back } else { 0 };
            // It is above the screen by the rows that are still gone.
            (c.at.0, i32::from(c.at.1) - i32::from(c.gone + back))
        } else {
            if whole && !reflows {
                // Rows above its first one are those of a shell. It would draw
                // over them.
                let begins = native.begins.as_ref().and_then(|m| m.resolve(history));
                let own = begins.map_or(history as i32, |p| -p.row - i32::from(p.col > 0));
                back = own.clamp(0, more.into()) as u16;
            }
            (cursor.x, cursor.y.into())
        };
        if lower {
            let end = program.filter(|rows| !reflows && *rows < old.rows);
            let end = end.map(|rows| native.track(0, history as u32 + u32::from(rows)));
            return end.transpose();
        }
        if back == 0 {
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
        native.pull_history(h.console.is_none())?;
        y = (y + history as i32 - native.screen()?.0 as i32).max(0);
        let now = native.view()?;
        if moves && (now.x, i32::from(now.y)) != (x, y) {
            native.local(format!("\x1b[{};{}H", y + 1, x + 1).as_bytes());
        }
        Ok(None)
    }
}

#[cfg(test)]
#[path = "height_tests.rs"]
mod tests;
