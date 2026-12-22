// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The storage steps of a login the kernel owns, run as operations of the
//! binding the login began on.

use super::{Storage, StoreBytes, StoreEdit, StoreResult, StoreStatus, edit};
use crate::control::OperationId;
use crate::network::{Boxed, LoginSteps};
use moke_domain::network::{login::startable, url};
use moke_domain::store::{RestoreNetwork, route_network};
use moke_domain::{RouteNetwork, RouteNetworkConfig};
use std::sync::Arc;

struct Bound {
    storage: Storage,
    root: OperationId,
}

impl Storage {
    /// `None` while no store is open.
    pub fn login_steps(&self) -> Option<Arc<dyn LoginSteps>> {
        Some(Arc::new(Bound {
            storage: self.clone(),
            root: self.active_root()?,
        }))
    }
}

/// An operation nobody waits for any more is cancelled and forgotten.
struct Observed<'a> {
    bound: &'a Bound,
    id: OperationId,
}

impl Drop for Observed<'_> {
    fn drop(&mut self) {
        let Bound { storage, root } = self.bound;
        storage.cancel(*root, self.id);
        storage.retire(*root, self.id);
    }
}

impl Bound {
    async fn run(&self, edit: StoreEdit) -> StoreResult {
        let id = match self.storage.submit_own(self.root, edit) {
            Ok(id) => id,
            Err(status) => return status.into(),
        };
        let _observed = Observed { bound: self, id };
        self.storage
            .result(self.root, id)
            .await
            .unwrap_or_else(|| StoreStatus::Cancelled.into())
    }
}

impl LoginSteps for Bound {
    fn tailnet(&self, entry: &StoreBytes) -> Option<RouteNetwork> {
        let row = edit::draft::<RestoreNetwork>(entry).ok()?.record;
        let network = route_network(&row);
        let usable = matches!(
            &network.config,
            RouteNetworkConfig::Tailscale { control_url } if url::valid(control_url)
        );
        (usable && startable(&row.device_name, "")).then_some(network)
    }

    fn save(&self, entry: StoreBytes, editing: bool) -> Boxed<'_, StoreResult> {
        Box::pin(self.run(StoreEdit::NetworkPut { entry, editing }))
    }

    fn prepare(&self, expected: RouteNetwork) -> Boxed<'_, StoreResult> {
        Box::pin(self.run(StoreEdit::NetworkPrepare { expected }))
    }
}
