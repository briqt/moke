// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Isolated, history-free terminal for screen deltas. Encoded checkpoints
//! never leave this process. They are produced and consumed by the same
//! runtime and cannot be constructed from external bytes.

use crate::{
    Cell, Effect, Error, Native, Point, Result, Row, Size, Style, Terminal, engine::input,
};
use std::{
    hash::{DefaultHasher, Hash, Hasher},
    io::Write,
    sync::Arc,
};

mod drawn;
pub(crate) use drawn::Drawn;
mod paint;
pub use paint::Scroll;

pub const WORK_LIMIT: usize = 8 << 20;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Controls {
    pub cursor: Point,
    pub pending: bool,
    pub visible: bool,
    pub pen: Style,
    pub mouse: u16,
    pub encoding: u16,
    pub focus: bool,
    pub paste: bool,
    pub reverse: bool,
    pub application_cursor: bool,
    pub keypad: bool,
}

impl Controls {
    fn read(t: &mut Terminal) -> Result<Self> {
        let native = t.native.as_mut().ok_or(Error::Closed)?;
        let bits = native.input_state();
        let view = native.view()?;
        let cursor = Point {
            row: view.y.into(),
            col: view.x,
        };
        Ok(Self {
            cursor,
            pending: view.pending != 0,
            visible: bits & 64 != 0,
            pen: native.pen()?,
            mouse: input::mouse(bits),
            encoding: input::format_id(bits),
            focus: bits & 4 != 0,
            paste: bits & 16 != 0,
            reverse: bits & 32 != 0,
            application_cursor: bits & 1 != 0,
            keypad: bits & 2 != 0,
        })
    }

    /// Restore effective modes, independent of the prior mouse mode bits.
    pub fn modes(&self, out: &mut Vec<u8>) {
        self.write_modes(None, out);
    }

    /// Write every mode, or only those that `before` has otherwise. The mouse
    /// goes off before it changes, which ends a gesture that is under way.
    fn write_modes(&self, before: Option<&Self>, out: &mut impl Write) {
        let modes = |c: &Self| {
            [
                (1, c.application_cursor),
                (66, c.keypad),
                (1004, c.focus),
                (2004, c.paste),
                (5, c.reverse),
                (25, c.visible),
            ]
        };
        let old = before.map(modes);
        for (i, (id, enabled)) in modes(self).into_iter().enumerate() {
            if old.is_none_or(|old| old[i].1 != enabled) {
                write!(out, "\x1b[?{id}{}", if enabled { 'h' } else { 'l' }).unwrap();
            }
        }
        if before.is_some_and(|b| (b.mouse, b.encoding) == (self.mouse, self.encoding)) {
            return;
        }
        out.write_all(b"\x1b[?9;1000;1002;1003;1005;1006;1015;1016l")
            .unwrap();
        for id in [self.mouse, self.encoding] {
            if id != 0 {
                write!(out, "\x1b[?{id}h").unwrap();
            }
        }
    }
}

/// Emit a complete pen without relying on the terminal's previous attributes.
pub fn rendition(out: &mut Vec<u8>, style: Style) {
    write_pen(out, style);
}

fn write_pen(out: &mut impl Write, style: Style) {
    out.write_all(b"\x1b[0").unwrap();
    for (i, id) in [1, 3, 2, 5, 7, 8, 9, 53].into_iter().enumerate() {
        if style.flags & (1 << i) != 0 {
            write!(out, ";{id}").unwrap();
        }
    }
    let underline = (style.flags >> 8) & 7;
    if underline != 0 {
        write!(out, ";4:{underline}").unwrap();
    }
    // RGB components count as separate parameters. Group all attributes
    // under one reset and emit the three colors separately.
    out.write_all(b"m").unwrap();
    for (id, color) in [(38, style.fg), (48, style.bg), (58, style.underline)] {
        if color < 0 {
            continue;
        }
        if color <= 255 {
            write!(out, "\x1b[{id};5;{color}m").unwrap();
        } else {
            write!(
                out,
                "\x1b[{id};2;{};{};{}m",
                (color >> 16) & 255,
                (color >> 8) & 255,
                color & 255
            )
            .unwrap();
        }
    }
}

#[derive(Clone, Default, Debug, PartialEq, Eq)]
pub struct Signals {
    pub title: Option<Arc<str>>,
    pub bells: u64,
    // Equality hint only. Checkpoints never retain clipboard plaintext.
    pub clipboard: Option<u64>,
}

pub struct Checkpoint {
    encoded: Box<[u8]>,
    size: Size,
    controls: Controls,
    signals: Signals,
    rows: Box<[Arc<Row>]>,
}

impl Checkpoint {
    pub fn size(&self) -> Size {
        self.size
    }
    pub fn controls(&self) -> Controls {
        self.controls
    }
    pub fn signals(&self) -> &Signals {
        &self.signals
    }
    pub fn rows(&self) -> &[Arc<Row>] {
        &self.rows
    }

    /// Excludes shared rows, which the owner charges by identity.
    pub fn private_bytes(&self) -> usize {
        size_of::<Self>()
            + self.encoded.len()
            + size_of_val(&*self.rows)
            + self.signals.title.as_ref().map_or(0, |s| s.len())
    }

    pub fn restore(&self) -> Result<Replica> {
        let term = Terminal::from_native(
            self.size,
            self.size.rows.into(),
            Native::restore(&self.encoded)?,
        )?;
        if term.screen != (0, false) {
            return Err(Error::Native);
        }
        Ok(Replica {
            missed: 0,
            term,
            signals: self.signals.clone(),
        })
    }
}

pub fn row_bytes(row: &Row) -> usize {
    size_of::<Row>()
        + row.cells.capacity() * size_of::<Cell>()
        + row.cells.iter().map(|c| c.text.capacity()).sum::<usize>()
}

pub struct Replica {
    pub(super) missed: u64,
    term: Terminal,
    signals: Signals,
}

impl Replica {
    pub fn new(cols: u16, rows: u16) -> Result<Self> {
        let size = Size {
            cols,
            rows,
            cell_width: 1,
            cell_height: 1,
        };
        size.validate()?;
        if usize::from(cols) * usize::from(rows) * size_of::<Cell>() > WORK_LIMIT {
            return Err(Error::Limit);
        }
        let mut term = Terminal::new(size, rows.into())?;
        term.primary_only(true)?;
        Ok(Self {
            missed: 0,
            term,
            signals: Signals::default(),
        })
    }

    pub fn size(&self) -> Size {
        self.term.size
    }
    pub fn shift(&self) -> u64 {
        self.term.shift
    }

    /// The peer redraws the entire grid on a size change but need not
    /// repeat unchanged modes, title or side effects. Never resize a fixed
    /// row budget in place, which could create history or reject growth.
    pub fn rebuild(&mut self, cols: u16, rows: u16) -> Result<()> {
        if self.term.osc.is_some() || !self.term.engine()?.ground() {
            return Err(Error::Unavailable);
        }
        let mut fresh = Self::new(cols, rows)?;
        let controls = Controls::read(&mut self.term)?;
        let mut setup = Vec::new();
        controls.modes(&mut setup);
        rendition(&mut setup, controls.pen);
        fresh.term.feed(&setup)?;
        fresh.signals = self.signals.clone();
        fresh.missed = self.missed;
        *self = fresh;
        Ok(())
    }

    /// Only the owner may offer the returned payload for delivery. Its
    /// visibility authorization is independent from decoding the value.
    pub fn draw(&mut self, bytes: &[u8]) -> Result<Option<String>> {
        let mut clipboard = None;
        for part in bytes.chunks(4096) {
            let mut report = crate::osc::ClipboardReport::default();
            for event in self.term.feed_observed(part, true, &mut report)?.events {
                match event.effect {
                    Effect::Bell => self.signals.bells = self.signals.bells.saturating_add(1),
                    Effect::Title(value) => self.signals.title = Some(value.into()),
                    Effect::Clipboard(value) => {
                        let mut h = DefaultHasher::new();
                        value.hash(&mut h);
                        self.signals.clipboard = Some(h.finish());
                        clipboard = Some(value);
                    }
                    _ => {}
                }
            }
            if report.cleared {
                self.signals.clipboard = None;
                clipboard = None;
            }
            self.missed = self.missed.saturating_add(report.missed);
        }
        Ok(clipboard)
    }

    /// Freeze only at complete drawing boundaries. Reuse verified equal
    /// rows, including the last column's wide-character padding and wrap.
    pub fn freeze(&mut self, base: Option<&Checkpoint>) -> Result<Checkpoint> {
        self.freeze_with_limit(base, WORK_LIMIT)
    }

    fn freeze_with_limit(&mut self, base: Option<&Checkpoint>, limit: usize) -> Result<Checkpoint> {
        if self.term.osc.is_some() || self.term.screen != (0, false) {
            return Err(Error::Unavailable);
        }
        let size = self.term.size;
        let controls = Controls::read(&mut self.term)?;
        // Read a row at a time: precharge the row table, cells and
        // control blocks before materializing them. visit_row deducts
        // four bytes per scalar before the text allocation below.
        let height = usize::from(size.rows);
        let cols = usize::from(size.cols);
        let fixed = height
            * (size_of::<Arc<Row>>()
                + size_of::<Row>()
                + 2 * size_of::<usize>()
                + cols * size_of::<Cell>());
        let available = limit.checked_sub(fixed).ok_or(Error::Limit)?;
        let encoded = self
            .term
            .native
            .as_mut()
            .ok_or(Error::Closed)?
            .checkpoint(available)?;
        let mut remaining = available.checked_sub(encoded.len()).ok_or(Error::Limit)?;
        let mut rows = Vec::with_capacity(height);
        let engine = self.term.engine()?;
        let mut links = crate::native::Links::default();
        for y in 0..height {
            let mut cells = Vec::with_capacity(cols);
            let wrapped = engine.visit_row(
                y as u32,
                size.cols,
                &mut remaining,
                Some(&mut links),
                |col, width, style, link_index, chars| {
                    if link_index.is_some() || style.protected {
                        return Err(Error::Unavailable);
                    }
                    if width == crate::Width::Padding
                        && (usize::from(col) + 1 != cols || y + 1 == height)
                    {
                        return Err(Error::Unavailable);
                    }
                    let mut text = String::with_capacity(size_of_val(chars));
                    for &ch in chars {
                        let c = char::from_u32(ch).ok_or(Error::Native)?;
                        if c.is_control() {
                            return Err(Error::Unavailable);
                        }
                        text.push(c);
                    }
                    cells.push(Cell {
                        col,
                        width,
                        style,
                        link_index,
                        text,
                    });
                    Ok(())
                },
            )?;
            if !wrapped && cells[cols - 1].width == crate::Width::Padding {
                return Err(Error::Unavailable);
            }
            let row = Row::new(wrapped, cells);
            let shared = base
                .and_then(|old| old.rows.get(y))
                .filter(|r| r.as_ref() == &row);
            rows.push(shared.cloned().unwrap_or_else(|| Arc::new(row)));
        }
        Ok(Checkpoint {
            encoded,
            size,
            controls,
            signals: self.signals.clone(),
            rows: rows.into_boxed_slice(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::engine::VtInput;

    fn compare(a: &mut Replica, b: &mut Replica) {
        let left = a.freeze(None).unwrap();
        let right = b.freeze(None).unwrap();
        assert_eq!(left.controls(), right.controls());
        assert_eq!(left.rows(), right.rows());
        assert_eq!(left.signals(), right.signals());
        for key in [
            VtInput::Paste { text: "漢".into() },
            VtInput::Mouse {
                button: 0,
                x: 2,
                y: 1,
                pressed: true,
            },
            VtInput::Physical {
                key: "UP".into(),
                modifiers: 0,
            },
        ] {
            let encode = |r: &Replica| {
                r.term
                    .encode_input(
                        r.term.engine().unwrap().frame_revisions()[1] as i64,
                        key.clone(),
                    )
                    .unwrap()
            };
            assert_eq!(encode(a), encode(b));
        }
    }

    #[test]
    fn restoring_then_applying_a_delta_matches_continuous_input() {
        let mut a = Replica::new(8, 4).unwrap();
        a.draw(b"\x1b]2;stage\x07\x07\x1b[?1;1002;1015;1004;2004;5h\x1b[?25l")
            .unwrap();
        a.draw(
            "\x1b[48;5;53m\x1b[2J\x1b[1;8H界e\u{301}\x1b[3;1H12345678\x1b[1;38;2;17;29;48m"
                .as_bytes(),
        )
        .unwrap();
        let snapshot = a.freeze(None).unwrap();
        assert!(snapshot.controls().pending);
        assert_eq!(snapshot.controls().mouse, 1002);
        assert_eq!(snapshot.controls().encoding, 1015);
        assert_eq!(snapshot.rows()[0].cells[7].width, crate::Width::Padding);
        let mut b = snapshot.restore().unwrap();
        compare(&mut a, &mut b);
        for delta in [
            b"x\x1b[K".as_slice(),
            b"\x1b[1;8Hz\x1b[?1006h\x1b[?25h",
            b"\r\nnext\x1b[2;1H\x1b[K\x1b]2;after\x07",
        ] {
            a.draw(delta).unwrap();
            b.draw(delta).unwrap();
            compare(&mut a, &mut b);
        }
        assert_eq!(snapshot.signals().title.as_deref(), Some("stage"));
        assert_eq!(b.signals.title.as_deref(), Some("after"));
        assert_eq!(snapshot.signals().bells, 1);
    }

    #[test]
    fn grid_rebuild_preserves_unreported_state_and_never_enables_history() {
        let mut t = Replica::new(80, 24).unwrap();
        assert_eq!(
            t.draw(b"\x1b]2;title\x07\x1b]52;c;YQ==\x07\x1b[?5;2004;1003;1006h")
                .unwrap()
                .as_deref(),
            Some("a")
        );
        let initial = t.freeze(None).unwrap();
        for rows in [40, 24, 300] {
            t.rebuild(80, rows).unwrap();
            t.draw(&b"line\r\n".repeat(rows as usize + 2)).unwrap();
            let state = t.freeze(None).unwrap();
            assert_eq!(state.rows().len(), usize::from(rows));
            assert_eq!(state.signals(), initial.signals());
            assert!(state.controls().reverse && state.controls().paste);
            assert_eq!(state.controls().mouse, 1003);
            assert_eq!(t.term.history(), Ok(0));
            let mut restored = state.restore().unwrap();
            restored.draw(b"\r\nend").unwrap();
            assert_eq!(restored.term.history(), Ok(0));
        }
        let before = t.freeze(None).unwrap();
        t.draw(b"\x1b[2").unwrap();
        assert!(t.freeze(None).is_err());
        let mut good = before.restore().unwrap();
        good.draw(b"\x1b]52;c;YQ").unwrap();
        assert!(good.freeze(None).is_err());
    }
}

mod surface;
pub use surface::{
    Budget, Confirmation, Delivery, Gap, Layout, Operation, Paint, Reconstruction, Surface, Title,
};
