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
//!   with the blank row that ends its last line. Rows come back if three things
//!   are known, as it may cover them: they are its own, it has drawn all of the
//!   screen for the last size that it was told of, and it has printed nothing
//!   for a while. Others know their part by its row, which has to stay, and one
//!   that prints has more rows by now than are here. A program is gone if
//!   nothing is below the cursor for a moment.
//! - A console host on Windows, whatever runs in it. It has no history. It
//!   keeps the rows down to its cursor and leaves the rest of a higher screen
//!   blank. Rows come back only while the host still has them.
//!
//! A row shown twice is better than one lost. On a screen that `replica` draws
//! no rows move, and the peer only hears of the last height.

use crate::{
    Error, Result, Size, Terminal,
    native::{Mark, Native},
};
use std::time::Duration;

/// A program that prints does so again within this time.
const PRINTS: Duration = Duration::from_secs(1);
/// A drawing that comes in parts is there within this time.
const DRAWS: Duration = Duration::from_millis(200);

#[derive(Default)]
pub(crate) struct Height {
    /// The column and row of a character that a program on the primary screen
    /// has drawn below its cursor. `Native::begins` marks its first row.
    program: Option<(u16, u16)>,
    /// Sizes that the peer was told of and that no program has drawn all of the
    /// screen for. One that has does so for each, and does not only draw a part
    /// that it knows by its row.
    waits: u8,
    /// Lines that a program has ended since it went to the top of the screen,
    /// until all of it is drawn. Kept if the program is taken for gone
    /// meanwhile, as the rest would cover rows that come back.
    draws: Option<usize>,
    /// The history and the row of the cursor when a program was looked for.
    at: (usize, u16),
    now: Duration,
    /// Since when nothing is below the cursor of that program.
    pub blank: Option<Duration>,
    /// When output last added to the history.
    printed: Option<Duration>,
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

    /// The time of what comes next, by a clock that only goes on.
    pub fn at(&mut self, now: Duration) {
        self.height.now = now;
    }

    /// The peer is told of the last size, and `soon` after another one. What it
    /// draws next may be for that one still, and it may draw once for both.
    pub fn told(&mut self, soon: bool) {
        let h = &mut self.height;
        // A drawing that is not there yet is for one before.
        let waits = if soon {
            h.waits
        } else {
            h.draws.is_some().into()
        };
        h.waits = waits.saturating_add(1);
        self.height.heard(self.screen.1);
    }

    /// Whether what a program draws decides over the rows of this screen.
    fn follows(&self) -> bool {
        !self.screen.1 && self.drawn.is_none() && self.height.console.is_none()
    }

    /// History was cleared, or all of the terminal. A program that does so while
    /// it updates the screen begins here. Any other may be gone.
    pub(crate) fn cleared(&mut self, native: &mut Native) -> Result<()> {
        if self.height.program.is_some() && !self.screen.1 && native.updates() {
            native.begins = Some(native.track(0, self.screen.0 as u32)?);
        } else {
            let h = &mut self.height;
            (h.program, h.draws, h.blank, native.begins) = (None, None, None, None);
        }
        Ok(())
    }

    /// A program leaves the screen to a shell with nothing below the cursor. So
    /// it looks in the middle of a drawing too, but not for long. Programs also
    /// set modes as they begin and end, so that one after another in the same
    /// packet is not taken for the same.
    pub(crate) fn ended(&mut self, native: &mut Native, mode: bool) -> Result<()> {
        let h = &self.height;
        let blank = mode || h.blank.is_some_and(|since| h.now >= since + DRAWS);
        let there = h.program.is_some() || h.draws.is_some();
        if !there || !blank || !self.follows() || native.updates() {
            return Ok(());
        }
        self.height.blank = None;
        if self.below(native, native.cursor_row()?).is_none() {
            (self.height.program, native.begins) = (None, None);
            if mode {
                self.height.draws = None;
            }
        }
        Ok(())
    }

    /// The peer has drawn all of `bytes`, on the primary screen if `primary`.
    /// That added to the history if it `printed`.
    pub(crate) fn drew(&mut self, bytes: &[u8], primary: bool, printed: bool) -> Result<()> {
        if printed {
            self.height.printed = Some(self.height.now);
        }
        if bytes.is_empty() || !self.follows() {
            return Ok(());
        }
        // To look for a program after each write would cost more than the write.
        // One that begins leaves the row by a command, and one that ends goes
        // further down.
        let native = self.native.as_ref().ok_or(Error::Closed)?;
        let h = &mut self.height;
        let (history, y) = (self.screen.0, native.cursor_row()?);
        let mut drawn = bytes;
        if h.program.is_none() {
            if h.at == (history, y) {
                return Ok(());
            }
            if y + 1 >= self.size.rows || !bytes.contains(&0x1b) {
                h.at = (history, y);
                return Ok(());
            }
        } else {
            let top = |part: &[u8]| part == b"\x1b[H";
            if primary
                && bytes.contains(&b'H')
                && let Some(at) = bytes.windows(3).rposition(top)
            {
                (h.draws, drawn) = (Some(0), &bytes[at..]);
            }
            if let Some(lines) = &mut h.draws {
                // Those of the other screen do not count.
                let ended = drawn.iter().filter(|b| **b == b'\n').count();
                *lines = if primary { *lines + ended } else { 0 };
            } else if h.at.1 == y {
                return Ok(());
            }
        }
        let there = |(x, row)| row > y && native.text(x, row, x + 1).is_some();
        if h.draws.is_none() && h.program.is_some_and(there) {
            (h.at, h.blank) = ((history, y), None);
            return Ok(());
        }
        if native.updates() {
            return Ok(());
        }
        h.at = (history, y);
        let last = self.below(self.native.as_ref().ok_or(Error::Closed)?, y);
        let native = self.native.as_mut().ok_or(Error::Closed)?;
        let h = &mut self.height;
        let Some(last) = last else {
            h.blank = h.blank.or(h.program.and(Some(h.now)));
            return Ok(());
        };
        h.blank = None;
        if h.program.is_none() {
            // What came along with it may be of a shell.
            native.begins = Some(native.track(0, history as u32 + u32::from(y))?);
            (h.draws, h.waits) = (None, h.waits.max(1));
        }
        h.program = Some(last);
        // It has gone down as far as there is anything.
        if h.draws.is_some_and(|lines| lines >= usize::from(last.1)) {
            (h.draws, h.waits) = (None, h.waits.saturating_sub(1));
            // So the screen is its own as well.
            let top = self.screen.0;
            if native
                .begins
                .as_ref()
                .and_then(|m| m.resolve(top))
                .is_some_and(|p| p.row > 0)
            {
                native.begins = Some(native.track(0, top as u32)?);
            }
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
        let last = self.below(native, native.cursor_row()?);
        Ok(last.map(|(_, y)| y + 1))
    }
    /// A character in the last row with any, if that is below the cursor.
    fn below(&self, native: &Native, cursor: u16) -> Option<(u16, u16)> {
        (cursor + 1..self.size.rows)
            .rev()
            .find_map(|y| native.text(0, y, self.size.cols).map(|x| (x, y)))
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
        self.ended(native, false)?;
        let (old, (history, alternate)) = (self.size, self.screen);
        let follows = self.follows();
        let h = &mut self.height;
        let (more, lower) = (size.rows.saturating_sub(old.rows), size.rows < old.rows);
        let cursor = native.view()?;
        let reflows = size.cols != old.cols;
        // What a program draws by its row stays where it is. In the middle of a
        // drawing the rest could cover rows that come back.
        let known = h.program.is_some() && h.waits == 0;
        let prints = h.printed.is_some_and(|at| h.now < at + PRINTS);
        let whole = program.is_some() && known && h.draws.is_none() && !prints;
        // The cursor is in another row from now on.
        h.at.1 = u16::MAX;
        // The engine knows of no program, and takes rows back as for a shell.
        let pulls = h.program.is_none() && h.draws.is_none();
        if follows {
            native.pull_history(pulls)?;
        }
        h.defers = if self.drawn.is_some() {
            // Of what the peer draws, only the last gets here. A height before
            // it costs one more drawing, and rows if tmux keeps history there.
            true
        } else if alternate {
            // A lower screen drops rows at the top first, so what is at the
            // bottom stays in view until a drawing for a height on the way
            // pushes it out. Only a cursor in the upper half needs one soon.
            h.console.is_none() && lower && !reflows && cursor.y >= old.rows / 2
        } else {
            // A drawing for a height on the way covers rows that came back,
            known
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
            if whole {
                // Rows above its first one are those of a shell. It would draw
                // over them.
                let begins = native.begins.as_ref().and_then(|m| m.resolve(history));
                let own = begins.map_or(history as i32, |p| -p.row);
                back = own.clamp(0, more.into()) as u16;
            }
            (cursor.x, cursor.y.into())
        };
        if lower {
            let end = program.filter(|rows| *rows < old.rows);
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
        native.pull_history(pulls && h.console.is_none())?;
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
