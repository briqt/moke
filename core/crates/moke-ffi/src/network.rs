// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Network forms, and the network runtime's calls into the network bridge
//! as they cross the boundary.

use moke_domain::network::{names, url};
use moke_kernel::network::bridge::{NetCall, NetReply, Secret};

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
}
