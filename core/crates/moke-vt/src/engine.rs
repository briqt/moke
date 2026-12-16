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
