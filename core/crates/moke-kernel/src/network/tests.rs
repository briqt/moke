// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::bridge::*;
use super::fake::FakeBridge;
use moke_domain::network::codes::NetCode;
use moke_domain::network::due::{Channel, Event, Settlement, Verdict};
use tokio::sync::mpsc;

#[test]
fn calls_take_their_lane_deadline_and_settlement() {
    let stop = NetCall::Stop {
        instance: "a".into(),
    };
    let close = NetCall::CloseRelay { relay: "r".into() };
    let list = NetCall::RetireList;
    assert_eq!(
        [stop.channel(), close.channel(), list.channel()],
        [Channel::Normal, Channel::Release, Channel::File]
    );
    assert_eq!(stop.timeout().as_secs(), 120);
    assert_eq!(close.timeout().as_secs(), 30);
    assert!(stop.lifecycle() && !close.lifecycle());
    let deliver = Verdict::Deliver;
    assert_eq!(Settle::Admitted.settlement(deliver), None);
    let rows = [
        (Settle::Refused, Settlement::NotExecuted),
        (Settle::Undelivered, Settlement::NotExecuted),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::NotExecuted)),
            Settlement::NotExecuted,
        ),
        (Settle::Overdue, Settlement::Overdue),
        (Settle::Answer(NetAnswer::Failed), Settlement::Failed),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::Error {
                raw: r#"{"code":"BUSY","detail":"leases"}"#.into(),
            })),
            Settlement::Error(NetCode::Busy),
        ),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::Error { raw: "?".into() })),
            Settlement::Error(NetCode::Internal),
        ),
        (
            Settle::Answer(NetAnswer::Reply(NetReply::Done)),
            Settlement::Done(deliver),
        ),
    ];
    for (settle, want) in rows {
        assert_eq!(settle.settlement(deliver), Some(want), "{settle:?}");
        assert_eq!(settle.final_for_request(), want != Settlement::Overdue);
    }
    let admitted = Settled {
        due: 1,
        serial: 9,
        settle: Settle::Admitted,
    };
    assert_eq!(admitted.event(deliver), Event::Sent(9));
    let refused = Settled {
        settle: Settle::Refused,
        ..admitted.clone()
    };
    assert_eq!(
        refused.event(deliver),
        Event::Settle {
            serial: None,
            how: Settlement::NotExecuted
        }
    );
    assert_eq!(format!("{:?}", Secret::new("hunter2")), "Secret(..)");
}

#[test]
fn the_fake_settles_each_call_through_its_channel() {
    let bridge = FakeBridge::new();
    let (tx, mut rx) = mpsc::unbounded_channel();
    bridge.refuse(1);
    assert_eq!(
        bridge.submit(1, NetCall::SweepTickets, tx.clone()),
        Err(Refused::NotExecuted)
    );
    bridge.submit(7, NetCall::SweepTickets, tx).unwrap();
    let admitted = rx.try_recv().unwrap();
    assert_eq!((admitted.due, admitted.settle), (7, Settle::Admitted));
    let serial = admitted.serial;
    assert!(bridge.settle(serial, Settle::Overdue));
    assert!(bridge.reply(serial, NetReply::Done));
    assert!(!bridge.settle(serial + 1, Settle::Overdue));
    let first = rx.try_recv().unwrap();
    assert_eq!(
        (first.due, first.serial, first.settle),
        (7, serial, Settle::Overdue)
    );
    assert_eq!(
        rx.try_recv().unwrap().settle,
        Settle::Answer(NetAnswer::Reply(NetReply::Done))
    );
}

/// A clock whose suspend-inclusive time the test moves by hand.
#[derive(Default)]
pub(super) struct ManualClock(std::sync::atomic::AtomicU64);

impl ManualClock {
    pub(super) fn set(&self, secs: u64) {
        self.0.store(secs, std::sync::atomic::Ordering::Release);
    }
}

impl crate::clock::Clock for ManualClock {
    fn sample(&self) -> crate::clock::Sample {
        let t = Duration::from_secs(self.0.load(std::sync::atomic::Ordering::Acquire));
        crate::clock::Sample {
            elapsed: t,
            runnable: t,
        }
    }
}

use crate::control::{Notice, OperationId, RequestId};
use crate::platform::{HostAnswer, HostRequest, Pending};
use crate::port::Port;
use std::sync::Arc;
use std::time::Duration;

const ROOT: OperationId = OperationId {
    instance: 21,
    serial: 1,
};

/// Admits a network request with a settlement channel on a real ledger.
async fn admit(port: &Port, due: u64, tx: &mpsc::UnboundedSender<Settled>) -> OperationId {
    let tx = tx.clone();
    port.dispatch(move |l, now| {
        let pending = Pending {
            request: HostRequest::Net {
                call: NetCall::Status {
                    instance: "n".into(),
                },
            },
            sink: None,
            settle: Some((due, tx)),
        };
        l.request(ROOT, pending, now)
    })
    .await
    .unwrap()
    .unwrap()
}

/// Takes the next batch as the host would and returns the request IDs in it.
async fn pull(port: &Port) -> Vec<RequestId> {
    let batch = tokio::time::timeout(Duration::from_secs(5), port.next_control())
        .await
        .unwrap()
        .unwrap();
    assert!(port.ack(port.instance(), batch.sequence).await.unwrap());
    batch
        .items
        .iter()
        .filter_map(|n| match n {
            Notice::Request { id, source } if *source == ROOT.serial => Some(*id),
            _ => None,
        })
        .collect()
}

/// Delivers every notice still queued and disposes `op`; the slot must be free.
async fn reclaim(port: &Port, op: OperationId) {
    while port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
        pull(port).await;
    }
    assert!(port.dispose(op).await.unwrap(), "slot of {op:?} still held");
    assert_eq!(port.operation(op).await.unwrap(), None);
}

fn drain(rx: &mut mpsc::UnboundedReceiver<Settled>) -> Vec<Settle> {
    std::iter::from_fn(|| rx.try_recv().ok())
        .map(|s| s.settle)
        .collect()
}

const DONE: Settle = Settle::Answer(NetAnswer::Reply(NetReply::Done));

#[tokio::test(start_paused = true)]
async fn the_ledger_settles_each_network_request_once() {
    let clock = Arc::new(ManualClock::default());
    let port = Port::start(&tokio::runtime::Handle::current(), 21, clock.clone());
    let (tx, mut rx) = mpsc::unbounded_channel();
    let mut now = 0;
    let mut expire = async |clock: &ManualClock| {
        // Past the 30 s deadline of a status call.
        now += 31;
        clock.set(now);
        port.resume().await.unwrap();
    };

    // Closed before the host took it: certainly not executed, nothing follows.
    let op = admit(&port, 1, &tx).await;
    expire(&clock).await;
    assert!(pull(&port).await.is_empty());
    assert_eq!(drain(&mut rx), [Settle::Undelivered]);
    reclaim(&port, op).await;

    // Delivered, closed before the host read it: the host's "not executed"
    // is the final answer.
    let op = admit(&port, 2, &tx).await;
    let [id] = pull(&port).await[..] else { panic!() };
    expire(&clock).await;
    assert!(port.host_request(id).await.unwrap().is_none());
    let late = HostAnswer::Net {
        reply: NetReply::NotExecuted,
    };
    port.host_answer(id, late).await.unwrap();
    assert_eq!(
        drain(&mut rx),
        [
            Settle::Overdue,
            Settle::Answer(NetAnswer::Reply(NetReply::NotExecuted))
        ]
    );
    reclaim(&port, op).await;

    // The bridge ran it and answered late: the late success is the answer,
    // once; a repeated answer settles nothing more.
    let op = admit(&port, 3, &tx).await;
    let [id] = pull(&port).await[..] else { panic!() };
    assert!(port.host_request(id).await.unwrap().is_some());
    expire(&clock).await;
    for _ in 0..2 {
        let done = HostAnswer::Net {
            reply: NetReply::Done,
        };
        port.host_answer(id, done).await.unwrap();
    }
    assert_eq!(drain(&mut rx), [Settle::Overdue, DONE]);
    reclaim(&port, op).await;

    // An answer just before the deadline: no overdue.
    let op = admit(&port, 4, &tx).await;
    let [id] = pull(&port).await[..] else { panic!() };
    let done = HostAnswer::Net {
        reply: NetReply::Done,
    };
    port.host_answer(id, done).await.unwrap();
    expire(&clock).await;
    assert_eq!(drain(&mut rx), [DONE]);
    reclaim(&port, op).await;

    // The generic failure is final too.
    let op = admit(&port, 5, &tx).await;
    let [id] = pull(&port).await[..] else { panic!() };
    port.host_answer(id, HostAnswer::Failed).await.unwrap();
    assert_eq!(drain(&mut rx), [Settle::Answer(NetAnswer::Failed)]);
    reclaim(&port, op).await;
    // Every message named its record.
    drop(tx);
}
