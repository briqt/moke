// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use sha2::{Digest, Sha256};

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

pub const UPLOAD_BATCH_BYTES: i64 = 512 * 1024;
pub const TRANSFER_SAMPLE: i64 = 64 * 1024;

/// Incremental evidence for what was uploaded, independent of batch boundaries.
#[derive(Clone, Default)]
pub struct TransferDigest(Sha256);

impl TransferDigest {
    pub fn update(&mut self, bytes: &[u8]) {
        self.0.update(bytes);
    }

    pub fn finish(self) -> [u8; 32] {
        self.0.finalize().into()
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TransferSource {
    pub path: String,
    pub size: Option<i64>,
    pub modified: Option<i64>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
}

#[derive(Clone, Debug)]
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

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransferAction {
    Create,
    Replace,
    Resume,
    Verify,
    Confirm,
    Changed,
    Unverifiable,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TransferPlan {
    pub action: TransferAction,
    pub offset: i64,
    pub total: Option<i64>,
    pub sample_size: u32,
}

fn matches_source(saved: &TransferSource, current: &TransferSource) -> bool {
    saved.path == current.path
        && saved.size.is_some()
        && saved.size == current.size
        && saved.modified.is_some()
        && saved.modified == current.modified
        && saved
            .uid
            .zip(saved.gid)
            .is_none_or(|owner| Some(owner) == current.uid.zip(current.gid))
}

/// Resume is a candidate only. Both streams must still prove the bounded sample.
pub fn plan_transfer(input: TransferInput) -> TransferPlan {
    use TransferAction::*;
    let source = &input.source;
    let total = input.expected.or(source.size);
    let plan = |action, offset: i64| TransferPlan {
        action,
        offset,
        total,
        sample_size: offset.min(TRANSFER_SAMPLE) as u32,
    };
    let stop = |action| plan(action, 0);
    if input.done < 0
        || source.path.is_empty()
        || [
            input.expected,
            source.size,
            source.modified,
            input.target_size,
        ]
        .into_iter()
        .flatten()
        .any(|n| n < 0)
        || (!input.target_exists && input.target_size.is_some())
    {
        return stop(Unverifiable);
    }
    let continuing = input.done > 0 || (!input.upload && input.target_exists);
    if input.expected.zip(source.size).is_some_and(|(a, b)| a != b) {
        return stop(if continuing { Confirm } else { Changed });
    }
    if !continuing {
        return stop(
            match (input.upload, input.target_exists, input.replace_confirmed) {
                (_, false, false) => Create,
                (true, true, true) if input.target_size.is_some() => Replace,
                _ => Confirm,
            },
        );
    }
    let (Some(length), Some(size), Some(saved)) = (source.size, input.target_size, &input.saved)
    else {
        return stop(Confirm);
    };
    let offset = if input.upload { input.done } else { size };
    if !matches_source(saved, source)
        || offset == 0
        || size < offset
        || size > length
        || size - offset > UPLOAD_BATCH_BYTES
        || (!input.upload && size < length && !input.append_supported)
    {
        return stop(Confirm);
    }
    plan(if offset == length { Verify } else { Resume }, offset)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransferStage {
    Open,
    Read,
    Write,
    Flush,
    Close,
    Verify,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransferEffect {
    Untouched,
    PossiblyPartial,
    Unknown,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransferStop {
    Cancelled,
    Interrupted,
}

#[derive(Debug, Clone, Copy)]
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

#[derive(Clone, Debug, PartialEq, Eq)]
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

pub fn finish_transfer(f: TransferFacts) -> TransferResult {
    use TransferResult::*;
    if let Some(stop) = f.stop {
        return match stop {
            TransferStop::Cancelled => Cancelled,
            TransferStop::Interrupted => Interrupted,
        };
    }
    if f.start < 0
        || f.pos < f.start
        || [f.expected, f.source_size, f.target_size]
            .into_iter()
            .flatten()
            .any(|n| n < 0)
    {
        return Unverifiable;
    }
    let failed = |stage| Failed {
        stage,
        confirmed: f.pos,
        effect: f.effect,
    };
    if let Some(stage) = f.failure {
        return failed(stage);
    }
    if !f.closed {
        return failed(TransferStage::Close);
    }
    let expected = f.expected.unwrap_or(f.pos);
    for actual in [f.source_size, Some(f.pos), f.target_size]
        .into_iter()
        .flatten()
    {
        if actual != expected {
            return LengthMismatch { expected, actual };
        }
    }
    if !f.eof {
        return failed(TransferStage::Read);
    }
    // With no data acknowledgements, an empty destination needs independent evidence.
    if f.pos == 0 && f.target_size.is_none() {
        return Unverifiable;
    }
    Completed { pos: f.pos }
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
