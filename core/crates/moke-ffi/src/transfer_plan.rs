// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Enum)]
pub enum DownloadWrite {
    Create,
    Truncate,
    Append,
}

#[uniffi::remote(Record)]
pub struct DownloadPlan {
    pub offset: i64,
    pub write: DownloadWrite,
}

#[uniffi::remote(Enum)]
pub enum UploadWrite {
    Exclusive,
    Replace,
    Resume,
}

#[uniffi::remote(Record)]
pub struct UploadPlan {
    pub offset: i64,
    /// None requires explicit confirmation before opening either stream.
    pub write: Option<UploadWrite>,
    /// If present, verify this length on the open handle before discarding the unacknowledged tail.
    pub rewind_from: Option<i64>,
}

#[uniffi::remote(Enum)]
pub enum CheckpointState {
    Queued,
    Running,
    Done,
    Cancelled,
    Failed,
}

#[uniffi::remote(Record)]
pub struct CheckpointTask {
    pub download: bool,
    pub state: CheckpointState,
}

#[uniffi::remote(Record)]
pub struct StoredDownload {
    pub index: u32,
    pub interrupted: bool,
}

#[uniffi::export]
pub fn transfer_authorized(
    expected: Option<TransferDestination>,
    telnet: bool,
    endpoint: RouteEndpoint,
    jump: Option<RouteEndpoint>,
    network: Option<RouteNetwork>,
) -> bool {
    domain::transfer_authorized(expected.as_ref(), telnet, endpoint, jump, network.as_ref())
}

#[uniffi::export]
pub fn plan_download(
    local_length: i64,
    append_supported: bool,
    saved_size: i64,
    saved_mtime: i64,
    remote_size: i64,
    remote_mtime: i64,
    directory: bool,
) -> DownloadPlan {
    domain::plan_download(
        local_length,
        append_supported,
        saved_size,
        saved_mtime,
        remote_size,
        remote_mtime,
        directory,
    )
}

#[uniffi::export]
pub fn upload_batch_bytes() -> i64 {
    domain::UPLOAD_BATCH_BYTES
}

#[uniffi::export]
pub fn plan_upload(
    done: i64,
    total: i64,
    local_size: i64,
    remote_size: Option<i64>,
    allow_overwrite: bool,
) -> UploadPlan {
    domain::plan_upload(done, total, local_size, remote_size, allow_overwrite)
}

#[uniffi::export]
pub fn upload_write(offset: i64, allow_overwrite: bool) -> UploadWrite {
    domain::upload_write(offset, allow_overwrite)
}

#[uniffi::export]
pub fn transfer_checkpoints(tasks: Vec<CheckpointTask>) -> Vec<StoredDownload> {
    domain::transfer_checkpoints(&tasks)
}
