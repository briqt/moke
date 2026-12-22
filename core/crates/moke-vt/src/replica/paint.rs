// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Generate terminal drawing commands from materialized rows. No peer
//! command stream, clipboard payload, title or query is forwarded here.

use super::{Checkpoint, Controls, WORK_LIMIT, write_pen};
use crate::{Cell, Error, Result, Row, Width};
use std::io::Write;

#[derive(Clone, Copy)]
pub enum Scroll {
    /// No movement is provable (including a resize or repaint).
    None,
    /// Upward movement measured while applying the exact displayed base.
    Observed(u64),
    /// The delta used a different base. Require a unique nonblank overlap.
    Infer,
}

fn has_content(row: &Row) -> bool {
    row.cells.iter().any(|c| !c.text.trim().is_empty())
}

fn movement(old: &Checkpoint, next: &Checkpoint, scroll: Scroll) -> usize {
    let n = next.rows.len();
    if n != old.rows.len() || old.size != next.size || old.rows == next.rows {
        return 0;
    }
    let matches = |k: usize| {
        k > 0
            && k < n
            && old.rows[k..] == next.rows[..n - k]
            && next.rows[..n - k].iter().any(|r| has_content(r))
    };
    match scroll {
        Scroll::None => 0,
        Scroll::Observed(count) => {
            let k = count.min(n as u64) as usize;
            if matches(k) { k } else { 0 }
        }
        Scroll::Infer => {
            // Bound comparisons even on screens with many identical rows.
            let mut budget = n * 4;
            let mut found = 0;
            for k in 1..n {
                if budget == 0 {
                    return 0;
                }
                budget -= 1;
                if old.rows[k] != next.rows[0] {
                    continue;
                }
                if n - k > budget {
                    return 0;
                }
                budget -= n - k;
                if matches(k) {
                    if found != 0 {
                        return 0;
                    }
                    found = k;
                }
            }
            found
        }
    }
}

// Count and then fill the same stream. Reserving the complete destination
// up front prevents a second live drawing allocation when adding effects.
#[derive(Default)]
struct Output {
    data: Option<Vec<u8>>,
    len: usize,
}
impl Output {
    fn extend_from_slice(&mut self, bytes: &[u8]) {
        self.len += bytes.len();
        if let Some(out) = &mut self.data {
            out.extend_from_slice(bytes);
        }
    }
    fn push(&mut self, byte: u8) {
        self.extend_from_slice(&[byte]);
    }
}
impl Write for Output {
    fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
        self.extend_from_slice(bytes);
        Ok(bytes.len())
    }
    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

fn locate(out: &mut Output, y: usize, x: usize) {
    write!(out, "\x1b[{};{}H", y + 1, x + 1).unwrap();
}

fn glyph(out: &mut Output, cell: &Cell) -> Result<()> {
    if cell.text.chars().any(char::is_control) || cell.style.protected || cell.link_index.is_some()
    {
        return Err(Error::Unavailable);
    }
    if out.len + cell.text.len() > WORK_LIMIT {
        return Err(Error::Limit);
    }
    out.extend_from_slice(cell.text.as_bytes());
    Ok(())
}

fn line(out: &mut Output, row: &Row, width: usize, continued: bool, wrap: bool) -> Result<()> {
    let mut pen = None;
    let mut x = 0;
    while x < width.min(row.cells.len()) {
        if out.len > WORK_LIMIT {
            return Err(Error::Limit);
        }
        let cell = &row.cells[x];
        if cell.width == Width::Padding || (cell.width == Width::Double && x + 1 >= width) {
            break;
        }
        if cell.width == Width::Tail {
            return Err(Error::Unavailable);
        }
        let blank = cell.text.is_empty();
        if blank {
            let mut end = x + 1;
            while end < width.min(row.cells.len()) {
                let c = &row.cells[end];
                if c.width != Width::Single || !c.text.is_empty() || c.style != cell.style {
                    break;
                }
                end += 1;
            }
            let first = continued && x == 0;
            let last = wrap && end == width;
            if first || last || cell.style.bg >= 0 {
                write_pen(out, cell.style);
                pen = Some(cell.style);
            }
            if first {
                // Trigger autowrap before clearing the empty run.
                out.extend_from_slice(b" \r");
            }
            if first || cell.style.bg >= 0 {
                write!(out, "\x1b[{}X", end - x).unwrap();
            }
            if last {
                if end - x > 1 {
                    write!(out, "\x1b[{}C", end - x - 1).unwrap();
                }
                out.push(b' ');
            } else if end < width.min(row.cells.len()) {
                write!(out, "\x1b[{}C", end - x).unwrap();
            }
            x = end;
            continue;
        }
        if pen != Some(cell.style) {
            write_pen(out, cell.style);
            pen = Some(cell.style);
        }
        glyph(out, cell)?;
        x += if cell.width == Width::Double { 2 } else { 1 };
    }
    Ok(())
}

fn cursor(out: &mut Output, next: &Checkpoint, cols: usize, rows: usize) -> Result<()> {
    let c = next.controls;
    let y = (c.cursor.row as usize).min(rows - 1);
    let x = usize::from(c.cursor.col).min(cols - 1);
    if c.pending && cols == usize::from(next.size.cols) && y == c.cursor.row as usize {
        let line = &next.rows[y];
        let start = if line.cells[cols - 1].width == Width::Tail {
            cols - 2
        } else {
            cols - 1
        };
        let cell = &line.cells[start];
        locate(out, y, start);
        write_pen(out, cell.style);
        if cell.text.is_empty() {
            out.push(b' ');
        } else {
            glyph(out, cell)?;
        }
    } else {
        locate(out, y, x);
    }
    write_pen(out, c.pen);
    Ok(())
}

impl Checkpoint {
    /// The caller supplies the last *accepted* screen. A different output
    /// size is reserved for a clipped final screen and never causes scroll.
    pub fn paint(
        &self,
        previous: Option<&Self>,
        scroll: Scroll,
        cols: u16,
        rows: u16,
    ) -> Result<Vec<u8>> {
        self.paint_with_room(previous, scroll, cols, rows, 0)
    }

    pub(super) fn paint_with_room(
        &self,
        previous: Option<&Self>,
        scroll: Scroll,
        cols: u16,
        rows: u16,
        room: usize,
    ) -> Result<Vec<u8>> {
        if cols < 2 || rows < 2 || usize::from(cols) * usize::from(rows) > 1 << 20 {
            return Err(Error::Bounds);
        }
        let mut measure = Output::default();
        self.render(previous, scroll, cols, rows, &mut measure)?;
        let capacity = measure.len.saturating_add(room).min(WORK_LIMIT);
        let mut out = Output {
            data: Some(Vec::with_capacity(capacity)),
            len: 0,
        };
        self.render(previous, scroll, cols, rows, &mut out)?;
        Ok(out.data.unwrap())
    }

    fn render(
        &self,
        previous: Option<&Self>,
        scroll: Scroll,
        cols: u16,
        rows: u16,
        out: &mut Output,
    ) -> Result<()> {
        let same_size = cols == self.size.cols && rows == self.size.rows;
        let previous = previous.filter(|old| same_size && old.size == self.size);
        let shift = previous.map_or(0, |old| movement(old, self, scroll));
        let (cols, rows) = (usize::from(cols), usize::from(rows));
        if previous.is_none() {
            out.extend_from_slice(b"\x1b[?6l\x1b[?7h\x1b[r");
        }
        if shift > 0 {
            out.extend_from_slice(b"\x1b[0m\x1b[r");
            locate(out, rows - 1, 0);
            for _ in 0..shift {
                out.push(b'\n');
            }
        }
        let old_row = |y: usize| previous.and_then(|old| old.rows.get(y + shift));
        // Redraw entire logical lines on either side of changed wrap edges.
        // Clear first, so a wrap never runs into a stale wide cell.
        let mut changed = vec![false; rows];
        let mut start = 0;
        let mut dirty = false;
        for y in 0..rows {
            let old = old_row(y);
            let next = self.rows.get(y);
            dirty |= old.is_none() || old != next;
            if y + 1 == rows || !(old.is_some_and(|r| r.wrapped) || next.is_some_and(|r| r.wrapped))
            {
                changed[start..=y].fill(dirty);
                start = y + 1;
                dirty = false;
            }
        }
        if changed.iter().any(|d| *d) {
            out.extend_from_slice(b"\x1b[0m");
            for (y, &dirty) in changed.iter().enumerate() {
                if dirty {
                    locate(out, y, 0);
                    out.extend_from_slice(b"\x1b[2K");
                }
            }
            for (y, row) in self.rows.iter().take(rows).enumerate() {
                if !changed[y] {
                    continue;
                }
                let mut continued = same_size && y > 0 && self.rows[y - 1].wrapped;
                if continued {
                    let last = &self.rows[y - 1].cells[cols - 1];
                    let first = &row.cells[0];
                    if last.width == Width::Padding
                        && (first.width != Width::Double || first.style != last.style)
                    {
                        // The wide glyph that created the spacer was erased
                        // or drawn over in another style. Recreate the wrap
                        // first, then clear its temporary glyph on the
                        // continuation, never on the source row.
                        write_pen(out, last.style);
                        out.extend_from_slice("\u{3000}\x1b[0m".as_bytes());
                        locate(out, y, 0);
                        out.extend_from_slice(b"\x1b[2K");
                        continued = false;
                    }
                }
                if !continued {
                    locate(out, y, 0);
                }
                line(
                    out,
                    row,
                    cols,
                    continued,
                    same_size && row.wrapped && y + 1 < rows,
                )?;
            }
        }
        let modes = |mut c: Controls| {
            // The remote input interpreter expects application cursor keys.
            c.application_cursor = true;
            c
        };
        let before = previous.map(|old| modes(old.controls));
        let current = modes(self.controls);
        if before.is_none_or(|old| {
            Controls {
                cursor: current.cursor,
                pending: current.pending,
                pen: current.pen,
                ..old
            } != current
        }) {
            current.write_modes(out);
        }
        if before != Some(current) || out.len != 0 {
            cursor(out, self, cols, rows)?;
        }
        if out.len > WORK_LIMIT {
            return Err(Error::Limit);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        Point, Size, Terminal,
        engine::{Find, Overlay, VtFrameRequest},
        replica::Replica,
    };

    fn display(cols: u16, rows: u16) -> Terminal {
        let mut t = Terminal::new(
            Size {
                cols,
                rows,
                cell_width: 1,
                cell_height: 1,
            },
            100,
        )
        .unwrap();
        t.primary_only(true).unwrap();
        t
    }

    fn verify(t: &mut Terminal, image: &Checkpoint) {
        let screen = t.read_rows(t.version(), 0, image.size.rows.into()).unwrap();
        for (i, (a, b)) in screen.rows.iter().zip(image.rows()).enumerate() {
            assert_eq!(a.wrapped, b.wrapped, "wrap row {i}");
            for (c, d) in a.cells.iter().zip(&b.cells) {
                assert_eq!(c, d, "row {i}");
            }
        }
        let mut expected = image.controls;
        expected.application_cursor = true;
        assert_eq!(Controls::read(t).unwrap(), expected);
    }

    #[test]
    fn incremental_paint_matches_grid_modes_and_pending_wrap() {
        let mut src = Replica::new(8, 4).unwrap();
        let mut dst = display(8, 4);
        let mut prev = None;
        for bytes in [
            "\x1b[1;8H界e\u{301}\x1b[?25l\x1b[?5;1003;1006;2004;1004h",
            "\x1b[38;2;1;2;3;48;5;211m\x1b[3;1Habcdefgh",
            "x\x1b[K\x1b[1;1H\x1b[1;4;31mabc\x1b[?1003;1006l",
            "\x1b[0m\x1b[1;8Hz\x1b[?25h\x1b[?1002;1015h",
            "\x1b[2J\x1b[2;1Habcdefghij\x1b[4;7H界",
        ] {
            src.draw(bytes.as_bytes()).unwrap();
            let image = src.freeze(prev.as_ref()).unwrap();
            let data = image.paint(prev.as_ref(), Scroll::None, 8, 4).unwrap();
            assert!(dst.feed(&data).unwrap().events.is_empty());
            verify(&mut dst, &image);
            assert_eq!(dst.history(), Ok(0));
            assert!(
                image
                    .paint(Some(&image), Scroll::None, 8, 4)
                    .unwrap()
                    .is_empty()
            );
            prev = Some(image);
        }
        let mut clipped = display(7, 4);
        let data = prev.unwrap().paint(None, Scroll::None, 7, 4).unwrap();
        clipped.feed(&data).unwrap();
        let grid = clipped.read_rows(clipped.version(), 0, 4).unwrap();
        assert!(grid.rows[3].cells[6].text.is_empty());
        assert_eq!(grid.cursor.col, 6);
        assert_eq!(grid.history, 0);
    }

    fn confirm(t: &mut Terminal) -> crate::engine::VtFrameStamp {
        let frame = t
            .freeze_frame(
                VtFrameRequest {
                    session_id: "screen".into(),
                    binding: 1,
                    window_id: 1,
                    first_row: 0,
                    fraction_q16: 0,
                    base_id: 0,
                    pending_id: 0,
                    part: 0,
                },
                64 << 20,
            )
            .unwrap();
        t.confirm_frame(frame.stamp()).unwrap();
        frame.stamp().clone()
    }

    #[test]
    fn only_verified_whole_rows_enter_searchable_history() {
        let mut src = Replica::new(12, 4).unwrap();
        let mut dst = display(12, 4);
        src.draw(b"alpha\r\nbeta\r\ngamma\r\ndelta").unwrap();
        let a = src.freeze(None).unwrap();
        dst.feed(&a.paint(None, Scroll::None, 12, 4).unwrap())
            .unwrap();
        let stamp = confirm(&mut dst);
        dst.update_overlay(
            &stamp,
            Overlay::Select(Point { row: 0, col: 0 }, Point { row: 0, col: 4 }),
        )
        .unwrap();
        let start = src.shift();
        src.draw(b"\r\nepsilon").unwrap();
        let b = src.freeze(Some(&a)).unwrap();
        let scroll = Scroll::Observed(src.shift() - start);
        let data = b.paint(Some(&a), scroll, 12, 4).unwrap();
        dst.feed(&data).unwrap();
        verify(&mut dst, &b);
        assert_eq!(dst.history(), Ok(1));
        let stamp = confirm(&mut dst);
        assert_eq!(dst.copy_selection(&stamp).unwrap(), "alpha");
        let r = dst
            .find_text(&stamp, 1, Find::Start("alpha".into()))
            .unwrap();
        assert_eq!(r.count, 1);
        let start = src.shift();
        src.draw(b"\x1b[2;4r\x1b[4;1H\nlocal\x1b[r").unwrap();
        let c = src.freeze(Some(&b)).unwrap();
        let data = c
            .paint(
                Some(&b),
                Scroll::Observed(src.shift().saturating_sub(start)),
                12,
                4,
            )
            .unwrap();
        dst.feed(&data).unwrap();
        verify(&mut dst, &c);
        assert_eq!(dst.history(), Ok(1));
    }

    #[test]
    fn repaint_after_clearing_a_wide_continuation_preserves_the_previous_line() {
        for replacement in ["", "q"] {
            let mut source = Replica::new(8, 4).unwrap();
            let mut terminal = display(8, 4);
            let mut previous = None;
            let edit = format!("\x1b[2;1H\x1b[K{replacement}");
            for data in ["abcdefg界x", edit.as_str(), "\x1b[3;1Hthird"] {
                source.draw(data.as_bytes()).unwrap();
                let next = source.freeze(previous.as_ref()).unwrap();
                let bytes = next.paint(previous.as_ref(), Scroll::None, 8, 4).unwrap();
                terminal.feed(&bytes).unwrap();
                verify(&mut terminal, &next);
                assert_eq!(terminal.history(), Ok(0));
                previous = Some(next);
            }
        }
    }

    #[test]
    fn restyling_a_wide_continuation_keeps_the_previous_line() {
        let mut source = Replica::new(4, 4).unwrap();
        let mut terminal = display(4, 4);
        source
            .draw("abc\x1b[41m界\x1b[2;1H\x1b[44m界\x1b[0m".as_bytes())
            .unwrap();
        let next = source.freeze(None).unwrap();
        terminal
            .feed(&next.paint(None, Scroll::None, 4, 4).unwrap())
            .unwrap();
        verify(&mut terminal, &next);
    }

    #[test]
    fn complete_pen_survives_resize_and_paint() {
        let mut src = Replica::new(8, 4).unwrap();
        src.draw(b"\x1b[1;2;3;4;5;7;8;9;53m\x1b[38;2;1;2;3;48;2;4;5;6;58;2;7;8;9m")
            .unwrap();
        let pen = src.freeze(None).unwrap().controls.pen;
        assert_eq!(pen.flags, 511);
        src.rebuild(9, 4).unwrap();
        src.draw(b"X").unwrap();
        let image = src.freeze(None).unwrap();
        assert_eq!(image.controls.pen, pen);
        let mut dst = display(9, 4);
        dst.feed(&image.paint(None, Scroll::None, 9, 4).unwrap())
            .unwrap();
        verify(&mut dst, &image);
    }
}
