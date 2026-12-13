// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_text::*;

#[uniffi::remote(Record)]
pub struct SelectionStamp {
    pub session_id: String,
    pub binding: i64,
    pub alternate: bool,
    pub screen_epoch: i64,
    pub generation: i64,
    pub shift: i64,
    pub version: i64,
}

#[uniffi::remote(Enum)]
pub enum TextEdge {
    Start,
    Separated,
    Margin,
    Cut,
}

#[uniffi::remote(Record)]
pub struct GridSpan {
    pub row: i32,
    pub start_col: i32,
    pub end_col: i32,
}

#[uniffi::remote(Record)]
pub struct TextRow {
    pub row: i32,
    pub start_col: i32,
    pub wraps_next: bool,
    pub text: String,
    /// Pairs of grid width and UTF-16 length. A zero length denotes a wrap pad.
    pub layout: Vec<u8>,
}

#[uniffi::remote(Record)]
pub struct ExplicitLink {
    pub spans: Vec<GridSpan>,
    pub uri: String,
    pub complete: bool,
}

#[uniffi::remote(Record)]
pub struct PaneLines {
    pub top_row: i32,
    pub left_col: i32,
    pub right_col: i32,
    pub lines: Vec<String>,
}

#[uniffi::remote(Record)]
pub struct DirectoryEvidence {
    pub path: String,
    pub from_row: i32,
    pub until_row: i32,
    pub single_pane: bool,
}

#[uniffi::remote(Record)]
pub struct TextSnapshot {
    pub stamp: SelectionStamp,
    pub columns: i32,
    pub touch_row: i32,
    pub touch_col: i32,
    pub left: TextEdge,
    pub right: TextEdge,
    pub rows: Vec<TextRow>,
    pub explicit_links: Option<Vec<ExplicitLink>>,
    pub grid: Option<Vec<TextRow>>,
    pub pane_lines: Option<PaneLines>,
    pub directories: Vec<DirectoryEvidence>,
}

#[uniffi::remote(Enum)]
pub enum TextAction {
    Open,
    ForwardOpen,
    Preview,
    CopyLink,
    Copy,
    Paste,
    Share,
}

#[uniffi::remote(Record)]
pub struct ForwardEndpoint {
    pub host: String,
    pub port: u16,
}

#[uniffi::remote(Enum)]
pub enum TextEntity {
    Text,
    Url,
    AbsolutePath,
    RelativePath,
}

#[uniffi::remote(Record)]
pub struct PathTarget {
    pub spelling: String,
    pub line: Option<u32>,
    pub column: Option<u32>,
    pub resolved: Option<String>,
}

#[uniffi::remote(Record)]
pub struct LinkCandidate {
    pub url: String,
    pub forward: Option<ForwardEndpoint>,
    pub spans: Vec<GridSpan>,
    pub actions: Vec<TextAction>,
}

#[uniffi::remote(Record)]
pub struct TextHit {
    pub stamp: SelectionStamp,
    pub spans: Vec<GridSpan>,
    pub copy_text: String,
    pub entity: TextEntity,
    pub path: Option<PathTarget>,
    pub url: Option<String>,
    pub forward: Option<ForwardEndpoint>,
    pub actions: Vec<TextAction>,
    pub inferred: bool,
    pub candidates: Vec<LinkCandidate>,
    pub joins: Vec<u32>,
    pub may_be_cut: bool,
    pub needs_confirm: bool,
}

#[uniffi::remote(Record)]
pub struct SelectionCaps {
    pub can_open: bool,
    pub can_forward: bool,
    pub can_sftp: bool,
}

#[uniffi::export]
pub fn recognize_selection(snapshot: TextSnapshot, caps: SelectionCaps) -> Option<TextHit> {
    moke_text::recognize_selection(&snapshot, caps)
}

#[uniffi::export]
pub fn forward_endpoint(url: String) -> Option<ForwardEndpoint> {
    moke_text::forward_endpoint(&url)
}

#[uniffi::export]
pub fn resolve_relative_path(directory: String, spelling: String) -> Option<String> {
    moke_text::resolve_relative(&directory, &spelling)
}

#[uniffi::export]
pub fn free_selection_actions() -> Vec<TextAction> {
    moke_text::free_selection_actions()
}
