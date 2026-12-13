// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::{
    RouteEndpoint, RouteNetwork, RouteNetworkConfig, TransferDestination,
    control_url_has_private_parts, transfer_destination,
};

/// Compare the exact original destination before any file operation. A missing binding
/// never grants authority, even if the current route is otherwise usable.
pub fn transfer_authorized(
    expected: Option<&TransferDestination>,
    telnet: bool,
    endpoint: RouteEndpoint,
    jump: Option<RouteEndpoint>,
    network: Option<&RouteNetwork>,
) -> bool {
    let Some(expected) = expected else {
        return false;
    };
    if telnet
        || matches!(
            network.map(|n| &n.config),
            Some(RouteNetworkConfig::InvalidControl)
        )
        || expected
            .control_url
            .as_deref()
            .is_some_and(control_url_has_private_parts)
    {
        return false;
    }
    *expected == transfer_destination(endpoint, jump, network)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DownloadWrite {
    Create,
    Truncate,
    Append,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DownloadPlan {
    pub offset: i64,
    pub write: DownloadWrite,
}

/// Local length is authoritative. A saved progress update may lag behind the sink.
/// If opening for append fails, replan with append_supported set to false.
pub fn plan_download(
    local_length: i64,
    append_supported: bool,
    saved_size: i64,
    saved_mtime: i64,
    remote_size: i64,
    remote_mtime: i64,
    directory: bool,
) -> DownloadPlan {
    if append_supported
        && !directory
        && local_length > 0
        && local_length < remote_size
        && (saved_size < 0 || saved_size == remote_size)
        && (saved_mtime < 0 || saved_mtime == remote_mtime)
    {
        return DownloadPlan {
            offset: local_length,
            write: DownloadWrite::Append,
        };
    }
    DownloadPlan {
        offset: 0,
        write: if local_length == 0 {
            DownloadWrite::Create
        } else {
            DownloadWrite::Truncate
        },
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UploadWrite {
    Exclusive,
    Replace,
    Resume,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct UploadPlan {
    pub offset: i64,
    /// None requires explicit confirmation before opening either stream.
    pub write: Option<UploadWrite>,
    /// If present, verify this length on the open handle before discarding the unacknowledged tail.
    pub rewind_from: Option<i64>,
}

/// Resume opens an existing file without CREATE or TRUNCATE. Any tail repair
/// must use the verified handle after the source is positioned.
pub fn upload_write(offset: i64, allow_overwrite: bool) -> UploadWrite {
    if offset > 0 {
        UploadWrite::Resume
    } else if allow_overwrite {
        UploadWrite::Replace
    } else {
        UploadWrite::Exclusive
    }
}

/// Maximum outstanding upload in one call to the native file writer.
pub const UPLOAD_BATCH_BYTES: i64 = 512 * 1024;

pub fn plan_upload(
    done: i64,
    total: i64,
    local_size: i64,
    remote_size: Option<i64>,
    allow_overwrite: bool,
) -> UploadPlan {
    // A first attempt has no positive checkpoint authorizing an existing file.
    let rewind_from = remote_size.filter(|&size| {
        done > 0
            && size > done
            && size - done <= UPLOAD_BATCH_BYTES
            && (total < 0 || size <= total)
            && (local_size < 0 || size <= local_size)
    });
    let resume = done > 0
        && (remote_size == Some(done) || rewind_from.is_some())
        && (total < 0 || (done < total && (local_size < 0 || local_size == total)));
    let offset = if resume { done } else { 0 };
    let write = match upload_write(offset, allow_overwrite) {
        UploadWrite::Exclusive if remote_size.is_some() => None,
        mode => Some(mode),
    };
    UploadPlan {
        offset,
        write,
        rewind_from: if resume { rewind_from } else { None },
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CheckpointState {
    Queued,
    Running,
    Done,
    Cancelled,
    Failed,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CheckpointTask {
    pub download: bool,
    pub state: CheckpointState,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct StoredDownload {
    pub index: u32,
    pub interrupted: bool,
}

/// Select rows for persistence in input order. Only on restore do active rows become failures.
pub fn transfer_checkpoints(tasks: &[CheckpointTask]) -> Vec<StoredDownload> {
    tasks
        .iter()
        .zip(0u32..)
        .filter_map(|(task, index)| {
            if !task.download {
                return None;
            }
            let interrupted = match task.state {
                CheckpointState::Queued | CheckpointState::Running => true,
                CheckpointState::Failed => false,
                CheckpointState::Done | CheckpointState::Cancelled => return None,
            };
            Some(StoredDownload { index, interrupted })
        })
        .collect()
}
