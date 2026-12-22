// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use std::task::{Context, Poll, Waker};
use tokio::time::advance;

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

#[tokio::test(start_paused = true)]
async fn closed_binding_cannot_create_an_executor() {
    let r = Rig::new().await;
    let rt = r.net.runtime().unwrap();
    assert!(within(r.net.finish(NET_ROOT)).await);
    assert!(rt.actor("late").is_err());
    assert_eq!(
        within(rt.retire(
            "late",
            crate::network::Revocation {
                binding: STORE,
                config: None,
                epoch: 1,
                local_only: true,
            },
        ))
        .await,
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
    // Admission and delivery share one budget, even when a write lands
    // between reading the reviewed view and sending it to the executor.
    for stale_at_admission in [false, true] {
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
        if stale_at_admission {
            r.bump_lineage();
        }
        let dialing = async move { net.open_dial(holder, grant, None, &mut review).await };
        let writes = async {
            let mut reviews = 0;
            if stale_at_admission {
                within(views.recv()).await.unwrap().send(()).unwrap();
                reviews += 1;
            }
            let open = r.next(is("OpenDial")).await;
            r.bump_lineage();
            r.bridge.reply(open, dial("late"));
            while let Some(release) = within(views.recv()).await {
                reviews += 1;
                r.bump_lineage();
                release.send(()).unwrap();
            }
            reviews
        };
        let (result, reviews) = within(async { tokio::join!(dialing, writes) }).await;
        assert_eq!(reviews, 3);
        assert_eq!(result.unwrap_err(), NetCode::Busy);
        r.seen(1, is("CancelDial")).await;
        assert_eq!(r.count(is("OpenDial")), 1);
        assert_eq!(r.count(is("CancelDial")), 1);
    }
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
async fn a_fence_does_not_recall_a_sent_ticket() {
    let r = Rig::with(manual_open).await;
    r.put(proxy("p", 1));
    let mut f = Box::pin(r.dial("p", 10));
    pending(f.as_mut());
    let open = r.next(is("OpenDial")).await;
    r.bridge.reply(open, dial("held"));
    sync(&r, "p").await;
    let _fence = r.net.fence("p");
    let ticket = within(f).await.unwrap();
    let retire = r.spawn_retire("p", true);
    r.seen(1, is("Evicted")).await;
    assert_eq!(r.revoked.lock().unwrap().len(), 1);
    drop(ticket);
    assert!(matches!(
        within(retire).await.unwrap(),
        Retired::Cleared { .. }
    ));
    assert_eq!(r.count(is("CancelDial")), 1);
}

#[tokio::test(start_paused = true)]
async fn shutdown_ends_a_pending_listing() {
    let r = Rig::with(|_| None).await;
    let mut listed = Box::pin(r.net.listed());
    pending(listed.as_mut());
    let list = r.next(is("RetireList")).await;
    r.bridge.error(list, "INTERNAL");
    assert!(within(r.net.finish(NET_ROOT)).await);
    assert_eq!(tokio::time::timeout(SHORT, listed).await, Ok(false));
}
