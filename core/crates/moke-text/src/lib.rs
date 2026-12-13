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

/// Logical lines of one terminal pane as reported by the program that draws it, such as
/// `tmux capture-pane -J`. The app does not supply them yet; this is the seam for doing so.
/// Line `i` starts at the grid row after the rows of the lines before it,
/// and every line occupies at least one row of `left_col..right_col`. The hint is used only when
/// every line it lays out matches the snapshot grid.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PaneLines {
    pub top_row: i32,
    pub left_col: i32,
    pub right_col: i32,
    pub lines: Vec<String>,
}

/// An absolute working directory and the screen rows written under it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DirectoryEvidence {
    pub path: String,
    /// Output on rows `from_row..until_row` was written under this directory.
    pub from_row: i32,
    pub until_row: i32,
    /// The directory belongs to the active pane of a terminal multiplexer, so it applies only
    /// while the screen shows no pane borders.
    pub single_pane: bool,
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
    /// Consecutive complete physical rows around the touch, used to continue an address across
    /// rows that carry no wrap marker.
    pub grid: Option<Vec<TextRow>>,
    pub pane_lines: Option<PaneLines>,
    /// Working directory evidence for relative paths.
    pub directories: Vec<DirectoryEvidence>,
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
    /// Absolute file to preview: the spelling itself, or a relative spelling joined to the
    /// snapshot directory.
    pub resolved: Option<String>,
}

/// An alternative address for the same selection.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinkCandidate {
    pub url: String,
    pub forward: Option<ForwardEndpoint>,
    pub spans: Vec<GridSpan>,
    pub actions: Vec<TextAction>,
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
    /// The address continues across rows only by inference, without a wrap marker or pane lines.
    pub inferred: bool,
    /// For an inferred join, at most two shorter addresses: up to the last inferred row boundary, then up to
    /// the first. None of them, nor the whole address, is preferred.
    pub candidates: Vec<LinkCandidate>,
    /// Where in `url` (UTF-16 units) each inferred row boundary lies.
    pub joins: Vec<u32>,
    /// There is truncation evidence at the right end of the address: it runs into an edge without a wrap
    /// marker, ends in a truncation marker or bare host colon, or sits right before a pane or box border.
    /// When even its host or port may be cut, the actions only copy it.
    pub may_be_cut: bool,
    /// The address is not truncated at its right end, but its context or boundary is ambiguous (for example
    /// glued text or multiple unbracketed addresses in one token), so opening it requires confirmation.
    pub needs_confirm: bool,
}

#[derive(Debug, Clone, Copy)]
pub struct SelectionCaps {
    pub can_open: bool,
    pub can_forward: bool,
    pub can_sftp: bool,
}

mod grid;
mod path;
mod recognize;
mod url;

pub use path::resolve_relative;
pub use recognize::recognize_selection;
pub use url::forward_endpoint;

pub fn free_selection_actions() -> Vec<TextAction> {
    vec![TextAction::Copy, TextAction::Paste, TextAction::Share]
}
