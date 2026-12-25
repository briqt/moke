// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Size changes of a terminal whose screen is drawn by a peer. The peer has
//! no history. It keeps the top rows, drops the others and then draws the
//! whole screen, so moving rows between the screen and history would lose or
//! repeat them. Take the screen off the grid, let history alone take the new
//! size, and show the last screen again until the peer has drawn it.

use super::{
    WORK_LIMIT, paint, row_bytes,
    surface::{Budget, Charge},
    write_pen,
};
use crate::{
    Cell, Error, Point, Result, Row, Size, Style, Terminal,
    native::{Links, Native},
};
use std::{io::Write, sync::Arc};

const PLAIN: Style = Style {
    fg: -1,
    bg: -1,
    underline: -1,
    flags: 0,
    protected: false,
};

pub(crate) struct Drawn {
    budget: Budget,
    /// What the peer last drew, kept while the screen may show only a part.
    /// Without it, the hidden rows are gone until the peer draws them.
    last: Option<(Picture, Charge)>,
}

struct Picture {
    size: Size,
    rows: Vec<Arc<Row>>,
    /// The row at the top of the screen.
    first: usize,
    cursor: Point,
    pen: Style,
}

/// Everything that a size change with a redraw needs.
pub(crate) struct Redraw {
    clear: Vec<u8>,
    /// Ends a line that history shares with the screen.
    tail: Option<(Size, Vec<u8>)>,
    bytes: Vec<u8>,
    /// The picture rows on the screen before and after the change.
    before: usize,
    first: usize,
    end: usize,
    cols: u16,
}

impl Drawn {
    pub fn new(budget: Budget) -> Self {
        Self { budget, last: None }
    }
    pub fn replaced(&mut self) {
        self.last = None;
    }
    pub fn reset(&mut self) {
        if let Some((last, _)) = &mut self.last {
            last.pen = PLAIN;
        }
    }
}

/// Counters of a shared allocation, and its place in a table.
const SHARED: usize = 3 * size_of::<usize>();

/// Measure first, so that the only copy is made once it is known to fit.
fn output(room: &mut usize, write: impl Fn(&mut paint::Output) -> Result<()>) -> Result<Vec<u8>> {
    let mut out = paint::Output::default();
    write(&mut out)?;
    *room = room.checked_sub(out.len()).ok_or(Error::Limit)?;
    let mut out = out.fill();
    write(&mut out)?;
    Ok(out.into_bytes())
}

/// What a row shows, without the links and locks that no peer can draw.
fn read_row(engine: &Native, y: usize, cols: u16, room: &mut usize) -> Result<Arc<Row>> {
    let blank = SHARED + size_of::<Row>() + usize::from(cols) * size_of::<Cell>();
    *room = room.checked_sub(blank).ok_or(Error::Limit)?;
    let mut row = engine.row(y as u32, cols, room, Some(&mut Links::default()))?;
    for cell in &mut row.cells {
        (cell.link_index, cell.style.protected) = (None, false);
    }
    Ok(Arc::new(row))
}

impl Picture {
    fn read(engine: &mut Native, first: usize, size: Size, room: &mut usize) -> Result<Self> {
        let view = engine.view()?;
        let rows = (0..usize::from(size.rows))
            .map(|y| read_row(engine, first + y, size.cols, room))
            .collect::<Result<_>>()?;
        Ok(Self {
            size,
            rows,
            first: 0,
            cursor: Point {
                row: view.y.into(),
                col: view.x,
            },
            pen: engine.pen()?,
        })
    }

    fn bytes(&self) -> usize {
        self.rows.iter().map(|row| SHARED + row_bytes(row)).sum()
    }

    /// The rows that fit, with the cursor's among them.
    fn window(&self, size: Size) -> std::ops::Range<usize> {
        let height = usize::from(size.rows);
        let first = (self.cursor.row as usize + 1).saturating_sub(height);
        first..self.rows.len().min(first + height)
    }
}

impl Redraw {
    /// Leave history as it is above a blank screen.
    pub fn clear(&self, native: &mut Native) -> Result<()> {
        native.local(&self.clear);
        if let Some((taller, tail)) = &self.tail {
            // Only a row on the screen can be ended. Borrow the last one
            // above it, now that the cursor is at the bottom, and scroll it
            // back.
            native.resize(*taller, &mut Vec::new())?;
            native.local(tail);
        }
        // Neither cursor nor the scroll marker may hold a blank row that
        // the smaller grid has to drop.
        native.local(b"\x1b[H\x1b7");
        native.mark_row(0)?;
        native.pull_history(false)
    }

    /// Show the last screen at the new size.
    pub fn draw(&self, native: &mut Native) -> Result<()> {
        native.pull_history(true)?;
        native.local(&self.bytes);
        Ok(())
    }

    /// Where a cell of the last screen is shown now.
    pub fn locate(&self, p: Point) -> Option<Point> {
        let row = usize::try_from(p.row).ok()? + self.before;
        ((self.first..self.end).contains(&row) && p.col < self.cols).then(|| Point {
            row: (row - self.first) as i32,
            ..p
        })
    }
}

impl Terminal {
    /// Prepare to draw the screen again at another size. Rows move as in any
    /// other terminal when no peer draws them, or when the grid is so large
    /// that this takes more than one screen may, which no peer could draw.
    pub(crate) fn plan_redraw(&mut self, size: Size) -> Result<Option<Redraw>> {
        let Some(drawn) = &mut self.drawn else {
            return Ok(None);
        };
        let engine = self.native.as_mut().ok_or(Error::Closed)?;
        // Every drawing ends with a complete command on the primary screen.
        if self.screen.1 || self.osc.is_some() || !engine.ground() {
            return Err(Error::Native);
        }
        match drawn.plan(engine, self.screen.0, self.size, size) {
            Err(Error::Native) => Err(Error::Native),
            result => Ok(result.ok()),
        }
    }
}

impl Drawn {
    fn plan(
        &mut self,
        engine: &mut Native,
        history: usize,
        old: Size,
        new: Size,
    ) -> Result<Redraw> {
        // A size must always apply, so what it takes for a moment is bounded
        // here instead of being charged to the account that all screens share.
        let mut room = WORK_LIMIT;
        let mut last = match self.last.take() {
            Some((last, _)) => last,
            None => Picture::read(engine, history, old, &mut room)?,
        };
        let shown = last.window(new);
        let cols = usize::from(new.cols);
        let clear = output(&mut room, |out| {
            // Reflow depends on wrapping being enabled.
            out.write_all(b"\x1b[0m\x1b[?6l\x1b[?7h\x1b[r").unwrap();
            for y in 0..old.rows.into() {
                paint::locate(out, y, 0);
                out.write_all(b"\x1b[2K").unwrap();
            }
            Ok(())
        })?;
        let above = history
            .checked_sub(1)
            .map(|y| read_row(engine, y, old.cols, &mut room))
            .transpose()?;
        let tail = above
            .filter(|row| row.wrapped)
            .map(|row| {
                let taller = Size {
                    rows: old.rows.checked_add(1).ok_or(Error::Bounds)?,
                    ..old
                };
                let bytes = output(&mut room, |out| {
                    paint::locate(out, 0, 0);
                    out.write_all(b"\x1b[2K").unwrap();
                    let row = std::slice::from_ref(&row);
                    paint::redraw(out, row, old.cols.into(), false, |_| true)?;
                    out.write_all(b"\x1b[0m").unwrap();
                    paint::locate(out, old.rows.into(), 0);
                    out.write_all(b"\n").unwrap();
                    Ok(())
                })?;
                Ok((taller, bytes))
            })
            .transpose()?;
        let bytes = output(&mut room, |out| {
            // A wrap to a row that is not shown would join strangers.
            let joined = new.cols == last.size.cols;
            paint::redraw(out, &last.rows[shown.clone()], cols, joined, |_| true)?;
            let col = usize::from(last.cursor.col).min(cols - 1);
            paint::locate(out, last.cursor.row as usize - shown.start, col);
            write_pen(out, last.pen);
            Ok(())
        })?;
        let before = std::mem::replace(&mut last.first, shown.start);
        self.last = self.budget.spare(last.bytes()).map(|charge| (last, charge));
        Ok(Redraw {
            clear,
            tail,
            bytes,
            before,
            first: shown.start,
            end: shown.end,
            cols: new.cols,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        engine::{EngineUpdate, Mutation},
        replica::Controls,
    };

    /// What all screens may use together.
    const ALL: usize = 64 << 20;

    fn size(cols: u16, rows: u16) -> Size {
        Size {
            cols,
            rows,
            cell_width: 1,
            cell_height: 1,
        }
    }
    fn open(grid: Size, total: usize, budget: &Budget) -> Terminal {
        let mut t = Terminal::new(grid, total).unwrap();
        t.apply_mutation("s".into(), Mutation::PrimaryOnly(true))
            .unwrap();
        t.apply_mutation("s".into(), Mutation::Drawn(Some(budget.clone())))
            .unwrap();
        t
    }
    fn draw(t: &mut Terminal, text: &str) -> EngineUpdate {
        let feed = Mutation::Feed {
            bytes: text.into(),
            visible: false,
            visibility_epoch: 0,
        };
        t.apply_mutation("s".into(), feed).unwrap()
    }
    fn resize(t: &mut Terminal, size: Size, anchor: Option<Point>) -> Result<EngineUpdate> {
        t.apply_mutation("s".into(), Mutation::Resize { size, anchor })
    }
    fn rows(t: &mut Terminal, from: i32, to: i32) -> Vec<Row> {
        let mut out = Vec::new();
        for y in from..to {
            out.extend(t.read_rows(t.version(), y, 1).unwrap().rows);
        }
        out
    }
    fn screen(t: &mut Terminal) -> Vec<Row> {
        rows(t, 0, t.size.rows.into())
    }
    fn text(row: &Row) -> String {
        row.cells
            .iter()
            .filter(|c| !matches!(c.width, crate::Width::Tail | crate::Width::Padding))
            .map(|c| if c.text.is_empty() { " " } else { &c.text })
            .collect()
    }
    fn text_line(row: &Row) -> String {
        text(row) + "\n"
    }
    /// All lines above the screen. The last one must not run into it.
    fn past(t: &mut Terminal) -> String {
        let above = rows(t, -(t.history().unwrap() as i32), 0);
        let mut out = String::new();
        for row in &above {
            out += &text(row);
            if !row.wrapped {
                out.truncate(out.trim_end_matches(' ').len());
                out.push('\n');
            }
        }
        out
    }
    /// A cell above the screen, by the text from there on.
    fn below(t: &mut Terminal, p: Point) -> String {
        let row = &rows(t, p.row, p.row + 1)[0];
        let skipped: usize = row.cells[..p.col.into()]
            .iter()
            .filter(|c| !matches!(c.width, crate::Width::Tail))
            .map(|c| c.text.len().max(1))
            .sum();
        let whole = past(t);
        let above = rows(t, -(t.history().unwrap() as i32), p.row);
        let mut start = 0;
        for row in &above {
            let part = text(row);
            start += if row.wrapped {
                part.len()
            } else {
                part.trim_end().len() + 1
            };
        }
        whole[start + skipped..].into()
    }

    /// The peer keeps the top rows and draws the rest itself, whatever is
    /// below the cursor, so no other rule for a height applies.
    #[test]
    fn a_drawn_screen_hears_of_the_last_height_and_gets_no_rows_back() {
        let mut t = open(size(8, 6), 100, &Budget::default());
        (0..20).for_each(|n| drop(draw(&mut t, &format!("{n}\r\n"))));
        draw(&mut t, "> \r\nstatus\x1b[A");
        assert!(t.drops_blank_rows());
        let before = t.history().unwrap();
        for rows in [4, 3, 5, 6] {
            resize(&mut t, size(8, rows), None).unwrap();
            assert!(t.defers());
            assert_eq!(t.history().unwrap(), before);
        }
    }

    #[test]
    fn random_sizes_keep_every_line_above_the_screen() {
        let mut state = 11u32;
        let mut random = move |n: u32| {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            (state >> 16) % n
        };
        let budget = Budget::default();
        let (mut shared, mut evicted) = (0, 0);
        for round in 0..12 {
            let total = if round % 3 == 0 { 40 } else { 1500 };
            let mut t = open(size(30, 12), total, &budget);
            for step in 0..50 {
                for _ in 0..random(4) {
                    let line = match random(4) {
                        0 => format!("L{step} {}", "界x ".repeat(random(30) as usize)),
                        1 => String::new(),
                        _ => format!("L{step}"),
                    };
                    draw(&mut t, &format!("{line}\r\n"));
                }
                if random(3) == 0 {
                    // The cursor decides which rows a smaller screen shows.
                    let row = 1 + random(t.size.rows.into());
                    draw(&mut t, &format!("\x1b[{row}H\x1b7"));
                }
                let (cols, height) = (6 + random(40) as u16, 4 + random(16) as u16);
                let cols = if random(2) == 0 { t.size.cols } else { cols };
                if (cols, height) == (t.size.cols, t.size.rows) {
                    continue;
                }
                let last = screen(&mut t);
                let cursor = Controls::read(&mut t).unwrap().cursor.row as usize;
                let depth = t.history().unwrap() as i32;
                shared += usize::from(depth > 0 && rows(&mut t, -1, 0)[0].wrapped);
                let mut before = past(&mut t);
                if !before.is_empty() && !before.ends_with('\n') {
                    before.truncate(before.trim_end_matches(' ').len());
                    before.push('\n');
                }
                let anchor = (depth > 0)
                    .then(|| Point {
                        row: -1 - random(depth as u32) as i32,
                        col: 0,
                    })
                    .filter(|p| !rows(&mut t, p.row, p.row + 1)[0].cells[0].text.is_empty());
                let wanted = anchor.map(|p| below(&mut t, p));
                let old = t.size;
                let update = resize(&mut t, size(cols, height), anchor).unwrap();
                assert!(update.events.is_empty());

                let after = past(&mut t);
                if total > 1000 {
                    assert_eq!(after, before, "round {round} step {step}");
                } else {
                    let whole = after.ends_with(&before) || before.ends_with(&after);
                    assert!(whole, "round {round} step {step}: {before:?} -> {after:?}");
                    evicted += usize::from(after.len() < before.len());
                }
                match (wanted, update.anchor) {
                    (Some(wanted), Some(p)) => {
                        assert!(p.row < 0);
                        // A line that ran onto the screen now ends above it.
                        assert_eq!(below(&mut t, p).trim_end(), wanted.trim_end());
                    }
                    (Some(_), None) => assert!(total < 1000),
                    (None, p) => assert_eq!(p, None),
                }

                let top = (cursor + 1).saturating_sub(height.into());
                let kept = (last.len() - top).min(height.into());
                for (y, row) in screen(&mut t).iter().enumerate() {
                    let source = last.get(top + y).filter(|_| y < kept);
                    let joined = cols == old.cols && y + 1 < kept;
                    assert_eq!(row.wrapped, joined && source.unwrap().wrapped);
                    for (x, cell) in row.cells.iter().enumerate() {
                        use crate::Width::{Double, Padding, Single};
                        let expected = match source.and_then(|r| r.cells.get(x)) {
                            // Half a wide glyph does not fit, and a spacer
                            // means something only before its continuation.
                            Some(c) if c.width == Double && x + 1 == cols.into() => (Single, ""),
                            Some(c) if c.width == Padding && !row.wrapped => (Single, ""),
                            Some(c) => (c.width, c.text.as_str()),
                            None => (Single, ""),
                        };
                        let shown = (cell.width, cell.text.as_str());
                        assert_eq!(shown, expected, "round {round} step {step} {y},{x}");
                    }
                }

                // The peer keeps its own choice of rows and draws them all.
                let full: String = (1..=height)
                    .map(|y| format!("\x1b[{y}H\x1b[2KP{step}.{y}"))
                    .collect();
                draw(&mut t, &full);
                assert_eq!(past(&mut t), after);
            }
        }
        assert!(shared > 20 && evicted > 10, "{shared} {evicted}");
        assert_eq!(budget.used(), 0);
    }

    #[test]
    fn the_edge_between_history_and_screen_stays_where_it_was() {
        let budget = Budget::default();
        let start = |line: &str, total| {
            let mut t = open(size(4, 3), total, &budget);
            draw(&mut t, line);
            t
        };
        let search = |t: &Terminal, s: &str| t.search(t.version(), s).unwrap().len();
        // A full last row, or one that ends in a spacer, gains no blank row.
        let mut t = start("A\r\nBCD界JKLM\r\n", 100);
        resize(&mut t, size(3, 2), None).unwrap();
        assert_eq!((past(&mut t).as_str(), t.history()), ("A\nBCD\n", Ok(2)));

        let long = "A\r\nBCDEFGHIJKLM\r\n";
        let mut t = start(long, 100);
        let first = Some(Point { row: -2, col: 0 });
        assert_eq!(resize(&mut t, size(6, 2), first).unwrap().anchor, first);
        assert_eq!(past(&mut t), "A\nBCDE\n");

        // What is written is measured to its last byte beforehand.
        let mut t = start(long, 100);
        let plan = t.plan_redraw(size(6, 2)).unwrap().unwrap();
        for bytes in [&plan.bytes, &plan.clear, &plan.tail.as_ref().unwrap().1] {
            assert_eq!(bytes.capacity(), bytes.len());
        }
        drop(plan);

        // A full history gives up exactly its oldest rows to a taller screen.
        for (row, kept) in [(-6, true), (-7, false)] {
            let mut t = open(size(8, 4), 12, &budget);
            let all: String = (10..30).map(|i| format!("L{i}\r\n")).collect();
            draw(&mut t, &all);
            assert_eq!(past(&mut t), "L19\nL20\nL21\nL22\nL23\nL24\nL25\nL26\n");
            let anchor = Some(Point { row, col: 1 });
            let update = resize(&mut t, size(8, 6), anchor).unwrap();
            assert_eq!(past(&mut t), "L21\nL22\nL23\nL24\nL25\nL26\n");
            assert_eq!(update.anchor, anchor.filter(|_| kept));
        }

        // Wraps survive only between rows that are both still shown.
        let mut t = start(long, 100);
        resize(&mut t, size(4, 4), None).unwrap();
        assert_eq!(search(&t, "FGHIJKLM"), 1);
        assert_eq!(search(&t, "BCDEFGHI"), 0);
        let mut t = start(long, 100);
        resize(&mut t, size(4, 2), None).unwrap();
        assert_eq!((search(&t, "JKLM"), search(&t, "BCDEJKLM")), (1, 0));

        // Neither the scroll marker nor an anchor on the screen may turn the
        // blank rows below into history.
        let mut t = open(size(4, 5), 5, &budget);
        draw(&mut t, "A");
        let bottom = Some(Point { row: 4, col: 0 });
        assert_eq!(resize(&mut t, size(4, 2), bottom).unwrap().anchor, None);
        assert_eq!(t.history(), Ok(0));
        // One that is still shown moves with its row, also a second time.
        let mut t = start("A\r\nB\r\nC", 100);
        let c = Some(Point { row: 2, col: 0 });
        let c = resize(&mut t, size(4, 2), c).unwrap().anchor;
        assert_eq!(c, Some(Point { row: 1, col: 0 }));
        let c = resize(&mut t, size(5, 3), c).unwrap().anchor;
        assert_eq!(c, Some(Point { row: 2, col: 0 }));
        // So does the place that the host reads.
        let mut t = start("A\r\nB\r\nC", 100);
        let c = crate::engine::Place {
            position: 2,
            ..Default::default()
        };
        t.read_from(Some(c)).unwrap();
        for (grid, row) in [(size(4, 2), 1), (size(5, 3), 2)] {
            resize(&mut t, grid, None).unwrap();
            assert_eq!(t.reading().map(|r| r.row), Some(row));
        }
    }

    #[test]
    fn a_silent_peer_leaves_the_last_screen_and_a_refusal_changes_nothing() {
        let budget = Budget::default();
        let mut t = open(size(8, 6), 40, &budget);
        for i in 0..9 {
            draw(&mut t, &format!("row {i}\r\n"));
        }
        let drawn = draw(
            &mut t,
            "\x1b[?1002;1006h\x1b[1;31mlong界line that wraps\x1b[2;1H",
        );
        let (shown, above) = (screen(&mut t), past(&mut t));
        let pen = Controls::read(&mut t).unwrap().pen;
        for grid in [(8, 3), (5, 3), (20, 9), (8, 2), (8, 6)] {
            let update = resize(&mut t, size(grid.0, grid.1), None).unwrap();
            // Queued input keeps its meaning, and nothing is reported.
            assert!(update.events.is_empty());
            assert_eq!(update.input_generation, drawn.input_generation);
            assert_eq!(update.encoding_revision, drawn.encoding_revision);
            assert_eq!(past(&mut t), above);
        }
        assert_eq!(screen(&mut t), shown);
        let now = Controls::read(&mut t).unwrap();
        assert_eq!((now.cursor, now.pen), (Point { row: 1, col: 0 }, pen));

        // A local reset outlives the picture taken before it.
        resize(&mut t, size(8, 3), None).unwrap();
        t.apply_mutation("s".into(), Mutation::Reset).unwrap();
        resize(&mut t, size(8, 6), None).unwrap();
        assert_eq!(screen(&mut t), shown);
        let now = Controls::read(&mut t).unwrap();
        assert_eq!((now.pen, now.mouse), (PLAIN, 0));

        draw(&mut t, "\x1b[Hfresh");
        assert_eq!(budget.used(), 0);
        let (shown, depth) = (screen(&mut t), t.history().unwrap());
        for grid in [size(8, 41), size(1, 6)] {
            assert_eq!(resize(&mut t, grid, None).unwrap_err(), Error::Bounds);
            assert_eq!((t.size, t.history()), (size(8, 6), Ok(depth)));
            assert_eq!(screen(&mut t), shown);
        }
        // Without room for a copy, only what the smaller screen shows is left.
        let others = budget.reserve(ALL / 2).unwrap();
        let depth = t.history().unwrap();
        resize(&mut t, size(8, 3), None).unwrap();
        resize(&mut t, size(8, 6), None).unwrap();
        assert_eq!((budget.used(), t.history()), (ALL / 2, Ok(depth)));
        let now = screen(&mut t);
        assert_eq!(now[..3], shown[..3]);
        assert!(now[3..].iter().all(|row| text(row).trim_end().is_empty()));
        drop(others);
        resize(&mut t, size(8, 3), None).unwrap();
        assert!(budget.used() > 0);

        // With the peer gone, rows move between the screen and history again.
        t.apply_mutation("s".into(), Mutation::Drawn(None)).unwrap();
        assert_eq!(budget.used(), 0);
        let before = t.history().unwrap();
        resize(&mut t, size(8, 2), None).unwrap();
        assert_eq!(t.history(), Ok(before + 1));
    }

    /// A peer that prints numbered lines and answers a size as described above.
    struct Peer {
        rows: Vec<u32>,
        y: usize,
        printed: u32,
    }
    impl Peer {
        fn print(&mut self) -> String {
            self.printed += 1;
            self.rows[self.y] = self.printed;
            if self.y + 1 == self.rows.len() {
                self.rows.rotate_left(1);
                self.rows[self.y] = 0;
            } else {
                self.y += 1;
            }
            format!("{}\r\n", self.printed)
        }
        fn answer(&mut self, rows: u16) -> String {
            self.rows.resize(rows.into(), 0);
            self.y = self.y.min(self.rows.len() - 1);
            let mut out = String::new();
            for (y, n) in self.rows.iter().enumerate() {
                out += &format!("\x1b[{}H\x1b[2K", y + 1);
                if *n > 0 {
                    out += &n.to_string();
                }
            }
            out + &format!("\x1b[{}H", self.y + 1)
        }
    }

    #[test]
    fn history_is_the_same_however_much_room_there_is() {
        let mut state = 7u32;
        let mut random = move |n: u32| {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            (state >> 16) % n
        };
        let (mut kept, mut lost) = (0, 0);
        for run in 0..60 {
            let (ample, budget) = (Budget::default(), Budget::default());
            let mut t = [&ample, &budget].map(|b| open(size(20, 24), 2000, b));
            let mut peer = Peer {
                rows: vec![0; 24],
                y: 0,
                printed: 0,
            };
            let mut answered = true;
            for step in 0..15 {
                let rows = t[0].size.rows;
                let text = match random(5) {
                    // The peer draws only for the size it has been told.
                    0 if answered => (0..random(8)).map(|_| peer.print()).collect(),
                    _ if step == 0 => (0..60).map(|_| peer.print()).collect(),
                    0..3 if step < 14 => {
                        let next = size(20, [24, 14, 10, 18][random(4) as usize]);
                        if next.rows == rows {
                            continue;
                        }
                        let used = [ALL / 2, 0][random(2) as usize];
                        let others = budget.reserve(used).unwrap();
                        for t in &mut t {
                            resize(t, next, None).unwrap();
                        }
                        // Only the copy depends on the room, and leaves half.
                        assert_eq!(budget.used() > used, used == 0);
                        *(if used == 0 { &mut kept } else { &mut lost }) += 1;
                        drop(others);
                        answered = false;
                        String::new()
                    }
                    _ => {
                        answered = true;
                        peer.answer(rows)
                    }
                };
                t.iter_mut().for_each(|t| drop(draw(t, &text)));
                let above = past(&mut t[0]);
                assert_eq!(past(&mut t[1]), above, "run {run} step {step}");
                if answered {
                    assert!(screen(&mut t[0]) == screen(&mut t[1]));
                }
                for t in &mut t {
                    let all = past(t) + &screen(t).iter().map(text_line).collect::<String>();
                    let lines: Vec<u32> =
                        all.split_whitespace().map(|n| n.parse().unwrap()).collect();
                    assert!(lines.is_sorted_by(|a, b| a < b), "run {run} step {step}");
                }
            }
        }
        assert!(kept > 50 && lost > 50, "{kept} {lost}");
    }

    #[test]
    fn an_engine_lost_halfway_takes_every_copy_with_it() {
        let budget = Budget::default();
        for earlier in [false, true] {
            // Without an earlier change, the first one borrows a row.
            let mut t = open(size(4, 3), 100, &budget);
            draw(&mut t, "A\r\nBCDEFGHIJKLM\r\n");
            if earlier {
                resize(&mut t, size(4, 2), None).unwrap();
                assert!(budget.used() > 0);
            }
            crate::native::FAIL_RESIZE.set(true);
            assert_eq!(resize(&mut t, size(4, 4), None).unwrap_err(), Error::Native);
            assert!(!crate::native::FAIL_RESIZE.get());
            assert_eq!(t.history(), Err(Error::Closed));
            assert_eq!(budget.used(), 0);
        }
    }
}
