// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

/// Link exports in other modules open and address terminals through `engine::terminal`.
pub(crate) mod engine;

use moke_vt::{Error, Point, Size};

#[derive(Debug, uniffi::Error)]
pub enum VtError {
    Stale,
    Bounds,
    Limit,
    FrameBusy,
    Closed,
    Unavailable,
    NativeFailure,
}
impl std::fmt::Display for VtError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for VtError {}
impl From<Error> for VtError {
    fn from(value: Error) -> Self {
        match value {
            Error::Stale => Self::Stale,
            Error::Bounds => Self::Bounds,
            Error::Limit => Self::Limit,
            Error::FrameBusy => Self::FrameBusy,
            Error::Closed => Self::Closed,
            Error::Native => Self::NativeFailure,
            Error::Unavailable => Self::Unavailable,
        }
    }
}

#[derive(uniffi::Record)]
pub struct VtPoint {
    pub row: i32,
    pub col: i32,
}
impl VtPoint {
    fn point(self) -> Result<Point, VtError> {
        Ok(Point {
            row: self.row,
            col: self.col.try_into().map_err(|_| VtError::Bounds)?,
        })
    }
}

#[derive(uniffi::Record)]
pub struct VtSize {
    pub columns: i32,
    pub rows: i32,
    pub width: i32,
    pub height: i32,
}

fn dimension(n: i32) -> Result<u16, VtError> {
    n.try_into().map_err(|_| VtError::Unavailable)
}
impl VtSize {
    fn size(self) -> Result<Size, VtError> {
        Ok(Size {
            cols: dimension(self.columns)?,
            rows: dimension(self.rows)?,
            cell_width: dimension(self.width)?,
            cell_height: dimension(self.height)?,
        })
    }
}
