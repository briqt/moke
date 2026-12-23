// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The calls the network runtime makes into the network bridge and the
//! local identity files, and how each one ends. Every call is a permission
//! request on the network root: the host answers it exactly once, and the
//! ledger reports how it ended through the call's settlement channel.

use moke_domain::network::codes::{NetCode, NetError};
use moke_domain::network::due::{Channel, Event, Settlement, Verdict};
use std::fmt;
use std::time::Duration;
use tokio::sync::mpsc;
use zeroize::Zeroizing;

/// Per-lease loopback material. Every delivery owns a fresh, erasable copy.
#[derive(Clone, PartialEq, Eq)]
pub struct RelayAuth(Zeroizing<Vec<u8>>);
impl RelayAuth {
    pub fn new(bytes: Vec<u8>) -> Self {
        Self(Zeroizing::new(bytes))
    }
    pub fn expose(&self) -> &[u8] {
        &self.0
    }
}
impl fmt::Debug for RelayAuth {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("RelayAuth(..)")
    }
}

/// A credential: wiped on drop, never printed.
#[derive(Clone, Default, PartialEq, Eq)]
pub struct Secret(Zeroizing<String>);

impl Secret {
    pub fn new(value: impl Into<String>) -> Self {
        Self(Zeroizing::new(value.into()))
    }

    pub fn expose(&self) -> &str {
        &self.0
    }
}

impl fmt::Debug for Secret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Secret(..)")
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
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
        /// The client sends nothing before the backend was replaced.
        needed: bool,
    },
}

/// Successful payload expected for one submission. Keep no copy of the call.
#[derive(Clone, Copy)]
pub(crate) enum Expected {
    Done,
    Json,
    Text,
    Count,
    Backend,
    Exists,
    Dial,
    Port,
    Ids,
}

impl Expected {
    pub(crate) fn for_call(call: &NetCall) -> Self {
        use NetCall::*;
        match call {
            Status { .. } | Peers { .. } => Self::Json,
            LoginUrl { .. } | Resolve { .. } | DialError { .. } => Self::Text,
            Leases { .. } => Self::Count,
            RefreshLocalRelay { .. } => Self::Backend,
            StartLocalRelay { .. } => Self::Done,
            OpenDial { .. } => Self::Dial,
            OpenRelay { .. } => Self::Port,
            MarkerRead { .. } | StateExists { .. } => Self::Exists,
            RetireList | IdentityList => Self::Ids,
            StartNode { .. }
            | StartProxy { .. }
            | Stop { .. }
            | Logout { .. }
            | SweepTickets
            | CancelDial { .. }
            | CloseRelay { .. }
            | MarkerWrite { .. }
            | MarkerClear { .. }
            | StateDelete { .. }
            | RetireWrite { .. }
            | RetireClear { .. }
            | Evicted { .. } => Self::Done,
        }
    }

    pub(crate) fn accepts(self, reply: &NetReply) -> bool {
        matches!(
            (self, reply),
            (_, NetReply::Error { .. } | NetReply::NotExecuted)
                | (Self::Done, NetReply::Done)
                | (Self::Json, NetReply::Json(_))
                | (Self::Text, NetReply::Text(_))
                | (Self::Count, NetReply::Count(_))
                | (Self::Backend, NetReply::Backend(_))
                | (Self::Exists, NetReply::Exists(_))
                | (Self::Dial, NetReply::Dial { .. })
                | (Self::Port, NetReply::Port(_))
                | (Self::Ids, NetReply::Ids(_))
        )
    }
}

impl NetCall {
    /// Returns never wait behind other calls. File actions have their own
    /// lane, and so have refreshes, which may wait for long.
    pub fn channel(&self) -> Channel {
        use NetCall::*;
        match self {
            CancelDial { .. } | CloseRelay { .. } => Channel::Release,
            MarkerRead { .. }
            | MarkerWrite { .. }
            | MarkerClear { .. }
            | StateExists { .. }
            | StateDelete { .. }
            | RetireList
            | IdentityList
            | RetireWrite { .. }
            | RetireClear { .. } => Channel::File,
            RefreshLocalRelay { .. } => Channel::Refresh,
            _ => Channel::Normal,
        }
    }

    /// The deadline, suspend included.
    pub fn timeout(&self) -> Duration {
        Duration::from_secs(match self {
            Self::StartNode { .. } | Self::StartProxy { .. } | Self::Stop { .. } => 120,
            _ => 30,
        })
    }

    /// Start, stop and logout change what runs in the bridge; their result
    /// matters to the network even when nobody waits for it any more.
    pub fn lifecycle(&self) -> bool {
        matches!(
            self,
            Self::StartNode { .. }
                | Self::StartProxy { .. }
                | Self::Stop { .. }
                | Self::Logout { .. }
        )
    }
}

#[derive(Clone, PartialEq, Eq)]
pub enum NetReply {
    Done,
    /// Bridge output passed back unchanged, for the core to parse.
    Json(String),
    /// A login URL, a resolved address or a dial error, unchanged.
    Text(String),
    Count(u32),
    /// The local port of an opened relay.
    Port(u16),
    Exists(bool),
    Ids(Vec<String>),
    Dial {
        host: String,
        port: u16,
        username: String,
        password: Secret,
    },
    /// The bridge's error, unchanged.
    Error {
        raw: String,
    },
    /// The call never reached the bridge or the file system.
    NotExecuted,
    Backend(u64),
}

// A text may be a login page address, which is never printed.
impl fmt::Debug for NetReply {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Done => f.write_str("Done"),
            Self::Json(json) => f.debug_tuple("Json").field(json).finish(),
            Self::Text(_) => f.write_str("Text(..)"),
            Self::Count(n) => f.debug_tuple("Count").field(n).finish(),
            Self::Port(port) => f.debug_tuple("Port").field(port).finish(),
            Self::Exists(b) => f.debug_tuple("Exists").field(b).finish(),
            Self::Ids(ids) => f.debug_tuple("Ids").field(ids).finish(),
            Self::Dial { host, port, .. } => f
                .debug_struct("Dial")
                .field("host", host)
                .field("port", port)
                .finish_non_exhaustive(),
            Self::Error { raw } => f.debug_struct("Error").field("raw", raw).finish(),
            Self::NotExecuted => f.write_str("NotExecuted"),
            Self::Backend(n) => f.debug_tuple("Backend").field(n).finish(),
        }
    }
}

/// What the host answered: a reply, or the generic failure that carries no
/// result and is never followed by another answer.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum NetAnswer {
    Reply(NetReply),
    Failed,
}

/// The messages on a call's settlement channel, in order: `Admitted` or
/// `Refused` first; after `Admitted`, exactly one of `Undelivered` and
/// `Answer` ends the request, and `Overdue` may come before an `Answer`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Settle {
    /// The ledger admitted the call as request `serial`.
    Admitted,
    /// The call was not admitted: certainly not executed.
    Refused,
    /// The request closed before the host took it: certainly not executed.
    Undelivered,
    /// The deadline passed while the host held the request.
    Overdue,
    Answer(NetAnswer),
}

/// One settlement message for the responsibility record `due`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Settled {
    pub due: u64,
    pub serial: u64,
    pub settle: Settle,
}

impl Settle {
    /// How the request ended, for the responsibility rules. A success needs
    /// the delivery verdict, which only the opening call's caller can give.
    /// `None` for an admission.
    pub fn settlement(&self, verdict: Verdict) -> Option<Settlement> {
        Some(match self {
            Self::Admitted => return None,
            Self::Refused
            | Self::Undelivered
            | Self::Answer(NetAnswer::Reply(NetReply::NotExecuted)) => Settlement::NotExecuted,
            Self::Overdue => Settlement::Overdue,
            Self::Answer(NetAnswer::Failed) => Settlement::Failed,
            Self::Answer(NetAnswer::Reply(NetReply::Error { raw })) => {
                Settlement::Error(error_code(raw))
            }
            Self::Answer(NetAnswer::Reply(_)) => Settlement::Done(verdict),
        })
    }

    /// Whether this ends the request and frees its call slot.
    pub fn final_for_request(&self) -> bool {
        matches!(self, Self::Refused | Self::Undelivered | Self::Answer(_))
    }
}

impl Settled {
    /// The event this message is for the record it names. A refusal comes
    /// before any request number.
    pub fn event(&self, verdict: Verdict) -> Event {
        match self.settle.settlement(verdict) {
            None => Event::Sent(self.serial),
            Some(how) => Event::Settle {
                serial: (self.settle != Settle::Refused).then_some(self.serial),
                how,
            },
        }
    }
}

/// The code of a bridge error; anything unreadable is internal.
pub fn error_code(raw: &str) -> NetCode {
    NetError::parse(raw).code
}

/// Why a call was not sent.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refused {
    /// The request table is full or the root is closed: certainly not executed.
    NotExecuted,
}

/// The way into the bridge. Production sends permission requests on the
/// network root through the ledger; tests use a fake. `submit` hands the
/// call over under the responsibility record `due`, which exists before the
/// call can be answered; its admission and every later message about it
/// arrive on `settle`, in order. An error means it was certainly not sent.
pub trait NetBridge: Send + Sync + 'static {
    fn submit(
        &self,
        due: u64,
        call: NetCall,
        settle: mpsc::UnboundedSender<Settled>,
    ) -> Result<(), Refused>;
}
