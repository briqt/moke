// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Additive VTF1 API. No synthetic frames, successful writes or empty hits
//! are returned while this interface is under construction.
use super::{VtError, VtPoint, VtSession, VtSize};
use moke_text::{DirectoryEvidence, GridSpan, PaneLines, SelectionCaps, TextHit};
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
    Palette {
        colors: Vec<i32>,
    },
    PrimaryOnly {
        enabled: bool,
    },
    Reset,
    Eof,
}

#[derive(uniffi::Enum)]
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
        index: Option<u16>,
        argb: Option<i32>,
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

#[derive(uniffi::Record)]
pub struct VtEvidence {
    pub directories: Vec<DirectoryEvidence>,
    pub pane_lines: Option<PaneLines>,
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

#[derive(uniffi::Enum)]
pub enum VtExtraKey {
    Named { name: String },
    Chars { text: String },
    Macro { bytes: Vec<u8> },
}

#[derive(uniffi::Record)]
pub struct VtKeyStep {
    pub key: VtExtraKey,
    pub modifiers: u8,
}

#[derive(uniffi::Enum)]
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

#[derive(uniffi::Enum)]
pub enum VtScrollMode {
    Smart,
    Wheel,
    Arrows,
}

#[derive(uniffi::Enum)]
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

#[uniffi::export]
impl VtSession {
    pub fn apply_mutation(
        &self,
        session_id: String,
        mutation: VtMutation,
    ) -> Result<VtEngineUpdate, VtError> {
        self.lock()?.history()?; // Closed takes precedence over an unavailable operation.
        let _ = (session_id, mutation);
        Err(VtError::Unavailable)
    }

    pub fn frame_part(&self, request: VtFrameRequest) -> Result<Vec<u8>, VtError> {
        Ok(self.lock()?.frame_part(request)?)
    }

    pub fn publish_frame(&self, stamp: VtFrameStamp) -> Result<(), VtError> {
        Ok(self.lock()?.publish_frame(stamp)?)
    }

    pub fn detach_view(&self, binding: i64) -> Result<(), VtError> {
        Ok(self.lock()?.detach_view(binding)?)
    }

    pub fn update_overlay(
        &self,
        stamp: VtFrameStamp,
        overlay: VtOverlay,
    ) -> Result<VtSelection, VtError> {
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
        let result = self.lock()?.update_overlay(&stamp, action)?;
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

    pub fn copy_selection(&self, stamp: VtFrameStamp) -> Result<String, VtError> {
        Ok(self.lock()?.copy_selection(&stamp)?)
    }

    pub fn visible_text(&self, stamp: VtFrameStamp) -> Result<String, VtError> {
        let _ = stamp;
        Err(VtError::Unavailable)
    }

    pub fn recognize_at(
        &self,
        stamp: VtFrameStamp,
        point: VtPoint,
        caps: SelectionCaps,
        evidence: VtEvidence,
    ) -> Result<VtRecognition, VtError> {
        let _ = (stamp, point, caps, evidence);
        Err(VtError::Unavailable)
    }

    pub fn find_text(
        &self,
        stamp: VtFrameStamp,
        query_id: i64,
        action: VtFind,
    ) -> Result<VtFindResult, VtError> {
        let action = match action {
            VtFind::Start { query } => Find::Start(query),
            VtFind::Continue => Find::Continue,
            VtFind::Step { forward } => Find::Step(forward),
            VtFind::Clear => Find::Clear,
        };
        let found = self.lock()?.find_text(&stamp, query_id, action)?;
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

    pub fn encode_input(
        &self,
        encoding_revision: i64,
        input: VtInput,
    ) -> Result<Option<Vec<u8>>, VtError> {
        let _ = (encoding_revision, input);
        Err(VtError::Unavailable)
    }

    pub fn scroll_route(
        &self,
        stamp: VtFrameStamp,
        generation: i64,
        mode: VtScrollMode,
        selecting: bool,
        running: bool,
    ) -> Result<VtScrollRoute, VtError> {
        let _ = (stamp, generation, mode, selecting, running);
        Err(VtError::Unavailable)
    }
}
