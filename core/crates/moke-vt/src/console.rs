// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Size changes of a terminal behind a console host on Windows. The host has
//! a screen but no history. At a new height it keeps the rows that end at the
//! cursor, leaves the rest blank and draws its whole screen again from the
//! top. That covers every row a higher screen took back from history. So rows
//! come back only while the host still has them. A program that draws all of
//! a higher screen by itself then shows some twice, which is better than to
//! lose those of one that does not.

use crate::{Result, Size, Terminal, native::Native};

#[derive(Clone, Copy, Default)]
pub(crate) struct Console {
    /// Rows that went from the primary screen to history with a lower height
    /// and that the host still has.
    pub gone: u16,
    /// The column and row of the primary cursor before the first of them left.
    at: (u16, u16),
    /// Rows of the primary screen down to its cursor, while a program shows
    /// the alternate one.
    used: u16,
    defers: bool,
}

impl Console {
    /// The other screen is shown. The alternate one starts with the cursor of
    /// the primary one.
    pub fn switched(&mut self, row: u16) {
        (self.gone, self.used) = (0, row + 1);
    }
}

impl Terminal {
    /// The host heard of the last size, or drew something. It dropped the rows
    /// that left the primary screen, unless a program shows the alternate one.
    pub fn heard(&mut self) {
        if let Some(console) = self.console.as_mut().filter(|_| !self.screen.1) {
            console.gone = 0;
        }
    }

    /// Whether the host should hear of the last size only once it stays. What
    /// it draws for a higher screen than this one scrolls.
    pub fn defers(&self) -> bool {
        self.console.is_some_and(|c| c.defers)
    }

    /// Take back the rows that a higher screen should show, before the resize
    /// itself, which then adds blank rows below.
    pub(crate) fn take_back(&mut self, native: &mut Native, size: Size) -> Result<()> {
        let (old, alternate) = (self.size, self.screen.1);
        let Some(c) = &mut self.console else {
            return Ok(());
        };
        c.defers = !alternate && size.rows < old.rows;
        if size.cols != old.cols {
            // Other rows now, as lines wrap elsewhere.
            (c.gone, c.used) = (0, 0);
        }
        if alternate {
            // The host keeps its primary screen until the program ends.
            let left = c.used.saturating_sub(size.rows);
            c.used -= left;
            c.gone += left;
        }
        let cursor = native.view()?;
        if c.gone == 0 {
            c.at = (cursor.x, cursor.y);
        }
        let rows = c.gone.min(size.rows.saturating_sub(old.rows));
        if rows > 0 {
            // The engine takes rows back only under a cursor at the bottom.
            // Moving it would lose that the next character has to wrap. Such
            // a cursor above the bottom stays, and the rows in history.
            let moves = !alternate && native.ground();
            if moves && cursor.y + 1 < old.rows && cursor.pending == 0 {
                native.local(format!("\x1b[r\x1b[{}H", old.rows).as_bytes());
            }
            let before = native.screen()?.0;
            native.pull_history(true)?;
            let rows = old.rows + rows;
            native.resize(Size { rows, ..old }, &mut Vec::new())?;
            let back = if alternate {
                rows - old.rows
            } else {
                before.saturating_sub(native.screen()?.0) as u16
            };
            c.gone -= back;
            if alternate {
                c.used += back;
            }
            // It may have left the screen with the rows, or was moved.
            let (x, y) = (c.at.0, c.at.1.saturating_sub(c.gone));
            let now = native.view()?;
            if moves && (now.x, now.y) != (x, y) {
                native.local(format!("\x1b[{};{}H", y + 1, x + 1).as_bytes());
            }
        }
        native.pull_history(false)
    }
}

#[cfg(test)]
#[path = "console_tests.rs"]
mod tests;
