// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Separate durable routing identity from the lifetimes of its consumers.
use moke_domain::{EffectiveTarget, same_connection_target};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NetworkRevision(pub i32);
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SessionNetworkEpoch(pub u64);
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RuntimeGeneration(pub u64);
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LoginAttempt(pub u64);
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TransferAttempt(pub u64);

pub fn current_route(
    expected: &EffectiveTarget,
    epoch: SessionNetworkEpoch,
    current: &EffectiveTarget,
    current_epoch: SessionNetworkEpoch,
) -> bool {
    epoch == current_epoch && same_connection_target(expected, current)
}

/// Compare within the correct namespace, even when an ID is reused.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NetworkInstance {
    pub network_id: String,
    pub revision: NetworkRevision,
    pub generation: RuntimeGeneration,
}

impl NetworkInstance {
    pub fn owns_login(
        &self,
        current: &Self,
        attempt: LoginAttempt,
        hold: Option<LoginAttempt>,
    ) -> bool {
        self == current && Some(attempt) == hold
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransferKey {
    pub task_id: String,
    pub attempt: TransferAttempt,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PriorWrite {
    Stopped,
    InFlight,
    Unknown,
}

impl TransferKey {
    /// Route and destination checks are required again at the actual write.
    pub fn can_write(&self, active: Option<&Self>, previous: PriorWrite, authorized: bool) -> bool {
        active == Some(self) && previous == PriorWrite::Stopped && authorized
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StopResult {
    Stopped,
    Busy,
    Refused,
    Unknown,
}

impl StopResult {
    pub fn may_delete(self, retired: &NetworkInstance, pending: Option<&NetworkInstance>) -> bool {
        self == Self::Stopped && pending == Some(retired)
    }
}
