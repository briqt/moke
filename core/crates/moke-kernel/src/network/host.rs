// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The production bridge: each call becomes a permission request on the
//! network root, admitted with its responsibility record in one ledger
//! transition. The host answers it like any other request; the ledger
//! reports admission and settlement on the record's channel.

use super::bridge::{NetBridge, NetCall, Refused, Settle, Settled};
use super::{Bind, Catalog, Network};
use crate::control::{Admission, OperationId};
use crate::platform::{HostRequest, Pending};
use crate::port::Port;
use std::sync::Arc;
use tokio::sync::mpsc::UnboundedSender;

pub(crate) struct HostBridge {
    port: Port,
    root: OperationId,
}

impl NetBridge for HostBridge {
    fn submit(
        &self,
        due: u64,
        call: NetCall,
        settle: UnboundedSender<Settled>,
    ) -> Result<(), Refused> {
        let root = self.root;
        self.port
            .try_dispatch(move |ledger, now| {
                let pending = Pending {
                    request: HostRequest::Net { call },
                    sink: None,
                    settle: Some((due, settle.clone())),
                };
                // Every later message comes from a later transition.
                let message = match ledger.request(root, pending, now) {
                    Some(op) => Settled {
                        due,
                        serial: op.serial,
                        settle: Settle::Admitted,
                    },
                    None => Settled {
                        due,
                        serial: 0,
                        settle: Settle::Refused,
                    },
                };
                let _ = settle.send(message);
            })
            .map_err(|_| Refused::NotExecuted)
    }
}

impl Network {
    /// Binds the runtime to the network root `root` of `port`; its calls
    /// become permission requests the host answers.
    pub fn open_on(
        &self,
        port: &Port,
        root: OperationId,
        model: String,
        catalog: Arc<dyn Catalog>,
    ) -> Admission {
        if root.instance != port.instance() {
            return Admission::Invalid;
        }
        self.open(Bind {
            root,
            bridge: Arc::new(HostBridge {
                port: port.clone(),
                root,
            }),
            catalog,
            clock: port.clock.clone(),
            lineage: port.lineage.clone(),
            handle: port.handle.clone(),
            model,
            instance: port.instance(),
        })
    }
}
