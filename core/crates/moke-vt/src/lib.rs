// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Single-owner terminal. No borrowed native view crosses the public boundary.

pub mod engine;
mod native;
mod osc;
mod packed;
mod reply;
mod text;
use native::Native;
use osc::Osc;
pub use text::Span;

#[derive(Debug, PartialEq, Eq)]
pub enum Error {
    Closed,
    Stale,
    Bounds,
    Limit,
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
#[derive(Debug)]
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
    pub cells: Vec<Cell>,
}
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
    epoch: u64,
    shift: u64,
    osc: Option<Osc>,
    hidden_escape: bool,
    exported: Option<packed::Baseline>,
    frames: engine::Frames,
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
        size.validate()?;
        if total > 50_000 || total < usize::from(size.rows) {
            return Err(Error::Bounds);
        }
        let engine = Native::new(size, native_limit(size, total))?;
        Ok(Self {
            screen: engine.screen()?,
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
        })
    }

    fn engine(&self) -> Result<&Native> {
        self.native.as_ref().ok_or(Error::Closed)
    }
    pub fn version(&self) -> u64 {
        self.version
    }
    pub fn close(&mut self) -> Result<()> {
        self.native.take().ok_or(Error::Closed)?;
        self.osc = None;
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
    fn change(&mut self, effects: Vec<Effect>, anchor: Option<Point>) -> Change {
        self.version += 1;
        let events = effects
            .into_iter()
            .map(|effect| {
                self.sequence += 1;
                Event {
                    sequence: self.sequence,
                    directory_row: None,
                    effect,
                }
            })
            .collect();
        Change {
            version: self.version,
            events,
            anchor,
        }
    }
    pub fn set_palette(&mut self, colors: Palette) -> Result<Change> {
        let mut native = self.native.take().ok_or(Error::Closed)?;
        native.set_palette(&colors)?;
        self.native = Some(native);
        self.frames.palette_changed();
        Ok(self.change(Vec::new(), None))
    }
    pub fn reset(&mut self) -> Result<Change> {
        let mut native = self.native.take().ok_or(Error::Closed)?;
        // The local reset preserves the active grid and cursor. Cancel the
        // partial sequence, issue DECSTR, then clear modes it leaves intact.
        let mut effects = Vec::new();
        native.complete(
            b"\x18\x1b[!p\x1b[?5;9;1000;1002;1003;1004;1005;1006;1007;1015;1016;2004;2026;2027l\
              \x1b]8;;\x1b\\\x1b]110\x07\x1b]111\x07\x1b]112\x07",
            &mut effects,
        );
        self.screen = native.screen()?;
        effects.push(Effect::Reset);
        self.native = Some(native);
        self.osc = None;
        self.hidden_escape = false;
        self.epoch += 1;
        self.shift = 0;
        self.frames.changed(
            self.epoch,
            self.shift,
            self.depth(self.screen.0, self.screen.1),
        );
        Ok(self.change(effects, None))
    }
    pub fn primary_only(&mut self, enabled: bool) -> Result<()> {
        self.native
            .as_mut()
            .ok_or(Error::Closed)?
            .primary_only(enabled);
        Ok(())
    }
    pub fn feed(&mut self, bytes: &[u8]) -> Result<Change> {
        self.feed_with_visibility(bytes, false)
    }

    /// Clipboard requests require visibility throughout the frame. The host
    /// must check foreground ownership again when applying the event.
    pub fn feed_with_visibility(&mut self, mut bytes: &[u8], visible: bool) -> Result<Change> {
        let mut native = self.native.take().ok_or(Error::Closed)?;
        let (before, alt) = self.screen;
        let before_layout = native.frame_revisions().map(|r| r[2]);
        if !alt {
            native.mark_top()?;
        }
        let mut effects = Vec::new();
        // Resolve directory reports at their original cursor rows even
        // when later bytes in this same read have already scrolled them.
        let mut reports = Vec::new();
        while !bytes.is_empty() {
            if let Some(osc) = self.osc.as_mut() {
                let start = effects.len();
                if osc.consume(&mut bytes, visible, &mut native, &mut effects) {
                    if matches!(effects.get(start), Some(Effect::Directory(_))) {
                        let (_, screen) = native.screen()?;
                        reports.push((start, screen, native.directory_mark()));
                    }
                    self.osc = None;
                }
            } else {
                let (used, start) = native.write(bytes, &mut effects)?;
                let allowed = visible && !(used == 1 && self.hidden_escape);
                self.hidden_escape = !visible && bytes[used - 1] == 0x1b;
                bytes = &bytes[used..];
                if let Some(mut osc) = start {
                    osc.restrict(allowed);
                    self.osc = Some(osc);
                }
            }
        }
        self.screen = native.screen()?;
        let (after, now_alt) = self.screen;
        let moved = if !alt && !now_alt {
            native.top_shift(after)
        } else {
            None
        };
        if before_layout != native.frame_revisions().map(|r| r[2])
            || alt != now_alt
            || effects.contains(&Effect::Reset)
            || (!alt && (moved.is_none() || self.depth(after, false) < self.depth(before, false)))
        {
            self.epoch += 1;
            self.shift = 0;
        } else if let Some(rows) = moved {
            self.shift += rows as u64;
        }
        self.native = Some(native);
        self.frames
            .changed(self.epoch, self.shift, self.depth(after, now_alt));
        let mut change = self.change(effects, None);
        for (index, screen, mark) in reports {
            if screen == now_alt {
                change.events[index].directory_row = mark
                    .and_then(|m| m.resolve(after))
                    .filter(|p| {
                        p.row >= -(self.depth(after, now_alt) as i32)
                            && p.row < i32::from(self.size.rows)
                    })
                    .map(|p| p.row);
            }
        }
        Ok(change)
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
    pub fn resize(&mut self, size: Size, anchor: Option<Point>) -> Result<Change> {
        self.engine()?;
        let (history, alt) = self.screen;
        size.validate()?;
        if size.rows as usize > self.total {
            return Err(Error::Bounds);
        }
        let point = anchor.filter(|p| {
            p.col < self.size.cols
                && (-(self.depth(history, alt) as i32)..self.size.rows as i32).contains(&p.row)
        });
        let mark = point
            .map(|p| self.engine()?.track(p.col, (history as i32 + p.row) as u32))
            .transpose()?;
        let mut native = self.native.take().ok_or(Error::Closed)?;
        let mut effects = Vec::new();
        // Increase before reflow and decrease after it, so neither grid
        // prunes using the other grid's smaller reserve.
        let old = native_limit(self.size, self.total);
        let new = native_limit(size, self.total);
        if new > old {
            native.limit(new)?;
        }
        native.resize(size, &mut effects)?;
        if new < old {
            native.limit(new)?;
        }
        self.screen = native.screen()?;
        let (after, alt) = self.screen;
        self.size = size;
        self.epoch += 1;
        self.shift = 0;
        let mapped = mark.and_then(|m| m.resolve(after)).filter(|p| {
            p.row >= -(self.depth(after, alt) as i32)
                && p.row < size.rows as i32
                && p.col < size.cols
        });
        self.native = Some(native);
        self.frames
            .changed(self.epoch, self.shift, self.depth(after, alt));
        Ok(self.change(effects, mapped))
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
