// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{Block, ReadState, Storage, edit, exec::ReadPolicy};
use crate::network::{Boxed, Catalog, Config, NetworkList, Setup, bridge::Secret};
use crate::{control::OperationId, port::Port};
use moke_domain::network::codes::NetCode;
use moke_domain::{
    CatalogState, RouteDecision, RouteKey, control_url_has_private_parts, resolve_host_route,
    store::*,
};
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

    fn networks(&self) -> Boxed<'_, Result<Vec<Config>, NetCode>> {
        Box::pin(async move {
            // The current state at once: a list behind an unresolved write
            // is read again later, not waited for.
            let view = self
                .storage
                .read_view(self.root, vec![Block::Networks], ReadPolicy::Retry, false)
                .await
                .ok_or(NetCode::Busy)?;
            let block = view.block(Block::Networks);
            match block.state {
                ReadState::Missing => Ok(Vec::new()),
                ReadState::Pending => Err(NetCode::Busy),
                ReadState::Unreadable | ReadState::Failed => Err(NetCode::Internal),
                ReadState::Values => Ok(edit::networks(view.raw(Block::Networks), &self.port)
                    .map_err(|_| NetCode::Internal)?
                    .iter()
                    .map(|row| config(&row.record, view.epoch(&row.record.id)))
                    .collect()),
            }
        })
    }

    fn route(&self, host: &str) -> Boxed<'_, RouteDecision> {
        let id = host.to_owned();
        Box::pin(async move {
            let names = vec![Block::Hosts, Block::Networks, Block::Keys];
            let read = self
                .storage
                .read_view(self.root, names, ReadPolicy::Retry, false);
            let Some(view) = read.await else {
                return RouteDecision::Loading;
            };
            let state = |name| match view.block(name).state {
                ReadState::Values | ReadState::Missing => CatalogState::Ready,
                ReadState::Pending => CatalogState::Loading,
                ReadState::Unreadable | ReadState::Failed => CatalogState::Unreadable,
            };
            // Loading or unreadable is not the same as absent: rows count
            // only when their list could be read and understood.
            fn rows<T, R>(
                state: CatalogState,
                read: Result<Vec<T>, Error>,
                row: impl Fn(&T) -> R,
            ) -> (CatalogState, Vec<R>) {
                match (state, read) {
                    (CatalogState::Ready, Ok(rows)) => (state, rows.iter().map(row).collect()),
                    (CatalogState::Ready, Err(_)) => (CatalogState::Unreadable, Vec::new()),
                    (state, _) => (state, Vec::new()),
                }
            }
            let hosts = rows(
                state(Block::Hosts),
                edit::hosts(view.raw(Block::Hosts)),
                |h| route_host(&h.record),
            );
            let networks = rows(
                state(Block::Networks),
                edit::networks(view.raw(Block::Networks), &self.port),
                |n| route_network(&n.record),
            );
            let keys = rows(
                state(Block::Keys),
                edit::credentials(view.raw(Block::Keys)),
                |k| RouteKey {
                    id: k.record.id.clone(),
                    available: true,
                },
            );
            resolve_host_route(
                &id,
                hosts.0,
                &hosts.1,
                networks.0,
                &networks.1,
                keys.0,
                &keys.1,
            )
        })
    }

    fn read(&self, network: &str) -> Boxed<'_, crate::network::CatalogRead> {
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
