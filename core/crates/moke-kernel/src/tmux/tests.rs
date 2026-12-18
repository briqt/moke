// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use moke_domain::{TmuxCapability, TmuxSelection};

fn reg(id: &str) -> TmuxRegistration {
    TmuxRegistration {
        scope: TmuxScope {
            target_stamp: "t".into(),
            connection_id: id.into(),
            network_epoch: 4,
        },
        host_id: "host".into(),
        network_id: None,
        intent: TmuxIntent::None,
        ticket: 0,
        persistent: false,
        uses_mosh: true,
        ssh_fallback: false,
        ready: Some(TmuxReady {
            nonce: Some("a".repeat(32)),
            require_owner: true,
            capability: Some(TmuxCapability::Supported),
        }),
    }
}
fn op(serial: u64) -> OperationId {
    OperationId {
        instance: 1,
        serial,
    }
}
fn route() -> Option<TmuxRoute> {
    Some(TmuxRoute {
        stamp: "t".into(),
        epoch: 4,
    })
}

fn frame(line: usize, key: &str) -> String {
    let row: serde_json::Value = serde_json::from_str(
        include_str!("../../../moke-domain/tests/fixtures/tmux-traces/04-eof.jsonl")
            .lines()
            .nth(line - 1)
            .unwrap(),
    )
    .unwrap();
    row["recorded"][key].as_str().unwrap().into()
}
fn task(t: &Driver) -> OperationId {
    assert_eq!(t.pending.len(), 1);
    t.pending.values().next().unwrap().task.id
}
fn complete(t: &mut Driver, id: OperationId, execution: u64, line: usize) -> bool {
    let step = t.lookup(id).unwrap().step.clone();
    let prepared = t
        .hub
        .lock()
        .unwrap()
        .decoder(step)
        .map(|d| d.prepare(Some(&frame(line, "frame"))));
    t.answer(
        id,
        Some(execution),
        TmuxAnswer::Output { text: None },
        prepared,
    )
}

#[test]
fn end_on_either_side_of_the_write_claim() {
    for close in [true, false] {
        for before in [true, false] {
            let mut t = Driver::new(1);
            t.advance(Duration::from_nanos(10));
            let reg = reg("a");
            let scope = reg.scope.clone();
            let batch = t
                .hub
                .lock()
                .unwrap()
                .register_seeded(reg, &frame(1, "seed"), "seed");
            assert!(batch.accepted);
            t.deliver(batch);
            let v = t.hub.lock().unwrap().snapshot(&scope).unwrap().1;
            let selection = TmuxSelection {
                scope: scope.clone(),
                generation: 1,
                session: v.current().unwrap().session.clone(),
                expected_client: None,
            };
            assert_eq!(
                t.submit(op(7), scope.clone(), TmuxAction::Kill { selection }),
                Admission::Accepted
            );
            let read = task(&t);
            let execution = t.claim(read, None).unwrap();
            assert!(complete(&mut t, read, execution, 6));
            let write = task(&t);
            let stop = if close {
                I::Close { scope }
            } else {
                I::Eof { scope }
            };
            if before {
                t.input(stop.clone());
            }
            let claim = t.claim(write, None);
            assert_eq!(claim.is_none(), before);
            assert_eq!(t.claim(write, None), None);
            if let Some(execution) = claim {
                assert!(!t.answer(write, Some(execution + 1), TmuxAnswer::Failed, None));
                t.input(stop);
                assert_eq!(complete(&mut t, write, execution, 20), !close);
                assert!(!t.answer(write, Some(execution), TmuxAnswer::Failed, None));
            }
            assert!(t.pending.is_empty());
            let mut rx = t.waiters[&op(7)].result.subscribe();
            assert!(rx.borrow_and_update().is_none());
            while let Some(n) = t.front() {
                t.ack(n);
            }
            assert!(
                matches!(rx.borrow().as_deref(),Some(TmuxOutcome::Success{value}) if *value==(!close&&!before))
            );
        }
    }
}

#[test]
fn temporary_handoff_rejects_a_late_offer_and_releases_an_accepted_one_once() {
    for late in [true, false] {
        let mut t = Driver::new(1);
        let scope = reg("a").scope;
        t.register(reg("a"));
        t.input(I::Eof {
            scope: scope.clone(),
        });
        t.submit(
            op(1),
            scope.clone(),
            TmuxAction::Create { name: "x".into() },
        );
        let id = task(&t);
        let execution = t.claim(id, route()).unwrap();
        if late {
            t.input(I::Close {
                scope: scope.clone(),
            });
        }
        let mut connection = reg("b");
        connection.ready = None;
        assert_eq!(
            t.answer(
                id,
                Some(execution),
                TmuxAnswer::Temporary { connection },
                None
            ),
            !late
        );
        t.advance(Duration::from_secs(181));
        t.input(I::Close { scope });
        let resources: Vec<_> = t.out.iter().flat_map(|p| &p.delivery.resources).collect();
        assert!(matches!(resources[0],TmuxResource::Handoff{accepted,..} if *accepted!=late));
        assert_eq!(
            resources
                .iter()
                .filter(|r| matches!(r, TmuxResource::Release { .. }))
                .count(),
            usize::from(!late)
        );
        assert!(t.pending.is_empty() && !t.links.contains_key("b"));
    }
}
