// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The calls the network runtime makes into the network bridge and the
//! local identity files, and how each one ends. Every call is a permission
//! request on the network root: the host answers it exactly once, and the
//! ledger reports how it ended through the call's settlement channel.

use moke_domain::network::codes::{NetCode, NetError};
use moke_domain::network::due::{Channel, Settlement, Verdict};
use std::fmt;
use std::time::Duration;
use tokio::sync::mpsc;
use zeroize::Zeroizing;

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
}

impl NetCall {
    /// Returns never wait behind other calls; file actions have their own lane.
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
            | RetireWrite { .. }
            | RetireClear { .. } => Channel::File,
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

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum NetReply {
    Done,
    /// Bridge output passed back unchanged, for the core to parse.
    Json(String),
    Url(String),
    Count(u32),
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
}

/// What the host answered: a reply, or the generic failure that carries no
/// result and is never followed by another answer.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum NetAnswer {
    Reply(NetReply),
    Failed,
}

/// The ledger's messages on a call's settlement channel. `Undelivered` and
/// `Answer` are final; after `Overdue` exactly one `Answer` still follows.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Settle {
    Undelivered,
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
    /// The settlement the responsibility rules see. A success needs the
    /// delivery verdict, which only the opening call's caller can give.
    pub fn settlement(&self, verdict: Verdict) -> Settlement {
        match self {
            Self::Undelivered | Self::Answer(NetAnswer::Reply(NetReply::NotExecuted)) => {
                Settlement::NotExecuted
            }
            Self::Overdue => Settlement::Overdue,
            Self::Answer(NetAnswer::Failed) => Settlement::Failed,
            Self::Answer(NetAnswer::Reply(NetReply::Error { raw })) => {
                Settlement::Error(error_code(raw))
            }
            Self::Answer(NetAnswer::Reply(_)) => Settlement::Done(verdict),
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
/// network root through the ledger; tests use a fake. `submit` registers
/// the call under the responsibility record `due` before it can be answered
/// and returns its request number; every later message for it arrives on
/// `settle`.
pub trait NetBridge: Send + Sync + 'static {
    fn submit(
        &self,
        due: u64,
        call: NetCall,
        settle: mpsc::UnboundedSender<Settled>,
    ) -> Result<u64, Refused>;
}
