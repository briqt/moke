// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! An in-memory remote file system for file owners in virtual time. Any
//! operation can be held at a barrier or fail once; handles, dials and
//! aborts are counted.
#![allow(dead_code, reason = "Each file owner's tests use a part of it.")]
use super::fault::Dialed;
use super::remote::{Connector, Remote, RemoteFile, Stop};
use super::targets::UploadProof;
use crate::executor::Owner;
use moke_ssh::{
    HostKeys, IoKind, Ownership, SftpAttrs, SftpEntry, SshError,
    save::{SaveEvidence, SaveLink, SaveReason, SaveRequest, SaveResult, SaveStage},
};
use std::{
    collections::{BTreeMap, HashMap, HashSet, VecDeque},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};
use tokio::sync::watch;

/// Bounds the whole scenario, including any wait that precedes an assertion.
pub(super) async fn bounded(scenario: impl Future<Output = ()>) {
    tokio::time::timeout(std::time::Duration::from_secs(120), scenario)
        .await
        .expect("file scenario did not finish");
}

pub(crate) const HOME: &str = "/home/u";
pub(crate) const UID: u32 = 1000;
pub(crate) const NO_SUCH_FILE: u32 = 2;
pub(crate) const FAILURE: u32 = 4;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum Node {
    Dir {
        mode: u32,
    },
    File {
        bytes: Vec<u8>,
        mode: u32,
        mtime: u32,
    },
    Link {
        target: String,
    },
}

#[derive(Default)]
struct State {
    nodes: BTreeMap<String, Node>,
    opened: usize,
    closed: usize,
    connections: usize,
    aborts: usize,
    failures: VecDeque<(&'static str, SshError)>,
    dials: VecDeque<Result<(), Dialed>>,
    saves: VecDeque<SaveResult>,
    aborted_save: VecDeque<SaveResult>,
    exec: Option<String>,
    /// The owner and group of what is not the account's own.
    owners: HashMap<String, (u32, u32)>,
    /// The group of files made from now on, if it is not the account's.
    new_group: Option<u32>,
    keeps_owners: bool,
    /// Whether an open file is described without its owner.
    hides_owners: bool,
    /// The keys the address shows to new connections.
    host_keys: Option<HostKeys>,
    log: Vec<String>,
}

type Stall = Box<dyn FnOnce() + Send>;

pub(crate) struct Fs {
    state: Mutex<State>,
    held: watch::Sender<HashSet<&'static str>>,
    entered: watch::Sender<HashMap<&'static str, usize>>,
    stalls: Mutex<HashMap<&'static str, Stall>>,
}

pub(crate) fn reset() -> SshError {
    SshError::Io {
        kind: IoKind::Reset,
    }
}
fn status(status: u32) -> SshError {
    SshError::Sftp { status }
}

impl Fs {
    pub(crate) fn new() -> Arc<Self> {
        let fs = Arc::new(Self {
            state: Mutex::default(),
            held: watch::Sender::new(HashSet::new()),
            entered: watch::Sender::new(HashMap::new()),
            stalls: Mutex::default(),
        });
        fs.dir("/");
        fs.dir("/home");
        fs.dir(HOME);
        fs
    }
    pub(crate) fn dir(&self, path: &str) {
        self.put(path, Node::Dir { mode: 0o755 });
    }
    pub(crate) fn file(&self, path: &str, bytes: &[u8]) {
        self.put(
            path,
            Node::File {
                bytes: bytes.to_vec(),
                mode: 0o644,
                mtime: 100,
            },
        );
    }
    pub(crate) fn link(&self, path: &str, target: &str) {
        self.put(
            path,
            Node::Link {
                target: target.into(),
            },
        );
    }
    pub(crate) fn put(&self, path: &str, node: Node) {
        self.state.lock().unwrap().nodes.insert(path.into(), node);
    }
    pub(crate) fn node(&self, path: &str) -> Option<Node> {
        self.state.lock().unwrap().nodes.get(path).cloned()
    }
    pub(crate) fn paths(&self) -> Vec<String> {
        self.state.lock().unwrap().nodes.keys().cloned().collect()
    }
    /// Mutating requests in the order the server executed them.
    pub(crate) fn log(&self) -> Vec<String> {
        self.state.lock().unwrap().log.clone()
    }
    /// Handles opened and closed, directories included.
    pub(crate) fn handles(&self) -> (usize, usize) {
        let s = self.state.lock().unwrap();
        (s.opened, s.closed)
    }
    pub(crate) fn connections(&self) -> usize {
        self.state.lock().unwrap().connections
    }
    pub(crate) fn aborts(&self) -> usize {
        self.state.lock().unwrap().aborts
    }
    /// Operations entered so far, held ones included.
    pub(crate) fn calls(&self, op: &'static str) -> usize {
        self.entered.borrow().get(op).copied().unwrap_or(0)
    }
    /// The next `op` fails with `error`.
    pub(crate) fn fail(&self, op: &'static str, error: SshError) {
        self.state.lock().unwrap().failures.push_back((op, error));
    }
    /// The next dial fails with `failure`.
    pub(crate) fn fail_dial(&self, failure: Dialed) {
        self.state.lock().unwrap().dials.push_back(Err(failure));
    }
    pub(crate) fn save_result(&self, result: SaveResult) {
        self.state.lock().unwrap().saves.push_back(result);
    }
    /// What a save reports when its connection ends while it is held.
    pub(crate) fn aborted_save(&self, result: SaveResult) {
        self.state.lock().unwrap().aborted_save.push_back(result);
    }
    pub(crate) fn exec_output(&self, output: Option<&str>) {
        self.state.lock().unwrap().exec = output.map(Into::into);
    }
    /// Another server answers at the address from now on.
    pub(crate) fn host_keys(&self, keys: HostKeys) {
        self.state.lock().unwrap().host_keys = Some(keys);
    }
    pub(crate) fn own(&self, path: &str, owner: (u32, u32)) {
        self.state.lock().unwrap().owners.insert(path.into(), owner);
    }
    /// Files made from now on belong to `group`, and are given to another
    /// one only if that is `allowed`.
    pub(crate) fn group_new_files(&self, group: u32, allowed: bool) {
        let mut s = self.state.lock().unwrap();
        s.new_group = Some(group);
        s.keeps_owners = !allowed;
    }
    pub(crate) fn hide_owners(&self) {
        self.state.lock().unwrap().hides_owners = true;
    }
    /// What the server tells of `path` itself.
    pub(crate) fn attrs_of(&self, path: &str) -> Option<SftpAttrs> {
        let s = self.state.lock().unwrap();
        let mut attrs = Self::attrs(s.nodes.get(path)?);
        if let Some((uid, gid)) = s.owners.get(path) {
            (attrs.uid, attrs.gid) = (Some(*uid), Some(*gid));
        }
        Some(attrs)
    }
    /// Operations named `op` wait at a barrier until released.
    pub(crate) fn hold(&self, op: &'static str) {
        self.held.send_modify(|h| {
            h.insert(op);
        });
    }
    pub(crate) fn release(&self, op: &'static str) {
        self.held.send_modify(|h| {
            h.remove(op);
        });
    }
    /// The next `op` runs `stall` on its own thread once released, before it
    /// completes: inside the poll of whatever awaits it.
    pub(crate) fn stall(&self, op: &'static str, stall: impl FnOnce() + Send + 'static) {
        self.stalls.lock().unwrap().insert(op, Box::new(stall));
    }
    /// As [Self::stall], but not before `op` was done `count` more times.
    pub(crate) fn after(
        self: &Arc<Self>,
        op: &'static str,
        count: u32,
        stall: impl FnOnce() + Send + 'static,
    ) {
        if count == 0 {
            return self.stall(op, stall);
        }
        let fs = self.clone();
        self.stall(op, move || fs.after(op, count - 1, stall));
    }
    /// Waits until `op` was entered `count` times.
    pub(crate) async fn entered(&self, op: &'static str, count: usize) {
        let mut entered = self.entered.subscribe();
        tokio::time::timeout(
            std::time::Duration::from_secs(10),
            entered.wait_for(|e| e.get(op).copied().unwrap_or(0) >= count),
        )
        .await
        .unwrap_or_else(|_| panic!("never reached {op} call {count}"))
        .expect("file system stopped");
    }
    pub(crate) fn connector(self: &Arc<Self>) -> FakeConnector {
        FakeConnector(self.clone())
    }
    fn take_failure(&self, op: &'static str) -> Option<SshError> {
        let mut s = self.state.lock().unwrap();
        let index = s.failures.iter().position(|(name, _)| *name == op)?;
        s.failures.remove(index).map(|(_, error)| error)
    }
    async fn barrier(&self, op: &'static str, dead: Option<&watch::Sender<bool>>) -> bool {
        self.entered.send_modify(|e| *e.entry(op).or_default() += 1);
        let mut held = self.held.subscribe();
        let release = held.wait_for(|h| !h.contains(op));
        let released = match dead {
            Some(dead) => {
                let mut dead = dead.subscribe();
                tokio::select! {
                    _ = release => true,
                    _ = dead.wait_for(|d| *d) => false,
                }
            }
            None => {
                let _ = release.await;
                true
            }
        };
        let stall = self.stalls.lock().unwrap().remove(op);
        if let Some(stall) = stall {
            stall();
        }
        released
    }
    pub(crate) fn attrs(node: &Node) -> SftpAttrs {
        let (size, mode, mtime) = match node {
            Node::Dir { mode } => (4096, 0o040000 | mode, 1),
            Node::File { bytes, mode, mtime } => (bytes.len() as u64, 0o100000 | mode, *mtime),
            Node::Link { target } => (target.len() as u64, 0o120777, 1),
        };
        SftpAttrs {
            size: Some(size),
            mtime: Some(mtime),
            uid: Some(UID),
            gid: Some(UID),
            mode: Some(mode),
        }
    }
    /// `path` with the links on the way to its last name followed.
    fn locate(&self, path: &str) -> String {
        let s = self.state.lock().unwrap();
        let mut path = path.to_owned();
        for _ in 0..8 {
            let followed = path.match_indices('/').skip(1).find_map(|(i, _)| {
                let Some(Node::Link { target }) = s.nodes.get(&path[..i]) else {
                    return None;
                };
                Some(format!("{}{}", target.trim_end_matches('/'), &path[i..]))
            });
            match followed {
                Some(next) => path = next,
                None => break,
            }
        }
        path
    }
    fn resolve(&self, path: &str) -> Result<(String, Node), SshError> {
        let mut path = self.locate(path);
        for _ in 0..8 {
            match self.node(&path) {
                Some(Node::Link { target }) => path = self.locate(&target),
                Some(node) => return Ok((path, node.clone())),
                None => return Err(status(NO_SUCH_FILE)),
            }
        }
        Err(status(FAILURE))
    }
    fn record(&self, entry: String) {
        self.state.lock().unwrap().log.push(entry);
    }
}

fn parent(path: &str) -> &str {
    match path.rfind('/') {
        Some(0) => "/",
        Some(i) => &path[..i],
        None => ".",
    }
}

pub(crate) struct FakeConnector(Arc<Fs>);
impl Connector for FakeConnector {
    type Remote = FakeRemote;
    /// Completes whether or not the owner was revoked meanwhile.
    async fn connect(
        &self,
        _: Owner,
        _: Stop,
        server: Option<&HostKeys>,
    ) -> Result<FakeRemote, Dialed> {
        self.0.barrier("connect", None).await;
        let scripted = self.0.state.lock().unwrap().dials.pop_front();
        if let Some(Err(failure)) = scripted {
            return Err(failure);
        }
        let mut state = self.0.state.lock().unwrap();
        let host_keys = state.host_keys.clone().unwrap_or(HostKeys {
            target: "first".into(),
            jump: None,
        });
        if server.is_some_and(|s| !s.same_servers(&host_keys)) {
            return Err(Dialed {
                error: SshError::OtherHostKey,
                host: false,
                dial: None,
            });
        }
        state.connections += 1;
        Ok(FakeRemote {
            host_keys,
            fs: self.0.clone(),
            dead: Arc::new(watch::Sender::new(false)),
            aborted: AtomicBool::new(false),
        })
    }
}

pub(crate) struct FakeRemote {
    fs: Arc<Fs>,
    host_keys: HostKeys,
    dead: Arc<watch::Sender<bool>>,
    aborted: AtomicBool,
}
impl FakeRemote {
    async fn step(&self, op: &'static str) -> Result<(), SshError> {
        if !self.fs.barrier(op, Some(&self.dead)).await || *self.dead.borrow() {
            return Err(reset());
        }
        match self.fs.take_failure(op) {
            Some(error) => Err(error),
            None => Ok(()),
        }
    }
}
impl Remote for FakeRemote {
    type File = FakeFile;
    async fn lstat(&self, path: &str) -> Result<SftpAttrs, SshError> {
        self.step("lstat").await?;
        self.fs
            .attrs_of(&self.fs.locate(path))
            .ok_or(status(NO_SUCH_FILE))
    }
    async fn stat(&self, path: &str) -> Result<SftpAttrs, SshError> {
        self.step("stat").await?;
        let (path, _) = self.fs.resolve(path)?;
        self.fs.attrs_of(&path).ok_or(status(NO_SUCH_FILE))
    }
    async fn list(&self, path: &str) -> Result<Vec<SftpEntry>, SshError> {
        self.step("opendir").await?;
        let (dir, node) = self.fs.resolve(path)?;
        if !matches!(node, Node::Dir { .. }) {
            return Err(status(FAILURE));
        }
        self.fs.state.lock().unwrap().opened += 1;
        let result = self.step("readdir").await;
        // The handle closes on its own path even when a page failed.
        self.fs.state.lock().unwrap().closed += 1;
        result?;
        let prefix = if dir == "/" {
            "/".into()
        } else {
            format!("{dir}/")
        };
        let s = self.fs.state.lock().unwrap();
        Ok(s.nodes
            .iter()
            .filter_map(|(p, n)| {
                let name = p.strip_prefix(&prefix)?;
                (!name.is_empty() && !name.contains('/')).then(|| SftpEntry {
                    name: name.into(),
                    attrs: Fs::attrs(n),
                })
            })
            .collect())
    }
    async fn canonicalize(&self, path: &str) -> Result<String, SshError> {
        self.step("canonicalize").await?;
        let absolute = if path == "." {
            HOME.to_owned()
        } else if path.starts_with('/') {
            path.to_owned()
        } else {
            format!("{HOME}/{path}")
        };
        self.fs.resolve(&absolute).map(|(p, _)| p)
    }
    async fn open(&self, path: &str, flags: u32, mode: Option<u32>) -> Result<FakeFile, SshError> {
        self.step("open").await?;
        let path = &self.fs.locate(path);
        const WRITE: u32 = 2;
        const CREAT: u32 = 8;
        const TRUNC: u32 = 16;
        const EXCL: u32 = 32;
        let existing = self.fs.node(path);
        if flags & CREAT != 0 {
            if existing.is_some() && flags & EXCL != 0 {
                return Err(status(FAILURE));
            }
            if existing.is_none() {
                self.fs.node(parent(path)).ok_or(status(NO_SUCH_FILE))?;
                self.fs.record(format!("create {path}"));
                self.fs.put(
                    path,
                    Node::File {
                        bytes: Vec::new(),
                        mode: mode.unwrap_or(0o644),
                        mtime: 200,
                    },
                );
                let group = self.fs.state.lock().unwrap().new_group;
                self.fs.own(path, (UID, group.unwrap_or(UID)));
            }
        }
        let (resolved, node) = self.fs.resolve(path)?;
        if !matches!(node, Node::File { .. }) {
            return Err(status(FAILURE));
        }
        if flags & TRUNC != 0 && flags & WRITE != 0 {
            self.fs.record(format!("truncate {resolved}"));
            if let Some(Node::File { bytes, .. }) =
                self.fs.state.lock().unwrap().nodes.get_mut(&resolved)
            {
                bytes.clear();
            }
        }
        self.fs.state.lock().unwrap().opened += 1;
        Ok(FakeFile {
            fs: self.fs.clone(),
            dead: self.dead.clone(),
            path: resolved,
            flags,
            closed: AtomicBool::new(false),
        })
    }
    async fn open_upload_checked(
        &self,
        path: &str,
        expected: Option<&SftpAttrs>,
        offset: u64,
        _total: Option<u64>,
        sample: &[u8],
        proof: &UploadProof,
    ) -> Result<Option<FakeFile>, SshError> {
        let Some(expected) = expected else {
            return self.open(path, 2 | 8 | 32, None).await.map(Some);
        };
        if &self.lstat(path).await? != expected {
            return Ok(None);
        }
        let file = self.open(path, 3, None).await?;
        if &file.stat().await? != expected
            || (!sample.is_empty()
                && file
                    .read_at(offset - sample.len() as u64, sample.len() as u32)
                    .await?
                    != sample)
        {
            return Ok(None);
        }
        if offset > 0 {
            let Some(extra) = expected.size.and_then(|n| n.checked_sub(offset)) else {
                return Ok(None);
            };
            if !proof.matches(&file, offset, extra).await? {
                return Ok(None);
            }
        }
        if offset == 0 || expected.size.is_some_and(|n| n > offset) {
            file.set_len(offset).await?;
        }
        Ok(Some(file))
    }
    async fn verify_download(
        &self,
        file: &FakeFile,
        path: &str,
        expected: &SftpAttrs,
        offset: u64,
        sample: &[u8],
    ) -> Result<bool, SshError> {
        Ok(&file.stat().await? == expected
            && &self.stat(path).await? == expected
            && (sample.is_empty()
                || file
                    .read_at(offset - sample.len() as u64, sample.len() as u32)
                    .await?
                    == sample))
    }
    async fn mkdir(&self, path: &str, mode: Option<u32>) -> Result<(), SshError> {
        self.step("mkdir").await?;
        let path = &self.fs.locate(path);
        if self.fs.node(path).is_some() {
            return Err(status(FAILURE));
        }
        self.fs.node(parent(path)).ok_or(status(NO_SUCH_FILE))?;
        self.fs.record(format!("mkdir {path}"));
        self.fs.put(
            path,
            Node::Dir {
                mode: mode.unwrap_or(0o755),
            },
        );
        Ok(())
    }
    async fn rmdir(&self, path: &str) -> Result<(), SshError> {
        self.step("rmdir").await?;
        let path = &self.fs.locate(path);
        match self.fs.node(path) {
            Some(Node::Dir { .. }) => {}
            Some(_) => return Err(status(FAILURE)),
            None => return Err(status(NO_SUCH_FILE)),
        }
        let prefix = format!("{path}/");
        if self.fs.paths().iter().any(|p| p.starts_with(&prefix)) {
            return Err(status(FAILURE));
        }
        self.fs.record(format!("rmdir {path}"));
        self.fs.state.lock().unwrap().nodes.remove(path);
        Ok(())
    }
    async fn remove(&self, path: &str) -> Result<(), SshError> {
        self.step("remove").await?;
        let path = &self.fs.locate(path);
        match self.fs.node(path) {
            Some(Node::Dir { .. }) => return Err(status(FAILURE)),
            Some(_) => {}
            None => return Err(status(NO_SUCH_FILE)),
        }
        self.fs.record(format!("remove {path}"));
        self.fs.state.lock().unwrap().nodes.remove(path);
        Ok(())
    }
    async fn chmod(&self, path: &str, mode: u32) -> Result<(), SshError> {
        self.step("chmod").await?;
        let path = &self.fs.locate(path);
        self.fs.record(format!("chmod {path} {mode:o}"));
        let mut s = self.fs.state.lock().unwrap();
        match s.nodes.get_mut(path) {
            Some(Node::File { mode: m, .. } | Node::Dir { mode: m }) => *m = mode & 0o7777,
            _ => return Err(status(NO_SUCH_FILE)),
        }
        Ok(())
    }
    async fn rename(&self, old: &str, new: &str, overwrite: bool) -> Result<(), SshError> {
        self.step("rename").await?;
        let (old, new) = (&self.fs.locate(old), &self.fs.locate(new));
        let node = self.fs.node(old).ok_or(status(NO_SUCH_FILE))?;
        if self.fs.node(new).is_some() && !overwrite {
            return Err(status(FAILURE));
        }
        self.fs.record(format!("rename {old} {new}"));
        let mut s = self.fs.state.lock().unwrap();
        s.nodes.remove(old);
        s.nodes.insert(new.into(), node);
        let owner = s.owners.remove(old).unwrap_or((UID, UID));
        s.owners.insert(new.into(), owner);
        Ok(())
    }
    async fn save_evidence(&self, path: &str) -> Result<SaveEvidence, SshError> {
        self.step("evidence").await?;
        let link = match self.fs.node(&self.fs.locate(path)) {
            Some(Node::Link { target }) => Some(SaveLink {
                raw: target.clone(),
                resolved: target,
            }),
            _ => None,
        };
        let attrs = match self.fs.resolve(path) {
            Ok((_, node)) => Some(Fs::attrs(&node)),
            Err(SshError::Sftp {
                status: NO_SUCH_FILE,
            }) => None,
            Err(error) => return Err(error),
        };
        Ok(SaveEvidence {
            path: path.into(),
            attrs,
            link,
            recreate_mask: None,
            folder: self.fs.resolve(parent(path)).ok().map(|(dir, _)| dir),
        })
    }
    async fn save_text(&self, request: SaveRequest) -> SaveResult {
        let aborted = || {
            self.fs
                .state
                .lock()
                .unwrap()
                .aborted_save
                .pop_front()
                .unwrap_or(SaveResult::NotWritten {
                    stage: SaveStage::Write,
                    reason: SaveReason::Failed,
                    temporary_left: false,
                })
        };
        if self.step("save").await.is_err() {
            return aborted();
        }
        let scripted = self.fs.state.lock().unwrap().saves.pop_front();
        if let Some(result) = scripted {
            return result;
        }
        self.fs.record(format!("save {}", request.path));
        if let Some(Node::File { bytes, mtime, .. }) =
            self.fs.state.lock().unwrap().nodes.get_mut(&request.path)
        {
            *bytes = request.bytes.clone();
            *mtime += 1;
        }
        SaveResult::Committed {
            snapshot: request.expected,
        }
    }
    async fn exec(&self, _: &str) -> Option<String> {
        self.step("exec").await.ok()?;
        self.fs.state.lock().unwrap().exec.clone()
    }
    fn alive(&self) -> bool {
        !*self.dead.borrow()
    }
    fn host_keys(&self) -> HostKeys {
        self.host_keys.clone()
    }
    fn abort(&self) {
        if !self.aborted.swap(true, Ordering::AcqRel) {
            self.fs.state.lock().unwrap().aborts += 1;
        }
        self.dead.send_replace(true);
    }
}

pub(crate) struct FakeFile {
    fs: Arc<Fs>,
    dead: Arc<watch::Sender<bool>>,
    path: String,
    flags: u32,
    closed: AtomicBool,
}
impl FakeFile {
    async fn step(&self, op: &'static str) -> Result<(), SshError> {
        if !self.fs.barrier(op, Some(&self.dead)).await
            || *self.dead.borrow()
            || self.closed.load(Ordering::Acquire)
        {
            return Err(reset());
        }
        match self.fs.take_failure(op) {
            Some(error) => Err(error),
            None => Ok(()),
        }
    }
    fn finish(&self) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            self.fs.state.lock().unwrap().closed += 1;
        }
    }
}
impl RemoteFile for FakeFile {
    async fn read_at(&self, offset: u64, len: u32) -> Result<Vec<u8>, SshError> {
        if self.flags & 1 == 0 {
            return Err(status(3));
        }
        self.step("read").await?;
        // Only the bytes read are copied, so large files stay cheap.
        let s = self.fs.state.lock().unwrap();
        match s.nodes.get(&self.path) {
            Some(Node::File { bytes, .. }) => {
                let start = (offset as usize).min(bytes.len());
                let end = (start + len as usize).min(bytes.len());
                Ok(bytes[start..end].to_vec())
            }
            _ => Err(status(NO_SUCH_FILE)),
        }
    }
    async fn write_at(&self, offset: u64, data: &[u8]) -> Result<(), SshError> {
        if self.flags & 2 == 0 {
            return Err(status(3));
        }
        self.step("write").await?;
        self.fs
            .record(format!("write {} {offset}+{}", self.path, data.len()));
        let mut s = self.fs.state.lock().unwrap();
        let Some(Node::File { bytes, .. }) = s.nodes.get_mut(&self.path) else {
            return Err(status(NO_SUCH_FILE));
        };
        let end = offset as usize + data.len();
        if bytes.len() < end {
            bytes.resize(end, 0);
        }
        bytes[offset as usize..end].copy_from_slice(data);
        Ok(())
    }
    async fn upload_batch(
        &self,
        proof: &UploadProof,
        _path: &str,
        offset: u64,
    ) -> Result<(), SshError> {
        self.write_at(offset, &proof.bytes).await
    }
    async fn set_len(&self, len: u64) -> Result<(), SshError> {
        if self.flags & 2 == 0 {
            return Err(status(3));
        }
        self.step("set_len").await?;
        self.fs.record(format!("set_len {} {len}", self.path));
        if let Some(Node::File { bytes, .. }) =
            self.fs.state.lock().unwrap().nodes.get_mut(&self.path)
        {
            bytes.resize(len as usize, 0);
        }
        Ok(())
    }
    async fn stat(&self) -> Result<SftpAttrs, SshError> {
        self.step("fstat").await?;
        self.fs.attrs_of(&self.path).ok_or(status(NO_SUCH_FILE))
    }
    async fn adopt_owner(&self, original: &SftpAttrs) -> Result<Ownership, SshError> {
        self.step("chown").await?;
        let owner = original.uid.zip(original.gid);
        let keeps = self.fs.state.lock().unwrap().keeps_owners;
        if let Some(owner) = owner.filter(|_| !keeps) {
            self.fs.record(format!("chown {}", self.path));
            self.fs.own(&self.path, owner);
        }
        let hidden = self.fs.state.lock().unwrap().hides_owners;
        let now = self.fs.attrs_of(&self.path).filter(|_| !hidden);
        Ok(Ownership::between(original, now.as_ref()))
    }
    async fn close(&self) -> Result<(), SshError> {
        let result = self.step("close").await;
        self.finish();
        result
    }
}
impl Drop for FakeFile {
    fn drop(&mut self) {
        // As the real handle does, a dropped file still sends its close.
        self.finish();
    }
}
