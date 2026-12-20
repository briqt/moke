// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{
    control::{Admission, OperationId},
    port::{Port, SystemClock},
};
use std::{sync::Arc, time::Duration};
use tokio::{
    runtime::Handle,
    sync::{mpsc, oneshot},
};

type Job = (StoreCall, oneshot::Sender<Result<StoreReply, StoreStatus>>);
struct Fake(mpsc::UnboundedSender<Job>);
impl host::Blobs for Fake {
    async fn request(&self, call: StoreCall) -> Result<StoreReply, StoreStatus> {
        let (tx, rx) = oneshot::channel();
        self.0.send((call, tx)).unwrap();
        rx.await.unwrap_or(Err(StoreStatus::Unknown))
    }
}
fn id(serial: u64) -> OperationId {
    OperationId {
        instance: 7,
        serial,
    }
}
fn port() -> Port {
    Port::start(
        &Handle::current(),
        7,
        Arc::new(SystemClock(tokio::time::Instant::now())),
    )
}
fn replace(name: Block, expected: u64) -> StoreEdit {
    StoreEdit::Replace {
        name,
        expected,
        doc: Some(b"[]".to_vec().into()),
    }
}
fn start(store: &Storage, port: &Port, root: OperationId) -> mpsc::UnboundedReceiver<Job> {
    let (tx, rx) = mpsc::unbounded_channel();
    assert_eq!(store.bind(port, root, Fake(tx)), Admission::Accepted);
    rx
}
async fn next(rx: &mut mpsc::UnboundedReceiver<Job>) -> Job {
    tokio::time::timeout(Duration::from_secs(4), rx.recv())
        .await
        .unwrap()
        .unwrap()
}
fn answer(tx: oneshot::Sender<Result<StoreReply, StoreStatus>>, reply: StoreReply) {
    assert!(tx.send(Ok(reply)).is_ok())
}
async fn finish(store: &Storage, root: OperationId, rx: &mut mpsc::UnboundedReceiver<Job>) {
    let (ok, ()) = tokio::join!(store.finish(root), async {
        let (call, tx) = next(rx).await;
        assert!(matches!(call,StoreCall::Seal{round} if round==root.serial));
        answer(tx, StoreReply::Sealed);
    });
    assert!(ok);
}

#[tokio::test(start_paused = true)]
async fn unknown_write_blocks_dependent_reads_until_resolution_and_reload() {
    tokio::time::timeout(Duration::from_secs(15), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let name = Block::Hosts;
        let (view, ()) = tokio::join!(store.view(root, vec![name], false, false), async {
            let (_, tx) = next(&mut rx).await;
            answer(tx, StoreReply::Missing { version: 40 })
        });
        let rev = view.unwrap().blocks[0].revision;
        assert_eq!(
            store.submit(root, id(2), replace(name, rev)),
            Admission::Accepted
        );
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(
            call,
            StoreCall::Write {
                expected: 40,
                commit: 1,
                ..
            }
        ));
        assert_eq!(
            store.submit(root, id(3), replace(name, rev)),
            Admission::Accepted
        );
        assert!(rx.try_recv().is_err());
        drop(tx);
        let (call, resolve) = next(&mut rx).await;
        assert!(matches!(call, StoreCall::Resolve { commit: 1, .. }));
        for n in [2, 3] {
            assert_eq!(
                store.result(root, id(n)).await.unwrap().status,
                StoreStatus::Unknown
            );
        }
        let pending = store.view(root, vec![name], false, true).await.unwrap();
        assert_eq!(pending.blocks[0].state, ReadState::Pending);
        assert!(pending.blocks[0].bytes.is_none());
        assert_eq!(
            store.submit(
                root,
                id(4),
                StoreEdit::EpochAdvance {
                    network: "n".into()
                }
            ),
            Admission::Accepted
        );
        assert_eq!(store.result(root, id(4)).await.unwrap().epoch, Some(1));
        answer(resolve, StoreReply::Durable { version: 41 });
        let (_, failed) = next(&mut rx).await;
        answer(failed, StoreReply::Io);
        let (view, ()) = tokio::join!(store.view(root, vec![name], true, false), async {
            let (call, tx) = next(&mut rx).await;
            assert!(matches!(call, StoreCall::Read { .. }));
            answer(
                tx,
                StoreReply::Present {
                    version: 41,
                    bytes: b"[]".to_vec().into(),
                },
            );
        });
        assert_eq!(view.unwrap().blocks[0].state, ReadState::Values);
        assert_eq!(
            store.submit(root, id(5), replace(name, rev)),
            Admission::Accepted
        );
        assert_eq!(
            store.result(root, id(5)).await.unwrap().status,
            StoreStatus::Conflict
        );
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn roots_drain_before_rebinding_and_receipts_are_bounded() {
    tokio::time::timeout(Duration::from_secs(90), async {
        let (store, port, root) = (Storage::default(), port(), id(1));
        let mut rx = start(&store, &port, root);
        let advance = || StoreEdit::EpochAdvance {
            network: "n".into(),
        };
        for n in 2..66 {
            assert_eq!(store.submit(root, id(n), advance()), Admission::Accepted);
        }
        assert_eq!(store.submit(root, id(2), advance()), Admission::Duplicate);
        assert_eq!(store.submit(root, id(66), advance()), Admission::Busy);
        assert_eq!(store.result(root, id(65)).await.unwrap().epoch, Some(64));
        tokio::time::advance(Duration::from_secs(61)).await;
        tokio::task::yield_now().await;
        assert!(store.result(root, id(2)).await.is_none());
        let name = Block::Keys;
        let (view, ()) = tokio::join!(store.view(root, vec![name], false, false), async {
            let (_, tx) = next(&mut rx).await;
            answer(tx, StoreReply::Missing { version: 40 })
        });
        let rev = view.unwrap().blocks[0].revision;
        assert_eq!(
            store.submit(root, id(66), replace(name, rev)),
            Admission::Accepted
        );
        let (_, tx) = next(&mut rx).await;
        store.retire(root, id(66));
        let end = store.finish(root);
        tokio::pin!(end);
        tokio::select! { biased; _=&mut end=>panic!("early finish"),_=tokio::task::yield_now()=>{} }
        assert_eq!(store.submit(root, id(67), advance()), Admission::Retired);
        assert_eq!(store.open(&port, id(68)), Admission::Busy);
        answer(tx, StoreReply::Durable { version: 41 });
        let (call, tx) = next(&mut rx).await;
        assert!(matches!(call, StoreCall::Seal { round: 1 }));
        answer(tx, StoreReply::Sealed);
        assert!(end.await);
        let mut rx = start(&store, &port, id(70));
        assert_eq!(store.submit(root, id(71), advance()), Admission::Retired);
        assert!(
            store
                .view(id(70), vec![], false, false)
                .await
                .unwrap()
                .epochs
                .is_empty()
        );
        finish(&store, id(70), &mut rx).await;
    })
    .await
    .unwrap()
}

#[tokio::test(start_paused = true)]
async fn unreadable_and_failed_edits_cannot_publish_a_replacement() {
    tokio::time::timeout(Duration::from_secs(15), async {
        let (store, port, root) = (Storage::default(), port(), id(5));
        let mut rx = start(&store, &port, root);
        let name = Block::Keys;
        assert_eq!(
            store.submit(root, id(6), replace(name, 0)),
            Admission::Accepted
        );
        let (_, tx) = next(&mut rx).await;
        answer(tx, StoreReply::Unreadable);
        assert_eq!(
            store.result(root, id(6)).await.unwrap().status,
            StoreStatus::Unreadable
        );
        for (n, expected) in [
            (7, StoreStatus::Conflict),
            (8, StoreStatus::Encryption),
            (9, StoreStatus::Busy),
        ] {
            let (view, ()) = tokio::join!(store.view(root, vec![name], false, true), async {
                let (call, tx) = next(&mut rx).await;
                assert!(matches!(call, StoreCall::Read { .. }));
                answer(tx, StoreReply::Missing { version: 10 })
            });
            let rev = view.unwrap().blocks[0].revision;
            assert_eq!(
                store.submit(root, id(n), replace(name, rev)),
                Admission::Accepted
            );
            let (_, tx) = next(&mut rx).await;
            match n {
                7 => answer(tx, StoreReply::Conflict),
                8 => answer(tx, StoreReply::SealFailed),
                _ => assert!(tx.send(Err(StoreStatus::Busy)).is_ok()),
            }
            assert_eq!(store.result(root, id(n)).await.unwrap().status, expected);
        }
        finish(&store, root, &mut rx).await;
    })
    .await
    .unwrap()
}
