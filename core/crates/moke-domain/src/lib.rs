// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

mod attachment;
mod extra_keys;
mod host_form;
mod host_trust;
mod identity;
mod lists;
pub mod network;
mod preview;
mod remote_entry;
mod route;
mod session_title;
pub mod store;
mod tmux_identity;
pub mod tmux_machine;
pub mod tmux_plan;
mod tmux_probe;
mod tmux_wire;
mod transfer_plan;

pub use attachment::*;
pub use extra_keys::*;
pub use host_form::*;
pub use host_trust::*;
pub use identity::*;
pub use lists::*;
pub use preview::*;
pub use remote_entry::*;
pub use route::*;
pub use session_title::*;
pub use tmux_identity::*;
pub use tmux_probe::*;
pub use tmux_wire::*;
pub use transfer_plan::*;

// The persisted identifiers use Char.isWhitespace (including non-breaking spaces).
fn whitespace(c: char) -> bool {
    (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)
}

fn blank(s: &str) -> bool {
    s.chars().all(whitespace)
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RouteEndpoint {
    pub address: String,
    pub port: i32,
    pub username: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RouteAuth {
    Password,
    Key { id: String, inline_available: bool },
    TailscaleSsh,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RouteHost {
    pub id: String,
    pub endpoint: RouteEndpoint,
    pub telnet: bool,
    pub use_mosh: bool,
    pub auth: RouteAuth,
    pub jump_id: String,
    pub network_id: String,
}

// Raw URI components retain the existing parser's authority and escape semantics.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RouteUriParts {
    pub scheme: String,
    pub host: String,
    pub port: i32,
    pub path: String,
    pub query: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RouteNetworkConfig {
    InvalidControl,
    Proxy {
        proxy_type: String,
        host: String,
        port: i32,
    },
    Tailscale {
        control_url: String,
        parts: Option<RouteUriParts>,
    },
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RouteNetwork {
    pub id: String,
    pub revision: i32,
    pub config: RouteNetworkConfig,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RouteKey {
    pub id: String,
    pub available: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CatalogState {
    Ready,
    Loading,
    Unreadable,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RouteCatalogKind {
    Hosts,
    Networks,
    Keys,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MissingReference {
    Host,
    JumpHost,
    JumpChain,
    Network,
    Key,
    JumpKey,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct EffectiveTarget {
    pub host: RouteHost,
    pub jump: Option<RouteHost>,
    pub network: Option<RouteNetwork>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
#[allow(clippy::large_enum_variant)] // This value is also returned by value across the bindings.
pub enum RouteDecision {
    InvalidNetwork {
        id: String,
    },
    Ready {
        target: EffectiveTarget,
    },
    Loading,
    Unreadable {
        catalog: RouteCatalogKind,
    },
    Missing {
        kind: MissingReference,
        target_host_id: Option<String>,
    },
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TransferDestination {
    pub endpoint: RouteEndpoint,
    pub jump: Option<RouteEndpoint>,
    pub network_id: Option<String>,
    pub network_kind: Option<String>,
    pub network_revision: Option<i32>,
    pub proxy_type: Option<String>,
    pub proxy_host: Option<String>,
    pub proxy_port: Option<i32>,
    pub control_url: Option<String>,
}
