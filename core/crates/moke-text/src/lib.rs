// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Immutable terminal text and grid coordinates.

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelectionStamp {
    pub session_id: String,
    pub binding: i64,
    pub alternate: bool,
    pub screen_epoch: i64,
    pub generation: i64,
    pub shift: i64,
    pub version: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextEdge {
    Start,
    Separated,
    Margin,
    Cut,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GridSpan {
    pub row: i32,
    pub start_col: i32,
    pub end_col: i32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextRow {
    pub row: i32,
    pub start_col: i32,
    pub wraps_next: bool,
    pub text: String,
    /// Pairs of grid width and UTF-16 length. A zero length denotes a wrap pad.
    pub layout: Vec<u8>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExplicitLink {
    pub spans: Vec<GridSpan>,
    pub uri: String,
    pub complete: bool,
}

#[derive(Debug, Clone)]
pub struct TextSnapshot {
    pub stamp: SelectionStamp,
    pub columns: i32,
    pub touch_row: i32,
    pub touch_col: i32,
    pub left: TextEdge,
    pub right: TextEdge,
    pub rows: Vec<TextRow>,
    pub explicit_links: Option<Vec<ExplicitLink>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextAction {
    Open,
    ForwardOpen,
    Preview,
    CopyLink,
    Copy,
    Paste,
    Share,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ForwardEndpoint {
    pub host: String,
    pub port: u16,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextEntity {
    Text,
    Url,
    AbsolutePath,
    RelativePath,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PathTarget {
    pub spelling: String,
    pub line: Option<u32>,
    pub column: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextHit {
    pub stamp: SelectionStamp,
    pub spans: Vec<GridSpan>,
    pub copy_text: String,
    pub entity: TextEntity,
    pub path: Option<PathTarget>,
    pub url: Option<String>,
    pub forward: Option<ForwardEndpoint>,
    pub actions: Vec<TextAction>,
}

#[derive(Debug, Clone, Copy)]
pub struct SelectionCaps {
    pub can_open: bool,
    pub can_forward: bool,
    pub can_sftp: bool,
}

mod path;
mod recognize;
mod url;

pub use recognize::recognize_selection;
pub use url::forward_endpoint;

pub fn free_selection_actions() -> Vec<TextAction> {
    vec![TextAction::Copy, TextAction::Paste, TextAction::Share]
}
