// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The state of one network: identity generation, control binding, login
//! marker and expiry, retirement, the login hold and attempt watermarks,
//! fences, fault, and every instance that may run in Go. Pure: the executor
//! feeds it facts and settled calls and carries out what it decides.

use super::codes::NetCode;
use super::due::{Settlement, Verdict};
use super::retire::{Outcome, Retire, Stage as RetireStage, Step};
use super::url;
use std::time::Duration;

/// Readiness polling stops after this much runnable time.
pub const READY_BUDGET: Duration = Duration::from_secs(20);
/// A login hold lasts this long, suspend included.
pub const LOGIN_HOLD: Duration = Duration::from_secs(600);
/// An instance with no leases for this long, suspend included, is stopped.
pub const IDLE_STOP: Duration = Duration::from_secs(60);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NetKind {
    Tailnet,
    Proxy,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Marker {
    Unread,
    Absent,
    Present,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    /// A start call is unsettled.
    Starting,
    Running,
    /// A stop call is unsettled.
    Stopping,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Instance {
    pub id: String,
    pub generation: u64,
    pub phase: Phase,
    /// A logout call is unsettled.
    pub logout: bool,
    /// The latest lease count; `None` before a sample or after a failed one.
    pub leases: Option<u32>,
    pub busy_at: Duration,
    /// The configuration revision it was started with.
    pub revision: i32,
    /// The control server it was started with (tailnet).
    pub control: Option<String>,
}

impl Instance {
    /// A start, stop or logout of this instance is unsettled.
    pub fn unsettled(&self) -> bool {
        self.phase != Phase::Running || self.logout
    }
}

/// What the storage step that prepared a login wrote; checked again before
/// the login and before each irreversible step.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Prepared {
    pub network: String,
    pub revision: i32,
    pub epoch: u64,
    pub tailnet: bool,
    pub control: String,
    /// The stored control server is not a valid address.
    pub invalid_control: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Hold {
    pub attempt: u64,
    pub deadline: Duration,
    pub prepared: Prepared,
    /// The attempt has prepared its instance; only samples sent from now on
    /// may complete it.
    pub sampling: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Completion {
    pub attempt: u64,
    pub prepared: Prepared,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NodeState {
    NoState,
    Starting,
    NeedsLogin,
    NeedsMachineAuth,
    Running,
    Other,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NodeStatus {
    pub state: NodeState,
    /// The node's own expiry flag.
    pub self_expired: bool,
    /// Unix seconds; 0 when the key does not expire.
    pub key_expiry: i64,
    pub ever_logged_in: bool,
    /// The node reports an address, a login name or a tailnet name.
    pub identified: bool,
}

impl NodeStatus {
    /// Expired by its own flag or by a key expiry already past, as dialing judges it.
    pub fn expired(&self, now: i64) -> bool {
        self.self_expired || (self.key_expiry != 0 && self.key_expiry < now)
    }
}

/// A node status sample as the network bridge reports it: `{"state",
/// "ips", "tailnet", "loginName", "keyExpiry", "expired", "haveNodeKey",
/// "leases"}`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Sampled {
    pub status: NodeStatus,
    pub leases: u32,
}

/// `None` unless the sample is a JSON object.
pub fn parse_status(json: &str) -> Option<Sampled> {
    use serde_json::Value;
    let Ok(Value::Object(o)) = serde_json::from_str::<Value>(json) else {
        return None;
    };
    let text = |k: &str| o.get(k).and_then(Value::as_str).unwrap_or("");
    let flag = |k: &str| o.get(k).and_then(Value::as_bool).unwrap_or(false);
    let state = match text("state") {
        "NoState" => NodeState::NoState,
        "Starting" => NodeState::Starting,
        "NeedsLogin" => NodeState::NeedsLogin,
        "NeedsMachineAuth" => NodeState::NeedsMachineAuth,
        "Running" => NodeState::Running,
        _ => NodeState::Other,
    };
    let addresses = o
        .get("ips")
        .and_then(Value::as_array)
        .is_some_and(|a| !a.is_empty());
    Some(Sampled {
        status: NodeStatus {
            state,
            self_expired: flag("expired"),
            key_expiry: o.get("keyExpiry").and_then(Value::as_i64).unwrap_or(0),
            ever_logged_in: flag("haveNodeKey"),
            identified: addresses || !text("loginName").is_empty() || !text("tailnet").is_empty(),
        },
        leases: o
            .get("leases")
            .and_then(Value::as_u64)
            .map_or(0, |n| n.min(u32::MAX as u64) as u32),
    })
}

/// The facts an operation brings to the admission check.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Check<'a> {
    /// The retire directory has been listed since the network root opened.
    pub listed: bool,
    pub lineage: u64,
    /// The lineage of the view the operation's grant came from.
    pub grant: u64,
    /// The generation recorded when the operation was queued.
    pub generation: u64,
    pub control: Option<&'a str>,
    pub instance: Option<&'a str>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Gate {
    Pass,
    /// Only the route lineage moved: the caller reviews and comes back.
    Stale,
    Refuse(NetCode),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Ready {
    Pass,
    Wait,
    Fail(NetCode),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Sample {
    /// Sent for an earlier generation: ignored.
    Stale,
    Current,
    /// Current, running and not expired, with no marker written yet.
    WriteMarker,
}

/// How a start ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Start {
    Running,
    /// Not executed: nothing changed, it may be tried again.
    Rejected,
    /// Failed before any instance existed.
    NotCreated(NetCode),
    /// A proxy ID already exists in Go and is not ours: try once more with
    /// the next ID.
    Collision,
    /// The network's Go state is unknown.
    Fault,
    Unsettled,
}

/// How a logout ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LogoutEnd {
    Done,
    /// The bridge answered with an error: the control server was not told.
    Failed,
    Rejected,
    Unsettled,
    Fault,
}

/// How a stop ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stop {
    Stopped,
    Busy,
    Rejected,
    /// A proxy stop failed otherwise: the instance stays and is stopped again later.
    Kept,
    Fault,
    Unsettled,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum LoginStep {
    /// Starting or no state yet: sample again.
    Sample,
    /// Needs login: fetch the login URL once.
    FetchUrl,
    /// Running but expired: log out, read the state again, then fetch the URL.
    Relogin,
    /// Running and not expired: nothing to open.
    Done,
    /// Waiting for an administrator: nothing to open yet.
    AwaitApproval,
}

/// May a reclaim stop this instance to make room for another network?
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Candidate {
    pub hold: bool,
    pub waiters: bool,
    /// Queued or in-flight work for the network.
    pub work: bool,
    /// A lease count of zero from this reclaim's own sample.
    pub sampled_idle: bool,
    pub fault: bool,
    pub unsettled: bool,
}

impl Candidate {
    pub fn reclaimable(&self) -> bool {
        !self.hold
            && !self.waiters
            && !self.work
            && self.sampled_idle
            && !self.fault
            && !self.unsettled
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Machine {
    pub kind: NetKind,
    pub generation: u64,
    /// The control server the identity is bound to; kept across idle stops.
    pub control: Option<String>,
    pub marker: Marker,
    pub expired: bool,
    pub retire: Option<Retire>,
    pub hold: Option<Hold>,
    pub login_seen: u64,
    pub login_floor: u64,
    pub fence: u32,
    pub fault: bool,
    pub instances: Vec<Instance>,
    pub completed: Option<Completion>,
    /// A registration is stopping the old instance to replace the identity
    /// of this generation.
    pub switching: Option<u64>,
}

impl Machine {
    pub fn new(kind: NetKind) -> Self {
        Self {
            kind,
            generation: 0,
            control: None,
            marker: Marker::Unread,
            expired: false,
            retire: None,
            hold: None,
            login_seen: 0,
            login_floor: 0,
            fence: 0,
            fault: false,
            instances: Vec::new(),
            completed: None,
            switching: None,
        }
    }

    /// A tailnet whose retire marker an earlier process left behind.
    pub fn startup() -> Self {
        Self {
            marker: Marker::Absent,
            retire: Some(Retire::startup()),
            ..Self::new(NetKind::Tailnet)
        }
    }

    pub fn instance(&self, id: &str) -> Option<&Instance> {
        self.instances.iter().find(|i| i.id == id)
    }

    fn instance_mut(&mut self, id: &str) -> Option<&mut Instance> {
        self.instances.iter_mut().find(|i| i.id == id)
    }

    /// Checked in order where the operation starts its turn and where
    /// readiness lets it through; the first failing item decides.
    pub fn admit(&self, check: &Check) -> Gate {
        if let Some(code) = self.barrier(check) {
            return Gate::Refuse(code);
        }
        if check.lineage != check.grant {
            return Gate::Stale;
        }
        match self.binding(check) {
            Some(code) => Gate::Refuse(code),
            None => Gate::Pass,
        }
    }

    /// The same items where an opened resource is delivered: any failing
    /// item other than the lineage forbids delivery, so a stale route never
    /// hides one; a route review is asked for only when the lineage is all
    /// that failed.
    pub fn verdict(&self, check: &Check) -> Verdict {
        match self.barrier(check).or_else(|| self.binding(check)) {
            Some(code) => Verdict::Forbid(code),
            None if check.lineage != check.grant => Verdict::Review,
            None => Verdict::Deliver,
        }
    }

    // Items 1 to 4: startup cleanup, fault, fence, retirement.
    fn barrier(&self, check: &Check) -> Option<NetCode> {
        if !check.listed || self.retire.is_some_and(|r| r.startup) {
            return Some(NetCode::Busy);
        }
        if self.fault {
            return Some(NetCode::Internal);
        }
        (self.fence > 0 || self.retire.is_some()).then_some(NetCode::Busy)
    }

    // Items 6 to 8: generation, control binding, unsettled lifecycle call.
    fn binding(&self, check: &Check) -> Option<NetCode> {
        if check.generation != self.generation {
            return Some(NetCode::Cancelled);
        }
        let bound = self.control.as_deref();
        if self.kind == NetKind::Tailnet
            && check.control.is_some_and(|c| bound.is_some_and(|b| b != c))
        {
            return Some(NetCode::ControlChanged);
        }
        check
            .instance
            .and_then(|id| self.instance(id))
            .is_some_and(Instance::unsettled)
            .then_some(NetCode::Busy)
    }

    /// Revocation, the first step of retiring: later operations of the old
    /// generation are cancelled, the cached facts and the login hold go, and
    /// a retire record is made or the existing one, with its earlier
    /// generation, is kept.
    pub fn revoke(&mut self, local_only: bool) {
        let retired = self.generation;
        self.generation += 1;
        self.marker = Marker::Absent;
        self.expired = false;
        self.hold = None;
        self.login_floor = self.login_floor.max(self.login_seen);
        self.switching = None;
        match self.retire.as_mut() {
            Some(record) => record.merge(self.kind, local_only),
            None => self.retire = Some(Retire::new(self.kind, retired, local_only)),
        }
    }

    pub fn fence(&mut self, on: bool) {
        if on {
            self.fence += 1;
        } else {
            self.fence = self.fence.saturating_sub(1);
        }
    }

    /// A registration with a new key or control server replaces the identity
    /// of this generation, which it returns. The old instance is stopped
    /// first; without one the old files are retired at once.
    pub fn switch_begin(&mut self, attempt: u64) -> Result<u64, NetCode> {
        if !self.login_current(attempt) || self.retire.is_some() || self.switching.is_some() {
            return Err(NetCode::Cancelled);
        }
        let generation = self.generation;
        self.switching = Some(generation);
        if self.instances.is_empty() {
            self.switch_commit();
        }
        Ok(generation)
    }

    // Once the old instance is stopped its files are retired locally, even
    // if the login was cancelled meanwhile; a revocation that took over the
    // generation already retires them. The hold, whoever owns it, stays.
    fn switch_commit(&mut self) {
        let Some(retired) = self.switching.take() else {
            return;
        };
        if retired != self.generation || self.retire.is_some() || !self.instances.is_empty() {
            return;
        }
        self.generation += 1;
        self.marker = Marker::Absent;
        self.expired = false;
        self.retire = Some(Retire::new(self.kind, retired, true));
    }

    /// After the stop settled: whether the attempt goes on to start the new
    /// identity. A cancelled attempt does not, though the old files are retired.
    pub fn switch_finish(&self, attempt: u64, generation: u64) -> Result<(), NetCode> {
        if !self.login_current(attempt) {
            return Err(NetCode::Cancelled);
        }
        let retired = self
            .retire
            .is_some_and(|r| r.local_only && r.retired == generation);
        if self.switching.is_none() && self.generation == generation + 1 && retired {
            Ok(())
        } else {
            Err(NetCode::Busy)
        }
    }

    /// Plans the next retire call. Finishing removes the record and the
    /// control binding.
    pub fn retire_next(&mut self, drained: bool, state: Option<bool>) -> Option<Step> {
        let record = self.retire.as_mut()?;
        let step = record.next(self.kind, &self.instances, self.fault, drained, state);
        if let Step::Cleared { .. } = step {
            self.retire = None;
            self.control = None;
        }
        Some(step)
    }

    pub fn retire_apply(&mut self, outcome: Outcome) {
        if let Some(record) = self.retire.as_mut() {
            record.apply(outcome);
        }
    }

    /// Nothing to retire: no instance, no record, no node state or login
    /// marker on disk.
    pub fn absent(&self, state: bool, marker: bool) -> bool {
        self.instances.is_empty()
            && self.retire.is_none()
            && (self.kind == NetKind::Proxy || (!state && !marker))
    }

    pub fn start_sent(
        &mut self,
        id: &str,
        generation: u64,
        revision: i32,
        control: Option<&str>,
        now: Duration,
    ) {
        self.instances.push(Instance {
            id: id.into(),
            generation,
            phase: Phase::Starting,
            logout: false,
            leases: None,
            busy_at: now,
            revision,
            control: control.map(str::to_owned),
        });
    }

    /// R3's temporary start: the instance joins the stop set, at the retired
    /// generation, before the call is sent.
    pub fn temp_start_sent(
        &mut self,
        id: &str,
        revision: i32,
        control: Option<&str>,
        now: Duration,
    ) {
        let Some(record) = self.retire.as_mut() else {
            return;
        };
        record.temp = true;
        let retired = record.retired;
        self.start_sent(id, retired, revision, control, now);
    }

    /// A start that succeeds after its generation was revoked still runs and
    /// is registered, so retirement or idle reclaim stops it.
    pub fn start_settled(&mut self, id: &str, how: Settlement, retried: bool) -> Start {
        let result = classify_start(self.kind, how, retried);
        let current = self.generation;
        let unretired = self.retire.is_none();
        let Some(i) = self.instances.iter().position(|i| i.id == id) else {
            return result;
        };
        let temp = self.instances[i].phase == Phase::Starting
            && self.retire.as_mut().is_some_and(|r| {
                let temp = r.temp;
                r.temp &= result == Start::Unsettled;
                temp
            });
        match result {
            Start::Running => {
                let inst = &mut self.instances[i];
                inst.phase = Phase::Running;
                if self.kind == NetKind::Tailnet && inst.generation == current && unretired {
                    self.control = inst.control.clone();
                }
            }
            Start::Rejected | Start::NotCreated(_) | Start::Collision => {
                self.instances.remove(i);
                if temp && matches!(result, Start::NotCreated(_)) {
                    self.retire_apply(Outcome::TempStartFailed);
                }
            }
            Start::Fault => self.fault = true,
            Start::Unsettled => {}
        }
        result
    }

    pub fn stop_sent(&mut self, id: &str) {
        if let Some(i) = self.instance_mut(id) {
            i.phase = Phase::Stopping;
        }
    }

    /// Only a confirmed stop removes the instance.
    pub fn stop_settled(&mut self, id: &str, how: Settlement) -> Stop {
        let result = classify_stop(self.kind, how);
        let Some(i) = self.instances.iter().position(|i| i.id == id) else {
            return result;
        };
        match result {
            Stop::Stopped => {
                self.instances.remove(i);
                self.switch_commit();
            }
            Stop::Unsettled => {}
            other => {
                self.switching = None;
                self.instances[i].phase = Phase::Running;
                if other == Stop::Fault {
                    self.fault = true;
                }
                if other == Stop::Busy {
                    self.retire_apply(Outcome::StopBusy);
                }
            }
        }
        result
    }

    pub fn logout_sent(&mut self, id: &str) {
        if let Some(i) = self.instance_mut(id) {
            i.logout = true;
        }
    }

    /// A generic failure leaves the node's state unknown: the network
    /// faults and its retirement stops where it is. An explicit error is a
    /// failed logout and retirement goes on.
    pub fn logout_settled(&mut self, id: &str, how: Settlement) -> LogoutEnd {
        let result = classify_logout(how);
        if result == LogoutEnd::Unsettled {
            return result;
        }
        if let Some(i) = self.instance_mut(id) {
            i.logout = false;
        }
        let told = match result {
            LogoutEnd::Done => true,
            LogoutEnd::Failed => false,
            LogoutEnd::Fault => {
                self.fault = true;
                return result;
            }
            _ => return result,
        };
        if self.retire.is_some_and(|r| r.stage == RetireStage::Logout) {
            self.retire_apply(Outcome::LoggedOut(told));
        }
        result
    }

    /// The first read of the login marker. A stored marker binds the
    /// configured control server when nothing is bound yet.
    pub fn marker_read(&mut self, generation: u64, present: bool, control: &str) {
        if generation != self.generation || self.marker != Marker::Unread {
            return;
        }
        self.marker = if present {
            Marker::Present
        } else {
            Marker::Absent
        };
        if present && self.control.is_none() {
            self.control = Some(control.into());
        }
    }

    /// A status sample of the current instance.
    pub fn observe(&mut self, generation: u64, status: &NodeStatus, now: i64) -> Sample {
        if generation != self.generation {
            return Sample::Stale;
        }
        let expired = status.expired(now);
        match status.state {
            NodeState::Running if !expired => {
                self.expired = false;
                if self.marker != Marker::Present {
                    return Sample::WriteMarker;
                }
            }
            NodeState::Running => self.expired = true,
            NodeState::NeedsLogin if status.ever_logged_in => self.expired = true,
            _ => {}
        }
        Sample::Current
    }

    /// A marker write finished. `true`: the generation moved meanwhile, so
    /// the marker just written belongs to a revoked identity and is removed.
    pub fn marker_written(&mut self, generation: u64, ok: bool) -> bool {
        if generation != self.generation {
            return true;
        }
        if ok {
            self.marker = Marker::Present;
        }
        false
    }

    /// A dial failed; an expired login seen by the current identity is remembered.
    pub fn dial_failed(&mut self, generation: u64, code: NetCode) {
        if code == NetCode::LoginExpired && generation == self.generation {
            self.expired = true;
        }
    }

    pub fn hold_active(&self, now: Duration) -> bool {
        self.hold.as_ref().is_some_and(|h| h.deadline > now)
    }

    /// A number at or below either watermark is cancelled; otherwise it is
    /// accepted and installs the hold.
    pub fn login_begin(
        &mut self,
        attempt: u64,
        prepared: Prepared,
        now: Duration,
    ) -> Result<(), NetCode> {
        if attempt <= self.login_floor || attempt <= self.login_seen {
            return Err(NetCode::Cancelled);
        }
        self.login_seen = attempt;
        self.hold = Some(Hold {
            attempt,
            deadline: now + LOGIN_HOLD,
            prepared,
            sampling: false,
        });
        Ok(())
    }

    /// Raises the ended watermark; clears the hold only if it is this attempt's.
    pub fn login_end(&mut self, attempt: u64, now: Duration) {
        self.login_floor = self.login_floor.max(attempt);
        if self.hold.as_ref().is_some_and(|h| h.attempt == attempt) {
            self.hold = None;
            for i in &mut self.instances {
                i.busy_at = now;
            }
        }
    }

    /// The attempt still owns the hold and has not ended.
    pub fn login_current(&self, attempt: u64) -> bool {
        attempt > self.login_floor && self.hold.as_ref().is_some_and(|h| h.attempt == attempt)
    }

    /// The attempt has prepared its instance; samples sent after this may complete it.
    pub fn login_sampling(&mut self, attempt: u64) -> bool {
        let current = self.login_current(attempt);
        if let Some(h) = self.hold.as_mut().filter(|_| current) {
            h.sampling = true;
        }
        current
    }

    /// The attempt a status sample sent now may complete, if any.
    pub fn sample_ticket(&self) -> Option<u64> {
        self.hold
            .as_ref()
            .filter(|h| h.sampling && self.login_current(h.attempt))
            .map(|h| h.attempt)
    }

    /// A sample sent with `ticket` returned. It completes that attempt only
    /// if the hold is still the attempt's and the node runs unexpired.
    pub fn login_sampled(&mut self, ticket: Option<u64>, status: &NodeStatus, now: i64) -> bool {
        let Some(attempt) = ticket.filter(|a| self.login_current(*a)) else {
            return false;
        };
        if status.state != NodeState::Running || status.expired(now) {
            return false;
        }
        let prepared = self.hold.as_ref().unwrap().prepared.clone();
        self.completed = Some(Completion { attempt, prepared });
        true
    }

    /// A tailnet already bound to another control server needs an explicit
    /// switch.
    pub fn changes_control(&self, control: &str) -> bool {
        self.kind == NetKind::Tailnet && self.control.as_deref().is_some_and(|b| b != control)
    }

    pub fn sampled(&mut self, id: &str, leases: Option<u32>, now: Duration) {
        if let Some(i) = self.instance_mut(id) {
            i.leases = leases;
            if leases.is_some_and(|n| n > 0) {
                i.busy_at = now;
            }
        }
    }

    /// An operation used the instance.
    pub fn touch(&mut self, id: &str, now: Duration) {
        if let Some(i) = self.instance_mut(id) {
            i.busy_at = now;
        }
    }

    /// Whether the idle tick stops this instance: no fault, no hold in force,
    /// a verified lease count of zero, and either a minute without leases or
    /// a proxy configuration that has since changed. Retirement stops
    /// instances itself.
    pub fn idle(&self, id: &str, now: Duration, revision: i32) -> bool {
        let Some(i) = self.instance(id) else {
            return false;
        };
        if self.fault
            || self.retire.is_some()
            || i.unsettled()
            || self.hold_active(now)
            || i.leases != Some(0)
        {
            return false;
        }
        (self.kind == NetKind::Proxy && i.revision != revision)
            || now.saturating_sub(i.busy_at) >= IDLE_STOP
    }
}

/// Starts fail before any instance exists only with these codes; any other
/// tailnet failure leaves the node's state unknown.
pub fn classify_start(kind: NetKind, how: Settlement, retried: bool) -> Start {
    use NetCode::*;
    match how {
        Settlement::Done(_) => Start::Running,
        Settlement::NotExecuted => Start::Rejected,
        Settlement::Overdue => Start::Unsettled,
        Settlement::Error(code @ (NotInitialized | Limit | InvalidArgument)) => {
            Start::NotCreated(code)
        }
        Settlement::Error(AlreadyStarted) if kind == NetKind::Proxy => {
            if retried {
                Start::NotCreated(Busy)
            } else {
                Start::Collision
            }
        }
        Settlement::Error(code) if kind == NetKind::Proxy => Start::NotCreated(code),
        Settlement::Failed if kind == NetKind::Proxy => Start::NotCreated(Internal),
        Settlement::Error(_) | Settlement::Failed => Start::Fault,
    }
}

/// Only a success proves a stop. A tailnet stop that fails otherwise leaves
/// the node's state unknown; a proxy has no engine or files and is stopped again.
pub fn classify_stop(kind: NetKind, how: Settlement) -> Stop {
    match how {
        Settlement::Done(_) => Stop::Stopped,
        Settlement::Error(NetCode::Busy) => Stop::Busy,
        Settlement::NotExecuted => Stop::Rejected,
        Settlement::Overdue => Stop::Unsettled,
        Settlement::Error(_) | Settlement::Failed if kind == NetKind::Proxy => Stop::Kept,
        Settlement::Error(_) | Settlement::Failed => Stop::Fault,
    }
}

pub fn classify_logout(how: Settlement) -> LogoutEnd {
    match how {
        Settlement::Done(_) => LogoutEnd::Done,
        Settlement::Error(_) => LogoutEnd::Failed,
        Settlement::NotExecuted => LogoutEnd::Rejected,
        Settlement::Overdue => LogoutEnd::Unsettled,
        Settlement::Failed => LogoutEnd::Fault,
    }
}

/// Waiting for readiness: running and unexpired passes; an expired or
/// once-registered node that needs login is expired; other answers end the wait.
pub fn ready(status: &NodeStatus, now: i64) -> Ready {
    match status.state {
        NodeState::Running if !status.expired(now) => Ready::Pass,
        NodeState::Running => Ready::Fail(NetCode::LoginExpired),
        NodeState::NeedsLogin if status.ever_logged_in => Ready::Fail(NetCode::LoginExpired),
        NodeState::NeedsLogin => Ready::Fail(NetCode::NeedsLogin),
        NodeState::NeedsMachineAuth => Ready::Fail(NetCode::NeedsMachineAuth),
        _ => Ready::Wait,
    }
}

/// 200 ms between readiness samples, 500 ms after the first 2 s.
pub fn poll_delay(waited: Duration) -> Duration {
    Duration::from_millis(if waited < Duration::from_secs(2) {
        200
    } else {
        500
    })
}

/// The login's prepared identity must still be the stored record, a
/// tailnet with a valid control server.
pub fn check_prepared(prepared: &Prepared, stored: &Prepared) -> Result<(), NetCode> {
    if prepared == stored
        && stored.tailnet
        && !stored.invalid_control
        && url::valid(&stored.control)
    {
        Ok(())
    } else {
        Err(NetCode::RouteChanged)
    }
}

/// A tailnet may move to another control server only while its old node
/// runs, carries no connection and is observably unregistered: never logged
/// in, no marker, no address, login or tailnet name, and not expired.
pub fn may_switch_control(
    running: bool,
    leases: u32,
    status: &NodeStatus,
    marker: bool,
    known_logged_in: bool,
) -> Result<(), NetCode> {
    if !running {
        return Err(NetCode::ControlChanged);
    }
    if leases > 0 {
        return Err(NetCode::Busy);
    }
    let registered = marker
        || known_logged_in
        || status.state != NodeState::NeedsLogin
        || status.ever_logged_in
        || status.self_expired
        || status.identified;
    if registered {
        Err(NetCode::ControlChanged)
    } else {
        Ok(())
    }
}

/// The login step after starting, from the attempt's latest sample.
pub fn login_step(status: Option<&NodeStatus>, now: i64) -> LoginStep {
    let Some(s) = status else {
        return LoginStep::Sample;
    };
    match s.state {
        NodeState::NeedsLogin => LoginStep::FetchUrl,
        NodeState::Running if s.expired(now) => LoginStep::Relogin,
        NodeState::Running => LoginStep::Done,
        NodeState::NeedsMachineAuth => LoginStep::AwaitApproval,
        _ => LoginStep::Sample,
    }
}

/// After logging out an expired node, the state read again must need login.
pub fn after_logout(status: &NodeStatus) -> Result<(), NetCode> {
    if status.state == NodeState::NeedsLogin {
        Ok(())
    } else {
        Err(NetCode::NotReady)
    }
}
