// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A flow never owns the storage executor while it waits for a host or CPU work.
//! Each step is conditional on all the records used to make its decision.
//! Its caller may hold the application's store lock until it returns, so a flow
//! never waits for a block to reload. A pending block ends it instead.

use super::{exec::Cache, host::Blobs, *};
use crate::{control::OperationId, port::Port};
use moke_domain::{
    RouteNetwork, RouteNetworkConfig, SshConfigContext, SshConfigError, SshConfigFile,
    SshConfigImport, SshConfigImported, control_url_has_private_parts, import_ssh_config,
    preview_ssh_config, store::*,
};
use moke_ssh::keys::{guess_kind_label, inspect, storage_id, with_comment_if_blank};
use std::{
    collections::HashMap,
    sync::{Arc, Weak},
};
use tokio::sync::{Mutex, watch};

type Result<T> = std::result::Result<T, StoreStatus>;

impl StoreEdit {
    pub(super) fn flow_key(&self) -> Option<&str> {
        match self {
            Self::HostDelete { .. }
            | Self::KeysMigrate { .. }
            | Self::Maintain { .. }
            | Self::SshConfigImport { .. }
            | Self::NetworkPut { editing: true, .. } => Some(""),
            Self::NetworkPrepare { expected }
            | Self::NetworkLogout { expected, .. }
            | Self::NetworkDelete { expected } => Some(&expected.id),
            _ => None,
        }
    }
    /// Every block the flow reads. Admission refuses the flow while any is pending.
    pub(super) fn flow_reads(&self) -> &'static [Block] {
        match self {
            Self::HostDelete { .. } => &[Block::Hosts, Block::Trust],
            Self::KeysMigrate { .. } | Self::Maintain { .. } => &[Block::Hosts, Block::Keys],
            Self::SshConfigImport { .. } => &SSH_CONFIG_READS,
            Self::NetworkPrepare { .. }
            | Self::NetworkLogout { .. }
            | Self::NetworkDelete { .. } => &[Block::Networks, Block::Hosts],
            _ => &[],
        }
    }
}

#[derive(Default, Clone)]
pub(super) struct Serial(Arc<std::sync::Mutex<HashMap<String, Weak<Mutex<()>>>>>);
impl Serial {
    pub fn for_edit(&mut self, edit: &StoreEdit) -> Arc<Mutex<()>> {
        if let StoreEdit::NetworkPut {
            entry,
            editing: true,
        } = edit
            && let Ok(row) = edit::draft::<RestoreNetwork>(entry)
        {
            return self.gate(&row.record.id);
        }
        self.gate(edit.flow_key().expect("flow"))
    }
    pub fn gate(&self, key: &str) -> Arc<Mutex<()>> {
        let mut gates = self.0.lock().unwrap();
        gates.retain(|_, v| v.strong_count() != 0);
        if let Some(gate) = gates.get(key).and_then(Weak::upgrade) {
            return gate;
        }
        let gate = Arc::new(Mutex::new(()));
        gates.insert(key.to_owned(), Arc::downgrade(&gate));
        gate
    }
}

/// A prepared document is private to a flow. It can only be persisted
/// after every input revision in the flow's view has been checked.
pub(super) struct Document {
    pub name: Block,
    pub bytes: StoreBytes,
    pub cleaned: Vec<Prepared>,
}

pub(super) enum StepWrite {
    Edit(Box<StoreEdit>),
    Document(Document),
}
impl StepWrite {
    pub fn holds_removal(&self) -> bool {
        match self {
            Self::Edit(edit) => matches!(**edit, StoreEdit::NetworkRemove { .. }),
            Self::Document(doc) => doc.name == Block::Networks && !doc.cleaned.is_empty(),
        }
    }
    /// Whoever asked for it learns how it ended, also after they gave it up.
    /// The backup settings may have been stored by then, and a page that is
    /// left must not say that they were discarded.
    fn answers(&self) -> bool {
        self.holds_removal()
            || matches!(self, Self::Edit(edit) if matches!(**edit, StoreEdit::SyncPut { .. }))
    }
}
impl From<StoreEdit> for StepWrite {
    fn from(value: StoreEdit) -> Self {
        Self::Edit(Box::new(value))
    }
}
impl From<Document> for StepWrite {
    fn from(value: Document) -> Self {
        Self::Document(value)
    }
}
pub(super) struct Step {
    pub edit: Option<StepWrite>,
    revisions: Vec<(Block, u64)>,
    epoch: Option<(String, u64)>,
    cancel: watch::Receiver<bool>,
}
impl Step {
    pub fn new(
        view: &StoreView,
        network: Option<&str>,
        edit: Option<StepWrite>,
        cancel: watch::Receiver<bool>,
    ) -> Self {
        Self {
            revisions: view.blocks.iter().map(|b| (b.name, b.revision)).collect(),
            epoch: network.map(|id| (id.to_owned(), view.epoch(id))),
            edit,
            cancel,
        }
    }
    pub fn cancelled(&self) -> bool {
        *self.cancel.borrow()
    }
    pub fn matches(&self, cache: &Cache) -> bool {
        if let Some(StepWrite::Document(doc)) = &self.edit {
            let reads = |block| self.revisions.iter().any(|(name, _)| *name == block);
            if !reads(doc.name) || (doc.name == Block::Trust && !reads(Block::Networks)) {
                return false;
            }
        }
        self.revisions.iter().all(|(name, rev)| {
            !cache.pending.contains(name)
                && cache.blocks.get(name).is_some_and(|v| v.revision == *rev)
        }) && self
            .epoch
            .as_ref()
            .is_none_or(|(id, epoch)| cache.epochs.get(id).copied().unwrap_or(0) == *epoch)
    }
}

impl StoreView {
    pub(super) fn block(&self, name: Block) -> &BlockView {
        self.blocks
            .iter()
            .find(|b| b.name == name)
            .expect("declared read")
    }
    pub(super) fn raw(&self, name: Block) -> &[u8] {
        self.block(name)
            .bytes
            .as_ref()
            .map_or(if name.route() { b"[]" } else { b"{}" }, StoreBytes::as_ref)
    }
    pub(super) fn document(&self, name: Block, bytes: impl Into<StoreBytes>) -> Option<Document> {
        let bytes = bytes.into();
        (bytes.as_ref() != self.raw(name)).then(|| Document {
            name,
            bytes,
            cleaned: Vec::new(),
        })
    }
    pub(super) fn epoch(&self, id: &str) -> u64 {
        self.epochs.get(id).copied().unwrap_or(0)
    }
}

pub(super) struct Flow<B> {
    pub(super) store: Storage,
    pub(super) operation: u64,
    pub(super) root: OperationId,
    pub(super) port: Port,
    pub(super) backend: Arc<B>,
    pub(super) cancel: watch::Receiver<bool>,
}

impl<B: Blobs> Flow<B> {
    pub fn new(
        store: Storage,
        operation: u64,
        root: OperationId,
        port: Port,
        backend: Arc<B>,
        cancel: watch::Receiver<bool>,
    ) -> Self {
        Self {
            store,
            operation,
            root,
            port,
            backend,
            cancel,
        }
    }
    pub(super) async fn stopped(&self) {
        let mut stop = self.cancel.clone();
        let _ = stop.wait_for(|stopped| *stopped).await;
    }
    pub async fn run(&self, edit: StoreEdit, lock: Arc<Mutex<()>>) -> StoreResult {
        if let StoreEdit::NetworkPut {
            entry,
            editing: true,
        } = edit
        {
            return self
                .edit_network(entry, lock)
                .await
                .unwrap_or_else(StoreResult::from);
        }
        let _serial = tokio::select! {biased; _=self.stopped()=>return StoreStatus::Cancelled.into(), guard=lock.lock()=>guard};
        let result = match edit {
            StoreEdit::HostDelete { id } => self.delete_host(id).await,
            StoreEdit::KeysMigrate { now } => self.migrate(now, false).await,
            StoreEdit::Maintain { now } => self.migrate(now, true).await,
            StoreEdit::SshConfigImport { request } => self.import_ssh_config(request).await,
            StoreEdit::NetworkPrepare { expected } => self.network(expected, Intent::Prepare).await,
            StoreEdit::NetworkLogout { expected, preview } => {
                self.network(expected, Intent::Logout(preview)).await
            }
            StoreEdit::NetworkDelete { expected } => self.network(expected, Intent::Delete).await,
            _ => unreachable!(),
        };
        result.unwrap_or_else(StoreResult::from)
    }
    async fn view(&self, names: &[Block], refresh: bool) -> Result<StoreView> {
        let view = tokio::select! {
            biased;
            _=self.stopped()=>return Err(StoreStatus::Cancelled),
            reply=self.store.read_view(self.root,names.to_vec(),exec::ReadPolicy::Retry,refresh)=>reply.ok_or(StoreStatus::Busy)?,
        };
        for block in &view.blocks {
            match block.state {
                ReadState::Unreadable => return Err(StoreStatus::Unreadable),
                ReadState::Failed => return Err(StoreStatus::Io),
                ReadState::Pending => return Err(StoreStatus::Unknown),
                _ => {}
            }
        }
        Ok(view)
    }
    pub(super) async fn step(
        &self,
        view: &StoreView,
        network: Option<&str>,
        edit: Option<impl Into<StepWrite>>,
    ) -> Result<StoreResult> {
        let step = Step::new(view, network, edit.map(Into::into), self.cancel.clone());
        // Cancellation is checked again at the decision point. Once one of
        // these is admitted, keep its caller until its physical result is known.
        let result = if step.edit.as_ref().is_some_and(StepWrite::answers) {
            self.store.step(self.root, step).await
        } else {
            tokio::select! {
                biased;
                _=self.stopped()=>return Err(StoreStatus::Cancelled),
                reply=self.store.step(self.root,step)=>reply,
            }
        };
        match result.status {
            StoreStatus::Saved | StoreStatus::Unchanged => Ok(result),
            status => Err(status),
        }
    }
    async fn delete_host(&self, id: String) -> Result<StoreResult> {
        let before = self.view(&[Block::Hosts], false).await?;
        let key = hosts(&before)?
            .iter()
            .find(|h| h.record.id == id)
            .and_then(|h| host_key(&h.record));
        let result = self
            .step(&before, None, Some(StoreEdit::HostRemove { id }))
            .await?;
        // The removal is durable. A later failure to forget must not report
        // that the host still exists or retry against a newer fingerprint.
        if let Some(key) = key {
            let _ = self.forget_unused(key).await;
        }
        Ok(result)
    }

    async fn forget_unused(&self, key: String) -> Result<()> {
        let live = self.view(&[Block::Hosts, Block::Trust], false).await?;
        if hosts(&live)?
            .iter()
            .any(|h| host_key(&h.record).as_ref() == Some(&key))
        {
            return Ok(());
        }
        let trust = parse(live.raw(Block::Trust)).map_err(|_| StoreStatus::Unreadable)?;
        if let Some(saved) = trust[&key].as_str() {
            let clear = StoreEdit::TrustSet {
                key,
                expected: Some(saved.to_owned()),
                waiter: None,
            };
            self.step(&live, None, Some(clear)).await?;
        }
        Ok(())
    }

    async fn maintain(&self) -> Result<()> {
        let view = self.view(&[Block::Hosts], false).await?;
        let mut records = hosts(&view)?;
        maintain_hosts(&mut records);
        let edit = view.document(Block::Hosts, encode(&records));
        self.step(&view, None, edit).await?;
        Ok(())
    }

    async fn migrate(&self, now: i64, maintain: bool) -> Result<StoreResult> {
        if maintain {
            self.maintain().await?;
        }
        let names = [Block::Hosts, Block::Keys];
        let original = self.view(&names, false).await?;
        let input = original.clone();
        // The per-binding migration lock limits this CPU worker to one. It
        // stays held until the worker returns, even if its observer retires.
        let (selected, mut conflicts, edit) = self
            .port
            .handle
            .spawn_blocking(move || prepare_keys(&input, now))
            .await
            .map_err(|_| StoreStatus::Io)??;
        // An unknown write may have completed. The next run reuses any key it
        // finds with the same material instead of adopting it again.
        self.step(&original, None, edit).await?;
        if !selected.is_empty() {
            self.view(&[Block::Keys], true).await?;
            let initial = hosts(&original)?;
            for attempt in 0..3 {
                let live = self.view(&names, false).await?;
                let mut current = hosts(&live)?;
                let keys = credentials(&live)?;
                let skipped = link_keys(&initial, &mut current, &keys, &selected);
                let update = live.document(Block::Hosts, encode(&current));
                match self.step(&live, None, update).await {
                    Err(StoreStatus::Conflict) if attempt < 2 => continue,
                    result => {
                        result?;
                        conflicts.extend(skipped);
                        break;
                    }
                }
            }
        }
        Ok(StoreResult {
            conflicts,
            ..StoreStatus::Saved.into()
        })
    }

    async fn import_ssh_config(&self, request: SshConfigImport) -> Result<StoreResult> {
        let request = Arc::new(request);
        let mut retries = 2;
        loop {
            let view = self.view(&SSH_CONFIG_READS, false).await?;
            let (input, port, request) = (view.clone(), self.port.clone(), request.clone());
            let (rows, imported) = self
                .port
                .handle
                .spawn_blocking(move || import_hosts(&input, &port, &request))
                .await
                .map_err(|_| StoreStatus::Io)??;
            let edit = view.document(Block::Hosts, encode(&rows));
            match self.step(&view, None, edit).await {
                // Something else was saved meanwhile. The import looks again, and refuses if that
                // makes a difference to what was chosen.
                Err(StoreStatus::Conflict) if retries > 0 => retries -= 1,
                result => {
                    return Ok(StoreResult {
                        imported: Some(imported),
                        ..result?
                    });
                }
            }
        }
    }

    async fn record(&self, id: &str) -> Result<(StoreView, Stored<RestoreNetwork>)> {
        let view = self.view(&[Block::Networks], false).await?;
        let mut records = edit::networks(view.raw(Block::Networks), &self.port)
            .map_err(|_| StoreStatus::Unreadable)?
            .into_iter()
            .filter(|n| n.record.id == id);
        let row = records.next().ok_or(StoreStatus::Missing)?;
        if records.next().is_some() {
            return Err(StoreStatus::Conflict);
        }
        Ok((view, row))
    }

    async fn check(&self, row: &Stored<RestoreNetwork>, epoch: u64) -> Result<StoreView> {
        let id = &row.record.id;
        let (view, current) = self.record(id).await.map_err(|e| {
            if e == StoreStatus::Missing {
                StoreStatus::Conflict
            } else {
                e
            }
        })?;
        if current != *row || view.epoch(id) != epoch {
            return Err(StoreStatus::Conflict);
        }
        Ok(view)
    }

    async fn edit_network(&self, entry: StoreBytes, lock: Arc<Mutex<()>>) -> Result<StoreResult> {
        use moke_domain::network::codes::NetCode;
        let draft = edit::draft::<RestoreNetwork>(&entry).map_err(|_| StoreStatus::Invalid)?;
        let key = draft.record.id.clone();
        let id = key.as_str();
        let (view, original) = self.record(id).await?;
        if original.record.kind != RestoreNetworkKind::Tailscale
            || original.record.control_url == draft.record.control_url
        {
            // A rename can still proceed while a cleanup is waiting. Recheck
            // its original revision so it cannot overwrite a server change.
            return self
                .step(
                    &view,
                    Some(id),
                    Some(StoreEdit::NetworkPut {
                        entry,
                        editing: true,
                    }),
                )
                .await;
        }
        let _serial = tokio::select! {biased; _=self.stopped()=>return Err(StoreStatus::Cancelled), guard=lock.lock()=>guard};
        let original_epoch = view.epoch(id);
        let current = self.check(&original, original_epoch).await?;
        let validate = |view: &StoreView| {
            let mut rows = edit::networks(view.raw(Block::Networks), &self.port)
                .map_err(|_| StoreStatus::Unreadable)?;
            let saved = put_network(&mut rows, draft.clone(), true)
                .map_err(|e| StoreResult::from(e).status)?;
            Ok::<_, StoreStatus>((rows, saved))
        };
        validate(&current)?;
        let _fence = self.port.network.fence(id);
        let mut config = catalog::config(&original.record, current.epoch(id));
        tokio::select! {
            biased;
            _=self.stopped()=>return Err(StoreStatus::Cancelled),
            permission=self.port.network.prepare_control(config.clone(),current.lineage)=>permission.map_err(|code| match code {
                NetCode::ControlChanged=>StoreStatus::Conflict,
                NetCode::Cancelled=>StoreStatus::Cancelled,
                _=>StoreStatus::Busy,
            })?,
        }
        // Stop may have waited behind edits to other networks. Only retry
        // conditional steps, never a stop, an epoch change or a retirement.
        let mut retries = 2;
        let epoch = loop {
            let current = self.check(&original, original_epoch).await?;
            validate(&current)?;
            let advance = StoreEdit::EpochAdvance {
                network: id.to_owned(),
            };
            match self.step(&current, Some(id), Some(advance)).await {
                Err(StoreStatus::Conflict) if retries > 0 => retries -= 1,
                result => break result?.epoch.ok_or(StoreStatus::Io)?,
            }
        };
        config.epoch = epoch;
        let prepared = config.prepared();
        let reply = tokio::select! {
            biased;
            _=self.stopped()=>return Err(StoreStatus::Cancelled),
            reply=self.backend.retire(config,true)=>reply,
        };
        match reply {
            NetworkCleanupResult::Absent | NetworkCleanupResult::Cleared { .. } => {}
            NetworkCleanupResult::Unfinished => return Err(StoreStatus::Busy),
            NetworkCleanupResult::Failed => return Err(StoreStatus::Io),
        }
        let proof = Prepared {
            id: prepared.network,
            revision: prepared.revision,
            epoch,
            tailnet: true,
            control_url: prepared.control,
            invalid_control: prepared.invalid_control,
        };
        let saved = loop {
            let current = self.check(&original, epoch).await?;
            let (rows, saved) = validate(&current)?;
            let mut doc = current
                .document(Block::Networks, encode(&rows))
                .ok_or(StoreStatus::Conflict)?;
            doc.cleaned.push(proof.clone());
            match self.step(&current, Some(id), Some(doc)).await {
                Err(StoreStatus::Conflict) if retries > 0 => retries -= 1,
                Err(status) => return Err(status),
                Ok(_) => break saved,
            }
        };
        Ok(StoreResult {
            value: Some(saved.to_string().into_bytes().into()),
            epoch: Some(epoch),
            ..StoreStatus::Saved.into()
        })
    }

    async fn network(&self, expected: RouteNetwork, intent: Intent) -> Result<StoreResult> {
        self.network_with_cleanup(expected, intent, |_, _| {}, &mut Vec::new())
            .await
    }

    pub(super) async fn network_with_cleanup(
        &self,
        expected: RouteNetwork,
        intent: Intent,
        // The network, and whether an identity of it was on this device.
        on_cleared: impl FnOnce(&str, bool),
        fences: &mut Vec<crate::network::Fence>,
    ) -> Result<StoreResult> {
        let id = expected.id.as_str();
        if id.is_empty() {
            return Err(StoreStatus::Invalid);
        }
        // Restore may have waited behind a login after its initial preflight.
        // Do not even cancel that login unless this is still the previewed identity.
        let checked =
            if let Intent::Logout(Some(preview)) | Intent::RestoreRemoval(preview) = &intent {
                let (view, row) = self.record(id).await?;
                let expected_row =
                    edit::draft::<RestoreNetwork>(preview).map_err(|_| StoreStatus::Invalid)?;
                if row.record != expected_row.record || !matches_expected(&row.record, &expected) {
                    return Err(StoreStatus::Conflict);
                }
                Some((row, view.epoch(id)))
            } else {
                None
            };
        // A login of this network ends here and now, wherever it waits.
        if !matches!(intent, Intent::Prepare) {
            self.port.network.cancel_login(id);
        }
        let (view, mut row) = if let Some((row, epoch)) = checked {
            (self.check(&row, epoch).await?, row)
        } else {
            let (view, row) = self.record(id).await?;
            if !matches_expected(&row.record, &expected) {
                return Err(StoreStatus::Conflict);
            }
            (view, row)
        };
        let tailnet = row.record.kind == RestoreNetworkKind::Tailscale;
        let next = if tailnet {
            row.record
                .revision
                .checked_add(1)
                .ok_or(StoreStatus::Invalid)?
        } else {
            row.record.revision
        };
        // No dial using the new epoch may reach the old instance. The
        // caller keeps all restore fences until the list write resolves.
        if !matches!(intent, Intent::Prepare) {
            fences.push(self.port.network.fence(id));
        }
        // The epoch is taken from this command, never from a later observer.
        let advanced = self
            .step(
                &view,
                Some(id),
                Some(StoreEdit::EpochAdvance {
                    network: id.to_owned(),
                }),
            )
            .await?;
        let epoch = advanced.epoch.ok_or(StoreStatus::Io)?;
        if tailnet {
            let current = self.check(&row, epoch).await?;
            // An unknown advance leaves the block pending. Do not wait for it to reload.
            self.step(
                &current,
                Some(id),
                Some(StoreEdit::NetworkAdvance { id: id.to_owned() }),
            )
            .await?;
            row.record.revision = next;
        }
        self.view(&[Block::Hosts], false).await?;
        let current = self.check(&row, epoch).await?;
        self.step(
            &current,
            Some(id),
            Some(StoreEdit::TmuxForget {
                network: id.to_owned(),
            }),
        )
        .await?;
        self.check(&row, epoch).await?;
        let invalid_control = tailnet && control_url_has_private_parts(&row.record.control_url);
        let prepared = Prepared {
            id: id.to_owned(),
            epoch,
            revision: next,
            tailnet,
            invalid_control,
            control_url: if tailnet && !invalid_control {
                row.record.control_url.clone()
            } else {
                String::new()
            },
        };
        let mut result = StoreResult {
            prepared: Some(prepared.clone()),
            epoch: Some(epoch),
            ..StoreStatus::Saved.into()
        };
        if matches!(intent, Intent::Prepare) {
            return Ok(result);
        }
        let config = catalog::config(&row.record, epoch);
        let reply = tokio::select! {
            biased;
            _ = self.stopped() => return Err(StoreStatus::Cancelled),
            answer = self.backend.retire(config, invalid_control) => answer,
        };
        let cleared = matches!(
            reply,
            NetworkCleanupResult::Cleared { .. } | NetworkCleanupResult::Absent
        );
        // The identity is gone even if the next check cannot run. This
        // notification is not authority to change the network list.
        if cleared {
            on_cleared(id, tailnet && reply != NetworkCleanupResult::Absent);
        }
        let current = self.check(&row, epoch).await?;
        result.cleanup = Some(reply);
        if !cleared {
            result.status = StoreStatus::Io;
            return Ok(result);
        }
        if matches!(intent, Intent::Delete) {
            let remove = StoreEdit::NetworkRemove {
                id: id.to_owned(),
                expected: row.value().to_string().into_bytes().into(),
                epoch,
            };
            self.step(&current, Some(id), Some(remove)).await?;
        }
        Ok(result)
    }
}

pub(super) enum Intent {
    Prepare,
    Logout(Option<StoreBytes>),
    RestoreRemoval(StoreBytes),
    Delete,
}

fn matches_expected(row: &RestoreNetwork, expected: &RouteNetwork) -> bool {
    match &expected.config {
        RouteNetworkConfig::Proxy { .. } => row.kind == RestoreNetworkKind::Proxy,
        RouteNetworkConfig::InvalidControl => {
            row.kind == RestoreNetworkKind::Tailscale
                && control_url_has_private_parts(&row.control_url)
        }
        RouteNetworkConfig::Tailscale { control_url, .. } => {
            row.kind == RestoreNetworkKind::Tailscale
                && !control_url_has_private_parts(&row.control_url)
                && row.control_url == *control_url
        }
    }
}

fn host_key(h: &RestoreHost) -> Option<String> {
    if h.host_protocol == RestoreHostProtocol::Telnet {
        return None;
    }
    let namespace = moke_domain::fingerprint_namespace(false, &h.jump_host_id, &h.network_id);
    Some(moke_domain::fingerprint_key(
        &h.host,
        h.port,
        namespace.as_deref(),
    ))
}

fn hosts(view: &StoreView) -> Result<Vec<Stored<RestoreHost>>> {
    edit::hosts(view.raw(Block::Hosts)).map_err(|_| StoreStatus::Unreadable)
}
fn credentials(view: &StoreView) -> Result<Vec<Stored<RestoreKey>>> {
    edit::credentials(view.raw(Block::Keys)).map_err(|_| StoreStatus::Unreadable)
}

const SSH_CONFIG_READS: [Block; 2] = [Block::Hosts, Block::Networks];

fn import_hosts(
    view: &StoreView,
    port: &Port,
    request: &SshConfigImport,
) -> Result<(Vec<Stored<RestoreHost>>, SshConfigImported)> {
    let networks = edit::networks(view.raw(Block::Networks), port);
    let networks = networks.map_err(|_| StoreStatus::Unreadable)?;
    let mut rows = hosts(view)?;
    let imported = import_ssh_config(request, &mut rows, &networks, edit::random_id)
        .map_err(|e| StoreResult::from(e).status)?;
    Ok((rows, imported))
}

impl Storage {
    /// Compares an SSH configuration with the saved hosts. Nothing is written.
    pub async fn preview_ssh_config(
        &self,
        port: &Port,
        root: OperationId,
        files: Vec<SshConfigFile>,
        username: String,
    ) -> SshConfigReply {
        let names = SSH_CONFIG_READS.to_vec();
        let Some(view) = self
            .read_view(root, names, exec::ReadPolicy::Retry, false)
            .await
        else {
            return SshConfigReply::Unavailable;
        };
        for block in &view.blocks {
            match block.state {
                ReadState::Values | ReadState::Missing => {}
                ReadState::Unreadable => return SshConfigReply::Unreadable,
                ReadState::Failed | ReadState::Pending => return SshConfigReply::Unavailable,
            }
        }
        let context = SshConfigContext {
            username,
            ..Default::default()
        };
        let input = port.clone();
        let work = move || {
            let networks = edit::networks(view.raw(Block::Networks), &input);
            let (Ok(rows), Ok(networks)) = (hosts(&view), networks) else {
                return SshConfigReply::Unreadable;
            };
            match preview_ssh_config(&files, &context, &rows, &networks) {
                Ok(preview) => SshConfigReply::Ready { preview },
                Err(SshConfigError::TooLarge) => SshConfigReply::TooLarge,
            }
        };
        let done = port.handle.spawn_blocking(work).await;
        done.unwrap_or(SshConfigReply::Unavailable)
    }
}

fn prepare_keys(
    view: &StoreView,
    now: i64,
) -> Result<(Vec<Selection>, Vec<String>, Option<Document>)> {
    let hosts = hosts(view)?;
    let mut keys = credentials(view)?;
    let (selected, conflicts) = select_keys(
        &hosts,
        &mut keys,
        now,
        storage_id,
        describe,
        with_comment_if_blank,
    );
    Ok((
        selected,
        conflicts,
        view.document(Block::Keys, encode(&keys)),
    ))
}

pub(super) fn describe(pem: &str, pass: &str) -> KeyDescription {
    match inspect(pem, pass, None) {
        Ok(key) => KeyDescription {
            comment: key.comment,
            public_key: key.public_key,
            fingerprint: key.fingerprint,
            algorithm: key.algorithm_label,
        },
        Err(_) => KeyDescription {
            comment: String::new(),
            public_key: String::new(),
            fingerprint: String::new(),
            algorithm: guess_kind_label(pem).to_owned(),
        },
    }
}
