// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_vt::{Change, Effect, Error, Frame, Point, Size, Terminal, Width};
use std::sync::{Arc, Mutex, MutexGuard};

#[derive(Debug, uniffi::Error)]
pub enum VtError {
    Stale,
    Bounds,
    Limit,
    Closed,
    Unavailable,
}
impl std::fmt::Display for VtError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for VtError {}
impl From<Error> for VtError {
    fn from(value: Error) -> Self {
        match value {
            Error::Stale => Self::Stale,
            Error::Bounds => Self::Bounds,
            Error::Limit => Self::Limit,
            Error::Closed => Self::Closed,
            Error::Native => Self::Unavailable,
        }
    }
}

#[derive(uniffi::Record)]
pub struct VtPoint {
    pub row: i32,
    pub col: i32,
}
impl VtPoint {
    fn point(self) -> Result<Point, VtError> {
        Ok(Point {
            row: self.row,
            col: self.col.try_into().map_err(|_| VtError::Bounds)?,
        })
    }
}

#[derive(uniffi::Record)]
pub struct VtSize {
    pub columns: i32,
    pub rows: i32,
    pub width: i32,
    pub height: i32,
}

fn dimension(n: i32) -> Result<u16, VtError> {
    n.try_into().map_err(|_| VtError::Unavailable)
}
impl VtSize {
    fn size(self) -> Result<Size, VtError> {
        Ok(Size {
            cols: dimension(self.columns)?,
            rows: dimension(self.rows)?,
            cell_width: dimension(self.width)?,
            cell_height: dimension(self.height)?,
        })
    }
}

#[derive(uniffi::Enum)]
pub enum VtEffect {
    Reply { data: Vec<u8> },
    Bell,
    Title { text: String },
    Directory { uri: String, row: Option<i32> },
    Notification { title: Option<String>, body: String },
    Clipboard { text: String },
    Reset,
}

#[derive(uniffi::Record)]
pub struct VtEvent {
    pub sequence: i64,
    pub effect: VtEffect,
}

#[derive(uniffi::Record)]
pub struct VtUpdate {
    pub version: i64,
    pub epoch: i64,
    pub shift: i64,
    pub history: i32,
    pub alternate: bool,
    pub cursor: VtPoint,
    pub visible: bool,
    pub shape: i32,
    pub cursor_keys: bool,
    pub keypad: bool,
    pub mouse: bool,
    pub motion: bool,
    pub sgr: bool,
    pub paste: bool,
    pub alternate_scroll: bool,
    pub reverse: bool,
    pub anchor: Option<VtPoint>,
    pub events: Vec<VtEvent>,
}

fn update(term: &mut Terminal, change: Change) -> Result<VtUpdate, VtError> {
    let f = term.read_rows(change.version, 0, 0)?;
    let m = f.modes;
    let events = change
        .events
        .into_iter()
        .map(|ev| VtEvent {
            sequence: ev.sequence as i64,
            effect: match ev.effect {
                Effect::Reply(data) => VtEffect::Reply { data },
                Effect::Bell => VtEffect::Bell,
                Effect::Title(text) => VtEffect::Title { text },
                Effect::Directory(uri) => VtEffect::Directory {
                    uri,
                    row: ev.directory_row,
                },
                Effect::Notification(title, body) => VtEffect::Notification { title, body },
                Effect::Clipboard(text) => VtEffect::Clipboard { text },
                Effect::Reset => VtEffect::Reset,
            },
        })
        .collect();
    Ok(VtUpdate {
        version: f.version as i64,
        epoch: f.epoch as i64,
        shift: f.shift as i64,
        history: f.history as i32,
        alternate: f.alternate,
        cursor: VtPoint {
            row: f.cursor.row,
            col: f.cursor.col.into(),
        },
        visible: f.visible,
        shape: f.shape.into(),
        cursor_keys: m.cursor_keys,
        keypad: m.keypad,
        mouse: m.mouse,
        motion: m.button_motion || m.any_motion,
        sgr: m.sgr,
        paste: m.paste,
        alternate_scroll: m.alternate_scroll,
        reverse: m.reverse,
        anchor: change.anchor.map(|p| VtPoint {
            row: p.row,
            col: p.col.into(),
        }),
        events,
    })
}

// Arrays are indexed by physical column. Text ends are exclusive UTF-16
// offsets; a continuation has zero width and shares its leader's end.
#[derive(uniffi::Record)]
pub struct VtLine {
    pub text: String,
    pub ends: Vec<i32>,
    pub widths: Vec<u8>,
    pub foreground: Vec<i32>,
    pub background: Vec<i32>,
    pub flags: Vec<i32>,
    pub links: Vec<i32>,
    pub wrapped: bool,
    pub padded: bool,
}
#[derive(uniffi::Record)]
pub struct VtWindow {
    pub version: i64,
    pub first: i32,
    pub lines: Vec<VtLine>,
    pub links: Vec<Vec<u8>>,
    pub colors: Vec<i32>,
}
impl From<Frame> for VtWindow {
    fn from(frame: Frame) -> Self {
        let colors = frame
            .colors
            .into_iter()
            .map(|[r, g, b]| i32::from_be_bytes([255, r, g, b]))
            .collect();
        let lines = frame
            .rows
            .into_iter()
            .map(|row| {
                let n = row.cells.len();
                let mut out = VtLine {
                    text: String::with_capacity(n),
                    ends: vec![0; n],
                    widths: vec![0; n],
                    foreground: vec![0; n],
                    background: vec![0; n],
                    flags: vec![0; n],
                    links: vec![-1; n],
                    wrapped: row.wrapped,
                    padded: false,
                };
                let mut offset = 0;
                for cell in row.cells {
                    let x = usize::from(cell.col);
                    let width = match cell.width {
                        Width::Single => 1,
                        Width::Double => 2,
                        Width::Tail => 0,
                        Width::Padding => {
                            out.padded = true;
                            1
                        }
                    };
                    if width != 0 {
                        let s = if cell.text.is_empty() {
                            " "
                        } else {
                            &cell.text
                        };
                        out.text.push_str(s);
                        offset += s.encode_utf16().count() as i32;
                    }
                    out.ends[x] = offset;
                    out.widths[x] = width;
                    out.foreground[x] = cell.style.fg;
                    out.background[x] = cell.style.bg;
                    out.flags[x] = cell.style.flags.into();
                    if let Some(index) = cell.link_index {
                        out.links[x] = index as i32;
                    }
                }
                out
            })
            .collect();
        Self {
            version: frame.version as i64,
            first: frame.first,
            lines,
            links: frame.links,
            colors,
        }
    }
}

#[derive(uniffi::Object)]
pub struct VtSession {
    terminal: Mutex<Terminal>,
}

impl VtSession {
    fn lock(&self) -> Result<MutexGuard<'_, Terminal>, VtError> {
        self.terminal.lock().map_err(|_| VtError::Unavailable)
    }
}
#[uniffi::export]
impl VtSession {
    #[uniffi::constructor]
    pub fn new(size: VtSize, total_rows: i32) -> Result<Arc<Self>, VtError> {
        let terminal = Terminal::new(
            size.size()?,
            total_rows.try_into().map_err(|_| VtError::Unavailable)?,
        )?;
        Ok(Arc::new(Self {
            terminal: Mutex::new(terminal),
        }))
    }

    pub fn primary_only(&self, enabled: bool) -> Result<(), VtError> {
        self.lock()?.primary_only(enabled)?;
        Ok(())
    }
    pub fn palette(&self, colors: Vec<i32>) -> Result<VtUpdate, VtError> {
        if colors.len() != 259 {
            return Err(VtError::Unavailable);
        }
        let mut t = self.lock()?;
        let change = t.set_palette(std::array::from_fn(|i| {
            let [_, r, g, b] = colors[i].to_be_bytes();
            [r, g, b]
        }))?;
        update(&mut t, change)
    }
    pub fn feed(&self, data: Vec<u8>, visible: bool) -> Result<VtUpdate, VtError> {
        let mut t = self.lock()?;
        let change = t.feed_with_visibility(&data, visible)?;
        update(&mut t, change)
    }
    pub fn resize(&self, size: VtSize, anchor: Option<VtPoint>) -> Result<VtUpdate, VtError> {
        let mut t = self.lock()?;
        let change = t.resize(size.size()?, anchor.map(VtPoint::point).transpose()?)?;
        update(&mut t, change)
    }
    pub fn reset(&self) -> Result<VtUpdate, VtError> {
        let mut t = self.lock()?;
        let change = t.reset()?;
        update(&mut t, change)
    }
    pub fn read_rows(&self, version: i64, first: i32, count: i32) -> Result<VtWindow, VtError> {
        Ok(self
            .lock()?
            .read_rows(
                version as u64,
                first,
                count.try_into().map_err(|_| VtError::Bounds)?,
            )?
            .into())
    }
    pub fn selected_text(
        &self,
        version: i64,
        start: VtPoint,
        end: VtPoint,
    ) -> Result<String, VtError> {
        Ok(self
            .lock()?
            .select(version as u64, start.point()?, end.point()?)?)
    }
    pub fn search(
        &self,
        version: i64,
        query: String,
    ) -> Result<Vec<Vec<moke_text::GridSpan>>, VtError> {
        Ok(self
            .lock()?
            .search(version as u64, &query)?
            .into_iter()
            .map(|spans| {
                spans
                    .into_iter()
                    .map(|s| moke_text::GridSpan {
                        row: s.row,
                        start_col: s.start.into(),
                        end_col: s.end.into(),
                    })
                    .collect()
            })
            .collect())
    }
    pub fn shutdown(&self) -> Result<(), VtError> {
        self.lock()?.close()?;
        Ok(())
    }
}
