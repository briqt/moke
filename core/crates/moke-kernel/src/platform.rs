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
use crate::files::transfer::TransferCall;
use crate::network::{Binding, Connection, Grant, Holder, HolderKind, Lease, Review};
use moke_domain::{EffectiveTarget, RouteNetworkConfig, network::codes::NetCode};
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
        lineage: u64,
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
    Localized { messages: Vec<String> },
    Explained { text: String },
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
                | (Self::Diagnostic { .. }, A::Diagnostic { .. })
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
    pub(crate) dial: Arc<NetworkDial>,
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

struct RouteReview<'a>(&'a Platform, Hop);
impl Review for RouteReview<'_> {
    fn review(&mut self) -> crate::network::Boxed<'_, Result<Grant, NetCode>> {
        Box::pin(async move {
            self.0
                .checked(self.1)
                .await
                .map_err(review_error)?
                .ok_or(NetCode::RouteChanged)
        })
    }
}

impl Platform {
    async fn checked(&self, hop: Hop) -> Result<Option<Grant>, SshError> {
        let HostAnswer::Route {
            target,
            epoch,
            lineage,
        } = self
            .ask(HostRequest::Route {
                jump: hop == Hop::Jump,
                approval: self.shown(),
            })
            .await?
        else {
            return Err(SshError::Callback);
        };
        if !current_route(
            &self.target,
            self.epoch,
            &target,
            SessionNetworkEpoch(epoch),
        ) {
            return Err(SshError::Dial { code: NetCode::RouteChanged.as_str().into() });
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
                    _ => return Err(SshError::Callback),
                }
                .into(),
                host: host.clone(),
                port: u16::try_from(*port).map_err(|_| SshError::Callback)?,
            },
            RouteNetworkConfig::InvalidControl => return Err(SshError::Callback),
        };
        Ok(Some(Grant {
            network: n.id.clone(),
            revision: n.revision,
            binding,
            epoch,
            lineage,
        }))
    }

    /// Lets the host word a network failure and note its way out.
    pub(crate) async fn diagnosed<T>(&self, result: Result<T, NetCode>) -> Result<T, SshError> {
        match result {
            Ok(v) => Ok(v),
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

    #[cfg(feature = "vt")]
    pub(crate) async fn resolve(&self, host: &str, port: u16) -> Result<String, SshError> {
        let grant = self.checked(Hop::Target).await?.ok_or(SshError::Callback)?;
        self.diagnosed(
            self.port
                .network
                .resolve(grant, host, port, &mut RouteReview(self, Hop::Target))
                .await,
        )
        .await
    }

    #[cfg(feature = "vt")]
    pub(crate) async fn relay(
        &self,
        guard: OperationId,
        target: String,
    ) -> Result<crate::network::RelayLease, SshError> {
        let grant = self.checked(Hop::Target).await?.ok_or(SshError::Callback)?;
        let holder = Holder {
            root: guard,
            kind: HolderKind::Guard,
            revoke: self.dial.holder.revoke.clone(),
        };
        self.diagnosed(
            self.port
                .network
                .open_relay(holder, grant, target, &mut RouteReview(self, Hop::Target))
                .await,
        )
        .await
    }

    #[cfg(feature = "vt")]
    pub(crate) async fn start_relay(
        &self,
        relay: &crate::network::RelayLease,
        port: u16,
        key: &str,
    ) -> Result<(), SshError> {
        self.diagnosed(
            self.port
                .network
                .start_relay(relay, port, crate::network::bridge::Secret::new(key))
                .await,
        )
        .await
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
            let lease = Arc::new(
                this.diagnosed(
                    this.port
                        .network
                        .open_dial(holder, grant, files, &mut RouteReview(&this, hop))
                        .await,
                )
                .await?,
            );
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
}
