// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Network rules. U1–U3 hold the address, code, device and name rules to
//! samples frozen from the platform implementation they replace. U4 holds
//! the network state machine, responsibility records, outcome classes,
//! retirement and login rules to their frozen transition tables: one row
//! per transition or per sequence of events. U5 holds the kernel's login
//! attempts to their stages and ends; U6 holds tailnet phases to the frozen
//! phase samples, and the check before connecting and its recovery to their
//! tables.

use moke_domain::control_url_has_private_parts;
use moke_domain::network::codes::{NetCode, NetError, Recovery};
use moke_domain::network::devices::{filter_devices, parse_devices};
use moke_domain::network::names::{DEVICE_NAME_BYTES, default_device_name};
use moke_domain::network::url;
use serde_json::{Value, json};

fn rows(text: &str) -> impl Iterator<Item = &str> {
    text.lines()
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
}

fn json_rows(text: &str) -> impl Iterator<Item = Value> + '_ {
    rows(text).map(|l| serde_json::from_str(l).unwrap())
}

// The platform trim: white space and the separators U+001C to U+001F, not U+0085.
fn trim(s: &str) -> &str {
    s.trim_matches(|c: char| {
        (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)
    })
}

#[test]
fn control_urls_split_compare_and_validate_as_the_platform_did() {
    for row in json_rows(include_str!("fixtures/network/control-urls.jsonl")) {
        let raw = row["raw"].as_str().unwrap();
        let parts = url::parse(trim(raw)).map(|u| {
            json!({
                "scheme": u.scheme, "userInfo": u.user_info, "host": u.host, "port": u.port,
                "authority": u.authority, "path": u.path, "query": u.query, "fragment": u.fragment,
            })
        });
        // An input the platform could not parse never yields parts here either.
        assert_eq!(parts.unwrap_or(Value::Null), row["uri"], "{raw:?}");
        assert_eq!(url::normalize(raw), row["normalized"], "{raw:?}");
        assert_eq!(url::valid(raw), row["form"], "{raw:?}");
        assert_eq!(
            control_url_has_private_parts(raw),
            row["private"],
            "{raw:?}"
        );
    }
}

/// The one code in the samples that the bridge does not define.
const UNKNOWN_CODE: &str = "FUTURE_CODE";

/// The code a sample's code string must read as.
fn code_name(code: &str) -> &str {
    if code == UNKNOWN_CODE {
        "INTERNAL"
    } else {
        code
    }
}

#[test]
fn every_code_has_one_recovery_and_retry_rule() {
    for line in rows(include_str!("fixtures/network/codes.tsv")) {
        let [code, recovery, retry] = line.split('\t').collect::<Vec<_>>()[..] else {
            panic!("{line}");
        };
        let parsed = NetCode::parse(code);
        // A known code keeps its name; an unknown one is an internal failure.
        assert_eq!(parsed.as_str(), code_name(code), "{line}");
        let name = match parsed.recovery() {
            Some(Recovery::LoginNetwork) => "LOGIN_NETWORK",
            Some(Recovery::ViewNetwork) => "VIEW_NETWORK",
            Some(Recovery::EditNetwork) => "EDIT_NETWORK",
            Some(Recovery::EditHost) => "EDIT_HOST",
            Some(Recovery::Retry) => "RETRY",
            None => "-",
        };
        assert_eq!(name, recovery, "{line}");
        assert_eq!(parsed.retryable(), retry == "1", "{line}");
    }
    // Made only by the kernel, so absent from the platform samples; it is
    // handled like a route that is no longer available.
    let route = NetCode::parse("ROUTE_CHANGED");
    assert_eq!(route.as_str(), "ROUTE_CHANGED");
    assert_eq!(route.recovery(), Some(Recovery::EditHost));
    assert!(!route.retryable());
    for row in json_rows(include_str!("fixtures/network/errors.jsonl")) {
        let error = NetError::parse(row["message"].as_str().unwrap());
        assert_eq!(
            error.code.as_str(),
            code_name(row["code"].as_str().unwrap()),
            "{row}"
        );
        assert_eq!(error.detail, row["detail"], "{row}");
    }
}

#[test]
fn device_listings_and_generated_names_match_the_samples() {
    for row in json_rows(include_str!("fixtures/network/devices.jsonl")) {
        let devices = parse_devices(row["input"].as_str().unwrap());
        let listed = devices.as_ref().map(|list| {
            list.iter()
                .map(|d| {
                    json!({
                        "id": d.id, "hostname": d.hostname, "dnsName": d.dns_name, "ips": d.ips, "os": d.os,
                        "online": d.online, "tailscaleSsh": d.tailscale_ssh, "address": d.address(), "name": d.name(),
                    })
                })
                .collect::<Vec<_>>()
        });
        assert_eq!(json!(listed), row["devices"], "{row}");
        for (query, ids) in row["filters"].as_object().unwrap() {
            let found: Vec<_> = filter_devices(devices.as_deref().unwrap(), query)
                .iter()
                .map(|d| d.id.as_str())
                .collect();
            assert_eq!(json!(found), *ids, "{query:?} in {row}");
        }
    }
    for row in json_rows(include_str!("fixtures/network/device-names.jsonl")) {
        let name = default_device_name(row["model"].as_str().unwrap());
        assert_eq!(name, row["name"], "{row}");
        assert!(name.len() <= DEVICE_NAME_BYTES, "{row}");
    }
    // A capital sigma lowercases by its context, here by the Unicode rule.
    // The previous implementation used other context rules; the third column
    // is what it produced. Only the choice between σ and ς differs, and both
    // take two bytes, so the length limit cuts the same way.
    let sigma = [
        ("A1Σ", "moke-terminal-a1σ", "moke-terminal-a1ς"),
        ("AΣ", "moke-terminal-aς", "moke-terminal-aς"),
        ("A Σ", "moke-terminal-a-σ", "moke-terminal-a-σ"),
        ("A-Σ", "moke-terminal-a-σ", "moke-terminal-a-ς"),
        ("A_Σ", "moke-terminal-a-σ", "moke-terminal-a-ς"),
        ("A.Σ", "moke-terminal-a-ς", "moke-terminal-a-ς"),
        ("A:Σ", "moke-terminal-a-ς", "moke-terminal-a-σ"),
        ("A'Σ", "moke-terminal-a-ς", "moke-terminal-a-ς"),
        ("AΣ1B", "moke-terminal-aς1b", "moke-terminal-aσ1b"),
        ("AΣ B", "moke-terminal-aς-b", "moke-terminal-aς-b"),
        ("AΣ_B", "moke-terminal-aς-b", "moke-terminal-aσ-b"),
        ("AΣ.B", "moke-terminal-aσ-b", "moke-terminal-aσ-b"),
        ("1Σ", "moke-terminal-1σ", "moke-terminal-1σ"),
        ("Σ", "moke-terminal-σ", "moke-terminal-ς"),
        ("ΣΑΣ", "moke-terminal-σας", "moke-terminal-σας"),
        ("Α1Σ2", "moke-terminal-α1σ2", "moke-terminal-α1ς2"),
        ("AΣΣ", "moke-terminal-aσς", "moke-terminal-aσς"),
        ("X3Σ", "moke-terminal-x3σ", "moke-terminal-x3ς"),
        ("Ab12Σ", "moke-terminal-ab12σ", "moke-terminal-ab12ς"),
        ("AΣ1", "moke-terminal-aς1", "moke-terminal-aς1"),
    ];
    let fold = |s: &str| s.replace('ς', "σ");
    for (model, name, before) in sigma {
        assert_eq!(default_device_name(model), name, "{model}");
        assert_eq!(fold(name), fold(before), "{model}");
        assert_eq!(name.len(), before.len(), "{model}");
    }
    // Characters Unicode counts as alphanumeric but the previous
    // implementation did not (superscript and fraction digits, circled
    // letters) are now kept; before, they became a dash, so `Model²` gave
    // `moke-terminal-model`.
    let kept = [
        ("Model²", "moke-terminal-model²"),
        ("Rev½", "moke-terminal-rev½"),
        ("Xⓐ", "moke-terminal-xⓐ"),
        ("A²B", "moke-terminal-a²b"),
    ];
    for (model, name) in kept {
        assert_eq!(default_device_name(model), name, "{model}");
    }
}

// ---- U4: state machine, responsibility records, outcomes, retirement, login ----

use moke_domain::network::due::{
    self, Action, Channel, Event, Kind, Quota, Record, Settlement, Stage, Verdict,
};
use moke_domain::network::machine::{
    self, Candidate, Check, Gate, LoginStep, LogoutEnd, Machine, Marker, NetKind, NodeState,
    NodeStatus, Phase, Prepared, Ready, Sample, Start, Stop,
};
use moke_domain::network::retire::{Outcome, Step};
use std::time::Duration;

const NOW: i64 = 1_000;
const fn status(state: NodeState, self_expired: bool, key_expiry: i64, ever: bool) -> NodeStatus {
    NodeStatus {
        state,
        self_expired,
        key_expiry,
        ever_logged_in: ever,
        identified: ever,
    }
}
const RUNNING: NodeStatus = status(NodeState::Running, false, 0, true);
const EXPIRED: NodeStatus = status(NodeState::Running, true, 0, true);
const KEY_PAST: NodeStatus = status(NodeState::Running, false, NOW - 1, true);
const KEY_FUTURE: NodeStatus = status(NodeState::Running, false, NOW + 1, true);
const NEEDS_LOGIN: NodeStatus = status(NodeState::NeedsLogin, false, 0, false);
const LOGGED_OUT: NodeStatus = status(NodeState::NeedsLogin, false, 0, true);
const APPROVAL: NodeStatus = status(NodeState::NeedsMachineAuth, false, 0, false);
const STARTING: NodeStatus = status(NodeState::Starting, false, 0, false);

fn prepared() -> Prepared {
    Prepared {
        network: "a".into(),
        revision: 1,
        epoch: 7,
        tailnet: true,
        control: "https://control.example".into(),
        invalid_control: false,
    }
}

const DONE: Settlement = Settlement::Done(Verdict::Deliver);

fn reviewed(round: u8, verdict: Verdict) -> Event {
    Event::Reviewed { round, verdict }
}
const BUSY: Settlement = Settlement::Error(NetCode::Busy);

/// One input to a network, or one expectation about it.
#[derive(Clone, Copy, Debug)]
enum Op {
    Begin(u64, Result<(), NetCode>),
    End(u64),
    Current(u64, bool),
    Sampling(u64, bool),
    Ticket(Option<u64>),
    Sampled(Option<u64>, NodeStatus, bool),
    Completed(Option<u64>),
    Revoke(bool),
    SwitchBegin(u64, Result<u64, NetCode>),
    SwitchFinish(u64, u64, Result<(), NetCode>),
    /// Admission of an operation queued at this generation, for this control.
    Admit(u64, &'static str, Gate),
    StartSent(&'static str, u64),
    TempStart,
    Changes(&'static str, bool),
    StartDone(&'static str, Settlement, Start),
    StopSent(&'static str),
    StopDone(&'static str, Settlement, Stop),
    LogoutSent(&'static str),
    LogoutDone(&'static str, Settlement, LogoutEnd),
    /// Whether the idle tick stops the instance this long after it started.
    Idle(&'static str, u64, bool),
    Leases(&'static str, u32),
    Observe(u64, NodeStatus, Sample),
    MarkerWritten(u64, bool, bool),
    MarkerRead(u64, bool),
    DialFailed(u64, NetCode),
    /// Plan the next retire step with these drain and node state facts.
    Next(bool, Option<bool>, Option<StepIs>),
    Apply(Outcome),
    Gen(u64),
    MarkerIs(Marker),
    Expired(bool),
    Control(Option<&'static str>),
    Instances(&'static [&'static str]),
    Retired(Option<u64>),
    Fault(bool),
}

/// [Step] without owned data, for tables.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum StepIs {
    WriteMarker,
    Drain,
    CheckState,
    TempStart,
    Logout(&'static str),
    Settle,
    Stop(&'static str),
    Wait,
    ClearLogin,
    DeleteState,
    ClearMarker,
    Fault,
    Cleared(bool),
}

impl StepIs {
    fn is(self, step: &Step) -> bool {
        match (self, step) {
            (Self::Logout(a), Step::Logout(b)) | (Self::Stop(a), Step::Stop(b)) => a == b,
            (Self::Cleared(a), Step::Cleared { logged_out }) => a == *logged_out,
            (Self::WriteMarker, Step::WriteMarker)
            | (Self::Drain, Step::Drain)
            | (Self::CheckState, Step::CheckState)
            | (Self::TempStart, Step::TempStart)
            | (Self::Settle, Step::Settle)
            | (Self::Wait, Step::Wait)
            | (Self::ClearLogin, Step::ClearLogin)
            | (Self::DeleteState, Step::DeleteState)
            | (Self::ClearMarker, Step::ClearMarker)
            | (Self::Fault, Step::Fault) => true,
            _ => false,
        }
    }
}

fn run(name: &str, mut m: Machine, ops: &[Op]) -> Machine {
    for (n, op) in ops.iter().enumerate() {
        let at = format!("{name}, step {n}: {op:?}");
        fn check<'a>(m: &'a Machine, generation: u64, control: &'a str) -> Check<'a> {
            Check {
                listed: true,
                lineage: 1,
                grant: 1,
                generation,
                control: Some(control),
                instance: m.instances.first().map(|i| i.id.as_str()),
            }
        }
        match *op {
            Op::Begin(a, want) => assert_eq!(m.login_begin(a, prepared(), Duration::ZERO), want, "{at}"),
            Op::End(a) => m.login_end(a, Duration::ZERO),
            Op::Current(a, want) => assert_eq!(m.login_current(a), want, "{at}"),
            Op::Sampling(a, want) => assert_eq!(m.login_sampling(a), want, "{at}"),
            Op::Ticket(want) => assert_eq!(m.sample_ticket(), want, "{at}"),
            Op::Sampled(t, s, want) => assert_eq!(m.login_sampled(t, &s, NOW), want, "{at}"),
            Op::Completed(want) => {
                assert_eq!(m.completed.as_ref().map(|c| c.attempt), want, "{at}");
                if want.is_some() {
                    assert_eq!(m.completed.as_ref().unwrap().prepared, prepared(), "{at}");
                }
            }
            Op::Revoke(local_only) => m.revoke(local_only),
            Op::SwitchBegin(a, want) => assert_eq!(m.switch_begin(a), want, "{at}"),
            Op::SwitchFinish(a, g, want) => assert_eq!(m.switch_finish(a, g), want, "{at}"),
            Op::Idle(id, secs, want) => {
                assert_eq!(m.idle(id, Duration::from_secs(secs), 1), want, "{at}")
            }
            Op::Leases(id, leases) => m.sampled(id, Some(leases), Duration::ZERO),
            Op::Admit(g, control, want) => assert_eq!(m.admit(&check(&m, g, control)), want, "{at}"),
            Op::StartSent(control, g) => {
                let id = if m.kind == NetKind::Proxy { control } else { "a" };
                m.start_sent(id, g, 1, Some(control), Duration::ZERO)
            }
            Op::TempStart => m.temp_start_sent("a", 1, Some(OLD), Duration::ZERO),
            Op::Changes(control, want) => assert_eq!(m.changes_control(control), want, "{at}"),
            Op::StartDone(id, how, want) => assert_eq!(m.start_settled(id, how, false), want, "{at}"),
            Op::StopSent(id) => m.stop_sent(id),
            Op::StopDone(id, how, want) => assert_eq!(m.stop_settled(id, how), want, "{at}"),
            Op::LogoutSent(id) => m.logout_sent(id),
            Op::LogoutDone(id, how, want) => assert_eq!(m.logout_settled(id, how), want, "{at}"),
            Op::Observe(g, s, want) => assert_eq!(m.observe(g, &s, NOW), want, "{at}"),
            Op::MarkerWritten(g, ok, remove) => assert_eq!(m.marker_written(g, ok), remove, "{at}"),
            Op::MarkerRead(g, present) => m.marker_read(g, present, "https://read.example"),
            Op::DialFailed(g, code) => m.dial_failed(g, code),
            Op::Next(drained, state, want) => {
                let step = m.retire_next(drained, state);
                match (want, &step) {
                    (None, None) => {}
                    (Some(w), Some(s)) if w.is(s) => {}
                    _ => panic!("{at}: planned {step:?}"),
                }
            }
            Op::Apply(outcome) => m.retire_apply(outcome),
            Op::Gen(g) => assert_eq!(m.generation, g, "{at}"),
            Op::MarkerIs(want) => assert_eq!(m.marker, want, "{at}"),
            Op::Expired(want) => assert_eq!(m.expired, want, "{at}"),
            Op::Control(want) => assert_eq!(m.control.as_deref(), want, "{at}"),
            Op::Instances(want) => {
                let ids: Vec<_> = m.instances.iter().map(|i| i.id.as_str()).collect();
                assert_eq!(ids, want, "{at}");
            }
            Op::Retired(want) => assert_eq!(m.retire.map(|r| r.retired), want, "{at}"),
            Op::Fault(want) => assert_eq!(m.fault, want, "{at}"),
        }
    }
    m
}

fn tailnet() -> Machine {
    Machine::new(NetKind::Tailnet)
}

const OLD: &str = "https://old.example";
const NEW: &str = "https://new.example";
const NEWEST: &str = "https://newest.example";
const BOUND: [Op; 2] = [
    Op::StartSent(OLD, 0),
    Op::StartDone("a", DONE, Start::Running),
];
const STOPPED: [Op; 2] = [Op::StopSent("a"), Op::StopDone("a", DONE, Stop::Stopped)];

/// Drives a local-only retirement with every call succeeding.
const RETIRED: [Op; 8] = [
    Op::Next(false, None, Some(StepIs::WriteMarker)),
    Op::Apply(Outcome::MarkerWritten),
    Op::Next(true, None, Some(StepIs::ClearLogin)),
    Op::Apply(Outcome::LoginCleared),
    Op::Next(true, None, Some(StepIs::DeleteState)),
    Op::Apply(Outcome::StateDeleted),
    Op::Next(true, None, Some(StepIs::ClearMarker)),
    Op::Apply(Outcome::MarkerCleared),
];

fn seq(parts: &[&[Op]]) -> Vec<Op> {
    parts.concat()
}

#[test]
fn u4_network_state_follows_the_frozen_rules() {
    use Op::*;
    let switched: Vec<Op> = seq(&[
        &[Begin(1, Ok(()))],
        &BOUND,
        &STOPPED,
        &[
            SwitchBegin(1, Ok(0)),
            SwitchBegin(1, Err(NetCode::Cancelled)),
            SwitchFinish(1, 0, Ok(())),
            Gen(1),
            Admit(0, NEW, Gate::Refuse(NetCode::Busy)),
        ],
        &RETIRED,
        &[Next(true, None, Some(StepIs::Cleared(true))), Control(None), Current(1, true)],
    ]);
    let rows: Vec<(&str, Vec<Op>)> = vec![
        (
            "the control binding survives an idle stop and refuses another control",
            seq(&[
                &BOUND,
                &[Control(Some(OLD))],
                &STOPPED,
                &[
                    Instances(&[]),
                    Control(Some(OLD)),
                    Admit(0, NEW, Gate::Refuse(NetCode::ControlChanged)),
                    Admit(0, OLD, Gate::Pass),
                ],
            ]),
        ),
        (
            "a switch retires the old files locally while the login keeps its hold",
            switched.clone(),
        ),
        (
            "a login for the bound control keeps the live node",
            seq(&[
                &[Begin(1, Ok(()))],
                &BOUND,
                &[Changes(OLD, false), Changes(NEW, true), Admit(0, OLD, Gate::Pass), Instances(&["a"]), Gen(0)],
            ]),
        ),
        (
            "a switch whose login is cancelled still retires the old files and nothing else",
            seq(&[
                &[Begin(1, Ok(()))],
                &BOUND,
                &STOPPED,
                &[SwitchBegin(1, Ok(0)), End(1), Current(1, false), SwitchFinish(1, 0, Err(NetCode::Cancelled))],
                &RETIRED,
                &[Next(true, None, Some(StepIs::Cleared(true))), Gen(1), Retired(None)],
            ]),
        ),
        (
            "a switch cancelled while its stop is in flight still retires the old files for the next attempt",
            seq(&[
                &[Begin(1, Ok(()))],
                &BOUND,
                &[
                    End(1),
                    Begin(2, Ok(())),
                    SwitchBegin(2, Ok(0)),
                    StopSent("a"),
                    End(2),
                    Begin(3, Ok(())),
                    Retired(None),
                    StopDone("a", DONE, Stop::Stopped),
                    Gen(1),
                    Retired(Some(0)),
                    SwitchFinish(2, 0, Err(NetCode::Cancelled)),
                    Current(3, true),
                    Admit(1, NEWEST, Gate::Refuse(NetCode::Busy)),
                ],
                &RETIRED,
                &[
                    Next(true, None, Some(StepIs::Cleared(true))),
                    Control(None),
                    Changes(NEWEST, false),
                    StartSent(NEWEST, 1),
                    StartDone("a", DONE, Start::Running),
                    Control(Some(NEWEST)),
                    End(2),
                    Current(3, true),
                ],
            ]),
        ),
        (
            "a revocation during the switch's stop takes over the old files",
            seq(&[
                &[Begin(2, Ok(()))],
                &BOUND,
                &[
                    SwitchBegin(2, Ok(0)),
                    StopSent("a"),
                    Revoke(false),
                    StopDone("a", DONE, Stop::Stopped),
                    Gen(1),
                    Retired(Some(0)),
                    SwitchFinish(2, 0, Err(NetCode::Cancelled)),
                    Next(true, None, Some(StepIs::WriteMarker)),
                    Apply(Outcome::MarkerWritten),
                    Next(true, None, Some(StepIs::CheckState)),
                ],
            ]),
        ),
        (
            "outcomes of a cleared retirement do not touch the identity started after it",
            seq(&[
                &switched,
                &[StartSent(NEW, 1), StartDone("a", DONE, Start::Running), Control(Some(NEW))],
                &[
                    Apply(Outcome::StateDeleted),
                    Apply(Outcome::MarkerCleared),
                    Next(true, Some(true), None),
                    Revoke(false),
                    Retired(Some(1)),
                    Control(Some(NEW)),
                ],
            ]),
        ),
        (
            "an operation queued before a switch cannot use the new generation",
            seq(&[&switched, &[Admit(0, NEW, Gate::Refuse(NetCode::Cancelled)), Admit(1, NEW, Gate::Pass)]]),
        ),
        (
            "a busy old node is never replaced by a registration",
            seq(&[
                &[Begin(1, Ok(()))],
                &BOUND,
                &[
                    SwitchBegin(1, Ok(0)),
                    StopSent("a"),
                    StopDone("a", BUSY, Stop::Busy),
                    SwitchFinish(1, 0, Err(NetCode::Busy)),
                    SwitchBegin(1, Ok(0)),
                    Gen(0),
                    Retired(None),
                    Instances(&["a"]),
                ],
            ]),
        ),
        (
            "a cancelled login neither switches nor retires",
            vec![
                Begin(2, Ok(())),
                End(2),
                Begin(3, Ok(())),
                SwitchBegin(2, Err(NetCode::Cancelled)),
                Retired(None),
                Current(3, true),
            ],
        ),
        (
            "a status sent before revocation changes nothing afterwards",
            seq(&[
                &BOUND,
                &[
                    Observe(0, RUNNING, Sample::WriteMarker),
                    Revoke(false),
                    Observe(0, EXPIRED, Sample::Stale),
                    Expired(false),
                    MarkerIs(Marker::Absent),
                ],
            ]),
        ),
        (
            "a marker write that finishes after revocation is removed",
            seq(&[
                &BOUND,
                &[
                    Observe(0, RUNNING, Sample::WriteMarker),
                    Revoke(false),
                    MarkerWritten(0, true, true),
                    MarkerIs(Marker::Absent),
                ],
            ]),
        ),
        (
            "a marker read that finishes after revocation does not bring the identity back",
            vec![
                MarkerIs(Marker::Unread),
                Revoke(false),
                MarkerRead(0, true),
                MarkerIs(Marker::Absent),
                Control(None),
            ],
        ),
        (
            "the marker is read once and a stored one binds the control",
            vec![
                MarkerRead(0, true),
                MarkerIs(Marker::Present),
                Control(Some("https://read.example")),
                MarkerRead(0, false),
                MarkerIs(Marker::Present),
            ],
        ),
        (
            "a stored marker never replaces a bound control",
            seq(&[&BOUND, &[MarkerRead(0, true), MarkerIs(Marker::Present), Control(Some(OLD))]]),
        ),
        (
            "status samples judge expiry as dialing does and write the marker once",
            seq(&[
                &BOUND,
                &[
                    Observe(0, KEY_PAST, Sample::Current),
                    Expired(true),
                    Observe(0, KEY_FUTURE, Sample::WriteMarker),
                    Expired(false),
                    Observe(0, LOGGED_OUT, Sample::Current),
                    Expired(true),
                    Observe(0, NEEDS_LOGIN, Sample::Current),
                    Expired(true),
                    Observe(0, RUNNING, Sample::WriteMarker),
                    MarkerWritten(0, false, false),
                    MarkerIs(Marker::Unread),
                    Observe(0, RUNNING, Sample::WriteMarker),
                    MarkerWritten(0, true, false),
                    MarkerIs(Marker::Present),
                    Observe(0, RUNNING, Sample::Current),
                ],
            ]),
        ),
        (
            "an expired login seen by a dial is remembered for the current generation only",
            vec![
                DialFailed(0, NetCode::Timeout),
                Expired(false),
                DialFailed(0, NetCode::LoginExpired),
                Expired(true),
                Revoke(false),
                Expired(false),
                DialFailed(0, NetCode::LoginExpired),
                Expired(false),
            ],
        ),
        (
            "a start that returns after revocation still runs and joins the stop set",
            vec![
                StartSent(OLD, 0),
                Revoke(false),
                StartDone("a", DONE, Start::Running),
                Instances(&["a"]),
                Control(None),
                Retired(Some(0)),
            ],
        ),
        (
            "retirement refuses new operations until the old node stops and its files go",
            seq(&[
                &BOUND,
                &[
                    Revoke(true),
                    Admit(1, OLD, Gate::Refuse(NetCode::Busy)),
                    Next(true, None, Some(StepIs::WriteMarker)),
                    Apply(Outcome::MarkerWritten),
                    Next(true, None, Some(StepIs::Stop("a"))),
                    StopSent("a"),
                    StopDone("a", BUSY, Stop::Busy),
                    Admit(1, OLD, Gate::Refuse(NetCode::Busy)),
                    Next(true, None, Some(StepIs::Stop("a"))),
                    StopSent("a"),
                    StopDone("a", DONE, Stop::Stopped),
                ],
                &RETIRED[2..],
                &[Next(true, None, Some(StepIs::Cleared(true))), Admit(1, NEW, Gate::Pass)],
            ]),
        ),
        (
            "an untracked node already started under the ID is never adopted",
            vec![
                StartSent(NEW, 0),
                StartDone("a", Settlement::Error(NetCode::AlreadyStarted), Start::Fault),
                Fault(true),
                Admit(0, NEW, Gate::Refuse(NetCode::Internal)),
            ],
        ),
    ];
    for (name, ops) in rows {
        run(name, tailnet(), &ops);
    }

    // Switching the control server, copied from the current rule.
    let unregistered = status(NodeState::NeedsLogin, false, 0, false);
    let registered = NodeStatus {
        identified: true,
        ..unregistered
    };
    // running, leases, status, marker, known logged in
    type Switch = (bool, u32, NodeStatus, bool, bool, Result<(), NetCode>);
    let switches: [Switch; 10] = [
        (true, 0, unregistered, false, false, Ok(())),
        (false, 0, unregistered, false, false, Err(NetCode::ControlChanged)),
        (true, 1, unregistered, false, false, Err(NetCode::Busy)),
        (true, 0, unregistered, true, false, Err(NetCode::ControlChanged)),
        (true, 0, unregistered, false, true, Err(NetCode::ControlChanged)),
        (true, 0, RUNNING, false, false, Err(NetCode::ControlChanged)),
        (true, 0, LOGGED_OUT, false, false, Err(NetCode::ControlChanged)),
        (true, 0, APPROVAL, false, false, Err(NetCode::ControlChanged)),
        (true, 0, STARTING, false, false, Err(NetCode::ControlChanged)),
        (true, 0, registered, false, false, Err(NetCode::ControlChanged)),
    ];
    for (n, (running, leases, s, marker, known, want)) in switches.into_iter().enumerate() {
        assert_eq!(machine::may_switch_control(running, leases, &s, marker, known), want, "switch row {n}");
    }
    let expired_flag = NodeStatus {
        self_expired: true,
        ..unregistered
    };
    assert_eq!(machine::may_switch_control(true, 0, &expired_flag, false, false), Err(NetCode::ControlChanged));
    let mut m = tailnet();
    m.control = Some(OLD.into());
    assert!(m.changes_control(NEW) && !m.changes_control(OLD));
    assert!(!Machine::new(NetKind::Proxy).changes_control(NEW));

    // Readiness.
    let ready = [
        (RUNNING, Ready::Pass),
        (KEY_FUTURE, Ready::Pass),
        (EXPIRED, Ready::Fail(NetCode::LoginExpired)),
        (KEY_PAST, Ready::Fail(NetCode::LoginExpired)),
        (LOGGED_OUT, Ready::Fail(NetCode::LoginExpired)),
        (NEEDS_LOGIN, Ready::Fail(NetCode::NeedsLogin)),
        (APPROVAL, Ready::Fail(NetCode::NeedsMachineAuth)),
        (STARTING, Ready::Wait),
        (status(NodeState::NoState, false, 0, false), Ready::Wait),
    ];
    for (s, want) in ready {
        assert_eq!(machine::ready(&s, NOW), want, "{s:?}");
    }
    assert_eq!(machine::poll_delay(Duration::from_millis(1999)), Duration::from_millis(200));
    assert_eq!(machine::poll_delay(Duration::from_secs(2)), Duration::from_millis(500));
}

#[test]
fn u4_admission_checks_eight_items_in_order() {
    // listed, startup, fault, fence, retiring, stale, old generation, other
    // control, busy instance; then admission and the delivery verdict.
    type Row = ([bool; 9], Gate, Verdict);
    use NetCode::*;
    use Verdict::{Deliver, Forbid};
    let (t, f) = (true, false);
    let rows: [Row; 15] = [
        ([t, f, f, f, f, f, f, f, f], Gate::Pass, Deliver),
        ([f, f, t, t, t, t, t, t, t], Gate::Refuse(Busy), Forbid(Busy)),
        ([t, t, t, f, f, f, f, f, f], Gate::Refuse(Busy), Forbid(Busy)),
        ([t, f, t, t, t, t, t, t, t], Gate::Refuse(Internal), Forbid(Internal)),
        ([t, f, f, t, f, t, t, t, t], Gate::Refuse(Busy), Forbid(Busy)),
        ([t, f, f, f, t, t, t, t, t], Gate::Refuse(Busy), Forbid(Busy)),
        ([t, f, f, f, f, t, t, t, t], Gate::Stale, Forbid(Cancelled)),
        ([t, f, f, f, f, f, t, t, t], Gate::Refuse(Cancelled), Forbid(Cancelled)),
        ([t, f, f, f, f, f, f, t, t], Gate::Refuse(ControlChanged), Forbid(ControlChanged)),
        ([t, f, f, f, f, f, f, f, t], Gate::Refuse(Busy), Forbid(Busy)),
        ([t, f, f, f, f, f, f, t, f], Gate::Refuse(ControlChanged), Forbid(ControlChanged)),
        ([t, f, f, f, f, t, f, f, f], Gate::Stale, Verdict::Review),
        // A stale route never hides another failing item at delivery.
        ([t, f, f, f, f, t, t, f, f], Gate::Stale, Forbid(Cancelled)),
        ([t, f, f, f, f, t, f, t, f], Gate::Stale, Forbid(ControlChanged)),
        ([t, f, f, f, f, t, f, f, t], Gate::Stale, Forbid(Busy)),
    ];
    for (n, (f, gate, verdict)) in rows.into_iter().enumerate() {
        let mut m = if f[1] { Machine::startup() } else { tailnet() };
        m.generation = 3;
        m.control = Some(OLD.into());
        m.fault = f[2];
        m.fence = f[3] as u32;
        if f[4] && !f[1] {
            m.revoke(true);
            m.generation = 3;
        }
        m.start_sent("a", 3, 1, Some(OLD), Duration::ZERO);
        if !f[8] {
            m.start_settled("a", DONE, false);
        }
        let check = Check {
            listed: f[0],
            lineage: 5,
            grant: if f[5] { 4 } else { 5 },
            generation: if f[6] { 2 } else { 3 },
            control: Some(if f[7] { NEW } else { OLD }),
            instance: Some("a"),
        };
        assert_eq!(m.admit(&check), gate, "admission row {n}");
        assert_eq!(m.verdict(&check), verdict, "delivery row {n}");
    }
    // A fence raised and lowered.
    let mut m = tailnet();
    m.fence(true);
    m.fence(true);
    m.fence(false);
    assert_eq!(m.fence, 1);
    m.fence(false);
    m.fence(false);
    assert_eq!(m.fence, 0);
}

#[test]
fn u4_responsibility_records_follow_the_frozen_table() {
    use Action::{Answer, Deliver, Discard, Overdue, Return, ReturnLater, Tell};
    use NetCode::*;
    use Stage::*;
    let settle = |how| Event::Settle { serial: Some(1), how };
    let revoke = Event::Revoke { waiter_left: true };
    let seal = Event::Revoke { waiter_left: false };
    let t = Kind::Ticket;
    let r = Kind::Relay;
    let read = Kind::Call { lifecycle: false };
    let life = Kind::Call { lifecycle: true };
    let ms = Duration::from_millis;
    // row, kind, stage, revoked, waiter, current call, event, stage after, action
    type Row = (&'static str, Kind, Stage, bool, bool, Option<u64>, Event, Stage, Option<Action>);
    let rows: Vec<Row> = vec![
        ("1", t, Registered, false, true, Some(1), settle(Settlement::NotExecuted), Settled, Some(Tell(Busy))),
        ("1 refused", r, Registered, false, true, None, Event::Settle { serial: None, how: Settlement::NotExecuted }, Settled, Some(Tell(Busy))),
        ("2", t, Registered, false, true, Some(1), settle(Settlement::Error(ProxyAuth)), Settled, Some(Tell(ProxyAuth))),
        ("2 failed", r, Registered, false, true, Some(1), settle(Settlement::Failed), Settled, Some(Tell(Internal))),
        ("2 gone", t, Registered, true, false, Some(1), settle(Settlement::Error(Timeout)), Settled, None),
        ("3", r, Registered, false, true, Some(1), settle(DONE), Held, Some(Deliver)),
        ("4 forbidden", r, Registered, false, true, Some(1), settle(Settlement::Done(Verdict::Forbid(Busy))), Returning, Some(Return(Some(Busy)))),
        ("4 revoked", t, Registered, true, false, Some(1), settle(DONE), Returning, Some(Return(None))),
        ("4 overdue waiter", t, Registered, false, false, Some(1), settle(DONE), Returning, Some(Return(None))),
        ("4 sealed", t, Registered, true, true, Some(1), settle(Settlement::Done(Verdict::Review)), Returning, Some(Return(Some(Cancelled)))),
        ("5", t, Registered, false, true, Some(1), settle(Settlement::Done(Verdict::Review)), Review(1), Some(Action::Review(1))),
        ("6", r, Registered, false, true, Some(1), revoke, Registered, None),
        ("6 sealed", r, Registered, false, true, Some(1), seal, Registered, None),
        ("7", t, Review(1), false, true, None, reviewed(1, Verdict::Deliver), Held, Some(Deliver)),
        ("7'", t, Review(1), false, true, None, reviewed(1, Verdict::Review), Review(2), Some(Action::Review(2))),
        ("7' last", t, Review(2), false, true, None, reviewed(2, Verdict::Review), Review(3), Some(Action::Review(3))),
        ("7' other round", t, Review(2), false, true, None, reviewed(1, Verdict::Review), Review(2), None),
        ("7 other round", t, Review(2), false, true, None, reviewed(3, Verdict::Deliver), Review(2), None),
        ("8 route", r, Review(1), false, true, None, reviewed(1, Verdict::Forbid(RouteChanged)), Returning, Some(Return(Some(RouteChanged)))),
        ("8 fenced", r, Review(2), false, true, None, reviewed(2, Verdict::Forbid(Busy)), Returning, Some(Return(Some(Busy)))),
        ("8 cancelled", t, Review(1), false, true, None, reviewed(1, Verdict::Forbid(Cancelled)), Returning, Some(Return(Some(Cancelled)))),
        ("8 budget", t, Review(3), false, true, None, reviewed(3, Verdict::Review), Returning, Some(Return(Some(Busy)))),
        ("8 revoked", t, Review(1), false, true, None, revoke, Returning, Some(Return(None))),
        ("8 sealed", t, Review(1), false, true, None, seal, Returning, Some(Return(Some(Cancelled)))),
        ("9", t, Held, false, true, None, Event::Consume, Settled, None),
        ("10", r, Held, false, true, None, seal, Returning, Some(Return(None))),
        ("10 ticket", t, Held, false, true, None, revoke, Returning, Some(Return(None))),
        ("11", r, Returning, true, true, Some(1), settle(DONE), Settled, None),
        ("12 not executed", t, Returning, true, true, Some(1), settle(Settlement::NotExecuted), Returning, Some(ReturnLater(ms(500)))),
        ("12 refused", t, Returning, true, true, None, Event::Settle { serial: None, how: Settlement::NotExecuted }, Returning, Some(ReturnLater(ms(500)))),
        ("12 overdue", r, Returning, true, true, Some(1), settle(Settlement::Overdue), Returning, Some(ReturnLater(ms(500)))),
        ("12 error", r, Returning, true, true, Some(1), settle(Settlement::Error(Internal)), Returning, Some(ReturnLater(ms(500)))),
        ("12 failed", t, Returning, true, true, Some(1), settle(Settlement::Failed), Returning, Some(ReturnLater(ms(500)))),
        ("12 superseded", r, Returning, true, true, Some(2), settle(DONE), Returning, None),
        ("13", t, Settled, true, true, None, revoke, Settled, None),
        ("13 receipt", r, Settled, true, true, None, Event::Settle { serial: None, how: DONE }, Settled, None),
        ("14 revoke twice", r, Registered, true, false, Some(1), revoke, Registered, None),
        ("14 consume returning", t, Returning, true, true, Some(1), Event::Consume, Returning, None),
        ("14 revoke returning", t, Returning, true, true, Some(1), seal, Returning, None),
        ("14 relay consume", r, Held, false, true, None, Event::Consume, Held, None),
        ("receipt while held", t, Held, false, true, None, Event::Settle { serial: None, how: DONE }, Held, None),
        ("overdue open", t, Registered, false, true, Some(1), settle(Settlement::Overdue), Registered, Some(Overdue)),
        ("overdue open gone", t, Registered, true, false, Some(1), settle(Settlement::Overdue), Registered, None),
        ("call answered", read, Registered, false, true, Some(1), settle(DONE), Settled, Some(Answer)),
        ("call refused", read, Registered, false, true, Some(1), settle(Settlement::NotExecuted), Settled, Some(Answer)),
        ("call overdue", life, Registered, false, true, Some(1), settle(Settlement::Overdue), Registered, Some(Overdue)),
        ("lifecycle late", life, Registered, false, false, Some(1), settle(Settlement::Error(Internal)), Settled, Some(Action::Machine)),
        ("read late", read, Registered, false, false, Some(1), settle(DONE), Settled, Some(Discard)),
    ];
    for (row, kind, stage, revoked, waiter, call, event, after, action) in rows {
        let record = Record { kind, stage, revoked, waiter, call, failures: 0 };
        let (next, got) = due::step(record, event);
        assert_eq!((next.stage, got), (after, action), "row {row}");
        if matches!(got, Some(Return(_) | ReturnLater(_))) || after == Returning && stage != Returning {
            assert!(next.revoked, "row {row}: a returning record stays revoked");
        }
        assert_eq!(next.outstanding(), after != Settled, "row {row}");
    }
}

#[test]
fn u4_every_resource_ends_once_whatever_the_order() {
    use Action::*;
    let receipt = |serial, how| Event::Settle { serial: Some(serial), how };
    let revoke = Event::Revoke { waiter_left: true };
    // events after the opening call was sent as request 1; delivered, returned
    type Order = (&'static str, Kind, Vec<Event>, usize, usize, bool);
    let rows: [Order; 9] = [
        ("revoke, receipt, consume", Kind::Ticket, vec![revoke, receipt(1, DONE), Event::Consume], 0, 1, false),
        ("receipt, revoke, consume", Kind::Ticket, vec![receipt(1, DONE), revoke, Event::Consume], 1, 1, false),
        ("receipt, consume, revoke", Kind::Ticket, vec![receipt(1, DONE), Event::Consume, revoke], 1, 0, true),
        ("receipt twice", Kind::Ticket, vec![receipt(1, DONE), receipt(1, DONE), revoke, revoke], 1, 1, false),
        ("relay revoked before its receipt", Kind::Relay, vec![revoke, revoke, receipt(1, DONE)], 0, 1, false),
        ("relay revoked, open failed", Kind::Relay, vec![revoke, receipt(1, Settlement::Error(NetCode::Timeout))], 0, 0, true),
        ("fenced receipt", Kind::Relay, vec![receipt(1, Settlement::Done(Verdict::Forbid(NetCode::Busy))), revoke], 0, 1, false),
        ("overdue, late receipt", Kind::Ticket, vec![receipt(1, Settlement::Overdue), receipt(1, DONE), revoke], 0, 1, false),
        ("review, then fenced", Kind::Ticket, vec![receipt(1, Settlement::Done(Verdict::Review)), reviewed(1, Verdict::Forbid(NetCode::Busy)), reviewed(1, Verdict::Deliver), revoke], 0, 1, false),
    ];
    for (name, kind, events, delivered, returned, settled) in rows {
        let mut r = Record::open(kind);
        r = due::step(r, Event::Sent(1)).0;
        let mut actions = Vec::new();
        for e in events {
            let (next, a) = due::step(r, e);
            r = next;
            actions.extend(a);
        }
        let count = |f: fn(&Action) -> bool| actions.iter().filter(|a| f(a)).count();
        assert_eq!(count(|a| *a == Deliver), delivered, "{name}: {actions:?}");
        assert_eq!(count(|a| matches!(a, Return(_))), returned, "{name}: {actions:?}");
        assert_eq!(r.stage == Stage::Settled, settled, "{name}");
    }

    // A fence raised before the generation moves turns an opened relay into
    // a return: nothing is delivered, the waiter gets BUSY, one return goes.
    let mut m = tailnet();
    let check = Check {
        listed: true,
        lineage: 1,
        grant: 1,
        generation: 0,
        control: None,
        instance: None,
    };
    let (open, _) = due::step(Record::open(Kind::Relay), Event::Sent(1));
    m.fence(true);
    let (r, a) = due::step(open, receipt(1, Settlement::Done(m.verdict(&check))));
    assert_eq!((r.stage, a), (Stage::Returning, Some(Return(Some(NetCode::Busy)))));
    // The same fence raised while the route is reviewed.
    m.fence(false);
    let stale = Check { grant: 0, ..check };
    let (r, a) = due::step(open, receipt(1, Settlement::Done(m.verdict(&stale))));
    assert_eq!((r.stage, a), (Stage::Review(1), Some(Action::Review(1))));
    m.fence(true);
    let (r, a) = due::step(r, reviewed(1, m.verdict(&check)));
    assert_eq!((r.stage, a), (Stage::Returning, Some(Return(Some(NetCode::Busy)))));
    m.fence(false);
    // A stale route with an old generation returns at once, without review.
    let old = Check { grant: 0, generation: 9, ..check };
    let (r, a) = due::step(open, receipt(1, Settlement::Done(m.verdict(&old))));
    assert_eq!((r.stage, a), (Stage::Returning, Some(Return(Some(NetCode::Cancelled)))));
    // Each new grant falls behind again: three reviews, then one return
    // with BUSY; the result of an earlier round sent again changes nothing.
    let mut r = open;
    let mut actions = Vec::new();
    let mut lineage = 1;
    let mut round = 0;
    let first = receipt(1, Settlement::Done(m.verdict(&Check { grant: 0, ..check })));
    for event in std::iter::once(first).chain(std::iter::repeat_n(reviewed(0, Verdict::Deliver), 3)) {
        let event = match event {
            Event::Reviewed { .. } => {
                lineage += 1;
                let behind = Check { lineage, grant: lineage - 1, ..check };
                reviewed(round, m.verdict(&behind))
            }
            other => other,
        };
        let (next, a) = due::step(r, event);
        if let Some(Action::Review(n)) = a {
            round = n;
            assert_eq!(due::step(next, reviewed(n - 1, Verdict::Deliver)), (next, None));
        }
        r = next;
        actions.extend(a);
    }
    assert_eq!(
        actions,
        [
            Action::Review(1),
            Action::Review(2),
            Action::Review(3),
            Return(Some(NetCode::Busy))
        ]
    );
    assert_eq!(r.stage, Stage::Returning);

    // A return is retried for the same resource until a success receipt;
    // receipts of superseded requests change nothing.
    let mut r = Record::open(Kind::Relay);
    r = due::step(r, Event::Sent(1)).0;
    r = due::step(r, receipt(1, DONE)).0;
    let (next, a) = due::step(r, revoke);
    assert_eq!(a, Some(Return(None)));
    r = due::step(next, Event::Sent(2)).0;
    let endings = [
        Settlement::Overdue,
        Settlement::Error(NetCode::Internal),
        Settlement::Failed,
        Settlement::NotExecuted,
        Settlement::Overdue,
        Settlement::Overdue,
    ];
    let delays = [500, 1000, 2000, 4000, 5000, 5000];
    for (n, (how, delay)) in endings.into_iter().zip(delays).enumerate() {
        let serial = 2 + n as u64;
        let (next, a) = due::step(r, receipt(serial, how));
        assert_eq!(a, Some(ReturnLater(Duration::from_millis(delay))), "retry {n}");
        assert_eq!(next.call, None);
        r = due::step(next, Event::Sent(serial + 1)).0;
    }
    assert_eq!(due::step(r, receipt(2, DONE)), (r, None), "a superseded receipt");
    let (done, a) = due::step(r, receipt(8, DONE));
    assert_eq!((done.stage, a), (Stage::Settled, None));
    assert_eq!(due::step(done, receipt(3, DONE)), (done, None));

    // Slots belong to calls: eight held relays occupy none.
    let mut quota = Quota::default();
    let mut held = Vec::new();
    for serial in 1..=8 {
        assert!(quota.take(Channel::Normal));
        let mut r = due::step(Record::open(Kind::Relay), Event::Sent(serial)).0;
        let how = DONE;
        r = due::step(r, receipt(serial, how)).0;
        if how.final_for_call() {
            quota.give(Channel::Normal);
        }
        held.push(r);
    }
    assert!(held.iter().all(|r| r.stage == Stage::Held && r.outstanding()));
    assert_eq!(quota.used(Channel::Normal), 0);
    for _ in 0..8 {
        assert!(quota.take(Channel::Normal));
    }
    assert!(!quota.take(Channel::Normal), "eight normal calls in flight");
    for _ in 0..4 {
        assert!(quota.take(Channel::Release), "returns never wait behind normal calls");
    }
    assert!(!quota.take(Channel::Release));
    assert!(quota.take(Channel::File) && quota.take(Channel::File) && !quota.take(Channel::File));
    assert!(!Settlement::Overdue.final_for_call(), "an overdue call keeps its slot");
    for how in [Settlement::NotExecuted, Settlement::Failed, Settlement::Error(NetCode::Busy), DONE] {
        assert!(how.final_for_call());
    }
    quota.give(Channel::Normal);
    assert_eq!(quota.used(Channel::Normal), 7);
}

#[test]
fn u4_outcomes_are_classified_by_the_frozen_table() {
    use NetCode::*;
    use NetKind::*;
    let err = Settlement::Error;
    let starts = [
        (Tailnet, DONE, false, Start::Running),
        (Tailnet, Settlement::NotExecuted, false, Start::Rejected),
        (Tailnet, Settlement::Overdue, false, Start::Unsettled),
        (Tailnet, err(NotInitialized), false, Start::NotCreated(NotInitialized)),
        (Tailnet, err(Limit), false, Start::NotCreated(Limit)),
        (Tailnet, err(InvalidArgument), false, Start::NotCreated(InvalidArgument)),
        (Tailnet, err(AlreadyStarted), false, Start::Fault),
        (Tailnet, err(Internal), false, Start::Fault),
        (Tailnet, err(Timeout), false, Start::Fault),
        (Tailnet, err(Busy), false, Start::Fault),
        (Tailnet, Settlement::Failed, false, Start::Fault),
        (Proxy, DONE, false, Start::Running),
        (Proxy, err(Limit), false, Start::NotCreated(Limit)),
        (Proxy, err(AlreadyStarted), false, Start::Collision),
        (Proxy, err(AlreadyStarted), true, Start::NotCreated(Busy)),
        (Proxy, err(ProxyAuth), false, Start::NotCreated(ProxyAuth)),
        (Proxy, Settlement::Failed, false, Start::NotCreated(Internal)),
        (Proxy, Settlement::Overdue, false, Start::Unsettled),
    ];
    for (kind, how, retried, want) in starts {
        assert_eq!(machine::classify_start(kind, how, retried), want, "{kind:?} start {how:?}");
    }
    let stops = [
        (Tailnet, DONE, Stop::Stopped),
        (Tailnet, err(Busy), Stop::Busy),
        (Tailnet, Settlement::NotExecuted, Stop::Rejected),
        (Tailnet, Settlement::Overdue, Stop::Unsettled),
        (Tailnet, err(Internal), Stop::Fault),
        (Tailnet, Settlement::Failed, Stop::Fault),
        (Proxy, DONE, Stop::Stopped),
        (Proxy, err(Busy), Stop::Busy),
        (Proxy, err(Internal), Stop::Kept),
        (Proxy, Settlement::Failed, Stop::Kept),
    ];
    for (kind, how, want) in stops {
        assert_eq!(machine::classify_stop(kind, how), want, "{kind:?} stop {how:?}");
    }
    let logouts = [
        (DONE, LogoutEnd::Done),
        (err(Internal), LogoutEnd::Failed),
        (err(Timeout), LogoutEnd::Failed),
        (Settlement::NotExecuted, LogoutEnd::Rejected),
        (Settlement::Overdue, LogoutEnd::Unsettled),
        (Settlement::Failed, LogoutEnd::Fault),
    ];
    for (how, want) in logouts {
        assert_eq!(machine::classify_logout(how), want, "logout {how:?}");
    }

    // Applied to the instance table: only a confirmed stop or a start that
    // created nothing removes an instance.
    use Op::*;
    let rows: Vec<(&str, NetKind, Vec<Op>)> = vec![
        ("a stop that is not confirmed keeps the instance", Tailnet, seq(&[&BOUND, &[
            StopSent("a"), StopDone("a", Settlement::Overdue, Stop::Unsettled), Instances(&["a"]),
            Admit(0, OLD, Gate::Refuse(Busy)),
            StopDone("a", Settlement::NotExecuted, Stop::Rejected), Instances(&["a"]), Admit(0, OLD, Gate::Pass),
        ]])),
        ("an unknown stop faults and keeps the identity", Tailnet, seq(&[&BOUND, &[
            StopSent("a"), StopDone("a", Settlement::Failed, Stop::Fault), Fault(true), Instances(&["a"]),
        ]])),
        ("a start that created nothing leaves no instance", Tailnet, vec![
            StartSent(OLD, 0), StartDone("a", err(Limit), Start::NotCreated(Limit)), Instances(&[]), Control(None), Fault(false),
        ]),
        ("an overdue start keeps the network busy until its receipt", Tailnet, vec![
            StartSent(OLD, 0), StartDone("a", Settlement::Overdue, Start::Unsettled), Admit(0, OLD, Gate::Refuse(Busy)),
            StartDone("a", DONE, Start::Running), Admit(0, OLD, Gate::Pass), Control(Some(OLD)),
        ]),
        ("logging out an expired node: an error fails the login, a generic failure faults", Tailnet, seq(&[&BOUND, &[
            LogoutSent("a"), LogoutDone("a", err(Internal), LogoutEnd::Failed), Fault(false), Admit(0, OLD, Gate::Pass),
            LogoutSent("a"), Admit(0, OLD, Gate::Refuse(Busy)),
            LogoutDone("a", Settlement::Failed, LogoutEnd::Fault), Fault(true), Admit(0, OLD, Gate::Refuse(Internal)),
            Instances(&["a"]),
        ]])),
        ("a failed idle stop is not sent again", Tailnet, seq(&[&BOUND, &[
            Leases("a", 0), Idle("a", 60, true),
            StopSent("a"), StopDone("a", err(Internal), Stop::Fault),
            Leases("a", 0), Idle("a", 120, false), Instances(&["a"]),
        ]])),
        ("a proxy is never adopted and never faults", Proxy, vec![
            StartSent("p-1", 0), StartDone("p-1", err(AlreadyStarted), Start::Collision), Instances(&[]),
            StartSent("p-2", 0), StartDone("p-2", DONE, Start::Running),
            StopSent("p-2"), StopDone("p-2", err(Internal), Stop::Kept), Instances(&["p-2"]), Fault(false),
        ]),
    ];
    for (name, kind, ops) in rows {
        run(name, Machine::new(kind), &ops);
    }
}

#[test]
fn u4_retirement_resumes_where_it_stopped() {
    use Op::*;
    use StepIs as S;
    let deleted = |logged_out, generation| -> Vec<Op> {
        vec![
            Next(true, None, Some(S::ClearLogin)),
            Apply(Outcome::StateDeleted),
            Next(true, None, Some(S::ClearLogin)),
            Apply(Outcome::LoginCleared),
            Next(true, None, Some(S::DeleteState)),
            Next(true, None, Some(S::DeleteState)),
            Apply(Outcome::StateDeleted),
            Next(true, None, Some(S::ClearMarker)),
            Next(true, None, Some(S::ClearMarker)),
            Apply(Outcome::MarkerCleared),
            Next(true, None, Some(S::Cleared(logged_out))),
            Next(true, None, None),
            Control(None),
            Admit(generation, NEW, Gate::Pass),
        ]
    };
    let marked: [Op; 4] = [
        Next(false, Some(true), Some(S::WriteMarker)),
        Next(true, Some(true), Some(S::WriteMarker)),
        Apply(Outcome::MarkerWritten),
        Next(false, Some(true), Some(S::Drain)),
    ];
    let rows: Vec<(&str, Machine, Vec<Op>)> = vec![
        ("a running node: marker, drain, logout once, settle, stop, delete, clear", tailnet(), seq(&[
            &BOUND,
            &[Revoke(false), Admit(1, OLD, Gate::Refuse(NetCode::Busy))],
            &marked,
            &[
                Next(true, None, Some(S::Logout("a"))),
                LogoutSent("a"),
                LogoutDone("a", Settlement::NotExecuted, LogoutEnd::Rejected),
                Next(true, None, Some(S::Logout("a"))),
                LogoutSent("a"),
                Next(true, None, Some(S::Wait)),
                LogoutDone("a", Settlement::Overdue, LogoutEnd::Unsettled),
                Next(true, None, Some(S::Wait)),
                LogoutDone("a", DONE, LogoutEnd::Done),
                Next(true, None, Some(S::Settle)),
                Apply(Outcome::Settled),
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                Next(true, None, Some(S::Wait)),
                StopDone("a", DONE, Stop::Stopped),
            ],
            &deleted(true, 1),
        ])),
        ("nothing irreversible happens before the marker is written", tailnet(), seq(&[
            &BOUND,
            &[Revoke(false)],
            &[
                Next(true, Some(true), Some(S::WriteMarker)),
                Next(true, Some(false), Some(S::WriteMarker)),
                Apply(Outcome::LoginCleared),
                Apply(Outcome::LoggedOut(true)),
                Next(true, None, Some(S::WriteMarker)),
                Instances(&["a"]),
            ],
        ])),
        ("a busy stop goes back to draining and does not log out again", tailnet(), seq(&[
            &BOUND,
            &[Revoke(false)],
            &marked,
            &[
                Next(true, None, Some(S::Logout("a"))),
                LogoutSent("a"),
                LogoutDone("a", Settlement::Error(NetCode::Internal), LogoutEnd::Failed),
                Next(true, None, Some(S::Settle)),
                Apply(Outcome::Settled),
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", BUSY, Stop::Busy),
                Next(false, None, Some(S::Drain)),
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", DONE, Stop::Stopped),
            ],
            &deleted(false, 1),
        ])),
        ("node state on disk and nothing running: a temporary start is stopped too", tailnet(), seq(&[
            &[Revoke(false)],
            &marked,
            &[
                Next(true, None, Some(S::CheckState)),
                Next(true, Some(true), Some(S::TempStart)),
                TempStart,
                Next(true, Some(true), Some(S::Wait)),
                StartDone("a", DONE, Start::Running),
                Next(true, Some(true), Some(S::Logout("a"))),
                LogoutSent("a"),
                LogoutDone("a", DONE, LogoutEnd::Done),
                Next(true, None, Some(S::Settle)),
                Apply(Outcome::Settled),
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", BUSY, Stop::Busy),
                Next(true, Some(true), Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", DONE, Stop::Stopped),
            ],
            &deleted(true, 1),
        ])),
        ("a temporary start that created nothing records a failed logout", tailnet(), seq(&[
            &[Revoke(false)],
            &marked,
            &[
                Next(true, Some(true), Some(S::TempStart)),
                TempStart,
                StartDone("a", Settlement::NotExecuted, Start::Rejected),
                Next(true, Some(true), Some(S::TempStart)),
                TempStart,
                StartDone("a", Settlement::Overdue, Start::Unsettled),
                Next(true, Some(true), Some(S::Wait)),
                StartDone("a", Settlement::Error(NetCode::NotInitialized), Start::NotCreated(NetCode::NotInitialized)),
            ],
            &deleted(false, 1),
        ])),
        ("an unknown temporary start faults and keeps the record and the files", tailnet(), seq(&[
            &[Revoke(false)],
            &marked,
            &[
                Next(true, Some(true), Some(S::TempStart)),
                TempStart,
                StartDone("a", Settlement::Error(NetCode::Internal), Start::Fault),
                Next(true, Some(true), Some(S::Fault)),
                Retired(Some(0)),
            ],
        ])),
        ("no state on disk and nothing running: nothing to log out", tailnet(), seq(&[
            &[Revoke(false)],
            &marked,
            &[Next(true, Some(false), Some(S::ClearLogin))],
            &deleted(true, 1)[1..],
        ])),
        ("a start that succeeds after revocation is stopped before any file goes", tailnet(), seq(&[
            &[StartSent(OLD, 0), Revoke(true), Next(true, None, Some(S::WriteMarker)), Apply(Outcome::MarkerWritten)],
            &[
                Next(true, None, Some(S::Wait)),
                StartDone("a", DONE, Start::Running),
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", DONE, Stop::Stopped),
            ],
            &deleted(true, 1),
        ])),
        ("a late old start that created nothing is not a failed logout", tailnet(), seq(&[
            &[StartSent(OLD, 0), Revoke(false)],
            &marked,
            &[
                Next(true, Some(false), Some(S::Wait)),
                StartDone("a", Settlement::Error(NetCode::Limit), Start::NotCreated(NetCode::Limit)),
                Next(true, None, Some(S::CheckState)),
                Next(true, Some(false), Some(S::ClearLogin)),
            ],
            &deleted(true, 1)[1..],
        ])),
        ("an unsettled start outside the stop set keeps retirement out of deletion", tailnet(), seq(&[
            &[
                Revoke(true),
                StartSent(NEW, 1),
                Next(true, None, Some(S::WriteMarker)),
                Apply(Outcome::MarkerWritten),
                Next(true, None, Some(S::Wait)),
                Apply(Outcome::LoginCleared),
                Next(true, None, Some(S::Wait)),
                StartDone("a", Settlement::Error(NetCode::Limit), Start::NotCreated(NetCode::Limit)),
            ],
            &deleted(true, 1),
        ])),
        ("stopped but the deletion failed: it resumes at deletion without starting", tailnet(), seq(&[
            &BOUND,
            &[Revoke(false)],
            &marked,
            &[
                Next(true, Some(true), Some(S::Logout("a"))),
                LogoutSent("a"),
                LogoutDone("a", DONE, LogoutEnd::Done),
                Apply(Outcome::Settled),
                Next(true, Some(true), Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", DONE, Stop::Stopped),
                Next(true, Some(true), Some(S::ClearLogin)),
                Apply(Outcome::LoginCleared),
                Next(true, Some(true), Some(S::DeleteState)),
                Next(true, Some(true), Some(S::DeleteState)),
                Apply(Outcome::StateDeleted),
                Next(true, Some(true), Some(S::ClearMarker)),
                Apply(Outcome::MarkerCleared),
                Next(true, Some(true), Some(S::Cleared(true))),
            ],
        ])),
        ("cleanup at start begins at deletion and blocks the ID until cleared", Machine::startup(), seq(&[
            &[Admit(0, NEW, Gate::Refuse(NetCode::Busy))],
            &deleted(true, 1)[..12],
            &[Admit(0, NEW, Gate::Pass)],
        ])),
        ("a local-only retirement does not log out", tailnet(), seq(&[
            &BOUND,
            &[Revoke(true)],
            &marked,
            &[Next(true, None, Some(S::Stop("a"))), StopSent("a"), StopDone("a", DONE, Stop::Stopped)],
            &deleted(true, 1),
        ])),
        ("a second revocation keeps the record and its earlier generation", tailnet(), seq(&[
            &BOUND,
            &[Revoke(false), Revoke(true), Gen(2), Retired(Some(0))],
            &marked,
            &[Next(true, None, Some(S::Logout("a")))],
        ])),
        ("a logout asked for before R3 joins a local-only record", tailnet(), seq(&[
            &BOUND,
            &[Revoke(true), Revoke(false), Retired(Some(0))],
            &marked,
            &[Next(true, None, Some(S::Logout("a")))],
        ])),
        ("a logout asked for after R3 does not start the node again", tailnet(), seq(&[
            &BOUND,
            &[Revoke(true)],
            &marked,
            &[
                Next(true, None, Some(S::Stop("a"))),
                Revoke(false),
                Gen(2),
                StopSent("a"),
                StopDone("a", BUSY, Stop::Busy),
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", DONE, Stop::Stopped),
            ],
            &deleted(true, 2),
        ])),
        ("an unknown stop in R4 faults and keeps the record and the files", tailnet(), seq(&[
            &BOUND,
            &[Revoke(true)],
            &marked,
            &[
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                Next(true, None, Some(S::Wait)),
                StopDone("a", Settlement::Failed, Stop::Fault),
                Next(true, None, Some(S::Fault)),
                Apply(Outcome::LoginCleared),
                Next(true, None, Some(S::Fault)),
                Retired(Some(0)),
                Instances(&["a"]),
                Admit(1, OLD, Gate::Refuse(NetCode::Internal)),
            ],
        ])),
        ("a logout answered with a generic failure faults and keeps the files", tailnet(), seq(&[
            &BOUND,
            &[Revoke(false)],
            &marked,
            &[
                Next(true, None, Some(S::Logout("a"))),
                LogoutSent("a"),
                LogoutDone("a", Settlement::Failed, LogoutEnd::Fault),
                Fault(true),
                Next(true, None, Some(S::Fault)),
                Apply(Outcome::Settled),
                Apply(Outcome::LoginCleared),
                Next(true, Some(false), Some(S::Fault)),
                Instances(&["a"]),
                Retired(Some(0)),
            ],
        ])),
        ("a busy stop after the first drain does not add a logout asked for later", tailnet(), seq(&[
            &BOUND,
            &[Revoke(true)],
            &marked,
            &[
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", BUSY, Stop::Busy),
                Revoke(false),
                Next(false, None, Some(S::Drain)),
                Next(true, None, Some(S::Stop("a"))),
                StopSent("a"),
                StopDone("a", DONE, Stop::Stopped),
            ],
            &deleted(true, 2),
        ])),
        ("a fault before retirement still writes the marker, then stops", tailnet(), seq(&[
            &BOUND,
            &[
                StopSent("a"),
                StopDone("a", Settlement::Error(NetCode::Internal), Stop::Fault),
                Revoke(false),
                Next(true, None, Some(S::WriteMarker)),
                Apply(Outcome::MarkerWritten),
                Next(true, None, Some(S::Fault)),
            ],
        ])),
        ("a proxy waits for an unsettled stop before the next one", Machine::new(NetKind::Proxy), vec![
            StartSent("p-1", 0),
            StartDone("p-1", DONE, Start::Running),
            StartSent("p-2", 0),
            StartDone("p-2", DONE, Start::Running),
            Revoke(false),
            Next(true, None, Some(S::Stop("p-1"))),
            StopSent("p-1"),
            StopDone("p-1", Settlement::Overdue, Stop::Unsettled),
            Next(true, None, Some(S::Wait)),
            Next(true, None, Some(S::Wait)),
            StopDone("p-1", BUSY, Stop::Busy),
            Next(false, None, Some(S::Drain)),
            Next(true, None, Some(S::Stop("p-1"))),
            StopSent("p-1"),
            StopDone("p-1", DONE, Stop::Stopped),
            Next(true, None, Some(S::Stop("p-2"))),
        ]),
        ("a proxy stops every instance, one by one", Machine::new(NetKind::Proxy), vec![
            StartSent("p-1", 0),
            StartDone("p-1", DONE, Start::Running),
            StartSent("p-2", 0),
            StartDone("p-2", DONE, Start::Running),
            Revoke(false),
            Next(false, None, Some(S::Drain)),
            Next(true, None, Some(S::Stop("p-1"))),
            StopSent("p-1"),
            StopDone("p-1", DONE, Stop::Stopped),
            Next(true, None, Some(S::Stop("p-2"))),
            StopSent("p-2"),
            StopDone("p-2", BUSY, Stop::Busy),
            Next(false, None, Some(S::Drain)),
            Next(true, None, Some(S::Stop("p-2"))),
            StopSent("p-2"),
            StopDone("p-2", DONE, Stop::Stopped),
            Next(true, None, Some(S::Cleared(true))),
            Retired(None),
        ]),
    ];
    for (name, m, ops) in rows {
        run(name, m, &ops);
    }

    let mut m = tailnet();
    assert!(m.absent(false, false));
    assert!(!m.absent(true, false) && !m.absent(false, true));
    m.start_sent("a", 0, 1, None, Duration::ZERO);
    assert!(!m.absent(false, false));
    assert!(Machine::new(NetKind::Proxy).absent(true, true));
}

#[test]
fn u4_login_follows_watermarks_credentials_and_samples() {
    use Op::*;
    let rows: Vec<(&str, Vec<Op>)> = vec![
        ("a larger attempt replaces the hold; smaller ones arriving late are cancelled", vec![
            Begin(1, Ok(())),
            Begin(2, Ok(())),
            Current(1, false),
            Current(2, true),
            Begin(1, Err(NetCode::Cancelled)),
            End(1),
            Current(2, true),
            End(2),
            Current(2, false),
            Begin(2, Err(NetCode::Cancelled)),
            Begin(3, Ok(())),
        ]),
        ("an end that arrives before its begin cancels it", vec![
            End(5),
            Begin(5, Err(NetCode::Cancelled)),
            Begin(4, Err(NetCode::Cancelled)),
            Begin(6, Ok(())),
        ]),
        ("revocation ends every attempt seen so far", vec![
            Begin(4, Ok(())),
            Revoke(false),
            Current(4, false),
            Begin(4, Err(NetCode::Cancelled)),
            Begin(5, Ok(())),
        ]),
        ("only samples sent after the attempt prepared its instance may complete it", vec![
            Begin(1, Ok(())),
            Ticket(None),
            Sampled(None, RUNNING, false),
            Sampling(2, false),
            Sampling(1, true),
            Ticket(Some(1)),
            Sampled(Some(1), EXPIRED, false),
            Sampled(Some(1), KEY_PAST, false),
            Sampled(Some(1), NEEDS_LOGIN, false),
            Sampled(Some(1), APPROVAL, false),
            Completed(None),
            Sampled(Some(1), RUNNING, true),
            Completed(Some(1)),
        ]),
        ("a sample of an earlier attempt never completes the current one", vec![
            Begin(1, Ok(())),
            Sampling(1, true),
            Ticket(Some(1)),
            Begin(2, Ok(())),
            Ticket(None),
            Sampled(Some(1), RUNNING, false),
            Sampling(2, true),
            Ticket(Some(2)),
            End(2),
            Sampled(Some(2), RUNNING, false),
            Completed(None),
        ]),
    ];
    for (name, ops) in rows {
        run(name, tailnet(), &ops);
    }

    let mut m = tailnet();
    m.login_begin(1, prepared(), Duration::from_secs(5)).unwrap();
    assert!(m.hold_active(Duration::from_secs(604)) && !m.hold_active(Duration::from_secs(605)));

    // The prepared identity is compared with the stored record.
    type Change = (&'static str, fn(&mut Prepared), Result<(), NetCode>);
    let changes: [Change; 7] = [
        ("unchanged", |_| {}, Ok(())),
        ("revision", |p| p.revision += 1, Err(NetCode::RouteChanged)),
        ("rebuilt under the same ID", |p| p.epoch = 0, Err(NetCode::RouteChanged)),
        ("control", |p| p.control = NEW.into(), Err(NetCode::RouteChanged)),
        ("another network", |p| p.network = "b".into(), Err(NetCode::RouteChanged)),
        ("became a proxy", |p| p.tailnet = false, Err(NetCode::RouteChanged)),
        ("invalid control", |p| p.invalid_control = true, Err(NetCode::RouteChanged)),
    ];
    for (name, change, want) in changes {
        let mut stored = prepared();
        change(&mut stored);
        assert_eq!(machine::check_prepared(&prepared(), &stored), want, "{name}");
    }
    let mut proxy = prepared();
    proxy.tailnet = false;
    assert_eq!(machine::check_prepared(&proxy, &proxy), Err(NetCode::RouteChanged));
    let mut invalid = prepared();
    invalid.control = "https://user@control.example".into();
    assert_eq!(machine::check_prepared(&invalid, &invalid), Err(NetCode::RouteChanged));
    let mut flagged = prepared();
    flagged.invalid_control = true;
    assert_eq!(machine::check_prepared(&flagged, &flagged), Err(NetCode::RouteChanged));

    // The step after starting, from the attempt's latest sample.
    let steps = [
        (None, LoginStep::Sample),
        (Some(STARTING), LoginStep::Sample),
        (Some(status(NodeState::NoState, false, 0, false)), LoginStep::Sample),
        (Some(NEEDS_LOGIN), LoginStep::FetchUrl),
        (Some(LOGGED_OUT), LoginStep::FetchUrl),
        (Some(EXPIRED), LoginStep::Relogin),
        (Some(KEY_PAST), LoginStep::Relogin),
        (Some(RUNNING), LoginStep::Done),
        (Some(KEY_FUTURE), LoginStep::Done),
        (Some(APPROVAL), LoginStep::AwaitApproval),
    ];
    for (s, want) in steps {
        assert_eq!(machine::login_step(s.as_ref(), NOW), want, "{s:?}");
    }
    assert_eq!(machine::after_logout(&NEEDS_LOGIN), Ok(()));
    assert_eq!(machine::after_logout(&LOGGED_OUT), Ok(()));
    assert_eq!(machine::after_logout(&EXPIRED), Err(NetCode::NotReady));
    assert_eq!(machine::after_logout(&STARTING), Err(NetCode::NotReady));
}

#[test]
fn u4_idle_and_reclaim_stop_only_unclaimed_instances() {
    let secs = Duration::from_secs;
    // kind, hold until, leases, busy at, revision now, retiring, unsettled, now, stop
    type Row = (NetKind, Option<u64>, Option<u32>, u64, i32, bool, bool, u64, bool);
    let rows: [Row; 12] = [
        (NetKind::Tailnet, None, Some(0), 0, 1, false, false, 60, true),
        (NetKind::Tailnet, None, Some(0), 0, 1, false, false, 59, false),
        (NetKind::Tailnet, None, Some(0), 30, 1, false, false, 60, false),
        (NetKind::Tailnet, None, Some(2), 0, 1, false, false, 600, false),
        (NetKind::Tailnet, None, None, 0, 1, false, false, 600, false),
        (NetKind::Tailnet, Some(120), Some(0), 0, 1, false, false, 100, false),
        (NetKind::Tailnet, Some(120), Some(0), 0, 1, false, false, 120, true),
        (NetKind::Tailnet, None, Some(0), 0, 1, true, false, 600, false),
        (NetKind::Tailnet, None, Some(0), 0, 1, false, true, 600, false),
        (NetKind::Proxy, None, Some(0), 0, 2, false, false, 1, true),
        (NetKind::Proxy, None, Some(1), 0, 2, false, false, 1, false),
        (NetKind::Proxy, None, Some(0), 0, 1, false, false, 1, false),
    ];
    for (n, (kind, hold, leases, busy, revision, retiring, unsettled, now, want)) in
        rows.into_iter().enumerate()
    {
        let mut m = Machine::new(kind);
        m.start_sent("i", 0, 1, None, secs(busy));
        if !unsettled {
            m.start_settled("i", DONE, false);
        }
        m.sampled("i", leases, secs(busy));
        if let Some(until) = hold {
            m.login_begin(1, prepared(), Duration::ZERO).unwrap();
            m.hold.as_mut().unwrap().deadline = secs(until);
        }
        if retiring {
            m.revoke(true);
        }
        assert_eq!(m.idle("i", secs(now), revision), want, "idle row {n}");
    }
    // A refresh that finds no lease does not postpone the idle stop; one
    // that finds a lease, a use or the end of a login does.
    let mut m = tailnet();
    m.start_sent("a", 0, 1, None, secs(0));
    m.start_settled("a", DONE, false);
    m.sampled("a", Some(0), secs(50));
    assert!(m.idle("a", secs(60), 1));
    m.sampled("a", Some(1), secs(50));
    m.sampled("a", Some(0), secs(55));
    assert!(!m.idle("a", secs(100), 1) && m.idle("a", secs(110), 1));
    m.touch("a", secs(110));
    assert!(!m.idle("a", secs(169), 1));
    m.login_begin(1, prepared(), secs(0)).unwrap();
    m.login_end(1, secs(700));
    assert!(!m.idle("a", secs(759), 1) && m.idle("a", secs(760), 1));
    assert_eq!(m.instance("a").map(|i| i.phase), Some(Phase::Running));

    // Reclaiming for capacity takes only instances nobody waits for.
    let base = Candidate {
        hold: false,
        waiters: false,
        work: false,
        sampled_idle: true,
        fault: false,
        unsettled: false,
    };
    let rows: [(Candidate, bool); 7] = [
        (base, true),
        (Candidate { hold: true, ..base }, false),
        (Candidate { waiters: true, ..base }, false),
        (Candidate { work: true, ..base }, false),
        (Candidate { sampled_idle: false, ..base }, false),
        (Candidate { fault: true, ..base }, false),
        (Candidate { unsettled: true, ..base }, false),
    ];
    for (n, (c, want)) in rows.into_iter().enumerate() {
        assert_eq!(c.reclaimable(), want, "reclaim row {n}");
    }
}

#[test]
fn node_status_samples_parse_as_the_bridge_reports_them() {
    let sample = machine::parse_status(
        r#"{"id":"a","state":"Running","ips":["100.64.0.2"],"tailnet":"t","loginName":"u",
            "keyExpiry":1700000000,"expired":false,"haveNodeKey":true,"leases":3}"#,
    )
    .unwrap();
    assert_eq!(sample.leases, 3);
    assert_eq!(
        sample.status,
        NodeStatus {
            state: NodeState::Running,
            self_expired: false,
            key_expiry: 1_700_000_000,
            ever_logged_in: true,
            identified: true,
        }
    );
    let bare = machine::parse_status(r#"{"state":"NeedsLogin"}"#).unwrap();
    assert_eq!(bare.leases, 0);
    assert_eq!(bare.status, status(NodeState::NeedsLogin, false, 0, false));
    assert_eq!(
        machine::parse_status(r#"{"state":"Stopped"}"#).unwrap().status.state,
        NodeState::Other
    );
    assert_eq!(machine::parse_status("[]"), None);
    assert_eq!(machine::parse_status("not json"), None);
}

// ---- U5: login attempts of the kernel's login flow ----

use moke_domain::network::login::{self, Attempt, Change, End, Flow, LIFETIME, LoginUrl};
use moke_domain::network::machine::Completion;

type Login = Attempt<NetCode>;
type LoginEvent = login::Event<NetCode>;

const BEGUN: Duration = Duration::from_secs(100);
const PAGE: &str = "https://login.example/a";

fn page(url: &str) -> LoginUrl {
    LoginUrl::new(url)
}

fn completion(attempt: u64) -> Completion {
    Completion {
        attempt,
        prepared: prepared(),
    }
}

/// One input to an attempt of network "a" numbered 1, or one expectation.
#[derive(Clone, Debug)]
enum L {
    Step(LoginEvent, Change),
    At(Option<login::Stage>),
    Ends(Option<End<NetCode>>),
    Shows(Option<Flow>),
    Reason(Option<NetCode>),
    Samples(bool),
    /// A status sample: whether it calls for a page now.
    Fetch(NodeStatus, bool),
    /// The page is offered for opening unasked, but does not arrive.
    Lost(u64, Option<&'static str>),
    /// The page handed out for this attempt, unasked or not.
    Take(u64, bool, Option<&'static str>),
    /// The deadline passed and nobody told the attempt yet.
    Frozen,
}

fn drive(name: &str, ops: &[L]) -> Login {
    let mut a = Login::new("a", 1, BEGUN);
    for (n, op) in ops.iter().enumerate() {
        let at = format!("{name}, step {n}: {op:?}");
        match op {
            L::Step(event, want) => assert_eq!(a.step(event.clone()), *want, "{at}"),
            L::At(want) => assert_eq!(a.stage(), *want, "{at}"),
            L::Ends(want) => assert_eq!(a.end(), want.as_ref(), "{at}"),
            L::Shows(want) => assert_eq!(a.flow(), *want, "{at}"),
            L::Reason(want) => assert_eq!(a.failure(), want.as_ref(), "{at}"),
            L::Samples(want) => assert_eq!(a.samples(), *want, "{at}"),
            L::Fetch(status, want) => assert_eq!(a.ask(status, NOW, BEGUN), *want, "{at}"),
            L::Lost(attempt, want) => {
                assert_eq!(a.url(*attempt, true, BEGUN).as_deref(), *want, "{at}");
            }
            L::Take(attempt, auto, want) => {
                let url = a.url(*attempt, *auto, BEGUN);
                assert_eq!(url.as_deref(), *want, "{at}");
                if *auto && url.is_some() {
                    a.given();
                }
            }
            L::Frozen => {
                let late = BEGUN + LIFETIME;
                assert!(!a.overdue(late - Duration::from_nanos(1)), "{at}");
                assert!(a.overdue(late), "{at}");
                assert!(!a.ask(&NEEDS_LOGIN, NOW, late), "{at}");
                assert_eq!(a.url(1, true, late), None, "{at}");
                assert_eq!(a.url(1, false, late), None, "{at}");
            }
        }
    }
    a
}

fn lseq(parts: &[&[L]]) -> Vec<L> {
    parts.concat()
}

fn saved() -> LoginEvent {
    login::Event::Saved {
        control: prepared().control,
    }
}

fn to_preparing() -> Vec<L> {
    vec![L::Step(saved(), Change::Moved)]
}

fn to_starting() -> Vec<L> {
    let mut ops = to_preparing();
    ops.push(L::Step(login::Event::Prepared(prepared()), Change::Moved));
    ops
}

/// Started: `None` when the start never asked for a page, else the page it got.
fn to_browser(start: Option<&str>) -> Vec<L> {
    let mut ops = to_starting();
    ops.push(L::Step(login::Event::Started(start.map(page)), Change::Moved));
    ops
}

#[test]
fn u5_a_login_attempt_saves_prepares_starts_and_waits_for_the_browser() {
    use L::*;
    use login::Event as E;
    use login::Stage::*;
    assert_eq!(LIFETIME, Duration::from_secs(600));
    assert_eq!(login::SAMPLE_EVERY, Duration::from_secs(2));
    assert_eq!(Login::new("a", 1, BEGUN).deadline(), BEGUN + LIFETIME);
    let browser = Some(Flow::Browser { auto_open: 1 });
    let rows: Vec<(&str, Vec<L>)> = vec![
        ("a browser login completes from a sample of this attempt", vec![
            At(Some(Saving)),
            Shows(None),
            Samples(false),
            Step(saved(), Change::Moved),
            At(Some(Preparing)),
            Shows(Some(Flow::Busy)),
            Step(E::Prepared(prepared()), Change::Moved),
            At(Some(Starting)),
            Shows(Some(Flow::Busy)),
            Samples(false),
            Fetch(NEEDS_LOGIN, false),
            Step(E::Started(Some(page(PAGE))), Change::Moved),
            At(Some(Browser)),
            Shows(browser),
            Samples(true),
            // The start steps already brought a page: the sampler never asks.
            Fetch(NEEDS_LOGIN, false),
            Take(1, true, Some(PAGE)),
            Take(1, true, None),
            Take(1, false, Some(PAGE)),
            Take(1, false, Some(PAGE)),
            Take(2, false, None),
            Step(E::Completed(completion(1)), Change::Ended),
            Ends(Some(End::Completed)),
            Shows(None),
            Samples(false),
            Take(1, false, None),
        ]),
        ("a start that never asked for a page waits, and the sampler asks once when login is needed", lseq(&[
            &to_browser(None),
            &[
                At(Some(Browser)),
                Shows(Some(Flow::Busy)),
                Take(1, false, None),
                Step(E::Started(Some(page(PAGE))), Change::Ignored),
                Step(E::Failed(NetCode::Internal), Change::Ignored),
                Fetch(STARTING, false),
                Fetch(APPROVAL, false),
                Fetch(RUNNING, false),
                Fetch(LOGGED_OUT, true),
                Fetch(NEEDS_LOGIN, false),
                Shows(Some(Flow::Busy)),
                Step(E::Started(Some(page(PAGE))), Change::Moved),
                Shows(browser),
                Fetch(NEEDS_LOGIN, false),
                Step(E::Started(Some(page("https://login.example/b"))), Change::Ignored),
                Take(1, true, Some(PAGE)),
                Take(1, true, None),
                Take(1, false, Some(PAGE)),
                Step(E::Completed(completion(1)), Change::Ended),
                Ends(Some(End::Completed)),
            ],
        ])),
        ("a page the start asked for may come back empty; the attempt never asks again", lseq(&[
            &to_browser(Some("")),
            &[
                At(Some(Browser)),
                Shows(Some(Flow::Busy)),
                Fetch(NEEDS_LOGIN, false),
                Fetch(LOGGED_OUT, false),
                Take(1, false, None),
                Step(E::Started(Some(page(PAGE))), Change::Ignored),
                Step(E::Failed(NetCode::Internal), Change::Ignored),
                Step(E::Completed(completion(1)), Change::Ended),
                Ends(Some(End::Completed)),
            ],
        ])),
        ("an empty page from the sampler leaves the attempt waiting without asking again", lseq(&[
            &to_browser(None),
            &[
                Fetch(NEEDS_LOGIN, true),
                Step(E::Started(Some(page(""))), Change::Moved),
                Shows(Some(Flow::Busy)),
                Fetch(NEEDS_LOGIN, false),
                Take(1, false, None),
                At(Some(Browser)),
            ],
        ])),
        ("a request for a page that certainly never ran is made again", lseq(&[
            &to_browser(None),
            &[
                Step(E::Started(None), Change::Ignored),
                Fetch(NEEDS_LOGIN, true),
                Fetch(NEEDS_LOGIN, false),
                Step(E::Started(None), Change::Moved),
                At(Some(Browser)),
                Shows(Some(Flow::Busy)),
                Fetch(NEEDS_LOGIN, true),
                Step(E::Started(Some(page(PAGE))), Change::Moved),
                Shows(browser),
                Step(E::Started(None), Change::Ignored),
                Fetch(NEEDS_LOGIN, false),
                Take(1, true, Some(PAGE)),
            ],
        ])),
        ("an expiry found out while waiting calls for a page too, by way of a logout", lseq(&[
            &to_browser(None),
            &[
                Fetch(EXPIRED, true),
                Fetch(EXPIRED, false),
                Step(E::Started(Some(page(PAGE))), Change::Moved),
                Shows(browser),
                Fetch(EXPIRED, false),
            ],
        ])),
        ("a page that did not reach whoever opens it by itself is still to be given", lseq(&[
            &to_browser(Some(PAGE)),
            &[
                Lost(1, Some(PAGE)),
                Take(1, true, Some(PAGE)),
                Lost(1, None),
                Take(1, false, Some(PAGE)),
            ],
        ])),
        ("past the deadline nothing is asked or handed out, but a completion counts", lseq(&[
            &to_browser(None),
            &[
                Frozen,
                Fetch(NEEDS_LOGIN, true),
                Step(E::Started(Some(page(PAGE))), Change::Moved),
                Frozen,
                Take(1, true, Some(PAGE)),
                Step(E::Completed(completion(1)), Change::Ended),
                Ends(Some(End::Completed)),
            ],
        ])),
        ("a node that already runs completes the attempt while it starts", lseq(&[
            &to_starting(),
            &[
                Step(E::Completed(completion(1)), Change::Ended),
                Ends(Some(End::Completed)),
                Step(E::Started(None), Change::Ignored),
                Shows(None),
            ],
        ])),
    ];
    for (name, ops) in rows {
        drive(name, &ops);
    }
}

#[test]
fn u5_an_auth_key_loses_the_space_pasted_around_it() {
    // The platform's own notion of white space, which counts the no-break
    // spaces and not the next-line control.
    for (raw, key) in [
        ("key-1", "key-1"),
        (" \t\r\nkey-1\n", "key-1"),
        ("\u{a0}\u{202f}key 1\u{2007}\u{3000}", "key 1"),
        ("\u{1c}key-1\u{1f}", "key-1"),
        ("\u{85}key-1", "\u{85}key-1"),
        (" \u{a0} ", ""),
    ] {
        assert_eq!(login::auth_key(raw), key, "{raw:?}");
    }
}

#[test]
fn u5_only_what_the_network_bridge_accepts_starts_a_node() {
    let long = |n: usize| "a".repeat(n);
    for (name, key, ok) in [
        ("", "", true),
        ("  ", "key-1", true),
        ("moke-phone", "", true),
        (&*long(63), &*long(4096), true),
        (&long(64), "", false),
        ("my phone", "", false),
        ("a.b", "", false),
        ("a/b", "", false),
        ("a\\b", "", false),
        ("a\n", "", false),
        ("", "key 1", false),
        ("", "key\0", false),
        ("", &long(4097), false),
    ] {
        assert_eq!(login::startable(name, key), ok, "{name:?} {key:?}");
    }
}

#[test]
fn u5_a_login_attempt_ends_in_one_of_four_ways_or_by_a_failure() {
    use L::*;
    use login::Event as E;
    use login::Stage::*;
    let live: [(login::Stage, Vec<L>); 4] = [
        (Saving, vec![]),
        (Preparing, to_preparing()),
        (Starting, to_starting()),
        (Browser, to_browser(Some(PAGE))),
    ];
    // Whatever ended the attempt, nothing afterwards changes it.
    let after = || {
        vec![
            Step(E::Cancel, Change::Ignored),
            Step(E::Revoke, Change::Ignored),
            Step(E::Tick(BEGUN + LIFETIME * 2), Change::Ignored),
            Step(saved(), Change::Ignored),
            Step(E::SaveFailed, Change::Ignored),
            Step(E::Prepared(prepared()), Change::Ignored),
            Step(E::Started(Some(page(PAGE))), Change::Ignored),
            Step(E::Started(None), Change::Ignored),
            Step(E::Failed(NetCode::Internal), Change::Ignored),
            Step(E::Completed(completion(1)), Change::Ignored),
            Fetch(NEEDS_LOGIN, false),
            Take(1, false, None),
            Samples(false),
        ]
    };
    for (stage, prefix) in &live {
        let ends: [(LoginEvent, End<NetCode>); 3] = [
            (E::Cancel, End::Cancelled),
            (E::Revoke, End::Revoked),
            (E::Tick(BEGUN + LIFETIME), End::TimedOut),
        ];
        for (event, end) in ends {
            let name = format!("{stage:?} then {event:?}");
            let ops = lseq(&[
                prefix,
                &[
                    Step(E::Tick(BEGUN + LIFETIME - Duration::from_nanos(1)), Change::Ignored),
                    At(Some(*stage)),
                    Step(event, Change::Ended),
                    Ends(Some(end)),
                    Shows(None),
                    Reason(None),
                ],
                &after(),
            ]);
            drive(&name, &ops);
        }
        // Completion: only once the attempt prepared its identity.
        let completes = matches!(stage, Starting | Browser);
        let name = format!("{stage:?} then a completion");
        let applies = if completes { Change::Ended } else { Change::Ignored };
        let mut ops = lseq(&[prefix, &[Step(E::Completed(completion(1)), applies)]]);
        if completes {
            ops.extend([Ends(Some(End::Completed)), Shows(None)]);
            ops.extend(after());
        } else {
            ops.push(At(Some(*stage)));
        }
        drive(&name, &ops);
        // A failure: of the save, the preparation, the start, or the page the sampler asked for.
        let name = format!("{stage:?} then a failure");
        let ops = match stage {
            Saving => lseq(&[
                prefix,
                &[
                    Step(E::Failed(NetCode::Internal), Change::Ignored),
                    Step(E::SaveFailed, Change::Ended),
                    Ends(Some(End::Unsaved)),
                    Shows(None),
                ],
                &after(),
            ]),
            Preparing | Starting => lseq(&[
                prefix,
                &[
                    Step(E::SaveFailed, Change::Ignored),
                    Step(E::Failed(NetCode::NotReady), Change::Ended),
                    Ends(Some(End::Failed(NetCode::NotReady))),
                    Shows(Some(Flow::Failed)),
                    Reason(Some(NetCode::NotReady)),
                ],
            ]),
            Browser => lseq(&[
                &to_browser(None),
                &[
                    Step(E::Failed(NetCode::Internal), Change::Ignored),
                    Fetch(NEEDS_LOGIN, true),
                    Step(E::Failed(NetCode::Timeout), Change::Ended),
                    Ends(Some(End::Failed(NetCode::Timeout))),
                    Shows(Some(Flow::Failed)),
                ],
            ]),
        };
        drive(&name, &ops);
    }
}

#[test]
fn u5_late_foreign_and_out_of_turn_results_change_nothing() {
    use L::*;
    use login::Event as E;
    type Redirect = (&'static str, fn(&mut Prepared));
    // The prepared identity must be the network this attempt saved.
    let redirects: [Redirect; 3] = [
        ("another network", |p| p.network = "b".into()),
        ("a proxy", |p| p.tailnet = false),
        ("another control server", |p| p.control = NEW.into()),
    ];
    for (name, change) in redirects {
        let mut p = prepared();
        change(&mut p);
        drive(name, &lseq(&[
            &to_preparing(),
            &[
                Step(E::Prepared(p), Change::Ended),
                Ends(Some(End::Failed(NetCode::RouteChanged))),
                Shows(Some(Flow::Failed)),
            ],
        ]));
    }
    // A newer revision and epoch are what preparing writes; a completion must carry them.
    let mut newer = prepared();
    newer.revision += 1;
    newer.epoch += 1;
    let rows: Vec<(&str, Vec<L>)> = vec![
        ("preparing writes a newer revision; only a completion carrying it counts", lseq(&[
            &to_preparing(),
            &[
                Step(E::Prepared(newer.clone()), Change::Moved),
                Step(E::Started(Some(page(PAGE))), Change::Moved),
                Step(E::Completed(completion(1)), Change::Ignored),
                Step(
                    E::Completed(Completion { attempt: 2, prepared: newer.clone() }),
                    Change::Ignored,
                ),
                At(Some(login::Stage::Browser)),
                Step(E::Completed(Completion { attempt: 1, prepared: newer }), Change::Ended),
                Ends(Some(End::Completed)),
            ],
        ])),
        ("cancelled while preparing: the late preparation and its failure do nothing", lseq(&[
            &to_preparing(),
            &[
                Step(E::Cancel, Change::Ended),
                Step(E::Prepared(prepared()), Change::Ignored),
                Step(E::Failed(NetCode::Internal), Change::Ignored),
                Ends(Some(End::Cancelled)),
                Shows(None),
            ],
        ])),
        ("cancelled while starting: a late page or failure does nothing", lseq(&[
            &to_starting(),
            &[
                Step(E::Cancel, Change::Ended),
                Step(E::Started(Some(page(PAGE))), Change::Ignored),
                Step(E::Failed(NetCode::Internal), Change::Ignored),
                Take(1, true, None),
                Take(1, false, None),
                Shows(None),
            ],
        ])),
        ("revoked while waiting: the page is gone", lseq(&[
            &to_browser(Some(PAGE)),
            &[
                Step(E::Revoke, Change::Ended),
                Take(1, true, None),
                Take(1, false, None),
                Step(E::Completed(completion(1)), Change::Ignored),
                Ends(Some(End::Revoked)),
            ],
        ])),
        ("results out of turn", vec![
            Step(E::Prepared(prepared()), Change::Ignored),
            Step(E::Started(Some(page(PAGE))), Change::Ignored),
            At(Some(login::Stage::Saving)),
            Step(saved(), Change::Moved),
            Step(saved(), Change::Ignored),
            Step(E::Started(Some(page(PAGE))), Change::Ignored),
            At(Some(login::Stage::Preparing)),
            Step(E::Prepared(prepared()), Change::Moved),
            Step(E::Prepared(prepared()), Change::Ignored),
            At(Some(login::Stage::Starting)),
            Step(E::Started(Some(page(PAGE))), Change::Moved),
            Step(E::Started(Some(page("https://login.example/b"))), Change::Ignored),
            Take(1, false, Some(PAGE)),
        ]),
    ];
    for (name, ops) in rows {
        drive(name, &ops);
    }
}

#[test]
fn u5_a_failure_stays_shown_until_dismissed_and_the_page_never_prints() {
    use L::*;
    use login::Event as E;
    for dismiss in [E::Cancel, E::Revoke] {
        drive(&format!("dismissed by {dismiss:?}"), &lseq(&[
            &to_preparing(),
            &[
                Step(E::Failed(NetCode::Internal), Change::Ended),
                Step(E::Tick(BEGUN + LIFETIME), Change::Ignored),
                Shows(Some(Flow::Failed)),
                Reason(Some(NetCode::Internal)),
                Step(dismiss, Change::Moved),
                Shows(None),
                Reason(None),
                Ends(Some(End::Failed(NetCode::Internal))),
                Step(E::Cancel, Change::Ignored),
                Step(E::Revoke, Change::Ignored),
            ],
        ]));
    }
    drive("a failed save shows nothing to dismiss", &[
        Step(E::SaveFailed, Change::Ended),
        Shows(None),
        Reason(None),
        Step(E::Cancel, Change::Ignored),
    ]);
    let waiting = drive("waiting", &to_browser(Some(PAGE)));
    for printed in [
        format!("{waiting:?}"),
        format!("{:?}", LoginEvent::Started(Some(page(PAGE)))),
        format!("{:?}", LoginEvent::Started(Some(page(PAGE)))),
    ] {
        assert!(!printed.contains("login.example"), "{printed}");
    }
}

// ---- U6: tailnet phases, the check before connecting, recovery ----

use moke_domain::network::view::{self, Facts, Preflight, TailnetPhase};
use moke_domain::{
    EffectiveTarget, MissingReference, RouteAuth, RouteCatalogKind, RouteDecision, RouteEndpoint,
    RouteHost, RouteNetwork, RouteNetworkConfig,
};

fn phase_named(name: &str) -> TailnetPhase {
    use TailnetPhase::*;
    match name {
        "CHECKING" => Checking,
        "NOT_LOGGED_IN" => NotLoggedIn,
        "CONNECTING" => Connecting,
        "WAITING_BROWSER" => WaitingBrowser,
        "WAITING_APPROVAL" => WaitingApproval,
        "EXPIRED" => Expired,
        "LOGGED_IN" => LoggedIn,
        "ACTIVE" => Active,
        other => panic!("unknown phase {other}"),
    }
}

const fn facts(running: bool, expired: bool, marker: Marker, elsewhere: bool) -> Facts {
    Facts {
        running,
        status: None,
        expired,
        marker,
        elsewhere,
    }
}

#[test]
fn u6_tailnet_phases_follow_the_frozen_table() {
    let mut count = 0;
    for line in rows(include_str!("fixtures/network/phases.tsv")) {
        let fields = line.split('\t').collect::<Vec<_>>();
        let [status, flow, remembered, marker, persisted, want] = fields[..] else {
            panic!("{line:?}");
        };
        let node = (status != "-").then(|| {
            let state = match status.split('+').next().unwrap() {
                "Running" => NodeState::Running,
                "NeedsLogin" => NodeState::NeedsLogin,
                "NeedsMachineAuth" => NodeState::NeedsMachineAuth,
                "Starting" => NodeState::Starting,
                other => panic!("unknown state {other}"),
            };
            NodeStatus {
                state,
                self_expired: status.ends_with("+expired"),
                key_expiry: 0,
                ever_logged_in: status.ends_with("+ever"),
                identified: false,
            }
        });
        let flow = match flow {
            "-" => None,
            "busy" => Some(Flow::Busy),
            "url" => Some(Flow::Browser { auto_open: 1 }),
            "idle" => Some(Flow::Failed),
            other => panic!("unknown flow {other}"),
        };
        let marker = match marker {
            "-" => Marker::Unread,
            "0" => Marker::Absent,
            "1" => Marker::Present,
            other => panic!("unknown marker {other}"),
        };
        let facts = Facts {
            status: node,
            ..facts(node.is_some(), remembered == "1", marker, false)
        };
        assert_eq!(view::phase(&facts, flow, persisted == "1", NOW), phase_named(want), "{line}");
        count += 1;
    }
    assert_eq!(count, 8 * 4 * 2 * 3 * 2);

    use TailnetPhase::*;
    let running = |status| Facts {
        status: Some(status),
        ..facts(true, false, Marker::Present, false)
    };
    // Expiry is judged as dialing judges it: a key expiry already past
    // counts even while the node's own flag is clear.
    assert_eq!(view::phase(&running(KEY_PAST), None, true, NOW), Expired);
    assert_eq!(view::phase(&running(KEY_FUTURE), None, true, NOW), Active);
    assert_eq!(view::phase(&running(KEY_PAST), Some(Flow::Busy), true, NOW), Connecting);
    // An identity bound to another control server says nothing about the
    // stored network: it reads as not logged in.
    let elsewhere = Facts {
        elsewhere: true,
        ..running(RUNNING)
    };
    let expired_elsewhere = Facts {
        expired: true,
        status: None,
        ..elsewhere
    };
    for f in [elsewhere, expired_elsewhere] {
        assert_eq!(view::phase(&f, None, true, NOW), NotLoggedIn, "{f:?}");
        assert_eq!(view::phase(&f, Some(Flow::Failed), true, NOW), NotLoggedIn, "{f:?}");
        assert_eq!(view::phase(&f, Some(Flow::Busy), true, NOW), Connecting, "{f:?}");
        let browser = Some(Flow::Browser { auto_open: 1 });
        assert_eq!(view::phase(&f, browser, true, NOW), WaitingBrowser, "{f:?}");
    }
    assert_eq!(view::WATCH_EVERY, Duration::from_secs(2));
}

fn route(network: Option<RouteNetworkConfig>) -> RouteDecision {
    RouteDecision::Ready {
        target: EffectiveTarget {
            host: RouteHost {
                id: "h".into(),
                endpoint: RouteEndpoint {
                    address: "server.example".into(),
                    port: 22,
                    username: "user".into(),
                },
                telnet: false,
                use_mosh: false,
                auth: RouteAuth::Password,
                jump_id: String::new(),
                network_id: "a".into(),
            },
            jump: None,
            network: network.map(|config| RouteNetwork {
                id: "a".into(),
                revision: 1,
                config,
            }),
        },
    }
}

#[test]
fn u6_the_check_before_connecting_reads_an_unread_marker_first() {
    let unused = |_: &str| -> Facts { panic!("only a tailnet route asks for facts") };
    // Routes that cannot be used, and the recovery each offers.
    let mut refused = vec![
        (RouteDecision::Loading, Recovery::Retry),
        (RouteDecision::InvalidNetwork { id: "a".into() }, Recovery::EditNetwork),
    ];
    for catalog in [RouteCatalogKind::Hosts, RouteCatalogKind::Networks, RouteCatalogKind::Keys] {
        refused.push((RouteDecision::Unreadable { catalog }, Recovery::Retry));
    }
    use MissingReference::*;
    for kind in [Host, JumpHost, JumpChain, Network, Key, JumpKey] {
        for target_host_id in [None, Some("jump".to_owned())] {
            refused.push((RouteDecision::Missing { kind, target_host_id }, Recovery::EditHost));
        }
    }
    for (decision, recovery) in refused {
        assert_eq!(view::route_recovery(&decision), Some(recovery), "{decision:?}");
        let refusal = view::preflight(&decision, false, NOW, unused);
        assert_eq!(refusal, Preflight::Refused(recovery), "{decision:?}");
    }
    // Direct and proxy routes need nothing more.
    let proxy = RouteNetworkConfig::Proxy {
        proxy_type: "SOCKS5".into(),
        host: "proxy.example".into(),
        port: 1080,
    };
    for decision in [route(None), route(Some(proxy))] {
        assert_eq!(view::route_recovery(&decision), None);
        assert_eq!(view::preflight(&decision, false, NOW, unused), Preflight::Ok);
    }
    // A tailnet: running, expired, marker, bound elsewhere; marker already read; answer.
    let tailnet = route(Some(RouteNetworkConfig::Tailscale {
        control_url: "https://control.example".into(),
    }));
    use Marker::*;
    let rows: [(Facts, bool, Preflight); 15] = [
        (facts(false, false, Present, false), false, Preflight::Ok),
        (facts(false, false, Absent, false), false, Preflight::NeedsLogin { expired: false }),
        (facts(false, false, Unread, false), false, Preflight::ReadMarker),
        (facts(false, false, Unread, false), true, Preflight::Checking),
        (facts(false, false, Present, false), true, Preflight::Ok),
        // A running instance without a read marker gives no answer either:
        // read first, show checking if that fails, and a retry reads again.
        (facts(true, false, Unread, false), false, Preflight::ReadMarker),
        (facts(true, false, Unread, false), true, Preflight::Checking),
        (facts(true, false, Unread, false), false, Preflight::ReadMarker),
        // Once read, a running instance goes ahead whatever the marker says.
        (facts(true, false, Absent, false), false, Preflight::Ok),
        (facts(true, false, Present, false), true, Preflight::Ok),
        (facts(false, true, Present, false), false, Preflight::NeedsLogin { expired: true }),
        (facts(true, true, Unread, false), false, Preflight::NeedsLogin { expired: true }),
        (facts(true, true, Present, false), false, Preflight::NeedsLogin { expired: true }),
        (facts(true, true, Present, true), false, Preflight::NeedsLogin { expired: false }),
        (facts(false, false, Unread, true), false, Preflight::NeedsLogin { expired: false }),
    ];
    for (n, (f, read, want)) in rows.into_iter().enumerate() {
        let got = view::preflight(&tailnet, read, NOW, |id| {
            assert_eq!(id, "a");
            f
        });
        assert_eq!(got, want, "preflight row {n}");
    }
    // The latest sample's expiry is judged at the same second in both
    // places; a key expiring at a second has not expired during it.
    let sampled = |status, expired| Facts {
        status: Some(status),
        ..facts(true, expired, Present, false)
    };
    let check = |f: Facts, now| {
        let phase = view::phase(&f, None, true, now);
        (phase, view::preflight(&tailnet, false, now, |_| f))
    };
    let ok = (TailnetPhase::Active, Preflight::Ok);
    let expired = (TailnetPhase::Expired, Preflight::NeedsLogin { expired: true });
    assert_eq!(check(sampled(KEY_FUTURE, false), NOW), ok);
    assert_eq!(check(sampled(KEY_FUTURE, false), NOW + 1), ok);
    assert_eq!(check(sampled(KEY_FUTURE, false), NOW + 2), expired);
    assert_eq!(check(sampled(KEY_PAST, false), NOW), expired);
    assert_eq!(check(sampled(EXPIRED, false), NOW), expired);
    assert_eq!(check(sampled(LOGGED_OUT, false), NOW), expired);
    // An expiry seen by a dial, or before the node stopped, still stops the
    // connection, even under a later sample of a running node.
    let remembered = view::preflight(&tailnet, false, NOW, |_| sampled(RUNNING, true));
    assert_eq!(remembered, Preflight::NeedsLogin { expired: true });
    // A view marks a login as expired exactly when the check says so.
    for (f, now, want) in [
        (sampled(RUNNING, true), NOW, true),
        (sampled(LOGGED_OUT, false), NOW, true),
        (sampled(RUNNING, false), NOW, false),
        (facts(false, true, Present, false), NOW, true),
        (facts(false, true, Present, true), NOW, false),
    ] {
        assert_eq!(f.login_expired(now), want, "{f:?}");
        let check = view::preflight(&tailnet, true, now, |_| f);
        assert_eq!(check == Preflight::NeedsLogin { expired: true }, want);
    }
    let recoveries = [
        (Preflight::Ok, None),
        (Preflight::ReadMarker, None),
        (Preflight::Refused(Recovery::EditHost), Some(Recovery::EditHost)),
        (Preflight::NeedsLogin { expired: false }, Some(Recovery::LoginNetwork)),
        (Preflight::NeedsLogin { expired: true }, Some(Recovery::LoginNetwork)),
        (Preflight::Checking, Some(Recovery::Retry)),
    ];
    for (p, want) in recoveries {
        assert_eq!(p.recovery(), want, "{p:?}");
    }
    // A restore's list of networks to log in to reads an unread marker first.
    assert_eq!(view::logged_in(&facts(false, false, Unread, false)), None);
    assert_eq!(view::logged_in(&facts(false, false, Absent, false)), Some(false));
    assert_eq!(view::logged_in(&facts(true, true, Present, false)), Some(true));
    assert_eq!(view::logged_in(&facts(true, false, Present, true)), Some(false));
}
