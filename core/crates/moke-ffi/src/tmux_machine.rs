// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{tmux_machine::*, *};

#[uniffi::remote(Enum)]
pub enum TmuxCapability {
    Supported,
    Unsupported,
    Failure,
}

#[uniffi::remote(Record)]
pub struct TmuxReady {
    pub nonce: Option<String>,
    pub require_owner: bool,
    pub capability: Option<TmuxCapability>,
}

#[uniffi::remote(Record)]
pub struct TmuxRegistration {
    pub scope: TmuxScope,
    pub host_id: String,
    pub network_id: Option<String>,
    pub intent: TmuxIntent,
    pub ready: Option<TmuxReady>,
    pub ticket: u64,
    pub persistent: bool,
    pub uses_mosh: bool,
    pub ssh_fallback: bool,
}

#[uniffi::remote(Enum)]
pub enum TmuxPhase {
    Idle,
    Checking,
    Ready,
    NotInstalled,
    Error,
}

#[uniffi::remote(Enum)]
pub enum TmuxUnknownReason {
    Unavailable,
    Unsupported,
    Ambiguous,
    TargetChanged,
    ReconnectRequired,
}

#[uniffi::remote(Enum)]
pub enum TmuxRememberFailure {
    Unreadable,
    Encryption,
    Invalid,
    Io,
}

#[uniffi::remote(Enum)]
pub enum TmuxProblem {
    ConnectionEnded,
    ProbeUnavailable,
    InvalidResponse,
    IdentityUnknown,
    TargetChanged,
    ObjectChanged,
    ActionFailed,
    ResultUnknown,
    NameExists,
    NotInstalled,
    RemoteEnded,
    PlatformUnsupported,
    OwnerUnavailable,
    RememberUnreadable,
    RememberEncryption,
    RememberInvalid,
    RememberIo,
}

#[uniffi::remote(Record)]
pub struct TmuxPaneSample {
    pub binding: TmuxBinding,
    pub generation: i64,
    pub pane: TmuxWirePane,
}

#[uniffi::remote(Record)]
pub struct TmuxView {
    pub scope: TmuxScope,
    pub phase: TmuxPhase,
    pub presence: SessionTmuxPresence,
    pub reason: Option<TmuxUnknownReason>,
    pub problem: Option<TmuxProblem>,
    pub snapshot: Option<TmuxSnapshot>,
    pub last_binding: Option<TmuxBinding>,
    pub pane: Option<TmuxPaneSample>,
    pub busy: bool,
    pub refreshing: bool,
    pub restore_missing: bool,
    pub target_changed: bool,
    pub can_open: bool,
    pub can_manage: bool,
    pub can_create: bool,
}

#[uniffi::remote(Record)]
pub struct TmuxStep {
    pub scope: TmuxScope,
    pub op_id: u64,
    pub step_id: u64,
}

#[uniffi::remote(Enum)]
pub enum TmuxAction {
    Refresh,
    FreshPane,
    Validate {
        selection: TmuxSelection,
        require_current: bool,
    },
    Rename {
        selection: TmuxSelection,
        name: String,
    },
    Detach {
        selection: TmuxSelection,
    },
    Kill {
        selection: TmuxSelection,
    },
    EndCurrent {
        selection: TmuxSelection,
    },
    Select {
        selection: TmuxSelection,
        take_over: bool,
    },
    Create {
        name: String,
    },
    Track {
        enabled: bool,
    },
}

#[uniffi::remote(Record)]
pub struct TmuxRoute {
    pub stamp: String,
    pub epoch: i64,
}

#[uniffi::remote(Enum)]
pub enum TmuxInput {
    Register {
        connection: TmuxRegistration,
    },
    Ready {
        scope: TmuxScope,
        ready: TmuxReady,
    },
    SessionOrder {
        ids: Vec<String>,
    },
    Issue {
        host_id: String,
    },
    Request {
        scope: TmuxScope,
        action: TmuxAction,
    },
    Visibility {
        scope: TmuxScope,
        visible: bool,
        panel: bool,
        close_unknown: bool,
    },
    Tick {
        now_ns: u64,
    },
    RouteChanged {
        scope: TmuxScope,
        stamp: Option<String>,
        epoch: i64,
    },
    NetworkInvalidated {
        network_id: String,
        before_epoch: Option<i64>,
    },
    /// Always claim each Reuse, OpenTemp and OpenSession step, even when
    /// route lookup fails. Supply None in that case so the step can settle.
    /// Creation also requires the just-resolved saved route.
    /// Observation and management use the original transport instead.
    Claim {
        step: TmuxStep,
        route: Option<TmuxRoute>,
    },
    TempOpened {
        step: TmuxStep,
        connection: Option<TmuxRegistration>,
    },
    Opened {
        step: TmuxStep,
        connection_id: Option<String>,
    },
    Remembered {
        step: TmuxStep,
        failure: Option<TmuxRememberFailure>,
    },
    Cancelled {
        scope: TmuxScope,
        op_id: u64,
        waiter_only: bool,
    },
    Eof {
        scope: TmuxScope,
    },
    Close {
        scope: TmuxScope,
    },
}

#[uniffi::remote(Enum)]
pub enum TmuxMutation {
    Create {
        name: String,
        socket: String,
        server: Option<TmuxWireServer>,
    },
    Rename {
        target: TmuxSessionRef,
        name: String,
    },
    Detach {
        target: TmuxSessionRef,
    },
    Kill {
        target: TmuxSessionRef,
    },
    Scroll {
        binding: TmuxBinding,
    },
}

#[uniffi::remote(Record)]
pub struct TmuxReadPlan {
    pub request_id: String,
    pub ready: TmuxReady,
    pub socket: Option<String>,
    pub previous: Option<TmuxWireServer>,
    pub generation: i64,
    pub epoch: u64,
}

#[uniffi::remote(Record)]
pub struct TmuxWritePlan {
    pub ready: TmuxReady,
    pub peer: String,
    pub mutation: TmuxMutation,
}

#[uniffi::remote(Record)]
pub struct TmuxRemember {
    pub step: TmuxStep,
    pub host_id: String,
    pub ticket: u64,
    pub target: TmuxSessionRef,
    pub binding: Option<TmuxBinding>,
    pub previous_name: Option<String>,
}

#[uniffi::remote(Record)]
pub struct TmuxRememberCheck {
    pub step: TmuxStep,
    pub host_id: String,
    pub route_stamp: String,
    pub network_epoch: i64,
    pub persistent: bool,
    pub saved_stamp: String,
    pub saved_name: String,
}

#[uniffi::remote(Enum)]
pub enum TmuxOutcome {
    Refreshed { state: TmuxView },
    Pane { sample: Option<TmuxPaneSample> },
    Success { value: bool },
    Session { connection_id: Option<String> },
    Tracked { binding: Option<TmuxBinding> },
    Rejected,
}

#[uniffi::remote(Enum)]
pub enum TmuxEffect {
    PanePublished {
        seq: u64,
        scope: TmuxScope,
        sample: Option<TmuxPaneSample>,
    },
    Published {
        seq: u64,
        state: TmuxView,
    },
    Observe {
        step: TmuxStep,
        plan: TmuxReadPlan,
        selection: Option<TmuxSelection>,
        require_current: bool,
    },
    Operate {
        step: TmuxStep,
        plan: TmuxWritePlan,
    },
    Validated {
        step: TmuxStep,
        valid: bool,
    },
    Broadcast {
        scope: TmuxScope,
        target: TmuxSessionRef,
        name: String,
    },
    OpenTemp {
        step: TmuxStep,
        columns: u32,
        rows: u32,
        ssh_fallback: bool,
    },
    /// Check the saved source route locally before transferring the ticket.
    Reuse {
        step: TmuxStep,
        source: TmuxScope,
    },
    OpenSession {
        step: TmuxStep,
        target: TmuxSessionRef,
        ticket: u64,
        take_over: bool,
        ssh_fallback: bool,
    },
    CloseSession {
        scope: TmuxScope,
    },
    DisposeTemp {
        scope: TmuxScope,
    },
    RememberPrepare {
        evidence: TmuxRemember,
    },
    Schedule {
        at_ns: u64,
    },
    Done {
        op_id: u64,
        outcome: TmuxOutcome,
    },
}
