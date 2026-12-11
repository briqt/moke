// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use std::fmt;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiPtySubprocess {
    pub master_fd: i32,
    pub pid: i32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Error)]
pub enum FfiPtyError {
    InvalidArgument { reason: String },
    OpenPty { reason: String },
    Fork { reason: String },
    WindowSize { reason: String },
    WaitPid { reason: String },
    UnsupportedPlatform,
}

impl fmt::Display for FfiPtyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidArgument { reason } => write!(f, "invalid pty argument: {reason}"),
            Self::OpenPty { reason } => write!(f, "pty setup failed: {reason}"),
            Self::Fork { reason } => write!(f, "pty fork failed: {reason}"),
            Self::WindowSize { reason } => write!(f, "pty window resize failed: {reason}"),
            Self::WaitPid { reason } => write!(f, "waitpid failed: {reason}"),
            Self::UnsupportedPlatform => write!(f, "pty subprocesses are unsupported on this OS"),
        }
    }
}

impl std::error::Error for FfiPtyError {}

impl From<moke_pty::PtyError> for FfiPtyError {
    fn from(err: moke_pty::PtyError) -> Self {
        match err {
            moke_pty::PtyError::InvalidArgument(reason) => Self::InvalidArgument { reason },
            moke_pty::PtyError::OpenPty(reason) => Self::OpenPty { reason },
            moke_pty::PtyError::Fork(reason) => Self::Fork { reason },
            moke_pty::PtyError::WindowSize(reason) => Self::WindowSize { reason },
            moke_pty::PtyError::WaitPid(reason) => Self::WaitPid { reason },
            moke_pty::PtyError::UnsupportedPlatform => Self::UnsupportedPlatform,
        }
    }
}

#[uniffi::export]
#[allow(clippy::too_many_arguments)]
pub fn pty_spawn_subprocess(
    cmd: String,
    cwd: String,
    args: Vec<String>,
    env_vars: Vec<String>,
    rows: i32,
    columns: i32,
    cell_width: i32,
    cell_height: i32,
) -> Result<FfiPtySubprocess, FfiPtyError> {
    let sub = moke_pty::spawn_subprocess(
        &cmd,
        &cwd,
        &args,
        &env_vars,
        rows,
        columns,
        cell_width,
        cell_height,
    )?;
    Ok(FfiPtySubprocess {
        master_fd: sub.master_fd,
        pid: sub.pid,
    })
}

#[uniffi::export]
pub fn pty_set_window_size(
    fd: i32,
    rows: i32,
    columns: i32,
    cell_width: i32,
    cell_height: i32,
) -> Result<(), FfiPtyError> {
    Ok(moke_pty::set_window_size(
        fd,
        rows,
        columns,
        cell_width,
        cell_height,
    )?)
}

#[uniffi::export]
pub fn pty_wait_for(pid: i32) -> Result<i32, FfiPtyError> {
    Ok(moke_pty::wait_for(pid)?)
}

#[uniffi::export]
pub fn pty_close_fd(fd: i32) {
    moke_pty::close_fd(fd);
}
