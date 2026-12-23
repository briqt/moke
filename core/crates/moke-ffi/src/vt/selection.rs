// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Gesture-held selections. The host reports cells of the frames it drew;
//! the engine resolves, holds and revokes the selection. Classification
//! runs between the two session turns of a press, outside the session.
use super::recognize::{self, Context};
use super::terminal::TerminalHandle;
use super::{VtBasis, VtError, VtEvidence, VtLink};
use moke_text::{GridSpan, SelectionCaps, SelectionStamp, TextAction, TextEntity, TextHit};
use moke_vt::engine::{Basis, FrameCell, Held, Kind, Outcome, Probe, Reject};
use moke_vt::{Span, Terminal};
use std::hash::{BuildHasher, Hasher, RandomState};
use std::sync::LazyLock;

/// A cell of a drawn frame, in that frame's grid coordinates.
#[derive(uniffi::Record, Clone, Copy, Debug)]
pub struct VtFrameCell {
    pub binding: i64,
    pub frame_id: i64,
    pub row: i32,
    pub col: i32,
    /// The rows of the frame that were drawn.
    pub first_row: i32,
    pub rows: i32,
}

#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum VtReject {
    UnknownFrame,
    Gone,
    Changed,
    Superseded,
    Bounds,
}

#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum VtSelectionKind {
    Range,
    Entity,
    Tap,
}

#[derive(uniffi::Record, Clone, Copy, Debug, PartialEq, Eq)]
pub struct VtHeld {
    pub id: i64,
    pub revision: i64,
    pub kind: VtSelectionKind,
    /// Frames after this one carry the selection record.
    pub after_frame: i64,
}

// Lowered across the boundary at once, never stored.
#[allow(clippy::large_enum_variant)]
#[derive(uniffi::Enum)]
pub enum VtPress {
    Rejected {
        reason: VtReject,
    },
    /// Accepted without a selection; any earlier one is revoked.
    Missed,
    Selected {
        held: VtHeld,
        link: VtLink,
        hit: Option<TextHit>,
    },
}

#[derive(uniffi::Enum)]
pub enum VtDrag {
    Rejected { reason: VtReject },
    Held { held: VtHeld },
}

#[derive(uniffi::Enum)]
pub enum VtCopy {
    Rejected { reason: VtReject },
    Text { text: String },
}

// Lowered across the boundary at once, never stored.
#[allow(clippy::large_enum_variant)]
#[derive(uniffi::Enum)]
pub enum VtAct {
    Rejected { reason: VtReject },
    Hit { link: VtLink, hit: TextHit },
}

#[derive(uniffi::Record, Clone, Copy, Debug, PartialEq, Eq)]
pub struct VtGridAnchor {
    pub row: i32,
    pub basis: VtBasis,
}

/// Serialized access to the session terminal.
pub(crate) trait Access {
    fn with<T: Send + 'static>(
        &self,
        f: impl FnOnce(&mut Terminal) -> T + Send + 'static,
    ) -> impl Future<Output = Result<T, VtError>> + Send;
}
impl Access for moke_kernel::session::Session {
    async fn with<T: Send + 'static>(
        &self,
        f: impl FnOnce(&mut Terminal) -> T + Send + 'static,
    ) -> Result<T, VtError> {
        self.turn(move |d| f(d.terminal()))
            .await
            .map_err(|_| VtError::Closed)
    }
}

fn reason(r: Reject) -> VtReject {
    match r {
        Reject::UnknownFrame => VtReject::UnknownFrame,
        Reject::Gone => VtReject::Gone,
        Reject::Changed => VtReject::Changed,
        Reject::Superseded => VtReject::Superseded,
        Reject::Bounds => VtReject::Bounds,
    }
}
fn held(h: Held) -> VtHeld {
    VtHeld {
        id: h.id,
        revision: h.revision,
        kind: match h.kind {
            Kind::Range => VtSelectionKind::Range,
            Kind::Entity => VtSelectionKind::Entity,
            Kind::Tap => VtSelectionKind::Tap,
        },
        after_frame: h.after_frame,
    }
}
pub(super) fn basis(b: Basis) -> VtBasis {
    VtBasis {
        alternate: b.alternate,
        screen_epoch: b.screen_epoch,
        history_generation: b.history_generation,
        shift: b.shift,
    }
}
fn cell(at: VtFrameCell) -> Result<(i64, FrameCell), VtError> {
    Ok((
        at.binding,
        FrameCell {
            frame_id: at.frame_id,
            row: at.row,
            col: at.col.try_into().map_err(|_| VtError::Bounds)?,
            first_row: at.first_row,
            rows: at.rows,
        },
    ))
}

/// Move outside evidence onto the sampled grid. Evidence without a
/// basis, from another screen or generation, or newer than the sample is
/// dropped whole; open upper bounds stay open.
pub(super) fn align(
    mut evidence: VtEvidence,
    sample: Basis,
    history: i32,
    rows: i32,
) -> VtEvidence {
    let delta = evidence
        .basis
        .filter(|e| {
            e.alternate == sample.alternate
                && e.screen_epoch == sample.screen_epoch
                && e.history_generation == sample.history_generation
                && e.shift <= sample.shift
        })
        .map(|e| sample.shift - e.shift);
    let Some(delta) = delta else {
        evidence.directories.clear();
        evidence.pane_lines = None;
        evidence.basis = None;
        return evidence;
    };
    let moved = |row: i32| (i64::from(row) - delta).max(i64::from(i32::MIN)) as i32;
    evidence.directories.retain_mut(|d| {
        d.from_row = moved(d.from_row);
        if d.until_row != i32::MAX {
            d.until_row = moved(d.until_row);
        }
        d.from_row < d.until_row
    });
    if let Some(p) = &mut evidence.pane_lines {
        p.top_row = moved(p.top_row);
    }
    evidence.pane_lines = evidence
        .pane_lines
        .filter(|p| (-history..rows).contains(&p.top_row));
    evidence.basis = Some(basis(sample));
    evidence
}

static KEYS: LazyLock<RandomState> = LazyLock::new(RandomState::new);

/// The fields an action depends on, with rows relative to the touch.
pub(super) fn fingerprint(hit: &TextHit, touch: i32) -> u64 {
    fn text(h: &mut impl Hasher, s: &str) {
        h.write_usize(s.len());
        h.write(s.as_bytes());
    }
    fn optional(h: &mut impl Hasher, s: Option<&str>) {
        h.write_u8(s.is_some() as u8);
        text(h, s.unwrap_or_default());
    }
    fn spans(h: &mut impl Hasher, spans: &[GridSpan], touch: i32) {
        h.write_usize(spans.len());
        for s in spans {
            h.write_i64(i64::from(s.row) - i64::from(touch));
            h.write_i32(s.start_col);
            h.write_i32(s.end_col);
        }
    }
    fn actions(h: &mut impl Hasher, actions: &[TextAction]) {
        h.write_usize(actions.len());
        for a in actions {
            h.write_u8(*a as u8);
        }
    }
    fn forward(h: &mut impl Hasher, f: Option<&moke_text::ForwardEndpoint>) {
        optional(h, f.map(|f| f.host.as_str()));
        h.write_u16(f.map_or(0, |f| f.port));
    }
    let mut h = KEYS.build_hasher();
    h.write_u8(match hit.entity {
        TextEntity::Text => 0,
        TextEntity::Url => 1,
        TextEntity::AbsolutePath => 2,
        TextEntity::RelativePath => 3,
    });
    h.write_u8(hit.path.is_some() as u8);
    if let Some(p) = &hit.path {
        text(&mut h, &p.spelling);
        h.write_u64(p.line.map_or(0, |n| u64::from(n) + 1));
        h.write_u64(p.column.map_or(0, |n| u64::from(n) + 1));
        optional(&mut h, p.resolved.as_deref());
    }
    optional(&mut h, hit.url.as_deref());
    text(&mut h, &hit.copy_text);
    forward(&mut h, hit.forward.as_ref());
    actions(&mut h, &hit.actions);
    h.write_u8(hit.inferred as u8 | (hit.may_be_cut as u8) << 1 | (hit.needs_confirm as u8) << 2);
    h.write_usize(hit.joins.len());
    for &j in &hit.joins {
        h.write_u32(j);
    }
    h.write_usize(hit.candidates.len());
    for c in &hit.candidates {
        text(&mut h, &c.url);
        forward(&mut h, c.forward.as_ref());
        actions(&mut h, &c.actions);
        spans(&mut h, &c.spans, touch);
    }
    spans(&mut h, &hit.spans, touch);
    h.finish().max(1)
}

struct Plan {
    spans: Vec<Span>,
    kind: Kind,
    mark: u64,
    link: VtLink,
    hit: Option<TextHit>,
}

/// Classify the proven window. A long press falls back to the
/// touched cluster; a tap selects only a hit with a link target.
fn plan(
    probe: &Probe,
    hold: bool,
    caps: SelectionCaps,
    evidence: VtEvidence,
) -> Result<Option<Plan>, VtError> {
    let (columns, rows) = probe.grid();
    let context = Context {
        identity: SelectionStamp {
            session_id: probe.session().into(),
            binding: probe.binding(),
            alternate: probe.basis.alternate,
            screen_epoch: probe.basis.screen_epoch,
            generation: probe.basis.history_generation,
            shift: probe.basis.shift,
            version: probe.version(),
        },
        columns: columns.into(),
        terminal_rows: rows.into(),
        cut_above: probe.cut_above,
        cut_below: probe.cut_below,
    };
    let evidence = align(evidence, probe.basis, probe.window.history, rows.into());
    let found = recognize::classify(&probe.window, context, probe.point, caps, evidence)?;
    let touch = probe.point;
    match found.hit {
        Some(hit) if !hit.spans.is_empty() && (hold || hit.url.is_some()) => {
            let spans = hit
                .spans
                .iter()
                .map(|s| {
                    Ok(Span {
                        row: s.row,
                        start: s.start_col.try_into().map_err(|_| VtError::Bounds)?,
                        end: s.end_col.try_into().map_err(|_| VtError::Bounds)?,
                    })
                })
                .collect::<Result<_, VtError>>()?;
            Ok(Some(Plan {
                spans,
                kind: if hold { Kind::Entity } else { Kind::Tap },
                mark: fingerprint(&hit, touch.row),
                link: found.link,
                hit: Some(hit),
            }))
        }
        _ if hold => Ok(Some(Plan {
            spans: vec![Span {
                row: touch.row,
                start: touch.col,
                end: touch.col + 1,
            }],
            kind: Kind::Range,
            mark: 0,
            link: VtLink::None,
            hit: None,
        })),
        _ => Ok(None),
    }
}

/// Probe, classify outside the session, commit; on changed content resample
/// once inside the same gesture.
pub(crate) async fn press<A: Access>(
    access: &A,
    serial: u64,
    at: VtFrameCell,
    hold: bool,
    caps: SelectionCaps,
    evidence: VtEvidence,
) -> Result<VtPress, VtError> {
    let (binding, at) = cell(at)?;
    let mut probe = match access
        .with(move |t| t.probe_cell(binding, serial, at))
        .await??
    {
        Outcome::Done(p) => p,
        Outcome::Rejected(r) => return Ok(VtPress::Rejected { reason: reason(r) }),
    };
    let mut resampled = false;
    loop {
        let Some(plan) = plan(&probe, hold, caps, evidence.clone())? else {
            return Ok(VtPress::Missed);
        };
        let Plan {
            spans,
            kind,
            mark,
            link,
            hit,
        } = plan;
        let (back, result) = access
            .with(move |t| {
                let result = t.commit_selection(&probe, spans, kind, mark);
                (probe, result)
            })
            .await?;
        match result? {
            Outcome::Done(h) => {
                return Ok(VtPress::Selected {
                    held: held(h),
                    link,
                    hit,
                });
            }
            Outcome::Rejected(Reject::Changed) if !resampled => {
                resampled = true;
                probe = match access.with(move |t| t.probe_again(&back, at)).await?? {
                    Outcome::Done(p) => p,
                    Outcome::Rejected(r) => return Ok(VtPress::Rejected { reason: reason(r) }),
                };
            }
            Outcome::Rejected(r) => return Ok(VtPress::Rejected { reason: reason(r) }),
        }
    }
}

pub(crate) async fn drag<A: Access>(
    access: &A,
    serial: u64,
    id: i64,
    start_handle: bool,
    at: VtFrameCell,
) -> Result<VtDrag, VtError> {
    let (binding, at) = cell(at)?;
    let outcome = access
        .with(move |t| t.drag_selection(binding, serial, id, start_handle, at))
        .await??;
    Ok(match outcome {
        Outcome::Done(h) => VtDrag::Held { held: held(h) },
        Outcome::Rejected(r) => VtDrag::Rejected { reason: reason(r) },
    })
}

pub(crate) async fn clear<A: Access>(
    access: &A,
    binding: i64,
    serial: u64,
) -> Result<Option<VtReject>, VtError> {
    let outcome = access
        .with(move |t| t.clear_selection(binding, serial))
        .await??;
    Ok(match outcome {
        Outcome::Done(()) => None,
        Outcome::Rejected(r) => Some(reason(r)),
    })
}

pub(crate) async fn text<A: Access>(
    access: &A,
    binding: i64,
    id: i64,
    revision: i64,
) -> Result<VtCopy, VtError> {
    let outcome = access
        .with(move |t| t.selection_text(binding, id, revision))
        .await??;
    Ok(match outcome {
        Outcome::Done(text) => VtCopy::Text { text },
        Outcome::Rejected(r) => VtCopy::Rejected { reason: reason(r) },
    })
}

/// Recognize again where the original hit lies now, within the rows the
/// press could prove, and act only on the same hit.
pub(crate) async fn act<A: Access>(
    access: &A,
    binding: i64,
    id: i64,
    revision: i64,
    caps: SelectionCaps,
    evidence: VtEvidence,
) -> Result<VtAct, VtError> {
    let origin = match access
        .with(move |t| t.selection_origin(binding, id, revision))
        .await??
    {
        Outcome::Done(o) => o,
        Outcome::Rejected(r) => return Ok(VtAct::Rejected { reason: reason(r) }),
    };
    if origin.mark == 0 {
        return Ok(VtAct::Rejected {
            reason: VtReject::Bounds,
        });
    }
    let (columns, rows) = origin.grid();
    let context = Context {
        identity: SelectionStamp {
            session_id: origin.session().into(),
            binding,
            alternate: origin.basis.alternate,
            screen_epoch: origin.basis.screen_epoch,
            generation: origin.basis.history_generation,
            shift: origin.basis.shift,
            version: origin.version(),
        },
        columns: columns.into(),
        terminal_rows: rows.into(),
        cut_above: origin.cut_above,
        cut_below: origin.cut_below,
    };
    let evidence = align(evidence, origin.basis, origin.window.history, rows.into());
    let found = recognize::classify(&origin.window, context, origin.point, caps, evidence)?;
    Ok(match found.hit {
        Some(hit) if fingerprint(&hit, origin.point.row) == origin.mark => VtAct::Hit {
            link: found.link,
            hit,
        },
        _ => VtAct::Rejected {
            reason: VtReject::Changed,
        },
    })
}

#[uniffi::export]
impl TerminalHandle {
    /// Long press (`hold`) or tap on a drawn cell. `serial` increases with
    /// every press, drag and clear of one binding.
    pub async fn press(
        &self,
        serial: u64,
        at: VtFrameCell,
        hold: bool,
        caps: SelectionCaps,
        evidence: VtEvidence,
    ) -> Result<VtPress, VtError> {
        press(&self.0, serial, at, hold, caps, evidence).await
    }
    pub async fn drag(
        &self,
        serial: u64,
        id: i64,
        start_handle: bool,
        at: VtFrameCell,
    ) -> Result<VtDrag, VtError> {
        drag(&self.0, serial, id, start_handle, at).await
    }
    /// `None` once cleared, even if nothing was selected.
    pub async fn clear_selection(
        &self,
        binding: i64,
        serial: u64,
    ) -> Result<Option<VtReject>, VtError> {
        clear(&self.0, binding, serial).await
    }
    pub async fn selection_text(
        &self,
        binding: i64,
        id: i64,
        revision: i64,
    ) -> Result<VtCopy, VtError> {
        text(&self.0, binding, id, revision).await
    }
    pub async fn act(
        &self,
        binding: i64,
        id: i64,
        revision: i64,
        caps: SelectionCaps,
        evidence: VtEvidence,
    ) -> Result<VtAct, VtError> {
        act(&self.0, binding, id, revision, caps, evidence).await
    }
    /// The cursor row with its basis, or `None` if it cannot be sampled.
    pub async fn grid_anchor(&self) -> Option<VtGridAnchor> {
        let anchor = self
            .0
            .turn(|d| d.terminal().cursor_anchor().ok())
            .await
            .ok()
            .flatten()?;
        Some(VtGridAnchor {
            row: anchor.row,
            basis: basis(anchor.basis),
        })
    }
}

#[cfg(test)]
#[path = "selection_tests.rs"]
mod tests;
