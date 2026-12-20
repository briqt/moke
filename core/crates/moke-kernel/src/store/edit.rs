// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{exec::Cache, *};
use crate::{control::OperationId, port::Port};
use moke_domain::{store::*, tmux_machine::*, *};
use moke_ssh::keys::storage_id;

pub(super) struct Change {
    pub bytes: Option<StoreBytes>,
    pub waiter: Option<u64>,
    pub result: StoreResult,
}
impl From<Error> for StoreResult {
    fn from(e: Error) -> Self {
        match e {
            Error::Unreadable => StoreStatus::Unreadable,
            Error::Conflict => StoreStatus::Conflict,
            Error::Missing => StoreStatus::Missing,
            Error::Invalid => StoreStatus::Invalid,
            Error::TailnetLimit => StoreStatus::TailnetLimit,
            Error::DuplicateName => StoreStatus::DuplicateName,
        }
        .into()
    }
}
fn random_id() -> Result<String, Error> {
    let mut bytes = [0; 16];
    getrandom::getrandom(&mut bytes).map_err(|_| Error::Unreadable)?;
    bytes[6] = bytes[6] & 15 | 64;
    bytes[8] = bytes[8] & 63 | 128;
    let s = format!("{:032x}", u128::from_be_bytes(bytes));
    Ok(format!(
        "{}-{}-{}-{}-{}",
        &s[..8],
        &s[8..12],
        &s[12..16],
        &s[16..20],
        &s[20..]
    ))
}
pub(super) fn hosts(raw: &[u8]) -> Result<Vec<Stored<RestoreHost>>, Error> {
    rows(raw, storage_id, random_id)
}
pub(super) fn networks(raw: &[u8], port: &Port) -> Result<Vec<Stored<RestoreNetwork>>, Error> {
    network_rows(
        raw,
        storage_id,
        random_id,
        port.default_control.get().map_or("", String::as_str),
    )
}
pub(super) fn credentials(raw: &[u8]) -> Result<Vec<Stored<RestoreKey>>, Error> {
    keys(raw, storage_id, random_id)
}
pub(super) fn draft<T: Record>(raw: &StoreBytes) -> Result<Stored<T>, Error> {
    Stored::decode(parse(raw.as_ref())?, storage_id, || Err(Error::Invalid))
}
fn original<T: Record>(raw: &Option<StoreBytes>) -> Result<Option<T>, Error> {
    raw.as_ref()
        .map(|bytes| draft::<T>(bytes).map(|s| s.record))
        .transpose()
}
fn object(raw: &[u8]) -> Result<Object, Error> {
    let Value::Object(o) = parse(raw)? else {
        return Err(Error::Unreadable);
    };
    Ok(o)
}
fn bytes(map: Object) -> Vec<u8> {
    Value::Object(map).to_string().into_bytes()
}
fn check_layout(o: &Object) -> Result<(), Error> {
    for field in ["groupOrder", "collapsedGroups"] {
        if let Some(value) = o.get(field)
            && !value
                .as_array()
                .is_some_and(|rows| rows.iter().all(Value::is_string))
        {
            return Err(Error::Unreadable);
        }
    }
    if o.get("danglingJumpsCleared")
        .is_some_and(|v| !v.is_boolean())
    {
        return Err(Error::Unreadable);
    }
    Ok(())
}
pub(super) fn canonical(name: Block, raw: &[u8], port: &Port) -> Result<Vec<u8>, Error> {
    Ok(match name {
        Block::Hosts => encode(&hosts(raw)?),
        Block::Networks => encode(&networks(raw, port)?),
        Block::Keys => encode(&credentials(raw)?),
        Block::Sync => bytes(config(raw)?),
        Block::Layout => {
            let mut map = object(raw)?;
            check_layout(&map)?;
            // The host materializes these defaults even for a one-field edit.
            map.entry("groupOrder").or_insert_with(|| json!([]));
            map.entry("collapsedGroups").or_insert_with(|| json!([]));
            map.entry("danglingJumpsCleared").or_insert(false.into());
            bytes(map)
        }
        Block::Trust => {
            let map = object(raw)?;
            if !map.values().all(Value::is_string) {
                return Err(Error::Unreadable);
            }
            bytes(map)
        }
    })
}
pub(super) fn replace(
    name: Block,
    current: &[u8],
    doc: &StoreBytes,
    port: &Port,
) -> Result<Vec<u8>, Error> {
    let raw = doc.as_ref();
    macro_rules! merge {
        ($read:expr) => {{
            let mut next = $read(raw)?;
            preserve(&$read(current)?, &mut next);
            encode(&next)
        }};
    }
    Ok(match name {
        Block::Hosts => merge!(hosts),
        Block::Networks => merge!(|data| networks(data, port)),
        Block::Keys => merge!(credentials),
        Block::Sync => {
            let mut map = object(current)?;
            map.remove("lastBackupMillis");
            map.extend(config(raw)?);
            bytes(map)
        }
        _ => canonical(name, raw, port)?,
    })
}
impl Cache {
    pub(super) fn raw(&self, name: Block) -> &[u8] {
        self.blocks[&name]
            .bytes
            .as_ref()
            .map_or(if name.route() { b"[]" } else { b"{}" }, StoreBytes::as_ref)
    }
    fn route(&self, port: &Port, id: &str) -> Result<(EffectiveTarget, u64), Error> {
        let profiles = hosts(self.raw(Block::Hosts))?
            .iter()
            .map(|v| route_host(&v.record))
            .collect::<Vec<_>>();
        let nets = networks(self.raw(Block::Networks), port)?
            .iter()
            .map(|v| route_network(&v.record))
            .collect::<Vec<_>>();
        let keys = credentials(self.raw(Block::Keys))?
            .into_iter()
            .map(|v| RouteKey {
                id: v.record.id,
                available: true,
            })
            .collect::<Vec<_>>();
        let ready = CatalogState::Ready;
        let RouteDecision::Ready { target } =
            resolve_host_route(id, ready, &profiles, ready, &nets, ready, &keys)
        else {
            return Err(Error::Conflict);
        };
        let epoch = target
            .network
            .as_ref()
            .and_then(|n| self.epochs.get(&n.id))
            .copied()
            .unwrap_or(0);
        Ok((target, epoch))
    }
}
impl StoreEdit {
    pub(super) fn blocks(&self) -> (Vec<Block>, Option<Block>) {
        use Block::*;
        use StoreEdit::*;
        let dest = match self {
            HostDelete { .. }
            | KeysMigrate { .. }
            | Maintain { .. }
            | NetworkPrepare { .. }
            | NetworkLogout { .. }
            | NetworkDelete { .. } => unreachable!(),
            EpochAdvance { .. } => return (vec![], None),
            Replace { name: Trust, .. } => return (vec![Networks, Trust], Some(Trust)),
            Replace { name, .. } => *name,
            HostPut { .. }
            | HostRemove { .. }
            | HostTouch { .. }
            | HostReorder { .. }
            | TmuxForget { .. } => Hosts,
            TmuxRemember { .. } => return (vec![Hosts, Networks, Keys], Some(Hosts)),
            KeyPut { .. } | KeyRemove { .. } => Keys,
            NetworkPut { .. } | NetworkRemove { .. } | NetworkAdvance { .. } => Networks,
            SyncPut { .. } | SyncRecord { .. } | SyncClear => Sync,
            LayoutSet { .. } | LayoutMerge { .. } => Layout,
            TrustSet {
                waiter: Some(_), ..
            } => return (vec![Hosts, Networks, Keys, Trust], Some(Trust)),
            TrustSet { .. } => Trust,
        };
        (vec![dest], Some(dest))
    }
    pub(super) fn retryable(&self) -> bool {
        !matches!(
            self,
            Self::Replace { .. } | Self::TmuxRemember { .. } | Self::TrustSet { .. }
        )
    }
    pub(super) fn evaluate(&self, cache: &Cache, port: &Port) -> Result<Change, StoreResult> {
        use StoreEdit::*;
        let name = self.blocks().1.expect("persistent edit");
        let raw = cache.raw(name);
        let mut value = None;
        let mut waiter = None;
        let data = match self {
            HostDelete { .. }
            | KeysMigrate { .. }
            | Maintain { .. }
            | NetworkPrepare { .. }
            | NetworkLogout { .. }
            | NetworkDelete { .. }
            | EpochAdvance { .. } => unreachable!(),
            Replace {
                expected,
                doc,
                cleaned,
                networks_revision,
                ..
            } => {
                if name == Block::Trust
                    && *networks_revision != Some(cache.blocks[&Block::Networks].revision)
                {
                    return Err(Error::Conflict.into());
                }
                if !cleaned.is_empty() {
                    if name != Block::Networks {
                        return Err(Error::Invalid.into());
                    }
                    let current = networks(raw, port)?;
                    for proof in cleaned {
                        let mut rows = current.iter().filter(|n| n.record.id == proof.id);
                        let row = &rows.next().ok_or(Error::Conflict)?.record;
                        if rows.next().is_some()
                            || row.revision != proof.revision
                            || cache.epochs.get(&proof.id) != Some(&proof.epoch)
                        {
                            return Err(Error::Conflict.into());
                        }
                    }
                }
                if cache.blocks[&name].revision != *expected {
                    return Err(Error::Conflict.into());
                }
                match doc {
                    Some(doc) => replace(name, raw, doc, port)?,
                    None if name == Block::Sync => return Ok(clear()),
                    None => return Err(Error::Invalid.into()),
                }
            }
            HostPut {
                entry,
                editing,
                base,
            } => {
                let mut list = hosts(raw)?;
                value = Some(put_host(
                    &mut list,
                    draft(entry)?,
                    *editing,
                    original(base)?,
                )?);
                encode(&list)
            }
            HostRemove { id } => {
                let mut list = hosts(raw)?;
                list.retain(|v| v.record.id != *id);
                encode(&list)
            }
            HostTouch { id, at } => {
                let mut list = hosts(raw)?;
                list.iter_mut()
                    .find(|v| &v.record.id == id)
                    .ok_or(Error::Missing)?
                    .record
                    .last_connected_at = *at;
                encode(&list)
            }
            HostReorder { ids } => {
                let list = hosts(raw)?;
                let order = commit_list_order(
                    ReorderList::Hosts,
                    &list.iter().map(|v| v.record.id.clone()).collect::<Vec<_>>(),
                    ids,
                );
                encode(
                    &order
                        .into_iter()
                        .map(|i| list[i as usize].clone())
                        .collect::<Vec<_>>(),
                )
            }
            TmuxForget { network } => {
                let mut list = hosts(raw)?;
                forget(&mut list, network)?;
                encode(&list)
            }
            TmuxRemember {
                step,
                captured,
                persistent,
                session,
            } => {
                let mut list = hosts(raw)?;
                let h = &mut list
                    .iter_mut()
                    .find(|v| v.record.id == captured.id)
                    .ok_or(Error::Missing)?
                    .record;
                if !persistent
                    || h.persistence != RestoreSessionPersistence::Tmux
                    || !same_tmux_target(&route_host(h), captured)
                {
                    return Err(Error::Conflict.into());
                }
                if session.is_empty() || step.scope.target_stamp.trim().is_empty() {
                    return Err(Error::Invalid.into());
                }
                let (target, epoch) = cache.route(port, &h.id)?;
                let stamp =
                    tmux_target_stamp(&target.host, target.jump.as_ref(), target.network.as_ref());
                let check = TmuxRememberCheck {
                    step: step.clone(),
                    host_id: h.id.clone(),
                    route_stamp: stamp.clone(),
                    network_epoch: epoch as i64,
                    persistent: true,
                    saved_stamp: h.tmux_target_stamp.clone(),
                    saved_name: h.tmux_session_name.clone(),
                };
                let hub = port
                    .store_hub
                    .lock()
                    .unwrap()
                    .upgrade()
                    .ok_or(Error::Conflict)?;
                if !hub.lock().unwrap().commit_remember_named(check, session) {
                    return Err(Error::Conflict.into());
                }
                h.tmux_target_stamp = stamp;
                h.tmux_session_name.clone_from(session);
                encode(&list)
            }
            KeyPut {
                entry,
                editing,
                base,
            } => {
                let mut list = credentials(raw)?;
                value = Some(put_key(
                    &mut list,
                    draft(entry)?,
                    *editing,
                    original(base)?,
                )?);
                encode(&list)
            }
            KeyRemove { id } => {
                let mut list = credentials(raw)?;
                list.retain(|v| &v.record.id != id);
                encode(&list)
            }
            NetworkPut { entry, editing } => {
                let mut list = networks(raw, port)?;
                value = Some(put_network(&mut list, draft(entry)?, *editing)?);
                encode(&list)
            }
            NetworkAdvance { id } => {
                let mut list = networks(raw, port)?;
                let row = list
                    .iter_mut()
                    .find(|v| &v.record.id == id)
                    .ok_or(Error::Missing)?;
                if row.record.kind != RestoreNetworkKind::Tailscale {
                    return Err(Error::Invalid.into());
                }
                row.record.revision = row.record.revision.checked_add(1).ok_or(Error::Invalid)?;
                value = Some(row.value());
                encode(&list)
            }
            NetworkRemove {
                id,
                expected,
                epoch,
            } => {
                let mut list = networks(raw, port)?;
                let index = list
                    .iter()
                    .position(|v| &v.record.id == id)
                    .ok_or(Error::Missing)?;
                if cache.epochs.get(id) != Some(epoch)
                    || list[index].value().to_string().as_bytes() != expected.as_ref()
                {
                    return Err(Error::Conflict.into());
                }
                list.remove(index);
                encode(&list)
            }
            SyncClear => return Ok(clear()),
            SyncPut { entry } | SyncRecord { entry, .. } => {
                let at = match self {
                    SyncRecord { at, .. } => Some(*at),
                    _ => None,
                };
                let old = cache.blocks[&name]
                    .bytes
                    .as_ref()
                    .map(|v| config(v.as_ref()))
                    .transpose()?;
                let next =
                    sync_edit(old, config(entry.as_ref())?, at).ok_or(StoreStatus::Unchanged)?;
                bytes(next)
            }
            LayoutSet { .. } | LayoutMerge { .. } => {
                let mut map = object(raw)?;
                if let LayoutSet {
                    order,
                    collapsed,
                    cleared,
                } = self
                {
                    if let Some(v) = order {
                        map.insert("groupOrder".into(), json!(v));
                    }
                    if let Some(v) = collapsed {
                        map.insert("collapsedGroups".into(), json!(v));
                    }
                    if *cleared {
                        map.insert("danglingJumpsCleared".into(), true.into());
                    }
                } else if let LayoutMerge { incoming } = self {
                    let order = map
                        .entry("groupOrder")
                        .or_insert_with(|| json!([]))
                        .as_array_mut()
                        .ok_or(Error::Unreadable)?;
                    for s in incoming {
                        if !order.iter().any(|v| v.as_str() == Some(s)) {
                            order.push(s.clone().into())
                        }
                    }
                }
                bytes(map)
            }
            TrustSet {
                key,
                expected,
                waiter: source,
            } => {
                let mut map = object(raw)?;
                let current = map.get(key).and_then(Value::as_str);
                let proof = if let Some(serial) = source {
                    let id = OperationId {
                        instance: port.instance(),
                        serial: *serial,
                    };
                    let p = port.gates.inspect(id).ok_or(StoreStatus::Cancelled)?;
                    let (target, epoch) = cache
                        .route(port, &p.target.host.id)
                        .map_err(|_| StoreStatus::Cancelled)?;
                    if p.epoch != epoch || !same_connection_target(&p.target, &target) {
                        return Err(StoreStatus::Cancelled.into());
                    }
                    let hop = if p.jump {
                        target.jump.as_ref().ok_or(Error::Invalid)?
                    } else {
                        &target.host
                    };
                    let ns = target
                        .network
                        .as_ref()
                        .filter(|_| p.jump || target.jump.is_none())
                        .map(|n| n.id.as_str());
                    if fingerprint_key(&hop.endpoint.address, hop.endpoint.port, ns) != *key {
                        return Err(StoreStatus::Cancelled.into());
                    }
                    waiter = Some(*serial);
                    Some((id, p.fingerprint))
                } else {
                    None
                };
                let decision = fingerprint_commit(
                    current,
                    expected.as_deref(),
                    proof.as_ref().map(|(_, fp)| fp.as_str()),
                );
                if let Some((id, _)) = &proof {
                    let now = || port.clock.sample().elapsed;
                    if matches!(decision, FingerprintCommit::Conflict { .. }) {
                        if !port.gates.check_open(*id, now) {
                            return Err(StoreStatus::Cancelled.into());
                        }
                    } else {
                        port.gates.claim(*id, now).ok_or(StoreStatus::Cancelled)?;
                    }
                }
                match decision {
                    FingerprintCommit::AlreadyDone => return Err(StoreStatus::AlreadyDone.into()),
                    FingerprintCommit::Conflict { current } => {
                        return Err(StoreResult {
                            value: current.map(|s| s.into_bytes().into()),
                            ..StoreStatus::Conflict.into()
                        });
                    }
                    FingerprintCommit::Write => {}
                }
                if let Some((_, fp)) = proof {
                    map.insert(key.clone(), fp.into());
                } else {
                    map.remove(key);
                }
                bytes(map)
            }
        };
        let result = StoreResult {
            status: StoreStatus::Saved,
            value: value.map(|v: Value| v.to_string().into_bytes().into()),
            ..StoreStatus::Saved.into()
        };
        if data == raw && !matches!(self, Replace { .. }) {
            return Err(StoreResult {
                status: StoreStatus::Unchanged,
                ..result
            });
        }
        Ok(Change {
            bytes: Some(data.into()),
            waiter,
            result,
        })
    }
}
fn clear() -> Change {
    Change {
        bytes: None,
        waiter: None,
        result: StoreStatus::Saved.into(),
    }
}
