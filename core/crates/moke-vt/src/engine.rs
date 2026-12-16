// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Publication boundary shared by frame readers and interaction requests.
//! These entry points fail closed until the VTF1 writer is installed.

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
    pub fraction_q16: u16,
}

#[derive(Debug, Clone, PartialEq, Eq)]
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
            && self.row_count == old.row_count
            && self.columns == old.columns
            && self.terminal_rows == old.terminal_rows
            && self.fraction_q16 == old.fraction_q16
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

impl Terminal {
    pub fn frame_part(&mut self, _request: VtFrameRequest) -> Result<Vec<u8>> {
        self.engine()?;
        Err(Error::Native)
    }

    pub fn publish_frame(&mut self, _stamp: VtFrameStamp) -> Result<()> {
        self.engine()?;
        Err(Error::Native)
    }

    pub fn detach_view(&mut self, _binding: i64) -> Result<()> {
        self.engine()?;
        Err(Error::Native)
    }
}
