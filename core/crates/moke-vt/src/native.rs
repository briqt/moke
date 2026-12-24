// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use std::{collections::HashMap, ffi::c_void, ptr::NonNull};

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
    pub blinking: u8,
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

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(super) struct RowStamp {
    pub id: [u64; 2],
    pub dirty: u8,
    pub wrapped: u8,
    pub padded: u8,
}

unsafe extern "C" {
    fn vt_stamps(v: Handle, first: u16, out: *mut RowStamp, count: usize) -> bool;
    fn vt_set_cursor_shape(v: Handle, shape: u8);
    fn vt_input_state(v: Handle) -> u32;
    fn vt_frame_revisions(v: Handle, out: *mut u64);
    fn vt_clean(v: Handle) -> bool;
    fn vt_new(cols: u16, rows: u16, history: usize, emit: Emit) -> Handle;
    fn vt_limit(v: Handle, history: usize) -> bool;
    fn vt_free(v: Handle);
    fn vt_ground(v: Handle) -> bool;
    fn vt_checkpoint(v: Handle, buf: *mut u8, len: usize, written: *mut usize) -> bool;
    fn vt_restore(buf: *const u8, len: usize, emit: Emit) -> Handle;
    fn vt_pen(v: Handle, out: *mut RawCell) -> bool;
    fn vt_resize(v: Handle, sink: Handle, cols: u16, rows: u16, w: u32, h: u32) -> bool;
    fn vt_screen(v: Handle, history: *mut usize, alternate: *mut bool) -> bool;
    fn vt_view(v: Handle, out: *mut View) -> bool;
    fn vt_cursor_row(v: Handle, y: *mut u16) -> bool;
    fn vt_updates(v: Handle) -> bool;
    fn vt_text(v: Handle, x: *mut u16, y: u16, end: u16) -> bool;
    fn vt_palette(v: Handle, colors: *const [u8; 3]) -> bool;
    fn vt_pull_history(v: Handle, enabled: bool) -> bool;
    fn vt_primary_only(v: Handle, enabled: bool);
    fn vt_directory_mark(v: Handle) -> Handle;
    fn vt_mark_row(v: Handle, row: u16) -> bool;
    fn vt_mark_y(v: Handle, y: *mut u32) -> bool;
    fn vt_track(v: Handle, x: u16, y: u32) -> Handle;
    fn vt_resolve(mark: Handle, x: *mut u16, y: *mut u32) -> bool;
    fn ghostty_tracked_grid_ref_free(mark: Handle);
    fn vt_write(v: Handle, sink: Handle, p: *const u8, n: usize, used: *mut usize) -> i32;
    fn vt_local_reset(v: Handle, sink: Handle, p: *const u8, n: usize);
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
    let effects = unsafe { &mut *sink.cast::<Vec<Signal>>() };
    let bytes = if len == 0 {
        &[]
    } else {
        unsafe { std::slice::from_raw_parts(data, len) }
    };
    // UniFFI catches unwinds at the outer call. This inner C callback
    // must contain them before control returns to the native parser.
    if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        collect(effects, kind, bytes)
    }))
    .is_err()
    {
        effects.push(Signal::Failed);
    }
}

fn collect(effects: &mut Vec<Signal>, kind: u32, bytes: &[u8]) {
    let effect = match kind {
        0 | 4 => match reply::filter(
            if kind == 4 {
                reply::Source::Primary
            } else {
                reply::Source::Report
            },
            bytes,
        ) {
            Some(reply) => reply,
            None => return,
        },
        1 => Effect::Bell,
        2 => Effect::Title(String::from_utf8_lossy(bytes).into_owned()),
        5 if bytes.len() == 10 => {
            let word = |i: usize| u32::from_le_bytes([bytes[i], bytes[i + 1], bytes[i + 2], 0]);
            effects.push(Signal::Action {
                op: bytes[0],
                id: u16::from_le_bytes([bytes[1], bytes[2]]),
                enabled: bytes[3] != 0,
                changed: word(4),
                state: word(7),
            });
            return;
        }
        6 if bytes.len() == 259 * 3 => {
            let mut colors = Box::new([[0; 3]; 259]);
            colors.copy_from_slice(bytes.as_chunks::<3>().0);
            effects.push(Signal::Colors(colors));
            return;
        }
        _ => {
            effects.push(Signal::Failed);
            return;
        }
    };
    effects.push(Signal::Host(effect));
}

#[cfg(test)]
thread_local! {
    /// The next resize on this thread fails, as if memory had run out.
    pub static FAIL_RESIZE: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
}

fn check(ok: bool) -> Result<()> {
    ok.then_some(()).ok_or(Error::Native)
}

// Neither handle can be cloned, sent or shared. The only destructor owns
// the matching resource. Tracked references may outlive their terminal.
pub(super) struct Native {
    handle: NonNull<c_void>,
    dcs: reply::Dcs,
    // It belongs to the primary screen, including while that is inactive.
    pub(super) reading: Option<Mark>,
    /// The first row of a program on the primary screen. None if history did
    /// not hold it any more, so that all rows are its own.
    pub(super) begins: Option<Mark>,
}
// SAFETY: The handle owns the terminal, renderer and tracked top. Both
// supported targets use the C allocator. All callbacks are synchronous,
// and no Rust borrow survives a call. Ownership may move between calls,
// but sharing still requires external serialization.
unsafe impl Send for Native {}

pub(super) struct Mark(NonNull<c_void>);
impl Drop for Native {
    fn drop(&mut self) {
        (self.reading, self.begins) = (None, None);
        unsafe { vt_free(self.handle.as_ptr()) }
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

// The C accessor writes into caller storage. Reuse one buffer across
// the window and take ownership only on the first occurrence of a URI.
#[derive(Default)]
pub(super) struct Links {
    scratch: Vec<u8>,
    indices: HashMap<Vec<u8>, usize>,
}

impl Links {
    fn intern(&mut self, len: usize, budget: &mut usize) -> Result<usize> {
        let uri = &self.scratch[..len];
        if let Some(&index) = self.indices.get(uri) {
            return Ok(index);
        }
        *budget = budget.checked_sub(len).ok_or(Error::Limit)?;
        let index = self.indices.len();
        self.indices.insert(uri.to_vec(), index);
        Ok(index)
    }

    pub fn finish(self) -> Vec<Vec<u8>> {
        let mut links = vec![Vec::new(); self.indices.len()];
        for (uri, index) in self.indices {
            links[index] = uri;
        }
        links
    }
}

impl Native {
    pub fn ground(&self) -> bool {
        unsafe { vt_ground(self.handle.as_ptr()) }
    }
    pub fn checkpoint(&mut self, limit: usize) -> Result<Box<[u8]>> {
        let mut len = 0;
        let v = self.handle.as_ptr();
        // Encoding is synchronous and the terminal is exclusively borrowed.
        check(unsafe { vt_checkpoint(v, std::ptr::null_mut(), 0, &mut len) })?;
        if len == 0 || len > limit {
            return Err(Error::Limit);
        }
        let mut out = vec![0; len].into_boxed_slice();
        check(
            unsafe { vt_checkpoint(v, out.as_mut_ptr(), out.len(), &mut len) } && len == out.len(),
        )?;
        Ok(out)
    }

    pub fn restore(bytes: &[u8]) -> Result<Self> {
        // Only a private, immutable snapshot is accepted. The decoder
        // releases the borrowed slice before returning a new owned handle.
        let raw = unsafe { vt_restore(bytes.as_ptr(), bytes.len(), emit) };
        Ok(Self {
            handle: NonNull::new(raw).ok_or(Error::Native)?,
            dcs: reply::Dcs::default(),
            reading: None,
            begins: None,
        })
    }

    pub fn pen(&self) -> Result<Style> {
        let mut raw = RawCell::default();
        check(unsafe { vt_pen(self.handle.as_ptr(), &mut raw) })?;
        Ok(Style {
            fg: raw.fg,
            bg: raw.bg,
            underline: raw.underline,
            flags: raw.flags,
            protected: false,
        })
    }

    pub fn new(size: Size, history: usize) -> Result<Self> {
        let ptr = unsafe { vt_new(size.cols, size.rows, history, emit) };
        let mut engine = Self {
            handle: NonNull::new(ptr).ok_or(Error::Native)?,
            dcs: reply::Dcs::default(),
            reading: None,
            begins: None,
        };
        engine.resize(size, &mut Vec::new())?;
        Ok(engine)
    }
    pub fn resize(&mut self, size: Size, events: &mut Vec<Signal>) -> Result<()> {
        #[cfg(test)]
        check(!FAIL_RESIZE.take())?;
        check(unsafe {
            vt_resize(
                self.handle.as_ptr(),
                std::ptr::from_mut(events).cast(),
                size.cols,
                size.rows,
                size.cell_width.into(),
                size.cell_height.into(),
            )
        })
    }
    pub fn limit(&mut self, history: usize) -> Result<()> {
        check(unsafe { vt_limit(self.handle.as_ptr(), history) })
    }
    pub fn set_palette(&mut self, colors: &Palette) -> Result<()> {
        check(unsafe { vt_palette(self.handle.as_ptr(), colors.as_ptr()) })
    }
    pub fn screen(&self) -> Result<(usize, bool)> {
        let (mut history, mut alt) = (0, false);
        check(
            unsafe { vt_screen(self.handle.as_ptr(), &mut history, &mut alt) }
                && history <= i32::MAX as usize,
        )?;
        Ok((history, alt))
    }
    pub fn primary_only(&mut self, enabled: bool) {
        unsafe { vt_primary_only(self.handle.as_ptr(), enabled) }
    }
    pub fn pull_history(&mut self, enabled: bool) -> Result<()> {
        check(unsafe { vt_pull_history(self.handle.as_ptr(), enabled) })
    }
    pub fn directory_mark(&self) -> Option<Mark> {
        NonNull::new(unsafe { vt_directory_mark(self.handle.as_ptr()) }).map(Mark)
    }
    pub fn mark_row(&mut self, row: u16) -> Result<()> {
        check(unsafe { vt_mark_row(self.handle.as_ptr(), row) })
    }
    pub fn row_shift(&self, origin: usize) -> Option<usize> {
        let mut y = 0;
        unsafe { vt_mark_y(self.handle.as_ptr(), &mut y) }
            .then(|| origin.saturating_sub(y as usize))
    }
    pub fn track(&self, x: u16, y: u32) -> Result<Mark> {
        NonNull::new(unsafe { vt_track(self.handle.as_ptr(), x, y) })
            .map(Mark)
            .ok_or(Error::Native)
    }
    pub fn cursor_row(&self) -> Result<u16> {
        let mut y = 0;
        check(unsafe { vt_cursor_row(self.handle.as_ptr(), &mut y) })?;
        Ok(y)
    }
    /// Whether a program says that it is in the middle of an update.
    pub fn updates(&self) -> bool {
        unsafe { vt_updates(self.handle.as_ptr()) }
    }
    /// The first column with text in a row of the screen, from `x` on and
    /// before `end`.
    pub fn text(&self, mut x: u16, y: u16, end: u16) -> Option<u16> {
        unsafe { vt_text(self.handle.as_ptr(), &mut x, y, end) }.then_some(x)
    }
    pub fn view(&mut self) -> Result<View> {
        // All fields are integers, including the ten mode flags.
        let mut view: View = unsafe { std::mem::zeroed() };
        check(unsafe { vt_view(self.handle.as_ptr(), &mut view) })?;
        Ok(view)
    }
    pub fn stamps(&mut self, first: u16, rows: &mut [RowStamp]) -> Result<()> {
        // The iterator writes at most rows.len() values into this owned slice.
        check(unsafe { vt_stamps(self.handle.as_ptr(), first, rows.as_mut_ptr(), rows.len()) })
    }
    pub fn set_cursor_shape(&mut self, shape: u8) {
        unsafe { vt_set_cursor_shape(self.handle.as_ptr(), shape) }
    }
    pub fn input_state(&self) -> u32 {
        unsafe { vt_input_state(self.handle.as_ptr()) }
    }
    pub fn frame_revisions(&self) -> [u64; 3] {
        let mut out = [0; 3];
        // The bridge writes exactly three counters into caller storage.
        unsafe { vt_frame_revisions(self.handle.as_ptr(), out.as_mut_ptr()) }
        out
    }
    pub fn clean(&mut self) -> Result<()> {
        check(unsafe { vt_clean(self.handle.as_ptr()) })
    }
    pub fn write(
        &mut self,
        bytes: &[u8],
        events: &mut Vec<Signal>,
    ) -> Result<(usize, Option<Osc>)> {
        let first_event = events.len();
        let mut used = 0;
        let rc = unsafe {
            vt_write(
                self.handle.as_ptr(),
                std::ptr::from_mut(events).cast(),
                bytes.as_ptr(),
                bytes.len(),
                &mut used,
            )
        };
        check(rc >= 0 && (1..=bytes.len()).contains(&used))?;
        if let Some(effect) = self.dcs.advance(&bytes[..used], rc == 2) {
            // Later bytes in this write can already have emitted other effects.
            events.insert(first_event, Signal::Host(effect));
        }
        Ok((
            used,
            match rc {
                1 => Some(Osc::new(true)),
                3 => Some(Osc::discard()),
                _ => None,
            },
        ))
    }
    pub fn local_reset(&mut self, bytes: &[u8], events: &mut Vec<Signal>) {
        self.dcs = reply::Dcs::default();
        unsafe {
            vt_local_reset(
                self.handle.as_ptr(),
                std::ptr::from_mut(events).cast(),
                bytes.as_ptr(),
                bytes.len(),
            )
        }
    }
    pub fn complete(&mut self, bytes: &[u8], events: &mut Vec<Signal>) {
        self.dcs = reply::Dcs::default();
        unsafe {
            vt_complete(
                self.handle.as_ptr(),
                std::ptr::from_mut(events).cast(),
                bytes.as_ptr(),
                bytes.len(),
            )
        }
    }
    /// Apply complete commands that the caller made up itself. The owner
    /// settles the result as part of a larger change, so nothing is reported.
    pub fn local(&mut self, bytes: &[u8]) {
        unsafe {
            vt_complete(
                self.handle.as_ptr(),
                std::ptr::null_mut(),
                bytes.as_ptr(),
                bytes.len(),
            )
        }
    }
    pub fn row(
        &self,
        y: u32,
        cols: u16,
        budget: &mut usize,
        links: Option<&mut Links>,
    ) -> Result<Row> {
        let mut cells = Vec::with_capacity(cols.into());
        let wrapped = self.visit_row(
            y,
            cols,
            budget,
            links,
            |x, width, style, link_index, chars| {
                let text = chars
                    .iter()
                    .map(|&c| char::from_u32(c).ok_or(Error::Native))
                    .collect::<Result<String>>()?;
                cells.push(Cell {
                    col: x,
                    text,
                    width,
                    style,
                    link_index,
                });
                Ok(())
            },
        )?;
        Ok(Row::new(wrapped, cells))
    }

    pub fn visit_row(
        &self,
        y: u32,
        cols: u16,
        budget: &mut usize,
        mut links: Option<&mut Links>,
        mut visit: impl FnMut(u16, Width, Style, Option<usize>, &[u32]) -> Result<()>,
    ) -> Result<bool> {
        let mut wrapped = false;
        let mut chars = vec![0u32; 8];
        for x in 0..cols {
            let mut raw = RawCell::default();
            loop {
                let (uri, bytes) = match links.as_deref_mut() {
                    Some(table) => (table.scratch.as_mut_ptr(), table.scratch.len()),
                    None => (std::ptr::null_mut(), 0),
                };
                // Both output buffers are valid for their indicated capacities.
                // The bridge resolves a fresh grid reference on every attempt.
                let rc = unsafe {
                    vt_cell(
                        self.handle.as_ptr(),
                        x,
                        y,
                        &mut raw,
                        chars.as_mut_ptr(),
                        chars.len(),
                        uri,
                        bytes,
                    )
                };
                if rc == 0 {
                    break;
                }
                check(rc == 1 && (raw.chars > chars.len() || raw.uri > bytes))?;
                if raw.chars > *budget / 4 || raw.uri > 8 << 20 {
                    return Err(Error::Limit);
                }
                chars.resize(raw.chars.max(chars.len()), 0);
                if raw.uri > bytes {
                    links
                        .as_deref_mut()
                        .ok_or(Error::Native)?
                        .scratch
                        .resize(raw.uri, 0);
                }
            }
            *budget = budget.checked_sub(raw.chars * 4).ok_or(Error::Limit)?;
            if x == 0 {
                wrapped = raw.wrap != 0;
            }
            let width = match raw.wide {
                0 => Width::Single,
                1 => Width::Double,
                2 => Width::Tail,
                3 => Width::Padding,
                _ => return Err(Error::Native),
            };
            let link = if raw.uri == 0 {
                None
            } else {
                Some(
                    links
                        .as_deref_mut()
                        .ok_or(Error::Native)?
                        .intern(raw.uri, budget)?,
                )
            };
            let style = Style {
                fg: raw.fg,
                bg: raw.bg,
                underline: raw.underline,
                flags: raw.flags,
                protected: raw.protected != 0,
            };
            visit(x, width, style, link, &chars[..raw.chars])?;
        }
        Ok(wrapped)
    }
}

#[cfg(feature = "replay")]
impl Terminal {
    pub fn history_probe(&self) -> Result<(usize, u64, u64)> {
        Ok((self.engine()?.screen()?.0, self.epoch, self.shift))
    }

    pub fn input_probe(&self) -> Result<Vec<Vec<u8>>> {
        unsafe extern "C" {
            fn vt_probe_terminal(v: Handle) -> Handle;
            fn vt_probe_input(t: Handle, i: u32, out: *mut u8, cap: usize, len: *mut usize)
            -> bool;
        }
        let v = self.engine()?;
        let term = unsafe { vt_probe_terminal(v.handle.as_ptr()) };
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

#[test]
fn host_capability_replies() {
    let size = Size {
        cols: 20,
        rows: 5,
        cell_width: 8,
        cell_height: 16,
    };
    let cases: &[(&[u8], &[u8])] = &[
        (b"\x1b[c", b"\x1b[?64;1;2;6;9;15;18;21;22c"),
        (b"\x1b\x9bc", b""),
        (b"\x1b\x9b0c\x1b\x9b5n\x1b\x9b6n", b""),
        (b"\x1b\x9d10;?\x07\x1b\x90+q436F\x1b\\", b""),
        (b"\x1b\x90$q\"p\x1b\\\x1b\x9b?7$p\x1b[5n", b"\x1b[0n"),
        (b"\x1b[>0c", b"\x1b[>41;320;0c"),
        (b"\x1bZ\x1b[c\x1bZ", b"\x1b[?64;1;2;6;9;15;18;21;22c"),
        (b"\x05\x1b[?15n\x1b[?26n\x1b[?62n\x1b[?63;42n\x1b[?998n", b""),
        (b"\x1b[?2033h\x1b[?2048h\x1b[4$p\x1b[11t\x1b[13t\x1b[20t\x1b[21t", b""),
        (b"\x1b[14t\x1b[16t\x1b[18t\x1b[19t", b"\x1b[4;80;160t\x1b[6;16;8t\x1b[8;5;20t\x1b[9;5;20t"),
        (b"\x1b[2;5r\x1b[?6h\x1b[6n\x1b[?6n", b"\x1b[1;1R\x1b[?1;1;1R"),
        (b"\x1b[?1049h\x1b[?47$p\x1b[?1049$p", b"\x1b[?47;2$y\x1b[?1049;1$y"),
        (b"\x1b[?1003h\x1b[?1002$p\x1b[?1003$p", b"\x1b[?1002;2$y\x1b[?1003;1$y"),
        (b"\x1b[?2027$p\x1b[?2027h\x1b[?2027$p", b"\x1b[?2027;0$y\x1b[?2027;0$y"),
        (b"\x1b[?2048h\x1b[?2048$p\x1b[?7$p", b"\x1b[?2048;0$y\x1b[?7;1$y"),
        (b"\x1bP$qm\x1b\\\x1bP$qx\x1b\\\x1bP$q\"p\x18", b""),
        (b"\x1bP$q\"p\x1b\\\x1b[5n\x1bP$q\"p\x1b\\", b"\x1bP1$r64;1\"p\x1b\\\x1b[0n\x1bP1$r64;1\"p\x1b\\"),
        (b"\x1bP+q544E;524742;436F;5A5A\x1b\\", b"\x1bP1+r524742=38\x1b\\\x1bP1+r436F=323536\x1b\\"),
        (b"\x1b]4;1;?\x07\x1b]21;foreground=?\x1b\\\x1b]52;c;?\x07", b""),
        (b"\x1b]10;?;?;?\x07", b"\x1b]10;rgb:ffff/ffff/ffff\x07\x1b]11;rgb:0000/0000/0000\x07\x1b]12;rgb:ffff/ffff/ffff\x07"),
        (b"\x1b]11;?\x1b\\", b"\x1b]11;rgb:0000/0000/0000\x1b\\"),
        (b"\x1b[?u", b""),
        (b"\x1b[>3u\x1b[?u", b""),
        (b"\x1b[=c", b""),
        (b"\x1b[1c", b""),
        (b"\x1b[01;0c\x1b[0c", b"\x1b[?64;1;2;6;9;15;18;21;22c"),
        (b"\x1bP$q>4m\x1b\\", b""),
        (b"\x1b[>q", b""),
        (b"\x1b[?4m", b""),
        (b"\x1b[>4;2m\x1b[?4m", b""),
        (b"\x1b[>q\x1b[6n\x1b[?4m\x1b[5n", b"\x1b[1;1R\x1b[0n"),
    ];
    for &(query, expected) in cases {
        for chunk_size in [1, 2, query.len()] {
            let mut t = Terminal::new(size, 2000).unwrap();
            let mut replies = Vec::new();
            let mut seq = 0;
            for chunk in query.chunks(chunk_size) {
                for event in t.feed(chunk).unwrap().events {
                    seq += 1;
                    assert_eq!(event.sequence, seq);
                    let Effect::Reply(data) = event.effect else {
                        panic!("unexpected effect")
                    };
                    replies.extend(data);
                }
            }
            assert_eq!(replies, expected, "{query:?} chunk {chunk_size}");
            if query.starts_with(b"\x1b[?2033h") {
                let resized = t.resize(Size { rows: 6, ..size }, None).unwrap();
                assert!(resized.events.is_empty());
            }
        }
    }
}
