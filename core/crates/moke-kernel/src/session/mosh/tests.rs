// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Remote rules, the guard in every order, and the client process owner
//! with real subprocesses.
use super::guard::{Effect, Event, Guard};
use super::remote::*;

const NONCE: &str = "0123456789abcdef0123456789abcdef";
const BOOT: &str = "01234567-89ab-cdef-0123-456789abcdef";
const PREFIX: &str = "MOSH_SERVER_NETWORK_TMOUT=86400 mosh-server new -s -c 256 -l LANG=en_US.UTF-8";

fn identity() -> Identity {
    Identity::new(123, 1000, BOOT, 4567, NONCE).unwrap()
}

#[test]
fn the_server_command_marks_the_instance_before_any_child_command() {
    let marker = format!(" -l MOKE_MOSH_INSTANCE={NONCE}");
    let tmux = moke_domain::tmux_plan::launch(NONCE, Some("exec bash -l")).unwrap();
    for (startup, child) in [
        (None, String::new()),
        (Some("  "), String::new()),
        (Some("zsh -l"), " -- zsh -l".into()),
        (Some(tmux.as_str()), format!(" -- {tmux}")),
    ] {
        assert_eq!(
            server_command(startup, NONCE).unwrap(),
            format!("{PREFIX}{marker}{child}")
        );
    }
    assert!(server_command(None, "not hex").is_none());
    assert_eq!(instance_nonce([0xab; 16]), "ab".repeat(16));
}

#[test]
fn only_a_complete_connect_line_with_a_port_in_range_is_accepted() {
    let key = "AbCdEfGhIjKlMnOpQrSt+/";
    let parsed = |text: &str| parse_connect(text).map(|c| (c.port, c.key.expose().to_string()));
    assert_eq!(
        parsed(&format!("motd\r\nMOSH CONNECT 60001 {key}\r\n")),
        Some((60001, key.into()))
    );
    assert_eq!(parsed(&format!("MOSH CONNECT 65535 {key}x")), Some((65535, key.into())));
    for bad in [
        format!("MOSH CONNECT 0 {key}"),
        format!("MOSH CONNECT 65536 {key}"),
        format!("MOSH CONNECT 123456 {key}"),
        format!("MOSH CONNECT 60001 {}", &key[1..]),
        format!("MOSH CONNECT 60001 {}", key.replace('+', "-")),
        format!("MOSH CONNECT  60001 {key}"),
    ] {
        assert_eq!(parsed(&bad), None, "{bad}");
    }
    assert_eq!(
        parsed(&format!("MOSH CONNECT 7 short\nMOSH CONNECT 60002 {key}")),
        Some((60002, key.into()))
    );
    let stderr = "\nmosh-server (mosh 1.4.0) [build mosh 1.4.0]\n\n[mosh-server detached, pid = 1288049]\n";
    assert_eq!(parse_pid(stderr), Some(1288049));
    assert_eq!(parse_pid("[mosh-server detached, pid = 1]"), None);
    assert_eq!(parse_pid("[mosh-server detached, pid = 99999999999]"), None);
    assert_eq!(parse_pid(&format!("MOSH CONNECT 60001 {key}")), None);
}

#[test]
fn bootstrap_failures_tell_a_missing_server_from_its_own_errors() {
    for (status, stderr) in [
        (Some(127), "bash: line 1: mosh-server: command not found"),
        (Some(127), "sh: 1: mosh-server: not found"),
        (Some(127), "zsh:1: command not found: mosh-server"),
        (Some(127), "fish: Unknown command: mosh-server"),
        (Some(1), "mosh-server: Command not found."),
        (Some(127), ""),
        (None, "fish: Unknown command: 'mosh-server'"),
    ] {
        assert_eq!(classify(status, stderr), Some(Bootstrap::ServerMissing), "{stderr}");
    }
    assert_eq!(classify(Some(0), "[mosh-server detached, pid = 42]"), None);
    let noisy = (1..=20).map(|i| format!("motd line {i}\n")).collect::<String>()
        + "mosh-server needs a UTF-8 native locale to run.\n\n";
    let Some(Bootstrap::Exited { status, diagnostics }) = classify(Some(1), &noisy) else {
        panic!()
    };
    assert_eq!(status, Some(1));
    assert!(diagnostics.ends_with("mosh-server needs a UTF-8 native locale to run."));
    assert_eq!(diagnostics.lines().count(), 6);
    assert_eq!(
        classify(None, ""),
        Some(Bootstrap::Exited {
            status: None,
            diagnostics: String::new()
        })
    );
    assert!(super::remote::diagnostics(&"x".repeat(2000)).chars().count() <= 601);
    assert_eq!(super::remote::diagnostics("a\r\n\r\nb\rc  \n"), "a\nb\nc");

    let text = MoshText {
        unparsed: "unparsed".into(),
        server_exit_status: "status {code}".into(),
        failed: "failed: {reason}".into(),
        ..MoshText::default()
    };
    assert_eq!(text.unparsed("detail", Some(3)), "unparsed\ndetail");
    assert_eq!(text.unparsed(" ", Some(3)), "unparsed\nstatus 3");
    assert_eq!(text.unparsed("", None), "unparsed");
    assert_eq!(text.failure("x"), "failed: x");
}

#[test]
fn a_line_that_may_carry_the_session_key_never_reaches_a_diagnostic() {
    const KEY: &str = "SECRETsecretSECRET0123";
    // On the wrong stream with a failing status.
    let stderr = format!("motd\nMOSH CONNECT 60001 {KEY}\n[mosh-server detached, pid = 42]\nwrapper failed\n");
    let Some(Bootstrap::Exited { diagnostics, .. }) = classify(Some(1), &stderr) else {
        panic!()
    };
    assert!(!diagnostics.contains(KEY), "{diagnostics}");
    assert!(diagnostics.ends_with("wrapper failed"), "{diagnostics}");
    assert_eq!(diagnostics.lines().count(), 3);
    // Malformed, so the reply did not parse, and joined with the other stream.
    for line in [
        format!("MOSH CONNECT 0 {KEY}"),
        format!("prefix mosh connect 60001 {KEY}x"),
        format!("MOSH CONNECT 60001 {}", &KEY[..10]),
        format!("MOSH  CONNECT 60001 {KEY}"),
        format!("MOSH\tCONNECT 60001 {KEY}"),
        format!("server: Mosh \t Connect 60001 {KEY}"),
    ] {
        assert!(parse_connect(&line).is_none());
        // The reply on standard output did not parse.
        let shown = super::remote::unparsed(&format!("{line}\r\n"), "stderr text");
        assert_eq!(shown, "stderr text", "{line:?}");
        // The same line on standard error of a failing start.
        let Some(Bootstrap::Exited { diagnostics, .. }) =
            classify(Some(1), &format!("motd\n{line}\nwrapper failed"))
        else {
            panic!()
        };
        assert_eq!(diagnostics, "motd\nwrapper failed", "{line:?}");
    }
    // Marks not separated by blanks alone stay.
    let kept = super::remote::diagnostics("MOSH: CONNECT failed\nmosh-connect");
    assert_eq!(kept, "MOSH: CONNECT failed\nmosh-connect");
}

#[test]
fn a_detached_server_is_reported_for_capture_whatever_the_bootstrap_status() {
    use super::{Booted, finished};
    let detached = || Some("[mosh-server detached, pid = 4321]\n".to_string());
    let connect = || Some("MOSH CONNECT 60001 AAAAAAAAAAAAAAAAAAAAAA\n".to_string());
    // Closed without an exit status, or a later command in the start line failed.
    for status in [None, Some(1)] {
        let (result, pid) = finished(status, connect(), detached());
        assert!(matches!(result, Booted::Failed { .. }), "{result:?}");
        assert_eq!(pid, Some(4321));
    }
    let (result, pid) = finished(Some(0), connect(), detached());
    assert!(matches!(result, Booted::Server { .. }), "{result:?}");
    assert_eq!(pid, Some(4321));
    let missing = Some("sh: mosh-server: not found\n".to_string());
    assert_eq!(finished(Some(127), None, missing), (Booted::Missing, None));
}

#[test]
fn the_client_gets_a_numeric_address_it_accepts() {
    use super::numeric;
    use std::net::{SocketAddr, SocketAddrV6};
    let parsed = |text: &str| numeric(text.parse::<SocketAddr>().unwrap());
    assert_eq!(parsed("192.0.2.7:22"), "192.0.2.7");
    assert_eq!(parsed("[2001:db8::1]:22"), "2001:db8::1");
    assert_eq!(parsed("[::ffff:192.0.2.7]:22"), "192.0.2.7");
    let scoped = SocketAddrV6::new("fe80::1".parse().unwrap(), 22, 0, 3);
    assert_eq!(numeric(SocketAddr::V6(scoped)), "fe80::1%3");
}

#[tokio::test]
async fn a_target_behind_a_jump_host_resolves_on_this_device() {
    use super::resolve;
    assert_eq!(resolve("192.0.2.7", 22).await.unwrap(), "192.0.2.7");
    assert_eq!(resolve("2001:db8::1", 22).await.unwrap(), "2001:db8::1");
    // IPv4, also where the system lists IPv6 first.
    assert_eq!(resolve("localhost", 22).await.unwrap(), "127.0.0.1");
}

#[test]
fn a_capture_names_one_valid_identity_for_the_requested_process() {
    let record = format!("__MOKE_MOSH_INSTANCE_V1__|123|1000|{BOOT}|4567|{NONCE}\n");
    assert_eq!(parse_capture(&record, 123, NONCE), Some(identity()));
    assert_eq!(
        parse_capture(&format!("notice\r\n{record}"), 123, NONCE),
        Some(identity())
    );
    for output in [
        String::new(),
        record.trim_end().into(),
        record.repeat(2),
        record.replace("|123|", "|124|"),
        record.replace("|4567|", "|0|"),
        record.replace("|1000|", "|-1|"),
        record.replace(NONCE, &"a".repeat(32)),
        record.replace(BOOT, "invalid"),
    ] {
        assert_eq!(parse_capture(&output, 123, NONCE), None, "{output}");
    }
    for (pid, uid, boot, ticks, nonce) in [
        (1, 1000, BOOT, 4567, NONCE),
        (123, -1, BOOT, 4567, NONCE),
        (123, 1000, BOOT, 0, NONCE),
        (123, 1000, "'; kill 1", 4567, NONCE),
        (123, 1000, BOOT, 4567, "'; kill 1"),
        (123, 1000, &BOOT.to_uppercase(), 4567, NONCE),
    ] {
        assert!(Identity::new(pid, uid, boot, ticks, nonce).is_none());
    }
    for command in [capture_command(123, NONCE).unwrap(), cleanup_command(&identity())] {
        assert!(command.starts_with("python3 -I -c '"));
        assert!(command.ends_with(" 2>/dev/null"));
        for present in ["pidfd_open", "pidfd_send_signal"] {
            assert!(command.contains(present));
        }
        for absent in ["os.kill(", "kill 123", "/environ", "MOSH_KEY", "pkill"] {
            assert!(!command.contains(absent));
        }
    }
    assert!(capture_command(1, NONCE).is_none());
    let cleanup = cleanup_command(&identity());
    let positions: Vec<usize> = [
        "fd = os.pidfd_open(pid, 0)",
        "actual = witness()",
        "actual == expected and witness() == expected",
        "signal.pidfd_send_signal(fd, signal.SIGTERM, None, 0)",
    ]
    .iter()
    .map(|s| cleanup.find(s).unwrap())
    .collect();
    assert!(positions.windows(2).all(|w| w[0] < w[1]));
}

/// Runs the production script body with every /proc read and signal replaced in memory.
fn fake_guard(scenario: &str, capture: bool) -> Option<String> {
    let command = if capture {
        capture_command(123, NONCE).unwrap()
    } else {
        cleanup_command(&identity())
    };
    let prefix = "python3 -I -c '";
    let end = command.find(&format!("' '123' '{NONCE}'")).unwrap();
    let body = command[prefix.len()..end].replace(r"'\''", "'");
    let output = std::process::Command::new("python3")
        .args(["-I", "-c", HARNESS, &body, scenario])
        .output()
        .ok()?;
    let text = String::from_utf8_lossy(&output.stdout).trim().to_string();
    assert!(output.status.success(), "{scenario}: {text} {:?}", output.stderr);
    Some(text)
}

const HARNESS: &str = r#"import builtins, io, os, signal, sys, types
sys.excepthook = sys.__excepthook__
body, scenario = sys.argv[1:3]
calls = []
reads = 0
def opened(pid, flags):
    assert pid == 123 and flags == 0
    calls.append('open')
    if scenario == 'pidfd-fails':
        raise OSError('unsupported kernel')
    return 91
def sent(fd, sig, info, flags):
    assert fd == 91 and info is None and flags == 0
    calls.append('signal')
    if scenario == 'reused-after-check':
        raise ProcessLookupError('original handle is dead')
    if sig == 0:
        calls.append('probe')
        return
    assert sig == signal.SIGTERM
    calls.append('term-original')
def stat(path):
    assert path == '/proc/123'
    return types.SimpleNamespace(st_uid=1001 if scenario == 'uid' else 1000)
def read(path, mode='r', **kw):
    global reads
    if path == '/proc/sys/kernel/random/boot_id':
        return io.StringIO('11234567-89ab-cdef-0123-456789abcdef' if scenario == 'boot' else '01234567-89ab-cdef-0123-456789abcdef')
    if path == '/proc/123/comm':
        return io.BytesIO(b'tmux: server\n' if scenario == 'tmux' else b'mosh-server\n')
    if path == '/proc/123/cmdline':
        marker = b'MOKE_MOSH_INSTANCE=' + (b'a' * 32 if scenario == 'nonce' else b'0123456789abcdef0123456789abcdef')
        return io.BytesIO(b'mosh-server\0new\0-l\0' + marker + b'\0')
    assert path == '/proc/123/stat'
    reads += 1
    ticks = b'9999' if scenario == 'birth' or (scenario == 'reused-during-check' and reads > 1) else b'4567'
    return io.BytesIO(b'123 (mosh-server) S ' + b'0 ' * 18 + ticks + b'\n')
def forbidden_numeric_kill(*args, **kw):
    raise AssertionError('numeric kill is forbidden')
os.kill = forbidden_numeric_kill
os.getuid = lambda: 1000
os.geteuid = lambda: 1001 if scenario == 'euid' else 1000
os.stat = stat
os.pidfd_open = opened
os.close = lambda fd: calls.append('close') if fd == 91 else None
signal.pidfd_send_signal = sent
builtins.open = read
if scenario == 'no-pidfd':
    del os.pidfd_open
if scenario == 'no-signal':
    del signal.pidfd_send_signal
sys.argv = ['guard', '123', '0123456789abcdef0123456789abcdef', '1000', '01234567-89ab-cdef-0123-456789abcdef', '4567']
try:
    exec(compile(body, '<production-orphan-guard>', 'exec'))
except SystemExit as e:
    assert e.code == 0
print(','.join(calls))"#;

#[test]
fn production_scripts_signal_only_the_exact_original_server() {
    let Some(output) = fake_guard("same", true) else {
        eprintln!("skipped: python3 is not available");
        return;
    };
    assert_eq!(parse_capture(&output, 123, NONCE), Some(identity()));
    assert!(output.ends_with("open,signal,probe,close"));
    for (scenario, capture, calls) in [
        ("nonce", true, "open,close"),
        ("same", false, "open,signal,term-original,close"),
        ("no-pidfd", false, ""),
        ("no-signal", false, ""),
        ("pidfd-fails", false, "open"),
        ("uid", false, "open,close"),
        ("euid", false, "open,close"),
        ("boot", false, "open,close"),
        ("birth", false, "open,close"),
        ("nonce", false, "open,close"),
        ("tmux", false, "open,close"),
        ("reused-during-check", false, "open,close"),
        ("reused-after-check", false, "open,signal,close"),
    ] {
        assert_eq!(fake_guard(scenario, capture).unwrap(), calls, "{scenario}");
    }
}

/// Every order the guard can see, within causality. Cleanup returns are
/// delivered at any later point.
fn orders(events: Vec<Event>, before: &dyn Fn(&Event, &[Event]) -> bool) -> Vec<Vec<Event>> {
    fn walk(
        left: Vec<Event>,
        done: &mut Vec<Event>,
        before: &dyn Fn(&Event, &[Event]) -> bool,
        out: &mut Vec<Vec<Event>>,
    ) {
        if left.is_empty() {
            out.push(done.iter().map(clone).collect());
            return;
        }
        for i in 0..left.len() {
            if !before(&left[i], done) {
                continue;
            }
            let mut rest: Vec<Event> = left.iter().map(clone).collect();
            done.push(rest.remove(i));
            walk(rest, done, before, out);
            done.pop();
        }
    }
    fn clone(e: &Event) -> Event {
        match e {
            Event::Committed => Event::Committed,
            Event::Witness(i) => Event::Witness(i.clone()),
            Event::BootstrapDone => Event::BootstrapDone,
            Event::Launching => Event::Launching,
            Event::Ready => Event::Ready,
            Event::Abandoned => Event::Abandoned,
            Event::Exited(s) => Event::Exited(*s),
            Event::Reclaimed => Event::Reclaimed,
            Event::CleanedUp => Event::CleanedUp,
        }
    }
    let mut out = Vec::new();
    walk(events, &mut Vec::new(), before, &mut out);
    out
}

fn causal(e: &Event, done: &[Event]) -> bool {
    let has = |x: &Event| done.contains(x);
    match e {
        Event::Witness(_) | Event::BootstrapDone if !has(&Event::Committed) => false,
        Event::BootstrapDone => done.iter().any(|d| matches!(d, Event::Witness(_))),
        Event::Exited(_) | Event::Reclaimed if !has(&Event::Launching) => false,
        Event::Reclaimed => done.iter().any(|d| matches!(d, Event::Exited(_))),
        Event::Ready => has(&Event::BootstrapDone) && has(&Event::Launching),
        Event::Launching => has(&Event::BootstrapDone),
        _ => true,
    }
}

fn replay(order: Vec<Event>) -> (usize, usize) {
    let mut guard = Guard::default();
    let (mut cleanups, mut settles) = (0, 0);
    let mut pending = order;
    let mut cleaned = false;
    while !pending.is_empty() {
        let event = pending.remove(0);
        assert!(!guard.settled() || matches!(event, Event::CleanedUp), "an event after settling");
        for effect in guard.apply(event) {
            match effect {
                Effect::Cleanup(id) => {
                    assert_eq!(id, identity());
                    cleanups += 1;
                    cleaned = true;
                }
                Effect::Settle => settles += 1,
            }
        }
        // A cleanup returns once everything that was already due has happened.
        if cleaned && pending.is_empty() {
            pending.push(Event::CleanedUp);
            cleaned = false;
        }
    }
    (cleanups, settles)
}

#[test]
fn the_guard_cleans_up_at_most_once_and_settles_once_after_everything_is_back() {
    let id = || Event::Witness(Some(identity()));
    // (events, cleanups) for each fate.
    let cases: Vec<(Vec<Event>, usize)> = vec![
        // Abandoned before the command could run: nothing remote exists.
        (vec![Event::Abandoned], 0),
        // Abandoned before or after the bootstrap proved the server: late
        // proof still leads to one cleanup on the original connection.
        (vec![Event::Committed, id(), Event::BootstrapDone, Event::Abandoned], 1),
        // No proof: the server is left to its own timeout.
        (vec![Event::Committed, Event::Witness(None), Event::BootstrapDone, Event::Abandoned], 0),
        // A ready client exited normally: the server already ended with it.
        (
            vec![Event::Committed, id(), Event::BootstrapDone, Event::Launching, Event::Ready, Event::Exited(0), Event::Reclaimed],
            0,
        ),
        // A ready client failed or was killed.
        (
            vec![Event::Committed, id(), Event::BootstrapDone, Event::Launching, Event::Ready, Event::Exited(-9), Event::Reclaimed],
            1,
        ),
        // The client started but its launch failed before ready.
        (
            vec![Event::Committed, id(), Event::BootstrapDone, Event::Launching, Event::Abandoned, Event::Exited(0), Event::Reclaimed],
            1,
        ),
    ];
    for (events, expected) in cases {
        let ready = events.contains(&Event::Ready);
        let launching = events.contains(&Event::Launching);
        let committed = events.contains(&Event::Committed);
        let all = orders(events, &|e, done| {
            // Abandonment means the connector never produced a ready terminal,
            // and nothing the connector does itself can follow it.
            let after = |x: &Event| done.contains(x);
            let abandon = !ready
                && (!committed || after(&Event::Committed))
                && (!launching || after(&Event::Launching));
            (!matches!(e, Event::Abandoned) || abandon) && causal(e, done)
        });
        assert!(!all.is_empty());
        for order in all {
            let label = format!("{order:?}");
            assert_eq!(replay(order), (expected, 1), "{label}");
        }
    }
    // Repeated reports never repeat a cleanup.
    let mut guard = Guard::default();
    for event in [Event::Committed, Event::Abandoned, id(), id(), Event::BootstrapDone] {
        let effects = guard.apply(event);
        assert!(effects.iter().filter(|e| matches!(e, Effect::Cleanup(_))).count() <= 1);
    }
    assert!(!guard.settled());
    assert_eq!(guard.apply(Event::CleanedUp), vec![Effect::Settle]);
    assert!(guard.apply(Event::CleanedUp).is_empty());
}

/// A committed bootstrap followed past the attempt's patience.
mod bootstrap {
    use super::super::slot::{COMMAND, Conn, clean};
    use super::super::{BOOTSTRAP, Booted, LATE, PROOF, conclude};
    use super::*;
    use crate::session::Io;
    use moke_ssh::{ExecOutcome, SshError};
    use std::sync::Arc;
    use std::sync::Mutex;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use std::time::Duration;
    use tokio::sync::{OwnedSemaphorePermit, oneshot};
    use tokio::time::{Instant, sleep, timeout, timeout_at};

    const PID: i32 = 4321;
    const KEY: &str = "AAAAAAAAAAAAAAAAAAAAAA";
    /// A login shell this slow precedes every command on the host.
    const SLOW: Duration = Duration::from_secs(12);

    /// A channel whose login shell detaches the server `after` the exec,
    /// unless the channel's own limit closes it first.
    async fn channel(after: Duration, limit: Duration) -> Result<ExecOutcome, SshError> {
        if timeout(limit, sleep(after)).await.is_err() {
            return Ok(ExecOutcome::StillOpen);
        }
        Ok(ExecOutcome::Closed {
            exit_status: Some(0),
            stdout: Some(format!("MOSH CONNECT 60001 {KEY}\n")),
            stderr: Some(format!("[mosh-server detached, pid = {PID}]\n")),
        })
    }

    struct Followed {
        /// What the attempt heard before the bootstrap ended, and when.
        heard: Option<(Booted, Duration)>,
        result: Booted,
        identity: Option<Identity>,
        ended: Duration,
        /// When the background budget ends.
        budget: Instant,
    }

    /// The server starts `start` after the exec and its proof takes `proof`,
    /// both by their limits. A `gone` attempt stopped waiting from the outset.
    async fn follow(start: Duration, proof: Duration, gone: bool) -> Followed {
        let begin = Instant::now();
        let (reply, attempt) = oneshot::channel();
        let attempt = (!gone)
            .then(|| tokio::spawn(async move { attempt.await.ok().map(|b| (b, begin.elapsed())) }));
        let mut waiting = Some(reply);
        let capture = move |script: String, by: Instant| async move {
            assert!(script.contains("pidfd_open") && script.contains(&PID.to_string()));
            timeout_at(by, sleep(proof)).await.ok()?;
            Some(format!(
                "__MOKE_MOSH_INSTANCE_V1__|{PID}|1000|{BOOT}|4567|{NONCE}\n"
            ))
        };
        let (result, identity, budget) =
            conclude(|limit| channel(start, limit), capture, NONCE, &mut waiting).await;
        let ended = begin.elapsed();
        // A reply left to the caller goes after the proof; here nobody sends it.
        drop(waiting);
        let heard = match attempt {
            Some(attempt) => attempt.await.unwrap(),
            None => None,
        };
        Followed {
            heard,
            result,
            identity,
            ended,
            budget,
        }
    }

    fn proven() -> Identity {
        Identity::new(PID, 1000, BOOT, 4567, NONCE).unwrap()
    }

    /// The guard of an attempt that gave up, given what the bootstrap proved.
    fn abandoned(identity: Option<Identity>) -> (Guard, Vec<Effect>) {
        let mut guard = Guard::default();
        let mut effects = Vec::new();
        for event in [
            Event::Committed,
            Event::Abandoned,
            Event::Witness(identity),
            Event::BootstrapDone,
        ] {
            effects.extend(guard.apply(event));
        }
        (guard, effects)
    }

    #[tokio::test(start_paused = true)]
    async fn a_server_a_slow_shell_starts_after_the_attempt_gave_up_is_still_proven() {
        // The attempt times out on time; the channel is followed to the server.
        let late = follow(Duration::from_secs(20), Duration::ZERO, false).await;
        assert_eq!(late.identity, Some(proven()));
        assert!(
            matches!(late.result, Booted::Server { .. }),
            "{:?}",
            late.result
        );
        assert_eq!(late.ended, Duration::from_secs(20));
        assert_eq!(late.heard, Some((Booted::Timeout, BOOTSTRAP)));
        // So the guard of the abandoned attempt ends that server.
        let (_, effects) = abandoned(late.identity);
        assert_eq!(effects, vec![Effect::Cleanup(proven())]);
        // Past the bound, the channel is closed and nothing can be proven.
        let lost = follow(LATE + Duration::from_secs(1), Duration::ZERO, false).await;
        assert_eq!(lost.heard, Some((Booted::Timeout, BOOTSTRAP)));
        assert_eq!(
            (lost.result, lost.identity, lost.ended),
            (Booted::Timeout, None, LATE)
        );
        // On time, the reply is left to the caller, which sends it after the proof.
        let prompt = follow(Duration::from_secs(1), Duration::ZERO, false).await;
        assert_eq!(prompt.heard, None);
        assert!(matches!(prompt.result, Booted::Server { .. }));
        assert_eq!(
            (prompt.identity, prompt.ended),
            (Some(proven()), Duration::from_secs(1))
        );
    }

    /// The bootstrap connection as the cleanup sees it, with a slow shell
    /// before every command.
    #[derive(Default)]
    struct Held {
        sent: Mutex<Vec<String>>,
        ran: Mutex<Vec<String>>,
        closed: AtomicBool,
    }
    impl Conn for Held {
        fn alive(&self) -> bool {
            !self.closed.load(Ordering::Acquire)
        }
        fn received(&self) -> u64 {
            0
        }
        fn ping(self: Arc<Self>) -> Io<bool> {
            Box::pin(async { true })
        }
        fn close(&self) {
            self.closed.store(true, Ordering::Release);
        }
        fn run(
            self: Arc<Self>,
            _: String,
            _: OwnedSemaphorePermit,
        ) -> Io<Result<Option<String>, ()>> {
            unreachable!("a cleanup runs no command")
        }
        fn submit(self: Arc<Self>, script: String, by: Instant) -> Io<bool> {
            Box::pin(async move {
                self.sent.lock().unwrap().push(script.clone());
                if timeout_at(by, sleep(SLOW)).await.is_ok() {
                    self.ran.lock().unwrap().push(script);
                }
                true
            })
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_host_slow_at_every_command_still_has_its_late_server_ended_once() {
        let begin = Instant::now();
        // Starting the server, proving it and ending it each take 12 s.
        let late = follow(SLOW, SLOW, false).await;
        assert_eq!(late.heard, Some((Booted::Timeout, BOOTSTRAP)));
        assert_eq!(late.identity, Some(proven()));
        assert_eq!(late.ended, 2 * SLOW);
        assert_eq!(late.budget, begin + SLOW + PROOF);
        let (mut guard, effects) = abandoned(late.identity);
        assert_eq!(effects, vec![Effect::Cleanup(proven())]);
        // The cleanup shares the rest of the budget on the same connection.
        let held = Arc::new(Held::default());
        let dials = AtomicUsize::new(0);
        let dial = || {
            dials.fetch_add(1, Ordering::AcqRel);
            std::future::ready(None::<Arc<Held>>)
        };
        let script = cleanup_command(&proven());
        clean(Some(held.clone()), dial, script.clone(), late.budget).await;
        assert_eq!(*held.sent.lock().unwrap(), std::slice::from_ref(&script));
        assert_eq!(*held.ran.lock().unwrap(), [script]);
        assert_eq!(dials.load(Ordering::Acquire), 0);
        assert_eq!(begin.elapsed(), 3 * SLOW);
        // Then the guard lets everything go.
        assert_eq!(guard.apply(Event::CleanedUp), vec![Effect::Settle]);
        assert!(guard.settled());
    }

    #[tokio::test(start_paused = true)]
    async fn an_attempt_that_still_waits_gets_the_proof_within_a_command() {
        // As before: a slow proof cannot hold a waiting attempt past a command.
        let waited = follow(Duration::from_secs(1), SLOW, false).await;
        assert_eq!(waited.identity, None);
        assert_eq!(waited.ended, Duration::from_secs(1) + COMMAND);
        // Nobody waits any more: the proof has the background budget.
        let gone = follow(Duration::from_secs(1), SLOW, true).await;
        assert_eq!(gone.identity, Some(proven()));
        assert_eq!(gone.ended, Duration::from_secs(1) + SLOW);
    }
}

#[cfg(unix)]
mod process {
    use super::super::client::*;
    use super::super::pty::*;
    use std::sync::Arc;
    use std::time::Duration;
    use tokio::sync::watch;

    #[derive(Debug, Clone, PartialEq)]
    enum Life {
        Spawned,
        Exited(i32),
        Reclaimed,
    }
    #[derive(Default)]
    struct Record(watch::Sender<Vec<Life>>);
    impl Lifecycle for Record {
        fn spawned(&self) {
            self.0.send_modify(|v| v.push(Life::Spawned));
        }
        fn exited(&self, status: i32) {
            self.0.send_modify(|v| v.push(Life::Exited(status)));
        }
        fn reclaimed(&self) {
            self.0.send_modify(|v| v.push(Life::Reclaimed));
        }
    }
    impl Record {
        async fn until(&self, life: Life) -> Vec<Life> {
            let mut rx = self.0.subscribe();
            tokio::time::timeout(Duration::from_secs(20), rx.wait_for(|v| v.contains(&life)))
                .await
                .expect("lifecycle deadline")
                .unwrap()
                .clone()
        }
    }

    /// Stopping a child also hangs up its terminal; either signal may end it.
    fn stopped(lives: &[Life]) -> bool {
        matches!(lives, [Life::Spawned, Life::Exited(s), Life::Reclaimed] if *s < 0)
    }

    fn launcher(script: &str, grace: Duration, hooks: Hooks) -> PtyLauncher {
        PtyLauncher::new(
            Program {
                path: "/bin/sh".into(),
                cwd: "/".into(),
                env: vec!["PATH=/usr/bin:/bin".into(), "MOSH_KEY=stale".into()],
            },
            tokio::runtime::Handle::current(),
        )
        .with(
            grace,
            Hooks {
                script: Some(script.into()),
                ..hooks
            },
        )
    }
    fn launch() -> Launch {
        Launch {
            endpoint: Endpoint {
                host: "127.0.0.1".into(),
                port: 1,
            },
            key: super::super::remote::parse_connect("MOSH CONNECT 1 AAAAAAAAAAAAAAAAAAAAAA")
                .unwrap()
                .key,
            size: moke_ssh::Pty {
                cols: 80,
                rows: 24,
                px: 640,
                py: 384,
            },
        }
    }

    #[tokio::test]
    async fn a_failure_after_the_process_started_still_stops_and_reaps_it_once() {
        let record = Arc::new(Record::default());
        let hooks = Hooks {
            fail_after_spawn: true,
            ..Hooks::default()
        };
        let launcher = launcher("exec sleep 30", Duration::from_secs(5), hooks);
        let result = launcher
            .launch(launch(), Reclaim::new(record.clone()))
            .await;
        assert!(result.is_err());
        let lives = record.until(Life::Reclaimed).await;
        assert!(stopped(&lives), "{lives:?}");
    }

    #[tokio::test]
    async fn an_abandoned_launch_stops_a_child_already_handed_over() {
        let record = Arc::new(Record::default());
        let (sent, handed) = std::sync::mpsc::channel();
        let hooks = Hooks {
            sent: std::sync::Mutex::new(Some(sent)),
            ..Hooks::default()
        };
        let launcher = launcher("exec sleep 30", Duration::from_secs(5), hooks);
        let pending = launcher.launch(launch(), Reclaim::new(record.clone()));
        // The child is in the handoff and nobody has received it yet.
        handed.recv_timeout(Duration::from_secs(20)).unwrap();
        drop(pending);
        let lives = record.until(Life::Reclaimed).await;
        assert!(stopped(&lives), "{lives:?}");
    }

    #[tokio::test(start_paused = true)]
    async fn output_that_never_stops_cannot_hold_the_exit_past_its_drain_deadline() {
        use tokio::time::Instant;
        let drained = Instant::now() + Duration::from_secs(2);
        let status = watch::Sender::new(Some(Exit { code: 3, drained }));
        let always = || std::future::ready(Ok(Some(vec![b'x'])));
        let mut outputs = 0;
        loop {
            match output(status.subscribe(), always()).await.unwrap() {
                ClientEvent::Output(_) => {
                    outputs += 1;
                    assert!(outputs <= 8, "the exit never came");
                    tokio::time::advance(Duration::from_millis(500)).await;
                }
                ClientEvent::Exited(code) => {
                    assert_eq!(code, 3);
                    break;
                }
            }
        }
        assert!(Instant::now() >= drained);
        // Before the deadline output still comes first, and an exit that
        // arrives while nothing is readable waits out the rest of its bound.
        let status = watch::Sender::new(None);
        let pending = || std::future::pending::<Result<Option<Vec<u8>>, ClientError>>();
        let start = Instant::now();
        let waiting = tokio::spawn(output(status.subscribe(), pending()));
        tokio::task::yield_now().await;
        status.send_replace(Some(Exit {
            code: -9,
            drained: start + Duration::from_secs(2),
        }));
        assert!(matches!(waiting.await.unwrap(), Ok(ClientEvent::Exited(-9))));
        assert_eq!(Instant::now(), start + Duration::from_secs(2));
    }

    #[tokio::test]
    async fn every_byte_arrives_before_the_exit_it_preceded() {
        let record = Arc::new(Record::default());
        let launcher = launcher(
            r"head -c 1048576 /dev/zero | tr '\000' x; exit 7",
            Duration::from_secs(5),
            Hooks::default(),
        );
        let client = launcher
            .launch(launch(), Reclaim::new(record.clone()))
            .await
            .unwrap();
        let mut total = 0;
        let code = tokio::time::timeout(Duration::from_secs(30), async {
            loop {
                match client.clone().next().await.unwrap() {
                    ClientEvent::Output(bytes) => {
                        assert!(bytes.iter().all(|b| *b == b'x'));
                        total += bytes.len();
                    }
                    ClientEvent::Exited(code) => break code,
                }
            }
        })
        .await
        .unwrap();
        assert_eq!((total, code), (1 << 20, 7));
        drop(client);
        assert_eq!(
            record.until(Life::Reclaimed).await,
            [Life::Spawned, Life::Exited(7), Life::Reclaimed]
        );
    }

    /// A pending write that never yields would starve its own runtime, and
    /// with it every bound inside the body, so the body runs on its own
    /// thread and this waits for it with a bound of its own.
    #[test]
    fn quitting_a_client_that_ignores_it_kills_it_without_waiting_on_writes() {
        let (done, finished) = std::sync::mpsc::channel();
        let body = std::thread::spawn(move || {
            let runtime = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .unwrap();
            runtime.block_on(quit_while_writing());
            let _ = done.send(());
        });
        match finished.recv_timeout(Duration::from_secs(60)) {
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                panic!("the client's owner stopped making progress")
            }
            _ => {
                if let Err(panic) = body.join() {
                    std::panic::resume_unwind(panic);
                }
            }
        }
    }

    async fn quit_while_writing() {
        let record = Arc::new(Record::default());
        // Like the packaged client, the child keeps its terminal raw and reads nothing.
        let script = "stty raw -echo; printf R; exec sleep 30";
        let launcher = launcher(script, Duration::from_millis(200), Hooks::default());
        let client = launcher
            .launch(launch(), Reclaim::new(record.clone()))
            .await
            .unwrap();
        // Raw first: a canonical Linux terminal discards input past a full
        // line, so a write there completes instead of staying pending.
        let mut shown = Vec::new();
        while !shown.contains(&b'R') {
            match client.clone().next().await.unwrap() {
                ClientEvent::Output(bytes) => shown.extend(bytes),
                ClientEvent::Exited(code) => panic!("the child exited with {code}"),
            }
        }
        // A write that cannot drain stays pending while the client quits. Some
        // systems block a full master even when it is nonblocking, so only
        // Linux, where the product runs, holds one.
        #[cfg(target_os = "linux")]
        let writing = tokio::spawn(client.clone().send(vec![b'y'; 1 << 20]));
        launcher.hooks.fail_resize.store(true, std::sync::atomic::Ordering::Release);
        let size = moke_ssh::Pty {
            cols: 100,
            rows: 30,
            px: 800,
            py: 480,
        };
        assert!(client.resize(size).is_err());
        client.quit();
        client.quit();
        // Nobody reads, yet the exit still reaches the owner.
        assert_eq!(
            record.until(Life::Exited(-9)).await,
            [Life::Spawned, Life::Exited(-9)]
        );
        // The descriptor stays open while the client is held.
        assert!(!record.0.borrow().contains(&Life::Reclaimed));
        // Killing the child closed the only slave, which fails the pending
        // write rather than leaving it to hang.
        #[cfg(target_os = "linux")]
        {
            let written = tokio::time::timeout(Duration::from_secs(20), writing)
                .await
                .expect("the pending write still hangs");
            assert!(written.unwrap().is_err());
        }
        drop(client);
        assert_eq!(
            record.until(Life::Reclaimed).await,
            [Life::Spawned, Life::Exited(-9), Life::Reclaimed]
        );
    }
}

mod control {
    use super::super::slot::{Conn, Slot};
    use crate::session::Io;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
    use std::time::Duration;
    use tokio::sync::{OwnedSemaphorePermit, watch};

    #[derive(Default)]
    struct Fake {
        dead: AtomicBool,
        received: AtomicU64,
        answers_ping: AtomicBool,
        closes: AtomicUsize,
        /// Commands wait until released, then stall unless told to answer.
        release: watch::Sender<bool>,
        stall: AtomicBool,
        /// Inbound traffic that arrives while a command waits.
        traffic: AtomicBool,
        /// Commands that started, each holding its open.
        started: watch::Sender<usize>,
        /// Refuses to open a channel for a script.
        refuse: AtomicBool,
        submitted: std::sync::Mutex<Vec<String>>,
    }
    impl Conn for Fake {
        fn alive(&self) -> bool {
            !self.dead.load(Ordering::Acquire)
        }
        fn received(&self) -> u64 {
            self.received.load(Ordering::Acquire)
        }
        fn ping(self: Arc<Self>) -> Io<bool> {
            Box::pin(async move { self.answers_ping.load(Ordering::Acquire) })
        }
        fn close(&self) {
            self.closes.fetch_add(1, Ordering::AcqRel);
            self.dead.store(true, Ordering::Release);
        }
        fn run(
            self: Arc<Self>,
            script: String,
            permit: OwnedSemaphorePermit,
        ) -> Io<Result<Option<String>, ()>> {
            Box::pin(async move {
                let _permit = permit;
                self.started.send_modify(|n| *n += 1);
                let _ = self.release.subscribe().wait_for(|v| *v).await;
                if self.traffic.load(Ordering::Acquire) {
                    self.received.fetch_add(1, Ordering::AcqRel);
                }
                if self.stall.load(Ordering::Acquire) {
                    Err(())
                } else {
                    Ok(Some(script))
                }
            })
        }
        fn submit(self: Arc<Self>, script: String, _: tokio::time::Instant) -> Io<bool> {
            Box::pin(async move {
                if self.refuse.load(Ordering::Acquire) {
                    return false;
                }
                // Sent, and with a stall its result stays unknown.
                self.submitted.lock().unwrap().push(script);
                true
            })
        }
    }

    fn slot(dials: watch::Sender<Vec<Arc<Fake>>>, gate: watch::Receiver<bool>) -> Arc<Slot<Fake>> {
        Slot::new(
            Box::new(move || {
                let dials = dials.clone();
                let mut gate = gate.clone();
                Box::pin(async move {
                    // Announces that a dial started, before it may finish.
                    dials.send_modify(|_| {});
                    let _ = gate.wait_for(|v| *v).await;
                    let conn = Arc::new(Fake::default());
                    conn.release.send_replace(true);
                    dials.send_modify(|d| d.push(conn.clone()));
                    Some(conn)
                })
            }),
            8,
            Duration::from_secs(45),
            tokio::runtime::Handle::current(),
        )
    }

    #[tokio::test(start_paused = true)]
    async fn a_stalled_command_retires_a_silent_connection_but_keeps_an_answering_one() {
        let (dials, _seen) = watch::channel(Vec::new());
        let slot = slot(dials.clone(), watch::channel(true).1);
        let first = Arc::new(Fake::default());
        first.stall.store(true, Ordering::Release);
        first.traffic.store(true, Ordering::Release);
        first.release.send_replace(true);
        slot.put(first.clone());
        // Traffic during the command proves the borrowed connection still answers.
        let (_, hold) = slot.borrow().await.unwrap();
        assert_eq!(slot.run("a".into()).await, None);
        assert!(Arc::ptr_eq(&slot.current().unwrap(), &first));
        assert_eq!(first.closes.load(Ordering::Acquire), 0);
        // Silent and unanswered: the connection is retired.
        first.traffic.store(false, Ordering::Release);
        assert_eq!(slot.run("b".into()).await, None);
        assert_eq!(first.closes.load(Ordering::Acquire), 1);
        assert!(slot.current().is_none());
        // The next command dials a replacement; the old hold cannot release it.
        assert_eq!(slot.run("c".into()).await.as_deref(), Some("c"));
        let second = dials.borrow()[0].clone();
        let (_, kept) = slot.borrow().await.unwrap();
        drop(hold);
        tokio::time::advance(Duration::from_secs(60)).await;
        tokio::task::yield_now().await;
        assert_eq!(second.closes.load(Ordering::Acquire), 0);
        drop(kept);
        // Let the idle timer start before time moves.
        tokio::task::yield_now().await;
        tokio::time::advance(Duration::from_secs(46)).await;
        tokio::task::yield_now().await;
        assert_eq!(second.closes.load(Ordering::Acquire), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn idleness_starts_only_after_the_last_command_and_hold() {
        let (dials, _seen) = watch::channel(Vec::new());
        let slot = slot(dials, watch::channel(true).1);
        let conn = Arc::new(Fake::default());
        slot.put(conn.clone());
        let (_, hold) = slot.borrow().await.unwrap();
        let running = tokio::spawn({
            let slot = slot.clone();
            async move { slot.run("x".into()).await }
        });
        tokio::task::yield_now().await;
        // The last hold ends while a command still runs.
        drop(hold);
        tokio::time::advance(Duration::from_secs(60)).await;
        tokio::task::yield_now().await;
        assert_eq!(conn.closes.load(Ordering::Acquire), 0);
        conn.release.send_replace(true);
        assert_eq!(running.await.unwrap().as_deref(), Some("x"));
        tokio::task::yield_now().await;
        tokio::time::advance(Duration::from_secs(44)).await;
        tokio::task::yield_now().await;
        assert_eq!(conn.closes.load(Ordering::Acquire), 0);
        tokio::time::advance(Duration::from_secs(2)).await;
        tokio::task::yield_now().await;
        assert_eq!(conn.closes.load(Ordering::Acquire), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn commands_and_forwards_share_a_bounded_number_of_opens() {
        let (dials, seen) = watch::channel(Vec::new());
        let slot = slot(dials, watch::channel(true).1);
        let conn = Arc::new(Fake::default());
        conn.traffic.store(true, Ordering::Release);
        slot.put(conn.clone());
        let (_, hold) = slot.borrow().await.unwrap();
        // Eight opens nobody answers, while a forward keeps receiving.
        let pending: Vec<_> = (0..8)
            .map(|i| {
                let slot = slot.clone();
                tokio::spawn(async move { slot.run(format!("p{i}")).await })
            })
            .collect();
        conn.started.subscribe().wait_for(|n| *n == 8).await.unwrap();
        let openings = slot.openings();
        assert_eq!(openings.available_permits(), 0);
        // A forward and a ninth command are both refused at once.
        assert!(openings.clone().try_acquire_owned().is_err());
        let ninth = tokio::time::timeout(Duration::from_secs(1), slot.run("ninth".into())).await;
        assert_eq!(ninth, Ok(None));
        assert_eq!(*conn.started.borrow(), 8);
        // A lost connection gives every open back.
        conn.stall.store(true, Ordering::Release);
        conn.close();
        conn.release.send_replace(true);
        for task in pending {
            assert_eq!(task.await.unwrap(), None);
        }
        assert_eq!(openings.available_permits(), 8);
        drop(hold);
        assert_eq!(slot.run("after".into()).await.as_deref(), Some("after"));
        // Nothing refused stays busy: the replacement retires when idle.
        let fresh = seen.borrow()[0].clone();
        tokio::task::yield_now().await;
        tokio::time::advance(Duration::from_secs(46)).await;
        tokio::task::yield_now().await;
        assert_eq!(fresh.closes.load(Ordering::Acquire), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn a_cleanup_tries_a_fresh_connection_only_when_its_channel_never_opened() {
        use super::super::slot::clean;
        let now = tokio::time::Instant::now;
        let script = || "cleanup".to_string();
        let fresh = Arc::new(Fake::default());
        let dials = AtomicUsize::new(0);
        let dial = || {
            dials.fetch_add(1, Ordering::AcqRel);
            std::future::ready(Some(fresh.clone()))
        };
        // Refused: the script never left, so the fresh connection sends it.
        let held = Arc::new(Fake::default());
        held.refuse.store(true, Ordering::Release);
        clean(Some(held.clone()), dial, script(), now()).await;
        assert_eq!(dials.load(Ordering::Acquire), 1);
        assert_eq!(*fresh.submitted.lock().unwrap(), ["cleanup"]);
        assert_eq!(held.closes.load(Ordering::Acquire), 1);
        assert_eq!(fresh.closes.load(Ordering::Acquire), 1);
        // Sent with an unknown result: never replayed.
        let held = Arc::new(Fake::default());
        held.stall.store(true, Ordering::Release);
        clean(Some(held.clone()), dial, script(), now()).await;
        assert_eq!(dials.load(Ordering::Acquire), 1);
        assert_eq!(*held.submitted.lock().unwrap(), ["cleanup"]);
        // A dead connection is not tried at all.
        let held = Arc::new(Fake::default());
        held.dead.store(true, Ordering::Release);
        clean(Some(held.clone()), dial, script(), now()).await;
        assert_eq!(dials.load(Ordering::Acquire), 2);
        assert!(held.submitted.lock().unwrap().is_empty());
        assert_eq!(fresh.submitted.lock().unwrap().len(), 2);
    }

    #[tokio::test(start_paused = true)]
    async fn refused_commands_do_not_postpone_retiring_an_idle_connection() {
        let (dials, _seen) = watch::channel(Vec::new());
        let slot = slot(dials, watch::channel(true).1);
        let conn = Arc::new(Fake::default());
        slot.put(conn.clone());
        let (_, hold) = slot.borrow().await.unwrap();
        // Unanswered forward opens keep every open while nothing else runs.
        let taken = slot.openings().try_acquire_many_owned(8).unwrap();
        drop(hold);
        tokio::task::yield_now().await;
        // A visible session keeps asking every five seconds and is refused.
        for _ in 0..8 {
            tokio::time::advance(Duration::from_secs(5)).await;
            assert_eq!(slot.run("poll".into()).await, None);
        }
        tokio::task::yield_now().await;
        assert_eq!(conn.closes.load(Ordering::Acquire), 0);
        // Retired at the deadline the last hold set.
        tokio::time::advance(Duration::from_secs(6)).await;
        tokio::task::yield_now().await;
        assert_eq!(conn.closes.load(Ordering::Acquire), 1);
        assert_eq!(*conn.started.borrow(), 0);
        drop(taken);
    }

    /// Polls `future` on this thread, which has no runtime of its own.
    fn block_on<F: std::future::Future>(future: F) -> F::Output {
        struct Unpark(std::thread::Thread);
        impl std::task::Wake for Unpark {
            fn wake(self: Arc<Self>) {
                self.0.unpark();
            }
        }
        let waker = std::task::Waker::from(Arc::new(Unpark(std::thread::current())));
        let mut context = std::task::Context::from_waker(&waker);
        let mut future = std::pin::pin!(future);
        loop {
            if let std::task::Poll::Ready(value) = future.as_mut().poll(&mut context) {
                return value;
            }
            std::thread::park();
        }
    }

    #[test]
    fn a_caller_without_a_runtime_connects_a_cold_slot_on_the_slot_runtime() {
        let kernel = crate::Kernel::new();
        let dials = Arc::new(AtomicUsize::new(0));
        let counted = dials.clone();
        let slot: Arc<Slot<Fake>> = Slot::new(
            Box::new(move || {
                let counted = counted.clone();
                Box::pin(async move {
                    // Connecting needs the runtime's timers.
                    tokio::time::timeout(Duration::from_secs(60), std::future::ready(()))
                        .await
                        .ok()?;
                    counted.fetch_add(1, Ordering::AcqRel);
                    let conn = Arc::new(Fake::default());
                    conn.release.send_replace(true);
                    Some(conn)
                })
            }),
            8,
            Duration::from_secs(45),
            kernel.handle().clone(),
        );
        let (conn, hold) = block_on(slot.borrow()).unwrap();
        assert!(Arc::ptr_eq(&conn, &slot.current().unwrap()));
        drop(hold);
        // A retired connection is dialed again for a command just the same.
        slot.current().unwrap().close();
        assert_eq!(block_on(slot.run("x".into())).as_deref(), Some("x"));
        assert_eq!(dials.load(Ordering::Acquire), 2);
        slot.close();
    }

    #[tokio::test(start_paused = true)]
    async fn a_connection_that_arrives_after_closing_is_closed() {
        let (dials, mut seen) = watch::channel(Vec::new());
        let (open, gate) = watch::channel(false);
        let slot = slot(dials, gate);
        let pending = tokio::spawn({
            let slot = slot.clone();
            async move { slot.run("late".into()).await }
        });
        // The slot closes while its dial is under way.
        seen.changed().await.unwrap();
        assert!(seen.borrow_and_update().is_empty());
        slot.close();
        open.send_replace(true);
        assert_eq!(pending.await.unwrap(), None);
        let late = seen.borrow()[0].clone();
        assert_eq!(late.closes.load(Ordering::Acquire), 1);
        assert!(slot.borrow().await.is_none());
    }
}

mod admission {
    use super::super::*;
    use crate::control::Notice;
    use crate::session::fake::{bounded, op, port, seed};

    fn options() -> MoshOptions {
        MoshOptions {
            startup: None,
            observer: None,
            suppress_login: true,
            client: None,
            text: MoshText::default(),
        }
    }

    /// Acknowledges batches until both owners ended; each must end once and
    /// then be disposable, with no later terminal notice.
    async fn both_end_once(port: &Port, owners: [OperationId; 2]) {
        let mut ended = Vec::new();
        while !owners.iter().all(|o| ended.contains(o)) {
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
            for item in batch.items {
                if let Notice::Terminal { op, .. } = item {
                    ended.push(op);
                }
            }
        }
        for owner in owners {
            assert_eq!(ended.iter().filter(|o| **o == owner).count(), 1, "{ended:?}");
            assert!(port.dispose(owner).await.unwrap());
        }
        let later = tokio::time::timeout(Duration::from_secs(60), port.next_control()).await;
        if let Ok(Ok(batch)) = later {
            assert!(
                !batch.items.iter().any(|n| matches!(n, Notice::Terminal { .. })),
                "{:?}",
                batch.items
            );
        }
    }

    async fn admit(port: &Port, seed: Seed) -> Admission {
        let executor = SshExecutor::new(tokio::runtime::Handle::current());
        port.open_mosh_with(op(1), op(2), executor, seed, options(), None, Arc::default())
            .await
            .unwrap()
    }

    #[tokio::test(start_paused = true)]
    async fn a_connector_that_never_runs_still_settles_the_guard() {
        bounded(async {
            let port = port();
            // A screen that cannot start drops the connector uncalled.
            let mut seed = seed();
            seed.size.cols = 1;
            assert_eq!(admit(&port, seed).await, Admission::Accepted);
            both_end_once(&port, [op(1), op(2)]).await;
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn an_attempt_stopped_before_its_first_poll_still_settles_the_guard() {
        bounded(async {
            let port = port();
            // The ledger is idle, so the admission and the stop queued
            // behind it run before the screen task is ever polled.
            port.dispatch(|_, _| ()).await.unwrap();
            let opening = tokio::spawn({
                let port = port.clone();
                async move { admit(&port, seed()).await }
            });
            assert!(port.cancel(op(1)).await.unwrap().is_some());
            assert_eq!(opening.await.unwrap(), Admission::Accepted);
            both_end_once(&port, [op(1), op(2)]).await;
        })
        .await;
    }
}

mod approval {
    use super::super::*;
    use crate::control::Notice;
    use crate::platform::Pending;
    use crate::session::fake::{Fake, bounded, op, open, port, seed};
    use moke_ssh::hooks::{AsyncHooks, Hop};

    /// What the host saw: an authentication with the serial of its request,
    /// or an end of authentication with the prompt it names.
    type Seen = (&'static str, Option<u64>);

    /// What the host saw and which requests' last notices it acknowledged.
    struct Host {
        record: watch::Receiver<Vec<Seen>>,
        acked: watch::Receiver<Vec<OperationId>>,
    }

    /// Answers authentication with an approval prompt and records requests in
    /// the order it fetched them. Each answer runs in its own task, as in the
    /// host's pool; one that ends authentication waits while `held`.
    fn host(port: &Port, held: watch::Receiver<bool>) -> Host {
        let (seen, record) = watch::channel(Vec::new());
        let (ended, acked) = watch::channel(Vec::new());
        let port = port.clone();
        tokio::spawn(async move {
            while let Ok(batch) = port.next_control().await {
                for item in &batch.items {
                    let Notice::Request { id, .. } = *item else {
                        continue;
                    };
                    let Ok(Some((request, _))) = port.host_request(id).await else {
                        continue;
                    };
                    let (seen_as, answer) = match request {
                        HostRequest::Authenticate { .. } => {
                            (("authenticate", Some(id.owner.serial)), HostAnswer::Approval)
                        }
                        HostRequest::Authenticated { approval } => {
                            (("authenticated", approval), HostAnswer::Done)
                        }
                        _ => (("other", None), HostAnswer::Failed),
                    };
                    // Recorded before the answer can release anyone.
                    seen.send_modify(|v| v.push(seen_as));
                    let (port, mut held) = (port.clone(), held.clone());
                    tokio::spawn(async move {
                        if seen_as.0 == "authenticated" {
                            let _ = held.wait_for(|h| !*h).await;
                        }
                        let _ = port.host_answer(id, answer).await;
                    });
                }
                if port.ack(batch.instance, batch.sequence).await != Ok(true) {
                    break;
                }
                // A request may be disposed once its terminal notice is acknowledged.
                ended.send_modify(|v| {
                    v.extend(batch.items.iter().filter_map(|n| match *n {
                        Notice::Terminal { op, .. } => Some(op),
                        _ => None,
                    }))
                });
            }
        });
        Host { record, acked }
    }

    fn dial(port: &Port, notices: &mpsc::Sender<Progress>) -> Arc<Platform> {
        Arc::new(Platform {
            port: port.clone(),
            root: op(1),
            target: Arc::new(seed().target),
            epoch: SessionNetworkEpoch(0),
            notices: notices.clone(),
            approval: DialApproval::new(port),
        })
    }

    /// The serial of the request that showed the dial's prompt.
    async fn prompt(platform: &Platform, record: &mut watch::Receiver<Vec<Seen>>) -> u64 {
        let none = platform.credentials(Hop::Target, Box::new(|| false)).await;
        assert!(matches!(none, Ok(moke_ssh::Credential::None)));
        let seen = record.borrow_and_update().clone();
        let Some(&("authenticate", Some(serial))) = seen.last() else {
            panic!("{seen:?}")
        };
        serial
    }

    /// Takes every free slot with a request the host answers at once.
    async fn fill(port: &Port, record: &mut watch::Receiver<Vec<Seen>>) -> Vec<OperationId> {
        let before = record.borrow().iter().filter(|s| s.0 == "other").count();
        let mut taken = Vec::new();
        while let Some(op) = port
            .dispatch(|l, now| {
                let filler = Pending {
                    request: HostRequest::Prepare,
                    sink: None,
                    settle: None,
                };
                l.request(op(1), filler, now)
            })
            .await
            .unwrap()
        {
            taken.push(op);
        }
        let all = before + taken.len();
        record
            .wait_for(|r| r.iter().filter(|s| s.0 == "other").count() == all)
            .await
            .unwrap();
        taken
    }

    fn ended(record: &watch::Receiver<Vec<Seen>>) -> Vec<Option<u64>> {
        let seen = record.borrow();
        seen.iter().filter(|s| s.0 == "authenticated").map(|s| s.1).collect()
    }

    #[tokio::test(start_paused = true)]
    async fn an_abandoned_dial_takes_back_its_own_prompt_before_the_next_dial_of_its_root() {
        bounded(async {
            let port = port();
            let _session = open(&port, op(1), Fake::new().connector()).await;
            let (hold, held) = watch::channel(true);
            let mut record = host(&port, held).record;
            let prompts: Arc<tokio::sync::Mutex<()>> = Arc::default();
            let (notices, _progress) = mpsc::channel(16);
            // A dial that showed a prompt is abandoned.
            let first = dial(&port, &notices);
            let a = prompt(&first, &mut record).await;
            assert!(first.approval.shown());
            let turn = prompts.clone().lock_owned().await;
            drop(Withdraw {
                platform: first,
                turn: Some(turn),
            });
            // The next dial gets its turn only once the host took that prompt back.
            record.wait_for(|r| r.len() == 2).await.unwrap();
            assert_eq!(ended(&record), [Some(a)]);
            assert!(prompts.try_lock().is_err());
            hold.send_replace(false);
            drop(prompts.clone().lock_owned().await);
            // The next dial's prompt has its own name, which a late end of
            // the first dial does not carry.
            let next = dial(&port, &notices);
            let b = prompt(&next, &mut record).await;
            assert_ne!(a, b);
            assert!(matches!(
                next.authenticated(),
                HostRequest::Authenticated { approval: Some(n) } if n == b
            ));
            // A dial without a prompt names none and takes nothing back; one
            // that settled its prompt itself sends nothing more.
            let quiet = dial(&port, &notices);
            assert!(matches!(
                quiet.authenticated(),
                HostRequest::Authenticated { approval: None }
            ));
            drop(Withdraw {
                platform: quiet,
                turn: Some(prompts.clone().lock_owned().await),
            });
            Withdraw {
                platform: next,
                turn: Some(prompts.clone().lock_owned().await),
            }
            .finish();
            drop(prompts.clone().lock_owned().await);
            tokio::task::yield_now().await;
            assert_eq!(record.borrow().len(), 3);
        })
        .await;
    }

    #[tokio::test(start_paused = true)]
    async fn a_withdrawal_the_host_did_not_answer_goes_again() {
        bounded(async {
            let port = port();
            let _session = open(&port, op(1), Fake::new().connector()).await;
            let (hold, held) = watch::channel(false);
            let Host {
                mut record,
                mut acked,
            } = host(&port, held);
            let prompts: Arc<tokio::sync::Mutex<()>> = Arc::default();
            let (notices, _progress) = mpsc::channel(16);
            // Gives one filler's slot back once the host acknowledged its end.
            let mut free = async |taken: &mut Vec<OperationId>| {
                let op = taken.pop().unwrap();
                acked.wait_for(|a| a.contains(&op)).await.unwrap();
                assert!(port.dispose(op).await.unwrap());
            };
            // The next holder of the root's turn sees what the host was asked
            // by the time it got the turn.
            let watching = record.clone();
            let next_turn = || {
                let (prompts, record) = (prompts.clone(), watching.clone());
                tokio::spawn(async move {
                    let _turn = prompts.lock_owned().await;
                    ended(&record)
                })
            };
            let first = dial(&port, &notices);
            let a = prompt(&first, &mut record).await;
            // Every free slot is taken.
            let mut taken = fill(&port, &mut record).await;
            drop(Withdraw {
                platform: first,
                turn: Some(prompts.clone().lock_owned().await),
            });
            // The withdrawal asks first and is refused; the ledger answers in order.
            tokio::task::yield_now().await;
            port.resume().await.unwrap();
            let waiting = next_turn();
            free(&mut taken).await;
            // It goes once a slot is free and keeps the turn until then.
            assert_eq!(waiting.await.unwrap(), [Some(a)]);
            // One the host held past its deadline goes again.
            for _ in 0..3 {
                free(&mut taken).await;
            }
            let second = dial(&port, &notices);
            let b = prompt(&second, &mut record).await;
            hold.send_replace(true);
            drop(Withdraw {
                platform: second,
                turn: Some(prompts.clone().lock_owned().await),
            });
            let waiting = next_turn();
            record
                .wait_for(|r| r.iter().filter(|s| *s == &("authenticated", Some(b))).count() == 2)
                .await
                .unwrap();
            hold.send_replace(false);
            assert_eq!(waiting.await.unwrap(), [Some(a), Some(b), Some(b)]);
            // A refused withdrawal stops once its root ended, whose host
            // closes its prompts itself.
            free(&mut taken).await;
            let third = dial(&port, &notices);
            prompt(&third, &mut record).await;
            fill(&port, &mut record).await;
            port.cancel(op(1)).await.unwrap();
            drop(Withdraw {
                platform: third,
                turn: Some(prompts.clone().lock_owned().await),
            });
            assert_eq!(next_turn().await.unwrap().len(), 3);
        })
        .await;
    }

    /// The prompt on show, as the host keeps it: the request that showed it
    /// and its latest banner.
    type Shown = Option<(u64, String)>;

    /// Applies requests to one prompt as the host does, each by the request
    /// that showed it. Routes and banners wait while `held`, each in its own
    /// task, as the host's pool would run them. Returns the prompt on show
    /// and how many routes and banners it fetched and applied.
    fn prompts(
        port: &Port,
        held: watch::Receiver<bool>,
    ) -> (watch::Receiver<Shown>, watch::Receiver<(usize, usize)>) {
        let (shown, current) = watch::channel::<Shown>(None);
        let (count, counted) = watch::channel((0, 0));
        let port = port.clone();
        tokio::spawn(async move {
            while let Ok(batch) = port.next_control().await {
                for item in &batch.items {
                    let Notice::Request { id, .. } = *item else {
                        continue;
                    };
                    let Ok(Some((request, _))) = port.host_request(id).await else {
                        continue;
                    };
                    let late = matches!(request, HostRequest::Route { .. } | HostRequest::Banner { .. });
                    if late {
                        count.send_modify(|c| c.0 += 1);
                    }
                    let (port, shown, count, mut held) =
                        (port.clone(), shown.clone(), count.clone(), held.clone());
                    tokio::spawn(async move {
                        if late {
                            let _ = held.wait_for(|h| !*h).await;
                        }
                        let ends = |approval: Option<u64>| {
                            shown.send_if_modified(|s| {
                                let ends = approval.is_some() && s.as_ref().map(|s| s.0) == approval;
                                if ends {
                                    *s = None;
                                }
                                ends
                            });
                        };
                        let answer = match request {
                            HostRequest::Authenticate { .. } => {
                                shown.send_replace(Some((id.owner.serial, String::new())));
                                HostAnswer::Approval
                            }
                            HostRequest::Route { approval, .. } => {
                                ends(approval);
                                HostAnswer::Failed
                            }
                            HostRequest::Banner { approval, text, .. } => {
                                shown.send_if_modified(|s| match s {
                                    Some((n, banner)) if Some(*n) == approval => {
                                        *banner = text;
                                        true
                                    }
                                    _ => false,
                                });
                                HostAnswer::Done
                            }
                            HostRequest::Authenticated { approval } => {
                                ends(approval);
                                HostAnswer::Done
                            }
                            _ => HostAnswer::Failed,
                        };
                        if late {
                            count.send_modify(|c| c.1 += 1);
                        }
                        let _ = port.host_answer(id, answer).await;
                    });
                }
                if port.ack(batch.instance, batch.sequence).await != Ok(true) {
                    break;
                }
            }
        });
        (current, counted)
    }

    #[tokio::test(start_paused = true)]
    async fn a_late_route_or_banner_of_an_abandoned_dial_leaves_the_next_prompt() {
        bounded(async {
            let port = port();
            let _session = open(&port, op(1), Fake::new().connector()).await;
            let (hold, held) = watch::channel(false);
            let (mut shown, mut counted) = prompts(&port, held);
            let (notices, mut progress) = mpsc::channel(64);
            tokio::spawn(async move { while progress.recv().await.is_some() {} });
            let serial = |shown: &watch::Receiver<Shown>| shown.borrow().as_ref().map(|s| s.0);
            // Within one dial, the next hop ends the earlier hop's prompt and
            // a banner reaches the prompt on show.
            let one = dial(&port, &notices);
            one.credentials(Hop::Jump, Box::new(|| false)).await.unwrap();
            assert!(serial(&shown).is_some());
            let _ = one.before_dial(Hop::Target).await;
            assert_eq!(*shown.borrow(), None);
            one.credentials(Hop::Target, Box::new(|| false)).await.unwrap();
            one.auth_banner(Hop::Target, "check".into()).await.unwrap();
            assert_eq!(shown.borrow().as_ref().map(|s| s.1.as_str()), Some("check"));
            one.withdraw().await;
            assert_eq!(*shown.borrow(), None);
            // A dial shows its prompt; its next hop's route and a banner reach
            // the host and wait there while the dial is abandoned.
            hold.send_replace(true);
            let first = dial(&port, &notices);
            first.credentials(Hop::Jump, Box::new(|| false)).await.unwrap();
            let a = serial(&shown).unwrap();
            let route = tokio::spawn({
                let first = first.clone();
                async move { first.before_dial(Hop::Target).await }
            });
            let banner = tokio::spawn({
                let first = first.clone();
                async move { first.auth_banner(Hop::Jump, "late".into()).await }
            });
            counted.wait_for(|c| c.0 == 2).await.unwrap();
            route.abort();
            banner.abort();
            let prompts: Arc<tokio::sync::Mutex<()>> = Arc::default();
            drop(Withdraw {
                platform: first,
                turn: Some(prompts.clone().lock_owned().await),
            });
            drop(prompts.clone().lock_owned().await);
            assert_eq!(*shown.borrow(), None);
            // The next dial shows its prompt before the late requests land.
            let next = dial(&port, &notices);
            next.credentials(Hop::Jump, Box::new(|| false)).await.unwrap();
            let b = serial(&shown).unwrap();
            assert_ne!(a, b);
            hold.send_replace(false);
            counted.wait_for(|c| c.1 == 2).await.unwrap();
            assert_eq!(*shown.borrow_and_update(), Some((b, String::new())));
        })
        .await;
    }
}
