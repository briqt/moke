// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use std::{ffi::c_void, ptr::NonNull};

type Handle = *mut c_void;
type Emit = unsafe extern "C" fn(Handle, u32, *const u8, usize);

#[repr(C)]
pub(super) struct View {
    pub x: u16,
    pub y: u16,
    pub shape: u8,
    pub visible: u8,
    pub pending: u8,
    pub keyboard: u8,
    pub colors: Palette,
    pub modes: [u8; 10],
}

#[repr(C)]
#[derive(Default)]
struct RawCell {
    fg: i32,
    bg: i32,
    underline: i32,
    flags: u16,
    wide: u8,
    wrap: u8,
    protected: u8,
    chars: usize,
    uri: usize,
}

unsafe extern "C" {
    fn vt_new(cols: u16, rows: u16, history: usize, emit: Emit) -> Handle;
    fn vt_limit(v: Handle, history: usize) -> bool;
    fn vt_free(v: Handle);
    fn vt_resize(v: Handle, sink: Handle, cols: u16, rows: u16, w: u32, h: u32) -> bool;
    fn vt_screen(v: Handle, history: *mut usize, alternate: *mut bool) -> bool;
    fn vt_view(v: Handle, out: *mut View) -> bool;
    fn vt_palette(v: Handle, colors: *const [u8; 3]) -> bool;
    fn vt_track(v: Handle, x: u16, y: u32) -> Handle;
    fn vt_resolve(mark: Handle, x: *mut u16, y: *mut u32) -> bool;
    fn ghostty_tracked_grid_ref_free(mark: Handle);
    fn vt_write(v: Handle, sink: Handle, p: *const u8, n: usize, used: *mut usize) -> i32;
    fn vt_complete(v: Handle, sink: Handle, p: *const u8, n: usize);
    fn vt_cell(
        v: Handle,
        x: u16,
        y: u32,
        out: *mut RawCell,
        chars: *mut u32,
        cap: usize,
        uri: *mut u8,
        bytes: usize,
    ) -> i32;
}

// The bridge installs this sink only during one synchronous call. It never
// calls the host or keeps a pointer to this vector or a borrowed byte slice.
unsafe extern "C" fn emit(sink: Handle, kind: u32, data: *const u8, len: usize) {
    let effects = unsafe { &mut *sink.cast::<Vec<Effect>>() };
    let bytes = if len == 0 {
        &[]
    } else {
        unsafe { std::slice::from_raw_parts(data, len) }
    };
    effects.push(match kind {
        0 => Effect::Reply(bytes.to_vec()),
        1 => Effect::Bell,
        2 => Effect::Title(String::from_utf8_lossy(bytes).into_owned()),
        _ => Effect::Reset,
    });
}

fn check(ok: bool) -> Result<()> {
    ok.then_some(()).ok_or(Error::Native)
}

// Neither handle can be cloned, sent or shared. The only destructor owns
// the matching resource. Tracked references may outlive their terminal.
pub(super) struct Native(NonNull<c_void>);
pub(super) struct Mark(NonNull<c_void>);
impl Drop for Native {
    fn drop(&mut self) {
        unsafe { vt_free(self.0.as_ptr()) }
    }
}
impl Drop for Mark {
    fn drop(&mut self) {
        unsafe { ghostty_tracked_grid_ref_free(self.0.as_ptr()) }
    }
}
impl Mark {
    pub fn resolve(&self, history: usize) -> Option<Point> {
        let (mut x, mut y) = (0, 0);
        unsafe { vt_resolve(self.0.as_ptr(), &mut x, &mut y) }.then(|| Point {
            col: x,
            row: y as i32 - history as i32,
        })
    }
}

impl Native {
    pub fn new(size: Size, history: usize) -> Result<Self> {
        let ptr = unsafe { vt_new(size.cols, size.rows, history, emit) };
        let mut engine = Self(NonNull::new(ptr).ok_or(Error::Native)?);
        engine.resize(size, &mut Vec::new())?;
        Ok(engine)
    }
    pub fn resize(&mut self, size: Size, events: &mut Vec<Effect>) -> Result<()> {
        check(unsafe {
            vt_resize(
                self.0.as_ptr(),
                std::ptr::from_mut(events).cast(),
                size.cols,
                size.rows,
                size.cell_width.into(),
                size.cell_height.into(),
            )
        })
    }
    pub fn limit(&mut self, history: usize) -> Result<()> {
        check(unsafe { vt_limit(self.0.as_ptr(), history) })
    }
    pub fn set_palette(&mut self, colors: &Palette) -> Result<()> {
        check(unsafe { vt_palette(self.0.as_ptr(), colors.as_ptr()) })
    }
    pub fn screen(&self) -> Result<(usize, bool)> {
        let (mut history, mut alt) = (0, false);
        check(
            unsafe { vt_screen(self.0.as_ptr(), &mut history, &mut alt) }
                && history <= i32::MAX as usize,
        )?;
        Ok((history, alt))
    }
    pub fn track(&self, x: u16, y: u32) -> Result<Mark> {
        NonNull::new(unsafe { vt_track(self.0.as_ptr(), x, y) })
            .map(Mark)
            .ok_or(Error::Native)
    }
    pub fn view(&mut self) -> Result<View> {
        // All fields are integers, including the ten mode flags.
        let mut view: View = unsafe { std::mem::zeroed() };
        check(unsafe { vt_view(self.0.as_ptr(), &mut view) })?;
        Ok(view)
    }
    pub fn write(&mut self, bytes: &[u8], events: &mut Vec<Effect>) -> Result<(usize, bool)> {
        let mut used = 0;
        let rc = unsafe {
            vt_write(
                self.0.as_ptr(),
                std::ptr::from_mut(events).cast(),
                bytes.as_ptr(),
                bytes.len(),
                &mut used,
            )
        };
        check(rc >= 0 && (1..=bytes.len()).contains(&used))?;
        Ok((used, rc == 1))
    }
    pub fn complete(&mut self, bytes: &[u8], events: &mut Vec<Effect>) {
        unsafe {
            vt_complete(
                self.0.as_ptr(),
                std::ptr::from_mut(events).cast(),
                bytes.as_ptr(),
                bytes.len(),
            )
        }
    }
    pub fn row(&self, y: u32, cols: u16, budget: &mut usize) -> Result<Row> {
        let mut row = Row {
            wrapped: false,
            cells: Vec::with_capacity(cols.into()),
        };
        let mut chars = vec![0u32; 8];
        let mut uri = vec![0u8; 128];
        for x in 0..cols {
            let mut raw = RawCell::default();
            loop {
                // Both output buffers are valid for their indicated capacities.
                // The bridge resolves a fresh grid reference on every attempt.
                let rc = unsafe {
                    vt_cell(
                        self.0.as_ptr(),
                        x,
                        y,
                        &mut raw,
                        chars.as_mut_ptr(),
                        chars.len(),
                        uri.as_mut_ptr(),
                        uri.len(),
                    )
                };
                if rc == 0 {
                    break;
                }
                check(rc == 1 && (raw.chars > chars.len() || raw.uri > uri.len()))?;
                if raw.chars > *budget / 4 || raw.uri > *budget {
                    return Err(Error::Limit);
                }
                chars.resize(raw.chars.max(chars.len()), 0);
                uri.resize(raw.uri.max(uri.len()), 0);
            }
            *budget = budget
                .checked_sub(raw.chars * 4 + raw.uri)
                .ok_or(Error::Limit)?;
            let text = chars[..raw.chars]
                .iter()
                .map(|&c| char::from_u32(c).ok_or(Error::Native))
                .collect::<Result<String>>()?;
            if x == 0 {
                row.wrapped = raw.wrap != 0;
            }
            let width = match raw.wide {
                0 => Width::Single,
                1 => Width::Double,
                2 => Width::Tail,
                3 => Width::Padding,
                _ => return Err(Error::Native),
            };
            row.cells.push(Cell {
                col: x,
                text,
                width,
                link: (raw.uri > 0).then(|| uri[..raw.uri].to_vec()),
                style: Style {
                    fg: raw.fg,
                    bg: raw.bg,
                    underline: raw.underline,
                    flags: raw.flags,
                    protected: raw.protected != 0,
                },
            });
        }
        Ok(row)
    }
}

#[cfg(feature = "replay")]
impl Terminal {
    pub fn input_probe(&self) -> Result<Vec<Vec<u8>>> {
        unsafe extern "C" {
            fn vt_probe_terminal(v: Handle) -> Handle;
            fn vt_probe_input(t: Handle, i: u32, out: *mut u8, cap: usize, len: *mut usize)
            -> bool;
        }
        let v = self.engine()?;
        let term = unsafe { vt_probe_terminal(v.0.as_ptr()) };
        (0..9)
            .map(|i| {
                let mut buf = [0u8; 128];
                let mut n = 0;
                check(unsafe { vt_probe_input(term, i, buf.as_mut_ptr(), buf.len(), &mut n) })?;
                Ok(buf[..n].to_vec())
            })
            .collect()
    }
}
