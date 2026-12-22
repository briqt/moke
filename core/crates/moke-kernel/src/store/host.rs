// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{
    control::OperationId,
    platform::{HostAnswer, HostRequest},
    port::{Port, Unanswered},
};
use std::sync::Arc;

pub(super) trait Blobs: Send + Sync + 'static {
    fn sync(&self, _call: SyncCall) -> impl Future<Output = Result<SyncReply, StoreStatus>> + Send {
        async { Err(StoreStatus::Unavailable) }
    }
    fn network(
        &self,
        request: HostRequest,
    ) -> impl Future<Output = Result<HostAnswer, StoreStatus>> + Send;
    fn retire(
        &self,
        config: crate::network::Config,
        local_only: bool,
    ) -> impl Future<Output = NetworkCleanupResult> + Send;
    fn revoked(&self, network: String, epoch: u64) -> impl Future<Output = ()> + Send;
    fn request(
        &self,
        call: StoreCall,
    ) -> impl Future<Output = Result<StoreReply, StoreStatus>> + Send;
}

pub(super) struct Host {
    pub port: Port,
    pub root: OperationId,
}
impl Blobs for Host {
    async fn sync(&self, call: SyncCall) -> Result<SyncReply, StoreStatus> {
        match self.network(HostRequest::Sync { call }).await? {
            HostAnswer::Sync { reply } => Ok(reply),
            _ => Err(StoreStatus::Io),
        }
    }

    async fn network(&self, request: HostRequest) -> Result<HostAnswer, StoreStatus> {
        self.port
            .try_ask(self.root, request)
            .await
            .map(|(answer, _)| answer)
            .map_err(|e| match e {
                Unanswered::Refused => StoreStatus::Busy,
                _ => StoreStatus::Unknown,
            })
    }

    async fn retire(
        &self,
        config: crate::network::Config,
        local_only: bool,
    ) -> NetworkCleanupResult {
        use crate::network::Retired;
        let id = config.network.clone();
        let epoch = config.epoch;
        match self
            .port
            .network
            .retire(self.root, &id, Some(config), epoch, local_only)
            .await
        {
            Retired::Cleared { logged_out } => NetworkCleanupResult::Cleared { logged_out },
            Retired::Absent => NetworkCleanupResult::Absent,
            Retired::Unfinished => NetworkCleanupResult::Unfinished,
            Retired::Failed => NetworkCleanupResult::Failed,
        }
    }

    async fn revoked(&self, network: String, epoch: u64) {
        let event = HostRequest::NetworkRevoked { network, epoch };
        loop {
            match self.port.try_ask(self.root, event.clone()).await {
                Ok((HostAnswer::Done, _)) | Err(Unanswered::Closed) => return,
                _ => tokio::time::sleep(std::time::Duration::from_millis(500)).await,
            }
        }
    }

    async fn request(&self, call: StoreCall) -> Result<StoreReply, StoreStatus> {
        match self
            .port
            .try_ask(self.root, HostRequest::Storage { call })
            .await
        {
            Ok((HostAnswer::Storage { reply }, _)) => Ok(reply),
            Err(Unanswered::Refused) => Err(StoreStatus::Busy),
            _ => Err(StoreStatus::Unknown),
        }
    }
}

#[derive(Clone, Default)]
pub struct TrustGates(Arc<std::sync::Mutex<std::collections::HashMap<OperationId, Proof>>>);
#[derive(Clone)]
pub struct Proof {
    pub target: Arc<moke_domain::EffectiveTarget>,
    pub epoch: u64,
    pub jump: bool,
    pub fingerprint: String,
    pub deadline: std::time::Duration,
}
impl TrustGates {
    pub(super) fn inspect(&self, id: OperationId) -> Option<Proof> {
        self.0.lock().unwrap().get(&id).cloned()
    }
    pub(crate) fn register(&self, id: OperationId, proof: Proof) {
        self.0.lock().unwrap().insert(id, proof);
    }
    pub(crate) fn close(&self, id: OperationId) {
        self.0.lock().unwrap().remove(&id);
    }
    // A mismatch before any write leaves the same live request free to decide again.
    pub(super) fn check_open(
        &self,
        id: OperationId,
        now: impl FnOnce() -> std::time::Duration,
    ) -> bool {
        self.0
            .lock()
            .unwrap()
            .get(&id)
            .is_some_and(|proof| now() < proof.deadline)
    }
    /// The request owner and the store compete for the same single-use proof.
    pub fn claim(
        &self,
        id: OperationId,
        now: impl FnOnce() -> std::time::Duration,
    ) -> Option<Proof> {
        let mut entries = self.0.lock().unwrap();
        entries.remove(&id).filter(|p| now() < p.deadline)
    }
}
