// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Single-owner terminal. No borrowed native view crosses the public boundary.

pub mod engine;
mod height;
mod native;
mod osc;
pub use osc::MAX_CLIPBOARD;
mod packed;
pub mod replica;
mod reply;
pub mod status;
mod text;
use engine::{Lifecycle, Signal};
use native::Native;
use osc::Osc;
pub use text::Span;

#[derive(Debug, PartialEq, Eq)]
pub enum Error {
    Closed,
    Stale,
    Bounds,
    Limit,
    FrameBusy,
    Native,
    Unavailable,
}
pub type Result<T> = std::result::Result<T, Error>;
pub type Palette = [[u8; 3]; 259];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Size {
    pub cols: u16,
    pub rows: u16,
    pub cell_width: u16,
    pub cell_height: u16,
}
impl Size {
    fn normalized(mut self) -> Self {
        if self.cell_width == 0 && self.cell_height == 0 {
            self.cell_width = 1;
            self.cell_height = 1
        }
        self
    }
    fn validate(self) -> Result<()> {
        if self.cols < 2
            || self.rows < 2
            || self.cell_width == 0
            || self.cell_height == 0
            || usize::from(self.cols) * usize::from(self.rows) > 1_048_576
        {
            Err(Error::Bounds)
        } else {
            Ok(())
        }
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Point {
    pub row: i32,
    pub col: u16,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Effect {
    Reply(Vec<u8>),
    Bell,
    Title(String),
    Directory(String),
    Notification(Option<String>, String),
    Clipboard(String),
    Reset,
}
#[derive(Debug)]
pub struct Event {
    pub sequence: u64,
    pub directory_row: Option<i32>,
    pub effect: Effect,
}
#[derive(Debug)]
pub struct Change {
    pub version: u64,
    pub events: Vec<Event>,
    stream: Vec<engine::EngineEvent>,
    programs: Vec<status::ProgramSignal>,
    pub anchor: Option<Point>,
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum Width {
    Single,
    Double,
    Tail,
    Padding,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Style {
    /// -1 means default, 0..255 denotes a palette entry, bit 24 marks explicit RGB.
    pub fg: i32,
    pub bg: i32,
    pub underline: i32,
    /// Bold, italic, faint, blink, inverse, invisible, strike, overline; underline in bits 8..10.
    pub flags: u16,
    pub protected: bool,
}
#[derive(Debug, PartialEq, Eq)]
pub struct Cell {
    pub col: u16,
    pub text: String,
    pub width: Width,
    pub style: Style,
    /// Index into the owning frame link table.
    pub link_index: Option<usize>,
}
#[derive(Debug)]
pub struct Row {
    pub wrapped: bool,
    /// `replica::row_bytes` when the row was read. Shared rows never change,
    /// and they are counted far more often than they are read.
    bytes: u32,
    pub cells: Vec<Cell>,
}
// The size has room beside the flag, so that every row takes what it did.
const _: () = assert!(size_of::<Row>() == size_of::<(bool, Vec<Cell>)>());

impl Row {
    fn new(wrapped: bool, cells: Vec<Cell>) -> Self {
        let mut row = Self {
            wrapped,
            bytes: 0,
            cells,
        };
        row.bytes = replica::row_bytes(&row) as u32;
        row
    }
}

impl PartialEq for Row {
    fn eq(&self, other: &Self) -> bool {
        (self.wrapped, &self.cells) == (other.wrapped, &other.cells)
    }
}
impl Eq for Row {}
#[derive(Debug)]
pub struct Modes {
    pub cursor_keys: bool,
    pub keypad: bool,
    pub mouse: bool,
    pub button_motion: bool,
    pub any_motion: bool,
    pub sgr: bool,
    pub alternate_scroll: bool,
    pub paste: bool,
    pub cluster: bool,
    pub reverse: bool,
    pub keyboard: u8,
}
#[derive(Debug)]
pub struct Frame {
    pub version: u64,
    pub epoch: u64,
    pub alternate: bool,
    pub history: usize,
    pub shift: u64,
    pub size: Size,
    pub cursor: Point,
    pub visible: bool,
    pub pending_wrap: bool,
    /// Bar, block, underline, hollow block.
    pub shape: u8,
    pub colors: Palette,
    pub modes: Modes,
    pub first: i32,
    pub rows: Vec<Row>,
    pub links: Vec<Vec<u8>>,
}

pub struct Terminal {
    native: Option<Native>,
    // Raw depth and active screen at the last successful mutation.
    screen: (usize, bool),
    size: Size,
    total: usize,
    version: u64,
    sequence: u64,
    life: Lifecycle,
    colors: Palette,
    epoch: u64,
    shift: u64,
    osc: Option<Osc>,
    hidden_escape: bool,
    exported: Option<packed::Baseline>,
    frames: engine::Frames,
    drawn: Option<replica::Drawn>,
    height: height::Height,
}

// A line limit is enforced by removing a whole page. Bound the number
// of rows in a standard page by its grid plus alignment slack. The pinned
// layout has 215 x 215 cells, one 8-byte header per row and three alignment
// points of at most 16 KiB. Extra metadata only reduces the rows that fit.
// Very wide grids fall back to the original page height.
fn native_limit(size: Size, total: usize) -> usize {
    let history = total - usize::from(size.rows);
    if history == 0 {
        return 0;
    }
    const SIDE: usize = 215;
    const GRID_BYTES: usize = SIDE * (SIDE + 1) * 8 + 3 * 16_384;
    let page = GRID_BYTES / (8 * (usize::from(size.cols) + 1));
    history + page.max(SIDE)
}

impl Terminal {
    /// The total row budget includes the visible primary screen.
    pub fn new(size: Size, total: usize) -> Result<Self> {
        let size = size.normalized();
        size.validate()?;
        if total > 50_000 || total < usize::from(size.rows) {
            return Err(Error::Bounds);
        }
        Self::from_native(size, total, Native::new(size, native_limit(size, total))?)
    }

    fn from_native(size: Size, total: usize, mut engine: Native) -> Result<Self> {
        Ok(Self {
            screen: engine.screen()?,
            colors: engine.view()?.colors,
            life: Lifecycle::default(),
            native: Some(engine),
            size,
            total,
            version: 0,
            sequence: 0,
            epoch: 0,
            shift: 0,
            osc: None,
            hidden_escape: false,
            exported: None,
            frames: engine::Frames::default(),
            drawn: None,
            height: Default::default(),
        })
    }

    fn engine(&self) -> Result<&Native> {
        self.native.as_ref().ok_or(Error::Closed)
    }
    pub fn version(&self) -> u64 {
        self.version
    }
    pub fn close(&mut self) -> Result<()> {
        self.native.take();
        self.osc = None;
        self.drawn = None;
        self.frames = engine::Frames::default();
        self.exported = None;
        Ok(())
    }
    fn check(&self, version: u64) -> Result<()> {
        self.engine()?;
        if version != self.version {
            return Err(Error::Stale);
        }
        Ok(())
    }
    pub fn set_palette(&mut self, colors: Palette) -> Result<Change> {
        self.check_writer()?;
        let mut native = self.native.take().ok_or(Error::Closed)?;
        native.set_palette(&colors)?;
        let current = native.view()?.colors;
        self.native = Some(native);
        self.frames.redraw();
        self.change(vec![Signal::Colors(Box::new(current))], None)
    }
    pub fn reset(&mut self) -> Result<Change> {
        self.check_writer()?;
        let mut native = self.native.take().ok_or(Error::Closed)?;
        // The local reset preserves the active grid and cursor. Cancel the
        // partial sequence, issue DECSTR, then clear modes it leaves intact.
        let mut effects = Vec::new();
        if !self.screen.1 {
            native.reading = None;
        }
        native.local_reset(
            b"\x18\x1b[!p\x1b[?5;9;1000;1002;1003;1004;1005;1006;1007;1015;1016;2004;2026;2027l\
              \x1b]8;;\x1b\\\x1b]110\x07\x1b]111\x07\x1b]112\x07",
            &mut effects,
        );
        self.screen = native.screen()?;
        self.life.generation[self.screen.1 as usize] += 1;
        self.native = Some(native);
        if let Some(drawn) = &mut self.drawn {
            drawn.reset();
        }
        self.osc = None;
        self.hidden_escape = false;
        self.epoch += 1;
        self.frames.changed(
            self.epoch,
            self.shift,
            self.depth(self.screen.0, self.screen.1),
        );
        self.change(effects, None)
    }
    pub fn primary_only(&mut self, enabled: bool) -> Result<()> {
        self.check_writer()?;
        self.native
            .as_mut()
            .ok_or(Error::Closed)?
            .primary_only(enabled);
        Ok(())
    }
    /// While a budget is given, a peer without history draws the screen, and
    /// draws it again after every change of size.
    fn set_drawn(&mut self, budget: Option<replica::Budget>) -> Result<()> {
        self.check_writer()?;
        self.drawn = budget.map(replica::Drawn::new);
        Ok(())
    }
    pub fn feed(&mut self, bytes: &[u8]) -> Result<Change> {
        self.feed_with_visibility(bytes, false)
    }

    /// Clipboard requests require visibility throughout the frame. The host
    /// must check foreground ownership again when applying the event.
    pub fn feed_with_visibility(&mut self, bytes: &[u8], visible: bool) -> Result<Change> {
        self.feed_observed(bytes, visible, &mut osc::ClipboardReport::default())
    }

    fn feed_observed(
        &mut self,
        mut bytes: &[u8],
        visible: bool,
        report: &mut osc::ClipboardReport,
    ) -> Result<Change> {
        self.check_writer()?;
        if !bytes.is_empty() {
            self.height.heard(self.screen.1);
        }
        let (all, mut primary, shift) = (bytes, !self.screen.1, self.shift);
        let mut native = self.native.take().ok_or(Error::Closed)?;
        if self.height.blank.is_some() {
            self.ended(&mut native, false)?;
        }
        if !bytes.is_empty()
            && let Some(drawn) = &mut self.drawn
        {
            drawn.replaced();
        }
        let layout = native.frame_revisions()[2];
        let mut effects = Vec::new();
        let mut reports = Vec::new();
        while !bytes.is_empty() {
            let start = effects.len();
            if let Some(osc) = self.osc.as_mut() {
                if osc.consume(&mut bytes, visible, &mut native, &mut effects, report) {
                    self.osc = None;
                    if matches!(effects.get(start), Some(Signal::Host(Effect::Directory(_)))) {
                        let view = native.view()?;
                        let alternate = self.screen.1;
                        let Some(Signal::Host(Effect::Directory(uri))) = effects.pop() else {
                            return Err(Error::Native);
                        };
                        if !self.life.formal {
                            reports.push((start, alternate, native.directory_mark()));
                        }
                        effects.push(Signal::Directory {
                            uri,
                            point: Point {
                                row: view.y.into(),
                                col: view.x,
                            },
                            alternate,
                            screen_epoch: native.frame_revisions()[2] as i64,
                            history_generation: self.life.generation[alternate as usize],
                            shift: self.shift as i64,
                            row: None,
                        });
                    }
                }
            } else {
                // Without scrollback the first row is erased on scroll.
                // Follow the last row instead, sampling before it can be lost.
                let no_history = self.screen.1 || self.total == usize::from(self.size.rows);
                let marker = if no_history { self.size.rows - 1 } else { 0 };
                native.mark_row(marker)?;
                let limit = if no_history {
                    usize::from(marker)
                } else {
                    4096
                };
                // The engine takes the end of a command for a mode by itself.
                let mode = matches!(bytes[0], b'h' | b'l') && !native.ground();
                let (used, osc) = native.write(&bytes[..bytes.len().min(limit)], &mut effects)?;
                let allowed = visible && !(used == 1 && self.hidden_escape);
                self.hidden_escape = !visible && bytes[used - 1] == 0x1b;
                bytes = &bytes[used..];
                if let Some(mut osc) = osc {
                    osc.restrict(allowed);
                    self.osc = Some(osc)
                }
                let mut hard = false;
                for e in &effects[start..] {
                    if let Signal::Action {
                        op,
                        changed,
                        state,
                        id,
                        ..
                    } = e
                    {
                        if changed & 128 != 0 {
                            self.height.switched(native.view()?.y);
                            primary = false;
                        }
                        let primary = (state >> 7) & 1 == 0;
                        if *op == 7 || (*op == 3 && primary) {
                            native.reading = None;
                        }
                        if *op == 7 {
                            self.life.generation.iter_mut().for_each(|g| *g += 1);
                            hard = true;
                        } else if *op == 3 {
                            self.life.generation[usize::from(!primary)] += 1;
                        } else if changed & 128 != 0 && matches!(id, 1047 | 1049) {
                            self.life.generation[1] += 1;
                            self.life.shifts[1] = 0;
                        }
                    }
                }
                if self.observe_scroll(&mut native, hard, marker)? {
                    self.cleared(&mut native)?;
                } else if mode {
                    self.ended(&mut native, true)?;
                }
            }
        }
        native.screen()?; // Also check failures from a trailing OSC.
        if native.frame_revisions()[2] != layout {
            self.epoch += 1
        }
        let (after, now_alt) = self.screen;
        self.native = Some(native);
        self.drew(all, primary, self.shift != shift)?;
        self.frames
            .changed(self.epoch, self.shift, self.depth(after, now_alt));
        for (index, screen, mark) in reports {
            if screen == now_alt
                && let Signal::Directory { row, .. } = &mut effects[index]
            {
                *row = mark
                    .and_then(|m| m.resolve(after))
                    .filter(|p| {
                        p.row >= -(self.depth(after, now_alt) as i32)
                            && p.row < i32::from(self.size.rows)
                    })
                    .map(|p| p.row);
            }
        }
        self.change(effects, None)
    }
    /// Whether history was cleared.
    fn observe_scroll(&mut self, native: &mut Native, hard: bool, marker: u16) -> Result<bool> {
        let (after, alt) = native.screen()?;
        let index = usize::from(alt);
        let mut cleared = hard;
        if hard {
            self.life.shifts = [0; 2];
        } else if self.screen.1 == alt {
            let movement = native.row_shift(after + usize::from(marker));
            // Output only adds to a history, up to all that it can hold.
            cleared = self.depth(after, alt) < self.depth(self.screen.0, alt);
            if cleared {
                self.life.cleared = self.frames.text_version + 1;
            }
            if let Some(delta) = movement
                && !cleared
            {
                self.life.shifts[index] += delta as u64;
            } else {
                if !alt {
                    native.reading = None;
                }
                self.life.generation[index] += 1;
                self.epoch += 1;
                self.life.shifts[index] = 0;
            }
        }
        self.shift = self.life.shifts[index];
        self.screen = (after, alt);
        Ok(cleared)
    }
    fn depth(&self, raw: usize, alternate: bool) -> usize {
        if alternate {
            0
        } else {
            raw.min(self.total - self.size.rows as usize)
        }
    }
    pub fn history(&self) -> Result<usize> {
        self.engine()?;
        let (raw, alt) = self.screen;
        Ok(self.depth(raw, alt))
    }
    fn valid_anchor(&self, p: Point) -> bool {
        p.col < self.size.cols
            && (-(self.depth(self.screen.0, self.screen.1) as i32)..i32::from(self.size.rows))
                .contains(&p.row)
    }

    /// The first row that the host shows while it reads the history, or none
    /// while it follows output. Only the engine can say where that text is
    /// once the grid has another width or height, and only if it knew before:
    /// no row of the primary screen can be marked while the alternate one is
    /// shown.
    pub fn read_from(&mut self, place: Option<engine::Place>) -> Result<()> {
        let mark = match place {
            None => None,
            Some(place) => {
                if self.screen.1 || self.life.generation[0] != place.history_generation {
                    return Err(Error::Stale);
                }
                // Rows that have left the history take the place along.
                let row = place.position.saturating_sub(self.shift as i64);
                let row = row.max(-(self.history()? as i64));
                if row >= self.size.rows.into() {
                    return Err(Error::Bounds);
                }
                self.life.read = place;
                let y = (self.screen.0 as i64 + row) as u32;
                Some(self.engine()?.track(0, y)?)
            }
        };
        self.native.as_mut().ok_or(Error::Closed)?.reading = mark;
        Ok(())
    }

    fn read_at(&self) -> Option<Point> {
        let (raw, alternate) = self.screen;
        let mark = self.native.as_ref()?.reading.as_ref()?;
        let at = mark.resolve(raw).filter(|_| !alternate)?;
        Some(at).filter(|p| self.valid_anchor(*p))
    }

    /// Where the text is now that `read_from` named. None if there is none,
    /// if it is gone, or while the alternate screen is shown.
    pub fn reading(&self) -> Option<engine::Reading> {
        self.read_at().map(|at| engine::Reading {
            place: self.life.read,
            row: at.row,
        })
    }
    pub fn resize(&mut self, size: Size, anchor: Option<Point>) -> Result<Change> {
        self.check_writer()?;
        let (history, _) = self.screen;
        let size = size.normalized();
        size.validate()?;
        if size.rows as usize > self.total {
            return Err(Error::Bounds);
        }
        let read = self.read_at().filter(|_| anchor.is_none());
        let point = anchor.or(read).filter(|p| self.valid_anchor(*p));
        // Prepare everything that can fail while the screen is intact.
        let redraw = if (size.cols, size.rows) != (self.size.cols, self.size.rows) {
            self.plan_redraw(size)?
        } else {
            None
        };
        // A row that is about to be cleared must not be held in place.
        let mark = point
            .filter(|p| redraw.is_none() || p.row < 0)
            .map(|p| self.engine()?.track(p.col, (history as i32 + p.row) as u32))
            .transpose()?;
        let program = self.drawn_below(size)?;
        let mut native = self.native.take().ok_or(Error::Closed)?;
        if read.is_some() {
            native.reading = None;
        }
        if let Some(redraw) = &redraw {
            redraw.clear(&mut native)?;
        }
        let end = self.prepare(&mut native, size, program)?;
        let mut effects = Vec::new();
        // Increase before reflow and decrease after it, so neither grid
        // prunes using the other grid's smaller reserve.
        let old = native_limit(self.size, self.total);
        let new = native_limit(size, self.total);
        if new > old {
            native.limit(new)?;
        }
        native.resize(size, &mut effects)?;
        drop(end);
        if new < old {
            native.limit(new)?;
        }
        if let Some(redraw) = &redraw {
            redraw.draw(&mut native)?;
        }
        self.screen = native.screen()?;
        let (after, alt) = self.screen;
        if size.cols == self.size.cols && size.rows < self.size.rows && !alt {
            let rows = after.saturating_sub(history);
            self.height.left(rows);
        }
        self.size = size;
        self.life.generation.iter_mut().for_each(|g| *g += 1);
        self.life.shifts = [0; 2];
        self.epoch += 1;
        self.shift = 0;
        let mapped = mark.and_then(|m| m.resolve(after)).filter(|p| {
            p.row >= -(self.depth(after, alt) as i32)
                && p.row < size.rows as i32
                && p.col < size.cols
        });
        let mapped = mapped.or_else(|| redraw.as_ref()?.locate(point?));
        if read.is_some()
            && let Some(p) = mapped
        {
            native.reading = Some(native.track(p.col, (after as i32 + p.row) as u32)?);
        }
        self.native = Some(native);
        self.frames
            .changed(self.epoch, self.shift, self.depth(after, alt));
        self.change(effects, mapped)
    }

    fn check_window(&self, version: u64, first: i32, count: usize) -> Result<()> {
        self.check(version)?;
        let (raw, alternate) = self.screen;
        let history = self.depth(raw, alternate);
        if count > 256 || count * usize::from(self.size.cols) > 65536 {
            return Err(Error::Limit);
        }
        if first < -(history as i32) || i64::from(first) + count as i64 > i64::from(self.size.rows)
        {
            return Err(Error::Bounds);
        }
        Ok(())
    }
    pub fn read_rows(&mut self, version: u64, first: i32, count: usize) -> Result<Frame> {
        self.check_window(version, first, count)?;
        let (raw, alternate) = self.screen;
        let history = self.depth(raw, alternate);
        let engine = self.native.as_mut().ok_or(Error::Closed)?;
        let view = engine.view()?;
        let [
            cursor_keys,
            keypad,
            mouse,
            button_motion,
            any_motion,
            sgr,
            alternate_scroll,
            paste,
            cluster,
            reverse,
        ] = view.modes.map(|m| m != 0);
        let mut budget = 8 << 20;
        let mut links = native::Links::default();
        let rows = (0..count)
            .map(|i| {
                engine.row(
                    (raw as i64 + first as i64 + i as i64) as u32,
                    self.size.cols,
                    &mut budget,
                    Some(&mut links),
                )
            })
            .collect::<Result<_>>()?;
        Ok(Frame {
            version,
            epoch: self.epoch,
            alternate,
            history,
            shift: self.shift,
            size: self.size,
            cursor: Point {
                row: i32::from(view.y),
                col: view.x,
            },
            visible: view.visible != 0,
            pending_wrap: view.pending != 0,
            shape: view.shape,
            colors: view.colors,
            modes: Modes {
                cursor_keys,
                keypad,
                mouse,
                button_motion,
                any_motion,
                sgr,
                alternate_scroll,
                paste,
                cluster,
                reverse,
                keyboard: view.keyboard,
            },
            first,
            rows,
            links: links.finish(),
        })
    }
}

pub fn link_probe() -> bool {
    Terminal::new(
        Size {
            cols: 80,
            rows: 24,
            cell_width: 8,
            cell_height: 16,
        },
        2000,
    )
    .and_then(|mut t| t.feed(b"x"))
    .is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    const SIZE: Size = Size {
        cols: 12,
        rows: 3,
        cell_width: 8,
        cell_height: 16,
    };
    #[test]
    fn owned_window_and_lifetime() {
        let mut vt = Terminal::new(SIZE, 5).unwrap();
        let v = vt
            .feed("\x1b]8;;urn:test\x07界\x1b]8;;\x07".as_bytes())
            .unwrap()
            .version;
        let frame = vt.read_rows(v, 0, 1).unwrap();
        assert!(!frame.modes.cluster);
        assert_eq!(frame.rows[0].cells[1].width, Width::Tail);
        assert_eq!(
            frame.rows[0].cells[0]
                .link_index
                .map(|i| frame.links[i].as_slice()),
            Some(&b"urn:test"[..])
        );
        assert!(matches!(vt.read_rows(v, 0, 257), Err(Error::Limit)));
        vt.feed(b"\r\n1\r\n2\r\n3\r\n4\r\n5").unwrap();
        assert!(matches!(vt.read_rows(v, 0, 1), Err(Error::Stale)));
        assert_eq!(vt.history().unwrap(), 2);
        assert_eq!(
            vt.read_rows(vt.version(), -2, 1).unwrap().rows[0].cells[0].text,
            "1"
        );
        vt.feed(b"\x1b[?2027;1007;2004h\x1b]52;c;").unwrap();
        let v = vt.reset().unwrap().version;
        let f = vt.read_rows(v, -2, 1).unwrap();
        assert_eq!(f.rows[0].cells[0].text, "1");
        assert!(!f.modes.cluster && !f.modes.alternate_scroll && !f.modes.paste);
        vt.close().unwrap();
        assert_eq!(frame.rows[0].cells[0].text, "界");
        assert!(matches!(vt.reset(), Err(Error::Closed)));
        assert!(matches!(vt.feed(b"x"), Err(Error::Closed)));
        assert!(matches!(vt.resize(SIZE, None), Err(Error::Closed)));
        assert!(matches!(vt.read_rows(v, 0, 1), Err(Error::Closed)));
    }
    #[test]
    fn narrow_history_preserves_text_when_link_capacity_runs_out() {
        let mut t = Terminal::new(
            Size {
                cols: 20,
                rows: 6,
                ..SIZE
            },
            2000,
        )
        .unwrap();
        for k in 0..1800 {
            t.feed(format!("\x1b]8;;urn:link:{k}\x07link{k:04}\x1b]8;;\x07\r\n").as_bytes())
                .unwrap();
        }
        let v = t.feed(b"tail").unwrap().version;
        for start in (0..1800).step_by(100) {
            let frame = t.read_rows(v, start - 1795, 100).unwrap();
            for (n, row) in frame.rows.iter().enumerate() {
                let k = start + n as i32;
                let text: String = row.cells.iter().map(|c| c.text.as_str()).collect();
                assert_eq!(text.trim_end(), format!("link{k:04}"));
                if let Some(i) = row.cells[0].link_index {
                    assert_eq!(frame.links[i], format!("urn:link:{k}").as_bytes());
                }
            }
        }
        assert_eq!(
            t.select(v, Point { col: 0, row: 5 }, Point { col: 3, row: 5 })
                .unwrap(),
            "tail"
        );
    }
    #[test]
    fn window_charges_a_repeated_link_once() {
        let mut vt = Terminal::new(
            Size {
                cols: 100,
                rows: 100,
                ..SIZE
            },
            2000,
        )
        .unwrap();
        let uri = format!("urn:{}", "x".repeat(1024));
        let data = format!("\x1b]8;;{uri}\x07{}\x1b]8;;\x07", "x".repeat(10000));
        let version = vt.feed(data.as_bytes()).unwrap().version;
        let frame = vt.read_rows(version, 0, 100).unwrap();
        assert_eq!(frame.links, [uri.as_bytes()]);
        assert!(
            frame
                .rows
                .iter()
                .flat_map(|row| &row.cells)
                .all(|cell| cell.link_index == Some(0))
        );
    }

    #[test]
    fn transport_modes_and_directory_marks_survive_chunking() {
        let mut t = Terminal::new(SIZE, 100).unwrap();
        t.primary_only(true).unwrap();
        t.feed(b"\x1b[?104").unwrap();
        let update = t.feed(b"9;1h\x1b]7;file:///a\x07\r\nb\r\nc\r\nd").unwrap();
        assert_eq!(update.events[0].directory_row, Some(-1));
        let frame = t.read_rows(update.version, 0, 1).unwrap();
        assert!(!frame.alternate && frame.modes.cursor_keys);
        t.primary_only(false).unwrap();
        t.feed(b"\x1b[?1049h").unwrap();
        assert!(t.read_rows(t.version(), 0, 1).unwrap().alternate);
    }

    #[test]
    fn control_string_policy() {
        let mut t = Terminal::new(SIZE, 12).unwrap();
        for bad in [
            b"?".as_slice(),
            b"",
            b"!",
            b"/w==",
            b"YQ=\n=",
            b"YQ==\x1b]52;c;YQ==",
            b"YQ==\x7f",
        ] {
            let frame = [b"\x1b]52;c;".as_slice(), bad, b"\x07"].concat();
            assert!(
                t.feed_with_visibility(&frame, true)
                    .unwrap()
                    .events
                    .is_empty()
            );
        }
        t.feed(b"\x1b]52;c;").unwrap();
        assert!(
            t.feed_with_visibility(b"YQ==\x07", true)
                .unwrap()
                .events
                .is_empty()
        );
        t.feed_with_visibility(b"\x1b]52;c;YQ==\x1b", true).unwrap();
        let c = t
            .feed_with_visibility(
                b"\\\x07\x1b]7;\xff\x07\x1b]9;4;1\x07\x1b]777;notify;t;b\x07\x1b[6n",
                true,
            )
            .unwrap();
        assert_eq!(
            c.events.iter().map(|e| e.sequence).collect::<Vec<_>>(),
            [1, 2, 3, 4, 5]
        );
        assert_eq!(
            c.events.into_iter().map(|e| e.effect).collect::<Vec<_>>(),
            [
                Effect::Clipboard("a".into()),
                Effect::Bell,
                Effect::Directory(String::new()),
                Effect::Notification(Some("t".into()), "b".into()),
                Effect::Reply(b"\x1b[1;1R".to_vec())
            ]
        );
        let long = [b"\x1b]52;c;".as_slice(), &vec![b'A'; 1 << 20], b"\x07"].concat();
        assert!(
            t.feed_with_visibility(&long, true)
                .unwrap()
                .events
                .is_empty()
        );
    }
}
