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
            let execution = t.claim_current(read, None).unwrap();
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
            let claim = t.claim_current(write, None);
            assert_eq!(claim.is_none(), before);
            assert_eq!(t.claim_current(write, None), None);
            if let Some(execution) = claim {
                #[cfg(feature = "vt")]
                {
                    t.pending.get_mut(&write.serial).unwrap().write = Some(OwnedWrite {
                        root: op(42),
                        approval: watch::channel(false).0,
                    });
                }
                assert!(!t.answer(write, Some(execution + 1), TmuxAnswer::Failed, None));
                t.input(stop);
                assert_eq!(complete(&mut t, write, execution, 20), !close);
                assert!(!t.answer(write, Some(execution), TmuxAnswer::Failed, None));
            }
            assert!(t.pending.is_empty());
            #[cfg(feature = "vt")]
            assert_eq!(
                t.out
                    .iter()
                    .flat_map(|p| &p.delivery.resources)
                    .filter(|r| matches!(r,TmuxResource::Finished{root} if *root==op(42)))
                    .count(),
                usize::from(!before)
            );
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
        let execution = t.claim_current(id, route()).unwrap();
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
        assert!(!t.start_temp(op(999), &reg("b").scope));
        t.advance(Duration::from_secs(181));
        assert!(!t.start_temp(id, &reg("b").scope));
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

#[tokio::test(start_paused = true)]
async fn a_control_replay_does_not_duplicate_work_or_consume_screen_slots() {
    let port = Port::start(
        &tokio::runtime::Handle::current(),
        1,
        Arc::new(crate::port::SystemClock(tokio::time::Instant::now())),
    );
    assert!(port.dispatch(|l, _| !l.tmux.started()).await.unwrap());
    port.tmux_start().await.unwrap();
    let connection = reg("a");
    let scope = connection.scope.clone();
    port.tmux_fact(I::Register { connection }).await.unwrap();
    let batch = port.next_control().await.unwrap();
    assert_eq!(batch, port.next_control().await.unwrap());
    port.ack(1, batch.sequence).await.unwrap();
    for i in 1..=REQUESTS as u64 {
        assert_eq!(
            port.tmux_submit(op(i), scope.clone(), TmuxAction::FreshPane)
                .await
                .unwrap(),
            Admission::Accepted
        );
    }
    assert_eq!(
        port.tmux_submit(op(999), scope.clone(), TmuxAction::Refresh)
            .await
            .unwrap(),
        Admission::Busy
    );
    assert_eq!(
        port.submit(op(1), crate::control::ReplyKind::Permission, 1, 5000)
            .await
            .unwrap(),
        Admission::Accepted
    );
    let b = port.next_control().await.unwrap();
    let sequence = b
        .items
        .iter()
        .find_map(|n| match n {
            crate::control::Notice::Tmux { sequence } => Some(*sequence),
            _ => None,
        })
        .unwrap();
    let packet = port.tmux_delivery(sequence).await.unwrap().unwrap();
    let id = packet.tasks[0].id;
    let TmuxClaim::Claimed { execution, .. } = port.tmux_claim(id, None).await.unwrap() else {
        panic!("claim refused")
    };
    assert_eq!(port.tmux_execution(id).await.unwrap(), Some(execution));
    assert_eq!(
        port.tmux_claim(id, None).await.unwrap(),
        TmuxClaim::Rejected
    );
    assert_eq!(port.next_control().await.unwrap(), b);
    port.ack(1, b.sequence).await.unwrap();
    port.tmux_fact(I::Close { scope }).await.unwrap();
    assert!(
        !port
            .tmux_answer(id, Some(execution), TmuxAnswer::Failed)
            .await
            .unwrap()
    );
    for i in 1..=REQUESTS as u64 {
        port.tmux_retire(op(i), false).await.unwrap();
    }
    while port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
        let batch = port.next_control().await.unwrap();
        port.ack(1, batch.sequence).await.unwrap();
    }
    assert!(port.tmux_finish().await.unwrap());
}

#[tokio::test(start_paused = true)]
async fn nothing_is_opened_for_a_connection_whose_server_is_not_known() {
    let port = Port::start(
        &tokio::runtime::Handle::current(),
        1,
        Arc::new(crate::port::SystemClock(tokio::time::Instant::now())),
    );
    port.tmux_start().await.unwrap();
    // It ended before it was there, so nobody knows where it would have been.
    let connection = reg("a");
    let scope = connection.scope.clone();
    port.tmux_fact(I::Register { connection }).await.unwrap();
    let gone = I::Eof {
        scope: scope.clone(),
    };
    port.tmux_fact(gone).await.unwrap();
    let create = TmuxAction::Create { name: "x".into() };
    let admitted = port.tmux_submit(op(1), scope, create).await.unwrap();
    assert_eq!(admitted, Admission::Accepted);
    let id = port.dispatch(|l, _| task(l.tmux.driver())).await.unwrap();
    let saved = route().map(|target| TmuxClaimRoute { target, lineage: 0 });
    assert_eq!(
        port.tmux_claim(id, saved).await.unwrap(),
        TmuxClaim::Rejected
    );
    // The host gives the step up like any other it could not claim.
    assert!(
        port.tmux_answer(id, None, TmuxAnswer::Failed)
            .await
            .unwrap()
    );
    while port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
        let batch = port.next_control().await.unwrap();
        port.ack(1, batch.sequence).await.unwrap();
    }
    assert!(matches!(
        port.tmux_result(op(1)).await.unwrap(),
        Some(TmuxOutcome::Session {
            connection_id: None
        })
    ));
}

#[test]
fn saturation_preserves_one_scroll_attempt_until_capacity_returns() {
    let mut t = Driver::new(1);
    let now = Duration::from_nanos(10);
    t.advance(now);
    t.tick();
    for index in 0..REQUESTS {
        let r = reg(&index.to_string());
        let scope = r.scope.clone();
        t.register(r);
        t.input(I::Request {
            scope,
            action: TmuxAction::Refresh,
        });
    }
    assert_eq!(t.pending.len(), REQUESTS);
    while let Some(n) = t.front() {
        t.ack(n);
    }
    let mut link = Link::registered_link(&reg("a"), None);
    link.scroll = Some(true);
    t.links.insert("a".into(), link);
    let batch = t
        .hub
        .lock()
        .unwrap()
        .register_seeded(reg("a"), &frame(1, "seed"), "seed");
    t.deliver(batch);
    assert_eq!(t.deferred_tracks.len(), 1);
    assert_eq!(t.pending.len(), REQUESTS);
    assert!(t.answer(op(1), None, TmuxAnswer::Failed, None));
    t.advance(now);
    assert!(t.deferred_tracks.is_empty());
    let request = |d: &Driver| {
        d.pending
            .values()
            .find(|p| p.step.scope.connection_id == "a")
            .unwrap()
            .task
            .id
    };
    let read = request(&t);
    let execution = t.claim_current(read, None).unwrap();
    assert!(complete(&mut t, read, execution, 6));
    let write = request(&t);
    assert!(
        matches!(&t.lookup(write).unwrap().task.effect,E::Operate{plan,..} if matches!(plan.mutation,TmuxMutation::Scroll{..}))
    );
    let execution = t.claim_current(write, None).unwrap();
    assert!(complete(&mut t, write, execution, 20));
    assert_eq!(t.pending.len(), REQUESTS - 1);
    assert!(t.deferred_tracks.is_empty());
}

#[test]
fn stale_route_preserves_the_step_until_retried_or_failed() {
    for exhaust in [false, true] {
        let mut t = Driver::new(1);
        let scope = reg("a").scope;
        t.register(reg("a"));
        t.input(I::Eof {
            scope: scope.clone(),
        });
        t.submit(op(1), scope, TmuxAction::Create { name: "x".into() });
        let id = task(&t);
        let checked = |lineage| {
            Some(TmuxClaimRoute {
                target: route().unwrap(),
                lineage,
            })
        };
        let current = AtomicU64::new(3);
        for _ in 0..3 {
            assert_eq!(t.claim(id, checked(2), &current, None), TmuxClaim::Stale);
            assert!(t.lookup(id).unwrap().execution.is_none());
        }
        let execution = if exhaust {
            None
        } else {
            let TmuxClaim::Claimed { execution, .. } = t.claim(id, checked(3), &current, None)
            else {
                panic!("fresh claim refused")
            };
            Some(execution)
        };
        assert!(t.answer(id, execution, TmuxAnswer::Failed, None));
        assert!(t.pending.is_empty());
        while let Some(n) = t.front() {
            t.ack(n);
        }
        assert!(t.waiters[&op(1)].result.borrow().is_some());
    }
}

#[test]
fn delayed_revocation_skips_connections_at_the_boundary() {
    let mut t = Driver::new(1);
    let mut old = reg("old");
    old.network_id = Some("n".into());
    let mut current = old.clone();
    current.scope.connection_id = "new".into();
    current.scope.network_epoch += 1;
    current.ready = None;
    t.register(old.clone());
    t.register(current.clone());
    for _ in 0..2 {
        t.input(I::NetworkInvalidated {
            network_id: "n".into(),
            before_epoch: Some(current.scope.network_epoch),
        });
    }
    let hub = t.hub.lock().unwrap();
    assert!(hub.snapshot(&old.scope).unwrap().1.target_changed);
    assert!(!hub.snapshot(&current.scope).unwrap().1.target_changed);
}

#[tokio::test(start_paused = true)]
async fn retiring_before_delivery_reclaims_only_the_cancelled_step() {
    tokio::time::timeout(Duration::from_secs(5), async {
        for waiter_only in [false, true] {
            let port = Port::start(
                &tokio::runtime::Handle::current(),
                1,
                Arc::new(crate::port::SystemClock(tokio::time::Instant::now())),
            );
            port.tmux_start().await.unwrap();
            let connection = reg("a");
            let scope = connection.scope.clone();
            port.tmux_fact(I::Register { connection }).await.unwrap();
            port.tmux_fact(I::Eof {
                scope: scope.clone(),
            })
            .await
            .unwrap();
            assert_eq!(
                port.tmux_submit(op(1), scope, TmuxAction::Create { name: "new".into() })
                    .await
                    .unwrap(),
                Admission::Accepted
            );
            port.tmux_retire(op(1), waiter_only).await.unwrap();
            let counts = port
                .dispatch(|ledger, _| {
                    let t = ledger.tmux.driver();
                    (t.pending.len(), t.waiters.len(), t.links.len())
                })
                .await
                .unwrap();
            assert_eq!(counts, (usize::from(waiter_only), 0, 1));
        }
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn an_unfinished_read_counts_against_the_next_ones() {
    use crate::control::Notice;
    use tokio::time::{Instant, advance, timeout};
    timeout(Duration::from_secs(600), async {
        let start = Instant::now();
        let clock = Arc::new(crate::port::SystemClock(start));
        let port = Port::start(&tokio::runtime::Handle::current(), 1, clock);
        port.tmux_start().await.unwrap();
        let connection = reg("a");
        let scope = connection.scope.clone();
        port.tmux_fact(I::Register { connection }).await.unwrap();
        let visible = I::Visibility {
            scope,
            visible: true,
            panel: false,
            close_unknown: false,
        };
        port.tmux_fact(visible).await.unwrap();
        let mut reads = Vec::new();
        while reads.len() < 5 {
            let batch = port.next_control().await.unwrap();
            for item in batch.items {
                let Notice::Tmux { sequence } = item else {
                    continue;
                };
                for task in port.tmux_delivery(sequence).await.unwrap().unwrap().tasks {
                    reads.push(start.elapsed().as_secs());
                    let TmuxClaim::Claimed { execution, .. } =
                        port.tmux_claim(task.id, None).await.unwrap()
                    else {
                        panic!("the read is current")
                    };
                    advance(Duration::from_secs(10)).await;
                    let answer = port.tmux_answer(task.id, Some(execution), TmuxAnswer::Unfinished);
                    assert!(answer.await.unwrap());
                }
            }
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
        }
        assert_eq!(reads, [0, 15, 30, 50, 80]);
    })
    .await
    .unwrap();
}

#[cfg(feature = "vt")]
#[tokio::test(start_paused = true)]
async fn attachment_key_edges_advance_the_pane_sample() {
    use crate::session::fake::{connector, open, port, seed};
    use moke_domain::{
        TmuxSessionRef, TmuxWireClientId, TmuxWireOwner, TmuxWirePane, TmuxWireServer,
    };
    tokio::time::timeout(Duration::from_secs(10), async {
        let target = TmuxSessionRef {
            server: TmuxWireServer {
                pid: 44,
                started: 100,
                socket_path: "/socket".into(),
                boot_id: "01234567-1234-1234-1234-123456789abc".into(),
                started_ticks: 4,
                socket_device: 2,
                socket_inode: 3,
            },
            id: "$1".into(),
            created: 44,
            name: "test".into(),
        };
        let mut driver = Driver::new(1);
        let mut intended = reg("open");
        intended.intent = TmuxIntent::Open {
            target: target.clone(),
            take_over: false,
        };
        assert!(driver.register(intended).accepted);
        assert!(driver.links["open"].attachment.missing_pane);
        assert_eq!(driver.links["open"].sample, 0);
        let seed = seed();
        let mut registration = reg(&seed.id);
        registration.scope = seed.scope();
        let scope = registration.scope.clone();
        assert!(driver.register(registration).accepted);
        let mut view = driver.out.back().unwrap().delivery.views[0].clone();
        assert_eq!(view.scope, scope);
        let binding = TmuxBinding {
            scope: scope.clone(),
            owner: TmuxWireOwner {
                nonce: "a".repeat(32),
                pid: 7,
                uid: 1,
                started_ticks: 99,
                tty: "/tty".into(),
            },
            client: TmuxWireClientId {
                pid: 9,
                created: 9,
                tty: "/tty".into(),
            },
            session: target,
        };
        let publish = |d: &mut Driver, state: &TmuxView| {
            d.deliver(TmuxBatch {
                batch_seq: d.last + 1,
                op_id: None,
                ticket: None,
                accepted: true,
                effects: vec![E::Published {
                    seq: 1,
                    state: state.clone(),
                }],
            });
            d.out.back().unwrap().delivery.samples[0]
        };
        assert_eq!(publish(&mut driver, &view), 0);
        view.last_binding = Some(binding.clone());
        assert_eq!(publish(&mut driver, &view), 1);
        assert_eq!(publish(&mut driver, &view), 1);
        view.target_changed = true;
        assert_eq!(publish(&mut driver, &view), 2);
        view.target_changed = false;
        assert_eq!(publish(&mut driver, &view), 3);
        let port = port();
        let session = open(&port, op(1), connector(std::future::pending())).await;
        driver.attach(
            op(1),
            &seed,
            session.clone(),
            port.clone(),
            moke_ssh::runtime::SshExecutor::new(port.handle.clone()),
            true,
        );
        assert_eq!(session.pane_sample(), 3);
        let mut sample = TmuxPaneSample {
            binding,
            generation: 1,
            pane: TmuxWirePane {
                id: "%1".into(),
                title: "".into(),
                path: None,
                command: None,
                in_mode: false,
                window_panes: 2,
            },
        };
        sample.binding.scope.connection_id = "other".into();
        view.pane = Some(sample.clone());
        assert_eq!(publish(&mut driver, &view), 3);
        sample.binding.scope = scope;
        view.pane = Some(sample.clone());
        assert_eq!(publish(&mut driver, &view), 4);
        sample.pane.id = "%2".into();
        view.pane = Some(sample);
        assert_eq!(publish(&mut driver, &view), 5);
        assert_eq!(session.pane_sample(), 5);
        session.stop();
    })
    .await
    .expect("attachment sample did not settle");
}

#[cfg(feature = "vt")]
#[tokio::test(start_paused = true)]
async fn finish_waits_for_a_native_observation_after_close() {
    use crate::session::{Membership, fake};
    use moke_ssh::runtime::SshExecutor;
    use tokio::time::timeout;

    timeout(Duration::from_secs(10), async {
        let port = fake::port();
        port.tmux_start().await.unwrap();
        let seed = fake::seed();
        let scope = seed.scope();
        let mut connection = reg(&seed.id);
        connection.scope = scope.clone();
        assert!(
            port.tmux_fact(I::Register { connection })
                .await
                .unwrap()
                .accepted
        );
        let member = Membership::Control(SshExecutor::new(port.handle.clone()));
        let connector = fake::connector(std::future::pending());
        assert_eq!(
            port.open_session(op(1), seed, member, connector)
                .await
                .unwrap(),
            Admission::Accepted
        );
        let session = port.session(op(1)).await.unwrap().unwrap();
        // Suspend the native read before its claim. No host worker owns it.
        session.begin_resume(1);
        assert_eq!(
            port.tmux_submit(op(2), scope.clone(), TmuxAction::Refresh)
                .await
                .unwrap(),
            Admission::Accepted
        );
        assert!(port.tmux_fact(I::Close { scope }).await.unwrap().accepted);
        port.tmux_retire(op(2), true).await.unwrap();
        port.dispatch(|l, _| {
            let t = l.tmux.driver();
            assert!(t.links.is_empty() && t.waiters.is_empty());
            assert!(t.out.iter().all(|p| p.delivery.tasks.is_empty()));
            assert!(matches!(
                t.pending[&task(t).serial].task.effect,
                E::Observe { .. }
            ));
        })
        .await
        .unwrap();
        for _ in 0..BACKLOG {
            if !port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
                break;
            }
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
        }

        // A timeout must leave the original driver in place for the late answer.
        assert!(!port.tmux_finish().await.unwrap());
        assert!(
            port.dispatch(|l, _| l.tmux.driver().pending.len() == 1)
                .await
                .unwrap()
        );

        let mut finishing = std::pin::pin!(port.tmux_finish());
        let early = timeout(Duration::from_millis(10), &mut finishing).await;
        session.stop();
        assert!(
            early.is_err(),
            "finish returned before the read settled: {early:?}"
        );
        assert!(finishing.await.unwrap());
    })
    .await
    .expect("native observation did not settle");
}

#[cfg(feature = "vt")]
#[test]
fn a_replaced_driver_leaves_nothing_with_the_host() {
    let mut contained = Contained::default();
    contained.start(1, Duration::from_nanos(10), Published::default());
    let (scope, answered, late) = contained
        .run(|t| {
            // A temporary connection is there, and another is being opened.
            let ended = |t: &mut Driver, name: &str| {
                let scope = reg(name).scope;
                assert!(t.register(reg(name)).accepted);
                t.input(I::Eof {
                    scope: scope.clone(),
                });
                let create = TmuxAction::Create { name: "x".into() };
                let serial = t.high + 1;
                t.submit(op(serial), scope, create);
                let opening = |p: &&Pending| p.execution.is_none();
                let id = t.pending.values().find(opening).unwrap().task.id;
                (id, t.claim_current(id, route()))
            };
            let (id, execution) = ended(t, "a");
            let mut connection = reg("temporary");
            connection.ready = None;
            let scope = connection.scope.clone();
            let answer = TmuxAnswer::Temporary { connection };
            assert!(t.answer(id, execution, answer, None));
            (scope, id, ended(t, "b"))
        })
        .unwrap();
    // A write runs on its own connection.
    let (cancel, cancelled) = watch::channel(false);
    contained.run(|t| {
        let step = t.pending[&late.0.serial].step.clone();
        let effect = t.pending[&late.0.serial].task.effect.clone();
        t.queue(&mut TmuxDelivery::default(), step, effect);
        let write = OwnedWrite {
            root: op(42),
            approval: cancel,
        };
        let next = t.next;
        t.pending.get_mut(&next).unwrap().write = Some(write);
    });
    let write = op(contained.driver().next);
    let front = contained.front().unwrap();
    let before = contained.driver().last;

    contained.run(|_| panic!("injected failure"));
    // What the host may be reading stays in place, without its work.
    assert_eq!(contained.front(), Some(front));
    let seen = |contained: &mut Contained| {
        let mut resources = Vec::new();
        while let Some(n) = contained.front() {
            let packet = contained.driver().out[0].delivery.clone();
            assert!(packet.tasks.is_empty());
            resources.extend(packet.resources);
            contained.run(|t| t.ack(n)).unwrap();
        }
        resources
    };
    let released = |resources: &[TmuxResource], scope: &TmuxScope| {
        let release =
            |r: &&TmuxResource| matches!(r, TmuxResource::Release { scope: s } if s == scope);
        resources.iter().filter(release).count()
    };
    let resources = seen(&mut contained);
    assert_eq!(released(&resources, &scope), 1);
    // The host closes it without a word, so nothing may wait for one.
    let known = |id: &str| contained.driver().lost.listed(id);
    assert!(known("a") && known("b") && !known(&scope.connection_id));
    assert!(*cancelled.borrow());
    // New work is never taken for the old. The host counts on as well.
    assert!(contained.driver().last > before);
    let ids = contained.run(|t| {
        t.register(reg("c"));
        t.submit(op(99), reg("c").scope, TmuxAction::Refresh);
        (task(t), t.high)
    });
    let (id, high) = ids.unwrap();
    assert!(id.serial > write.serial && id != answered && high == 99);
    // The answers to what was under way still end it.
    contained.run(|t| {
        let mut connection = reg("late");
        connection.ready = None;
        let answer = TmuxAnswer::Temporary { connection };
        assert!(!t.answer(late.0, late.1, answer, None));
        assert!(t.lost.writing());
        assert!(!t.answer(write, Some(1), TmuxAnswer::Failed, None));
        assert!(!t.lost.writing());
    });
    let packets = contained.run(|t| std::mem::take(&mut t.out)).unwrap();
    let resources: Vec<_> = packets
        .into_iter()
        .flat_map(|p| p.delivery.resources)
        .collect();
    assert_eq!(released(&resources, &reg("late").scope), 1);
    let finished =
        |r: &TmuxResource| matches!(r, TmuxResource::Finished { root } if *root == op(42));
    assert!(resources.iter().any(finished));
}

#[test]
fn a_panic_in_the_storage_is_found_at_the_next_turn() {
    let mut contained = Contained::default();
    contained.start(1, Duration::from_nanos(10), Published::default());
    contained.run(|t| assert!(t.register(reg("a")).accepted));
    let hub = contained.driver().hub.clone();
    let poison = std::thread::spawn(move || {
        let _hub = hub.lock().unwrap();
        panic!("injected failure")
    });
    assert!(poison.join().is_err());
    let hub = contained.driver().hub.clone();
    let check = TmuxRememberCheck {
        step: TmuxStep {
            scope: reg("a").scope,
            op_id: 1,
            step_id: 1,
        },
        host_id: "host".into(),
        route_stamp: "t".into(),
        network_epoch: 4,
        persistent: true,
        saved_stamp: String::new(),
        saved_name: String::new(),
    };
    assert!(!remember(&hub, check, "x"));
    assert_eq!(contained.deadline(), Some(Duration::ZERO));
    assert!(
        contained
            .run(|t| t.advance(Duration::from_nanos(20)))
            .is_none()
    );
    assert_eq!(contained.deadline(), None);
    assert!(contained.run(|t| t.register(reg("b")).accepted).unwrap());
}

/// The host answers once. What it keeps for the step ends with that, wherever
/// the panic comes.
#[cfg(feature = "vt")]
#[test]
fn an_answer_that_meets_a_panic_still_ends_what_the_host_keeps() {
    let resources = |contained: &mut Contained| {
        let packets = contained.run(|t| std::mem::take(&mut t.out)).unwrap();
        let resources = packets.into_iter().flat_map(|p| p.delivery.resources);
        resources.collect::<Vec<_>>()
    };
    for turns in 0..2 {
        // A write that has run.
        let mut contained = Contained::default();
        contained.start(1, Duration::from_nanos(10), Published::default());
        let scope = reg("a").scope;
        let (write, execution) = contained
            .run(|t| {
                let mut hub = t.hub.lock().unwrap();
                let batch = hub.register_seeded(reg("a"), &frame(1, "seed"), "seed");
                drop(hub);
                t.deliver(batch);
                let v = t.hub.lock().unwrap().snapshot(&scope).unwrap().1;
                let selection = TmuxSelection {
                    scope: scope.clone(),
                    generation: 1,
                    session: v.current().unwrap().session.clone(),
                    expected_client: None,
                };
                t.submit(op(7), scope.clone(), TmuxAction::Kill { selection });
                let read = task(t);
                let execution = t.claim_current(read, None).unwrap();
                assert!(complete(t, read, execution, 6));
                let write = task(t);
                let execution = t.claim_current(write, None).unwrap();
                t.pending.get_mut(&write.serial).unwrap().write = Some(OwnedWrite {
                    root: op(42),
                    approval: watch::channel(false).0,
                });
                (write, execution)
            })
            .unwrap();
        contained.fail_after(turns);
        assert!(!contained.answer(write, Some(execution), TmuxAnswer::Failed, None));
        let finished =
            |r: &&TmuxResource| matches!(r, TmuxResource::Finished { root } if *root == op(42));
        let left = resources(&mut contained);
        assert_eq!(left.iter().filter(finished).count(), 1, "{turns}");
        assert!(!contained.driver().lost.writing());

        // A temporary connection that has been opened.
        let mut contained = Contained::default();
        contained.start(1, Duration::from_nanos(10), Published::default());
        let (id, execution) = contained
            .run(|t| {
                t.register(reg("a"));
                t.input(I::Eof {
                    scope: scope.clone(),
                });
                let create = TmuxAction::Create { name: "x".into() };
                t.submit(op(1), scope.clone(), create);
                let id = task(t);
                (id, t.claim_current(id, route()))
            })
            .unwrap();
        let mut connection = reg("temporary");
        connection.ready = None;
        let temporary = connection.scope.clone();
        contained.fail_after(turns);
        let answer = TmuxAnswer::Temporary { connection };
        assert!(!contained.answer(id, execution, answer, None));
        let released =
            |r: &&TmuxResource| matches!(r, TmuxResource::Release { scope } if *scope == temporary);
        let left = resources(&mut contained);
        assert_eq!(left.iter().filter(released).count(), 1, "{turns}");
    }
}

#[test]
fn a_connection_after_a_panic_turns_nobody_out_again() {
    let mut contained = Contained::default();
    contained.start(1, Duration::from_nanos(10), Published::default());
    let mut connection = reg("a");
    let scope = connection.scope.clone();
    let mut hub = TmuxHub::new();
    assert!(
        hub.register_seeded(reg("a"), &frame(1, "seed"), "seed")
            .accepted
    );
    let target = hub
        .snapshot(&scope)
        .unwrap()
        .1
        .current()
        .unwrap()
        .session
        .clone();
    let open = |take_over| TmuxIntent::Open {
        target: target.clone(),
        take_over,
    };
    connection.intent = open(true);
    // It opened without tmux, with what it was to take over.
    contained.fail_after(0);
    let input = I::Register { connection };
    assert!(contained.run(|t| t.tick()).is_none());
    assert!(contained.run(|t| t.again(input)).unwrap().accepted);
    let intent = contained.run(|t| t.lost.intent(&scope)).unwrap();
    assert_eq!(intent, Some(open(false)));
}

#[test]
fn a_ticket_from_before_a_panic_still_opens_its_terminal() {
    let mut contained = Contained::default();
    contained.start(1, Duration::from_nanos(10), Published::default());
    let host_id = || "host".to_owned();
    let issue = |t: &mut Driver| t.input(I::Issue { host_id: host_id() }).ticket;
    assert_eq!(contained.run(issue), Some(Some(1)));
    contained.run(|_| panic!("injected failure"));
    let mut early = reg("a");
    early.ticket = 1;
    assert!(contained.run(|t| t.register(early).accepted).unwrap());
    // One from now on is another, and the later choice.
    assert_eq!(contained.run(issue), Some(Some(2)));
    let mut late = reg("b");
    late.ticket = 1;
    assert!(contained.run(|t| t.register(late).accepted).unwrap());
    let hub = contained.driver().hub.lock().unwrap();
    assert!(hub.is_current("host", 2) && !hub.is_current("host", 1));
}
