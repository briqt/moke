// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The network runtime: one executor per network owns its state machine,
//! instances, responsibility records and retirement; the runtime shares
//! call slots, holders, ticks, recovery rounds and the path sequence. Calls
//! into the network bridge go through [bridge::NetBridge]. Callers read the
//! stored network outside the executors, which never wait for storage or
//! for each other.

pub(crate) mod actor;
mod attempt;
pub mod bridge;
pub mod due;
pub mod fake;
mod host;
mod login;
mod reap;
mod retire;
pub mod scope;
mod view;

pub use attempt::{LoginDraft, LoginError, LoginSteps};
pub use view::{Changes, LoginView, NetworkView};

pub use due::{Connection, Holder, HolderKind, Lease, RelayLease};

use crate::clock::Clock;
use crate::control::{Admission, OperationId};
use crate::files::registry::{NetworkCut, StoreBinding};
use actor::{ActorRef, Now, Op, Revocation, Use, UseOp, UseReply};
use bridge::{NetBridge, Secret};
use moke_domain::RouteDecision;
use moke_domain::network::codes::{NetCode, NetError};
use moke_domain::network::devices::{Device, parse_devices};
use moke_domain::network::machine::{Completion, Marker, NetKind, NodeState, Prepared};
use moke_domain::network::view::Facts;
use scope::{GoScope, ScopeHold};
use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::Duration;
use tokio::runtime::Handle;
use tokio::sync::{mpsc, oneshot, watch};

pub type Boxed<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// What a route binds a network to, without credentials.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Binding {
    Tailnet {
        control: String,
    },
    Proxy {
        kind: String,
        host: String,
        port: u16,
    },
}

/// The authority an operation runs under: the network of the route it was
/// checked against, and the lineage of the view that check read.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Grant {
    pub network: String,
    pub revision: i32,
    pub binding: Binding,
    pub epoch: u64,
    pub lineage: u64,
}

impl Grant {
    /// The same network, revision, binding and epoch; only the lineage may differ.
    fn same(&self, other: &Self) -> bool {
        self.network == other.network
            && self.revision == other.revision
            && self.binding == other.binding
            && self.epoch == other.epoch
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Setup {
    Tailnet {
        control: String,
        device_name: String,
        invalid_control: bool,
    },
    Proxy {
        kind: String,
        host: String,
        port: u16,
        username: Secret,
        password: Secret,
        ca: String,
    },
}

/// A stored network record.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Config {
    pub network: String,
    pub revision: i32,
    pub epoch: u64,
    pub setup: Setup,
}

impl Config {
    pub fn kind(&self) -> NetKind {
        match self.setup {
            Setup::Tailnet { .. } => NetKind::Tailnet,
            Setup::Proxy { .. } => NetKind::Proxy,
        }
    }

    pub fn binding(&self) -> Binding {
        match &self.setup {
            Setup::Tailnet { control, .. } => Binding::Tailnet {
                control: control.clone(),
            },
            Setup::Proxy {
                kind, host, port, ..
            } => Binding::Proxy {
                kind: kind.clone(),
                host: host.clone(),
                port: *port,
            },
        }
    }

    pub fn control(&self) -> Option<&str> {
        match &self.setup {
            Setup::Tailnet { control, .. } => Some(control),
            Setup::Proxy { .. } => None,
        }
    }

    /// This record is what `grant` was checked against.
    pub fn grants(&self, grant: &Grant) -> bool {
        self.network == grant.network
            && self.revision == grant.revision
            && self.epoch == grant.epoch
            && self.binding() == grant.binding
    }

    /// The grant of an operation that is not bound to a host.
    pub fn grant(&self, lineage: u64) -> Grant {
        Grant {
            network: self.network.clone(),
            revision: self.revision,
            binding: self.binding(),
            epoch: self.epoch,
            lineage,
        }
    }

    /// What a login prepared against this record must equal.
    pub fn prepared(&self) -> Prepared {
        let (control, invalid_control) = match &self.setup {
            Setup::Tailnet {
                control,
                invalid_control,
                ..
            } => (control.clone(), *invalid_control),
            Setup::Proxy { .. } => (String::new(), false),
        };
        Prepared {
            network: self.network.clone(),
            revision: self.revision,
            epoch: self.epoch,
            tailnet: self.kind() == NetKind::Tailnet,
            control,
            invalid_control,
        }
    }
}

/// Only a complete list can prove an identity has no owner. A missing
/// document has no such authority, even if it stays missing on retry.
pub enum NetworkList {
    Values(std::collections::HashSet<String>),
    Missing,
    Unavailable,
}

/// A missing row is proof that the grant expired. An unavailable view is not.
pub type CatalogRead = Result<Option<(Config, u64)>, NetCode>;

/// Reads stored network records.
pub trait Catalog: Send + Sync + 'static {
    fn tailnets(&self) -> Boxed<'_, NetworkList>;

    /// Every stored network in its order, as it is now; an error while the
    /// list cannot be read, which is not an empty list.
    fn networks(&self) -> Boxed<'_, Result<Vec<Config>, NetCode>> {
        Box::pin(async { Err(NetCode::Internal) })
    }

    /// The route of a host as it is stored now.
    fn route(&self, _host: &str) -> Boxed<'_, RouteDecision> {
        Box::pin(async { RouteDecision::Loading })
    }

    /// The record of `network` and the lineage of the view it was read from;
    /// `Ok(None)` only when the record is known to be absent.
    fn read(&self, network: &str) -> Boxed<'_, CatalogRead>;
}

/// No record is readable.
pub struct NoCatalog;

impl Catalog for NoCatalog {
    fn tailnets(&self) -> Boxed<'_, NetworkList> {
        Box::pin(async { NetworkList::Unavailable })
    }

    fn read(&self, _: &str) -> Boxed<'_, CatalogRead> {
        Box::pin(async { Err(NetCode::Internal) })
    }
}

/// Reviews the whole route of a host-bound operation again from an
/// authoritative view.
pub trait Review: Send {
    /// The route's grant with the lineage of the view reviewed, or why the
    /// route changed.
    fn review(&mut self) -> Boxed<'_, Result<Grant, NetCode>>;
}

/// Reviews by reading the stored record again: for operations that are not
/// bound to a host.
struct CatalogReview<'a> {
    catalog: &'a dyn Catalog,
    grant: Grant,
}

impl Review for CatalogReview<'_> {
    fn review(&mut self) -> Boxed<'_, Result<Grant, NetCode>> {
        Box::pin(async move {
            match self.catalog.read(&self.grant.network).await? {
                Some((config, lineage)) if config.grants(&self.grant) => Ok(config.grant(lineage)),
                _ => Err(NetCode::RouteChanged),
            }
        })
    }
}

/// How a retirement ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Retired {
    Cleared {
        logged_out: bool,
    },
    /// Still in progress; ticks carry it on.
    Unfinished,
    /// The network's bridge state is unknown until the process restarts.
    Failed,
    /// Nothing to retire.
    Absent,
}

/// Display fields of the same accepted sample as the node state.
#[derive(Clone, Default, PartialEq, Eq)]
pub struct NodeDetails {
    pub ips: Vec<String>,
    pub login_name: String,
    pub tailnet: String,
    pub ever_logged_in: bool,
}

impl std::fmt::Debug for NodeDetails {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("NodeDetails(..)")
    }
}

impl NodeDetails {
    fn from_sample(raw: &str, ever_logged_in: bool) -> Self {
        use moke_domain::store::{Value, parse};
        let Ok(Value::Object(map)) = parse(raw.as_bytes()) else {
            return Self::default();
        };
        let text = |name: &str| {
            map.get(name)
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_owned()
        };
        Self {
            ips: map
                .get("ips")
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect(),
            login_name: text("loginName"),
            tailnet: text("tailnet"),
            ever_logged_in,
        }
    }
}

/// What a network looks like now, without waiting for the bridge.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Live {
    pub network: String,
    pub running: bool,
    pub marker: Marker,
    pub expired: bool,
    pub leases: u32,
    /// Running proxies, including revisions that still carry older sockets.
    pub proxies: HashMap<i32, u32>,
    pub state: Option<NodeState>,
    pub details: NodeDetails,
    pub control: Option<String>,
    pub fault: bool,
    pub retiring: bool,
    pub completed: Option<Completion>,
    /// What views and checks are judged by; the fields above also cover
    /// instances of an earlier identity that are still to be stopped.
    pub facts: Facts,
    pub login: Option<LoginView>,
}

impl Live {
    fn new(network: &str) -> Self {
        Self {
            network: network.into(),
            running: false,
            marker: Marker::Unread,
            expired: false,
            leases: 0,
            proxies: HashMap::new(),
            state: None,
            details: NodeDetails::default(),
            control: None,
            fault: false,
            retiring: false,
            completed: None,
            facts: Facts {
                running: false,
                status: None,
                expired: false,
                marker: Marker::Unread,
                elsewhere: false,
            },
            login: None,
        }
    }
}

/// What the runtime needs from the platform at binding.
pub struct Bind {
    pub root: OperationId,
    pub bridge: Arc<dyn NetBridge>,
    pub catalog: Arc<dyn Catalog>,
    pub clock: Arc<dyn Clock>,
    pub lineage: Arc<AtomicU64>,
    pub handle: Handle,
    /// The device model, for generated device names.
    pub model: String,
    /// The kernel's instance number, from which proxy instance IDs derive.
    pub instance: u64,
}

/// Stops the network's admissions until dropped.
pub struct Fence {
    gates: Option<(Arc<Gates>, std::sync::Weak<Runtime>, String)>,
}

impl Drop for Fence {
    fn drop(&mut self) {
        if let Some((gates, runtime, id)) = self.gates.take()
            && gates.fences.fetch_sub(1, Ordering::SeqCst) == 1
            && gates.removed.load(Ordering::SeqCst)
            && let Some(rt) = runtime.upgrade()
            && let Some(actor) = rt.actors.lock().unwrap().get(&id)
        {
            // The removal notification can precede the physical write receipt.
            // Once the last fence leaves, let the executor collect immediately.
            drop(gates);
            let _ = actor.now.send(Now::Fence);
        }
    }
}

/// The application's network runtime; unbound until a network root opens.
#[derive(Clone)]
pub struct Network {
    hub: Arc<Hub>,
}

struct Hub {
    board: Arc<view::Board>,
    scope: GoScope,
    bound: Mutex<Option<Arc<Runtime>>>,
    last: Mutex<Option<OperationId>>,
    files: FileOwners,
}

/// The file owners of the same kernel, set once when they are created.
/// Weak, because the registry holds the network.
type FileOwners = Arc<OnceLock<Weak<crate::files::Registry>>>;

impl Default for Network {
    fn default() -> Self {
        Self::with_scope(GoScope::process_scope())
    }
}

/// Retries after a stale view or lineage, the first review included.
const REVIEWS: u32 = 3;
/// How long [Network::finish] tries before it reports that it is not done.
const FINISH_BUDGET: Duration = Duration::from_secs(5);

impl Network {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_scope(scope: GoScope) -> Self {
        Self {
            hub: Arc::new(Hub {
                board: Arc::default(),
                scope,
                bound: Mutex::new(None),
                last: Mutex::new(None),
                files: FileOwners::default(),
            }),
        }
    }

    /// Lets retirements interrupt the owners `files` admits.
    pub(crate) fn attach_files(&self, files: &Arc<crate::files::Registry>) {
        let first = self.hub.files.set(Arc::downgrade(files)).is_ok();
        debug_assert!(first, "a network serves the file owners of one kernel");
    }

    /// Binds the runtime to a network root. Returns at once; cleaning up
    /// what an earlier process left runs in the background, and every start
    /// waits for its listing.
    pub fn open(&self, bind: Bind) -> Admission {
        let mut bound = self.hub.bound.lock().unwrap();
        if bind.root.serial == 0 || bind.root.serial >= 1 << 63 {
            return Admission::Invalid;
        }
        if bound.is_some() {
            return Admission::Busy;
        }
        let mut last = self.hub.last.lock().unwrap();
        if last.is_some_and(|l| bind.root.serial <= l.serial) {
            return Admission::Retired;
        }
        let Some(hold) = self.hub.scope.take() else {
            return Admission::Busy;
        };
        *last = Some(bind.root);
        *bound = Some(Runtime::start(
            bind,
            hold,
            self.hub.files.clone(),
            self.hub.board.clone(),
        ));
        self.hub.board.changed();
        Admission::Accepted
    }

    fn runtime(&self) -> Option<Arc<Runtime>> {
        self.hub.bound.lock().unwrap().clone()
    }

    /// Whether `root` is the network root bound now.
    pub fn bound_to(&self, root: OperationId) -> bool {
        self.bound(root).is_some()
    }

    fn bound(&self, root: OperationId) -> Option<Arc<Runtime>> {
        self.runtime().filter(|rt| rt.root == root)
    }

    /// Stops new admissions from outside: tickets, relays, logins, device
    /// lists. Retirements the storage flows start go on.
    pub fn seal(&self, root: OperationId) -> bool {
        self.bound(root).inspect(|rt| rt.seal()).is_some()
            || self.hub.last.lock().unwrap().is_some_and(|l| l == root)
    }

    /// Stops every admission, waits for every record to settle and every
    /// instance to stop, and only then gives the process scope back.
    /// `false` while anything is left; the binding stays and this may be
    /// called again.
    pub async fn finish(&self, root: OperationId) -> bool {
        let Some(rt) = self.bound(root) else {
            return self.hub.last.lock().unwrap().is_some_and(|l| l == root);
        };
        if !rt.finish().await {
            return false;
        }
        let mut bound = self.hub.bound.lock().unwrap();
        if bound.as_ref().is_some_and(|b| Arc::ptr_eq(b, &rt)) {
            *bound = None;
            // Before another binding can open and be watched.
            self.hub.board.unwatch();
        }
        drop(bound);
        rt.release();
        self.hub.board.changed();
        true
    }

    /// Waits until what an earlier process left behind was listed, so
    /// starts are no longer held for it; false when closing or unbound.
    pub async fn listed(&self) -> bool {
        let Some(rt) = self.runtime() else {
            return false;
        };
        let mut listed = rt.listed.subscribe();
        listed
            .wait_for(|l| *l != Listing::Pending)
            .await
            .is_ok_and(|state| *state == Listing::Ready && !rt.closing())
    }

    /// The network paths changed.
    pub fn path_changed(&self) {
        if let Some(rt) = self.runtime() {
            rt.path_changed();
        }
    }

    /// A monotonic path sequence; `None` while unbound.
    pub fn paths(&self) -> Option<watch::Receiver<u64>> {
        self.runtime().map(|rt| rt.paths.subscribe())
    }

    /// Waits for the recovery round after a resume to check these networks:
    /// `true` when every instance of the network was sampled.
    pub async fn resumed(&self, ids: Vec<String>) -> Vec<bool> {
        match self.runtime() {
            Some(rt) => rt.resumed(ids).await,
            None => vec![false; ids.len()],
        }
    }

    pub async fn wait_verified(&self, root: OperationId, id: &str) -> bool {
        let Some(rt) = self.bound(root) else {
            return false;
        };
        reap::verified(&rt, id).await && !rt.closing()
    }

    /// Each network as it is now. With `refresh`, unread login markers are
    /// read and running nodes sampled first.
    pub async fn live(&self, ids: Vec<String>, refresh: bool) -> Vec<Live> {
        match self.runtime() {
            Some(rt) => rt.live(ids, refresh).await,
            None => ids.iter().map(|id| Live::new(id)).collect(),
        }
    }

    /// The devices a tailnet node sees.
    pub async fn devices(&self, id: &str) -> Result<Vec<Device>, NetCode> {
        self.runtime().ok_or(NetCode::Internal)?.devices(id).await
    }

    /// Starts a login attempt prepared by the storage step whose result was
    /// `prepared`; the URL to open, empty when there is none.
    pub async fn login_begin(
        &self,
        id: &str,
        attempt: u64,
        prepared: Prepared,
        auth_key: Secret,
    ) -> Result<String, NetCode> {
        let rt = self.runtime().ok_or(NetCode::Internal)?;
        if !rt.owns_logins(LoginOwner::Host) {
            return Err(NetCode::Busy);
        }
        rt.login_begin(id, attempt, prepared, auth_key).await
    }

    /// Ends login attempt `attempt` and every earlier one. Need not wait.
    pub fn login_end(&self, id: &str, attempt: u64) {
        if let Some(rt) = self.runtime()
            && rt.owns_logins(LoginOwner::Host)
            && let Ok(actor) = rt.actor(id)
        {
            actor.gates.ended.fetch_max(attempt, Ordering::SeqCst);
            let _ = actor.now.send(Now::LoginEnd);
        }
    }

    /// Revokes the network and retires its identity: `local_only` skips the
    /// logout. Resumes a retirement already under way. `config` is the
    /// stored record, if any, which a temporary start for the logout needs.
    /// File owners admitted below `epoch` of the store `binding` are cut.
    pub async fn retire(
        &self,
        binding: StoreBinding,
        id: &str,
        config: Option<Config>,
        epoch: u64,
        local_only: bool,
    ) -> Retired {
        let Some(rt) = self.runtime() else {
            return Retired::Unfinished;
        };
        let revocation = Revocation {
            binding,
            config,
            epoch,
            local_only,
        };
        rt.retire(id, revocation).await
    }

    /// A committed membership change. The executor keeps outstanding
    /// settlements and eviction notices even after its record is removed.
    pub(crate) fn membership(&self, id: &str, present: bool) {
        if let Some(rt) = self.runtime()
            && let Some(actor) = rt.actors.lock().unwrap().get(id)
        {
            actor.gates.removed.store(!present, Ordering::SeqCst);
            if !present {
                let _ = actor.now.send(Now::Fence);
            }
        }
    }

    /// Under the storage fence, refresh the old identity and let its
    /// executor check and stop it in the same turn as the decision.
    pub(crate) async fn prepare_control(
        &self,
        config: Config,
        lineage: u64,
    ) -> Result<(), NetCode> {
        let rt = self.runtime().ok_or(NetCode::Busy)?;
        let actor = rt.actor(&config.network)?;
        let slot = || {
            actor
                .control_slots
                .clone()
                .try_acquire_owned()
                .map_err(|_| NetCode::Busy)
        };
        let (tx, rx) = oneshot::channel();
        actor
            .now
            .send(Now::Refresh {
                config: Some(config),
                reply: tx,
                _slot: slot()?,
            })
            .map_err(|_| NetCode::Busy)?;
        rx.await.map_err(|_| NetCode::Busy)?;
        let (reply, rx) = oneshot::channel();
        actor
            .now
            .send(Now::PrepareControl {
                lineage,
                reply,
                _slot: slot()?,
            })
            .map_err(|_| NetCode::Busy)?;
        rx.await.unwrap_or(Err(NetCode::Cancelled))
    }

    /// Stops admissions to `id` until the returned fence drops.
    pub fn fence(&self, id: &str) -> Fence {
        let gates = self.runtime().and_then(|rt| {
            let actor = rt.actor(id).ok()?;
            actor.gates.fences.fetch_add(1, Ordering::SeqCst);
            let _ = actor.now.send(Now::Fence);
            Some((actor.gates, Arc::downgrade(&rt), id.to_owned()))
        });
        Fence { gates }
    }

    #[cfg(test)]
    pub(crate) fn observe_executor(&self, id: &str) -> watch::Receiver<Live> {
        self.runtime().unwrap().actors.lock().unwrap()[id]
            .live
            .clone()
    }

    #[cfg(test)]
    pub(crate) fn holder_sealed(&self, root: OperationId) -> bool {
        self.runtime().unwrap().table.lock().unwrap().sealed(root)
    }

    #[cfg(test)]
    pub(crate) fn fenced(&self, id: &str) -> bool {
        self.runtime()
            .unwrap()
            .actor(id)
            .unwrap()
            .gates
            .fences
            .load(Ordering::SeqCst)
            > 0
    }

    /// A dial ticket through the network of `grant` for `holder`.
    pub async fn open_dial(
        &self,
        holder: Holder,
        grant: Grant,
        file_root: Option<u64>,
        review: &mut dyn Review,
    ) -> Result<Lease, NetCode> {
        let rt = self.runtime().ok_or(NetCode::Internal)?;
        match rt
            .using(Use::Dial { file_root }, Some(holder), grant, review)
            .await?
        {
            UseReply::Dial(lease) => Ok(lease),
            _ => Err(NetCode::Internal),
        }
    }

    /// A datagram relay through the network of `grant` to `target`.
    pub async fn open_relay(
        &self,
        holder: Holder,
        grant: Grant,
        target: String,
        review: &mut dyn Review,
    ) -> Result<RelayLease, NetCode> {
        let rt = self.runtime().ok_or(NetCode::Internal)?;
        match rt
            .using(Use::Relay { target }, Some(holder), grant, review)
            .await?
        {
            UseReply::Relay(lease) => Ok(lease),
            _ => Err(NetCode::Internal),
        }
    }

    /// Starts relaying to the server's `port`; `key` authenticates its packets.
    pub async fn start_relay(
        &self,
        relay: &RelayLease,
        port: u16,
        key: Secret,
    ) -> Result<(), NetCode> {
        let (tx, rx) = oneshot::channel();
        let rt = relay.runtime().ok_or(NetCode::Cancelled)?;
        let actor = rt.actor(&relay.network)?;
        let caller = rt.caller(&actor, Some(relay.root()))?;
        actor
            .post(Op::StartRelay {
                work: caller.work.clone(),
                due: relay.due,
                port,
                key,
                reply: tx,
            })
            .map_err(|_| NetCode::Busy)?;
        let answer = rx.await;
        #[cfg(test)]
        caller.assert_answered();
        answer.unwrap_or(Err(NetCode::Cancelled))
    }

    /// The literal address of `host` inside the network of `grant`.
    pub async fn resolve(
        &self,
        grant: Grant,
        host: &str,
        port: u16,
        review: &mut dyn Review,
    ) -> Result<String, NetCode> {
        let rt = self.runtime().ok_or(NetCode::Internal)?;
        let target = if host.contains(':') {
            format!("[{host}]:{port}")
        } else {
            format!("{host}:{port}")
        };
        match rt
            .using(Use::Resolve { target }, None, grant, review)
            .await?
        {
            UseReply::Text(text) => {
                let address = text.rsplit_once(':').map_or(text.as_str(), |(a, _)| a);
                Ok(address.trim_start_matches('[').trim_end_matches(']').into())
            }
            _ => Err(NetCode::Internal),
        }
    }

    /// Why the dial through `lease` failed, as the bridge recorded it for
    /// this ticket.
    pub async fn dial_error(&self, lease: &Lease) -> Option<NetError> {
        let rt = self.runtime()?;
        let actor = rt.actor(&lease.network).ok()?;
        let (tx, rx) = oneshot::channel();
        let caller = rt.caller(&actor, Some(lease.root())).ok()?;
        actor
            .post(Op::DialError {
                work: caller.work.clone(),
                username: lease.username.clone(),
                due: lease.due,
                reply: tx,
            })
            .ok()?;
        let answer = rx.await;
        #[cfg(test)]
        caller.assert_answered();
        answer.ok().flatten()
    }

    /// `root` registers no new record from now on; its registered records
    /// are revoked.
    pub fn seal_holder(&self, root: OperationId) {
        if let Some(rt) = self.runtime() {
            let removed = rt.table.lock().unwrap().seal(root);
            drop(removed);
            for actor in rt.actors() {
                let _ = actor.now.send(Now::Seal { root });
            }
        }
    }

    pub(crate) fn cancel_files(
        &self,
        files: &crate::files::Registry,
        root: OperationId,
    ) -> Option<crate::executor::Phase> {
        files.cancel_after(root, || self.seal_holder(root))
    }

    pub(crate) async fn drain_files(
        &self,
        files: &crate::files::Registry,
        root: OperationId,
    ) -> bool {
        if self.cancel_files(files, root).is_none()
            || !self.settled(root, Duration::from_secs(30)).await
            || !files.drain(root).await
        {
            return false;
        }
        self.forget_holder(root);
        true
    }

    /// Only the owner can prove that no producer can register under this root again.
    pub(crate) fn forget_holder(&self, root: OperationId) {
        if let Some(rt) = self.runtime() {
            rt.table.lock().unwrap().forget(root);
        }
    }

    /// Waits up to `limit` for `root` to have no record outstanding.
    pub async fn settled(&self, root: OperationId, limit: Duration) -> bool {
        let Some(rt) = self.runtime() else {
            return true;
        };
        let mut changed = rt.table.lock().unwrap().watch();
        let wait = async {
            loop {
                if rt.table.lock().unwrap().settled(root) {
                    return;
                }
                if changed.changed().await.is_err() {
                    return;
                }
            }
        };
        let bounded = {
            let _guard = rt.handle.enter();
            tokio::time::timeout(limit, wait)
        };
        bounded.await.is_ok()
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Listing {
    Pending,
    Ready,
    Closed,
}

/// The runtime of one binding.
pub(crate) struct Runtime {
    pub(crate) root: OperationId,
    pub(crate) bridge: Arc<dyn NetBridge>,
    pub(crate) catalog: Arc<dyn Catalog>,
    pub(crate) clock: Arc<dyn Clock>,
    pub(crate) lineage: Arc<AtomicU64>,
    pub(crate) handle: Handle,
    pub(crate) model: String,
    pub(crate) instance: u64,
    pub(crate) table: Mutex<Table>,
    actors: Mutex<HashMap<String, ActorRef>>,
    board: Arc<view::Board>,
    logins: OnceLock<LoginOwner>,
    due: AtomicU64,
    op: AtomicU64,
    /// The retire directory has been listed since binding.
    listed: watch::Sender<Listing>,
    sealed: AtomicBool,
    closing: AtomicBool,
    stopping: AtomicBool,
    pub(crate) paths: watch::Sender<u64>,
    pub(crate) rounds: Mutex<reap::Rounds>,
    pub(crate) hub: mpsc::UnboundedSender<reap::HubMsg>,
    scope: Mutex<Option<ScopeHold>>,
    tasks: Mutex<Vec<tokio::task::JoinHandle<()>>>,
    files: FileOwners,
}

use due::{Gates, Table, Work};

/// Who numbers the logins of a binding. The first to begin or end one keeps
/// them: the two count separately, so a number of one means nothing to the
/// other, and whoever comes second is refused before it changes anything.
#[derive(Clone, Copy, PartialEq, Eq)]
enum LoginOwner {
    Host,
    Kernel,
}

impl Runtime {
    fn start(
        bind: Bind,
        hold: ScopeHold,
        files: FileOwners,
        board: Arc<view::Board>,
    ) -> Arc<Self> {
        let (rt, hub_rx) = Self::build(bind, hold, files, board);
        let task = rt.handle.spawn(reap::hub(rt.clone(), hub_rx));
        rt.tasks.lock().unwrap().push(task);
        rt
    }

    fn build(
        bind: Bind,
        hold: ScopeHold,
        files: FileOwners,
        board: Arc<view::Board>,
    ) -> (Arc<Self>, mpsc::UnboundedReceiver<reap::HubMsg>) {
        let (hub, hub_rx) = mpsc::unbounded_channel();
        let rt = Arc::new(Self {
            root: bind.root,
            bridge: bind.bridge,
            catalog: bind.catalog,
            clock: bind.clock,
            lineage: bind.lineage,
            handle: bind.handle,
            model: bind.model,
            instance: bind.instance,
            table: Mutex::new(Table::default()),
            actors: Mutex::new(HashMap::new()),
            board,
            logins: OnceLock::new(),
            due: AtomicU64::new(1),
            op: AtomicU64::new(1),
            listed: watch::Sender::new(Listing::Pending),
            sealed: AtomicBool::new(false),
            closing: AtomicBool::new(false),
            stopping: AtomicBool::new(false),
            paths: watch::Sender::new(0),
            rounds: Mutex::default(),
            hub,
            scope: Mutex::new(Some(hold)),
            tasks: Mutex::new(Vec::new()),
            files,
        });
        (rt, hub_rx)
    }

    /// Interrupts the file owners of `cut`. The registry seals each root it
    /// revokes while it holds its own lock, and sealing takes [Hub::bound],
    /// the table and the executor list in turn: hold none of the four here.
    fn cut_files(&self, cut: &NetworkCut) {
        if let Some(files) = self.files.get().and_then(Weak::upgrade) {
            files.interrupt_network(cut);
        }
    }

    fn owns_logins(&self, by: LoginOwner) -> bool {
        *self.logins.get_or_init(|| by) == by
    }

    pub(crate) fn next_due(&self) -> u64 {
        self.due.fetch_add(1, Ordering::Relaxed)
    }

    pub(crate) fn sample(&self) -> crate::clock::Sample {
        self.clock.sample()
    }

    pub(crate) fn lineage(&self) -> u64 {
        self.lineage.load(Ordering::SeqCst)
    }

    pub(crate) fn listed(&self) -> bool {
        *self.listed.borrow() == Listing::Ready
    }

    pub(crate) fn admitting(&self) -> bool {
        !self.sealed.load(Ordering::SeqCst) && !self.closing.load(Ordering::SeqCst)
    }

    pub(crate) fn closing(&self) -> bool {
        self.closing.load(Ordering::SeqCst)
    }

    fn seal(&self) {
        self.sealed.store(true, Ordering::SeqCst);
        for actor in self.actors() {
            let _ = actor.now.send(Now::Fence);
        }
    }

    fn release(&self) {
        self.tasks.lock().unwrap().clear();
        if let Some(hold) = self.scope.lock().unwrap().take() {
            hold.release();
        }
    }

    pub(crate) fn actors(&self) -> Vec<ActorRef> {
        self.actors.lock().unwrap().values().cloned().collect()
    }

    pub(crate) fn actors_by_id(&self) -> Vec<(String, ActorRef)> {
        self.actors
            .lock()
            .unwrap()
            .iter()
            .map(|(id, a)| (id.clone(), a.clone()))
            .collect()
    }

    /// The executor of `id`, started on first use.
    pub(crate) fn actor(self: &Arc<Self>, id: &str) -> Result<ActorRef, NetCode> {
        if !valid_id(id) {
            return Err(NetCode::InvalidArgument);
        }
        let mut actors = self.actors.lock().unwrap();
        if self.closing() {
            return Err(NetCode::Busy);
        }
        if let Some(actor) = actors.get(id) {
            return Ok(actor.clone());
        }
        let (actor, task) = actor::spawn(self.clone(), id.into());
        self.track(task);
        actors.insert(id.into(), actor.clone());
        Ok(actor)
    }

    /// Finishing waits for this task to exit.
    fn track(&self, task: tokio::task::JoinHandle<()>) {
        let mut tasks = self.tasks.lock().unwrap();
        tasks.retain(|t| !t.is_finished());
        tasks.push(task);
    }

    pub(crate) fn path_changed(&self) {
        self.paths.send_modify(|v| *v += 1);
        for actor in self.actors() {
            let _ = actor.now.send(Now::PathChanged);
        }
    }

    async fn finish(self: &Arc<Self>) -> bool {
        self.closing.store(true, Ordering::SeqCst);
        // Keep completed startup available to internal retirement during shutdown.
        self.listed.send_if_modified(|state| {
            if *state != Listing::Pending {
                return false;
            }
            *state = Listing::Closed;
            true
        });
        self.rounds.lock().unwrap().close();
        let deadline = tokio::time::Instant::now() + FINISH_BUDGET;
        let mut pause = Duration::from_millis(50);
        loop {
            let mut done = self.table.lock().unwrap().idle();
            for actor in self.actors() {
                if self.stopping.load(Ordering::SeqCst) {
                    break;
                }
                let (tx, rx) = oneshot::channel();
                let _ = actor.now.send(Now::Finish { reply: tx });
                done &= rx.await.unwrap_or(false);
            }
            if done && self.table.lock().unwrap().idle() {
                // Keep the handles across cancellation of the caller. A later
                // finish can resume waiting for the same tasks to exit.
                self.stopping.store(true, Ordering::SeqCst);
            }
            if self.stopping.load(Ordering::SeqCst) {
                let tasks = self.tasks.lock().unwrap();
                for task in tasks.iter() {
                    task.abort();
                }
                if tasks.iter().all(tokio::task::JoinHandle::is_finished) {
                    return true;
                }
            }
            if tokio::time::Instant::now() + pause > deadline {
                return false;
            }
            let timer = {
                let _guard = self.handle.enter();
                tokio::time::sleep(pause)
            };
            timer.await;
            pause = (pause * 2).min(Duration::from_millis(500));
        }
    }

    async fn resumed(self: &Arc<Self>, ids: Vec<String>) -> Vec<bool> {
        reap::resumed(self, ids).await
    }

    async fn live(self: &Arc<Self>, ids: Vec<String>, refresh: bool) -> Vec<Live> {
        let mut out = Vec::with_capacity(ids.len());
        for id in ids {
            let existing = self.actors.lock().unwrap().get(&id).cloned();
            if !refresh {
                out.push(existing.map_or_else(|| Live::new(&id), |a| a.live.borrow().clone()));
                continue;
            }
            let config = self.catalog.read(&id).await.ok().flatten().map(|(c, _)| c);
            let actor = match (existing, &config) {
                (Some(a), _) => a,
                (None, Some(_)) => match self.actor(&id) {
                    Ok(a) => a,
                    Err(_) => {
                        out.push(Live::new(&id));
                        continue;
                    }
                },
                (None, None) => {
                    out.push(Live::new(&id));
                    continue;
                }
            };
            let (tx, rx) = oneshot::channel();
            if self.closing() {
                out.push(actor.live.borrow().clone());
                continue;
            }
            let Ok(slot) = actor.control_slots.clone().try_acquire_owned() else {
                out.push(actor.live.borrow().clone());
                continue;
            };
            let _ = actor.now.send(Now::Refresh {
                config,
                reply: tx,
                _slot: slot,
            });
            out.push(rx.await.unwrap_or_else(|_| actor.live.borrow().clone()));
        }
        out
    }

    async fn devices(self: &Arc<Self>, id: &str) -> Result<Vec<Device>, NetCode> {
        let (config, lineage) = self.catalog.read(id).await?.ok_or(NetCode::RouteChanged)?;
        if config.kind() != NetKind::Tailnet {
            return Err(NetCode::InvalidArgument);
        }
        let grant = config.grant(lineage);
        let mut review = CatalogReview {
            catalog: &*self.catalog,
            grant: grant.clone(),
        };
        match self.using(Use::Peers, None, grant, &mut review).await? {
            UseReply::Text(json) => parse_devices(&json).ok_or(NetCode::Internal),
            _ => Err(NetCode::Internal),
        }
    }

    async fn login_begin(
        self: &Arc<Self>,
        id: &str,
        attempt: u64,
        prepared: Prepared,
        auth_key: Secret,
    ) -> Result<String, NetCode> {
        let actor = self.actor(id)?;
        let caller = self.caller(&actor, None)?;
        let mut reviews = 0;
        loop {
            let (config, lineage) = self.catalog.read(id).await?.ok_or(NetCode::RouteChanged)?;
            moke_domain::network::machine::check_prepared(&prepared, &config.prepared())?;
            let (tx, mut rx) = mpsc::unbounded_channel();
            actor
                .post(Op::Login(login::LoginOp {
                    work: caller.work.clone(),
                    attempt,
                    prepared: prepared.clone(),
                    auth_key: auth_key.clone(),
                    config,
                    lineage,
                    reply: tx,
                }))
                .map_err(|_| NetCode::Busy)?;

            loop {
                let next = rx.recv().await;
                #[cfg(test)]
                if matches!(next, None | Some(login::LoginReply::Done(_))) {
                    caller.assert_answered();
                }
                match next.ok_or(NetCode::Cancelled)? {
                    login::LoginReply::Retry => {
                        reviews += 1;
                        if reviews > REVIEWS {
                            return Err(NetCode::Busy);
                        }
                        break;
                    }
                    login::LoginReply::Reclaim => {
                        reap::reclaim(self, id).await;
                        let _ = actor.now.send(Now::LoginReviewed {
                            attempt,
                            fresh: Ok(lineage),
                        });
                    }
                    login::LoginReply::Review => {
                        reviews += 1;
                        let fresh = match self.catalog.read(id).await {
                            Ok(Some((config, lineage))) if reviews <= REVIEWS => {
                                moke_domain::network::machine::check_prepared(
                                    &prepared,
                                    &config.prepared(),
                                )
                                .map(|_| lineage)
                            }
                            Ok(Some(_)) => Err(NetCode::Busy),
                            Ok(None) => Err(NetCode::RouteChanged),
                            Err(code) => Err(code),
                        };
                        let _ = actor.now.send(Now::LoginReviewed { attempt, fresh });
                    }
                    login::LoginReply::Done(result) => return result,
                }
            }
        }
    }

    async fn retire(self: &Arc<Self>, id: &str, revocation: Revocation) -> Retired {
        let Ok(actor) = self.actor(id) else {
            return Retired::Unfinished;
        };
        let Ok(slot) = actor.control_slots.clone().try_acquire_owned() else {
            actor.overflow(revocation);
            return Retired::Unfinished;
        };
        let (tx, rx) = oneshot::channel();
        let _ = actor.now.send(Now::Retire {
            _slot: slot,
            revocation,
            reply: tx,
        });
        rx.await.unwrap_or(Retired::Unfinished)
    }

    /// Runs a use of the network: admission, start, readiness, the call and
    /// its delivery, reviewing the route whenever its lineage moved.
    async fn using(
        self: &Arc<Self>,
        what: Use,
        holder: Option<Holder>,
        grant: Grant,
        review: &mut dyn Review,
    ) -> Result<UseReply, NetCode> {
        let actor = self.actor(&grant.network)?;
        let caller = self.caller(&actor, holder.as_ref().map(|h| h.root))?;
        let op = caller.work.id;
        let mut grant = grant;
        let mut reviews = 0;
        let mut reclaimed = false;
        let stale = async |grant: &mut Grant, review: &mut dyn Review, reviews: &mut u32| {
            *reviews += 1;
            if *reviews > REVIEWS {
                return Err(NetCode::Busy);
            }
            let fresh = review.review().await?;
            if !fresh.same(grant) {
                return Err(NetCode::RouteChanged);
            }
            grant.lineage = fresh.lineage;
            Ok(())
        };
        'submit: loop {
            let Some((config, lineage)) = self.catalog.read(&grant.network).await? else {
                return Err(NetCode::RouteChanged);
            };
            if lineage != grant.lineage || !config.grants(&grant) {
                stale(&mut grant, review, &mut reviews).await?;
                continue;
            }
            let (tx, mut rx) = mpsc::unbounded_channel();
            actor
                .post(Op::Use(UseOp {
                    work: caller.work.clone(),
                    op,
                    what: what.clone(),
                    grant: grant.clone(),
                    config,
                    holder: holder.clone(),
                    reply: tx,
                }))
                .map_err(|_| NetCode::Busy)?;
            while let Some(reply) = rx.recv().await {
                #[cfg(test)]
                if !matches!(
                    reply,
                    UseReply::Stale | UseReply::Limit | UseReply::Review { .. }
                ) {
                    caller.assert_answered();
                }
                match reply {
                    UseReply::Stale => {
                        stale(&mut grant, review, &mut reviews).await?;
                        continue 'submit;
                    }
                    UseReply::Limit => {
                        if reclaimed {
                            return Err(NetCode::Busy);
                        }
                        reclaimed = true;
                        reap::reclaim(self, &grant.network).await;
                        continue 'submit;
                    }
                    UseReply::Review { round } => {
                        // A successful open stays with its executor. Spend the
                        // same review budget as admission and never reopen it.
                        stale(&mut grant, review, &mut reviews).await?;
                        let _ = actor.now.send(Now::Reviewed {
                            op,
                            round,
                            grant: grant.clone(),
                        });
                    }
                    UseReply::Failed(code) => return Err(code),
                    done => {
                        return Ok(done);
                    }
                }
            }
            #[cfg(test)]
            caller.assert_answered();
            return Err(NetCode::Cancelled);
        }
    }
}

/// Dropping a waiting future publishes one fact. Only the executor can
/// withdraw work or act on a lease that has not yet been handed off.
struct Caller {
    work: Arc<Work>,
    to: mpsc::UnboundedSender<Now>,
}

impl Runtime {
    fn caller(&self, actor: &ActorRef, root: Option<OperationId>) -> Result<Caller, NetCode> {
        let permit = actor
            .slots
            .clone()
            .try_acquire_owned()
            .map_err(|_| NetCode::Busy)?;
        Ok(Caller {
            work: Arc::new(Work {
                id: self.op.fetch_add(1, Ordering::Relaxed),
                root,
                cancelled: AtomicBool::new(false),
                generation: Default::default(),
                ready_until: Default::default(),
                #[cfg(test)]
                terminals: Default::default(),
                _permit: permit,
            }),
            to: actor.now.clone(),
        })
    }
}
#[cfg(test)]
impl Caller {
    fn assert_answered(&self) {
        if !self.to.is_closed() {
            assert_eq!(
                self.work.terminals.load(Ordering::SeqCst),
                1,
                "missing answer for {}",
                self.work.id
            );
        }
    }
}

impl Drop for Caller {
    fn drop(&mut self) {
        self.work.cancelled.store(true, Ordering::SeqCst);
        let _ = self.to.send(Now::Left { op: self.work.id });
    }
}

/// Network and instance IDs the bridge accepts and that name a file safely.
pub fn valid_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 64
        && id.bytes().any(|b| b != b'.')
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
}

#[cfg(test)]
mod tests;
