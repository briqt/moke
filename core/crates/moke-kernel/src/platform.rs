// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A request has one receiver. Secrets move into that receiver and never into
//! the replayable control batch.
use crate::store::{NetworkCleanupResult, Prepared, StoreCall, StoreReply, SyncCall, SyncReply};
use crate::{
    control::*,
    files::{
        LocalRefusal,
        local::{CreateKind, HostFd, OpenMode},
    },
    identity::{SessionNetworkEpoch, current_route},
    port::{Port, Unanswered},
};
use moke_domain::EffectiveTarget;
use crate::files::{queue::Row as TransferRow,transfer::TransferCall};
use moke_ssh::{
    Credential, DialTicket, Hop, HostKeyInfo, HostKeyVerdict, SshError,
    hooks::{AsyncHooks, GatewayLease, Hook},
};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex, Weak},
    time::Duration,
};
use tokio::sync::{oneshot, watch};

/// One request to the host platform. Connection requests (`Prepare`, `Route`,
/// `Gateway`, `Diagnostic`) serve every link. `Verify`, `Authenticate`,
/// `Banner` and `Authenticated` serve one secure shell hop. `Resolve`,
/// `RelayOpen` and `RelayStart` serve a datagram link through a network.
/// File requests serve the local files of a file owner. `Net` calls the
/// network bridge or the local identity files for the network runtime.
#[derive(Clone)]
pub enum HostRequest {
    Sync { call: SyncCall },
    NetworkCancelLogin { id: String, operation: u64 },
    NetworkCleanup { prepared: Prepared, device_name: String, deleting: bool, operation: u64 },
    NetworkRevoked {
        network: String,
        epoch: u64,
    },
    Storage {
        call: StoreCall,
    },
    Prepare,
    /// A hop starts. `approval` names the prompt this dial showed on an
    /// earlier hop, which ends with it; a late copy ends no other prompt.
    Route {
        jump: bool,
        approval: Option<u64>,
    },
    Gateway {
        jump: bool,
    },
    Diagnostic,
    Verify {
        jump: bool,
        algorithm: String,
        fingerprint: String,
        legacy: Option<String>,
    },
    Authenticate {
        jump: bool,
    },
    /// Text for the prompt that request `approval` showed, and for no other.
    Banner {
        jump: bool,
        text: String,
        approval: Option<u64>,
    },
    /// The hop's authentication ended. `approval` names the request whose
    /// answer showed the prompt this ends, so that a late copy cannot end the
    /// prompt of another dial.
    Authenticated {
        approval: Option<u64>,
    },
    /// The target's literal address inside its network, so that every
    /// connection of one link reaches the same address.
    Resolve,
    /// Opens a datagram relay through the network to `target`. The relay is
    /// a resource released with its request.
    RelayOpen {
        target: String,
    },
    /// Starts relaying to the server's port. `key` authenticates its packets.
    RelayStart {
        resource: u64,
        port: u16,
        key: String,
    },
    /// Opens a local file the user chose. Its descriptor is handed over.
    FileOpen {
        uri: String,
        mode: OpenMode,
    },
    /// Creates a local file for the read `read` of the requesting root. Its
    /// descriptor is handed over.
    FileCreate {
        kind: CreateKind,
        read: u64,
    },
    /// The size, modification time and length of a local file now.
    FileStat {
        uri: String,
    },
    /// Ask the host to pass the terminal command barrier before an automatic insert.
    AttachSettle,
    /// The provider result after the kernel has closed its descriptor.
    FileFinish {
        resource: u64,
        ack: bool,
    },
    Transfer { call: TransferCall },
    Net {
        call: crate::network::bridge::NetCall,
    },
}

#[allow(
    clippy::large_enum_variant,
    reason = "The host exchanges one owned route by value per hop."
)]
pub enum HostAnswer {
    Sync { reply: SyncReply },
    NetworkCleaned { result: NetworkCleanupResult },
    Storage {
        reply: StoreReply,
    },
    Commands {
        startup: Option<String>,
        login: String,
        trust_wait: bool,
    },
    Route {
        target: EffectiveTarget,
        epoch: u64,
    },
    Ticket {
        resource: u64,
        host: String,
        port: u16,
        username: String,
        password: String,
    },
    Diagnostic {
        code: Option<String>,
    },
    Verified {
        trusted: bool,
        changed: bool,
        notice: Option<String>,
    },
    Password {
        value: String,
    },
    Key {
        pem: String,
        passphrase: Option<String>,
    },
    Approval,
    Resolved {
        address: String,
    },
    /// An open relay and its local port.
    Relay {
        resource: u64,
        port: u16,
    },
    /// A local file and the descriptor handed over with it.
    File {
        resource: u64,
        fd: HostFd,
        /// Where the file actually is, which the provider may have chosen.
        uri: String,
        /// Names a private copy the host deletes unless it is received.
        token: u64,
        seekable: bool,
        syncable: bool,
        /// Requires a host finish receipt for a copy or a retained error channel.
        adapted: bool,
        /// Actual directory on download creation, empty for system downloads.
        actual_tree: Option<String>,
        size: Option<u64>,
        modified: Option<i64>,
    },
    Stat {
        size: Option<u64>,
        modified: Option<i64>,
        length: Option<u64>,
    },
    /// The host refused a file request; nothing was handed over.
    Refused {
        reason: LocalRefusal,
    },
    Settled { insert: bool },
    Net {
        reply: crate::network::bridge::NetReply,
    },
    Done,
    Failed,
    Failure {
        message: String,
        code: Option<String>,
    },
    Attempt { resource: u64, target: EffectiveTarget, epoch: u64, binding: OperationId },
    Destination { target: EffectiveTarget, epoch: u64, binding: OperationId },
    Restored { rows: Vec<TransferRow>, discarded: Option<u64>, reset: bool },
    Explained { text: String },
    WriteFailed { io: bool },
}

impl HostRequest {
    pub(crate) fn accepts(&self, answer: &HostAnswer) -> bool {
        use HostAnswer as A;
        if let (Self::Storage { call }, A::Storage { reply }) = (self, answer) {
            return call.accepts(reply);
        }
        if let (Self::Sync { call }, A::Sync { reply }) = (self, answer) {
            return call.accepts(reply);
        }
        if let Self::Transfer { call } = self {
            return call.accepts(answer);
        }
        matches!(
            (self, answer),
            (_, A::Failed | A::Failure { .. })
                | (Self::NetworkRevoked { .. } | Self::NetworkCancelLogin { .. }, A::Done)
                | (Self::NetworkCleanup { .. }, A::NetworkCleaned { .. })
                | (Self::Prepare, A::Commands { .. })
                | (Self::Route { .. }, A::Route { .. })
                | (Self::Gateway { .. }, A::Ticket { .. })
                | (Self::Diagnostic, A::Diagnostic { .. })
                | (Self::Verify { .. }, A::Verified { .. })
                | (
                    Self::Authenticate { .. },
                    A::Key { .. } | A::Password { .. } | A::Approval
                )
                | (
                    Self::Banner { .. } | Self::Authenticated { .. } | Self::RelayStart { .. },
                    A::Done
                )
                | (Self::Resolve, A::Resolved { .. })
                | (Self::RelayOpen { .. }, A::Relay { .. })
                | (
                    Self::FileOpen { .. } | Self::FileCreate { .. },
                    A::File { .. } | A::Refused { .. }
                )
                | (Self::FileStat { .. }, A::Stat { .. } | A::Refused { .. })
                | (Self::AttachSettle, A::Settled { .. })
                | (Self::FileFinish { .. }, A::Done | A::Refused { .. })
                | (Self::Net { .. }, A::Net { .. })
        )
    }
    pub(crate) fn timeout(&self) -> Duration {
        Duration::from_secs(match self {
            Self::Net { call } => return call.timeout(),
            Self::Storage { .. } | Self::NetworkCleanup { .. } | Self::Transfer { .. } => 60,
            Self::Sync { call: SyncCall::Dav { .. } } => 90,
            Self::Verify { .. } => 150,
            Self::AttachSettle => 60,
            Self::Gateway { .. } | Self::RelayOpen { .. } | Self::Resolve => 60,
            // A provider may need the user or a slow network.
            Self::FileOpen { .. } | Self::FileCreate { .. } | Self::FileStat { .. } => 300,
            _ => 30,
        })
    }
    /// A gateway, a relay and an opened or created file hand over a resource.
    pub(crate) fn kind(&self) -> ReplyKind {
        if matches!(
            self,
            Self::Gateway { .. }
                | Self::Transfer { call: TransferCall::Attempt { .. } }
                | Self::RelayOpen { .. }
                | Self::FileOpen { .. }
                | Self::FileCreate { .. }
        ) {
            ReplyKind::Handle
        } else {
            ReplyKind::Permission
        }
    }
}

impl HostAnswer {
    /// How the control plane records this answer. A ticket, relay or file
    /// needs a resource.
    pub(crate) fn report(&self) -> Option<PlatformReply> {
        Some(match self {
            Self::Ticket { resource, .. }
            | Self::Attempt { resource, .. }
            | Self::Relay { resource, .. }
            | Self::File { resource, .. }
                if *resource != 0 =>
            {
                PlatformReply::Offer {
                    resource: *resource,
                }
            }
            Self::Ticket { .. } | Self::Relay { .. } | Self::File { .. } | Self::Attempt { .. } => return None,
            Self::Failed | Self::Failure { .. } | Self::Refused { .. } => PlatformReply::Abandoned,
            _ => PlatformReply::Permission { granted: true },
        })
    }
}

pub(crate) struct Pending {
    pub request: HostRequest,
    pub sink: Option<oneshot::Sender<HostAnswer>>,
    /// A network request reports how it ends here, under its responsibility
    /// record, instead of through `sink`.
    pub settle: Option<SettleTo>,
}

/// A responsibility record and the channel its settlements go to.
pub(crate) type SettleTo = (
    u64,
    tokio::sync::mpsc::UnboundedSender<crate::network::bridge::Settled>,
);

/// Owned by the caller until a ticket is transferred to the socket.
pub(crate) struct Child {
    pub port: Port,
    pub op: OperationId,
    pub handle: tokio::runtime::Handle,
    pub armed: bool,
}
impl Drop for Child {
    fn drop(&mut self) {
        self.port.gates.close(self.op);
        if self.armed {
            let port = self.port.clone();
            let op = self.op;
            self.handle.spawn(async move {
                let _ = port.cancel(op).await;
            });
        }
    }
}

pub(crate) type Approvals = Arc<Mutex<HashMap<OperationId, Weak<DialApproval>>>>;
/// How long a withdrawal the table refused waits before it tries again.
pub(crate) const RETRY: Duration = Duration::from_secs(1);

/// Lets the host's dismissal of an approval prompt reach exactly the dial
/// whose request showed it. A dismissal that arrives after the dial ended
/// finds nothing.
pub struct DialApproval {
    dismissed: watch::Sender<bool>,
    requests: Mutex<Vec<OperationId>>,
    registry: Approvals,
}
impl DialApproval {
    pub fn new(port: &Port) -> Arc<Self> {
        Arc::new(Self {
            dismissed: watch::Sender::new(false),
            requests: Mutex::default(),
            registry: port.approvals.clone(),
        })
    }
    fn watch(self: &Arc<Self>, request: OperationId) {
        self.registry
            .lock()
            .unwrap()
            .insert(request, Arc::downgrade(self));
        self.requests.lock().unwrap().push(request);
    }
    /// Becomes true once the prompt is dismissed.
    pub fn dismissed(&self) -> watch::Receiver<bool> {
        self.dismissed.subscribe()
    }
    /// Whether this dial showed a prompt.
    pub fn shown(&self) -> bool {
        !self.requests.lock().unwrap().is_empty()
    }
    /// The request whose answer showed the prompt on show. A later hop's
    /// route ends an earlier hop's prompt.
    fn latest(&self) -> Option<OperationId> {
        self.requests.lock().unwrap().last().copied()
    }
}
impl Drop for DialApproval {
    fn drop(&mut self) {
        let mut registry = self.registry.lock().unwrap();
        for request in self.requests.get_mut().unwrap().drain(..) {
            registry.remove(&request);
        }
    }
}
impl Port {
    /// The host dismissed the approval prompt that `request` showed.
    pub fn dismiss_approval(&self, request: OperationId) -> bool {
        let dial = self.approvals.lock().unwrap().get(&request).and_then(Weak::upgrade);
        dial.is_some_and(|d| {
            d.dismissed.send_replace(true);
            true
        })
    }
}

pub enum Progress {
    Stage(crate::rules::Stage),
    Notice(String),
    Failure(String),
}
#[derive(Clone)]
pub struct Platform {
    pub port: Port,
    pub root: OperationId,
    pub target: Arc<EffectiveTarget>,
    pub epoch: SessionNetworkEpoch,
    pub notices: tokio::sync::mpsc::Sender<Progress>,
    /// Routes a dismissed approval prompt to this dial alone and names the
    /// prompt its authentication ends.
    pub approval: Arc<DialApproval>,
}
impl Platform {
    /// The request whose answer showed the prompt on show for this dial.
    fn shown(&self) -> Option<u64> {
        self.approval.latest().map(|request| request.serial)
    }

    /// Ends the hop's authentication and the prompt this dial showed.
    pub(crate) fn authenticated(&self) -> HostRequest {
        HostRequest::Authenticated {
            approval: self.shown(),
        }
    }

    /// Takes back the prompt this dial showed. A copy the host never answered,
    /// because no slot was free or it timed out, goes again while the root is
    /// open. The host closes an ended root's prompts itself.
    #[cfg(feature = "vt")]
    pub(crate) async fn withdraw(&self) {
        self.withdraw_while(|| async {
            matches!(self.port.operation(self.root).await,
                Ok(Some(state)) if state.phase == crate::executor::Phase::Open)
        })
        .await;
    }

    /// The caller checks the owner that admitted this dial. Only session
    /// roots have an operation in the ledger.
    pub(crate) async fn withdraw_while<F: Future<Output = bool>>(&self, open: impl Fn() -> F) {
        let request = self.authenticated();
        loop {
            match self.port.try_ask(self.root, request.clone()).await {
                Ok(_) | Err(Unanswered::Closed) => return,
                Err(Unanswered::Refused) => tokio::time::sleep(RETRY).await,
                Err(Unanswered::Dropped) => {}
            }
            if !open().await {
                return;
            }
        }
    }

    pub async fn ask(&self, request: HostRequest) -> Result<HostAnswer, SshError> {
        self.ask_owned(request).await.map(|(answer, _)| answer)
    }
    async fn ask_owned(&self, request: HostRequest) -> Result<(HostAnswer, Child), SshError> {
        use crate::rules::Stage;
        let stage = match &request {
            HostRequest::Route { .. } => Some(Stage::Connecting),
            HostRequest::Verify { .. } => Some(Stage::Trust),
            HostRequest::Authenticate { .. } => Some(Stage::Authenticating),
            HostRequest::Authenticated { .. } => Some(Stage::Opening),
            _ => None,
        };
        if let Some(step) = stage {
            self.notices
                .send(Progress::Stage(step))
                .await
                .map_err(|_| SshError::Cancelled)?;
        }
        self.exchange(request).await
    }

    /// The answer and the request that owns any resource it handed over.
    pub(crate) async fn exchange(
        &self,
        request: HostRequest,
    ) -> Result<(HostAnswer, Child), SshError> {
        self.exchange_noting(request, |_| {}).await
    }

    /// As [Self::exchange]; `admitted` learns the request's operation once
    /// the ledger admitted it.
    pub(crate) async fn exchange_noting(
        &self,
        request: HostRequest,
        admitted: impl FnOnce(OperationId),
    ) -> Result<(HostAnswer, Child), SshError> {
        let (answer, child) = if matches!(request, HostRequest::Verify { .. }) {
            self.port
                .ask_with_proof(
                    self.root,
                    request,
                    Some((self.target.clone(), self.epoch.0)),
                    admitted,
                )
                .await
                .map_err(|err| match err {
                    Unanswered::Refused => SshError::Callback,
                    _ => SshError::Cancelled,
                })?
        } else {
            self.port.ask_noting(self.root, request, admitted).await?
        };
        if let HostAnswer::Failure { message, code } = answer {
            self.notices
                .send(Progress::Failure(message))
                .await
                .map_err(|_| SshError::Cancelled)?;
            return Err(code.map_or(SshError::Callback, |code| SshError::Dial { code }));
        }
        Ok((answer, child))
    }
}
impl AsyncHooks for Platform {
    fn before_dial(&self, hop: Hop) -> Hook<()> {
        let this = self.clone();
        Box::pin(async move {
            if let HostAnswer::Route { target, epoch } = this
                .ask(HostRequest::Route {
                    jump: hop == Hop::Jump,
                    approval: this.shown(),
                })
                .await?
                && current_route(
                    &this.target,
                    this.epoch,
                    &target,
                    SessionNetworkEpoch(epoch),
                )
            {
                return Ok(());
            }
            Err(SshError::Callback)
        })
    }
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
        let this = self.clone();
        Box::pin(async move {
            if this.target.network.is_none() {
                return Ok(None);
            }
            let (response, mut owner) = this
                .exchange(HostRequest::Gateway {
                    jump: hop == Hop::Jump,
                })
                .await?;
            let HostAnswer::Ticket {
                host,
                port,
                username,
                password,
                ..
            } = response
            else {
                return Err(SshError::Callback);
            };
            Ok(Some(GatewayLease::new(
                DialTicket {
                    host,
                    port,
                    username,
                    password,
                },
                Box::new(move |_, consumed| {
                    let op = owner.op;
                    let port = owner.port.clone();
                    let finish = owner.handle.spawn(async move {
                        port.finish_ticket(op, consumed)
                            .await
                            .map_err(|_| SshError::Callback)
                    });
                    owner.armed = false;
                    drop(owner);
                    Box::pin(async move { finish.await.map_err(|_| SshError::Callback)? })
                }),
            )))
        })
    }
    fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
        let this = self.clone();
        Box::pin(async move {
            match this.ask(HostRequest::Diagnostic).await? {
                HostAnswer::Diagnostic { code } => Ok(code),
                _ => Err(SshError::Callback),
            }
        })
    }
    fn verify_host_key(&self, hop: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict> {
        let this = self.clone();
        Box::pin(async move {
            let request = HostRequest::Verify {
                jump: hop == Hop::Jump,
                fingerprint: key.fingerprint(),
                algorithm: key.key_type,
                legacy: key.legacy_spki_sha256,
            };
            let HostAnswer::Verified {
                trusted,
                changed,
                notice,
            } = this.ask(request).await?
            else {
                return Err(SshError::Callback);
            };
            let verdict = if changed {
                HostKeyVerdict::Changed
            } else if trusted {
                HostKeyVerdict::Trust
            } else {
                HostKeyVerdict::Reject
            };
            if let Some(line) = notice {
                let progress = if verdict == HostKeyVerdict::Trust {
                    Progress::Notice(line)
                } else {
                    Progress::Failure(line)
                };
                this.notices
                    .send(progress)
                    .await
                    .map_err(|_| SshError::Cancelled)?;
            }
            Ok(verdict)
        })
    }
    fn credentials(&self, hop: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        let this = self.clone();
        Box::pin(async move {
            if cancelled() {
                return Err(SshError::Cancelled);
            }
            let (answer, child) = this
                .ask_owned(HostRequest::Authenticate {
                    jump: hop == Hop::Jump,
                })
                .await?;
            if let HostAnswer::Approval = answer {
                this.approval.watch(child.op);
            }
            match answer {
                HostAnswer::Password { value } => Ok(Credential::Password(value)),
                HostAnswer::Key { pem, passphrase } => Ok(Credential::Key { pem, passphrase }),
                HostAnswer::Approval => Ok(Credential::None),
                _ => Err(SshError::Callback),
            }
        })
    }
    fn auth_banner(&self, hop: Hop, text: String) -> Hook<()> {
        let this = self.clone();
        Box::pin(async move {
            if text.len() > 65536 {
                return Err(SshError::Callback);
            }
            this.ask(HostRequest::Banner {
                jump: hop == Hop::Jump,
                text,
                approval: this.shown(),
            })
            .await
            .map(|_| ())
        })
    }
}
