// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One backup session per storage binding. Only an explicit cancellation
//! interrupts the operation. Retiring its receipt does not release its slot.
use super::{
    flows::{Flow, Intent, Serial},
    host::Blobs,
    *,
};
use moke_domain::store::*;
use moke_ssh::keys::{storage_id, with_comment_if_blank};
use moke_sync::{
    backup_name::{PREFIX, build_backup_name},
    crypto::{self, SyncCryptoError},
    restore_apply::*,
};
use std::collections::{HashMap, HashSet};
use zeroize::Zeroizing;

mod sensitive;
use sensitive::Opened;

const LIMIT: usize = 32 * 1024 * 1024;
const ALL: &[Block] = &[
    Block::Hosts,
    Block::Networks,
    Block::Keys,
    Block::Layout,
    Block::Trust,
];
type Result<T> = std::result::Result<T, StoreStatus>;

#[derive(Clone)]
pub enum BackupCommand {
    Clear,
    Configure {
        settings: StoreBytes,
        reuse_password: bool,
    },
    List,
    Upload,
    Download {
        name: String,
        etag: Option<String>,
    },
    Delete {
        name: String,
        etag: Option<String>,
    },
    Open {
        bytes: StoreBytes,
        password: Option<StoreBytes>,
    },
    Preview {
        file: u64,
        options: RestoreOptions,
        settings: bool,
    },
    Apply {
        preview: u64,
    },
    Close {
        file: u64,
    },
}
#[derive(Clone)]
pub enum DavOp {
    Ensure,
    List,
    Create { name: String, bytes: StoreBytes },
    Get { name: String },
    Delete { name: String, etag: Option<String> },
}
#[derive(Clone)]
pub enum SyncCall {
    Dav {
        config: StoreBytes,
        op: DavOp,
    },
    PrefsExport,
    PrefsImport {
        expected: StoreBytes,
        values: StoreBytes,
        expected_language: String,
        language: Option<String>,
    },
    DeviceInfo,
    NetworkRemovalsFinished {
        operation: u64,
        offline: Vec<String>,
    },
}
#[derive(Clone)]
pub enum SyncReply {
    Listed {
        files: StoreBytes,
    },
    Created,
    Exists,
    Body {
        bytes: StoreBytes,
        etag: Option<String>,
    },
    Done,
    DavFailed {
        failure: String,
        status: i32,
    },
    Exported {
        values: StoreBytes,
        language: String,
    },
    Imported {
        preferences: StoreStatus,
        language: StoreStatus,
    },
    Device {
        version: String,
        platform: String,
        device: String,
        created_at: String,
    },
}

impl SyncCall {
    pub(crate) fn accepts(&self, reply: &SyncReply) -> bool {
        use SyncReply::*;
        match self {
            Self::Dav { op, .. } => {
                matches!(reply, DavFailed { .. })
                    || matches!(
                        (op, reply),
                        (DavOp::Get { .. }, Body { .. })
                            | (DavOp::List, Listed { .. })
                            | (DavOp::Create { .. }, Created | Exists)
                            | (DavOp::Ensure | DavOp::Delete { .. }, Done)
                    )
            }
            Self::PrefsExport => matches!(reply, Exported { .. }),
            Self::PrefsImport { .. } => matches!(reply, Imported { .. }),
            Self::DeviceInfo => matches!(reply, Device { .. }),
            Self::NetworkRemovalsFinished { .. } => matches!(reply, Done),
        }
    }
}

#[derive(Default)]
pub(super) struct Session {
    file: Option<(u64, Zeroizing<Opened>)>,
    preview: Option<(u64, Zeroizing<Preview>)>,
}
struct Preview {
    local: RestoreSnapshot,
    options: RestoreOptions,
    changes: RestoreChanges,
    settings: bool,
    prefs: Value,
    language: String,
}
fn bytes(v: Value) -> StoreBytes {
    v.to_string().into_bytes().into()
}
fn value(data: StoreBytes) -> StoreResult {
    StoreResult {
        value: Some(data),
        ..StoreStatus::Saved.into()
    }
}
fn output(v: Value) -> StoreResult {
    value(bytes(v))
}
fn failure(code: &str, status: i32) -> StoreResult {
    StoreResult {
        status: StoreStatus::Io,
        ..output(json!({"error":code,"status":status}))
    }
}
fn json_value(data: &StoreBytes) -> Result<Value> {
    parse(data.as_ref()).map_err(|_| StoreStatus::Invalid)
}
fn readable(view: StoreView) -> Result<StoreView> {
    for b in &view.blocks {
        match b.state {
            ReadState::Unreadable => return Err(StoreStatus::Unreadable),
            ReadState::Pending => return Err(StoreStatus::Busy),
            ReadState::Failed => return Err(StoreStatus::Io),
            _ => {}
        }
    }
    Ok(view)
}

impl<B: Blobs> Flow<B> {
    // Only standalone backup operations can wait for reload. No caller of this
    // interface may hold a host storage lock. Ordinary flow steps never wait.
    async fn read_backup(&self, names: &[Block], refresh: bool) -> Result<StoreView> {
        self.read_with_policy(names, refresh, exec::ReadPolicy::Backup)
            .await
    }
    async fn read_with_policy(
        &self,
        names: &[Block],
        refresh: bool,
        policy: exec::ReadPolicy,
    ) -> Result<StoreView> {
        tokio::select! {biased;
            _=self.stopped()=>Err(StoreStatus::Cancelled),
            view=self.store.read_view(self.root,names.to_vec(),policy,refresh)=>readable(view.ok_or(StoreStatus::Busy)?),
        }
    }
    async fn sync_call(&self, call: SyncCall) -> Result<SyncReply> {
        tokio::select! {biased;
            _=self.stopped()=>Err(StoreStatus::Cancelled),
            reply=self.backend.sync(call)=>reply,
        }
    }
    fn snapshot(&self, v: &StoreView) -> Result<RestoreSnapshot> {
        let raw = |name| {
            v.blocks
                .iter()
                .find(|b| b.name == name)
                .map(|_| v.raw(name))
                .unwrap_or(if name.route() { b"[]" } else { b"{}" })
        };
        let layout = parse(raw(Block::Layout)).map_err(|_| StoreStatus::Unreadable)?;
        let trust = parse(raw(Block::Trust)).map_err(|_| StoreStatus::Unreadable)?;
        Ok(RestoreSnapshot {
            hosts: edit::hosts(raw(Block::Hosts))
                .map_err(|_| StoreStatus::Unreadable)?
                .into_iter()
                .map(|r| r.record)
                .collect(),
            networks: edit::networks(raw(Block::Networks), &self.port)
                .map_err(|_| StoreStatus::Unreadable)?
                .into_iter()
                .map(|r| r.record)
                .collect(),
            keys: edit::credentials(raw(Block::Keys))
                .map_err(|_| StoreStatus::Unreadable)?
                .into_iter()
                .map(|r| r.record)
                .collect(),
            group_order: strings(&layout["groupOrder"]),
            collapsed_groups: strings(&layout["collapsedGroups"]),
            fingerprints: fingerprints(&trust),
        })
    }
    async fn preferences(&self) -> Result<(Value, String)> {
        let SyncReply::Exported { values, language } =
            self.sync_call(SyncCall::PrefsExport).await?
        else {
            return Err(StoreStatus::Io);
        };
        let prefs = json_value(&values)?;
        if !prefs.is_object() {
            return Err(StoreStatus::Io);
        }
        Ok((prefs, language))
    }
    async fn settings(&self) -> Result<Object> {
        let v = self.read_backup(&[Block::Sync], false).await?;
        config(v.raw(Block::Sync)).map_err(|_| StoreStatus::Missing)
    }
    pub(super) async fn backup(
        &self,
        cmd: BackupCommand,
        session: &mut Session,
        gates: Serial,
    ) -> Result<StoreResult> {
        use BackupCommand::*;
        if *self.cancel.borrow() {
            return Err(StoreStatus::Cancelled);
        }
        match cmd {
            Open { bytes, password } => {
                *session = Session::default();
                if bytes.as_ref().len() > LIMIT {
                    return Ok(failure("TOO_LARGE", 0));
                }
                let password = match password {
                    Some(p) => p,
                    None => match self.settings().await {
                        Ok(mut cfg) => text(&mut cfg, "syncPassword").into_bytes().into(),
                        // The file then asks for its password.
                        Err(StoreStatus::Missing | StoreStatus::Unreadable) => Vec::new().into(),
                        Err(e) => return Err(e),
                    },
                };
                let default_control = self.port.default_control.get().cloned().unwrap_or_default();
                let file = self
                    .port
                    .handle
                    .spawn_blocking(move || {
                        let password =
                            std::str::from_utf8(password.as_ref()).map_err(|_| "CORRUPT")?;
                        let plain = Zeroizing::new(
                            crypto::decrypt(bytes.as_ref(), password).map_err(|e| match e {
                                SyncCryptoError::WrongPassword => "WRONG_PASSWORD",
                                SyncCryptoError::NewerFormat => "NEWER_FORMAT",
                                _ => "CORRUPT",
                            })?,
                        );
                        decode_bundle(
                            &plain,
                            &default_control,
                            storage_id,
                            flows::describe,
                            with_comment_if_blank,
                        )
                        .map(Opened::protect)
                        .map_err(|e| match e {
                            BundleError::Newer => "NEWER_FORMAT",
                            BundleError::Corrupt => "CORRUPT",
                        })
                    })
                    .await
                    .map_err(|_| StoreStatus::Io)?;
                if *self.cancel.borrow() {
                    return Err(StoreStatus::Cancelled);
                }
                let file = match file {
                    Ok(f) => f,
                    Err(e) => return Ok(failure(e, 0)),
                };
                let s = &file.snapshot;
                let info = json!({"file":self.operation,"meta":file.meta,"hosts":s.hosts.len(),"keys":s.keys.len(),
                    "networks":s.networks.len(),"fingerprints":s.fingerprints.len(),"settings":file.settings.as_object().map_or(0,Object::len)});
                session.file = Some((self.operation, file));
                Ok(output(info))
            }
            Close { file } => {
                if session.file.as_ref().is_some_and(|(id, _)| *id == file) {
                    *session = Session::default();
                }
                Ok(StoreStatus::Saved.into())
            }
            Preview {
                file,
                options,
                settings,
            } => {
                let (_, bundle) = session
                    .file
                    .as_ref()
                    .filter(|(id, _)| *id == file)
                    .ok_or(StoreStatus::Conflict)?;
                session.preview = None;
                let view = self.read_backup(ALL, false).await?;
                let (prefs, language) = self.preferences().await?;
                let local = self.snapshot(&view)?;
                let changes = restore_plan(&bundle.snapshot, &local, &options);
                let plan = Zeroizing::new(self::Preview {
                    local,
                    options,
                    changes,
                    settings,
                    prefs,
                    language,
                });
                let info = plan.summary(self.operation, &bundle.snapshot);
                session.preview = Some((self.operation, plan));
                Ok(output(info))
            }
            Apply { preview } => {
                let (_, plan) = session
                    .preview
                    .take_if(|(id, _)| *id == preview)
                    .ok_or(StoreStatus::Conflict)?;
                let (_, file) = session.file.as_ref().ok_or(StoreStatus::Conflict)?;
                self.restore(file, &plan, gates).await
            }
            Configure {
                settings,
                reuse_password,
            } => {
                let mut cfg = config(settings.as_ref()).map_err(|_| StoreStatus::Invalid)?;
                if reuse_password {
                    let password = text(&mut self.settings().await?, "syncPassword");
                    cfg.insert("syncPassword".into(), password.into());
                }
                let reply = self.dav(&cfg, DavOp::Ensure).await?;
                if !matches!(reply, SyncReply::Done) {
                    return dav_result(reply);
                }
                self.step(
                    &empty_view(),
                    None,
                    Some(StoreEdit::SyncPut {
                        entry: bytes(Value::Object(cfg)),
                    }),
                )
                .await
            }
            Clear => {
                self.step(&empty_view(), None, Some(StoreEdit::SyncClear))
                    .await
            }
            Upload => self.upload().await,
            List => {
                let cfg = self.settings().await?;
                dav_result(self.list_backups(&cfg).await?)
            }
            Download { name, etag } => {
                let cfg = match self.locate(self.settings().await?, &name).await? {
                    Ok(cfg) => cfg,
                    Err(failed) => return dav_result(failed),
                };
                let reply = self.dav(&cfg, DavOp::Get { name }).await?;
                let named = matches!(&reply, SyncReply::Body { etag: given, .. } if *given == etag);
                let mut result = dav_result(reply)?;
                // Shown in any case, but it is not certain that it is the version that was named.
                if result.status == StoreStatus::Saved && !named {
                    result.status = StoreStatus::Conflict;
                }
                Ok(result)
            }
            Delete { name, etag } => {
                let cfg = match self.locate(self.settings().await?, &name).await? {
                    Ok(cfg) => cfg,
                    Err(failed) => return dav_result(failed),
                };
                let op = DavOp::Delete {
                    name: name.clone(),
                    etag: etag.clone(),
                };
                let reply = self.dav(&cfg, op).await?;
                if !matches!(&reply, SyncReply::DavFailed { failure, .. } if failure == "CHANGED") {
                    return dav_result(reply);
                }
                // Nothing was deleted. A listing that fails or leaves the file out proves no more.
                let list = self.dav(&cfg, DavOp::List);
                let Ok(list) = tokio::time::timeout(crate::platform::DELETION, list).await else {
                    return dav_result(reply);
                };
                let SyncReply::Listed { files } = list? else {
                    return dav_result(reply);
                };
                let files = json_value(&files)?;
                let mut rows = files.as_array().into_iter().flatten();
                let Some(mut row) = rows.find(|row| row["name"] == name).cloned() else {
                    return dav_result(reply);
                };
                // Refused although it is the same version: this server cannot be asked for one.
                // Without the tag the next attempt goes by name, or the file could never go.
                if row["etag"].as_str() == etag.as_deref() {
                    row["etag"] = Value::Null;
                }
                Ok(StoreResult {
                    status: StoreStatus::Conflict,
                    ..output(json!({"current":row}))
                })
            }
        }
    }
    async fn dav(&self, cfg: &Object, op: DavOp) -> Result<SyncReply> {
        let url = cfg["url"].as_str().unwrap_or_default().trim();
        if !url
            .get(..8)
            .is_some_and(|s| s.eq_ignore_ascii_case("https://"))
            || url.len() <= 8
        {
            return Ok(SyncReply::DavFailed {
                failure: "INVALID_URL".into(),
                status: 0,
            });
        }
        let mut fields = Object::new();
        for k in ["url", "username", "password", "directory"] {
            fields.insert(k.into(), cfg[k].clone());
        }
        let call = SyncCall::Dav {
            config: bytes(Value::Object(fields)),
            op,
        };
        match self.sync_call(call).await {
            // An issued request with no receipt is never evidence of a collision.
            Err(StoreStatus::Unknown) => Ok(SyncReply::DavFailed {
                failure: "NETWORK".into(),
                status: 0,
            }),
            reply => reply,
        }
    }
    /// What the directory holds, and with it what the default one held up to
    /// 0.3.0-rc.1. Of two files with one name only the first is listed.
    async fn list_backups(&self, cfg: &Object) -> Result<SyncReply> {
        let reply = self.dav(cfg, DavOp::List).await?;
        let Some(earlier) = earlier_directory(cfg) else {
            return Ok(reply);
        };
        let mut files = match &reply {
            SyncReply::Listed { files } => rows(files)?,
            reply if failed_with(reply, &["NOT_FOUND"]) => Vec::new(),
            _ => return Ok(reply),
        };
        match self.dav(&earlier, DavOp::List).await? {
            SyncReply::Listed { files: more } => {
                for row in rows(&more)? {
                    if files.iter().all(|known| known["name"] != row["name"]) {
                        files.push(row);
                    }
                }
                Ok(SyncReply::Listed {
                    files: bytes(Value::Array(files)),
                })
            }
            // Without this the earlier ones would seem to be gone.
            failed if !failed_with(&failed, &["NOT_FOUND", "FORBIDDEN"]) => Ok(failed),
            _ => Ok(reply),
        }
    }
    /// `cfg` with the directory that holds `name`, or why that is not known.
    async fn locate(
        &self,
        cfg: Object,
        name: &str,
    ) -> Result<std::result::Result<Object, SyncReply>> {
        let Some(earlier) = earlier_directory(&cfg).filter(|_| !name.starts_with(PREFIX)) else {
            return Ok(Ok(cfg));
        };
        // No longer than a deletion may take, which waits for it.
        let list = self.dav(&cfg, DavOp::List);
        let Ok(list) = tokio::time::timeout(crate::platform::DELETION, list).await else {
            return Ok(Err(SyncReply::DavFailed {
                failure: "NETWORK".into(),
                status: 0,
            }));
        };
        Ok(match list? {
            SyncReply::Listed { files } if rows(&files)?.iter().any(|row| row["name"] == name) => {
                Ok(cfg)
            }
            SyncReply::Listed { .. } => Ok(earlier),
            reply if failed_with(&reply, &["NOT_FOUND"]) => Ok(earlier),
            reply => Err(reply),
        })
    }
    async fn upload(&self) -> Result<StoreResult> {
        let cfg = self.settings().await?;
        // Keep the snapshot guarded across both host calls, even when no
        // complete backup can be assembled.
        let mut bundle = Opened::protect(Bundle {
            snapshot: self.snapshot(&self.read_backup(ALL, false).await?)?,
            meta: Value::Null,
            settings: Value::Null,
            language: None,
        });
        let (settings, language) = self.preferences().await?;
        bundle.settings = settings;
        bundle.language = Some(language);
        let SyncReply::Device {
            version,
            platform,
            device,
            created_at,
        } = self.sync_call(SyncCall::DeviceInfo).await?
        else {
            return Err(StoreStatus::Io);
        };
        let stamp = local_stamp(&created_at).ok_or(StoreStatus::Invalid)?;
        bundle.meta = json!({"app":"moke-terminal","version":version,"platform":platform,"device":device,"createdAt":created_at});
        let password = Zeroizing::new(cfg["syncPassword"].as_str().unwrap_or_default().to_owned());
        let blob = self
            .port
            .handle
            .spawn_blocking(move || {
                let plain = Zeroizing::new(bundle.encode().to_string());
                crypto::encrypt(plain.as_bytes(), &password, Default::default())
            })
            .await
            .map_err(|_| StoreStatus::Io)?
            .map_err(|_| StoreStatus::Io)?;
        if blob.len() > LIMIT {
            return Ok(failure("TOO_LARGE", 0));
        }
        self.create(cfg, blob.into(), stamp, &device, &version, &platform)
            .await
    }
    async fn create(
        &self,
        cfg: Object,
        blob: StoreBytes,
        [y, m, d, h, min, s]: [i32; 6],
        device: &str,
        version: &str,
        platform: &str,
    ) -> Result<StoreResult> {
        for suffix in 1..=9 {
            let name = build_backup_name(
                y, m as u8, d as u8, h as u8, min as u8, s as u8, device, version, platform, suffix,
            );
            let create = || DavOp::Create {
                name: name.clone(),
                bytes: blob.clone(),
            };
            let mut reply = self.dav(&cfg, create()).await?;
            // The directory may be gone, or never have been made: settings from before
            // 0.3.0-rc.2 name another one.
            if failed_with(&reply, &["NOT_FOUND", "FORBIDDEN"]) {
                let made = self.dav(&cfg, DavOp::Ensure).await?;
                if !matches!(made, SyncReply::Done) {
                    return dav_result(made);
                }
                reply = self.dav(&cfg, create()).await?;
            }
            if matches!(reply, SyncReply::Exists) {
                continue;
            }
            if !matches!(reply, SyncReply::Created) {
                return dav_result(reply);
            }
            let at = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_millis() as i64;
            let _ = self
                .step(
                    &empty_view(),
                    None,
                    Some(StoreEdit::SyncRecord {
                        entry: bytes(Value::Object(cfg)),
                        at,
                    }),
                )
                .await;
            return Ok(output(json!({"name":name})));
        }
        Ok(failure("PROTOCOL", 412))
    }
}
/// Where the default directory was up to 0.3.0-rc.1, if `cfg` uses the default.
fn earlier_directory(cfg: &Object) -> Option<Object> {
    (cfg["directory"] == BACKUP_DIRECTORY).then(|| {
        let mut earlier = cfg.clone();
        earlier.insert("directory".into(), EARLIER_BACKUP_DIRECTORY.into());
        earlier
    })
}
fn rows(files: &StoreBytes) -> Result<Vec<Value>> {
    let Value::Array(rows) = json_value(files)? else {
        return Err(StoreStatus::Io);
    };
    Ok(rows)
}
fn failed_with(reply: &SyncReply, kinds: &[&str]) -> bool {
    matches!(reply, SyncReply::DavFailed { failure, .. } if kinds.contains(&failure.as_str()))
}
fn dav_result(reply: SyncReply) -> Result<StoreResult> {
    match reply {
        SyncReply::Body { bytes, .. } if bytes.as_ref().len() > LIMIT => {
            Ok(failure("TOO_LARGE", 0))
        }
        SyncReply::Body { bytes, .. } | SyncReply::Listed { files: bytes } => Ok(value(bytes)),
        SyncReply::Done => Ok(StoreStatus::Saved.into()),
        SyncReply::DavFailed {
            failure: code,
            status,
        } => Ok(failure(&code, status)),
        _ => Err(StoreStatus::Io),
    }
}
fn empty_view() -> StoreView {
    StoreView {
        blocks: vec![],
        epochs: HashMap::new(),
        lineage: 0,
    }
}

impl Preview {
    fn summary(&self, id: u64, file: &RestoreSnapshot) -> Value {
        let c = &self.changes;
        let mut out = json!({"preview":id,"settings":self.settings,
            "keysRequired":restore_keys_required(file,&self.local),"networksRequired":restore_networks_required(file,&self.local),
            "danglingKeys":c.dangling_keys,"danglingNetworks":c.dangling_networks,"selectable":c.selectable});
        if let Some(p) = &c.hosts {
            out["hosts"] = json!({"added":p.added.iter().map(display_name).collect::<Vec<_>>(),
                "updated":p.updated.len(),"removed":p.removed.iter().map(display_name).collect::<Vec<_>>(),
                "skipped":p.skipped.iter().map(display_name).collect::<Vec<_>>(),"layoutChanged":p.layout_changed});
        }
        if let Some(p) = &c.keys {
            out["keys"] = json!({"added":p.added.iter().map(|k|&k.name).collect::<Vec<_>>(),"updated":p.updated.len(),
                "removed":p.removed.iter().map(|k|&k.name).collect::<Vec<_>>()});
        }
        if let Some(p) = &c.networks {
            let names =
                |rows: &[RestoreNetwork]| rows.iter().map(|n| n.name.clone()).collect::<Vec<_>>();
            out["networks"] = json!({"added":names(&p.added),"updated":p.updated.len(),"removed":names(&p.removed),
                "reset":names(&p.identity_reset),"skipped":names(&p.skipped),
                "ended":p.ended().map(|n|&n.id).collect::<Vec<_>>()});
        }
        if let Some(p) = &c.fingerprints {
            out["fingerprints"] = json!({"added":p.added,"updated":p.updated,"removed":p.removed_keys.len(),
                "skipped":p.skipped});
        }
        out
    }
}

type Outcome = (RestoreStep, Option<StepReason>);
fn grade(changed: bool, reason: Option<StepReason>) -> Outcome {
    use RestoreStep::*;
    (
        match (changed, reason.is_some()) {
            (true, true) => Partial,
            (true, false) => Committed,
            (false, true) => Skipped,
            (false, false) => Unchanged,
        },
        reason,
    )
}
struct RestoreProgress {
    steps: Value,
    at: &'static str,
    language_changed: bool,
    /// The use of a network has ended for the restore.
    ended: bool,
    /// Networks this device was logged in to, or had an identity of, until now.
    cleared_identities: Vec<String>,
}

impl RestoreProgress {
    /// The network step ended before its list was known to be stored. The identities cleared
    /// before that are gone from this device either way, so they are reported by name.
    fn cleared_only(&self, reason: StepReason, local: &RestoreSnapshot) -> Option<Value> {
        if self.cleared_identities.is_empty() {
            return None;
        }
        let names = self
            .cleared_identities
            .iter()
            .filter_map(|id| local.networks.iter().find(|n| n.id == *id).map(|n| &n.name))
            .collect::<Vec<_>>();
        Some(json!({
            "step":"Partial", "reason":format!("{reason:?}"),
            "clearedIdentities":self.cleared_identities, "clearedNames":names,
            "listCommitConfirmed":false
        }))
    }
    fn busy(mut self, local: &RestoreSnapshot) -> StoreResult {
        // Once the network step returns normally its final grade takes precedence.
        if self.at == "networks"
            && let Some(step) = self.cleared_only(StepReason::Cleanup, local)
        {
            self.steps["networks"] = step;
        }
        StoreResult {
            status: StoreStatus::Busy,
            ..output(json!({"steps":self.steps,"abortedAt":self.at,
                "languageChanged":self.language_changed,"needsLogin":[]}))
        }
    }
    fn record_networks(&mut self, result: Result<Outcome>, local: &RestoreSnapshot) -> Result<()> {
        let (reason, result) = match result {
            // Busy ends the whole restore and is reported by its caller.
            Ok(_) | Err(StoreStatus::Busy | StoreStatus::Cancelled) => (None, result),
            Err(StoreStatus::Conflict) => {
                let stale = Some(StepReason::Stale);
                (stale, Ok(grade(self.ended, stale)))
            }
            Err(_) => (Some(StepReason::Cleanup), result),
        };
        if let Some(step) = reason.and_then(|reason| self.cleared_only(reason, local)) {
            self.steps["networks"] = step;
            return Ok(());
        }
        self.record("networks", result)
    }
    fn record(&mut self, name: &str, result: Result<Outcome>) -> Result<()> {
        let (step, reason) = match result {
            Ok(v) => v,
            Err(StoreStatus::Conflict) => grade(false, Some(StepReason::Stale)),
            Err(e @ (StoreStatus::Busy | StoreStatus::Cancelled)) => return Err(e),
            Err(_) => (RestoreStep::Failed, None),
        };
        self.steps[name] =
            json!({"step":format!("{step:?}"),"reason":reason.map(|r|format!("{r:?}"))});
        Ok(())
    }
}
fn rows_value<T: Record>(rows: &[T]) -> Value {
    json!(rows.iter().map(fields_of).collect::<Vec<_>>())
}
fn trust(s: &RestoreSnapshot) -> HashMap<String, String> {
    s.fingerprints
        .iter()
        .map(|f| (f.key.clone(), f.value.clone()))
        .collect()
}

#[derive(Default)]
struct Removals {
    fences: Vec<crate::network::Fence>,
    notify: bool,
    offline: Vec<String>,
}

impl<B: Blobs> Flow<B> {
    async fn restore(&self, file: &Bundle, plan: &Preview, gates: Serial) -> Result<StoreResult> {
        let mut progress = RestoreProgress {
            steps: json!({}),
            at: "preflight",
            language_changed: false,
            ended: false,
            cleared_identities: Vec::new(),
        };
        let stale = match self.apply_steps(file, plan, gates, &mut progress).await {
            Err(StoreStatus::Busy) => return Ok(progress.busy(&plan.local)),
            other => other?,
        };
        let mut needs_login = vec![];
        if !stale && let Ok(v) = self.read_backup(&[Block::Networks], false).await {
            for n in self
                .snapshot(&v)?
                .networks
                .into_iter()
                .filter(|n| n.kind == RestoreNetworkKind::Tailscale)
            {
                let snapshot = tokio::select! {
                    biased;
                    _ = self.stopped() => return Err(StoreStatus::Cancelled),
                    live = self.port.network.live(vec![n.id.clone()], true) => live,
                };
                if !snapshot.first().is_some_and(|s| {
                    s.marker == moke_domain::network::machine::Marker::Present
                        && !s.retiring
                        && s.control
                            .as_ref()
                            .is_none_or(|control| *control == n.control_url)
                }) {
                    needs_login.push(n.id)
                }
            }
        }
        if *self.cancel.borrow() {
            return Err(StoreStatus::Cancelled);
        }
        Ok(output(
            json!({"steps":progress.steps,"needsLogin":needs_login,"languageChanged":progress.language_changed}),
        ))
    }

    async fn apply_steps(
        &self,
        file: &Bundle,
        plan: &Preview,
        gates: Serial,
        progress: &mut RestoreProgress,
    ) -> Result<bool> {
        let live = self.snapshot(&self.read_backup(ALL, false).await?)?;
        let stale = restore_stale(&plan.local, &live, &plan.options).any()
            || (plan.settings
                && self.preferences().await? != (plan.prefs.clone(), plan.language.clone()));
        let skip = || Ok(grade(false, Some(StepReason::Stale)));
        if let Some(p) = &plan.changes.networks {
            progress.at = "networks";
            let outcome = if stale {
                skip()
            } else {
                let mut pending = Removals {
                    notify: !p.removed.is_empty(),
                    ..Default::default()
                };
                let result = self
                    .restore_networks(plan, p, gates, progress, &mut pending)
                    .await;
                // Early abandonment must not leave starts waiting on an unrelated category.
                self.finish_removals(&mut pending).await?;
                result
            };
            progress.record_networks(outcome, &plan.local)?;
        }
        if let Some(p) = &plan.changes.keys {
            progress.at = "keys";
            let outcome = if stale {
                skip()
            } else {
                self.restore_keys(plan, p).await
            };
            progress.record(progress.at, outcome)?;
        }
        if let Some(p) = &plan.changes.hosts {
            progress.at = "hosts";
            let outcome = if stale {
                skip()
            } else {
                self.restore_hosts(plan, p, &file.snapshot, progress).await
            };
            progress.record("hosts", outcome)?;
        }
        if let Some(p) = &plan.changes.fingerprints {
            progress.at = "fingerprints";
            let outcome = if stale {
                skip()
            } else {
                self.restore_trust(plan, p, &file.snapshot).await
            };
            progress.record(progress.at, outcome)?;
        }
        if plan.settings {
            progress.at = "settings";
            let outcome = if stale {
                skip()
            } else {
                self.restore_prefs(plan, file, &mut progress.language_changed)
                    .await
            };
            progress.record(progress.at, outcome)?;
        }
        Ok(stale)
    }

    fn prepare_restore(
        &self,
        view: &StoreView,
        name: Block,
        next: Value,
    ) -> Result<(StoreBytes, Option<flows::Document>)> {
        let expected = StoreBytes::from(
            edit::restore_document(name, view.raw(name), &bytes(next), &self.port)
                .map_err(|_| StoreStatus::Invalid)?,
        );
        let change = view.document(name, expected.clone());
        Ok((expected, change))
    }

    // An acknowledgement can be lost. Only repeat the idempotent release, never the cleanup.
    async fn finish_removals(&self, pending: &mut Removals) -> Result<()> {
        pending.fences.clear();
        while pending.notify {
            let call = SyncCall::NetworkRemovalsFinished {
                offline: pending.offline.clone(),
                operation: self.operation,
            };
            match self.sync_call(call).await {
                Ok(SyncReply::Done) => pending.notify = false,
                Err(StoreStatus::Cancelled) => return Err(StoreStatus::Cancelled),
                _ => tokio::select! {
                    _ = self.stopped() => return Err(StoreStatus::Cancelled),
                    _ = tokio::time::sleep(crate::platform::RETRY) => {},
                },
            }
        }
        Ok(())
    }

    // The decision covers every dependency in the same view. On a lost
    // receipt, wait outside the transaction and compare the actual record.
    async fn write_restore(
        &self,
        v: &StoreView,
        name: Block,
        next: Value,
        network: Option<(Vec<Prepared>, &mut Removals)>,
    ) -> Result<bool> {
        let (expected, mut change) = self.prepare_restore(v, name, next)?;
        let pending = network.map(|(proofs, pending)| {
            if let Some(doc) = &mut change {
                doc.cleaned = proofs;
            }
            pending
        });
        let changed = change.is_some();
        let result = self.step(v, None, change).await;
        if let Some(pending) = pending {
            // A removal step waits for the physical answer. A subsequent reload
            // can take arbitrarily long and no longer needs the pause.
            self.finish_removals(pending).await?;
        }
        match result {
            Ok(_) => Ok(changed),
            Err(e @ (StoreStatus::Conflict | StoreStatus::Busy | StoreStatus::Cancelled)) => Err(e),
            Err(e) => {
                let actual = if e == StoreStatus::Unknown {
                    // This is the restore's own submitted write. Its dependents
                    // must wait for resolution and a confirmed snapshot.
                    self.read_with_policy(&[name], false, exec::ReadPolicy::Wait)
                        .await?
                } else {
                    self.read_backup(&[name], true).await?
                };
                if actual.raw(name) == expected.as_ref() {
                    Ok(changed)
                } else {
                    Err(e)
                }
            }
        }
    }

    async fn restore_networks(
        &self,
        plan: &Preview,
        p: &RestoreNetworkPlan,
        gates: Serial,
        progress: &mut RestoreProgress,
        pending: &mut Removals,
    ) -> Result<Outcome> {
        let removed = p.removed.iter().map(|n| n.id.clone()).collect::<Vec<_>>();
        let mut proofs = HashMap::new();
        let mut failed = vec![];
        for n in p.ended() {
            let gate = gates.gate(&n.id);
            let result = {
                let _guard = tokio::select! {biased;_=self.stopped()=>return Err(StoreStatus::Cancelled),g=gate.lock()=>g};
                self.network_with_cleanup(
                    route_network(n),
                    if removed.contains(&n.id) {
                        Intent::RestoreRemoval(bytes(json!(fields_of(n))))
                    } else {
                        Intent::Logout(Some(bytes(json!(fields_of(n)))))
                    },
                    |id, identity| {
                        progress.ended = true;
                        if identity {
                            progress.cleared_identities.push(id.to_owned());
                        }
                    },
                    &mut pending.fences,
                )
                .await
            };
            match result {
                Ok(r) => {
                    if r.cleanup == Some(NetworkCleanupResult::Cleared { logged_out: false }) {
                        pending.offline.push(n.id.clone());
                        pending.notify = true;
                    }
                    if r.status != StoreStatus::Saved {
                        failed.push(n.id.clone());
                    }
                    proofs.insert(n.id.clone(), r.prepared.ok_or(StoreStatus::Io)?);
                }
                Err(StoreStatus::Missing) if removed.contains(&n.id) => {}
                Err(StoreStatus::Missing) => return Err(StoreStatus::Conflict),
                Err(e @ (StoreStatus::Conflict | StoreStatus::Busy | StoreStatus::Cancelled)) => {
                    return Err(e);
                }
                Err(StoreStatus::Unknown) => {
                    self.finish_removals(pending).await?;
                    self.read_backup(&[Block::Networks, Block::Hosts], false)
                        .await?;
                    return Err(StoreStatus::Io);
                }
                Err(_) => failed.push(n.id.clone()),
            }
        }
        let v = self.read_backup(&[Block::Networks], false).await?;
        let current = self.snapshot(&v)?.networks;
        let mut checked = vec![];
        for old in &plan.local.networks {
            let Some(now) = current.iter().find(|n| n.id == old.id) else {
                if removed.contains(&old.id) {
                    continue;
                }
                return Err(StoreStatus::Conflict);
            };
            let mut expected = old.clone();
            if let Some(proof) = proofs.get(&old.id) {
                if proof.epoch != v.epoch(&old.id) {
                    return Err(StoreStatus::Conflict);
                }
                expected.revision = proof.revision;
                checked.push(proof.clone());
            } else if removed.contains(&old.id) && !failed.contains(&old.id) {
                return Err(StoreStatus::Conflict);
            }
            if *now != expected {
                return Err(StoreStatus::Conflict);
            }
        }
        if current
            .iter()
            .any(|n| !plan.local.networks.iter().any(|x| x.id == n.id))
        {
            return Err(StoreStatus::Conflict);
        }
        // A restored ID can name files left by a previous installation.
        // Only add it after local cleanup, without starting the old node.
        for n in p
            .added
            .iter()
            .filter(|n| n.kind == RestoreNetworkKind::Tailscale)
        {
            let config = catalog::config(n, v.epoch(&n.id));
            let retired = tokio::select! {
                biased;
                _ = self.stopped() => return Err(StoreStatus::Cancelled),
                reply = self.backend.retire(config, true) => reply,
            };
            if !matches!(
                retired,
                NetworkCleanupResult::Absent | NetworkCleanupResult::Cleared { .. }
            ) {
                failed.push(n.id.clone());
            }
        }
        let next = reconcile_networks(&current, &p.result, &removed, &failed, &failed)
            .ok_or(StoreStatus::Conflict)?;
        let reason = if !failed.is_empty() {
            Some(StepReason::Cleanup)
        } else if !p.skipped.is_empty()
            || p.result.iter().any(|n| !next.iter().any(|x| x.id == n.id))
        {
            Some(StepReason::Capacity)
        } else {
            None
        };
        let written = self
            .write_restore(
                &v,
                Block::Networks,
                rows_value(&next),
                Some((checked, pending)),
            )
            .await?;
        Ok(grade(written || progress.ended, reason))
    }

    async fn restore_keys(&self, plan: &Preview, p: &RestoreKeyPlan) -> Result<Outcome> {
        let v = self.read_backup(&[Block::Keys], false).await?;
        let current = self.snapshot(&v)?;
        if restore_stale(&plan.local, &current, &plan.options).keys {
            return Err(StoreStatus::Conflict);
        }
        let removed = p.removed.iter().map(|k| k.id.clone()).collect::<Vec<_>>();
        let next = reconcile_keys(&current.keys, &p.result, &removed);
        let changed = self
            .write_restore(&v, Block::Keys, rows_value(&next), None)
            .await?;
        Ok(grade(changed, None))
    }

    async fn restore_hosts(
        &self,
        plan: &Preview,
        p: &RestoreHostPlan,
        file: &RestoreSnapshot,
        progress: &mut RestoreProgress,
    ) -> Result<Outcome> {
        let v = self
            .read_backup(
                &[Block::Hosts, Block::Layout, Block::Networks, Block::Keys],
                false,
            )
            .await?;
        let live = self.snapshot(&v)?;
        let stale = restore_stale(&plan.local, &live, &plan.options);
        if stale.hosts || stale.layout {
            return Err(StoreStatus::Conflict);
        }
        let blocked = restore_blocked(&plan.changes, file, &plan.local, &live).host_ids;
        let planned = p
            .result
            .iter()
            .filter_map(|h| {
                if blocked.contains(&h.id) {
                    live.hosts.iter().find(|old| old.id == h.id).cloned()
                } else {
                    Some(h.clone())
                }
            })
            .collect::<Vec<_>>();
        let removed = p.removed.iter().map(|h| h.id.clone()).collect::<Vec<_>>();
        let next = reconcile_hosts(&live.hosts, &planned, &removed);
        let changed = self
            .write_restore(&v, Block::Hosts, rows_value(&next), None)
            .await?;
        let reason =
            (!blocked.is_empty() || !p.skipped.is_empty()).then_some(StepReason::Dependency);
        progress.at = "layout";
        match self.restore_layout(plan, p, file).await {
            Err(StoreStatus::Busy) if changed => {
                progress.record("hosts", Ok(grade(true, Some(StepReason::Layout))))?;
                Err(StoreStatus::Busy)
            }
            Ok(moved) => Ok(grade(changed || moved, reason)),
            Err(e @ (StoreStatus::Busy | StoreStatus::Cancelled)) => Err(e),
            Err(_) if changed => Ok(grade(true, Some(StepReason::Layout))),
            Err(e) => Err(e),
        }
    }
    async fn restore_layout(
        &self,
        plan: &Preview,
        p: &RestoreHostPlan,
        file: &RestoreSnapshot,
    ) -> Result<bool> {
        for attempt in 0..3 {
            let v = self.read_backup(&[Block::Layout], false).await?;
            let mut layout = parse(v.raw(Block::Layout)).map_err(|_| StoreStatus::Unreadable)?;
            let current = self.snapshot(&v)?;
            if plan.options.replace {
                if plan.local.group_order != current.group_order
                    || plan.local.collapsed_groups.iter().collect::<HashSet<_>>()
                        != current.collapsed_groups.iter().collect()
                {
                    return Err(StoreStatus::Conflict);
                }
                if current.group_order == p.group_order
                    && current.collapsed_groups.iter().collect::<HashSet<_>>()
                        == p.collapsed_groups.iter().collect()
                {
                    return Ok(false);
                }
                let mut seen = HashSet::new();
                layout["groupOrder"] = json!(p.group_order);
                layout["collapsedGroups"] = json!(
                    p.collapsed_groups
                        .iter()
                        .filter(|s| seen.insert(*s))
                        .collect::<Vec<_>>()
                );
            } else {
                let mut order = current.group_order.clone();
                for g in &file.group_order {
                    if !order.contains(g) {
                        order.push(g.clone())
                    }
                }
                if order == current.group_order {
                    return Ok(false);
                }
                layout["groupOrder"] = json!(order);
            }
            match self.write_restore(&v, Block::Layout, layout, None).await {
                Err(StoreStatus::Conflict) if !plan.options.replace && attempt < 2 => continue,
                r => return r,
            }
        }
        unreachable!()
    }
    async fn restore_trust(
        &self,
        plan: &Preview,
        p: &RestoreFingerprintPlan,
        file: &RestoreSnapshot,
    ) -> Result<Outcome> {
        for attempt in 0..3 {
            let v = self
                .read_backup(&[Block::Trust, Block::Networks], false)
                .await?;
            let live = self.snapshot(&v)?;
            let blocked = restore_blocked(&plan.changes, file, &plan.local, &live).fingerprint_keys;
            let next = apply_fingerprint_plan(
                &trust(&live),
                &trust(&plan.local),
                &p.upserts,
                &p.removed_keys,
                &blocked,
            );
            let reason = if !next.conflicts.is_empty() {
                Some(StepReason::Stale)
            } else if !next.blocked.is_empty() {
                Some(StepReason::Dependency)
            } else {
                None
            };
            match self
                .write_restore(&v, Block::Trust, json!(next.result), None)
                .await
            {
                Err(StoreStatus::Conflict) if attempt < 2 => continue,
                r => return Ok(grade(r?, reason)),
            }
        }
        unreachable!()
    }
    async fn restore_prefs(
        &self,
        p: &Preview,
        file: &Bundle,
        changed: &mut bool,
    ) -> Result<Outcome> {
        let SyncReply::Imported {
            preferences,
            language,
        } = self
            .sync_call(SyncCall::PrefsImport {
                expected: bytes(p.prefs.clone()),
                values: bytes(file.settings.clone()),
                expected_language: p.language.clone(),
                language: file.language.clone(),
            })
            .await?
        else {
            return Err(StoreStatus::Io);
        };
        use StoreStatus::*;
        if !matches!(preferences, Saved | Unchanged) {
            return Err(preferences);
        }
        if language == Conflict {
            return Ok(grade(preferences == Saved, Some(StepReason::Stale)));
        }
        if !matches!(language, Saved | Unchanged) {
            return Err(language);
        }
        *changed = language == Saved;
        Ok(grade(*changed || preferences == Saved, None))
    }
}

#[cfg(test)]
#[path = "tests/backup.rs"]
mod tests;
