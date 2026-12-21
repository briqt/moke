// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{Block, ReadState, Storage, edit};
use crate::network::{Boxed, Catalog, Config, NetworkList, Setup, bridge::Secret};
use crate::{control::OperationId, port::Port};
use moke_domain::{control_url_has_private_parts, store::*};
use std::sync::Arc;

struct BoundCatalog {
    storage: Storage,
    root: OperationId,
    port: Port,
}

impl Storage {
    /// Keep reads on the original binding even if an old caller wakes after shutdown.
    pub fn network_catalog(&self, port: &Port) -> Option<Arc<dyn Catalog>> {
        Some(Arc::new(BoundCatalog {
            storage: self.clone(),
            root: self.active_root()?,
            port: port.clone(),
        }))
    }
}

impl Catalog for BoundCatalog {
    fn tailnets(&self) -> Boxed<'_, NetworkList> {
        Box::pin(async move {
            // Never park behind an unresolved write. Retry a failed read
            // against the store, not its cached unreadable result.
            let Some(view) = self
                .storage
                .view(self.root, vec![Block::Networks], false, true)
                .await
            else {
                return NetworkList::Unavailable;
            };
            let block = view.block(Block::Networks);
            match block.state {
                ReadState::Missing => NetworkList::Missing,
                ReadState::Values => {
                    let Some(rows) = block
                        .bytes
                        .as_ref()
                        .and_then(|bytes| edit::networks(bytes.as_ref(), &self.port).ok())
                    else {
                        return NetworkList::Unavailable;
                    };
                    NetworkList::Values(
                        rows.into_iter()
                            .filter(|row| row.record.kind == RestoreNetworkKind::Tailscale)
                            .map(|row| row.record.id.clone())
                            .collect(),
                    )
                }
                _ => NetworkList::Unavailable,
            }
        })
    }

    fn read(&self, network: &str) -> Boxed<'_, crate::network::CatalogRead> {
        use moke_domain::network::codes::NetCode;
        let id = network.to_owned();
        Box::pin(async move {
            let Some(view) = self
                .storage
                .view(self.root, vec![Block::Networks], true, false)
                .await
            else {
                return Err(if self.storage.active_root() == Some(self.root) {
                    NetCode::Busy
                } else {
                    NetCode::Cancelled
                });
            };
            let block = view.block(Block::Networks);
            match block.state {
                ReadState::Missing => return Ok(None),
                ReadState::Pending => return Err(NetCode::Busy),
                ReadState::Unreadable | ReadState::Failed => return Err(NetCode::Internal),
                ReadState::Values => {}
            }
            let raw = block.bytes.as_ref().ok_or(NetCode::Internal)?;
            let mut rows = edit::networks(raw.as_ref(), &self.port)
                .map_err(|_| NetCode::Internal)?
                .into_iter()
                .filter(|n| n.record.id == id);
            let Some(row) = rows.next() else {
                return Ok(None);
            };
            if rows.next().is_some() {
                return Err(NetCode::Internal);
            }
            Ok(Some((config(&row.record, view.epoch(&id)), view.lineage)))
        })
    }
}

pub(super) fn config(n: &RestoreNetwork, epoch: u64) -> Config {
    let setup = match n.kind {
        RestoreNetworkKind::Tailscale => {
            let invalid_control = control_url_has_private_parts(&n.control_url);
            Setup::Tailnet {
                control: if invalid_control {
                    String::new()
                } else {
                    n.control_url.clone()
                },
                device_name: n.device_name.clone(),
                invalid_control,
            }
        }
        RestoreNetworkKind::Proxy => {
            let kind = match n.proxy_type {
                RestoreProxyType::Socks5 => "socks5",
                RestoreProxyType::Socks4 => "socks4a",
                RestoreProxyType::Http => "http",
                RestoreProxyType::Https => "https",
            };
            Setup::Proxy {
                kind: kind.into(),
                host: n.proxy_host.clone(),
                port: u16::try_from(n.proxy_port).unwrap_or_default(),
                username: Secret::new(&n.username),
                password: if kind == "socks4a" {
                    Secret::default()
                } else {
                    Secret::new(&n.password)
                },
                ca: if kind == "https" && !n.extra_ca_pem.trim().is_empty() {
                    n.extra_ca_pem.clone()
                } else {
                    String::new()
                },
            }
        }
    };
    Config {
        network: n.id.clone(),
        revision: n.revision,
        epoch,
        setup,
    }
}
