// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::{Kernel, KernelError};
use moke_domain::{TmuxIntent, TmuxScope, tmux_machine::*};
use moke_kernel::{
    control::{Admission, OperationId},
    tmux::*,
};
use std::sync::{Arc, Mutex, Weak};
#[uniffi::remote(Record)]
pub struct TmuxClaimRoute {
    pub target: TmuxRoute,
    pub lineage: u64,
}
#[uniffi::remote(Enum)]
pub enum TmuxClaim {
    Claimed { execution: u64 },
    Rejected,
    Stale,
}
#[uniffi::remote(Enum)]
pub enum TmuxWrite {
    Accepted,
    Rejected,
    Stale,
}
#[uniffi::remote(Record)]
pub struct TmuxTask {
    pub id: OperationId,
    pub effect: TmuxEffect,
}
#[uniffi::remote(Enum)]
pub enum TmuxResource {
    Retired {
        id: OperationId,
    },
    CheckRoute {
        scope: TmuxScope,
    },
    Handoff {
        id: OperationId,
        scope: TmuxScope,
        accepted: bool,
        columns: u32,
        rows: u32,
    },
    Release {
        scope: TmuxScope,
    },
    Finished {
        root: OperationId,
    },
}
#[uniffi::remote(Record)]
pub struct TmuxDelivery {
    pub sequence: u64,
    pub views: Vec<TmuxView>,
    pub samples: Vec<u64>,
    pub tasks: Vec<TmuxTask>,
    pub resources: Vec<TmuxResource>,
}
#[uniffi::remote(Record)]
pub struct TmuxReceipt {
    pub accepted: bool,
    pub ticket: Option<u64>,
}

#[uniffi::remote(Enum)]
pub enum TmuxAnswer {
    Output {
        text: Option<String>,
    },
    Temporary {
        connection: TmuxRegistration,
    },
    Opened {
        connection_id: Option<String>,
    },
    Stored {
        failure: Option<TmuxRememberFailure>,
    },
    Failed,
}

#[derive(uniffi::Object)]
/// Storage can authorize a pending edit, never prolong the driver's lifetime.
pub struct TmuxAuthorization(Weak<Mutex<TmuxHub>>);

#[uniffi::export]
impl TmuxAuthorization {
    pub fn commit_remember(&self, check: TmuxRememberCheck) -> bool {
        self.0
            .upgrade()
            .is_some_and(|hub| hub.lock().is_ok_and(|mut h| h.commit_remember(check)))
    }
}

#[uniffi::export]
impl Kernel {
    pub async fn tmux_start(&self) -> Result<Arc<TmuxAuthorization>, KernelError> {
        Ok(Arc::new(TmuxAuthorization(Arc::downgrade(
            &self.0.tmux_start().await?,
        ))))
    }
    pub async fn tmux_fact(&self, input: TmuxInput) -> Result<TmuxReceipt, KernelError> {
        Ok(self.0.tmux_fact(input).await?)
    }
    pub async fn tmux_submit(
        &self,
        id: OperationId,
        scope: TmuxScope,
        action: TmuxAction,
    ) -> Result<Admission, KernelError> {
        Ok(self.0.tmux_submit(id, scope, action).await?)
    }
    pub async fn tmux_result(&self, id: OperationId) -> Result<Option<TmuxOutcome>, KernelError> {
        Ok(self.0.tmux_result(id).await?)
    }
    pub async fn tmux_retire(&self, id: OperationId, waiter_only: bool) -> Result<(), KernelError> {
        Ok(self.0.tmux_retire(id, waiter_only).await?)
    }
    pub async fn tmux_delivery(&self, sequence: u64) -> Result<Option<TmuxDelivery>, KernelError> {
        Ok(self.0.tmux_delivery(sequence).await?)
    }
    pub async fn tmux_intent(&self, scope: TmuxScope) -> Result<Option<TmuxIntent>, KernelError> {
        Ok(self.0.tmux_intent(scope).await?)
    }
    pub async fn tmux_start_temp(
        &self,
        id: OperationId,
        scope: TmuxScope,
    ) -> Result<bool, KernelError> {
        Ok(self.0.tmux_start_temp(id, scope).await?)
    }
    pub async fn tmux_snapshot(&self, scope: TmuxScope) -> Result<Option<TmuxView>, KernelError> {
        Ok(self.0.tmux_snapshot(scope).await?)
    }
    pub async fn tmux_finish(&self) -> Result<bool, KernelError> {
        Ok(self.0.tmux_finish().await?)
    }
    pub async fn tmux_claim(
        &self,
        id: OperationId,
        route: Option<TmuxClaimRoute>,
    ) -> Result<TmuxClaim, KernelError> {
        Ok(self.0.tmux_claim(id, route).await?)
    }
    pub async fn tmux_execution(&self, id: OperationId) -> Result<Option<u64>, KernelError> {
        Ok(self.0.tmux_execution(id).await?)
    }
    pub async fn tmux_answer(
        &self,
        id: OperationId,
        execution: Option<u64>,
        answer: TmuxAnswer,
    ) -> Result<bool, KernelError> {
        Ok(self.0.tmux_answer(id, execution, answer).await?)
    }
}
