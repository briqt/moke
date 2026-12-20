// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::bridge::*;
use super::fake::FakeBridge;
use moke_domain::network::codes::NetCode;
use moke_domain::network::due::{Channel, Settlement, Verdict};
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
    let rows = [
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
        assert_eq!(settle.settlement(deliver), want, "{settle:?}");
    }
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
    let serial = bridge.submit(7, NetCall::SweepTickets, tx).unwrap();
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
