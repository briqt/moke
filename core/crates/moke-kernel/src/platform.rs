// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A request has one receiver. Secrets move into that receiver and never into
//! the replayable control batch.
use crate::store::{DavOp, StoreCall, StoreReply, SyncCall, SyncReply};
use crate::{
    control::*,
    files::{
        LocalRefusal,
        local::{CreateKind, HostFd, OpenMode},
    },
    identity::{SessionNetworkEpoch, current_route},
    port::{Port, Unanswered},
};
use crate::files::transfer::TransferCall;
use crate::network::{Binding, Connection, Grant, Holder, HolderKind, Lease, Review};
use moke_domain::{EffectiveTarget, RouteNetworkConfig, network::codes::NetCode};
use moke_ssh::{
    Credential, DialTicket, Hop, HostKeyInfo, HostKeyVerdict, SshError,
    hooks::{AsyncHooks, GatewayLease, Hook, Question},
};
use std::{
    collections::HashMap,
    sync::{
        Arc, Mutex, Weak,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};
use tokio::sync::{oneshot, watch};
use zeroize::Zeroizing;

/// One request to the host platform. Connection requests (`Prepare`, `Route`,
/// `Diagnostic`) serve every link. `Verify`, `Authenticate`, `Banner` and
/// `Authenticated` serve one secure shell hop. File requests serve the local
/// files of a file owner. `Net` calls the network bridge or the local identity
/// files for the network runtime.
#[derive(Clone)]
pub enum HostRequest {
    Sync { call: SyncCall },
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
    Diagnostic { code: String, detail: String },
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
        lineage: u64,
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
    Localized { messages: Vec<String> },
    Explained { text: String },
}

/// How long the deletion of a backup may take, and then the look at what the
/// server refused to delete. It moves no data, but holds the only backup
/// session even after its page was left.
pub(crate) const DELETION: Duration = Duration::from_secs(90);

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
                | (Self::NetworkRevoked { .. }, A::Done)
                | (Self::Prepare, A::Commands { .. })
                | (Self::Route { .. }, A::Route { .. })
                | (Self::Verify { .. }, A::Verified { .. })
                | (
                    Self::Authenticate { .. },
                    A::Key { .. } | A::Password { .. } | A::Approval
                )
                | (Self::Banner { .. } | Self::Authenticated { .. }, A::Done)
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
            Self::Storage { .. } | Self::Transfer { .. } => 60,
            Self::Sync {
                call: SyncCall::Dav { op: DavOp::Delete { .. }, .. },
            } => return DELETION,
            // The HTTP client of the host ends a request that stops making
            // progress. This bounds all of them together, one that goes on
            // included: the largest backup at some 18 KiB a second.
            Self::Sync { call: SyncCall::Dav { .. } } => 30 * 60,
            Self::Verify { .. } => 150,
            Self::AttachSettle => 60,
            // A provider may need the user or a slow network.
            Self::FileOpen { .. } | Self::FileCreate { .. } | Self::FileStat { .. } => 300,
            _ => 30,
        })
    }
    /// Whether the host may still act on this request after it closed, so
    /// that its asker must hear the host's own answer, however late.
    pub(crate) fn outlasts_close(&self) -> bool {
        matches!(
            self,
            Self::Transfer {
                call: TransferCall::Discard { .. }
            }
        )
    }
    /// A transfer attempt and an opened or created file hand over a resource.
    pub(crate) fn kind(&self) -> ReplyKind {
        if matches!(
            self,
            Self::Transfer { call: TransferCall::Attempt { .. } }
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
    /// How the control plane records this answer. A transfer attempt or file
    /// needs a resource.
    pub(crate) fn report(&self) -> Option<PlatformReply> {
        Some(match self {
            Self::Attempt { resource, .. }
            | Self::File { resource, .. }
                if *resource != 0 =>
            {
                PlatformReply::Offer {
                    resource: *resource,
                }
            }
            Self::File { .. } | Self::Attempt { .. } => return None,
            Self::Failed | Self::Failure { .. } | Self::Refused { .. } => PlatformReply::Abandoned,
            _ => PlatformReply::Permission { granted: true },
        })
    }
}

#[cfg(test)]
impl HostAnswer {
    /// A file answer offering `resource`, with a descriptor of its own.
    pub(crate) fn file(resource: u64, token: u64) -> Self {
        let file = std::fs::File::open("/dev/null").unwrap();
        Self::File {
            resource,
            fd: HostFd::from(std::os::fd::OwnedFd::from(file)),
            uri: String::new(),
            token,
            seekable: false,
            syncable: false,
            adapted: false,
            actual_tree: None,
            size: None,
            modified: None,
        }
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

/// Owned by the caller until the resource it asked for is adopted.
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
    /// Only for a terminal. Dropping it says that there is nobody to ask.
    Ask(Asked),
}

/// A question of a server and where its answer goes. Never log either.
pub struct Asked {
    /// The account and the server that wants to know, as `user@host` with the
    /// port if it is not the usual one.
    pub from: String,
    pub lead: String,
    pub prompt: String,
    pub echo: bool,
    /// `None` once the user gave up.
    pub answer: oneshot::Sender<Option<Zeroizing<String>>>,
}

/// A request without a usable answer.
struct Refusal {
    error: SshError,
    /// The host refused it with a line of its own, which was passed on.
    explained: bool,
}
impl From<SshError> for Refusal {
    fn from(error: SshError) -> Self {
        Self {
            error,
            explained: false,
        }
    }
}
impl From<Refusal> for SshError {
    fn from(refusal: Refusal) -> Self {
        refusal.error
    }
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
    pub(crate) dial: Arc<NetworkDial>,
    /// The terminal that connects was on show at least once, so that a server
    /// can ask the user in it. Stays false for a dial without a terminal.
    pub(crate) seen: Arc<AtomicBool>,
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
        Ok(self.ask_owned(request).await?.0)
    }
    async fn ask_owned(&self, request: HostRequest) -> Result<(HostAnswer, Child), Refusal> {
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
        self.answered(request, |_| {}).await
    }

    /// Asks without reporting a stage; `admitted` learns the request's
    /// operation once the ledger admitted it.
    pub(crate) async fn exchange_noting(
        &self,
        request: HostRequest,
        admitted: impl FnOnce(OperationId),
    ) -> Result<(HostAnswer, Child), SshError> {
        Ok(self.answered(request, admitted).await?)
    }

    /// The answer and the request that owns any resource it handed over.
    async fn answered(
        &self,
        request: HostRequest,
        admitted: impl FnOnce(OperationId),
    ) -> Result<(HostAnswer, Child), Refusal> {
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
            return Err(Refusal {
                error: code.map_or(SshError::Callback, |code| SshError::Dial { code }),
                explained: true,
            });
        }
        Ok((answer, child))
    }
}
/// One first-hop socket. SSH retains its hooks in the transport handler;
/// a plain terminal stream keeps this registration with its link.
pub(crate) struct NetworkDial {
    holder: Holder,
    grant: Mutex<Option<Grant>>,
    ticket: Mutex<Weak<Lease>>,
    connection: Mutex<Option<Connection>>,
}

impl NetworkDial {
    pub(crate) fn new(holder: Holder) -> Arc<Self> {
        Arc::new(Self {
            holder,
            grant: Mutex::default(),
            ticket: Mutex::default(),
            connection: Mutex::default(),
        })
    }

    #[cfg(any(feature = "vt", test))]
    pub(crate) fn session(port: &Port, root: OperationId, session: OperationId) -> Arc<Self> {
        let port = port.clone();
        Self::new(Holder {
            root,
            kind: if root == session {
                HolderKind::Session
            } else {
                HolderKind::Guard
            },
            revoke: Arc::new(move || {
                let handle = port.handle.clone();
                let port = port.clone();
                handle.spawn(async move {
                    let _ = port.cancel(session).await;
                });
            }),
        })
    }
}

pub(crate) fn review_error(error: SshError) -> NetCode {
    match error {
        SshError::Cancelled => NetCode::Cancelled,
        SshError::Dial { code } => NetCode::parse(&code),
        _ => NetCode::Internal,
    }
}

struct RouteReview<'a> {
    platform: &'a Platform,
    hop: Hop,
    /// The host refused the latest read and already said why.
    explained: bool,
}
impl Review for RouteReview<'_> {
    fn review(&mut self) -> crate::network::Boxed<'_, Result<Grant, NetCode>> {
        Box::pin(async move {
            self.explained = false;
            let read = self.platform.checked(self.hop).await;
            let grant = read.map_err(|refusal| {
                self.explained = refusal.explained;
                review_error(refusal.error)
            })?;
            grant.ok_or(NetCode::RouteChanged)
        })
    }
}

impl Platform {
    async fn checked(&self, hop: Hop) -> Result<Option<Grant>, Refusal> {
        let request = HostRequest::Route {
            jump: hop == Hop::Jump,
            approval: self.shown(),
        };
        let HostAnswer::Route {
            target,
            epoch,
            lineage,
        } = self.ask_owned(request).await?.0
        else {
            return Err(SshError::Callback.into());
        };
        if !current_route(
            &self.target,
            self.epoch,
            &target,
            SessionNetworkEpoch(epoch),
        ) {
            let code = NetCode::RouteChanged.as_str().into();
            return Err(SshError::Dial { code }.into());
        }
        let Some(n) = &self.target.network else {
            return Ok(None);
        };
        let binding = match &n.config {
            RouteNetworkConfig::Tailscale { control_url } => Binding::Tailnet {
                control: control_url.clone(),
            },
            RouteNetworkConfig::Proxy {
                proxy_type,
                host,
                port,
            } => Binding::Proxy {
                kind: match proxy_type.as_str() {
                    "SOCKS5" => "socks5",
                    "SOCKS4" => "socks4a",
                    "HTTP" => "http",
                    "HTTPS" => "https",
                    _ => return Err(SshError::Callback.into()),
                }
                .into(),
                host: host.clone(),
                port: u16::try_from(*port).map_err(|_| SshError::Callback)?,
            },
            RouteNetworkConfig::InvalidControl => return Err(SshError::Callback.into()),
        };
        Ok(Some(Grant {
            network: n.id.clone(),
            revision: n.revision,
            binding,
            epoch,
            lineage,
        }))
    }

    /// The outcome of one network step of a dial. A refusal the host already
    /// `explained` keeps its line; any other failure goes to the host for its
    /// wording and the way out.
    pub(crate) async fn explain<T>(
        &self,
        result: Result<T, NetCode>,
        explained: bool,
    ) -> Result<T, SshError> {
        match result {
            Ok(v) => Ok(v),
            Err(code) if explained => Err(SshError::Dial {
                code: code.as_str().into(),
            }),
            Err(NetCode::Cancelled) => Err(SshError::Cancelled),
            Err(code) => {
                let code = code.as_str().to_owned();
                self.ask(HostRequest::Diagnostic {
                    code: code.clone(),
                    detail: String::new(),
                })
                .await?;
                Err(SshError::Dial { code })
            }
        }
    }
}

impl AsyncHooks for Platform {
    fn before_dial(&self, hop: Hop) -> Hook<()> {
        let this = self.clone();
        Box::pin(async move {
            let grant = this.checked(hop).await?;
            *this.dial.grant.lock().unwrap() = grant;
            Ok(())
        })
    }
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
        let this = self.clone();
        Box::pin(async move {
            if this.target.network.is_none() {
                return Ok(None);
            }
            let grant = this
                .dial
                .grant
                .lock()
                .unwrap()
                .take()
                .ok_or(SshError::Callback)?;
            let holder = this.dial.holder.clone();
            let files = (holder.kind == HolderKind::Files).then_some(holder.root.serial);
            let mut review = RouteReview {
                platform: &this,
                hop,
                explained: false,
            };
            let net = &this.port.network;
            let opened = net.open_dial(holder, grant, files, &mut review).await;
            let lease = Arc::new(this.explain(opened, review.explained).await?);
            *this.dial.ticket.lock().unwrap() = Arc::downgrade(&lease);
            Ok(Some(GatewayLease::new(
                DialTicket {
                    host: lease.host.clone(),
                    port: lease.port,
                    username: lease.username.clone(),
                    password: lease.password.expose().to_owned(),
                },
                Box::new(move |_, consumed| {
                    // Diagnostics borrow the ticket only on failure. Dropping the
                    // last reference to an unused lease schedules its return.
                    if consumed {
                        let Ok(ticket) = Arc::try_unwrap(lease) else {
                            return Box::pin(async { Err(SshError::Callback) });
                        };
                        let connection = ticket.complete(true);
                        *this.dial.connection.lock().unwrap() = connection;
                    }
                    Box::pin(async { Ok(()) })
                }),
            )))
        })
    }
    fn dial_error(&self, ticket: Arc<DialTicket>) -> Hook<Option<String>> {
        let this = self.clone();
        Box::pin(async move {
            let lease = this
                .dial
                .ticket
                .lock()
                .unwrap()
                .upgrade()
                .filter(|l| l.username == ticket.username)
                .ok_or(SshError::Callback)?;
            let Some(error) = this.port.network.dial_error(&lease).await else {
                return Ok(None);
            };
            let code = error.code.as_str().to_owned();
            this.ask(HostRequest::Diagnostic {
                code: code.clone(),
                detail: error.detail,
            })
            .await?;
            Ok(Some(code))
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
    fn asks(&self) -> bool {
        self.seen.load(Ordering::Acquire)
    }
    fn ask_user(&self, hop: Hop, question: Question) -> Hook<Zeroizing<String>> {
        if !self.asks() {
            return Box::pin(async { Err(SshError::AuthInput) });
        }
        let host = match hop {
            Hop::Jump => self.target.jump.as_ref(),
            Hop::Target => Some(&self.target.host),
        };
        let from = host.map(|h| {
            let at = format!("{}@{}", h.endpoint.username, h.endpoint.address);
            match h.endpoint.port {
                22 => at,
                port => format!("{at}:{port}"),
            }
        });
        let (answer, entered) = oneshot::channel();
        let asked = Progress::Ask(Asked {
            from: from.unwrap_or_default(),
            lead: question.lead,
            prompt: question.prompt,
            echo: question.echo,
            answer,
        });
        let notices = self.notices.clone();
        Box::pin(async move {
            let sent = notices.send(asked).await;
            sent.map_err(|_| SshError::Cancelled)?;
            let entered = entered.await.map_err(|_| SshError::AuthInput)?;
            entered.ok_or(SshError::Cancelled)
        })
    }
}
