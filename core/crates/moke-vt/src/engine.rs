// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Publication boundary shared by frame readers and interaction requests.
//! Frame assembly, publication and view-local interactions.

use super::{Error, Result, Terminal};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VtFrameStamp {
    pub session_id: String,
    pub binding: i64,
    pub frame_id: i64,
    pub alternate: bool,
    pub screen_epoch: i64,
    pub layout_epoch: i64,
    pub history_generation: i64,
    pub shift: i64,
    pub text_version: i64,
    pub view_revision: i64,
    pub window_id: i64,
    pub first_row: i32,
    pub row_count: i32,
    pub columns: i32,
    pub terminal_rows: i32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VtFrameRequest {
    pub session_id: String,
    pub binding: i64,
    pub window_id: i64,
    pub first_row: i32,
    /// The `shift` that `first_row` was counted with. What has moved up since,
    /// or out of the history, is followed there. `None` counts from now.
    pub shift: Option<i64>,
    /// Rows wanted besides as many as the screen has. The last one is at most
    /// the last of the screen.
    pub extra_rows: u32,
    pub base_id: i64,
    pub pending_id: i64,
    pub part: u32,
}

mod anchor;
pub use anchor::{
    Basis, FrameCell, GridAnchor, Held, Kind, Origin, Outcome, Place, Probe, Reading, Reject,
};
mod events;
pub use events::*;
pub(crate) mod input;
pub use input::*;
mod overlay;
mod paint;
mod shadow;
pub use shadow::{Shadow, ShadowCell};
mod symbols;
mod wire;
use crate::native::RowStamp;
pub use overlay::{Find, FindResult, Overlay, Selection};
use overlay::{Mark, Overlays};
use std::sync::Arc;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
struct Cursor {
    row: i32,
    col: i32,
    shape: u8,
}

struct FrameRow {
    stamp: RowStamp,
    marks: Vec<Mark>,
    payload: Arc<[u8]>,
    source: Option<i32>,
    /// The terminal's own content of the row, see `anchor::Digest`.
    digest: u64,
}
struct Snapshot {
    stamp: VtFrameStamp,
    base_id: i64,
    sequence: i64,
    palette_version: i64,
    input_generation: i64,
    encoding_revision: i64,
    history: i32,
    cursor: Cursor,
    flags: u8,
    palette: [u32; 259],
    selection: Option<anchor::Record>,
    rows: Vec<FrameRow>,
}
/// No native references. Serialization may run on another worker.
#[derive(Clone)]
pub struct FrozenFrame {
    snapshot: Arc<Snapshot>,
    parts: Arc<[std::ops::Range<usize>]>,
}
impl FrozenFrame {
    pub fn stamp(&self) -> &VtFrameStamp {
        &self.snapshot.stamp
    }
    pub fn retained_bytes(&self) -> usize {
        self.snapshot
            .rows
            .iter()
            .map(|row| {
                row.payload.len()
                    + std::mem::size_of::<FrameRow>()
                    + row.marks.len() * std::mem::size_of::<Mark>()
            })
            .sum::<usize>()
            + 2048
            + self.snapshot.stamp.session_id.len()
    }
    pub fn part(&self, index: u32) -> Result<Vec<u8>> {
        if index as usize >= self.parts.len() {
            return Err(Error::Bounds);
        }
        Ok(self.snapshot.part(index as usize, &self.parts))
    }
}

struct Candidate {
    snapshot: Snapshot,
    request: VtFrameRequest,
    parts: Vec<std::ops::Range<usize>>,
    next: usize,
    version: u64,
}
#[derive(Default)]
pub(super) struct Frames {
    published: Option<Arc<Snapshot>>,
    frozen: Option<FrozenFrame>,
    candidate: Option<Candidate>,
    session: Option<String>,
    binding: i64,
    detached_through: i64,
    next_id: i64,
    pub(super) text_version: i64,
    view_revision: i64,
    layout_epoch: i64,
    shift: u64,
    epoch: u64,
    palette_version: i64,
    dirty_valid: bool,
    full_required: bool,
    overlays: Overlays,
    selections: anchor::Selections,
    shadow: Option<Shadow>,
}
impl Frames {
    pub(super) fn invalidate_dirty_baseline(&mut self) {
        self.dirty_valid = false;
    }
    pub(super) fn changed(&mut self, epoch: u64, shift: u64, depth: usize) {
        if self.candidate.take().is_some() {
            self.full_required = true;
        }
        if self.epoch != epoch {
            self.overlays.invalidate_coordinates();
            self.shadow = None;
            self.layout_epoch += 1;
        } else {
            self.overlays.shift(shift.saturating_sub(self.shift), depth);
        }
        self.text_version += 1;
        self.epoch = epoch;
        self.shift = shift;
    }
    fn assert_current(&self, stamp: &VtFrameStamp) -> Result<()> {
        if self.published.as_ref().is_none_or(|p| p.stamp != *stamp)
            || stamp.text_version != self.text_version
            || stamp.view_revision != self.view_revision
        {
            return Err(Error::Stale);
        }
        Ok(())
    }
    /// Replace what is shown over the screen. Its text stays the same.
    fn cast(&mut self, shadow: Option<Shadow>) {
        let shadow = shadow.filter(Shadow::bounded);
        if self.shadow != shadow {
            self.shadow = shadow;
            self.redraw();
        }
    }
    pub(crate) fn redraw(&mut self) {
        self.view_revision += 1;
        if self.candidate.take().is_some() {
            self.full_required = true;
        }
    }
}

impl VtFrameStamp {
    fn compatible(&self, old: &Self) -> bool {
        self.session_id == old.session_id
            && self.binding == old.binding
            && self.window_id == old.window_id
            && self.alternate == old.alternate
            && self.screen_epoch == old.screen_epoch
            && self.layout_epoch == old.layout_epoch
            && self.history_generation == old.history_generation
            && self.shift >= old.shift
            && self.columns == old.columns
            && self.terminal_rows == old.terminal_rows
    }

    /// Resolve a translated row against the last published window. The caller
    /// must also verify row identity, contents, palette and overlays.
    pub fn source_row(&self, old: &Self, index: i32) -> Option<i32> {
        if !self.compatible(old) || !(0..self.row_count).contains(&index) {
            return None;
        }
        let source = i128::from(index) + i128::from(self.first_row) - i128::from(old.first_row)
            + i128::from(self.shift)
            - i128::from(old.shift);
        (0..i128::from(old.row_count))
            .contains(&source)
            .then_some(source as i32)
    }
}
impl Snapshot {
    fn row_cursor(&self, y: i32) -> Option<Cursor> {
        (self.cursor.row == y && self.flags & 1 != 0).then_some(self.cursor)
    }
}

impl Terminal {
    fn assemble(&mut self, request: &VtFrameRequest) -> Result<Candidate> {
        self.assemble_bounded(request, 64 << 20, |_| Ok(()))
    }
    fn assemble_bounded(
        &mut self,
        request: &VtFrameRequest,
        limit: usize,
        mut charge: impl FnMut(usize) -> Result<()>,
    ) -> Result<Candidate> {
        let (raw, alternate) = self.screen;
        let history = self.depth(raw, alternate) as i32;
        let rows = i32::from(self.size.rows);
        let first = match request.shift {
            None => request.first_row,
            Some(then) => {
                let moved = (self.shift as i64).saturating_sub(then).max(0);
                let first = i64::from(request.first_row).saturating_sub(moved);
                first.max((-history).into()) as i32
            }
        };
        let cols = self.size.cols;
        if request.session_id.is_empty()
            || request.binding <= 0
            || request.window_id < 0
            || request.base_id < 0
            || first > 0
            || first < -history
            || request.extra_rows > first.unsigned_abs()
        {
            return Err(Error::Bounds);
        }
        if request.session_id.len() > 4096 {
            return Err(Error::Limit);
        }
        let count = rows + request.extra_rows as i32;
        if count as usize * usize::from(cols) > 1_048_576 {
            return Err(Error::Limit);
        }
        self.recheck_selection();
        self.recheck_boundaries()?;
        let blank_first = self.drops_blank_rows();
        let f = &mut self.frames;
        if f.session
            .as_ref()
            .is_some_and(|id| id != &request.session_id)
            || request.binding < f.binding
            || request.binding <= f.detached_through
        {
            return Err(Error::Stale);
        }
        let native = self.native.as_mut().ok_or(Error::Closed)?;
        let view = native.view()?;
        let palette = view
            .colors
            .map(|[r, g, b]| u32::from_be_bytes([255, r, g, b]));
        let cursor = Cursor {
            row: i32::from(view.y),
            col: i32::from(view.x),
            shape: match view.shape {
                0 => 2,
                2 => 1,
                1 | 3 => 0,
                _ => return Err(Error::Native),
            },
        };
        if cursor.row >= rows || cursor.col >= i32::from(cols) {
            return Err(Error::Native);
        }
        let cursor = match f.shadow.as_ref().and_then(|s| s.cursor) {
            None => cursor,
            Some(p) if (0..rows).contains(&p.row) && p.col < cols => Cursor {
                row: p.row,
                col: p.col.into(),
                ..cursor
            },
            Some(_) => return Err(Error::Native),
        };
        // Bit 4 requires explicit cluster symbol flags. Bit 5 says that blank
        // rows leave a lower screen first even below a program. Blink stays off.
        let flags = view.visible
            | (view.modes[9] << 2)
            | (u8::from(input::mouse(native.input_state()) != 0) << 3)
            | (1 << 4)
            | (u8::from(blank_first) << 5);
        let new_binding = request.binding != f.binding;
        let id = f.next_id.checked_add(1).ok_or(Error::Limit)?;
        let stamp = VtFrameStamp {
            session_id: request.session_id.clone(),
            binding: request.binding,
            window_id: request.window_id,
            frame_id: id,
            alternate,
            screen_epoch: self.life.screen_epoch,
            layout_epoch: f.layout_epoch,
            history_generation: self.life.generation[alternate as usize],
            shift: self.shift as i64,
            text_version: f.text_version,
            view_revision: f.view_revision + i64::from(new_binding),
            first_row: first,
            row_count: count,
            columns: cols.into(),
            terminal_rows: rows,
        };
        let old = f.published.as_ref();
        let [input, encoding, _] = native.frame_revisions();
        let palette_version = f.palette_version;
        let base = old.filter(|p| {
            !f.full_required
                && p.stamp.frame_id == request.base_id
                && stamp.compatible(&p.stamp)
                && p.palette_version == palette_version
                && p.palette == palette
                && (p.flags ^ flags) & 4 == 0
        });
        charge(2048 + request.session_id.len() + count as usize * std::mem::size_of::<FrameRow>())?;
        let mut snapshot = Snapshot {
            stamp,
            base_id: base.map_or(0, |p| p.stamp.frame_id),
            sequence: self.sequence as i64,
            palette_version,
            history,
            cursor,
            flags,
            palette,
            selection: if new_binding { None } else { f.record() },
            rows: Vec::with_capacity(count as usize),
            input_generation: input as i64,
            encoding_revision: encoding as i64,
        };
        let mut stamps = vec![RowStamp::default(); count as usize];
        let past = (-first) as usize;
        if past < stamps.len() {
            native.stamps(0, &mut stamps[past..])?;
        }
        let mut writer = wire::Writer::default();
        let mut retained = 0usize;
        for (i, stamp) in stamps.into_iter().enumerate() {
            let y = first + i as i32;
            let marks = if new_binding {
                vec![]
            } else {
                f.overlays.marks(y)
            };
            let active = snapshot.row_cursor(y);
            let shadow = f.shadow.as_ref().map_or_else(Vec::new, |s| s.row(y));
            let previous = base.and_then(|p| {
                let source = snapshot.stamp.source_row(&p.stamp, i as i32)?;
                let old_y = p.stamp.first_row + source;
                let row = &p.rows[source as usize];
                if p.row_cursor(old_y) != active || row.marks != marks {
                    return None;
                }
                // Nothing in the terminal tells that cells over a row changed.
                let verified = row.payload[0] & wire::SHADOWED == 0
                    && shadow.is_empty()
                    && (p.stamp.text_version == f.text_version
                        || (f.dirty_valid
                            && old_y >= 0
                            && y >= 0
                            && stamp.dirty == 0
                            && stamp.id == row.stamp.id
                            && stamp.wrapped == row.stamp.wrapped
                            && stamp.padded == row.stamp.padded));
                Some((source, row, verified))
            });
            let (payload, source, digest) = if let Some((source, row, true)) = previous {
                (Arc::clone(&row.payload), Some(source), row.digest)
            } else {
                let brush = paint::Brush {
                    palette: &snapshot.palette,
                    reverse: flags & 4 != 0,
                    cursor: active,
                };
                let at = (raw as i64 + i64::from(y)) as u32;
                let (bytes, digest) = writer.row(native, at, cols, &brush, &marks, &shadow)?;
                // History has no reliable RenderState ID. Compare the complete
                // row including its own link table before reusing any bytes.
                if let Some((source, row, _)) = previous
                    && row.payload == bytes
                {
                    (Arc::clone(&row.payload), Some(source), digest)
                } else {
                    (bytes, None, digest)
                }
            };
            retained += payload.len() + 4;
            if retained > limit.min(64 << 20) {
                return Err(Error::Limit);
            }
            charge(payload.len() + marks.len() * std::mem::size_of::<Mark>())?;
            snapshot.rows.push(FrameRow {
                stamp,
                marks,
                payload,
                source,
                digest,
            });
        }
        let parts = snapshot.split()?;
        f.session.get_or_insert_with(|| request.session_id.clone());
        f.next_id = id;
        Ok(Candidate {
            snapshot,
            parts,
            next: 0,
            request: request.clone(),
            version: self.version,
        })
    }

    /// The style that the peer writes with now.
    pub fn pen(&self) -> Result<crate::Style> {
        self.engine()?.pen()
    }

    /// A frame that cannot be made with a shadow has to be made without it,
    /// as a whole: its cursor and its other rows show the same expectation.
    /// Such a frame fails with `Native` or `Limit`.
    pub fn shadowed(&self) -> bool {
        self.shadow().is_some()
    }
    pub fn shadow(&self) -> Option<&Shadow> {
        self.frames.shadow.as_ref()
    }

    pub fn frame_part(&mut self, request: VtFrameRequest) -> Result<Vec<u8>> {
        if self.frames.frozen.is_some() {
            return Err(Error::Stale);
        }
        self.engine()?;
        let mut candidate = if request.part == 0 && request.pending_id == 0 {
            if self.frames.candidate.take().is_some() {
                self.frames.full_required = true;
            }
            self.assemble(&request)?
        } else {
            let c = self.frames.candidate.take().ok_or(Error::Stale)?;
            let mut expected = c.request.clone();
            expected.part = c.next as u32;
            expected.pending_id = c.snapshot.stamp.frame_id;
            if expected != request || c.next >= c.parts.len() || c.version != self.version {
                self.frames.full_required = true;
                return Err(Error::Stale);
            }
            c
        };
        let bytes = candidate.snapshot.part(candidate.next, &candidate.parts);
        candidate.next += 1;
        self.frames.candidate = Some(candidate);
        Ok(bytes)
    }

    pub fn publish_frame(&mut self, stamp: VtFrameStamp) -> Result<()> {
        self.engine()?;
        let f = &mut self.frames;
        let c = f.candidate.take().ok_or(Error::Stale)?;
        f.full_required = true;
        if c.snapshot.stamp != stamp || c.next != c.parts.len() || c.version != self.version {
            return Err(Error::Stale);
        }
        self.native.as_mut().ok_or(Error::Closed)?.clean()?;
        self.exported = None;
        let replaced = f.binding > 0 && f.binding != stamp.binding;
        if f.binding != stamp.binding {
            f.overlays = Overlays::default();
            f.rebind();
        }
        f.session = Some(stamp.session_id);
        f.binding = stamp.binding;
        f.view_revision = stamp.view_revision;
        f.remember(&c.snapshot);
        f.published = Some(Arc::new(c.snapshot));
        f.dirty_valid = true;
        f.full_required = false;
        if replaced {
            self.revoke_visibility()
        }
        Ok(())
    }

    /// Split the dirty generations here. Later writes belong to the next
    /// capture, even if the consumer has only read the first part.
    pub fn freeze_frame(&mut self, request: VtFrameRequest, limit: usize) -> Result<FrozenFrame> {
        self.freeze_charged(request, limit, |_| Ok(()))
    }

    /// Charge only the header and rows being frozen. A failed reservation
    /// leaves both the dirty baseline and the last confirmed frame intact.
    pub fn freeze_charged(
        &mut self,
        request: VtFrameRequest,
        limit: usize,
        charge: impl FnMut(usize) -> Result<()>,
    ) -> Result<FrozenFrame> {
        self.engine()?;
        if self.frames.frozen.is_some()
            || self.frames.candidate.is_some()
            || request.part != 0
            || request.pending_id != 0
        {
            return Err(Error::Stale);
        }
        let candidate = self.assemble_bounded(&request, limit, charge)?;
        self.native.as_mut().ok_or(Error::Closed)?.clean()?;
        self.exported = None;
        let f = &mut self.frames;
        if f.binding != request.binding {
            f.published = None;
            f.overlays = Overlays::default();
            f.rebind();
            f.view_revision = candidate.snapshot.stamp.view_revision;
            f.binding = request.binding;
        }
        let snapshot = Arc::new(candidate.snapshot);
        let frame = FrozenFrame {
            snapshot,
            parts: candidate.parts.into(),
        };
        f.frozen = Some(frame.clone());
        f.dirty_valid = true;
        f.full_required = false;
        Ok(frame)
    }

    pub fn confirm_frame(&mut self, stamp: &VtFrameStamp) -> Result<()> {
        let f = &mut self.frames;
        if f.published
            .as_ref()
            .is_some_and(|base| base.stamp == *stamp)
        {
            return Ok(());
        }
        let frame = f
            .frozen
            .take_if(|p| p.stamp() == stamp)
            .ok_or(Error::Stale)?;
        f.remember(&frame.snapshot);
        f.published = Some(frame.snapshot);
        Ok(())
    }

    pub fn discard_frame(&mut self, binding: i64, id: i64) -> Result<()> {
        let f = &mut self.frames;
        if !f
            .frozen
            .as_ref()
            .is_some_and(|p| p.stamp().binding == binding && p.stamp().frame_id == id)
        {
            return Err(Error::Stale);
        }
        f.frozen = None;
        f.full_required = true;
        f.dirty_valid = false;
        Ok(())
    }

    pub fn detach_view(&mut self, binding: i64) -> Result<()> {
        self.engine()?;
        let f = &mut self.frames;
        let pending = f
            .candidate
            .as_ref()
            .is_some_and(|c| c.request.binding == binding);
        // Its first request may still be on its way.
        f.detached_through = f.detached_through.max(binding);
        if binding <= 0 || (!pending && binding != f.binding) {
            return Err(Error::Stale);
        }
        f.frozen = None;
        if pending {
            f.candidate = None;
            f.full_required = true;
        }
        f.published = None;
        f.overlays = Overlays::default();
        f.rebind();
        f.redraw();
        self.revoke_visibility();
        Ok(())
    }
}

#[cfg(test)]
mod reference;
#[cfg(test)]
mod tests;

#[cfg(test)]
mod parity;

#[cfg(test)]
#[path = "../../../../scripts/vt-review/golden/observe.rs"]
mod observe;

pub struct RecognitionWindow {
    pub first: i32,
    pub history: i32,
    pub rows: Vec<crate::Row>,
    pub links: Vec<Vec<u8>>,
}
impl Terminal {
    pub fn visible_text(&self, stamp: &VtFrameStamp) -> Result<String> {
        self.engine()?;
        self.frames.assert_current(stamp)?;
        let top = stamp.first_row.max(-(self.history()? as i32));
        let bottom = (stamp.first_row + stamp.row_count).min(i32::from(self.size.rows));
        self.select(
            self.version,
            crate::Point { row: top, col: 0 },
            crate::Point {
                row: bottom - 1,
                col: self.size.cols - 1,
            },
        )
    }

    /// Copy only the recognition neighborhood. The caller holds the session
    /// lock through text classification, including the explicit link hit.
    pub fn recognition_window(
        &self,
        stamp: &VtFrameStamp,
        p: crate::Point,
    ) -> Result<RecognitionWindow> {
        let native = self.engine()?;
        self.frames.assert_current(stamp)?;
        if !(stamp.first_row..stamp.first_row + stamp.row_count).contains(&p.row)
            || p.col >= self.size.cols
        {
            return Err(Error::Bounds);
        }
        let history = self.history()? as i32;
        let count = (65536 / stamp.columns).min(255);
        let end = (p.row + 1 + count / 2).min(stamp.terminal_rows);
        let first = (end - count).max(-history).max(p.row - 127);
        let end = (first + count).min(stamp.terminal_rows).min(p.row + 128);
        let mut links = crate::native::Links::default();
        let mut budget = 8 << 20;
        let mut rows = Vec::new();
        for y in first..end {
            rows.push(native.row(
                (self.screen.0 as i64 + i64::from(y)) as u32,
                self.size.cols,
                &mut budget,
                Some(&mut links),
            )?);
        }
        Ok(RecognitionWindow {
            first,
            history,
            rows,
            links: links.finish(),
        })
    }
}
