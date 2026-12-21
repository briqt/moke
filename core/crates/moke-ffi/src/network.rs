// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Network forms, and the network runtime's calls into the network bridge
//! as they cross the boundary.

use moke_domain::network::{names, url};
use moke_kernel::network::bridge::{NetCall, NetReply, RelayAuth, Secret};

uniffi::custom_type!(RelayAuth, Vec<u8>, {remote,
    lower: |v| v.expose().to_vec(),
    try_lift: |bytes| Ok(RelayAuth::new(bytes)),
});

/// Whether a network form accepts this control server address.
#[uniffi::export]
pub fn form_control_url(text: String) -> bool {
    url::valid(&text)
}

/// The device name a tailnet node registers with when none was entered.
#[uniffi::export]
pub fn generated_device_name(model: String) -> String {
    names::default_device_name(&model)
}

uniffi::custom_type!(Secret, String, {remote,
    lower: |v| v.expose().to_owned(),
    try_lift: |s| Ok(Secret::new(s)),
});

#[uniffi::remote(Enum)]
pub enum NetCall {
    StartNode {
        instance: String,
        network: String,
        control: String,
        hostname: String,
        auth_key: Secret,
    },
    StartProxy {
        instance: String,
        kind: String,
        host: String,
        port: u16,
        username: Secret,
        password: Secret,
        ca: String,
    },
    Stop {
        instance: String,
    },
    Logout {
        instance: String,
    },
    LoginUrl {
        instance: String,
    },
    Status {
        instance: String,
    },
    Peers {
        instance: String,
    },
    Resolve {
        instance: String,
        target: String,
    },
    Leases {
        instance: String,
    },
    SweepTickets,
    DialError {
        username: String,
    },
    OpenDial {
        instance: String,
        file_root: Option<u64>,
    },
    OpenRelay {
        relay: String,
        instance: String,
        target: String,
    },
    StartRelay {
        relay: String,
        port: u16,
        key: Secret,
    },
    CancelDial {
        username: String,
    },
    CloseRelay {
        relay: String,
    },
    MarkerRead {
        network: String,
    },
    MarkerWrite {
        network: String,
    },
    MarkerClear {
        network: String,
    },
    StateExists {
        network: String,
    },
    StateDelete {
        network: String,
    },
    RetireList,
    RetireWrite {
        network: String,
    },
    RetireClear {
        network: String,
    },
    Evicted {
        network: String,
        epoch: u64,
    },
    IdentityList,
    StartLocalRelay {
        relay: String,
        port: u16,
        auth: RelayAuth,
    },
    RefreshLocalRelay {
        relay: String,
        backend: u64,
        request: u64,
    },
}

#[uniffi::remote(Enum)]
pub enum NetReply {
    Done,
    Json(String),
    Text(String),
    Count(u32),
    Port(u16),
    Exists(bool),
    Ids(Vec<String>),
    Dial {
        host: String,
        port: u16,
        username: String,
        password: Secret,
    },
    Error {
        raw: String,
    },
    NotExecuted,
    Backend(u64),
}

use crate::Kernel;
use moke_domain::network::devices::Device;
use moke_domain::network::machine::{Completion, Marker, NodeState, Prepared};
use moke_kernel::control::{Admission, OperationId};
use moke_kernel::network::Live;

/// Facts about this device that network identities use.
#[derive(uniffi::Record)]
pub struct NetworkFacts {
    /// The device model, for generated device names.
    pub model: String,
}

/// The identity a storage step prepared for a login.
#[derive(uniffi::Record)]
pub struct NetworkPrepared {
    pub network: String,
    pub revision: i32,
    pub epoch: u64,
    pub tailnet: bool,
    pub control: String,
    pub invalid_control: bool,
}

impl From<NetworkPrepared> for Prepared {
    fn from(p: NetworkPrepared) -> Self {
        Self {
            network: p.network,
            revision: p.revision,
            epoch: p.epoch,
            tailnet: p.tailnet,
            control: p.control,
            invalid_control: p.invalid_control,
        }
    }
}

impl From<Prepared> for NetworkPrepared {
    fn from(p: Prepared) -> Self {
        Self {
            network: p.network,
            revision: p.revision,
            epoch: p.epoch,
            tailnet: p.tailnet,
            control: p.control,
            invalid_control: p.invalid_control,
        }
    }
}

#[derive(uniffi::Enum)]
pub enum LoginMarker {
    Unread,
    Absent,
    Present,
}

#[derive(uniffi::Enum)]
pub enum NodeStateKind {
    NoState,
    Starting,
    NeedsLogin,
    NeedsMachineAuth,
    Running,
    Other,
}

/// A login attempt that a sample of its own node completed.
#[derive(uniffi::Record)]
pub struct NetworkCompletion {
    pub attempt: u64,
    pub prepared: NetworkPrepared,
}

/// A network as it is now.
#[derive(uniffi::Record)]
pub struct NetworkSnapshot {
    pub network: String,
    pub running: bool,
    pub marker: LoginMarker,
    pub expired: bool,
    pub leases: u32,
    pub proxies: std::collections::HashMap<i32, u32>,
    pub state: Option<NodeStateKind>,
    pub control: Option<String>,
    pub ips: Vec<String>,
    pub login_name: String,
    pub tailnet: String,
    pub ever_logged_in: bool,
    pub fault: bool,
    pub retiring: bool,
    pub completed: Option<NetworkCompletion>,
}

impl From<Live> for NetworkSnapshot {
    fn from(l: Live) -> Self {
        Self {
            network: l.network,
            running: l.running,
            marker: match l.marker {
                Marker::Unread => LoginMarker::Unread,
                Marker::Absent => LoginMarker::Absent,
                Marker::Present => LoginMarker::Present,
            },
            expired: l.expired,
            leases: l.leases,
            proxies: l.proxies,
            control: l.control,
            ips: l.details.ips,
            login_name: l.details.login_name,
            tailnet: l.details.tailnet,
            ever_logged_in: l.details.ever_logged_in,
            state: l.state.map(|s| match s {
                NodeState::NoState => NodeStateKind::NoState,
                NodeState::Starting => NodeStateKind::Starting,
                NodeState::NeedsLogin => NodeStateKind::NeedsLogin,
                NodeState::NeedsMachineAuth => NodeStateKind::NeedsMachineAuth,
                NodeState::Running => NodeStateKind::Running,
                NodeState::Other => NodeStateKind::Other,
            }),
            fault: l.fault,
            retiring: l.retiring,
            completed: l
                .completed
                .map(|Completion { attempt, prepared }| NetworkCompletion {
                    attempt,
                    prepared: prepared.into(),
                }),
        }
    }
}

/// A device a tailnet node sees.
#[derive(uniffi::Record)]
pub struct NetworkPeer {
    pub id: String,
    pub name: String,
    pub address: String,
    pub hostname: String,
    pub dns_name: String,
    pub ips: Vec<String>,
    pub os: String,
    pub online: bool,
    pub tailscale_ssh: bool,
}

impl From<Device> for NetworkPeer {
    fn from(d: Device) -> Self {
        Self {
            name: d.name().to_owned(),
            address: d.address().to_owned(),
            id: d.id,
            hostname: d.hostname,
            dns_name: d.dns_name,
            ips: d.ips,
            os: d.os,
            online: d.online,
            tailscale_ssh: d.tailscale_ssh,
        }
    }
}

/// A network operation failed with a stable code.
#[derive(Debug, uniffi::Error)]
pub enum NetworkFailure {
    Failed { code: String },
}

impl std::fmt::Display for NetworkFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let Self::Failed { code } = self;
        f.write_str(code)
    }
}

impl std::error::Error for NetworkFailure {}

fn failed(code: moke_domain::network::codes::NetCode) -> NetworkFailure {
    NetworkFailure::Failed {
        code: code.as_str().to_owned(),
    }
}

fn network() -> &'static moke_kernel::network::Network {
    &crate::runtime::kernel().network
}

#[uniffi::export]
impl Kernel {
    /// Binds the network runtime to `root`. Returns at once; call it after
    /// the control reader started.
    pub async fn network_open(&self, root: OperationId, facts: NetworkFacts) -> Admission {
        let Some(catalog) = crate::runtime::kernel().store.network_catalog(&self.0) else {
            return Admission::Invalid;
        };
        network().open_on(&self.0, root, facts.model, catalog)
    }
    /// Stops admissions from outside; retirements go on.
    pub async fn network_seal(&self, root: OperationId) -> bool {
        network().seal(root)
    }
    /// True once every record settled and every instance stopped; may be
    /// called again while false.
    pub async fn network_finish(&self, root: OperationId) -> bool {
        network().finish(root).await
    }
    /// The network paths changed.
    pub async fn network_path_changed(&self) {
        network().path_changed()
    }
    /// Waits for the recovery round after a resume to check these networks.
    pub async fn network_resumed(&self, ids: Vec<String>) -> Vec<bool> {
        network().resumed(ids).await
    }
    /// Wait for the pending recovery check of this network on this binding.
    pub async fn network_wait_verified(&self, root: OperationId, id: String) -> bool {
        network().wait_verified(root, &id).await
    }
    /// Each network as it is now; `refresh` reads unread login markers and
    /// samples running nodes first.
    pub async fn network_live(&self, ids: Vec<String>, refresh: bool) -> Vec<NetworkSnapshot> {
        network()
            .live(ids, refresh)
            .await
            .into_iter()
            .map(Into::into)
            .collect()
    }
    /// The devices the tailnet node of `id` sees.
    pub async fn network_devices(
        &self,
        root: OperationId,
        id: String,
    ) -> Result<Vec<NetworkPeer>, NetworkFailure> {
        if !network().bound_to(root) {
            return Err(failed(moke_domain::network::codes::NetCode::Internal));
        }
        let devices = network().devices(&id).await.map_err(failed)?;
        Ok(devices.into_iter().map(Into::into).collect())
    }
    /// Starts login attempt `attempt` for the identity `prepared`; the URL
    /// to open, empty when there is none.
    pub async fn network_login_begin(
        &self,
        id: String,
        attempt: u64,
        prepared: NetworkPrepared,
        auth_key: Secret,
    ) -> Result<String, NetworkFailure> {
        network()
            .login_begin(&id, attempt, prepared.into(), auth_key)
            .await
            .map_err(failed)
    }
    /// Ends login attempt `attempt` and every earlier one.
    pub async fn network_login_end(&self, id: String, attempt: u64) {
        network().login_end(&id, attempt)
    }
}
