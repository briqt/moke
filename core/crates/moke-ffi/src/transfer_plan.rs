// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{self as domain, *};

#[uniffi::remote(Record)]
pub struct TransferSource {
    pub path: String,
    pub size: Option<i64>,
    pub modified: Option<i64>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
}

#[uniffi::remote(Record)]
pub struct TransferInput {
    pub upload: bool,
    pub done: i64,
    pub expected: Option<i64>,
    pub source: TransferSource,
    pub saved: Option<TransferSource>,
    pub target_exists: bool,
    pub target_size: Option<i64>,
    pub replace_confirmed: bool,
    pub append_supported: bool,
}

#[uniffi::remote(Enum)]
pub enum TransferAction {
    Create,
    Replace,
    Resume,
    Verify,
    Confirm,
    Changed,
    Unverifiable,
}

#[uniffi::remote(Record)]
pub struct TransferPlan {
    pub action: TransferAction,
    pub offset: i64,
    pub total: Option<i64>,
    pub sample_size: u32,
}

#[uniffi::remote(Enum)]
pub enum TransferStage {
    Open,
    Read,
    Write,
    Flush,
    Close,
    Verify,
}

#[uniffi::remote(Enum)]
pub enum TransferEffect {
    Untouched,
    PossiblyPartial,
    Unknown,
}

#[uniffi::remote(Enum)]
pub enum TransferStop {
    Cancelled,
    Interrupted,
}

#[uniffi::remote(Record)]
pub struct TransferFacts {
    pub start: i64,
    pub pos: i64,
    pub expected: Option<i64>,
    pub eof: bool,
    pub closed: bool,
    pub source_size: Option<i64>,
    pub target_size: Option<i64>,
    pub stop: Option<TransferStop>,
    pub failure: Option<TransferStage>,
    pub effect: TransferEffect,
}

#[uniffi::remote(Enum)]
pub enum TransferResult {
    Completed {
        pos: i64,
    },
    LengthMismatch {
        expected: i64,
        actual: i64,
    },
    Changed,
    Unverifiable,
    NeedsConfirmation,
    Failed {
        stage: TransferStage,
        confirmed: i64,
        effect: TransferEffect,
    },
    Cancelled,
    Interrupted,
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
pub fn plan_transfer(input: TransferInput) -> TransferPlan {
    domain::plan_transfer(input)
}

#[uniffi::export]
pub fn finish_transfer(facts: TransferFacts) -> TransferResult {
    domain::finish_transfer(facts)
}

#[uniffi::export]
pub fn upload_batch_bytes() -> i64 {
    domain::UPLOAD_BATCH_BYTES
}

#[uniffi::export]
pub fn transfer_checkpoints(tasks: Vec<CheckpointTask>) -> Vec<StoredDownload> {
    domain::transfer_checkpoints(&tasks)
}
