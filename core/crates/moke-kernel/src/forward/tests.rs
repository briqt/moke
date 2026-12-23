// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The executor in virtual time with scripted connections and sockets, and
//! once with real loopback sockets.
use super::fake::*;
use super::lease::Tunnel;
use super::registry::{CONNECTIONS, Grant, Registry};
use super::{Conclusion, State, Target};
use crate::control::Admission;
use crate::session::Unreached;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::runtime::Handle;
use tokio::sync::Semaphore;
use tokio::time::Instant;

fn t(port: u16) -> Target {
    Target {
        host: "localhost".into(),
        port,
    }
}

struct Bench {
    registry: Arc<Registry>,
    binder: Arc<FakeBinder>,
    tunnel: Arc<FakeTunnel>,
    provider: Arc<FakeProvider>,
    openings: Arc<Semaphore>,
    grant: Option<Grant>,
}

fn bench(auto: &[u16]) -> Bench {
    let binder = FakeBinder::new();
    let registry = Registry::with_binder(Handle::current(), auto, binder.clone());
    let tunnel = FakeTunnel::new();
    let provider = FakeProvider::new(Some(tunnel.clone()));
    let openings = Arc::new(Semaphore::new(64));
    let grant = Some(registry.authorize(provider.clone(), openings.clone()));
    Bench {
        registry,
        binder,
        tunnel,
        provider,
        openings,
        grant,
    }
}

impl Bench {
    fn admit(&self, request: u64, port: u16, local: Option<u16>) {
        assert_eq!(
            self.registry.start(request, t(port), local),
            Admission::Accepted
        );
    }
    async fn start(&self, request: u64, port: u16, local: Option<u16>) -> Conclusion {
        self.admit(request, port, local);
        self.registry.outcome(request).await.unwrap()
    }
    async fn active(&self, request: u64, port: u16) -> u16 {
        match self.start(request, port, None).await {
            Conclusion::Started { local_port, .. } => local_port,
            other => panic!("{other:?}"),
        }
    }
    async fn stop(&self, request: u64, port: u16) -> Conclusion {
        assert_eq!(self.registry.stop(request, t(port)), Admission::Accepted);
        self.registry.outcome(request).await.unwrap()
    }
    /// The first view whose entries satisfy `done`.
    async fn shows(&self, done: impl Fn(&[(u16, State)]) -> bool) -> super::View {
        let mut after = 0;
        loop {
            let view = self.registry.view(after).await;
            let entries: Vec<_> = view
                .entries
                .iter()
                .map(|e| (e.target.port, e.state))
                .collect();
            if done(&entries) || view.closed {
                return view;
            }
            after = view.revision;
        }
    }
}

fn failed(c: Conclusion) -> bool {
    matches!(c, Conclusion::Failed { .. })
}

async fn bounded(test: impl Future<Output = ()>) {
    tokio::time::timeout(Duration::from_secs(3600), test)
        .await
        .unwrap();
}

#[tokio::test(start_paused = true)]
async fn the_local_side_ends_first_and_still_receives_the_whole_response() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        let mut client = b.binder.connect(port).unwrap();
        let remote = b.tunnel.remote().await;
        client.stream.write_all(b"GET").await.unwrap();
        client.stream.shutdown().await.unwrap();
        remote.until(|s| s.eof && s.received == b"GET").await;
        remote.send(b"200");
        remote.eof();
        let mut reply = Vec::new();
        client.stream.read_to_end(&mut reply).await.unwrap();
        assert_eq!(reply, b"200");
        assert_eq!(client.ended().await, End::Fin);
        remote.until(|s| s.finished).await;
        assert_eq!(remote.ended(), (true, false));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn the_remote_side_ends_first_and_the_client_can_still_send() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        let mut client = b.binder.connect(port).unwrap();
        let remote = b.tunnel.remote().await;
        remote.send(b"data");
        remote.eof();
        let mut reply = Vec::new();
        client.stream.read_to_end(&mut reply).await.unwrap();
        assert_eq!(reply, b"data");
        client.stream.write_all(b"last").await.unwrap();
        remote.until(|s| s.received == b"last").await;
        assert_eq!(remote.ended(), (false, false));
        client.stream.shutdown().await.unwrap();
        remote.until(|s| s.finished).await;
        assert!(remote.seen.borrow().eof);
        assert_eq!(client.ended().await, End::Fin);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_early_response_drains_the_request_tail_for_two_seconds_then_ends_cleanly() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        let mut client = b.binder.connect(port).unwrap();
        let remote = b.tunnel.remote().await;
        remote.send(b"413");
        remote.eof();
        // The peer closed after its complete response.
        remote.seen.send_modify(|s| s.refuse_writes = Some(true));
        client.stream.write_all(b"body").await.unwrap();
        let mut reply = Vec::new();
        client.stream.read_to_end(&mut reply).await.unwrap();
        assert_eq!(reply, b"413");
        let begun = Instant::now();
        client.stream.write_all(b"more").await.unwrap();
        client.stream.write_all(b"still").await.unwrap();
        assert_eq!(client.ended().await, End::Fin);
        assert_eq!(begun.elapsed(), super::pipe::DRAIN);
        assert_eq!(remote.ended(), (true, false));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_refused_open_resets_and_a_refused_peer_write_fails_the_connection() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        b.tunnel
            .refuse
            .store(true, std::sync::atomic::Ordering::Release);
        let client = b.binder.connect(port).unwrap();
        assert_eq!(client.ended().await, End::Rst);
        assert_eq!(*b.tunnel.opens.borrow(), 1);
        // A write the peer did not close cleanly for ends both directions.
        b.tunnel
            .refuse
            .store(false, std::sync::atomic::Ordering::Release);
        let mut client = b.binder.connect(port).unwrap();
        let remote = b.tunnel.remote().await;
        remote.seen.send_modify(|s| s.refuse_writes = Some(false));
        client.stream.write_all(b"x").await.unwrap();
        assert_eq!(client.ended().await, End::Rst);
        remote.until(|s| s.closed).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_eviction_resets_a_connection_waiting_in_both_directions() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        let client = b.binder.connect(port).unwrap();
        let remote = b.tunnel.remote().await;
        remote.evict();
        assert_eq!(client.ended().await, End::Rst);
        remote.until(|s| s.closed && !s.finished).await;
        let view = b.registry.view(0).await;
        let view = if view.evictions == 1 {
            view
        } else {
            b.registry.view(view.revision).await
        };
        assert_eq!(view.evictions, 1);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_late_open_keeps_its_permit_after_every_owned_task_is_gone() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        b.tunnel.hold_opens(true);
        let client = b.binder.connect(port).unwrap();
        b.tunnel.opened(1).await;
        assert!(matches!(b.stop(2, 80).await, Conclusion::Removed { .. }));
        // The connection being opened was reset and the port is free.
        assert_eq!(client.ended().await, End::Rst);
        assert!(!b.binder.bound(port));
        b.registry.close_and_wait().await;
        assert_eq!(b.registry.tasks(), 0);
        let view = b.registry.view(0).await;
        assert!(view.closed && view.entries.is_empty());
        assert_eq!(b.provider.holds(), 0);
        assert_eq!(b.registry.free_connections(), CONNECTIONS);
        assert_eq!(b.openings.available_permits(), 63);
        // The open completes late: its channel is closed, its permit returns.
        b.tunnel.hold_opens(false);
        let remote = b.tunnel.remote().await;
        remote.until(|s| s.closed).await;
        tokio::task::yield_now().await;
        assert_eq!(b.openings.available_permits(), 64);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_pending_borrow_ends_with_a_stop_or_a_revoke_and_binds_nothing() {
    bounded(async {
        let mut b = bench(&[]);
        b.provider.open_gate(false);
        b.admit(1, 80, None);
        b.provider.borrowed(1).await;
        assert_eq!(b.provider.holds(), 1);
        assert!(matches!(b.stop(2, 80).await, Conclusion::Removed { .. }));
        assert!(failed(b.registry.outcome(1).await.unwrap()));
        assert_eq!((b.provider.holds(), b.registry.tasks()), (0, 0));
        b.admit(3, 81, None);
        b.provider.borrowed(2).await;
        drop(b.grant.take());
        assert!(failed(b.registry.outcome(3).await.unwrap()));
        b.registry.idle().await;
        assert_eq!(b.provider.holds(), 0);
        b.provider.open_gate(true);
        tokio::task::yield_now().await;
        assert_eq!(b.binder.binds.load(std::sync::atomic::Ordering::Acquire), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_dropped_grant_fails_rows_in_place_resets_connections_and_refuses_new_starts() {
    bounded(async {
        let mut b = bench(&[]);
        let port = b.active(1, 80).await;
        let client = b.binder.connect(port).unwrap();
        let remote = b.tunnel.remote().await;
        b.provider.open_gate(false);
        b.admit(2, 81, None);
        b.provider.borrowed(2).await;
        drop(b.grant.take());
        assert!(failed(b.registry.outcome(2).await.unwrap()));
        assert_eq!(client.ended().await, End::Rst);
        remote.until(|s| s.closed).await;
        let view = b
            .shows(|e| e.iter().any(|(p, s)| *p == 80 && *s == State::Failed))
            .await;
        assert_eq!(view.entries[0].local_port, port);
        b.registry.idle().await;
        assert!(!b.binder.bound(port));
        let binds = b.binder.binds.load(std::sync::atomic::Ordering::Acquire);
        assert!(failed(b.start(3, 82, None).await));
        assert!(failed(b.start(4, 80, None).await));
        assert_eq!(
            b.binder.binds.load(std::sync::atomic::Ordering::Acquire),
            binds
        );
        assert_eq!(b.provider.holds(), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_stopped_port_is_free_when_the_stop_concludes_and_starts_again_on_it() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        assert!(matches!(b.stop(2, 80).await, Conclusion::Removed { .. }));
        assert!(!b.binder.bound(port));
        // The fake binder refuses a port whose listener has not dropped yet.
        match b.start(3, 80, Some(port)).await {
            Conclusion::Started { local_port, .. } => assert_eq!(local_port, port),
            other => panic!("{other:?}"),
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn opens_shared_with_commands_refuse_a_connection_while_all_are_taken() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        let taken = b.openings.clone().try_acquire_many_owned(64).unwrap();
        let client = b.binder.connect(port).unwrap();
        assert_eq!(client.ended().await, End::Rst);
        assert_eq!(*b.tunnel.opens.borrow(), 0);
        drop(taken);
        let _client = b.binder.connect(port).unwrap();
        b.tunnel.remote().await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn automatic_forwards_start_in_order_at_the_grant_and_report_the_first_left_out() {
    bounded(async {
        let ports: Vec<u16> = (1..=65).collect();
        let b = bench(&ports);
        let view = b
            .shows(|e| e.len() == 64 && e.iter().all(|(_, s)| *s == State::Active))
            .await;
        let shown: Vec<u16> = view.entries.iter().map(|e| e.target.port).collect();
        assert_eq!(shown, (1..=64).collect::<Vec<_>>());
        assert_eq!(view.auto_overflow, Some(65));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_stopped_listener_holds_its_place_until_it_has_exited() {
    bounded(async {
        let b = bench(&[]);
        for port in 1..=64 {
            b.active(u64::from(port), port).await;
            b.registry.forget(u64::from(port));
        }
        // Admitted together, before the stopped listener could exit.
        assert_eq!(b.registry.stop(100, t(1)), Admission::Accepted);
        b.admit(101, 65, None);
        assert!(failed(b.registry.outcome(101).await.unwrap()));
        assert!(matches!(
            b.registry.outcome(100).await,
            Some(Conclusion::Removed { .. })
        ));
        assert!(matches!(
            b.start(102, 65, None).await,
            Conclusion::Started { .. }
        ));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn failed_binds_release_the_hold_and_the_row_retries_in_place() {
    bounded(async {
        let b = bench(&[]);
        *b.binder.failures.lock().unwrap() = 2;
        assert!(failed(b.start(1, 80, Some(5000)).await));
        b.registry.idle().await;
        assert_eq!(b.provider.holds(), 0);
        let view = b.registry.view(0).await;
        assert_eq!(
            (view.entries[0].local_port, view.entries[0].state),
            (5000, State::Failed)
        );
        assert!(matches!(
            b.start(2, 80, None).await,
            Conclusion::Started { .. }
        ));
        assert_eq!(b.registry.view(0).await.entries.len(), 1);
        // A requested port held by something else falls back to another.
        b.binder.foreign.lock().unwrap().insert(6000);
        match b.start(3, 81, Some(6000)).await {
            Conclusion::Started { local_port, .. } => assert_ne!(local_port, 6000),
            other => panic!("{other:?}"),
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn connections_beyond_the_limit_reset_alone_and_a_freed_place_is_reused() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        let mut clients = Vec::new();
        let mut remotes = Vec::new();
        for _ in 0..CONNECTIONS {
            clients.push(b.binder.connect(port).unwrap());
            remotes.push(b.tunnel.remote().await);
        }
        let refused = b.binder.connect(port).unwrap();
        assert_eq!(refused.ended().await, End::Rst);
        remotes[0].send(b"ok");
        let mut two = [0; 2];
        clients[0].stream.read_exact(&mut two).await.unwrap();
        assert_eq!(&two, b"ok");
        remotes[1].evict();
        assert_eq!(clients[1].ended().await, End::Rst);
        let _client = b.binder.connect(port).unwrap();
        b.tunnel.remote().await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn binding_checks_the_borrowed_connection_and_the_grant_once_more() {
    bounded(async {
        // The connection ends between the borrow and the bind.
        let b = bench(&[]);
        b.provider.open_gate(false);
        b.admit(1, 80, None);
        b.admit(2, 80, None);
        b.provider.borrowed(1).await;
        b.tunnel.disconnect();
        b.provider.open_gate(true);
        assert!(failed(b.registry.outcome(1).await.unwrap()));
        assert!(failed(b.registry.outcome(2).await.unwrap()));
        b.registry.idle().await;
        assert_eq!(b.provider.holds(), 0);
        assert!(!b.binder.bound(40000));
        let old = b.registry.view(0).await.entries[0].generation;
        *b.provider.tunnel.lock().unwrap() = Some(FakeTunnel::new());
        match b.start(3, 80, None).await {
            Conclusion::Started { generation, .. } => assert!(generation > old),
            other => panic!("{other:?}"),
        }
        // The grant goes between the borrow and the bind.
        let mut b = bench(&[]);
        b.provider.open_gate(false);
        b.admit(1, 80, None);
        b.admit(2, 80, None);
        b.provider.borrowed(1).await;
        drop(b.grant.take());
        assert!(failed(b.registry.outcome(1).await.unwrap()));
        assert!(failed(b.registry.outcome(2).await.unwrap()));
        b.registry.idle().await;
        b.provider.open_gate(true);
        tokio::task::yield_now().await;
        assert_eq!(b.binder.binds.load(std::sync::atomic::Ordering::Acquire), 0);
        assert_eq!(b.provider.holds(), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_forward_that_met_another_server_says_so_until_it_reaches_the_right_one() {
    bounded(async {
        let b = bench(&[]);
        *b.provider.tunnel.lock().unwrap() = None;
        *b.provider.refusal.lock().unwrap() = Unreached::OtherServer;
        assert!(failed(b.start(1, 80, Some(5000)).await));
        b.shows(|e| e == [(80, State::OtherServer)]).await;
        *b.provider.refusal.lock().unwrap() = Unreached::Failed;
        assert!(failed(b.start(2, 80, None).await));
        b.shows(|e| e == [(80, State::Failed)]).await;
        *b.provider.tunnel.lock().unwrap() = Some(FakeTunnel::new());
        b.active(3, 80).await;
        b.shows(|e| e == [(80, State::Active)]).await;
        assert_eq!(b.binder.binds.load(std::sync::atomic::Ordering::Acquire), 1);
    })
    .await;
}

/// Records whether the registry lock was free at the moment of each wake.
struct Probe {
    registry: Arc<Registry>,
    free: std::sync::Mutex<Vec<bool>>,
    wakes: tokio::sync::watch::Sender<usize>,
}
impl Probe {
    fn new(registry: &Arc<Registry>) -> Arc<Self> {
        Arc::new(Self {
            registry: registry.clone(),
            free: Default::default(),
            wakes: tokio::sync::watch::Sender::new(0),
        })
    }
    async fn woken(&self, count: usize) {
        let mut wakes = self.wakes.subscribe();
        wakes.wait_for(|n| *n >= count).await.unwrap();
    }
    fn all_free(&self) -> bool {
        self.free.lock().unwrap().iter().all(|f| *f)
    }
}
impl std::task::Wake for Probe {
    fn wake(self: Arc<Self>) {
        let free = self.registry.try_lock_free();
        self.free.lock().unwrap().push(free);
        self.wakes.send_modify(|n| *n += 1);
    }
}

#[tokio::test(start_paused = true)]
async fn waiters_are_woken_only_after_the_lock_is_released() {
    use std::task::{Context, Poll, Waker};
    bounded(async {
        let b = bench(&[]);
        b.provider.open_gate(false);
        b.admit(1, 80, None);
        let probe = Probe::new(&b.registry);
        let waker = Waker::from(probe.clone());
        let mut cx = Context::from_waker(&waker);
        let mut outcome = Box::pin(b.registry.outcome(1));
        let mut view = Box::pin(b.registry.view(0));
        assert!(outcome.as_mut().poll(&mut cx).is_pending());
        assert!(view.as_mut().poll(&mut cx).is_pending());
        b.provider.open_gate(true);
        probe.woken(2).await;
        assert!(probe.all_free());
        assert!(matches!(
            outcome.as_mut().poll(&mut cx),
            Poll::Ready(Some(Conclusion::Started { .. }))
        ));
        assert!(matches!(view.as_mut().poll(&mut cx), Poll::Ready(_)));

        // Two decisions applied out of order leave the newer view.
        let first = b.registry.decide_evicted();
        let second = b.registry.decide_evicted();
        b.registry.run(second);
        b.registry.run(first);
        assert_eq!(b.registry.view(0).await.evictions, 2);

        // An empty registry still delivers its closed view.
        let empty = Registry::with_binder(Handle::current(), &[], FakeBinder::new());
        let probe = Probe::new(&empty);
        let waker = Waker::from(probe.clone());
        let mut cx = Context::from_waker(&waker);
        let mut waiting = Box::pin(empty.view(0));
        assert!(waiting.as_mut().poll(&mut cx).is_pending());
        empty.close();
        probe.woken(1).await;
        assert!(probe.all_free());
        let Poll::Ready(view) = waiting.as_mut().poll(&mut cx) else {
            panic!("the closed view is out");
        };
        assert!(view.closed && view.entries.is_empty() && view.revision == 1);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_launch_decided_before_a_close_is_settled_by_its_guard_and_never_borrows() {
    bounded(async {
        let b = bench(&[]);
        let (admission, effects) = b.registry.decide_start(5, t(90));
        assert_eq!(admission, Admission::Accepted);
        assert_eq!(b.registry.tasks(), 1);
        let closing = {
            let registry = b.registry.clone();
            tokio::spawn(async move { registry.close_and_wait().await })
        };
        tokio::task::yield_now().await;
        tokio::task::yield_now().await;
        assert!(!closing.is_finished());
        b.registry.run(effects);
        // Settled in place by its guard, not by an abort after spawning.
        assert_eq!(b.registry.tasks(), 0);
        closing.await.unwrap();
        assert_eq!(b.registry.tasks(), 0);
        assert_eq!(*b.provider.borrows.borrow(), 0);
        assert!(failed(b.registry.outcome(5).await.unwrap()));
    })
    .await;
}

/// Real loopback sockets, without virtual time.
#[tokio::test]
async fn real_sockets_reset_refused_opens_end_cleanly_and_fall_back_from_taken_ports() {
    use tokio::net::TcpStream;
    let registry = Registry::new(Handle::current(), Vec::new());
    let tunnel = FakeTunnel::new();
    let provider = FakeProvider::new(Some(tunnel.clone()));
    let _grant = registry.authorize(provider, Arc::new(Semaphore::new(64)));
    let start = |request, port, local| {
        assert_eq!(registry.start(request, t(port), local), Admission::Accepted);
        let registry = registry.clone();
        async move {
            match registry.outcome(request).await {
                Some(Conclusion::Started { local_port, .. }) => local_port,
                other => panic!("{other:?}"),
            }
        }
    };
    let port = start(1, 80, None).await;
    // Bound to the loopback interface.
    let mut client = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    let remote = tunnel.remote().await;
    remote.send(b"hello");
    remote.eof();
    let mut reply = Vec::new();
    client.read_to_end(&mut reply).await.unwrap();
    assert_eq!(reply, b"hello");
    drop(client);
    remote.until(|s| s.finished || s.closed).await;
    // A refused open resets the client.
    tunnel
        .refuse
        .store(true, std::sync::atomic::Ordering::Release);
    let mut client = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    let mut byte = [0; 1];
    let error = client.read(&mut byte).await.unwrap_err();
    assert_eq!(error.kind(), std::io::ErrorKind::ConnectionReset);
    tunnel
        .refuse
        .store(false, std::sync::atomic::Ordering::Release);
    // After the stop concludes, the port refuses and can be taken again.
    assert_eq!(registry.stop(2, t(80)), Admission::Accepted);
    assert!(matches!(
        registry.outcome(2).await,
        Some(Conclusion::Removed { .. })
    ));
    assert!(TcpStream::connect(("127.0.0.1", port)).await.is_err());
    assert_eq!(start(3, 80, Some(port)).await, port);
    // A requested port in use elsewhere falls back to another one.
    let taken = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let busy = taken.local_addr().unwrap().port();
    let other = start(4, 81, Some(busy)).await;
    assert_ne!(other, busy);
    let view = registry.view(0).await;
    assert!(view.entries.iter().all(|e| e.state == State::Active));
    registry.close_and_wait().await;
    assert!(TcpStream::connect(("127.0.0.1", other)).await.is_err());
}

#[tokio::test(start_paused = true)]
async fn a_listener_that_fails_to_accept_is_not_reused_while_it_winds_down() {
    bounded(async {
        let b = bench(&[]);
        let (old, port) = match b.start(1, 80, None).await {
            Conclusion::Started {
                generation,
                local_port,
                ..
            } => (generation, local_port),
            other => panic!("{other:?}"),
        };
        let _client = b.binder.connect(port).unwrap();
        let _remote = b.tunnel.remote().await;
        // The old listener stays between its last accept and winding down.
        b.registry.winding.send_replace(true);
        b.binder.fail_accept(port);
        b.shows(|e| e == [(80, State::Failed)]).await;
        // Its connection still works and it still holds its port, yet it
        // is not offered again.
        assert!(b.tunnel.alive());
        assert!(b.binder.bound(port));
        match b.start(2, 80, None).await {
            Conclusion::Started {
                generation,
                local_port,
                ..
            } => assert!(generation > old && local_port != port),
            other => panic!("{other:?}"),
        }
        b.registry.winding.send_replace(false);
        b.registry.forget(1);
        b.registry.forget(2);
        assert!(matches!(b.stop(3, 80).await, Conclusion::Removed { .. }));
        assert!(!b.binder.bound(port));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn forgetting_pending_starts_keeps_the_waiters_bounded_and_wakes_the_last_one() {
    use std::task::{Context, Poll, Waker};
    bounded(async {
        let b = bench(&[]);
        b.provider.open_gate(false);
        b.admit(1, 80, None);
        for request in 2..100 {
            b.admit(request, 80, None);
            b.registry.forget(request);
        }
        assert_eq!(b.registry.waiting(), 1);
        let probe = Probe::new(&b.registry);
        let waker = Waker::from(probe.clone());
        let mut cx = Context::from_waker(&waker);
        let mut outcome = Box::pin(b.registry.outcome(1));
        assert!(outcome.as_mut().poll(&mut cx).is_pending());
        b.registry.forget(1);
        probe.woken(1).await;
        assert!(probe.all_free());
        assert!(matches!(outcome.as_mut().poll(&mut cx), Poll::Ready(None)));
        assert_eq!(b.registry.waiting(), 0);
        // The shared start goes on without anyone waiting for it.
        b.provider.open_gate(true);
        b.shows(|e| e == [(80, State::Active)]).await;
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_queued_generation_revoked_before_its_first_poll_borrows_nothing() {
    bounded(async {
        let b = bench(&[]);
        // Spawned but not yet polled.
        b.admit(1, 80, None);
        // The stop is decided; its abort waits.
        let (admission, effects) = b.registry.decide_stop(2, t(80));
        assert_eq!(admission, Admission::Accepted);
        tokio::task::yield_now().await;
        assert_eq!(*b.provider.borrows.borrow(), 0);
        assert_eq!(b.binder.binds.load(std::sync::atomic::Ordering::Acquire), 0);
        assert_eq!(b.registry.tasks(), 0);
        b.registry.run(effects);
        assert!(matches!(
            b.registry.outcome(2).await,
            Some(Conclusion::Removed { .. })
        ));
        assert!(failed(b.registry.outcome(1).await.unwrap()));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_full_remote_close_ends_a_silent_client_after_the_drain() {
    bounded(async {
        let b = bench(&[]);
        let port = b.active(1, 80).await;
        let mut client = b.binder.connect(port).unwrap();
        let remote = b.tunnel.remote().await;
        remote.send(b"done");
        remote.close();
        let mut reply = Vec::new();
        client.stream.read_to_end(&mut reply).await.unwrap();
        assert_eq!(reply, b"done");
        // The client keeps its side open and sends nothing.
        let begun = Instant::now();
        assert_eq!(client.ended().await, End::Fin);
        assert_eq!(begun.elapsed(), super::pipe::DRAIN);
        assert_eq!(remote.ended(), (true, false));
        assert_eq!(b.registry.free_connections(), CONNECTIONS);
    })
    .await;
}
