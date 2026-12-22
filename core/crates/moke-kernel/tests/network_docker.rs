// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Interoperability with the real network bridge. A line protocol program
//! named by MOKE_NETLINE calls only the bridge's public exports; a bridge
//! in this file drives it. The connection test also needs MOKE_NETWORK_SOCKS,
//! an upstream SOCKS5 proxy reachable from here, and MOKE_NETWORK_TARGET, an
//! SSH server as that proxy reaches it. Missing settings fail, they do not
//! skip. Run with `--ignored --test-threads=1`.

use moke_domain::network::codes::{NetCode, NetError};
use moke_kernel::clock::{Clock, Sample};
use moke_kernel::control::{Admission, OperationId};
use moke_kernel::network::bridge::{
    NetAnswer, NetBridge, NetCall, NetReply, Refused, Secret, Settle, Settled,
};
use moke_kernel::network::scope::GoScope;
use moke_kernel::network::{
    Bind, Boxed, Catalog, Config, Grant, Holder, HolderKind, Network, Retired, Review, Setup,
};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Shutdown, TcpStream};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, mpsc as sync_mpsc};
use std::time::{Duration, Instant};
use tokio::sync::mpsc::UnboundedSender;

const LIMIT: Duration = Duration::from_secs(60);
const STORE: OperationId = OperationId {
    instance: 77,
    serial: 2,
};
const ROOT: OperationId = OperationId {
    instance: 77,
    serial: 1,
};

fn env(name: &str) -> String {
    std::env::var(name).unwrap_or_else(|_| panic!("{name} is not set"))
}

enum Waiter {
    Kernel {
        due: u64,
        settle: UnboundedSender<Settled>,
        call: &'static str,
    },
    Direct(sync_mpsc::Sender<Value>),
}

/// The bridge behind the line protocol program.
struct LineBridge {
    stopped: tokio::sync::watch::Receiver<bool>,
    stdin: Mutex<ChildStdin>,
    child: Mutex<Child>,
    next: AtomicU64,
    waiting: Arc<Mutex<HashMap<u64, Waiter>>>,
    /// Before the first stop of this instance, open a ticket the kernel
    /// does not know about.
    sneak: Mutex<Option<String>>,
    sneaked: Mutex<Option<String>>,
    /// The last proxy instance the kernel started.
    started: Mutex<Option<String>>,
}

impl LineBridge {
    fn start() -> Arc<Self> {
        let mut child = Command::new(env("MOKE_NETLINE"))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .spawn()
            .expect("cannot start the line program");
        let stdout = child.stdout.take().unwrap();
        let waiting: Arc<Mutex<HashMap<u64, Waiter>>> = Arc::default();
        let (stopped, observed) = tokio::sync::watch::channel(false);
        let bridge = Arc::new(Self {
            stopped: observed,
            stdin: Mutex::new(child.stdin.take().unwrap()),
            child: Mutex::new(child),
            next: AtomicU64::new(1),
            waiting: waiting.clone(),
            sneak: Mutex::new(None),
            sneaked: Mutex::new(None),
            started: Mutex::new(None),
        });
        std::thread::spawn(move || {
            for line in BufReader::new(stdout).lines() {
                let Ok(line) = line else { return };
                let answer: Value = serde_json::from_str(&line).expect("bad answer");
                let id = answer["id"].as_u64().unwrap();
                match waiting.lock().unwrap().remove(&id) {
                    Some(Waiter::Kernel { due, settle, call }) => {
                        let reply = reply_of(call, &answer);
                        if call == "Stop" && reply == NetReply::Done {
                            stopped.send_replace(true);
                        }
                        let _ = settle.send(Settled {
                            due,
                            serial: id,
                            settle: Settle::Answer(NetAnswer::Reply(reply)),
                        });
                    }
                    Some(Waiter::Direct(tx)) => {
                        let _ = tx.send(answer);
                    }
                    None => {}
                }
            }
        });
        bridge
    }

    fn write(&self, id: u64, mut request: Value) {
        request["id"] = id.into();
        let mut stdin = self.stdin.lock().unwrap();
        writeln!(stdin, "{request}").unwrap();
        stdin.flush().unwrap();
    }

    /// One call straight to the bridge, outside the kernel.
    fn direct(&self, request: Value) -> Value {
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = sync_mpsc::channel();
        self.waiting.lock().unwrap().insert(id, Waiter::Direct(tx));
        self.write(id, request);
        rx.recv_timeout(LIMIT).expect("no answer")
    }
}

impl Drop for LineBridge {
    fn drop(&mut self) {
        let child = self.child.get_mut().unwrap();
        let _ = child.kill();
        let _ = child.wait();
    }
}

fn reply_of(call: &str, answer: &Value) -> NetReply {
    if !answer["ok"].as_bool().unwrap_or(false) {
        return NetReply::Error {
            raw: answer["error"].as_str().unwrap_or("").into(),
        };
    }
    let text = answer["text"].as_str().unwrap_or("");
    match call {
        "Leases" => NetReply::Count(answer["count"].as_u64().unwrap_or(0) as u32),
        "OpenDial" => {
            let dial: Value = serde_json::from_str(text).unwrap();
            let addr = dial["addr"].as_str().unwrap();
            let (host, port) = addr.rsplit_once(':').unwrap();
            NetReply::Dial {
                host: host.into(),
                port: port.parse().unwrap(),
                username: dial["username"].as_str().unwrap().into(),
                password: Secret::new(dial["password"].as_str().unwrap()),
            }
        }
        "OpenRelay" => {
            let relay: Value = serde_json::from_str(text).unwrap();
            NetReply::Port(relay["localPort"].as_u64().unwrap() as u16)
        }
        "DialError" => NetReply::Text(text.into()),
        _ => NetReply::Done,
    }
}

impl NetBridge for LineBridge {
    fn submit(
        &self,
        due: u64,
        call: NetCall,
        settle: UnboundedSender<Settled>,
    ) -> Result<(), Refused> {
        let serial = self.next.fetch_add(1, Ordering::Relaxed);
        let _ = settle.send(Settled {
            due,
            serial,
            settle: Settle::Admitted,
        });
        let local = |reply| {
            let _ = settle.send(Settled {
                due,
                serial,
                settle: Settle::Answer(NetAnswer::Reply(reply)),
            });
            Ok(())
        };
        let (name, request) = match &call {
            NetCall::RetireList | NetCall::IdentityList => return local(NetReply::Ids(vec![])),
            NetCall::Evicted { .. } => return local(NetReply::Done),
            NetCall::StartProxy {
                instance,
                kind,
                host,
                port,
                username,
                password,
                ..
            } => {
                *self.started.lock().unwrap() = Some(instance.clone());
                let config = json!({
                    "id": instance, "type": kind, "host": host, "port": port,
                    "username": username.expose(), "password": password.expose(),
                });
                (
                    "StartProxy",
                    json!({"call": "StartProxy", "config": config.to_string()}),
                )
            }
            NetCall::Stop { instance } => {
                if self.sneak.lock().unwrap().take().as_deref() == Some(instance) {
                    // Between the drained sample and the stop, a ticket opens.
                    let opened = self.direct(json!({"call": "OpenDial", "instance": instance}));
                    let dial: Value =
                        serde_json::from_str(opened["text"].as_str().unwrap()).unwrap();
                    *self.sneaked.lock().unwrap() = Some(dial["username"].as_str().unwrap().into());
                }
                ("Stop", json!({"call": "Stop", "instance": instance}))
            }
            NetCall::Leases { instance } => {
                ("Leases", json!({"call": "Leases", "instance": instance}))
            }
            NetCall::SweepTickets => ("SweepTickets", json!({"call": "SweepTickets"})),
            NetCall::OpenDial { instance, .. } => (
                "OpenDial",
                json!({"call": "OpenDial", "instance": instance}),
            ),
            NetCall::CancelDial { username } => (
                "CancelDial",
                json!({"call": "CancelDial", "username": username}),
            ),
            NetCall::DialError { username } => (
                "DialError",
                json!({"call": "DialError", "username": username}),
            ),
            other => panic!("not used by these tests: {other:?}"),
        };
        self.waiting.lock().unwrap().insert(
            serial,
            Waiter::Kernel {
                due,
                settle: settle.clone(),
                call: name,
            },
        );
        self.write(serial, request);
        Ok(())
    }
}

struct Wall(Instant);

impl Clock for Wall {
    fn sample(&self) -> Sample {
        let t = self.0.elapsed();
        Sample {
            elapsed: t,
            runnable: t,
        }
    }
}

struct Stored(Config);

impl Catalog for Stored {
    fn tailnets(&self) -> Boxed<'_, moke_kernel::network::NetworkList> {
        Box::pin(async { moke_kernel::network::NetworkList::Values(Default::default()) })
    }

    fn read(&self, network: &str) -> Boxed<'_, moke_kernel::network::CatalogRead> {
        let found = (network == self.0.network).then(|| (self.0.clone(), 1));
        Box::pin(async move { Ok(found) })
    }
}

/// The route never changes in these tests.
struct Fixed(Grant);

impl Review for Fixed {
    fn review(&mut self) -> Boxed<'_, Result<Grant, NetCode>> {
        Box::pin(async move { Ok(self.0.clone()) })
    }
}

fn proxy(upstream: &str) -> Config {
    let (host, port) = upstream.rsplit_once(':').unwrap();
    Config {
        network: "p".into(),
        revision: 1,
        epoch: 1,
        setup: Setup::Proxy {
            kind: "socks5".into(),
            host: host.into(),
            port: port.parse().unwrap(),
            username: Secret::default(),
            password: Secret::default(),
            ca: String::new(),
        },
    }
}

async fn runtime(bridge: Arc<LineBridge>, config: Config) -> Network {
    let net = Network::with_scope(GoScope::new());
    let opened = net.open(Bind {
        root: ROOT,
        bridge,
        catalog: Arc::new(Stored(config)),
        clock: Arc::new(Wall(Instant::now())),
        lineage: Arc::new(AtomicU64::new(1)),
        handle: tokio::runtime::Handle::current(),
        model: "Test".into(),
        instance: 0x77,
    });
    assert_eq!(opened, Admission::Accepted);
    let listed = tokio::time::timeout(LIMIT, net.listed()).await.unwrap();
    assert!(listed);
    net
}

fn holder(serial: u64, revoke: impl Fn() + Send + Sync + 'static) -> Holder {
    Holder {
        root: OperationId {
            instance: 77,
            serial,
        },
        kind: HolderKind::Session,
        revoke: Arc::new(revoke),
    }
}

async fn dial(net: &Network, config: &Config, holder: Holder) -> moke_kernel::network::Lease {
    let grant = config.grant(1);
    let mut review = Fixed(grant.clone());
    let lease = net.open_dial(holder, grant, None, &mut review);
    tokio::time::timeout(LIMIT, lease).await.unwrap().unwrap()
}

/// Retires until the retirement settles, as repeated calls from the host
/// would; each call waits for its own budget.
async fn retire_until_cleared(net: &Network) -> Retired {
    let deadline = Instant::now() + LIMIT;
    loop {
        let result = tokio::time::timeout(LIMIT, net.retire(STORE, "p", None, 2, true))
            .await
            .unwrap();
        if result != Retired::Unfinished || Instant::now() > deadline {
            return result;
        }
    }
}

/// L2a: a stop with a lease still open is refused with BUSY, as the core
/// reads it.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "needs the line protocol program"]
async fn a_stop_with_a_live_lease_reports_busy() {
    let bridge = LineBridge::start();
    let config = json!({"id": "p-busy", "type": "socks5", "host": "127.0.0.1", "port": 9});
    let started = bridge.direct(json!({"call": "StartProxy", "config": config.to_string()}));
    assert_eq!(started["ok"], true, "{started}");
    let opened = bridge.direct(json!({"call": "OpenDial", "instance": "p-busy"}));
    let ticket: Value = serde_json::from_str(opened["text"].as_str().unwrap()).unwrap();
    let stopped = bridge.direct(json!({"call": "Stop", "instance": "p-busy"}));
    let raw = stopped["error"].as_str().unwrap();
    assert_eq!(NetError::parse(raw).code, NetCode::Busy, "{raw}");
    bridge.direct(json!({"call": "CancelDial", "username": ticket["username"]}));
    let stopped = bridge.direct(json!({"call": "Stop", "instance": "p-busy"}));
    assert_eq!(stopped["ok"], true, "{stopped}");
    // A start that fails before any instance exists, for the start rules.
    let bad = json!({"id": "p-bad", "type": "socks9", "host": "h", "port": 1});
    let failed = bridge.direct(json!({"call": "StartProxy", "config": bad.to_string()}));
    let raw = failed["error"].as_str().unwrap();
    assert_eq!(NetError::parse(raw).code, NetCode::InvalidArgument, "{raw}");
}

/// L2b: a ticket that opens after the drained sample and before the stop
/// turns the real stop into BUSY; the retirement goes back to draining and
/// stops once the ticket is returned.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "needs the line protocol program"]
async fn a_lease_taken_after_sampling_turns_the_stop_busy() {
    let bridge = LineBridge::start();
    let config = proxy("127.0.0.1:9");
    let net = runtime(bridge.clone(), config.clone()).await;
    dial(&net, &config, holder(10, || {})).await.complete(false);
    let instance = bridge.started.lock().unwrap().clone().unwrap();
    *bridge.sneak.lock().unwrap() = Some(instance.clone());
    let first = tokio::time::timeout(LIMIT, net.retire(STORE, "p", None, 2, true))
        .await
        .unwrap();
    assert_eq!(first, Retired::Unfinished);
    let sneaked = bridge
        .sneaked
        .lock()
        .unwrap()
        .clone()
        .expect("no ticket opened");
    let leases = bridge.direct(json!({"call": "Leases", "instance": instance}));
    assert_eq!(leases["count"], 1);
    bridge.direct(json!({"call": "CancelDial", "username": sneaked}));
    // No second retirement request: the background tick must retry the stop.
    let mut stopped = bridge.stopped.clone();
    tokio::time::timeout(LIMIT, stopped.wait_for(|ok| *ok))
        .await
        .unwrap()
        .unwrap();
    assert!(tokio::time::timeout(LIMIT, net.finish(ROOT)).await.unwrap());
}

/// L1: a connection dials through a real lease and ends with its network.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "needs the line protocol program and the test proxy"]
async fn a_connection_dials_through_a_real_lease_and_ends_with_its_network() {
    let bridge = LineBridge::start();
    let config = proxy(&env("MOKE_NETWORK_SOCKS"));
    let target = env("MOKE_NETWORK_TARGET");
    let net = runtime(bridge.clone(), config.clone()).await;
    let stream: Arc<Mutex<Option<TcpStream>>> = Arc::default();
    let revoked = Arc::new(AtomicU64::new(0));
    let lease = {
        let stream = stream.clone();
        let revoked = revoked.clone();
        dial(
            &net,
            &config,
            holder(10, move || {
                revoked.fetch_add(1, Ordering::SeqCst);
                if let Some(s) = stream.lock().unwrap().take() {
                    let _ = s.shutdown(Shutdown::Both);
                }
            }),
        )
        .await
    };
    let (host, port, user, pass) = (
        lease.host.clone(),
        lease.port,
        lease.username.clone(),
        lease.password.expose().to_owned(),
    );
    let connected = tokio::task::spawn_blocking(move || {
        let address = std::net::SocketAddr::new(host.parse().unwrap(), port);
        let mut s = TcpStream::connect_timeout(&address, LIMIT).unwrap();
        s.set_write_timeout(Some(LIMIT)).unwrap();
        s.set_read_timeout(Some(LIMIT)).unwrap();
        socks5(&mut s, &user, &pass, &target);
        let mut banner = [0u8; 8];
        s.read_exact(&mut banner).unwrap();
        (s, banner)
    })
    .await
    .unwrap();
    assert_eq!(&connected.1, b"SSH-2.0-");
    *stream.lock().unwrap() = Some(connected.0);
    // The handshake succeeded through this ticket: the bridge counts it.
    let _connection = lease.complete(true);
    assert_eq!(
        retire_until_cleared(&net).await,
        Retired::Cleared { logged_out: true }
    );
    assert_eq!(revoked.load(Ordering::SeqCst), 1);
    assert!(stream.lock().unwrap().is_none());
}

/// A SOCKS5 CONNECT with username and password.
fn socks5(s: &mut TcpStream, user: &str, pass: &str, target: &str) {
    let mut reply = [0u8; 2];
    s.write_all(&[5, 1, 2]).unwrap();
    s.read_exact(&mut reply).unwrap();
    assert_eq!(reply, [5, 2]);
    let mut auth = vec![1, user.len() as u8];
    auth.extend(user.as_bytes());
    auth.push(pass.len() as u8);
    auth.extend(pass.as_bytes());
    s.write_all(&auth).unwrap();
    s.read_exact(&mut reply).unwrap();
    assert_eq!(reply, [1, 0]);
    let (host, port) = target.rsplit_once(':').unwrap();
    let port: u16 = port.parse().unwrap();
    let mut connect = vec![5, 1, 0, 3, host.len() as u8];
    connect.extend(host.as_bytes());
    connect.extend(port.to_be_bytes());
    s.write_all(&connect).unwrap();
    let mut head = [0u8; 4];
    s.read_exact(&mut head).unwrap();
    assert_eq!(head[1], 0, "connect refused: {head:?}");
    let skip = match head[3] {
        1 => 4 + 2,
        4 => 16 + 2,
        _ => {
            let mut n = [0u8; 1];
            s.read_exact(&mut n).unwrap();
            n[0] as usize + 2
        }
    };
    let mut rest = vec![0u8; skip];
    s.read_exact(&mut rest).unwrap();
}
