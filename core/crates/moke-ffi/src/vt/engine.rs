// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Main-thread VTF1 adapter. Each call holds one session lock.
#[path = "recognize.rs"]
mod recognize;
use super::{VtError, VtPoint, VtSession, VtSize};
use moke_text::{DirectoryEvidence, GridSpan, PaneLines, SelectionCaps, TextHit};
use moke_vt::engine::{EngineEffect, Mutation, VtColorChange, VtResetKind};
use moke_vt::engine::{Find, Overlay, VtFrameRequest, VtFrameStamp};

#[uniffi::remote(Record)]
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
    pub fraction_q16: u16,
}

#[uniffi::remote(Record)]
pub struct VtFrameRequest {
    pub session_id: String,
    pub binding: i64,
    pub window_id: i64,
    pub first_row: i32,
    pub fraction_q16: u16,
    pub base_id: i64,
    pub pending_id: i64,
    pub part: u32,
}

#[derive(uniffi::Enum)]
pub enum VtMutation {
    Feed {
        bytes: Vec<u8>,
        visible: bool,
        visibility_epoch: i64,
    },
    Resize {
        size: VtSize,
        anchor: Option<VtPoint>,
    },
    CursorStyle {
        shape: u8,
    },
    Palette {
        colors: Vec<i32>,
    },
    PrimaryOnly {
        enabled: bool,
    },
    Reset,
    Eof,
}

#[uniffi::remote(Record)]
pub struct VtColorChange {
    pub index: u16,
    pub argb: i32,
}

#[uniffi::remote(Enum)]
pub enum VtResetKind {
    Local,
    Soft,
    Hard,
}

#[derive(uniffi::Enum)]
pub enum VtEngineEffect {
    Reply {
        data: Vec<u8>,
    },
    Bell,
    Title {
        text: String,
    },
    Clipboard {
        session_id: String,
        text: String,
        visibility_epoch: i64,
    },
    Notification {
        title: Option<String>,
        body: String,
    },
    Directory {
        uri: String,
        point: Option<VtPoint>,
        alternate: bool,
        screen_epoch: i64,
        history_generation: i64,
        shift: i64,
    },
    Color {
        palette_version: i64,
        changes: Vec<VtColorChange>,
    },
    Mode {
        id: u16,
        enabled: bool,
    },
    SaveMode {
        id: u16,
    },
    RestoreMode {
        id: u16,
    },
    SaveCursor,
    RestoreCursor,
    Screen {
        alternate: bool,
        screen_epoch: i64,
    },
    Reset {
        kind: VtResetKind,
    },
}

#[derive(uniffi::Record)]
pub struct VtEngineEvent {
    pub sequence: i64,
    pub effect: VtEngineEffect,
}

#[derive(uniffi::Record)]
pub struct VtEngineUpdate {
    pub session_id: String,
    pub text_version: i64,
    pub view_revision: i64,
    pub input_generation: i64,
    pub encoding_revision: i64,
    pub screen_epoch: i64,
    pub layout_epoch: i64,
    pub alternate: bool,
    pub history_generation: i64,
    pub shift: i64,
    pub history: i32,
    pub anchor: Option<VtPoint>,
    pub events: Vec<VtEngineEvent>,
    pub search_refresh_needed: bool,
    pub eof: bool,
    pub mouse_mode: u16,
    pub mouse_format: u16,
    pub focus_reporting: bool,
}

#[derive(uniffi::Enum)]
pub enum VtOverlay {
    Select { start: VtPoint, end: VtPoint },
    Drag { start_handle: bool, point: VtPoint },
    Entity { spans: Vec<GridSpan>, tap: bool },
    Clear,
}

#[derive(uniffi::Record)]
pub struct VtSelection {
    pub view_revision: i64,
    pub start: Option<VtPoint>,
    pub end: Option<VtPoint>,
    pub spans: Vec<GridSpan>,
}

#[derive(uniffi::Enum)]
pub enum VtLink {
    None,
    Unavailable,
    Complete { target: String },
}

#[derive(uniffi::Record)]
pub struct VtRecognition {
    pub link: VtLink,
    pub hit: Option<TextHit>,
}

/// The grid coordinate basis that rows in outside evidence refer to.
#[derive(uniffi::Record, Clone, Copy, Debug, PartialEq, Eq)]
pub struct VtBasis {
    pub alternate: bool,
    pub screen_epoch: i64,
    pub history_generation: i64,
    pub shift: i64,
}

#[derive(uniffi::Record, Clone)]
pub struct VtEvidence {
    pub directories: Vec<DirectoryEvidence>,
    pub pane_lines: Option<PaneLines>,
    /// Required by gesture-held selections, which drop evidence without it.
    #[uniffi(default = None)]
    pub basis: Option<VtBasis>,
}

#[derive(uniffi::Enum)]
pub enum VtFind {
    Start { query: String },
    Continue,
    Step { forward: bool },
    Clear,
}

#[derive(uniffi::Record)]
pub struct VtFindResult {
    pub query_id: i64,
    pub binding: i64,
    pub text_version: i64,
    pub view_revision: i64,
    pub complete: bool,
    pub count: u32,
    pub focused: Option<u32>,
    pub target: Option<VtPoint>,
}

use moke_vt::engine::{VtExtraKey, VtInput, VtKeyStep, VtScrollMode, VtScrollRoute};
#[uniffi::remote(Enum)]
pub enum VtExtraKey {
    Named { name: String },
    Chars { text: String },
    Macro { bytes: Vec<u8> },
}

#[uniffi::remote(Record)]
pub struct VtKeyStep {
    pub key: VtExtraKey,
    pub modifiers: u8,
}

#[uniffi::remote(Enum)]
pub enum VtInput {
    Physical {
        key: String,
        modifiers: u8,
    },
    Character {
        scalar: u32,
        physical: bool,
        modifiers: u8,
    },
    Extra {
        key: VtExtraKey,
        modifiers: u8,
    },
    Combo {
        steps: Vec<VtKeyStep>,
        modifiers: u8,
    },
    Mouse {
        button: u8,
        x: i32,
        y: i32,
        pressed: bool,
    },
    Paste {
        text: String,
    },
}

#[uniffi::remote(Enum)]
pub enum VtScrollMode {
    Smart,
    Wheel,
    Arrows,
}

#[uniffi::remote(Enum)]
pub enum VtScrollRoute {
    Local,
    Wheel,
    Arrows,
    Ignore,
}

fn point(p: moke_vt::Point) -> VtPoint {
    VtPoint {
        row: p.row,
        col: p.col.into(),
    }
}

impl From<EngineEffect> for VtEngineEffect {
    fn from(value: EngineEffect) -> Self {
        use EngineEffect as E;
        match value {
            E::Bell => Self::Bell,
            E::Reply(data) => Self::Reply { data },
            E::Title(text) => Self::Title { text },
            E::Notification(title, body) => Self::Notification { title, body },
            E::Clipboard {
                text,
                session_id,
                visibility_epoch,
            } => Self::Clipboard {
                text,
                session_id,
                visibility_epoch,
            },
            E::Directory {
                uri,
                point: p,
                alternate,
                screen_epoch,
                history_generation,
                shift,
            } => Self::Directory {
                uri,
                point: p.map(point),
                alternate,
                screen_epoch,
                history_generation,
                shift,
            },
            E::Color {
                palette_version,
                changes,
            } => Self::Color {
                palette_version,
                changes,
            },
            E::Mode { id, enabled } => Self::Mode { id, enabled },
            E::SaveMode(id) => Self::SaveMode { id },
            E::RestoreMode(id) => Self::RestoreMode { id },
            E::SaveCursor => Self::SaveCursor,
            E::RestoreCursor => Self::RestoreCursor,
            E::Screen {
                alternate,
                screen_epoch,
            } => Self::Screen {
                alternate,
                screen_epoch,
            },
            E::Reset(kind) => Self::Reset { kind },
        }
    }
}
impl TryFrom<VtMutation> for Mutation {
    type Error = VtError;
    fn try_from(value: VtMutation) -> Result<Self, VtError> {
        Ok(match value {
            VtMutation::Feed {
                bytes,
                visible,
                visibility_epoch,
            } => Self::Feed {
                bytes,
                visible,
                visibility_epoch,
            },
            VtMutation::PrimaryOnly { enabled } => Self::PrimaryOnly(enabled),
            VtMutation::Resize { size, anchor } => Self::Resize {
                size: size.size().map_err(|_| VtError::Bounds)?,
                anchor: anchor.map(VtPoint::point).transpose()?,
            },
            VtMutation::CursorStyle { shape } => Self::CursorStyle(shape),
            VtMutation::Palette { colors } => {
                let values: [i32; 259] = colors.try_into().map_err(|_| VtError::Bounds)?;
                Self::Palette(Box::new(values.map(|c| {
                    let [_, r, g, b] = c.to_be_bytes();
                    [r, g, b]
                })))
            }
            VtMutation::Reset => Self::Reset,
            VtMutation::Eof => Self::Eof,
        })
    }
}

#[uniffi::export]
pub fn vt_consume_modifiers(modifiers: u8) -> u8 {
    moke_vt::engine::consume_modifiers(modifiers)
}

#[uniffi::export]
impl VtSession {
    pub fn apply_mutation(
        &self,
        session_id: String,
        mutation: VtMutation,
    ) -> Result<VtEngineUpdate, VtError> {
        let mut term = self.lock()?;
        term.history()?;
        let u = term.apply_mutation(session_id, mutation.try_into()?)?;
        Ok(project(u))
    }
    pub fn clipboard_current(
        &self,
        session_id: String,
        visibility_epoch: i64,
        active_session_id: String,
        active_visibility_epoch: i64,
        visible: bool,
    ) -> Result<bool, VtError> {
        Ok(self.lock()?.clipboard_current(
            &session_id,
            visibility_epoch,
            visible
                && session_id == active_session_id
                && visibility_epoch == active_visibility_epoch,
        )?)
    }

    pub fn frame_part(&self, request: VtFrameRequest) -> Result<Vec<u8>, VtError> {
        Ok(self.lock()?.frame_part(request)?)
    }

    pub fn publish_frame(&self, stamp: VtFrameStamp) -> Result<(), VtError> {
        Ok(self.lock()?.publish_frame(stamp)?)
    }

    pub fn set_resize_anchor(&self, anchor: Option<VtPoint>) -> Result<(), VtError> {
        self.lock()?
            .set_resize_anchor(anchor.map(VtPoint::point).transpose()?)?;
        Ok(())
    }

    pub fn take_resize_anchor(&self) -> Result<Option<VtPoint>, VtError> {
        Ok(self.lock()?.take_resize_anchor()?.map(point))
    }

    pub fn detach_view(&self, binding: i64) -> Result<(), VtError> {
        Ok(self.lock()?.detach_view(binding)?)
    }

    pub fn discard_selection(&self, binding: i64) -> Result<i64, VtError> {
        Ok(self.lock()?.discard_selection(binding)?)
    }

    pub fn update_overlay(
        &self,
        stamp: VtFrameStamp,
        overlay: VtOverlay,
    ) -> Result<VtSelection, VtError> {
        selection_result(self.lock()?.update_overlay(&stamp, action_for(overlay)?)?)
    }

    pub fn copy_selection(&self, stamp: VtFrameStamp) -> Result<String, VtError> {
        Ok(self.lock()?.copy_selection(&stamp)?)
    }

    pub fn transcript_text(&self) -> Result<String, VtError> {
        Ok(self.lock()?.transcript_text()?)
    }

    pub fn visible_text(&self, stamp: VtFrameStamp) -> Result<String, VtError> {
        Ok(self.lock()?.visible_text(&stamp)?)
    }

    pub fn recognize_at(
        &self,
        stamp: VtFrameStamp,
        point: VtPoint,
        caps: SelectionCaps,
        evidence: VtEvidence,
    ) -> Result<VtRecognition, VtError> {
        let term = self.lock()?;
        let p = point.point()?;
        let window = term.recognition_window(&stamp, p)?;
        recognize::hit(window, stamp, p, caps, evidence)
    }

    pub fn find_text(
        &self,
        stamp: VtFrameStamp,
        query_id: i64,
        action: VtFind,
    ) -> Result<VtFindResult, VtError> {
        find_result(
            self.lock()?
                .find_text(&stamp, query_id, find_action(action))?,
            stamp,
            query_id,
        )
    }

    pub fn encode_input(
        &self,
        encoding_revision: i64,
        input: VtInput,
    ) -> Result<Option<Vec<u8>>, VtError> {
        Ok(self.lock()?.encode_input(encoding_revision, input)?)
    }

    pub fn scroll_route(
        &self,
        stamp: VtFrameStamp,
        generation: i64,
        mode: VtScrollMode,
        selecting: bool,
        running: bool,
    ) -> Result<VtScrollRoute, VtError> {
        Ok(self
            .lock()?
            .scroll_route(&stamp, generation, mode, selecting, running)?)
    }
}

#[uniffi::export]
pub fn vt_encode_character(scalar: u32, physical: bool, modifiers: u8) -> Result<Vec<u8>, VtError> {
    Ok(moke_vt::engine::encode_character(
        scalar, physical, modifiers,
    )?)
}

fn project(u: moke_vt::engine::EngineUpdate) -> VtEngineUpdate {
    VtEngineUpdate {
        session_id: u.session_id,
        text_version: u.text_version,
        view_revision: u.view_revision,
        input_generation: u.input_generation,
        encoding_revision: u.encoding_revision,
        screen_epoch: u.screen_epoch,
        layout_epoch: u.layout_epoch,
        alternate: u.alternate,
        history_generation: u.history_generation,
        shift: u.shift,
        history: u.history,
        anchor: u.anchor.map(point),
        search_refresh_needed: u.search_refresh_needed,
        eof: u.eof,
        mouse_mode: u.mouse_mode,
        mouse_format: u.mouse_format,
        focus_reporting: u.focus_reporting,
        events: u
            .events
            .into_iter()
            .map(|e| VtEngineEvent {
                sequence: e.sequence,
                effect: e.effect.into(),
            })
            .collect(),
    }
}

/// Gesture-held selection exports, beside the classifier they share.
#[path = "selection.rs"]
pub(crate) mod selection;
#[path = "terminal.rs"]
pub(crate) mod terminal;
fn action_for(overlay: VtOverlay) -> Result<Overlay, VtError> {
    let action = match overlay {
        VtOverlay::Select { start, end } => Overlay::Select(start.point()?, end.point()?),
        VtOverlay::Drag {
            start_handle,
            point,
        } => Overlay::Drag {
            start_handle,
            point: point.point()?,
        },
        VtOverlay::Clear => Overlay::Clear,
        VtOverlay::Entity { spans, tap } => {
            if spans.len() > 65536 {
                return Err(VtError::Limit);
            }
            let spans = spans
                .into_iter()
                .map(|s| {
                    Ok(moke_vt::Span {
                        row: s.row,
                        start: s.start_col.try_into().map_err(|_| VtError::Bounds)?,
                        end: s.end_col.try_into().map_err(|_| VtError::Bounds)?,
                    })
                })
                .collect::<Result<_, VtError>>()?;
            Overlay::Entity { spans, tap }
        }
    };
    Ok(action)
}
fn selection_result(result: moke_vt::engine::Selection) -> Result<VtSelection, VtError> {
    Ok(VtSelection {
        view_revision: result.revision,
        start: result.start.map(point),
        end: result.end.map(point),
        spans: result
            .spans
            .into_iter()
            .map(|s| GridSpan {
                row: s.row,
                start_col: s.start.into(),
                end_col: s.end.into(),
            })
            .collect(),
    })
}
fn find_action(action: VtFind) -> Find {
    match action {
        VtFind::Start { query } => Find::Start(query),
        VtFind::Continue => Find::Continue,
        VtFind::Step { forward } => Find::Step(forward),
        VtFind::Clear => Find::Clear,
    }
}
fn find_result(
    found: moke_vt::engine::FindResult,
    stamp: VtFrameStamp,
    query_id: i64,
) -> Result<VtFindResult, VtError> {
    Ok(VtFindResult {
        query_id,
        binding: stamp.binding,
        text_version: stamp.text_version,
        view_revision: found.revision,
        complete: found.complete,
        count: found.count,
        focused: found.focused,
        target: found.target.map(point),
    })
}
