// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::network::actor::MAILBOX;
use std::task::{Context, Poll, Waker};
use tokio::time::{advance, timeout};

const SHORT: Duration = Duration::from_secs(1);

pub(super) fn pending<F: std::future::Future>(mut f: std::pin::Pin<&mut F>) {
    assert!(matches!(
        f.as_mut().poll(&mut Context::from_waker(Waker::noop())),
        Poll::Pending
    ));
}

async fn sync(rig: &Rig, id: &str) -> usize {
    let actor = rig.net.runtime().unwrap().actor(id).unwrap();
    probe(&actor).await
}

fn login(rig: &Rig, a: u64) -> tokio::task::JoinHandle<Result<String, NetCode>> {
    let net = rig.net.clone();
    tokio::spawn(async move {
        net.login_begin("t", a, tailnet("t").prepared(), Secret::default())
            .await
    })
}

#[tokio::test(start_paused = true)]
async fn fence_precedes_the_next_receipt() {
    let r = Rig::new().await;
    r.put(proxy("p", 1));
    let use_p = r.spawn_dial("p", 1);
    let open = r.next(is("OpenDial")).await;
    let _f = r.net.fence("p");
    r.bridge.reply(open, dial("fenced"));
    assert_eq!(within(use_p).await.unwrap().unwrap_err(), NetCode::Busy);
    r.seen(1, is("CancelDial")).await;
}

#[tokio::test(start_paused = true)]
async fn cancelled_in_mailbox_never_starts() {
    let r = Rig::new().await;
    r.put(proxy("p", 1));
    let mut f = Box::pin(r.dial("p", 1));
    pending(f.as_mut());
    drop(f);
    r.settle().await;
    assert_eq!(r.count(is("StartProxy")), 0);
}

#[tokio::test(start_paused = true)]
async fn closed_binding_cannot_create_an_executor() {
    let r = Rig::new().await;
    let rt = r.net.runtime().unwrap();
    assert!(within(r.net.finish(NET_ROOT)).await);
    assert!(rt.actor("late").is_err());
    assert_eq!(
        within(rt.retire("late", None, 1, true)).await,
        Retired::Unfinished
    );
}

#[tokio::test(start_paused = true)]
async fn finish_cannot_stop_a_faulted_node_again() {
    let r = Rig::with(|c| match c {
        NetCall::Stop { .. } => Some(NetReply::Error {
            raw: r#"{"code":"INTERNAL"}"#.into(),
        }),
        c => manual_open(c),
    })
    .await;
    drop(running_tailnet(&r).await);
    assert_eq!(
        within(r.spawn_retire("t", true)).await.unwrap(),
        Retired::Failed
    );
    assert!(!within(r.net.finish(NET_ROOT)).await);
    assert_eq!(r.count(is("Stop")), 1);
}

#[test]
fn foreign_poll_can_create_shutdown_timers() {
    let runtime = crate::runtime();
    let rig = runtime.block_on(Rig::with(|_| None));
    runtime.block_on(rig.next(is("RetireList")));
    pending(Box::pin(rig.net.finish(NET_ROOT)).as_mut());
}

#[tokio::test(start_paused = true)]
async fn drain_callers_keep_independent_deadlines() {
    let r = Rig::with(manual_open).await;
    let lease = running_tailnet(&r).await;
    let first = r.spawn_retire("t", true);
    r.seen(1, is("RetireWrite")).await;
    advance(Duration::from_secs(4)).await;
    let next = r.spawn_retire("t", true);
    r.seen(2, is("Evicted")).await;
    assert_eq!(
        timeout(Duration::from_secs(2), first)
            .await
            .unwrap()
            .unwrap(),
        Retired::Unfinished
    );
    assert!(!next.is_finished());
    drop(lease);
    assert!(matches!(
        within(next).await.unwrap(),
        Retired::Cleared { .. }
    ));
}

#[tokio::test(start_paused = true)]
async fn a_stalled_lease_read_cannot_pin_the_caller() {
    let r = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("d")),
        NetCall::Leases { .. } => None,
        c => routine(c),
    })
    .await;
    r.put(proxy("p", 1));
    drop(within(r.dial("p", 1)).await.unwrap());
    let f = r.spawn_retire("p", true);
    r.next(is("Leases")).await;
    assert_eq!(
        timeout(Duration::from_secs(6), f).await.unwrap().unwrap(),
        Retired::Unfinished
    );
}

#[tokio::test(start_paused = true)]
async fn overdue_delete_is_not_reissued() {
    let r = Rig::with(|c| match c {
        NetCall::StateDelete { .. } | NetCall::RetireClear { .. } => None,
        c => manual_open(c),
    })
    .await;
    drop(running_tailnet(&r).await);
    let first = r.spawn_retire("t", true);
    let delete = r.next(is("StateDelete")).await;
    r.bridge.settle(delete, Settle::Overdue);
    assert_eq!(within(first).await.unwrap(), Retired::Unfinished);
    let again = r.spawn_retire("t", true);
    r.seen(2, is("Evicted")).await;
    advance(Duration::from_secs(16)).await;
    sync(&r, "t").await;
    assert_eq!(r.count(is("StateDelete")), 1);
    assert_eq!(within(again).await.unwrap(), Retired::Unfinished);
    assert_eq!(r.count(is("RetireClear")), 0);
    r.bridge.reply(delete, NetReply::Done);
    let clear = r.next(is("RetireClear")).await;
    r.bridge.error(clear, "INTERNAL");
    let retry = r.next(is("RetireClear")).await;
    r.bridge.reply(retry, NetReply::Done);
    sync(&r, "t").await;
    assert_eq!(r.count(is("StateDelete")), 1);
}

#[tokio::test(start_paused = true)]
async fn retiring_samples_never_rewrite_login() {
    let r = Rig::with(manual_open).await;
    drop(running_tailnet(&r).await);
    let writes = r.count(is("MarkerWrite"));
    assert!(matches!(
        within(r.spawn_retire("t", true)).await.unwrap(),
        Retired::Cleared { .. }
    ));
    sync(&r, "t").await;
    assert_eq!(r.count(is("MarkerWrite")), writes);
    assert_eq!(
        within(r.net.live(vec!["t".into()], false)).await[0].marker,
        moke_domain::network::machine::Marker::Absent
    );
}

#[tokio::test(start_paused = true)]
async fn startup_preserves_existing_fences() {
    let r = Rig::with(|c| match c {
        NetCall::RetireList => None,
        NetCall::OpenDial { .. } => Some(dial("x")),
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    let _f = r.net.fence("t");
    sync(&r, "t").await;
    r.bridge.reply(
        r.next(is("RetireList")).await,
        NetReply::Ids(vec!["t".into()]),
    );
    r.seen(1, is("RetireClear")).await;
    r.settle().await;
    assert_eq!(within(r.dial("t", 1)).await.unwrap_err(), NetCode::Busy);
}

#[tokio::test(start_paused = true)]
async fn startup_also_blocks_temporary_starts() {
    let r = Rig::with(|c| match c {
        NetCall::RetireList => None,
        NetCall::StateExists { .. } => Some(NetReply::Exists(true)),
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    assert_eq!(
        within(r.spawn_retire("t", false)).await.unwrap(),
        Retired::Unfinished
    );
    assert_eq!(r.count(is("StartNode")), 0);
}

#[tokio::test(start_paused = true)]
async fn login_review_resumes_after_start() {
    let r = Rig::with(|c| match c {
        NetCall::StartNode { .. } => None,
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    let f = login(&r, 1);
    let start = r.next(is("StartNode")).await;
    r.bump_lineage();
    r.bridge.reply(start, NetReply::Done);
    assert_eq!(timeout(SHORT, f).await.unwrap().unwrap(), Ok(String::new()));
    assert_eq!(r.count(is("StartNode")), 1);
}

#[tokio::test(start_paused = true)]
async fn login_url_belongs_to_its_attempt() {
    let r = Rig::with(|c| match c {
        NetCall::Status { .. } => Some(node("NeedsLogin", false)),
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    let a = login(&r, 1);
    let old = r.next(is("LoginUrl")).await;
    r.net.login_end("t", 1);
    assert_eq!(within(a).await.unwrap(), Err(NetCode::Cancelled));
    let b = login(&r, 2);
    let new = r.next(is("LoginUrl")).await;
    r.bridge.reply(old, NetReply::Text("old".into()));
    r.bridge.reply(new, NetReply::Text("new".into()));
    assert_eq!(within(b).await.unwrap(), Ok("new".into()));
}

#[tokio::test(start_paused = true)]
async fn resume_ignores_an_old_idle_sample() {
    let r = Rig::with(|c| match c {
        NetCall::Leases { .. } => None,
        NetCall::OpenDial { .. } => Some(dial("x")),
        c => routine(c),
    })
    .await;
    r.put(proxy("p", 1));
    drop(within(r.dial("p", 1)).await.unwrap());
    let old = r.next(is("Leases")).await;
    r.clock.jump(Duration::from_secs(1800));
    let mut f = Box::pin(r.net.resumed(vec!["p".into()]));
    pending(f.as_mut());
    sync(&r, "p").await;
    r.bridge.reply(old, NetReply::Count(0));
    let new = r.next(is("Leases")).await;
    assert_eq!(r.count(is("Stop")), 0);
    r.bridge.reply(new, NetReply::Count(1));
    assert_eq!(within(f).await, [true]);
}

#[tokio::test(start_paused = true)]
async fn overlapping_refreshes_share_the_sample() {
    let r = Rig::with(manual_open).await;
    let _ticket = running_tailnet(&r).await;
    r.set_policy(|c| match c {
        NetCall::Status { .. } => None,
        c => routine(c),
    });
    let mut a = Box::pin(r.net.live(vec!["t".into()], true));
    let mut b = Box::pin(r.net.live(vec!["t".into()], true));
    pending(a.as_mut());
    pending(b.as_mut());
    sync(&r, "t").await;
    let sample = r.next(is("Status")).await;
    r.bridge.reply(sample, running(3));
    let (a, b) = timeout(SHORT, async { tokio::join!(a, b) }).await.unwrap();
    assert_eq!(a[0].leases, 3);
    assert_eq!(a, b);
}

#[tokio::test(start_paused = true)]
async fn waiting_for_slots_stays_bounded() {
    let r = Rig::new().await;
    r.put(proxy("p", 1));
    let mut calls = vec![];
    for i in 0..MAILBOX {
        let mut f = Box::pin(r.dial("p", i as u64 + 1));
        pending(f.as_mut());
        if i == 0 {
            r.next(is("OpenDial")).await;
        }
        r.settle().await;
        calls.push(f);
    }
    assert_eq!(
        timeout(SHORT, r.dial("p", 100)).await.unwrap().unwrap_err(),
        NetCode::Busy
    );
}

#[tokio::test(start_paused = true)]
async fn readiness_has_its_own_deadline() {
    let r = Rig::with(|c| match c {
        NetCall::Status { .. } => None,
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    let f = r.spawn_dial("t", 1);
    r.next(is("Status")).await;
    assert_eq!(
        timeout(Duration::from_secs(21), f)
            .await
            .unwrap()
            .unwrap()
            .unwrap_err(),
        NetCode::NotReady
    );
}

#[tokio::test(start_paused = true)]
async fn login_retries_limit_once() {
    let r = Rig::with(|c| match c {
        NetCall::StartNode { .. } => Some(NetReply::Error {
            raw: r#"{"code":"LIMIT"}"#.into(),
        }),
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    assert_eq!(within(login(&r, 1)).await.unwrap(), Err(NetCode::Busy));
    assert_eq!(r.count(is("StartNode")), 2);
}

#[tokio::test(start_paused = true)]
async fn a_consumed_connection_ends_when_its_owner_leaves() {
    let r = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("x")),
        c => routine(c),
    })
    .await;
    r.put(proxy("p", 1));

    let _connection = within(r.dial("p", 1)).await.unwrap().complete(true);
    {
        let _ended = within(r.dial("p", 2)).await.unwrap().complete(true);
    }
    within(r.spawn_retire("p", true)).await.unwrap();
    assert_eq!(r.revoked.lock().unwrap().len(), 1);
}

#[tokio::test(start_paused = true)]
async fn older_eviction_cannot_consume_newer_retry() {
    let r = Rig::with(|c| match c {
        NetCall::Evicted { .. } => None,
        c => manual_open(c),
    })
    .await;
    let _ticket = running_tailnet(&r).await;
    let _first = r.spawn_retire("t", true);
    let a = r.next(is("Evicted")).await;
    let _next = tokio::spawn({
        let net = r.net.clone();
        async move { net.retire("t", None, 3, true).await }
    });
    let b = r.next(is("Evicted")).await;
    r.bridge.reply(a, NetReply::Done);
    r.bridge.error(b, "INTERNAL");
    let c = timeout(SHORT, r.next(is("Evicted"))).await.unwrap();
    assert!(matches!(
        r.bridge.call(c),
        Some(NetCall::Evicted { epoch: 3, .. })
    ));
}

#[tokio::test(start_paused = true)]
async fn wrong_start_receipt_never_creates_a_node() {
    let r = Rig::with(|c| match c {
        NetCall::StartNode { .. } => Some(NetReply::Count(0)),
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    assert_eq!(within(login(&r, 1)).await.unwrap(), Err(NetCode::Internal));
}

#[tokio::test(start_paused = true)]
async fn a_completed_round_keeps_its_own_result() {
    let r = Rig::with(|c| match c {
        NetCall::Leases { .. } => None,
        NetCall::OpenDial { .. } => Some(dial("d")),
        c => routine(c),
    })
    .await;
    r.put(proxy("p", 1));
    let _ticket = within(r.dial("p", 1)).await.unwrap();
    let mut a = Box::pin(r.net.resumed(vec!["p".into()]));
    pending(a.as_mut());
    let sample = r.next(is("Leases")).await;
    r.bridge.reply(sample, NetReply::Count(1));
    r.settle().await;
    let mut b = Box::pin(r.net.resumed(vec!["p".into()]));
    pending(b.as_mut());
    let next = r.next(is("Leases")).await;
    r.bridge.error(next, "INTERNAL");
    assert_eq!(within(b).await, [false]);
    assert_eq!(within(a).await, [true]);
}

#[tokio::test(start_paused = true)]
async fn seal_discards_the_callback_before_drain() {
    let r = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("d")),
        c => routine(c),
    })
    .await;
    r.put(proxy("p", 1));
    let h = r.holder(1, HolderKind::Session);
    let root = h.root;
    let weak = Arc::downgrade(&h.revoke);
    let _lease = within(r.net.open_dial(h, r.grant("p"), None, &mut r.route("p")))
        .await
        .unwrap();
    assert!(weak.upgrade().is_some());
    r.net.seal_holder(root);
    assert!(weak.upgrade().is_none());
}

#[tokio::test(start_paused = true)]
async fn e6_rejected_then_undelivered_returns_are_retried() {
    within(rejected_then_undelivered()).await;
}

async fn rejected_then_undelivered() {
    use crate::control::{Admission, ReplyKind};
    let r = LedgerRig::new().await;
    r.put(proxy("p", 1));
    let ticket = r.lease("p", 10).await;
    assert_eq!(within(r.slots()).await, 0);
    within(r.port.dispatch(|ledger, now| {
        for serial in 1..=crate::port::SLOTS as u64 {
            assert_eq!(
                ledger.submit(
                    OperationId {
                        instance: 30,
                        serial
                    },
                    ReplyKind::Permission,
                    0,
                    now + SHORT
                ),
                Admission::Accepted
            );
        }
    }))
    .await
    .unwrap();
    drop(ticket);
    r.settle_actor().await;
    assert_eq!(r.records("p").await, 1);
    assert_eq!(
        r.net
            .runtime()
            .unwrap()
            .table
            .lock()
            .unwrap()
            .used(Channel::Release),
        0
    );
    r.expire(Duration::from_secs(2)).await;
    assert_eq!(within(r.slots()).await, 0);
    advance(Duration::from_millis(501)).await;
    r.settle_actor().await;
    assert_eq!(
        r.net
            .runtime()
            .unwrap()
            .table
            .lock()
            .unwrap()
            .used(Channel::Release),
        1
    );
    // The host has not pulled a batch containing this request.
    r.expire(Duration::from_secs(31)).await;
    r.settle_actor().await;
    assert_eq!(within(r.slots()).await, 0);
    assert!(r.queued.lock().unwrap().is_empty());
    let (id, _) = r
        .expect(|call| matches!(call,NetCall::CancelDial{username} if username=="u10"))
        .await;
    r.answer(id, NetReply::Done).await;
    assert_eq!(r.records("p").await, 0);
    assert_eq!(within(r.slots()).await, 0);
}

struct Reviewed {
    route: Route,
    read: tokio::sync::mpsc::Sender<tokio::sync::oneshot::Sender<()>>,
}
impl Review for Reviewed {
    fn review(&mut self) -> super::super::Boxed<'_, Result<Grant, NetCode>> {
        Box::pin(async move {
            let view = self.route.review().await?;
            let (tx, rx) = tokio::sync::oneshot::channel();
            self.read.try_send(tx).unwrap();
            within(rx).await.unwrap();
            Ok(view)
        })
    }
}

#[tokio::test(start_paused = true)]
async fn e8_lineage_moves_after_the_review_read() {
    let r = Rig::new().await;
    r.put(proxy("p", 1));
    let (read, mut views) = mpsc::channel(1);
    let mut review = Reviewed {
        route: r.route("p"),
        read,
    };
    let grant = r.grant("p");
    let net = r.net.clone();
    let holder = r.holder(1, HolderKind::Session);
    let f = tokio::spawn(async move { net.open_dial(holder, grant, None, &mut review).await });
    let open = r.next(is("OpenDial")).await;
    r.bump_lineage();
    r.bridge.reply(open, dial("late"));
    for _ in 0..3 {
        let release = within(views.recv()).await.unwrap();
        r.bump_lineage();
        release.send(()).unwrap();
    }
    assert_eq!(within(f).await.unwrap().unwrap_err(), NetCode::Busy);
    r.seen(1, is("CancelDial")).await;
    assert_eq!(r.count(is("OpenDial")), 1);
    assert_eq!(r.count(is("CancelDial")), 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn b1_and_b2_reclaim_and_revoke_at_bridge_barriers() {
    within(async {
        let r = Rig::with(|c| match c {
            NetCall::StartProxy { .. } | NetCall::OpenDial { .. } => None,
            c => routine(c),
        })
        .await;
        r.put(proxy("p", 1));
        r.put(proxy("q", 1));
        let rt = r.net.runtime().unwrap();
        let p = r.spawn_dial("p", 10);
        let start = r.next(is("StartProxy")).await;
        super::super::reap::reclaim(&rt, "q").await;
        r.bridge.reply(start, NetReply::Done);
        let ticket = r.next(is("OpenDial")).await;
        super::super::reap::reclaim(&rt, "q").await;
        assert_eq!(r.count(is("Stop")), 0);
        r.bridge.reply(ticket, dial("p"));
        let _p = within(p).await.unwrap().unwrap();
        let q = r.spawn_dial("q", 11);
        let start = r.next(is("StartProxy")).await;
        let revoke = r.spawn_retire("q", true);
        assert_eq!(within(q).await.unwrap().unwrap_err(), NetCode::Busy);
        r.bridge.reply(start, NetReply::Done);
        assert_eq!(
            within(revoke).await.unwrap(),
            Retired::Cleared { logged_out: true }
        );
        assert_eq!(r.count(is("Stop")), 1);
        assert_eq!(r.count(is("OpenDial")), 1);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn finish_cannot_stop_after_failed_idle_stop() {
    let r = Rig::with(|c| match c {
        NetCall::Stop { .. } => None,
        c => manual_open(c),
    })
    .await;
    drop(running_tailnet(&r).await);
    let stop = r.next(is("Stop")).await;
    r.bridge.error(stop, "INTERNAL");
    sync(&r, "t").await;
    assert!(!within(r.net.finish(NET_ROOT)).await);
    assert_eq!(r.count(is("Stop")), 1);
}

#[tokio::test(start_paused = true)]
async fn registration_and_live_sockets_have_distinct_owners() {
    let r = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("d")),
        c => routine(c),
    })
    .await;
    r.put(proxy("p", 1));
    r.put(proxy("q", 1));
    let open = |id: &str, n: usize, log: Arc<Mutex<Vec<usize>>>| {
        let net = r.net.clone();
        let grant = r.grant(id);
        let mut route = r.route(id);
        let h = Holder {
            revoke: Arc::new(move || log.lock().unwrap().push(n)),
            ..r.holder(1, HolderKind::Session)
        };
        async move { net.open_dial(h, grant, None, &mut route).await.unwrap() }
    };
    let log = Arc::new(Mutex::new(vec![]));
    let _p = within(open("p", 1, log.clone())).await.complete(true);
    sync(&r, "p").await;
    let _q = within(open("q", 2, log.clone())).await.complete(true);
    let unused = within(open("p", 3, log.clone())).await;
    drop(unused);
    r.seen(1, is("CancelDial")).await;
    sync(&r, "p").await;
    for id in ["q", "p"] {
        assert!(matches!(
            within(r.spawn_retire(id, true)).await.unwrap(),
            Retired::Cleared { .. }
        ));
    }
    assert_eq!(*log.lock().unwrap(), [2, 1]);
}

#[tokio::test(start_paused = true)]
async fn queued_calls_observe_fences_and_cancellation_before_submission() {
    let r = Rig::with(manual_open).await;
    let lease = running_tailnet(&r).await;
    r.put(proxy("q", 1));
    let mut blocked = Vec::new();
    for n in 1..=8 {
        blocked.push(r.spawn_dial("q", 100 + n));
        r.seen(n as usize + 1, is("OpenDial")).await;
    }
    for (id, cancel) in [("p", false), ("s", true)] {
        r.put(proxy(id, 1));
        let mut f = Box::pin(r.dial(id, 21));
        pending(f.as_mut());
        sync(&r, id).await;
        if cancel {
            drop(f);
            sync(&r, id).await;
        } else {
            let net = r.net.clone();
            let (tx, rx) = std::sync::mpsc::channel();
            std::thread::spawn(move || tx.send(net.fence("p")).unwrap());
            let _fence = rx.recv_timeout(SHORT).unwrap();
            r.bridge.reply(r.next(is("OpenDial")).await, dial("free"));
            assert_eq!(timeout(SHORT, f).await.unwrap().unwrap_err(), NetCode::Busy);
            assert_eq!(r.count(is("StartProxy")), 1);
            blocked.push(r.spawn_dial("q", 200));
            r.seen(10, is("OpenDial")).await;
        }
    }
    for _ in 0..=MAILBOX {
        let mut f = Box::pin(r.net.dial_error(&lease));
        pending(f.as_mut());
        sync(&r, "t").await;
        drop(f);
        assert_eq!(sync(&r, "t").await, 1);
    }
    r.bridge.reply(r.next(is("OpenDial")).await, dial("free"));
    sync(&r, "q").await;
    assert_eq!(r.count(is("StartProxy")), 1);
    assert_eq!(r.count(is("DialError")), 0);
    for task in blocked {
        task.abort();
    }
}

#[tokio::test(start_paused = true)]
async fn replacement_login_has_a_fresh_drain_deadline() {
    let r = Rig::with(manual_open).await;
    let lease = running_tailnet(&r).await;
    let retired = r.spawn_retire("t", true);
    r.seen(1, is("RetireWrite")).await;
    sync(&r, "t").await;
    let mut a = Box::pin(
        r.net
            .login_begin("t", 1, tailnet("t").prepared(), Secret::default()),
    );
    pending(a.as_mut());
    sync(&r, "t").await;
    advance(Duration::from_secs(4)).await;
    r.net.login_end("t", 1);
    assert_eq!(within(a).await, Err(NetCode::Cancelled));
    let mut b = Box::pin(
        r.net
            .login_begin("t", 2, tailnet("t").prepared(), Secret::default()),
    );
    pending(b.as_mut());
    sync(&r, "t").await;
    assert_eq!(within(retired).await.unwrap(), Retired::Unfinished);
    sync(&r, "t").await;
    pending(b.as_mut());
    drop(lease);
    assert_eq!(timeout(SHORT, b).await.unwrap(), Ok(String::new()));
}

#[tokio::test(start_paused = true)]
async fn readiness_ends_when_the_instance_stops() {
    let r = Rig::with(manual_open).await;
    drop(running_tailnet(&r).await);
    r.set_policy(|c| match c {
        NetCall::Status { .. } | NetCall::Stop { .. } => None,
        c => manual_open(c),
    });
    let dial = r.spawn_dial("t", 33);
    let status = r.next(is("Status")).await;
    let mut login = Box::pin(
        r.net
            .login_begin("t", 2, tailnet("t").prepared(), Secret::new("k")),
    );
    pending(login.as_mut());
    let stop = r.next(is("Stop")).await;
    r.bridge.reply(status, running(0));
    r.bridge.error(stop, "BUSY");
    assert_eq!(within(login).await, Err(NetCode::Busy));
    assert_eq!(
        timeout(SHORT, dial).await.unwrap().unwrap().unwrap_err(),
        NetCode::Busy
    );
}

#[tokio::test(start_paused = true)]
async fn old_marker_cleanup_belongs_to_retirement() {
    let r = Rig::with(|c| match c {
        NetCall::MarkerWrite { .. } | NetCall::MarkerClear { .. } | NetCall::RetireWrite { .. } => {
            None
        }
        c => manual_open(c),
    })
    .await;
    drop(running_tailnet(&r).await);
    let write = r.next(is("MarkerWrite")).await;
    let first = r.spawn_retire("t", true);
    let mark = r.next(is("RetireWrite")).await;
    r.bridge.settle(write, Settle::Overdue);
    r.bridge.reply(write, NetReply::Done);
    sync(&r, "t").await;
    assert_eq!(r.count(is("MarkerClear")), 0);
    r.bridge.reply(mark, NetReply::Done);
    let clear = r.next(is("MarkerClear")).await;
    r.bridge.settle(clear, Settle::Overdue);
    assert_eq!(within(first).await.unwrap(), Retired::Unfinished);
    advance(Duration::from_secs(16)).await;
    sync(&r, "t").await;
    assert_eq!(r.count(is("MarkerClear")), 1);
    assert_eq!(r.count(is("StateDelete")), 0);
    r.bridge.reply(clear, NetReply::Done);
    r.seen(1, is("RetireClear")).await;
}

#[tokio::test(start_paused = true)]
async fn retiring_does_not_revoke_an_abandoned_candidate() {
    let r = Rig::with(|c| match c {
        NetCall::CancelDial { .. } => None,
        c => manual_open(c),
    })
    .await;
    let ticket = running_tailnet(&r).await;
    let root = r.holder(10, HolderKind::Session).root;
    ticket.complete(false);
    let cancel = r.next(is("CancelDial")).await;
    let retired = r.spawn_retire("t", true);
    r.seen(1, is("Evicted")).await;
    assert!(r.revoked.lock().unwrap().is_empty());
    assert!(!within(r.net.settled(root, SHORT)).await);
    r.bridge.reply(cancel, NetReply::Done);
    assert!(within(r.net.settled(root, SHORT)).await);
    assert!(matches!(
        within(retired).await.unwrap(),
        Retired::Cleared { .. }
    ));
}

#[tokio::test(start_paused = true)]
async fn sealing_drops_the_last_callback_outside_the_table() {
    struct Observe(Arc<super::super::Runtime>, Arc<AtomicBool>);
    impl Drop for Observe {
        fn drop(&mut self) {
            self.1
                .store(self.0.table.try_lock().is_ok(), Ordering::SeqCst);
        }
    }
    let r = Rig::with(|c| match c {
        NetCall::OpenDial { .. } => Some(dial("d")),
        c => routine(c),
    })
    .await;
    r.put(proxy("p", 1));
    let unlocked = Arc::new(AtomicBool::new(false));
    let observe = Observe(r.net.runtime().unwrap(), unlocked.clone());
    let holder = Holder {
        revoke: Arc::new(move || {
            let _ = &observe;
        }),
        ..r.holder(1, HolderKind::Session)
    };
    let root = holder.root;
    let connection = within(
        r.net
            .open_dial(holder, r.grant("p"), None, &mut r.route("p")),
    )
    .await
    .unwrap()
    .complete(true);
    sync(&r, "p").await;
    r.net.seal_holder(root);
    assert!(unlocked.load(Ordering::SeqCst));
    drop(connection);
}

#[tokio::test(start_paused = true)]
async fn lost_resume_sample_releases_the_reclaim_waiter() {
    let r = Rig::with(manual_open).await;
    drop(running_tailnet(&r).await);
    r.seen(1, is("CancelDial")).await;
    sync(&r, "t").await;
    r.set_policy(|c| match c {
        NetCall::Status { .. } | NetCall::Stop { .. } => None,
        c => routine(c),
    });
    let rt = r.net.runtime().unwrap();
    let mut reclaim = Box::pin(super::super::reap::reclaim(&rt, "q"));
    pending(reclaim.as_mut());
    let old = r.next(is("Status")).await;
    let mut resume = Box::pin(r.net.resumed(vec!["t".into()]));
    pending(resume.as_mut());
    sync(&r, "t").await;
    let mut login = Box::pin(
        r.net
            .login_begin("t", 2, tailnet("t").prepared(), Secret::new("k")),
    );
    pending(login.as_mut());
    let stop = r.next(is("Stop")).await;
    r.bridge.reply(old, running(0));
    assert_eq!(within(resume).await, [false]);
    r.net.login_end("t", 2);
    assert_eq!(within(login).await, Err(NetCode::Cancelled));
    r.bridge.reply(stop, NetReply::Done);
    timeout(SHORT, reclaim).await.unwrap();
    assert_eq!(r.count(is("Stop")), 1);
}

#[tokio::test(start_paused = true)]
async fn a_later_ready_waiter_keeps_its_budget() {
    let r = Rig::with(|c| match c {
        NetCall::Status { .. } => None,
        NetCall::OpenDial { .. } => Some(dial("d")),
        c => routine(c),
    })
    .await;
    r.put(tailnet("t"));
    let first = r.spawn_dial("t", 1);
    let status = r.next(is("Status")).await;
    advance(Duration::from_secs(18)).await;
    let mut second = Box::pin(r.dial("t", 2));
    pending(second.as_mut());
    sync(&r, "t").await;
    assert_eq!(
        timeout(Duration::from_secs(3), first)
            .await
            .unwrap()
            .unwrap()
            .unwrap_err(),
        NetCode::NotReady
    );
    r.bridge.reply(status, running(0));
    drop(timeout(SHORT, second).await.unwrap().unwrap());
    assert_eq!(r.count(is("OpenDial")), 1);
}

#[tokio::test(start_paused = true)]
async fn a_fence_between_the_receipt_and_handoff_returns_the_ticket() {
    let r = Rig::with(manual_open).await;
    r.put(proxy("p", 1));
    let mut f = Box::pin(r.dial("p", 10));
    pending(f.as_mut());
    let open = r.next(is("OpenDial")).await;
    r.bridge.reply(open, dial("held"));
    sync(&r, "p").await;
    let _fence = r.net.fence("p");
    assert_eq!(within(f).await.unwrap_err(), NetCode::Busy);
    r.seen(1, is("CancelDial")).await;
    sync(&r, "p").await;
    assert_eq!(r.count(is("CancelDial")), 1);
}
