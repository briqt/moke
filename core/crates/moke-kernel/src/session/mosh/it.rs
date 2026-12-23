// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Interoperability through the in-process driver and a disposable server.
use super::client::{Client, Launch, Launcher, Reclaim};
use super::*;
use crate::control::Notice;
use std::collections::HashMap;
use std::time::Duration;
use tokio::net::UdpSocket;

include!("../../../tests/support/front.rs");

fn env(name: &str) -> String {
    std::env::var(name).unwrap_or_else(|_| panic!("{name} is required"))
}

fn target() -> EffectiveTarget {
    use moke_domain::{RouteAuth, RouteEndpoint};
    let addr = env("MOKE_SSH_IT");
    let (host, port) = addr.rsplit_once(':').unwrap();
    EffectiveTarget {
        host: RouteHost {
            id: "m".into(),
            telnet: false,
            use_mosh: true,
            auth: RouteAuth::Password,
            network_id: String::new(),
            jump_id: String::new(),
            endpoint: RouteEndpoint {
                address: host.into(),
                port: port.parse().unwrap(),
                username: env("MOKE_SSH_IT_USER"),
            },
        },
        jump: None,
        network: None,
    }
}

fn seed(id: &str) -> Seed {
    Seed {
        id: id.into(),
        target: target(),
        epoch: 0,
        text: Text {
            connecting: String::new(),
            failed: "failed".into(),
            errors: HashMap::new(),
            disconnected: "lost".into(),
            normal: "finished".into(),
            interrupted: "interrupted".into(),
            command_exit: String::new(),
        },
        size: moke_vt::Size {
            cols: 80,
            rows: 24,
            cell_width: 8,
            cell_height: 16,
        },
        cursor: 0,
        palette: None,
        forwards: Vec::new(),
    }
}

fn options() -> MoshOptions {
    MoshOptions {
        startup: None,
        observer: None,
        suppress_login: true,
        server: None,
        text: MoshText {
            failed: "failed: {reason}".into(),
            server_missing: "missing".into(),
            bootstrap_timeout: "timeout".into(),
            unparsed: "unparsed".into(),
            server_exit_status: "status {code}".into(),
            via_network: "via".into(),
            bootstrapping: "bootstrapping".into(),
            client_starting: "starting {port}".into(),
        },
    }
}

fn direct(kernel: &crate::Kernel) -> Arc<dyn Launcher> {
    Arc::new(native::Native {
        pools: kernel.pools.clone(),
    })
}

fn lifecycle(hooks: &Hooks, opened: usize, exchanged: bool) {
    let get = |c: &std::sync::atomic::AtomicUsize| c.load(Ordering::Acquire);
    assert_eq!(
        (
            get(&hooks.spawned),
            get(&hooks.exited),
            get(&hooks.reclaimed)
        ),
        (opened, opened, opened)
    );
    if exchanged {
        assert!(get(&hooks.trace.sent) > 0 && get(&hooks.trace.received) > 0);
    }
}

/// A host that trusts the server, answers passwords and counts them per root.
struct Host {
    authentications: Arc<Mutex<HashMap<u64, usize>>>,
    terminals: watch::Sender<Vec<OperationId>>,
    /// Routes other than the default target, per root.
    routes: Arc<Mutex<HashMap<u64, EffectiveTarget>>>,
    /// The first server it was asked to trust.
    server: Arc<OnceLock<HostKeys>>,
}
impl Host {
    fn start(port: &Port) -> Arc<Self> {
        let host = Arc::new(Self {
            authentications: Arc::default(),
            terminals: watch::Sender::new(Vec::new()),
            routes: Arc::default(),
            server: Arc::default(),
        });
        let (port, me) = (port.clone(), host.clone());
        tokio::spawn(async move {
            while let Ok(batch) = port.next_control().await {
                let (mut ended, mut finished) = (Vec::new(), Vec::new());
                for item in &batch.items {
                    match *item {
                        Notice::Request { id, source } => {
                            let (port, counts) = (port.clone(), me.authentications.clone());
                            let route = me.routes.lock().unwrap().get(&source).cloned();
                            let server = me.server.clone();
                            tokio::spawn(async move {
                                // A request revoked before its body was read is
                                // still answered by its ID, so it can be reclaimed.
                                let Ok(Some((request, _))) = port.host_request(id).await else {
                                    let _ = port.host_answer(id, HostAnswer::Failed).await;
                                    let _ = port.dispose(id.owner).await;
                                    return;
                                };
                                let answer = match request {
                                    HostRequest::Prepare => HostAnswer::Commands {
                                        startup: None,
                                        login: String::new(),
                                        trust_wait: false,
                                    },
                                    HostRequest::Route { .. } => HostAnswer::Route {
                                        lineage: 0,
                                        target: route.unwrap_or_else(target),
                                        epoch: 0,
                                    },
                                    HostRequest::Verify { fingerprint, .. } => {
                                        let _ = server.set(HostKeys {
                                            target: fingerprint,
                                            jump: None,
                                        });
                                        HostAnswer::Verified {
                                            trusted: true,
                                            changed: false,
                                            notice: None,
                                        }
                                    }
                                    HostRequest::Authenticate { .. } => {
                                        *counts.lock().unwrap().entry(source).or_default() += 1;
                                        HostAnswer::Password {
                                            value: env("MOKE_SSH_IT_PASS"),
                                        }
                                    }
                                    HostRequest::Banner { .. }
                                    | HostRequest::Authenticated { .. } => HostAnswer::Done,
                                    HostRequest::Diagnostic { code, .. } => {
                                        HostAnswer::Failure {
                                            message: String::new(),
                                            code: Some(code),
                                        }
                                    }
                                    _ => HostAnswer::Failed,
                                };
                                let _ = port.host_answer(id, answer).await;
                                // A request that holds nothing ends with its answer.
                                let _ = port.dispose(id.owner).await;
                            });
                        }
                        Notice::Terminal { op, .. } => {
                            ended.push(op);
                            if op.serial >> 63 != 0 {
                                finished.push(op);
                            }
                        }
                        Notice::Handoff { id, .. } | Notice::Release { id, .. } => {
                            finished.push(id.owner);
                        }
                        _ => {}
                    }
                }
                // An end counts once its batch is acknowledged, so the owner
                // can be disposed right away.
                if port.ack(batch.instance, batch.sequence).await != Ok(true) {
                    break;
                }
                me.terminals.send_modify(|v| v.extend(ended));
                for op in finished {
                    let _ = port.dispose(op).await;
                }
            }
        });
        host
    }
    /// Both roots of a session route to `target`.
    fn route(&self, roots: [OperationId; 2], target: &EffectiveTarget) {
        let mut routes = self.routes.lock().unwrap();
        for root in roots {
            routes.insert(root.serial, target.clone());
        }
    }
    fn authentications(&self, root: OperationId) -> usize {
        self.authentications
            .lock()
            .unwrap()
            .get(&root.serial)
            .copied()
            .unwrap_or(0)
    }
    async fn ended(&self, op: OperationId) -> usize {
        let mut rx = self.terminals.subscribe();
        rx.wait_for(|v| v.contains(&op)).await.unwrap();
        rx.borrow().iter().filter(|o| **o == op).count()
    }
}

/// Bounded real-time test body.
/// The kernel outlives the body, so its runtime is never dropped inside it.
fn run(test: impl FnOnce(Arc<crate::Kernel>) -> std::pin::Pin<Box<dyn Future<Output = ()>>>) {
    let kernel = Arc::new(crate::Kernel::new());
    let handle = kernel.handle().clone();
    let body = test(kernel.clone());
    handle.block_on(async {
        tokio::time::timeout(Duration::from_secs(120), body)
            .await
            .expect("mosh fixture deadline")
    });
}

fn ids(port: &Port, serial: u64) -> (OperationId, OperationId) {
    let id = |serial| OperationId {
        instance: port.instance(),
        serial,
    };
    (id(serial), id(serial + 1))
}

async fn text(session: &Session) -> String {
    session
        .turn(|d| d.terminal().transcript_text().unwrap())
        .await
        .unwrap_or_default()
}

async fn screen_shows(session: &Session, marker: &str) {
    let mut after = 0;
    let wait = async {
        loop {
            if text(session).await.contains(marker) {
                return true;
            }
            let Ok(snapshot) = session.next(after).await else {
                return false;
            };
            if snapshot.update.eof {
                return text(session).await.contains(marker);
            }
            after = snapshot.through;
        }
    };
    let shown = tokio::time::timeout(Duration::from_secs(30), wait).await;
    assert!(
        shown == Ok(true),
        "{marker} never appeared: {:?}",
        text(session).await
    );
}

/// The client must have drawn the remote screen before it gets input; some
/// client versions fail on a keystroke that arrives earlier.
async fn type_line(session: &Session, line: &str) {
    screen_shows(session, "$").await;
    let bytes = format!("{line}\r").into_bytes();
    let result = session
        .turn(move |d| d.input(Input::Bytes(bytes), Source::User))
        .await
        .unwrap();
    assert_eq!(result, crate::rules::InputResult::Accepted);
}

/// A separate connection that counts processes carrying the instance marker.
async fn instances(dialer: &Dialer, instance: &str) -> usize {
    let route = dialer.connect(false).await.expect("inspection connection");
    let script = format!(
        "python3 -c \"import os,sys; m=sys.argv[1].encode(); print(sum(1 for p in os.listdir('/proc') if p.isdigit() and m in open('/proc/'+p+'/cmdline','rb').read()))\" MOKE_MOSH_INSTANCE=\"{instance}\" 2>/dev/null"
    );
    let output = ssh::command(&route, &script).await.unwrap_or_default();
    route.close();
    // The inspecting command itself carries the marker once.
    output.trim().parse::<usize>().unwrap_or(usize::MAX).saturating_sub(1)
}

async fn gone(dialer: &Dialer, instance: &str) {
    tokio::time::timeout(Duration::from_secs(15), async {
        while instances(dialer, instance).await != 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("server instance is still running");
}

/// Dials the server that `host` was asked to trust first.
fn inspector(port: &Port, executor: &SshExecutor, host: &Host) -> Dialer {
    Dialer {
        session: OperationId { instance:port.instance(), serial:1000 },
        port: port.clone(),
        root: OperationId {
            instance: port.instance(),
            serial: 1000,
        },
        target: Arc::new(target()),
        epoch: 0,
        executor: executor.clone(),
        dial: Arc::default(),
        server: host.server.clone(),
        prompts: Arc::default(),
    }
}

struct Opened {
    session: Session,
    slot: Arc<Slot<SshSession>>,
    instance: String,
}

async fn open(
    kernel: &crate::Kernel,
    serial: u64,
    launcher: Arc<dyn Launcher>,
    hooks: Hooks,
) -> (OperationId, OperationId, Arc<Hooks>) {
    open_seeded(kernel, serial, seed(&serial.to_string()), launcher, hooks).await
}

async fn open_seeded(
    kernel: &crate::Kernel,
    serial: u64,
    seed: Seed,
    launcher: Arc<dyn Launcher>,
    hooks: Hooks,
) -> (OperationId, OperationId, Arc<Hooks>) {
    let (op, guard) = ids(&kernel.port, serial);
    let hooks = Arc::new(hooks);
    assert_eq!(
        kernel
            .port
            .open_mosh_with(
                op,
                guard,
                kernel.ssh.clone(),
                seed,
                options(),
                launcher,
                hooks.clone(),
            )
            .await
            .unwrap(),
        Admission::Accepted
    );
    (op, guard, hooks)
}

async fn ready(kernel: &crate::Kernel, op: OperationId, hooks: &Hooks) -> Opened {
    let session = kernel.port.session(op).await.unwrap().unwrap();
    let mut after = 0;
    loop {
        let snapshot = session.next(after).await.unwrap();
        after = snapshot.through;
        if snapshot.established {
            break;
        }
        assert!(snapshot.stage != Stage::Failed, "{}", text(&session).await);
    }
    Opened {
        session,
        slot: hooks.slot.lock().unwrap().clone().unwrap(),
        instance: hooks.instance.lock().unwrap().clone().unwrap(),
    }
}

fn gate() -> (Gate, watch::Receiver<bool>, watch::Sender<bool>) {
    let (reached, seen) = watch::channel(false);
    let (release, released) = watch::channel(false);
    (
        Gate {
            reached,
            release: released,
        },
        seen,
        release,
    )
}

#[test]
#[ignore = "requires a mosh server container"]
fn a_ready_client_shows_remote_output_and_ends_with_the_server() {
    run(|kernel| {
        Box::pin(async move {
            let port = kernel.port.clone();
            let host = Host::start(&port);
            let launcher = direct(&kernel);
            // By name: the client takes only the address the bootstrap reached.
            let mut named = seed("1");
            named.target.host.endpoint.address = "localhost".into();
            let (op, guard) = ids(&port, 1);
            host.route([op, guard], &named.target);
            let (op, guard, hooks) =
                open_seeded(&kernel, 1, named, launcher, Hooks::default()).await;
            let opened = ready(&kernel, op, &hooks).await;
            let reported = opened.session.turn(|d| d.ready.clone()).await.unwrap();
            assert_eq!(
                reported,
                Some(TmuxReady {
                    nonce: None,
                    capability: None,
                    require_owner: true
                })
            );
            // The first command reuses the bootstrap connection.
            assert_eq!(
                opened.slot.run("printf reused".into()).await.as_deref(),
                Ok("reused")
            );
            assert_eq!(host.authentications(op), 1);
            // The marker is assembled remotely, so typed input cannot show it.
            type_line(&opened.session, "printf 'D%sNE\\n' O; exit").await;
            assert_eq!(host.ended(op).await, 1);
            let (stage, code, failure) = opened
                .session
                .turn(|d| (d.stage, d.display_code, d.failure()))
                .await
                .unwrap();
            assert_eq!(
                (stage, code, failure),
                (Stage::Ended, 0, None),
                "{}",
                text(&opened.session).await
            );
            let shown = text(&opened.session).await;
            let done = shown.find("DONE").expect("remote output");
            assert!(shown[done..].contains("finished"), "{shown}");
            assert_eq!(host.ended(guard).await, 1);
            lifecycle(&hooks, 1, true);
            gone(&inspector(&port, &kernel.ssh, &host), &opened.instance).await;
            // The server ended with its client; the guard had nothing to do.
            assert_eq!(counts(&hooks), (1, 1, 0));
            assert!(port.dispose(op).await.unwrap());
            assert!(port.dispose(guard).await.unwrap());
        })
    });
}

/// Bootstrap commits, captures on the bootstrap connection and cleanups.
fn counts(hooks: &Hooks) -> (usize, usize, usize) {
    let get = |c: &std::sync::atomic::AtomicUsize| c.load(std::sync::atomic::Ordering::Acquire);
    (get(&hooks.commits), get(&hooks.captures), get(&hooks.cleanups))
}

#[test]
#[ignore = "requires a mosh server container"]
fn a_driver_failure_after_udp_start_cleans_up_the_server() {
    run(|kernel| {
        Box::pin(async move {
            let port = kernel.port.clone();
            let host = Host::start(&port);
            let hooks = Hooks {
                fail_after_open: true,
                ..Default::default()
            };
            let (op, guard, hooks) = open(&kernel, 1, direct(&kernel), hooks).await;
            assert_eq!(host.ended(op).await, 1);
            let session = port.session(op).await.unwrap().unwrap();
            let (stage, key) = session.turn(|d| (d.stage, d.failure_key.clone())).await.unwrap();
            assert_eq!((stage, key.as_str()), (Stage::Failed, "MoshConnectFailed:Stopped"));
            let shown = text(&session).await;
            assert!(shown.contains("failed: unparsed") && !shown.contains("Stopped"), "{shown}");
            assert_eq!(host.ended(guard).await, 1);
            lifecycle(&hooks, 1, false);
            // The cleanup ran on the connection that already existed.
            assert_eq!(host.authentications(op) + host.authentications(guard), 1);
            assert_eq!(counts(&hooks), (1, 1, 1));
            let instance = hooks.instance.lock().unwrap().clone().unwrap();
            gone(&inspector(&port, &kernel.ssh, &host), &instance).await;
            assert!(port.dispose(op).await.unwrap());
            assert!(port.dispose(guard).await.unwrap());
        })
    });
}

/// Stops the session at a gate and checks both owners end once.
async fn stopped_at(
    kernel: &crate::Kernel,
    host: &Host,
    serial: u64,
    launcher: Arc<dyn Launcher>,
    hooks: Hooks,
    seen: &mut watch::Receiver<bool>,
    release: &watch::Sender<bool>,
) -> (OperationId, OperationId, String, Arc<Hooks>) {
    let port = kernel.port.clone();
    let (op, guard, hooks) = open(kernel, serial, launcher, hooks).await;
    seen.wait_for(|v| *v).await.unwrap();
    let session = port.session(op).await.unwrap().unwrap();
    // The stop has returned before the attempt may continue.
    session.stop();
    release.send_replace(true);
    assert_eq!(host.ended(op).await, 1);
    assert_eq!(host.ended(guard).await, 1);

    let instance = hooks.instance.lock().unwrap().clone().unwrap();
    (op, guard, instance, hooks)
}

#[test]
#[ignore = "requires a mosh server container"]
fn closing_before_commit_after_commit_or_after_the_client_started_leaves_no_server() {
    run(|kernel| {
        Box::pin(async move {
            let port = kernel.port.clone();
            // One reader of the control plane per kernel.
            let host = Host::start(&port);
            let inspect = inspector(&port, &kernel.ssh, &host);
            let launcher = direct(&kernel);
            // Before the commit: the server command never runs.
            let (gate1, mut seen, release) = gate();
            let hooks = Hooks {
                before_commit: Some(gate1),
                ..Hooks::default()
            };
            let (op, guard, instance, hooks) =
                stopped_at(&kernel, &host, 1, launcher.clone(), hooks, &mut seen, &release).await;
            assert_eq!(instances(&inspect, &instance).await, 0);
            assert_eq!(host.authentications(op), 1);
            assert_eq!(counts(&hooks), (0, 0, 0));
            lifecycle(&hooks, 0, false);
            assert!(port.dispose(guard).await.unwrap());
            // After the commit: the original connection proves and ends it.
            let (gate2, mut seen, release) = gate();
            let hooks = Hooks {
                after_commit: Some(gate2),
                ..Hooks::default()
            };
            let (op2, guard, instance, hooks) =
                stopped_at(&kernel, &host, 3, launcher.clone(), hooks, &mut seen, &release).await;
            gone(&inspect, &instance).await;
            assert_eq!(host.authentications(op2) + host.authentications(guard), 1);
            lifecycle(&hooks, 0, false);
            assert_eq!(counts(&hooks), (1, 1, 1));
            assert!(port.dispose(guard).await.unwrap());
            // After the client started: the client is reaped, the server ended.
            // The launch stays held, so the stop rather than a ready client
            // ends the attempt.
            let (gate3, mut seen, _held) = gate();
            let held = Arc::new(Held {
                inner: launcher.clone(),
                gate: gate3,
            });
            let unrelated = watch::channel(false).0;
            let (op3, guard, instance, hooks) =
                stopped_at(&kernel, &host, 5, held, Hooks::default(), &mut seen, &unrelated).await;
            gone(&inspect, &instance).await;
            assert_eq!(host.authentications(op3) + host.authentications(guard), 1);
            lifecycle(&hooks, 1, false);
            assert_eq!(counts(&hooks), (1, 1, 1));
            assert!(port.dispose(guard).await.unwrap());
            // After the commit, with a login shell that starts the server only
            // after the attempt would have timed out: the bootstrap connection
            // follows it there, then proves and ends it.
            // A unique FIFO lets the inspector observe and release this shell.
            // The remote alarm bounds it even if the test process disappears.
            let path = format!("/tmp/ready-{:x}", port.instance());
            let (late, mut entered) = watch::channel(false);
            let hooks = Hooks {
                prelude: Some(format!(
                    "python3 -c 'import os,signal; signal.alarm(40); p=\"{path}\"; os.mkfifo(p,384); open(p).readline(); os.unlink(p)' && "
                )),
                late: Some(late),
                ..Default::default()
            };
            let (op4, guard, hooks) = open(&kernel, 7, launcher.clone(), hooks).await;
            let check = inspect.connect(false).await.unwrap();
            let waiting = tokio::time::timeout(Duration::from_secs(25), async {
                loop {
                    let command = format!("test -p {path} && printf ready");
                    if ssh::command(&check, &command).await.as_deref() == Some("ready") {
                        break;
                    }
                    tokio::task::yield_now().await;
                }
                port.session(op4).await.unwrap().unwrap().stop();
                entered.wait_for(|v| *v).await.unwrap();
            })
            .await;
            let release = format!("test -p {path} && echo go > {path}");
            let released = ssh::command(&check, &release).await;
            check.close();
            waiting.unwrap();
            assert!(released.is_some());
            assert_eq!(host.ended(op4).await, 1);
            assert_eq!(host.ended(guard).await, 1);
            let instance = hooks.instance.lock().unwrap().clone().unwrap();
            lifecycle(&hooks, 0, false);
            gone(&inspect, &instance).await;
            assert_eq!(host.authentications(op4) + host.authentications(guard), 1);
            assert_eq!(counts(&hooks), (1, 1, 1));
            assert!(port.dispose(guard).await.unwrap());
            for op in [op, op2, op3, op4] {
                assert!(port.dispose(op).await.unwrap());
            }
        })
    });
}

/// Pauses once the inner client has started.
struct Held {
    inner: Arc<dyn Launcher>,
    gate: Gate,
}
impl Launcher for Held {
    fn launch(
        &self,
        launch: Launch,
        reclaim: Reclaim,
    ) -> Io<Result<Arc<dyn Client>, client::ClientError>> {
        let inner = self.inner.launch(launch, reclaim);
        let reached = self.gate.reached.clone();
        let mut release = self.gate.release.clone();
        Box::pin(async move {
            let client = inner.await?;
            reached.send_replace(true);
            let _ = release.wait_for(|v| *v).await;
            Ok(client)
        })
    }
}

/// The local port of a forward to `port` of the server, or how it is shown.
async fn forward(session: &Session, request: u64, port: u16) -> Result<u16, crate::forward::State> {
    use crate::forward::Conclusion;
    let target = target_of(port);
    let admission = session.forward_start(request, target.clone(), None);
    assert_eq!(admission, Admission::Accepted);
    match session.forward_outcome(request).await {
        Some(Conclusion::Started { local_port, .. }) => Ok(local_port),
        Some(Conclusion::Failed { revision }) => {
            let view = session.forwards(revision - 1).await;
            Err(view.entries.iter().find(|e| e.target == target).unwrap().state)
        }
        other => panic!("{other:?}"),
    }
}

#[test]
#[ignore = "requires a mosh server container"]
fn a_lost_control_connection_is_dialed_again_while_the_terminal_stays_up() {
    run(|kernel| {
        Box::pin(async move {
            let port = kernel.port.clone();
            let host = Host::start(&port);
            let launcher = direct(&kernel);
            let (name, leads) = watch::channel(env("MOKE_SSH_IT"));
            let mut named = seed("named");
            named.target.host.endpoint.address = "127.0.0.1".into();
            named.target.host.endpoint.port = front(leads).await.into();
            let target = named.target.clone();
            let (op, guard) = ids(&port, 1);
            host.route([op, guard], &target);
            let (op, guard, hooks) =
                open_seeded(&kernel, 1, named, launcher.clone(), Hooks::default()).await;
            let opened = ready(&kernel, op, &hooks).await;
            assert_eq!(opened.slot.run("printf one".into()).await.as_deref(), Ok("one"));
            assert_eq!(host.authentications(op), 1);
            opened.slot.current().unwrap().close();
            assert_eq!(opened.slot.run("printf two".into()).await.as_deref(), Ok("two"));
            assert_eq!(host.authentications(op), 2);
            // A forward hold shares the connection and keeps it.
            let (route, hold) = opened.slot.borrow().await.unwrap();
            assert!(Arc::ptr_eq(&route, &opened.slot.current().unwrap()));
            drop(hold);
            // A forward lease counts against the same opens and gives its
            // open back once the channel is open.
            let lease = opened.session.forward_lease().await.unwrap();
            let openings = opened.slot.openings();
            assert!(Arc::ptr_eq(&lease.openings, &openings));
            let permit = openings.clone().try_acquire_owned().unwrap();
            drop(lease.tunnel.open("127.0.0.1", 22, permit).await.expect("forwarded channel"));
            assert_eq!(openings.available_permits(), 8);
            drop(lease);
            // The name leads to another server now, which the host trusts as
            // well. The terminal is not there: no command and no forward goes
            // to it, not even a login.
            let (op2, guard2, hooks2) = open(&kernel, 3, launcher.clone(), Hooks::default()).await;
            let beside = ready(&kernel, op2, &hooks2).await;
            assert!(beside.slot.run(OTHER_SERVER.into()).await.is_ok());
            let other = forward(&beside.session, 1, 2222).await.unwrap();
            while !banner(other).await {
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
            name.send_replace(format!("127.0.0.1:{other}"));
            opened.slot.current().unwrap().close();
            let refused = opened.slot.run("printf no".into()).await;
            assert_eq!(refused, Err(Unreached::OtherServer));
            let refused = forward(&opened.session, 1, 22).await;
            assert_eq!(refused, Err(crate::forward::State::OtherServer));
            assert_eq!(host.authentications(op), 2);
            // Nor does a terminal that is opened on behalf of this one.
            let (op3, guard3) = ids(&port, 5);
            host.route([op3, guard3], &target);
            let mut derived = seed("derived");
            derived.target = target;
            let mut options = options();
            options.server = opened.session.server();
            assert!(options.server.is_some());
            let hooks3 = Arc::new(Hooks::default());
            let ssh = kernel.ssh.clone();
            let admission = port
                .open_mosh_with(op3, guard3, ssh, derived, options, launcher, hooks3.clone())
                .await;
            assert_eq!(admission.unwrap(), Admission::Accepted);
            assert_eq!((host.ended(op3).await, host.ended(guard3).await), (1, 1));
            let derived = port.session(op3).await.unwrap().unwrap();
            let snapshot = derived.next(0).await.unwrap();
            assert_eq!(snapshot.stage, Stage::Rejected);
            assert_eq!(snapshot.failure_key, "OtherServer");
            assert_eq!(host.authentications(op3) + host.authentications(guard3), 0);
            assert_eq!(hooks3.commits.load(Ordering::Acquire), 0);
            derived.stop();
            for op in [op3, guard3] {
                assert!(port.dispose(op).await.unwrap());
            }
            type_line(&opened.session, "printf 'R%sK\\n' O").await;
            screen_shows(&opened.session, "ROK").await;
            // Back at the first server, a forward finds it at once, and the
            // commands go on over the same connection.
            name.send_replace(env("MOKE_SSH_IT"));
            assert!(banner(forward(&opened.session, 2, 22).await.unwrap()).await);
            assert_eq!(opened.slot.run("printf three".into()).await.as_deref(), Ok("three"));
            assert_eq!(host.authentications(op), 3);
            for (session, op, guard, hooks) in [
                (&beside.session, op2, guard2, &hooks2),
                (&opened.session, op, guard, &hooks),
            ] {
                session.stop();
                assert_eq!(host.ended(op).await, 1);
                assert_eq!(host.ended(guard).await, 1);
                lifecycle(hooks, 1, true);
            }
            gone(&inspector(&port, &kernel.ssh, &host), &beside.instance).await;
            for op in [op2, guard2] {
                assert!(port.dispose(op).await.unwrap());
            }
            gone(&inspector(&port, &kernel.ssh, &host), &opened.instance).await;
            assert!(port.dispose(op).await.unwrap());
            assert!(port.dispose(guard).await.unwrap());
        })
    });
}

#[test]
#[ignore = "requires a mosh server container"]
fn forwards_through_the_control_connection_and_dial_again_after_loss() {
    use crate::forward::{Conclusion, State};
    run(|kernel| {
        Box::pin(async move {
            let port = kernel.port.clone();
            let host = Host::start(&port);
            let launcher = direct(&kernel);
            let (op, guard, hooks) = open(&kernel, 1, launcher, Hooks::default()).await;
            let opened = ready(&kernel, op, &hooks).await;
            let session = &opened.session;
            let target = target_of(22);
            let start = |request| async move {
                assert_eq!(
                    session.forward_start(request, target_of(22), None),
                    Admission::Accepted
                );
                match session.forward_outcome(request).await {
                    Some(Conclusion::Started { local_port, .. }) => local_port,
                    other => panic!("{other:?}"),
                }
            };
            let local = start(1).await;
            assert!(banner(local).await);
            assert_eq!(host.authentications(op), 1);
            // The held connection ends: the forward fails in place, and a
            // retry dials a new one.
            opened.slot.current().unwrap().close();
            let mut after = 0;
            loop {
                let view = session.forwards(after).await;
                let lost =
                    |e: &crate::forward::Entry| e.target == target && e.state == State::Failed;
                if view.entries.iter().any(lost) {
                    break;
                }
                after = view.revision;
            }
            let local = start(2).await;
            assert_eq!(host.authentications(op), 2);
            assert!(banner(local).await);
            // The listener opens channels from the opens its connection
            // shares with commands: with all eight taken, a connection is
            // refused alone, and served again once they are back.
            let taken = opened.slot.openings().try_acquire_many_owned(8).unwrap();
            assert!(!banner(local).await);
            drop(taken);
            assert!(banner(local).await);
            // An active listener ends with the session itself.
            screen_shows(session, "$").await;
            session.stop();
            session.forwards_idle().await;
            assert!(tokio::net::TcpStream::connect(("127.0.0.1", local)).await.is_err());
            assert_eq!(host.ended(op).await, 1);
            assert_eq!(host.ended(guard).await, 1);
            lifecycle(&hooks, 1, true);
            gone(&inspector(&port, &kernel.ssh, &host), &opened.instance).await;
            assert!(port.dispose(op).await.unwrap());
            assert!(port.dispose(guard).await.unwrap());
        })
    });
}

fn target_of(port: u16) -> crate::forward::Target {
    crate::forward::Target {
        host: "127.0.0.1".into(),
        port,
    }
}

/// Sends the client's datagrams through a forwarder whose upstream socket,
/// and so its source port, can be replaced. It reports each switch and the
/// bytes each upstream socket carried in both directions.
struct Roaming {
    inner: Arc<dyn Launcher>,
    impair: Option<Arc<Impair>>,
    swap: watch::Receiver<u32>,
    /// The source ports before and after each switch.
    switched: watch::Sender<Vec<(u16, u16)>>,
    /// Bytes sent and received per upstream socket, oldest first.
    traffic: watch::Sender<Vec<(usize, usize)>>,
}
impl Launcher for Roaming {
    fn launch(
        &self,
        mut launch: Launch,
        reclaim: Reclaim,
    ) -> Io<Result<Arc<dyn Client>, client::ClientError>> {
        let inner = self.inner.clone();
        let mut swap = self.swap.clone();
        let impair = self.impair.clone();
        let trace = launch.setup.hooks.trace.clone();
        let (switched, traffic) = (self.switched.clone(), self.traffic.clone());
        Box::pin(async move {
            let server = launch.endpoint;
            let local = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            launch.endpoint = local.local_addr().unwrap();
            let connected = async move || {
                let upstream = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                upstream.connect(server).await.unwrap();
                upstream
            };
            tokio::spawn(async move {
                let mut client = None;
                let mut held = Vec::new();
                let mut swaps = true;
                let (mut down, mut up) = ([0u8; 4096], [0u8; 4096]);
                let mut upstream = connected().await;
                traffic.send_modify(|t| t.push((0, 0)));
                loop {
                    tokio::select! {
                        Ok((n, from)) = local.recv_from(&mut down) => {
                            client = Some(from);
                            if let Some(test) = &impair {
                                test.source.send_replace(from.port());
                                let group = trace.group.lock().unwrap().clone();
                                if let Some((number,ids)) = group {
                                    let id=u64::from_be_bytes(down[..8].try_into().unwrap());
                                    if let Some(index)=ids.iter().position(|&v|v==id) {
                                        if index != 0 { held.push(down[..n].to_vec()); }
                                        if held.len()+1 == ids.len() {
                                            for bytes in held.drain(..).rev() {
                                                upstream.send(&bytes).await.unwrap();
                                                upstream.send(&bytes).await.unwrap();
                                            }
                                            test.group.send_replace(Some((number,ids)));
                                        }
                                        continue;
                                    }
                                }
                            }
                            if upstream.send(&down[..n]).await.is_ok() {
                                traffic.send_modify(|t| t.last_mut().unwrap().0 += n);
                            }
                        }
                        Ok(n) = upstream.recv(&mut up) => {
                            traffic.send_modify(|t| t.last_mut().unwrap().1 += n);
                            if let Some(to) = client {
                                let _ = local.send_to(&up[..n], to).await;
                            }
                        }
                        changed = swap.changed(), if swaps => {
                            if changed.is_err() {
                                swaps = false;
                                continue;
                            }
                            // The old socket stays bound until the new one is,
                            // so the source port really changes.
                            let next = connected().await;
                            let port = |s: &UdpSocket| s.local_addr().unwrap().port();
                            let ports = (port(&upstream), port(&next));
                            upstream = next;
                            traffic.send_modify(|t| t.push((0, 0)));
                            switched.send_modify(|v| v.push(ports));
                        }
                    }
                }
            });
            inner.launch(launch, reclaim).await
        })
    }
}

#[test]
#[ignore = "requires a mosh server container"]
fn the_client_follows_a_new_source_port_without_the_session_noticing() {
    run(|kernel| {
        Box::pin(async move {
            let port = kernel.port.clone();
            let host = Host::start(&port);
            let (swap, swapped) = watch::channel(0);
            let (switched, traffic) = (watch::Sender::new(Vec::new()), watch::Sender::new(Vec::new()));
            let launcher = Arc::new(Roaming {
                inner: direct(&kernel),
                impair: None,
                swap: swapped,
                switched: switched.clone(),
                traffic: traffic.clone(),
            });
            let (op, guard, hooks) = open(&kernel, 1, launcher, Hooks::default()).await;
            let opened = ready(&kernel, op, &hooks).await;
            type_line(&opened.session, "printf 'R%sM\\n' 1").await;
            screen_shows(&opened.session, "R1M").await;
            swap.send_replace(1);
            // Only once the forwarder has moved to a different port.
            let ports = switched.subscribe().wait_for(|v| !v.is_empty()).await.unwrap()[0];
            assert_ne!(ports.0, ports.1);
            type_line(&opened.session, "printf 'R%sM\\n' 2").await;
            screen_shows(&opened.session, "R2M").await;
            // The new port carried the exchange both ways.
            let mut moved = traffic.subscribe();
            let both = moved.wait_for(|t| t.len() == 2 && t[1].0 > 0 && t[1].1 > 0);
            tokio::time::timeout(Duration::from_secs(30), both)
                .await
                .expect("traffic on the new port")
                .unwrap();
            type_line(&opened.session, "exit").await;
            assert_eq!(host.ended(op).await, 1);
            assert_eq!(host.authentications(op), 1);
            assert_eq!(host.ended(guard).await, 1);
            lifecycle(&hooks, 1, true);
            gone(&inspector(&port, &kernel.ssh, &host), &opened.instance).await;
            assert!(port.dispose(op).await.unwrap());
            assert!(port.dispose(guard).await.unwrap());
        })
    });
}

struct Impair {
    source: watch::Sender<u16>,
    group: watch::Sender<Option<(u64, Vec<u64>)>>,
}

async fn send(session: &Session, bytes: Vec<u8>) {
    assert_eq!(
        session
            .turn(move |d| d.input(Input::Bytes(bytes), Source::User))
            .await
            .unwrap(),
        InputResult::Accepted
    );
}

async fn complete(kernel: &crate::Kernel, host: &Host, opened: &Opened, hooks: &Hooks) {
    let port = &kernel.port;
    let (op, guard) = ids(port, 1);
    assert_eq!(host.ended(op).await, 1);
    assert_eq!(host.ended(guard).await, 1);
    lifecycle(hooks, 1, true);
    assert_eq!(counts(hooks), (1, 1, 0));
    assert_eq!(host.authentications(op), 1);
    gone(&inspector(port, &kernel.ssh, host), &opened.instance).await;
    assert!(port.dispose(op).await.unwrap());
    assert!(port.dispose(guard).await.unwrap());
}

#[test]
#[ignore = "requires a mosh server container"]
fn rendered_rows_enter_history_once() {
    run(|kernel| {
        Box::pin(async move {
            let host = Host::start(&kernel.port);
            let (op, _, hooks) = open(&kernel, 1, direct(&kernel), Hooks::default()).await;
            let opened = ready(&kernel, op, &hooks).await;
            let s = &opened.session;
            // Ordinary line output. The cursor waits on a blank last line, so
            // each scroll moves only the rows above it.
            type_line(s, "stty -echo; for i in $(seq 1 30); do printf 'record-%02d-end\\n' $i; read x; done; while read n; do printf '\\0337\\033[Hsize-%s-%s\\0338' $n \"$(stty size)\"; done; stty size").await;
            for i in 1..=30 {
                screen_shows(s, &format!("record-{i:02}-end")).await;
                if i < 30 {
                    send(s, vec![13]).await;
                }
            }
            s.turn(|d| {
                let t = d.terminal();
                let hits = t.search(t.version(), "record-01-end").unwrap();
                assert_eq!(hits.len(), 1);
                let span = hits[0][0];
                assert!(span.row < 0);
                let point = |col| moke_vt::Point { row: span.row, col };
                let copied = t
                    .select(t.version(), point(span.start), point(span.start + 12))
                    .unwrap();
                assert_eq!(copied, "record-01-end");
            })
            .await
            .unwrap();
            let above = |d: &mut Display| {
                let t = d.terminal();
                let hits = t.search(t.version(), "record-01-end").unwrap();
                (t.history().unwrap(), hits.len(), hits[0][0].row)
            };
            let before = s.turn(above).await.unwrap();
            send(s, vec![13]).await;
            // As when a keyboard opens and closes. The remote answers each size
            // in place, so only the size itself could move a row.
            for n in 0..6 {
                let rows = if n % 2 == 0 { 14 } else { 24 };
                s.turn(move |d| {
                    let size = Size { rows, ..d.size };
                    d.control(Mutation::Resize { size, anchor: None }).unwrap();
                })
                .await
                .unwrap();
                send(s, format!("{n}\r").into_bytes()).await;
                screen_shows(s, &format!("size-{n}-{rows} 80")).await;
                assert_eq!(s.turn(above).await.unwrap(), before, "{rows} rows");
            }
            s.turn(|d| {
                d.control(Mutation::Resize {
                    size: Size {
                        cols: 96,
                        rows: 28,
                        ..d.size
                    },
                    anchor: None,
                })
                .unwrap();
            })
            .await
            .unwrap();
            send(s, vec![4]).await;
            screen_shows(s, "28 96").await;
            send(s,b"seq 1 160; printf '\\033[?1049hALT-VIEW'; read x; printf '\\033[?1049lBACK-VIEW'; exit\r".to_vec()).await;
            screen_shows(s, "ALT-VIEW").await;
            send(s, vec![13]).await;
            host.ended(op).await;
            let shown = text(s).await;
            assert!(shown.contains("BACK-VIEW"));
            assert_eq!(shown.matches("record-01-end").count(), 1);
            complete(&kernel, &host, &opened, &hooks).await;
        })
    });
}

#[test]
#[ignore = "requires a mosh server container"]
fn loss_reordering_and_rebind_keep_one_input_stream() {
    run(|kernel| {
        Box::pin(async move {
            let host = Host::start(&kernel.port);
            let (swap, swapped) = watch::channel(0);
            let switched = watch::Sender::new(Vec::new());
            let test = Arc::new(Impair {
                source: watch::Sender::new(0),
                group: watch::Sender::new(None),
            });
            let launcher = Arc::new(Roaming {
                inner: direct(&kernel),
                impair: Some(test.clone()),
                swap: swapped,
                switched: switched.clone(),
                traffic: watch::Sender::new(Vec::new()),
            });
            let (op, _, hooks) = open(&kernel, 1, launcher, Hooks::default()).await;
            let opened = ready(&kernel, op, &hooks).await;
            let s = &opened.session;
            type_line(s, "python3 -c 'import tty,sys,hashlib; tty.setraw(0); print(\"REC\"+\"EIVING\",flush=True); r=sys.stdin.buffer.readline; b=r(); print(\"\\rDATA%d:\"%len(b)+hashlib.sha256(b).hexdigest(),flush=True); print(\"\\rSECOND:\"+r().hex(),flush=True)'").await;
            screen_shows(s, "RECEIVING").await;
            let mut state = 123456u32;
            let mut bytes: Vec<_> = (0..8192)
                .map(|_| {
                    state = state.wrapping_mul(1664525).wrapping_add(1013904223);
                    33 + ((state >> 24) % 90) as u8
                })
                .collect();
            bytes.extend([30, b'.', 10]);
            send(s, bytes).await;
            let mut reports = test.group.subscribe();
            let (number, ids) = reports
                .wait_for(Option::is_some)
                .await
                .unwrap()
                .clone()
                .unwrap();
            assert!(number > 0 && ids.len() > 1 && ids.windows(2).all(|p| p[0] + 1 == p[1]));
            let digest =
                "DATA8195:3e14247463fb5e27ee8dcfe483c51f23d1a6a216d3ce3366cea8f1fcd46bf67f";
            screen_shows(s, digest).await;
            let old = *test.source.borrow();
            assert_ne!(old, 0);
            s.driver.get().unwrap().as_ref().unwrap().path_changed();
            test.source
                .subscribe()
                .wait_for(|port| *port != old)
                .await
                .unwrap();
            swap.send_replace(1);
            let change = switched
                .subscribe()
                .wait_for(|ports| !ports.is_empty())
                .await
                .unwrap()[0];
            assert_ne!(change.0, change.1);
            send(s, b"more\n".to_vec()).await;
            screen_shows(s, "SECOND:6d6f72650a").await;
            let shown = text(s).await;
            assert_eq!(shown.matches(digest).count(), 1);
            assert_eq!(shown.matches("SECOND:6d6f72650a").count(), 1);
            send(s, b"exit\r".to_vec()).await;
            complete(&kernel, &host, &opened, &hooks).await;
        })
    });
}

#[test]
#[ignore = "requires a mosh server container"]
fn final_screen_precedes_eof_under_backpressure() {
    run(|kernel| {
        Box::pin(async move {
            let host = Host::start(&kernel.port);
            let (tail, mut seen, release) = gate();
            let hooks = Hooks {
                tail: Some(tail),
                ..Default::default()
            };
            let (op, _, hooks) = open(&kernel, 1, direct(&kernel), hooks).await;
            let opened = ready(&kernel, op, &hooks).await;
            let s = &opened.session;
            type_line(
                s,
                "printf '\\033[?1000h\\033[?1006h\\033[?25l\\033[8;7;31mEND-%s-VIEW' LAST; exit",
            )
            .await;
            let held = tokio::time::timeout(Duration::from_secs(20), seen.wait_for(|v| *v)).await;
            let before = s
                .turn(|d| {
                    let result = d.input(Input::Bytes(vec![13]), Source::User);
                    let frozen = d.size;
                    d.control(Mutation::Resize {
                        size: Size { cols: 90, ..d.size },
                        anchor: None,
                    })
                    .unwrap();
                    (
                        d.stage,
                        result,
                        d.rejected_writes,
                        d.size == frozen,
                        d.snapshot(0).update.eof,
                    )
                })
                .await;
            release.send_replace(true);
            assert!(held.is_ok_and(|v| v.is_ok()));
            assert_eq!(
                before.unwrap(),
                (Stage::Draining, InputResult::Closed, 0, true, false)
            );
            assert_eq!(host.ended(op).await, 1);
            let shown = text(s).await;
            assert_eq!(shown.matches("END-LAST-VIEW").count(), 1);
            assert!(shown.find("END-LAST-VIEW").unwrap() < shown.find("finished").unwrap());
            s.turn(|d| {
                let snap = d.snapshot(0);
                assert!(snap.update.eof);
                assert_eq!(d.size.cols, 90);
                assert_eq!(snap.routes[0], moke_vt::engine::VtScrollRoute::Local);
                assert_eq!(
                    (d.stage, d.display_code, d.rejected_writes),
                    (Stage::Ended, 0, 0)
                );
                for binding in [1, 2] {
                    let frame = d
                        .frame(moke_vt::engine::VtFrameRequest {
                            session_id: "1".into(),
                            binding,
                            window_id: 1,
                            first_row: 0,
                            shift: None,
                            extra_rows: 0,
                            base_id: 0,
                            pending_id: 0,
                            part: 0,
                        })
                        .unwrap();
                    let stamp = frame.stamp().clone();
                    d.confirm(stamp.clone()).unwrap();
                    assert!(
                        d.terminal()
                            .visible_text(&stamp)
                            .unwrap()
                            .contains("END-LAST-VIEW")
                    );
                }
            })
            .await
            .unwrap();
            complete(&kernel, &host, &opened, &hooks).await;
        })
    });
}

/// Types, and waits until the keys have left for the link. The predictor
/// knows them then, even if nothing on the screen says so.
async fn press(session: &Session, keys: &str) {
    use moke_vt::engine::VtInput;
    let end = session.turn(|d| d.handed).await.unwrap() + keys.len() as u64;
    for key in keys.chars() {
        let input = match key {
            '\r' => VtInput::Physical {
                key: "ENTER".into(),
                modifiers: 0,
            },
            _ => VtInput::Character {
                scalar: key.into(),
                physical: false,
                modifiers: 0,
            },
        };
        let sent = session.turn(|d| d.input(Input::Encode(input, 1), Source::User));
        assert_eq!(sent.await.unwrap(), InputResult::Accepted);
    }
    tokio::time::timeout(Duration::from_secs(20), async {
        while session.turn(|d| d.handed).await.unwrap() < end {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("keys never left");
}

/// Waits for something in the session, looking whenever it changes.
async fn reaches(session: &Session, what: &str, holds: impl Fn(&mut Display) -> bool + Clone + Send + 'static) {
    let wait = async {
        loop {
            let seen = session.turn(|d| *d.changed.borrow()).await.unwrap();
            if session.turn(holds.clone()).await.unwrap() {
                return;
            }
            session.next(seen).await.unwrap();
        }
    };
    let reached = tokio::time::timeout(Duration::from_secs(20), wait).await;
    assert!(reached.is_ok(), "{what}: {}", text(session).await);
}

/// A presented screen covers the last byte that was typed.
async fn settled(session: &Session) {
    // The host does not hear of a report that comes after its screen.
    let wait = async {
        while session.turn(|d| d.covered != d.handed).await.unwrap() {
            tokio::task::yield_now().await;
        }
    };
    let covered = tokio::time::timeout(Duration::from_secs(20), wait).await;
    assert!(covered.is_ok(), "input was never settled: {}", text(session).await);
}

/// A server that stands still answers nothing, so whatever shows meanwhile
/// is a guess. No timing decides what this sees.
#[test]
#[ignore = "requires a mosh server container"]
fn keys_show_early_at_a_prompt_that_echoes_and_never_at_one_that_hides() {
    run(|kernel| {
        Box::pin(async move {
            use crate::session::fake::drawn_text;
            let host = Host::start(&kernel.port);
            let (op, _, hooks) = open(&kernel, 1, direct(&kernel), Hooks::default()).await;
            let opened = ready(&kernel, op, &hooks).await;
            let s = &opened.session;
            let signal = async |name: &str| {
                let script = format!("pkill -{name} -x mosh-server && printf done");
                assert_eq!(opened.slot.run(script).await.as_deref(), Ok("done"));
            };
            // The peer is late, so guesses that may be shown are shown now. The
            // session waits for that itself, and then for a much later time.
            let late = async || loop {
                let left = s.turn(|d| d.prediction_due().map(|due| due.saturating_sub(d.now())));
                let left = left.await.unwrap().expect("nothing is waited for");
                if left > Duration::from_secs(1) {
                    break;
                }
                tokio::time::sleep(left).await;
            };
            // Every command fits in the row of its prompt.
            let ask = "python3 -c \"from getpass import*;print('<%s>'%getpass())\"";
            for (secret, command, prompt, blind) in [
                ("Qread", "read -s x; echo \"<$x>\"", None, false),
                // The return and the secret, before anything is seen of either.
                ("Wblind", "read -s y; echo \"<$y>\"", None, true),
                ("Jasked", ask, Some("\nPassword:"), false),
            ] {
                // Keys typed ahead of the prompt would prove nothing.
                reaches(s, "no prompt", |d| {
                    let rows = d.size.rows.into();
                    let t = d.terminal();
                    let screen = t.read_rows(t.version(), 0, rows).unwrap();
                    let row = &screen.rows[screen.cursor.row as usize];
                    let before = row.cells[..screen.cursor.col.into()].iter();
                    before.map(|c| c.text.as_str()).collect::<String>().ends_with("$ ")
                })
                .await;
                let (most, last) = command.split_at(command.len() - 1);
                press(s, most).await;
                settled(s).await;
                screen_shows(s, most).await;
                signal("STOP").await;
                press(s, last).await;
                late().await;
                // So far the program echoed, and it is taken to go on.
                assert!(drawn_text(s, command).await);
                assert!(!text(s).await.contains(command));
                if !blind {
                    signal("CONT").await;
                    screen_shows(s, command).await;
                    settled(s).await;
                    press(s, "\r").await;
                    match prompt {
                        Some(prompt) => screen_shows(s, prompt).await,
                        None => {
                            reaches(s, "the command never ran", |d| {
                                let t = d.terminal();
                                t.read_rows(t.version(), 0, 1).unwrap().cursor.col == 0
                            })
                            .await;
                        }
                    }
                    settled(s).await;
                    signal("STOP").await;
                }
                // No screen in between may show a key of the secret either,
                // so look at everything that is shown from here on.
                s.turn(|d| d.shadows.clear()).await.unwrap();
                if blind {
                    press(s, "\r").await;
                }
                let (first, rest) = secret.split_at(3);
                press(s, first).await;
                late().await;
                signal("CONT").await;
                settled(s).await;
                // The server judges each of these on its own.
                for n in 0..rest.len() {
                    press(s, &rest[n..=n]).await;
                    settled(s).await;
                }
                press(s, "\r").await;
                screen_shows(s, &format!("<{secret}>")).await;
                settled(s).await;
                let shadows = s.turn(|d| std::mem::take(&mut d.shadows)).await.unwrap();
                let cells = shadows.iter().flat_map(|shadow| &shadow.cells);
                let guessed: String = cells.filter_map(|cell| cell.text).collect();
                assert!(!guessed.contains(|c| secret.contains(c)), "{secret}: {guessed}");
                let shown = text(s).await;
                assert_eq!(shown.matches(secret).count(), 1, "{shown}");
            }
            assert!(s.turn(|d| d.predictor.is_some()).await.unwrap());
            press(s, "exit\r").await;
            complete(&kernel, &host, &opened, &hooks).await;
        })
    });
}
