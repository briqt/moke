// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One SFTP connection per file owner, dialed through the kernel's platform.
//! Every dial has its own approval, progress and failure record.
use super::fault::{Dialed, refused};
use super::targets::UploadProof;
use crate::{
    control::OperationId,
    executor::{Owner, Phase},
    identity::SessionNetworkEpoch,
    platform::{DialApproval, HostAnswer, HostRequest, Platform, Progress},
    port::Port,
};
use moke_domain::{EffectiveTarget, RouteHost};
use moke_ssh::{
    ConnectOptions, ExecOutcome, HostKeys, Ownership, SftpAttrs, SftpClient, SftpEntry, SftpFile,
    SshConnect, SshError, SshSession, TailscaleAuthKind, Target,
    hooks::{AsyncHooks, Expecting},
    runtime::SshExecutor,
    save::{SaveEvidence, SaveRequest, SaveResult},
};
use std::{
    future::Future,
    ops::Deref,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::sync::{mpsc, watch};

/// The remote file system of one connection.
pub trait Remote: Send + Sync + 'static {
    type File: RemoteFile;
    fn lstat(&self, path: &str) -> impl Future<Output = Result<SftpAttrs, SshError>> + Send;
    fn stat(&self, path: &str) -> impl Future<Output = Result<SftpAttrs, SshError>> + Send;
    /// Closes the directory handle on its own path even after a failed read.
    fn list(&self, path: &str) -> impl Future<Output = Result<Vec<SftpEntry>, SshError>> + Send;
    fn canonicalize(&self, path: &str) -> impl Future<Output = Result<String, SshError>> + Send;
    fn open(
        &self,
        path: &str,
        flags: u32,
        mode: Option<u32>,
    ) -> impl Future<Output = Result<Self::File, SshError>> + Send;
    fn open_upload_checked(
        &self,
        path: &str,
        expected: Option<&SftpAttrs>,
        offset: u64,
        total: Option<u64>,
        sample: &[u8],
        proof: &UploadProof,
    ) -> impl Future<Output = Result<Option<Self::File>, SshError>> + Send;
    fn verify_download(
        &self,
        file: &Self::File,
        path: &str,
        expected: &SftpAttrs,
        offset: u64,
        sample: &[u8],
    ) -> impl Future<Output = Result<bool, SshError>> + Send;
    fn mkdir(
        &self,
        path: &str,
        mode: Option<u32>,
    ) -> impl Future<Output = Result<(), SshError>> + Send;
    fn rmdir(&self, path: &str) -> impl Future<Output = Result<(), SshError>> + Send;
    fn remove(&self, path: &str) -> impl Future<Output = Result<(), SshError>> + Send;
    fn chmod(&self, path: &str, mode: u32) -> impl Future<Output = Result<(), SshError>> + Send;
    fn rename(
        &self,
        old: &str,
        new: &str,
        overwrite: bool,
    ) -> impl Future<Output = Result<(), SshError>> + Send;
    fn save_evidence(
        &self,
        path: &str,
    ) -> impl Future<Output = Result<SaveEvidence, SshError>> + Send;
    fn save_text(&self, request: SaveRequest) -> impl Future<Output = SaveResult> + Send;
    /// Standard output of a command that exits with status zero.
    fn exec(&self, command: &str) -> impl Future<Output = Option<String>> + Send;
    fn alive(&self) -> bool;
    /// The host keys this connection was verified with.
    fn host_keys(&self) -> HostKeys;
    /// Signals the route to end without waiting for it.
    fn abort(&self);
}

/// An open remote file. Its handle closes on its own path when dropped.
pub trait RemoteFile: Send + Sync + 'static {
    /// An empty result is the end of the file.
    fn read_at(
        &self,
        offset: u64,
        len: u32,
    ) -> impl Future<Output = Result<Vec<u8>, SshError>> + Send;
    fn write_at(
        &self,
        offset: u64,
        data: &[u8],
    ) -> impl Future<Output = Result<(), SshError>> + Send;
    fn upload_batch(
        &self,
        proof: &UploadProof,
        path: &str,
        offset: u64,
    ) -> impl Future<Output = Result<(), SshError>> + Send;
    fn set_len(&self, len: u64) -> impl Future<Output = Result<(), SshError>> + Send;
    fn stat(&self) -> impl Future<Output = Result<SftpAttrs, SshError>> + Send;
    /// Gives this new file, which is to take the place of `original`, the
    /// owner and the group of that as far as the server allows it.
    fn adopt_owner(
        &self,
        original: &SftpAttrs,
    ) -> impl Future<Output = Result<Ownership, SshError>> + Send;
    /// Waits for the server to confirm the close.
    fn close(&self) -> impl Future<Output = Result<(), SshError>> + Send;
}

impl UploadProof {
    pub(super) async fn matches(
        &self,
        file: &impl RemoteFile,
        offset: u64,
        len: u64,
    ) -> Result<bool, SshError> {
        if len > self.bytes.len() as u64 {
            return Ok(false);
        }
        let mut pos = 0;
        while pos < len {
            let data = file
                .read_at(offset + pos, (len - pos).min(32 * 1024) as u32)
                .await?;
            if data.is_empty() || !self.bytes[pos as usize..len as usize].starts_with(&data) {
                return Ok(false);
            }
            pos += data.len() as u64;
        }
        Ok(true)
    }
}

/// An established connection, aborted exactly once when dropped.
pub struct Connection<R: Remote>(Arc<R>, u64);
impl<R: Remote> Connection<R> {
    pub fn new(remote: R) -> Self {
        static LAST: AtomicU64 = AtomicU64::new(0);
        Self(Arc::new(remote), LAST.fetch_add(1, Ordering::Relaxed) + 1)
    }
    pub fn remote(&self) -> Arc<R> {
        self.0.clone()
    }
    /// Never the number of another connection of this process, nor zero.
    pub fn number(&self) -> u64 {
        self.1
    }
}
impl<R: Remote> Deref for Connection<R> {
    type Target = R;
    fn deref(&self) -> &R {
        &self.0
    }
}
impl<R: Remote> Drop for Connection<R> {
    fn drop(&mut self) {
        self.0.abort();
    }
}

/// Asks one dial to stop early, for a requester that left. Without a signal
/// it never asks; a signal whose sender is gone does not ask either.
#[derive(Clone, Default)]
pub struct Stop(Option<watch::Receiver<bool>>);
impl Stop {
    pub fn on(signal: watch::Receiver<bool>) -> Self {
        Self(Some(signal))
    }
    pub fn requested(&self) -> bool {
        self.0.as_ref().is_some_and(|signal| *signal.borrow())
    }
    pub async fn wait(&self) {
        if let Some(signal) = &self.0
            && signal.clone().wait_for(|v| *v).await.is_ok()
        {
            return;
        }
        std::future::pending().await
    }
}

/// Dials one connection. Revoking `owner` or `stop` asks the dial to stop;
/// it still returns, possibly with a connection that was already
/// established. With `server`, it ends at the first hop that shows another
/// key, before anything is asked or sent there.
pub trait Connector: Send + Sync + 'static {
    type Remote: Remote;
    fn connect(
        &self,
        owner: Owner,
        stop: Stop,
        server: Option<&HostKeys>,
    ) -> impl Future<Output = Result<Self::Remote, Dialed>> + Send;
}

/// Dials as a worker of `owner`. A connection that arrives after `owner` was
/// revoked or `stop` asked is closed once here, before any use, and its owner
/// reclaims only afterwards.
pub async fn connect_owned<C: Connector>(
    owner: &Owner,
    connector: &C,
    stop: &Stop,
) -> Result<Connection<C::Remote>, Dialed> {
    connect_expecting(owner, connector, stop, None).await
}

/// [connect_owned], only to `server` when there is one.
pub async fn connect_expecting<C: Connector>(
    owner: &Owner,
    connector: &C,
    stop: &Stop,
    server: Option<&HostKeys>,
) -> Result<Connection<C::Remote>, Dialed> {
    let cancelled = || Dialed {
        error: SshError::Cancelled,
        host: false,
        dial: None,
    };
    let Some(_worker) = owner.enter() else {
        return Err(cancelled());
    };
    let dialed = connector.connect(owner.clone(), stop.clone(), server);
    let connection = Connection::new(dialed.await?);
    if owner.phase() != Phase::Open || stop.requested() {
        drop(connection);
        return Err(cancelled());
    }
    Ok(connection)
}

/// The secure shell part of a dial, between the host's preparation and its
/// confirmation that authentication finished.
pub trait Handshake: Send + Sync + 'static {
    type Route: Send;
    type Remote: Remote;
    /// Stops promptly once `halt` turns true.
    fn connect(
        &self,
        platform: Arc<Platform>,
        server: Option<HostKeys>,
        trust_wait: bool,
        halt: watch::Receiver<bool>,
    ) -> impl Future<Output = Result<Self::Route, SshError>> + Send;
    fn open(
        &self,
        route: Self::Route,
        halt: watch::Receiver<bool>,
    ) -> impl Future<Output = Result<Self::Remote, SshError>> + Send;
}

/// Dials through the platform requests of one root.
pub struct Dialer<H> {
    pub port: Port,
    pub root: OperationId,
    pub target: Arc<EffectiveTarget>,
    pub epoch: u64,
    pub handshake: H,
    /// The latest notice a trusted host key produced, taken by the host.
    pub notice: Arc<Mutex<Option<String>>>,
}

async fn halted(mut halt: watch::Receiver<bool>) {
    let _ = halt.wait_for(|v| *v).await;
}

impl<H: Handshake> Dialer<H> {
    async fn dial(
        &self,
        owner: Owner,
        stop: Stop,
        server: Option<HostKeys>,
    ) -> Result<H::Remote, Dialed> {
        let (notices, mut progress) = mpsc::channel(4);
        let approval = DialApproval::new(&self.port);
        let platform = Arc::new(Platform {
            port: self.port.clone(),
            root: self.root,
            target: self.target.clone(),
            epoch: SessionNetworkEpoch(self.epoch),
            notices,
            approval: approval.clone(),
            dial: crate::platform::NetworkDial::new(crate::network::Holder {
                root: self.root,
                kind: crate::network::HolderKind::Files,
                // A retirement cuts file roots through their registry, which
                // also knows the ones that hold no ticket.
                revoke: Arc::new(|| {}),
            }),
        });
        let mut dismissed = approval.dismissed();
        let (halt, halting) = watch::channel(false);
        let prepared = std::sync::Mutex::new(None);
        let work = {
            let platform = platform.clone();
            let prepared = &prepared;
            async move {
                // The host keeps what it records for this dial by the number of
                // this request.
                let prepare = platform.exchange_noting(HostRequest::Prepare, |op| {
                    *prepared.lock().unwrap() = Some(op.serial);
                });
                let commands = tokio::select! {
                    answer = prepare => answer?.0,
                    _ = halted(halting.clone()) => return Err(SshError::Cancelled),
                };
                let HostAnswer::Commands { trust_wait, .. } = commands else {
                    return Err(SshError::Callback);
                };
                let route = self
                    .handshake
                    .connect(platform.clone(), server, trust_wait, halting.clone())
                    .await?;
                tokio::select! {
                    answer = platform.ask(platform.authenticated()) => { answer?; }
                    _ = halted(halting.clone()) => return Err(SshError::Cancelled),
                }
                self.handshake.open(route, halting).await
            }
        };
        tokio::pin!(work);
        let mut host = false;
        let mut declined = false;
        let record = |line: Progress, host: &mut bool| match line {
            Progress::Failure(_) => *host = true,
            Progress::Notice(text) => *self.notice.lock().unwrap() = Some(text),
            Progress::Stage(_) => {}
        };
        let result = loop {
            tokio::select! {
                result = &mut work => break result,
                Some(line) = progress.recv() => record(line, &mut host),
                _ = dismissed.wait_for(|v| *v), if !*halt.borrow() => {
                    declined = true;
                    halt.send_replace(true);
                }
                _ = owner.cancelled(), if !*halt.borrow() => {
                    halt.send_replace(true);
                }
                _ = stop.wait(), if !*halt.borrow() => {
                    halt.send_replace(true);
                }
            }
        };
        while let Ok(line) = progress.try_recv() {
            record(line, &mut host);
        }
        if result.is_err() && approval.shown() {
            // The file registry gave us this owner. A reader can leave
            // without revoking it, so a lost withdrawal must still retry.
            platform
                .withdraw_while(|| std::future::ready(owner.phase() == Phase::Open))
                .await;
        }
        result.map_err(|error| Dialed {
            error: match error {
                SshError::Cancelled if declined => SshError::TailscaleAuth {
                    kind: TailscaleAuthKind::Cancelled,
                    detail: String::new(),
                },
                error => error,
            },
            host,
            dial: *prepared.lock().unwrap(),
        })
    }
}

impl<H: Handshake> Connector for Dialer<H> {
    type Remote = H::Remote;
    async fn connect(
        &self,
        owner: Owner,
        stop: Stop,
        server: Option<&HostKeys>,
    ) -> Result<H::Remote, Dialed> {
        self.dial(owner, stop, server.cloned()).await
    }
}

pub(crate) fn address(host: &RouteHost) -> Result<Target, SshError> {
    let e = &host.endpoint;
    if host.telnet || !(1..=65535).contains(&e.port) {
        return Err(SshError::Callback);
    }
    Ok(Target {
        host: e.address.clone(),
        port: e.port as u16,
        user: e.username.clone(),
    })
}

/// The production handshake: a secure shell route with keepalive and its
/// SFTP subsystem.
pub struct SshHandshake {
    pub target: Arc<EffectiveTarget>,
    pub executor: SshExecutor,
}
impl Handshake for SshHandshake {
    type Route = Arc<SshSession>;
    type Remote = Sftp;
    async fn connect(
        &self,
        platform: Arc<Platform>,
        server: Option<HostKeys>,
        trust_wait: bool,
        halt: watch::Receiver<bool>,
    ) -> Result<Arc<SshSession>, SshError> {
        let target = address(&self.target.host)?;
        let jump = self.target.jump.as_ref().map(address).transpose()?;
        let options = ConnectOptions {
            keepalive: true,
            trust_wait,
        };
        let hooks: Arc<dyn AsyncHooks> = match server {
            Some(server) => Arc::new(Expecting {
                server,
                hooks: platform,
            }),
            None => platform,
        };
        let connect = SshConnect::with_provider(target, jump, options, hooks);
        let dial = connect.connect(self.executor.clone());
        tokio::pin!(dial);
        let route = tokio::select! {
            route = &mut dial => route,
            _ = halted(halt) => {
                connect.cancel();
                dial.await
            }
        };
        route.map(Arc::new)
    }
    async fn open(
        &self,
        route: Arc<SshSession>,
        halt: watch::Receiver<bool>,
    ) -> Result<Sftp, SshError> {
        let opened = tokio::select! {
            client = route.open_sftp() => client,
            _ = halted(halt) => Err(SshError::Cancelled),
        };
        match opened {
            Ok(client) => Ok(Sftp { client, route }),
            Err(error) => {
                route.close();
                Err(error)
            }
        }
    }
}

/// SFTP on its own secure shell route.
pub struct Sftp {
    client: SftpClient,
    route: Arc<SshSession>,
}
impl Remote for Sftp {
    type File = SftpFile;
    async fn lstat(&self, path: &str) -> Result<SftpAttrs, SshError> {
        self.client.lstat(path).await
    }
    async fn stat(&self, path: &str) -> Result<SftpAttrs, SshError> {
        self.client.stat(path).await
    }
    async fn list(&self, path: &str) -> Result<Vec<SftpEntry>, SshError> {
        self.client.list(path).await
    }
    async fn canonicalize(&self, path: &str) -> Result<String, SshError> {
        self.client.canonicalize(path).await
    }
    async fn open(&self, path: &str, flags: u32, mode: Option<u32>) -> Result<SftpFile, SshError> {
        self.client.open(path, flags, mode).await
    }
    async fn open_upload_checked(
        &self,
        path: &str,
        expected: Option<&SftpAttrs>,
        offset: u64,
        total: Option<u64>,
        sample: &[u8],
        proof: &UploadProof,
    ) -> Result<Option<SftpFile>, SshError> {
        self.client
            .open_upload_checked(path, expected, offset, total, sample, &proof.checkpoint)
            .await
    }
    async fn verify_download(
        &self,
        file: &SftpFile,
        path: &str,
        expected: &SftpAttrs,
        offset: u64,
        sample: &[u8],
    ) -> Result<bool, SshError> {
        self.client
            .verify_download(file, path, expected, offset, sample)
            .await
    }
    async fn mkdir(&self, path: &str, mode: Option<u32>) -> Result<(), SshError> {
        self.client.mkdir(path, mode).await
    }
    async fn rmdir(&self, path: &str) -> Result<(), SshError> {
        self.client.rmdir(path).await
    }
    async fn remove(&self, path: &str) -> Result<(), SshError> {
        self.client.remove(path).await
    }
    async fn chmod(&self, path: &str, mode: u32) -> Result<(), SshError> {
        self.client.chmod(path, mode).await
    }
    async fn rename(&self, old: &str, new: &str, overwrite: bool) -> Result<(), SshError> {
        self.client.rename(old, new, overwrite).await
    }
    async fn save_evidence(&self, path: &str) -> Result<SaveEvidence, SshError> {
        self.client.save_evidence(path).await
    }
    async fn save_text(&self, request: SaveRequest) -> SaveResult {
        self.client.save_text(request).await
    }
    async fn exec(&self, command: &str) -> Option<String> {
        let channel = self.route.open_exec().await.ok()?;
        match channel
            .run(command, Duration::from_secs(10), false)
            .await
            .ok()?
        {
            ExecOutcome::Closed {
                exit_status: Some(0),
                stdout,
                ..
            } => stdout,
            _ => None,
        }
    }
    fn alive(&self) -> bool {
        self.route.alive()
    }
    fn host_keys(&self) -> HostKeys {
        self.route.host_keys()
    }
    fn abort(&self) {
        self.client.abort();
        self.route.close();
    }
}

impl RemoteFile for SftpFile {
    async fn read_at(&self, offset: u64, len: u32) -> Result<Vec<u8>, SshError> {
        SftpFile::read_at(self, offset, len).await
    }
    async fn write_at(&self, offset: u64, data: &[u8]) -> Result<(), SshError> {
        SftpFile::write_at(self, offset, data).await
    }
    async fn upload_batch(
        &self,
        proof: &UploadProof,
        path: &str,
        offset: u64,
    ) -> Result<(), SshError> {
        proof
            .checkpoint
            .write(self, path, offset, proof.bytes.to_vec())
            .await
    }
    async fn set_len(&self, len: u64) -> Result<(), SshError> {
        SftpFile::set_len(self, len).await
    }
    async fn stat(&self) -> Result<SftpAttrs, SshError> {
        SftpFile::stat(self).await
    }
    async fn adopt_owner(&self, original: &SftpAttrs) -> Result<Ownership, SshError> {
        match SftpFile::adopt_owner(self, original).await {
            Ok((ownership, _)) => Ok(ownership),
            // An upload goes on without a server that describes open files.
            Err(error) if refused(&error) => Ok(Ownership::between(original, None)),
            Err(error) => Err(error),
        }
    }
    async fn close(&self) -> Result<(), SshError> {
        SftpFile::close(self).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::control::{Notice, RequestId};
    use crate::files::fake::{FakeRemote, Fs};
    use crate::port::SystemClock;
    use moke_ssh::Hop;

    #[tokio::test(start_paused = true)]
    async fn closing_during_connect_closes_a_late_connection_once() {
        crate::files::fake::bounded(revoke_during_connect()).await;
    }

    async fn revoke_during_connect() {
        let fs = Fs::new();
        fs.hold("connect");
        let owner = Owner::default();
        let dialing = tokio::spawn({
            let owner = owner.clone();
            let connector = fs.connector();
            async move {
                connect_owned(&owner, &connector, &Stop::default())
                    .await
                    .map(|_| ())
            }
        });
        fs.entered("connect", 1).await;
        owner.revoke();
        // The dial still runs as a worker of its owner.
        assert_eq!(owner.phase(), Phase::Revoked);
        fs.release("connect");
        let failure = dialing.await.unwrap().unwrap_err();
        assert_eq!(failure.error, SshError::Cancelled);
        assert_eq!((fs.connections(), fs.aborts()), (1, 1));
        assert_eq!(owner.phase(), Phase::Reclaimed);
        // A connection that arrives in time closes once, when dropped.
        let owner = Owner::default();
        let connection = connect_owned(&owner, &fs.connector(), &Stop::default())
            .await
            .unwrap();
        assert_eq!(fs.aborts(), 1);
        drop(connection);
        assert_eq!((fs.connections(), fs.aborts()), (2, 2));
        // So does one that arrives after its requester asked the dial to stop.
        let (leave, left) = watch::channel(false);
        fs.hold("connect");
        let dialing = tokio::spawn({
            let owner = owner.clone();
            let connector = fs.connector();
            async move {
                connect_owned(&owner, &connector, &Stop::on(left))
                    .await
                    .map(|_| ())
            }
        });
        fs.entered("connect", 3).await;
        leave.send_replace(true);
        fs.release("connect");
        let failure = dialing.await.unwrap().unwrap_err();
        assert_eq!(failure.error, SshError::Cancelled);
        assert_eq!((fs.connections(), fs.aborts()), (3, 3));
        assert_eq!(owner.phase(), Phase::Open);
    }

    enum AfterPrompt {
        Proceed,
        Wait(Arc<tokio::sync::Notify>),
        Fail,
    }

    struct Prompting {
        after: AfterPrompt,
        fs: Arc<Fs>,
    }
    impl Handshake for Prompting {
        type Route = ();
        type Remote = FakeRemote;
        async fn connect(
            &self,
            platform: Arc<Platform>,
            _: Option<HostKeys>,
            _: bool,
            mut halt: watch::Receiver<bool>,
        ) -> Result<(), SshError> {
            platform
                .credentials(Hop::Target, Box::new(|| false))
                .await?;
            match &self.after {
                AfterPrompt::Proceed => Ok(()),
                AfterPrompt::Wait(shown) => {
                    shown.notify_one();
                    let _ = halt.wait_for(|v| *v).await;
                    Err(SshError::Cancelled)
                }
                AfterPrompt::Fail => Err(SshError::AuthFailed),
            }
        }
        async fn open(&self, _: (), _: watch::Receiver<bool>) -> Result<FakeRemote, SshError> {
            self.fs
                .connector()
                .connect(Owner::default(), Stop::default(), None)
                .await
                .map_err(|d| d.error)
        }
    }

    #[derive(Default)]
    struct Host {
        asked: Vec<&'static str>,
        prompts: Vec<RequestId>,
        prepares: Vec<u64>,
    }

    /// Answers every platform request; a failing preparation carries a reason.
    async fn serve(port: Port, host: Arc<Mutex<Host>>, fail_prepare: bool) {
        loop {
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
            for item in batch.items {
                let Notice::Request { id, .. } = item else {
                    continue;
                };
                let Some((request, _)) = port.host_request(id).await.unwrap() else {
                    continue;
                };
                if matches!(request, HostRequest::Prepare) {
                    host.lock().unwrap().prepares.push(id.owner.serial);
                }
                let (name, answer) = match request {
                    HostRequest::Prepare if fail_prepare => (
                        "prepare",
                        HostAnswer::Failure {
                            message: "refused".into(),
                            code: None,
                        },
                    ),
                    HostRequest::Prepare => (
                        "prepare",
                        HostAnswer::Commands {
                            startup: None,
                            login: String::new(),
                            trust_wait: false,
                        },
                    ),
                    HostRequest::Authenticate { .. } => {
                        host.lock().unwrap().prompts.push(id);
                        ("prompt", HostAnswer::Approval)
                    }
                    HostRequest::Authenticated { .. } => ("authenticated", HostAnswer::Done),
                    _ => ("other", HostAnswer::Failed),
                };
                host.lock().unwrap().asked.push(name);
                port.host_answer(id, answer).await.unwrap();
            }
        }
    }

    fn target() -> Arc<EffectiveTarget> {
        Arc::new(EffectiveTarget {
            host: RouteHost {
                id: "s".into(),
                telnet: false,
                use_mosh: false,
                auth: moke_domain::RouteAuth::TailscaleSsh,
                network_id: String::new(),
                jump_id: String::new(),
                endpoint: moke_domain::RouteEndpoint {
                    address: "h".into(),
                    port: 22,
                    username: "u".into(),
                },
            },
            jump: None,
            network: None,
        })
    }

    /// Answer up to the next end of authentication, leaving that request in flight.
    async fn hold_end(port: &Port, shown: &mut Option<OperationId>) -> RequestId {
        loop {
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
            for item in batch.items {
                let Notice::Request { id, .. } = item else {
                    continue;
                };
                let (request, _) = port.host_request(id).await.unwrap().unwrap();
                let answer = match request {
                    HostRequest::Prepare => HostAnswer::Commands {
                        startup: None,
                        login: String::new(),
                        trust_wait: false,
                    },
                    HostRequest::Authenticate { .. } => {
                        *shown = Some(id.owner);
                        HostAnswer::Approval
                    }
                    HostRequest::Authenticated { approval } => {
                        assert_eq!(approval, Some(shown.unwrap().serial));
                        return id;
                    }
                    _ => panic!("unexpected request"),
                };
                port.host_answer(id, answer).await.unwrap();
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_file_dial_retries_its_own_withdrawal_while_the_page_is_open() {
        use crate::control::Decision;
        use crate::files::{Registry, registry::Kind};
        let port = Port::start(
            &tokio::runtime::Handle::current(),
            11,
            Arc::new(SystemClock(tokio::time::Instant::now())),
        );
        let root = OperationId {
            instance: 11,
            serial: 1,
        };
        let files = Registry::default();
        let owner = files.admit(root, Kind::Page, None).unwrap();
        let dial = |stop| {
            let dialer = Dialer {
                port: port.clone(),
                root,
                target: target(),
                epoch: 0,
                handshake: Prompting {
                    after: AfterPrompt::Proceed,
                    fs: Fs::new(),
                },
                notice: Arc::default(),
            };
            let owner = owner.clone();
            tokio::spawn(async move {
                connect_owned(&owner, &dialer, &stop)
                    .await
                    .err()
                    .unwrap()
                    .error
            })
        };
        tokio::time::timeout(Duration::from_secs(90), async {
            let (leave, left) = watch::channel(false);
            let first = dial(Stop::on(left));
            let mut shown = None;
            let late = hold_end(&port, &mut shown).await;
            let a = shown.unwrap();
            // The reader leaves after the host fetched the normal end. Even
            // if the first replacement times out, this page is still open.
            leave.send_replace(true);
            let unanswered = hold_end(&port, &mut shown).await;
            let retry = hold_end(&port, &mut shown).await;
            assert_ne!(unanswered, retry);
            assert_eq!(
                port.host_answer(retry, HostAnswer::Done).await.unwrap(),
                Decision::Accepted
            );
            assert_eq!(first.await.unwrap(), SshError::Cancelled);

            let second = dial(Stop::default());
            hold_end(&port, &mut shown).await;
            let b = shown.unwrap();
            assert_ne!(a, b);
            assert_eq!(
                port.host_answer(late, HostAnswer::Done).await.unwrap(),
                Decision::Rejected
            );
            assert!(!port.dismiss_approval(a));
            assert!(port.dismiss_approval(b));
            hold_end(&port, &mut shown).await;
            // Once the page closes, another timeout must not hold up draining.
            assert_eq!(files.cancel(root), Some(Phase::Revoked));
            assert!(matches!(
                second.await.unwrap(),
                SshError::TailscaleAuth {
                    kind: TailscaleAuthKind::Cancelled,
                    ..
                }
            ));
            assert!(files.drain(root).await);
        })
        .await
        .expect("file prompt did not settle");
    }

    #[tokio::test(start_paused = true)]
    async fn each_dial_settles_its_own_approval() {
        crate::files::fake::bounded(check_dial_approvals()).await;
    }

    async fn check_dial_approvals() {
        let port = Port::start(
            &tokio::runtime::Handle::current(),
            11,
            Arc::new(SystemClock(tokio::time::Instant::now())),
        );
        let fs = Fs::new();
        let dialer = |after| Dialer {
            port: port.clone(),
            root: OperationId {
                instance: 11,
                serial: 1,
            },
            target: target(),
            epoch: 0,
            handshake: Prompting {
                after,
                fs: fs.clone(),
            },
            notice: Arc::default(),
        };
        let host = Arc::new(Mutex::new(Host::default()));
        let server = tokio::spawn(serve(port.clone(), host.clone(), false));

        // A dial that showed a prompt and failed dismisses that prompt.
        let failed = dialer(AfterPrompt::Fail)
            .connect(Owner::default(), Stop::default(), None)
            .await
            .err()
            .unwrap();
        assert_eq!(
            failed,
            Dialed {
                error: SshError::AuthFailed,
                host: false,
                dial: Some(host.lock().unwrap().prepares[0]),
            }
        );
        assert_eq!(
            host.lock().unwrap().asked,
            ["prepare", "prompt", "authenticated"]
        );
        let first = host.lock().unwrap().prompts[0];
        // Its prompt cannot reach the next dial.
        assert!(!port.dismiss_approval(first.owner));

        // A dismissal halts only the dial whose prompt it answers.
        let shown = Arc::new(tokio::sync::Notify::new());
        let waiting = tokio::spawn({
            let dialer = dialer(AfterPrompt::Wait(shown.clone()));
            async move {
                dialer
                    .connect(Owner::default(), Stop::default(), None)
                    .await
                    .err()
            }
        });
        shown.notified().await;
        let second = host.lock().unwrap().prompts[1];
        assert!(!port.dismiss_approval(first.owner));
        assert!(!waiting.is_finished());
        assert!(port.dismiss_approval(second.owner));
        let declined = waiting.await.unwrap().unwrap();
        assert!(matches!(
            declined.error,
            SshError::TailscaleAuth {
                kind: TailscaleAuthKind::Cancelled,
                ..
            }
        ));
        assert_eq!(
            host.lock().unwrap().asked[3..],
            ["prepare", "prompt", "authenticated"]
        );

        // A requester that leaves stops its dial, which still settles its prompt.
        let (leave, left) = watch::channel(false);
        let leaving = tokio::spawn({
            let dialer = dialer(AfterPrompt::Wait(shown.clone()));
            async move {
                dialer
                    .connect(Owner::default(), Stop::on(left), None)
                    .await
                    .err()
            }
        });
        shown.notified().await;
        leave.send_replace(true);
        let stopped = tokio::time::timeout(Duration::from_secs(60), leaving)
            .await
            .expect("leaving halts the dial")
            .unwrap()
            .unwrap();
        assert_eq!(stopped.error, SshError::Cancelled);
        assert_eq!(
            host.lock().unwrap().asked[6..],
            ["prepare", "prompt", "authenticated"]
        );
        server.abort();

        // A host failure is recorded with the dial it belongs to.
        let host = Arc::new(Mutex::new(Host::default()));
        let server = tokio::spawn(serve(port.clone(), host.clone(), true));
        let refused = dialer(AfterPrompt::Fail)
            .connect(Owner::default(), Stop::default(), None)
            .await
            .err()
            .unwrap();
        assert_eq!(
            refused,
            Dialed {
                error: SshError::Callback,
                host: true,
                dial: Some(host.lock().unwrap().prepares[0]),
            }
        );
        assert_eq!(host.lock().unwrap().asked, ["prepare"]);
        server.abort();

        // A preparation the ledger had no room for never reached the host:
        // the failure names no dial, so no earlier dial's record applies.
        let root = OperationId {
            instance: 11,
            serial: 2,
        };
        let mut waiting = Vec::new();
        for _ in 0..=crate::port::SLOTS {
            let (admitted, admission) = tokio::sync::oneshot::channel();
            let mut asking = tokio::spawn({
                let port = port.clone();
                async move {
                    port.ask_noting(root, HostRequest::Prepare, |_| {
                        let _ = admitted.send(());
                    })
                    .await
                    .map(|_| ())
                }
            });
            tokio::select! {
                Ok(()) = admission => waiting.push(asking),
                refused = &mut asking => {
                    assert_eq!(refused.unwrap(), Err(SshError::Callback));
                    break;
                }
            }
        }
        assert!(
            waiting.len() <= crate::port::SLOTS,
            "table never refused a request"
        );
        let refused = dialer(AfterPrompt::Fail)
            .connect(Owner::default(), Stop::default(), None)
            .await
            .err()
            .unwrap();
        assert_eq!(
            refused,
            Dialed {
                error: SshError::Callback,
                host: false,
                dial: None,
            }
        );
        for task in waiting {
            task.abort();
        }
    }
}
