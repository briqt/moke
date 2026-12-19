// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later
use super::anchor::{Anchor, Proof};
use super::*;
use crate::{Point, Span, Width, text::Scan};

pub enum Overlay {
    Select(Point, Point),
    Drag { start_handle: bool, point: Point },
    Entity { spans: Vec<Span>, tap: bool },
    Clear,
}
pub struct Selection {
    pub revision: i64,
    pub start: Option<Point>,
    pub end: Option<Point>,
    pub spans: Vec<Span>,
}
pub enum Find {
    Start(String),
    Continue,
    Step(bool),
    Clear,
}
pub struct FindResult {
    pub revision: i64,
    /// The version and basis the rows below were found in.
    pub text_version: i64,
    pub basis: Basis,
    pub complete: bool,
    pub count: u32,
    pub focused: Option<u32>,
    pub target: Option<Point>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) struct Mark {
    pub kind: u8,
    pub start: u16,
    pub end: u16,
}

#[derive(Default)]
pub(super) struct Overlays {
    pub(super) selected: Vec<Span>,
    tap: bool,
    entity: bool,
    /// Present only for selections made through drawn-frame gestures.
    pub(super) anchor: Option<Anchor>,
    /// One per selected span, for anchored selections.
    pub(super) proofs: Vec<Proof>,
    query_id: i64,
    query: String,
    pub(super) refresh_needed: bool,
    pending: Option<Scan>,
    hits: Vec<Vec<Span>>,
    focused: Option<usize>,
    // Only an ordinal survives reflow or a screen change. It is never
    // used as an index into the old (now empty) hit list.
    previous_focus: Option<usize>,
}
impl Overlays {
    pub(super) fn drop_selection(&mut self) {
        self.selected.clear();
        self.tap = false;
        self.entity = false;
        self.anchor = None;
        self.proofs.clear();
    }
    pub(super) fn install(&mut self, spans: Vec<Span>, proofs: Vec<Proof>, anchor: Anchor) {
        self.tap = anchor.kind == super::Kind::Tap;
        self.entity = anchor.kind != super::Kind::Range;
        self.selected = spans;
        self.proofs = proofs;
        self.anchor = Some(anchor);
    }
    pub(super) fn ends(&self) -> Option<(Point, Point)> {
        let a = self.selected.first()?;
        let b = self.selected.last()?;
        Some((
            Point {
                row: a.row,
                col: a.start,
            },
            Point {
                row: b.row,
                col: b.end - 1,
            },
        ))
    }
    pub(super) fn invalidate_coordinates(&mut self) {
        self.drop_selection();
        self.hits.clear();
        self.pending = None;
        self.previous_focus = self.focused.take().or(self.previous_focus);
        self.refresh_needed = !self.query.is_empty();
    }
    pub(super) fn shift(&mut self, delta: u64, depth: usize) {
        if let Some(scan) = &mut self.pending {
            scan.translate_history(delta, depth);
        }
        self.refresh_needed = !self.query.is_empty();
        if delta != 0 {
            // Search results are ordered by their first grid position.
            let lost = self.hits.partition_point(|hit| {
                delta > (i64::from(hit[0].row) + depth as i64).max(0) as u64
            });
            self.hits.drain(..lost);
            self.focused = self.focused.and_then(|i| i.checked_sub(lost));
            for span in self.hits.iter_mut().flatten() {
                span.row -= delta as i32;
            }
        }
        let evicted = |row: i32| delta > (i64::from(row) + depth as i64).max(0) as u64;
        if self.selected.first().is_some_and(|s| evicted(s.row))
            || self.anchor.is_some_and(|a| evicted(a.touch.row))
        {
            self.drop_selection();
        } else {
            for span in &mut self.selected {
                span.row -= delta as i32;
            }
            if let Some(anchor) = &mut self.anchor {
                anchor.touch.row -= delta as i32;
            }
        }
    }
    pub(super) fn marks(&self, y: i32) -> Vec<Mark> {
        let mut v = Vec::<Mark>::new();
        let mut add = |kind, s: &Span| {
            // A repeated match inside a combining cluster paints it once.
            if let Some(last) = v.last_mut()
                && last.kind == kind
                && last.end >= s.start
            {
                last.end = last.end.max(s.end);
                return;
            }
            v.push(Mark {
                kind,
                start: s.start,
                end: s.end,
            })
        };
        let first = self.selected.partition_point(|s| s.row < y);
        for s in self.selected[first..].iter().take_while(|s| s.row == y) {
            add(if self.tap { 3 } else { 0 }, s);
        }
        let first = self.hits.partition_point(|hit| hit[hit.len() - 1].row < y);
        for (i, hit) in self
            .hits
            .iter()
            .enumerate()
            .skip(first)
            .take_while(|(_, hit)| hit[0].row <= y)
        {
            for s in hit.iter().filter(|s| s.row == y) {
                add(if self.focused == Some(i) { 2 } else { 1 }, s);
            }
        }
        v
    }
}

impl Terminal {
    // A repaint can turn either edge of a retained selection into a wide
    // tail without scrolling. Never publish a range bisecting a cluster.
    pub(super) fn recheck_boundaries(&mut self) -> Result<()> {
        let f = &self.frames;
        if f.overlays.selected.is_empty()
            || f.overlays.anchor.is_some()
            || f.published
                .as_ref()
                .is_some_and(|old| old.stamp.text_version == f.text_version)
        {
            return Ok(());
        }
        let mut cached = None;
        for span in &f.overlays.selected {
            if span.start == 0 && span.end == self.size.cols {
                continue;
            }
            if cached.as_ref().is_none_or(|(y, _)| *y != span.row) {
                cached = Some((span.row, self.text_row(self.screen.0, span.row)?));
            }
            let cells = &cached.as_ref().unwrap().1.cells;
            if cells[span.start as usize].width == Width::Tail
                || cells[span.end as usize - 1].width == Width::Double
            {
                self.frames.overlays.drop_selection();
                self.frames.redraw();
                break;
            }
        }
        Ok(())
    }
    fn check_point(&self, p: Point) -> Result<()> {
        if p.col >= self.size.cols
            || p.row < -(self.history()? as i32)
            || p.row >= i32::from(self.size.rows)
        {
            return Err(Error::Bounds);
        }
        Ok(())
    }

    pub(super) fn adjust(&self, mut p: Point, start: bool, drag: bool) -> Result<Point> {
        self.check_point(p)?;
        let row = self.text_row(self.screen.0, p.row)?;
        let end = self.size.cols - 1;
        match (row.cells[p.col as usize].width, start) {
            (Width::Tail, true) => {
                p.col = if drag && p.col < end {
                    p.col + 1
                } else {
                    p.col - 1
                }
            }
            (Width::Double, false) => p.col += 1,
            _ => {}
        }
        Ok(p)
    }

    pub(super) fn range(&self, a: Point, b: Point) -> Result<Vec<Span>> {
        if (a.row, a.col) > (b.row, b.col) {
            return Err(Error::Bounds);
        }
        Ok((a.row..=b.row)
            .map(|row| Span {
                row,
                start: if row == a.row { a.col } else { 0 },
                end: if row == b.row {
                    b.col + 1
                } else {
                    self.size.cols
                },
            })
            .collect())
    }

    /// Recovery only: discard invalid view-local coordinates without
    /// attempting to apply them to a different frame. Keep search intact.
    pub fn discard_selection(&mut self, binding: i64) -> Result<i64> {
        self.engine()?;
        let f = &mut self.frames;
        if f.published
            .as_ref()
            .is_none_or(|p| p.stamp.binding != binding)
        {
            return Err(Error::Stale);
        }
        if !f.overlays.selected.is_empty() {
            f.overlays.drop_selection();
            f.redraw();
        }
        Ok(f.view_revision)
    }

    pub fn update_overlay(&mut self, stamp: &VtFrameStamp, action: Overlay) -> Result<Selection> {
        self.engine()?;
        self.frames.assert_current(stamp)?;
        let entity = matches!(&action, Overlay::Entity { .. });
        let (selected, tap) = match action {
            Overlay::Clear => (vec![], false),
            Overlay::Select(a, b) => {
                let a = self.adjust(a, true, false)?;
                let b = self.adjust(b, false, false)?;
                (self.range(a, b)?, false)
            }
            Overlay::Drag {
                start_handle,
                point,
            } => {
                let (mut a, mut b) = self.frames.overlays.ends().ok_or(Error::Stale)?;
                if start_handle {
                    a = self.adjust(point, true, true)?;
                    // At the opposite handle, keep the whole wide cell instead of crossing it.
                    if point == b && a.col > b.col {
                        a = self.adjust(point, true, false)?;
                    }
                } else {
                    b = self.adjust(point, false, true)?;
                }
                (self.range(a, b)?, false)
            }
            Overlay::Entity { mut spans, tap } => {
                if spans.is_empty() {
                    return Err(Error::Bounds);
                }
                if spans.len() > 65536 {
                    return Err(Error::Limit);
                }
                let mut last = None;
                for span in &mut spans {
                    if span.start >= span.end {
                        return Err(Error::Bounds);
                    }
                    span.start = self
                        .adjust(
                            Point {
                                row: span.row,
                                col: span.start,
                            },
                            true,
                            false,
                        )?
                        .col;
                    span.end =
                        self.adjust(
                            Point {
                                row: span.row,
                                col: span.end - 1,
                            },
                            false,
                            false,
                        )?
                        .col + 1;
                    if last.is_some_and(|p| p > (span.row, span.start)) {
                        return Err(Error::Bounds);
                    }
                    last = Some((span.row, span.end));
                }
                (spans, tap)
            }
        };
        let overlays = &mut self.frames.overlays;
        if !tap || overlays.tap || overlays.selected.is_empty() {
            overlays.drop_selection();
            overlays.selected = selected;
            overlays.tap = tap;
            overlays.entity = entity;
        }
        let ends = overlays.ends();
        let spans = overlays.selected.clone();
        self.frames.redraw();
        Ok(Selection {
            revision: self.frames.view_revision,
            start: ends.map(|p| p.0),
            end: ends.map(|p| p.1),
            spans,
        })
    }

    pub fn copy_selection(&self, stamp: &VtFrameStamp) -> Result<String> {
        self.engine()?;
        self.frames.assert_current(stamp)?;
        self.selected_text()
    }

    pub(super) fn selected_text(&self) -> Result<String> {
        let (a, b) = self.frames.overlays.ends().ok_or(Error::Stale)?;
        if !self.frames.overlays.entity {
            return self.select(self.version, a, b);
        }
        let mut text = String::new();
        for s in &self.frames.overlays.selected {
            let row = self.text_row(self.screen.0, s.row)?;
            for cell in &row.cells[s.start as usize..s.end as usize] {
                if matches!(cell.width, Width::Single | Width::Double) {
                    if cell.text.is_empty() {
                        text.push(' ');
                    } else {
                        text.push_str(&cell.text);
                    }
                }
                if text.len() > 8 << 20 {
                    return Err(Error::Limit);
                }
            }
        }
        Ok(text)
    }

    pub fn find_text(&mut self, stamp: &VtFrameStamp, id: i64, action: Find) -> Result<FindResult> {
        self.engine()?;
        self.frames.assert_current(stamp)?;
        self.find(id, action)
    }

    /// For a view that may still draw an older frame: the binding only needs
    /// a confirmed base frame. Pages continue across output; the result's
    /// rows refer to its basis.
    pub fn find_bound(&mut self, binding: i64, id: i64, action: Find) -> Result<FindResult> {
        self.engine()?;
        if !self.frames.bound(binding) {
            return Err(Error::Stale);
        }
        self.find(id, action)
    }

    fn find(&mut self, id: i64, action: Find) -> Result<FindResult> {
        if id <= 0 || id < self.frames.overlays.query_id {
            return Err(Error::Stale);
        }
        let continuing = matches!(action, Find::Continue);
        match action {
            Find::Start(query) => {
                if query.len() > 32768 {
                    return Err(Error::Limit);
                }
                let job = if query.is_empty() {
                    None
                } else {
                    Some(Scan::new(self, &query)?)
                };
                let overlay = &mut self.frames.overlays;
                if overlay.query != query || query.is_empty() {
                    overlay.hits.clear();
                    overlay.focused = None;
                    overlay.previous_focus = None;
                }
                overlay.query = query;
                overlay.pending = job;
                overlay.refresh_needed = false;
                overlay.query_id = id;
            }
            Find::Clear => {
                let overlay = &mut self.frames.overlays;
                overlay.query_id = id;
                overlay.pending = None;
                overlay.query.clear();
                overlay.refresh_needed = false;
                overlay.hits.clear();
                overlay.focused = None;
                overlay.previous_focus = None;
            }
            Find::Continue | Find::Step(_) if id != self.frames.overlays.query_id => {
                return Err(Error::Stale);
            }
            Find::Continue => {
                if self.frames.overlays.pending.is_none() {
                    return Err(Error::Stale);
                }
            }
            Find::Step(forward) => {
                let overlay = &mut self.frames.overlays;
                if overlay.pending.is_some() {
                    return Err(Error::Stale);
                }
                let n = overlay.hits.len();
                if let Some(i) = overlay.focused {
                    overlay.focused = Some(if forward {
                        (i + 1) % n
                    } else {
                        (i + n - 1) % n
                    });
                }
            }
        }
        if let Some(mut scan) = self.frames.overlays.pending.take() {
            let done = scan.advance(self)?;
            if scan.matches.len() > 1_048_576 {
                return Err(Error::Limit);
            }
            if done {
                let overlay = &mut self.frames.overlays;
                let previous = overlay.previous_focus.take();
                overlay.focused = scan.matches.len().checked_sub(1).map(|last| {
                    let Some(i) = overlay.focused else {
                        return previous.map_or(last, |i| i.min(last));
                    };
                    let pos = overlay.hits[i][0];
                    scan.matches
                        .iter()
                        .position(|hit| (hit[0].row, hit[0].start) == (pos.row, pos.start))
                        .unwrap_or(i.min(last))
                });
                overlay.hits = scan.matches;
                overlay.refresh_needed = false;
            } else {
                self.frames.overlays.pending = Some(scan);
            }
        }
        if !continuing || self.frames.overlays.pending.is_none() {
            self.frames.redraw();
        }
        let overlay = &self.frames.overlays;
        let target = overlay.focused.map(|i| {
            let s = overlay.hits[i][0];
            Point {
                row: s.row,
                col: s.start,
            }
        });
        Ok(FindResult {
            revision: self.frames.view_revision,
            text_version: self.frames.text_version,
            basis: self.basis(),
            complete: overlay.pending.is_none(),
            count: overlay.hits.len() as u32,
            focused: overlay.focused.map(|n| n as u32),
            target,
        })
    }
}
