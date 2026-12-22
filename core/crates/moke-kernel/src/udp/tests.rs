// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{clock::Sample, executor::Work};
use std::net::Ipv4Addr;
use tokio::{
    net::UdpSocket,
    runtime::Handle,
    time::{Instant, advance},
};

const GRID: Layout = Layout {
    cols: 80,
    rows: 24,
    epoch: 1,
};

struct TestClock(Instant);

impl Clock for TestClock {
    fn sample(&self) -> Sample {
        let elapsed = self.0.elapsed();
        Sample {
            elapsed,
            runnable: elapsed,
        }
    }
}

// Keep virtual time under test control while waiting for real loopback I/O
// and CPU work. The wall deadline also covers a notification that never comes.
async fn bounded<F: Future>(future: F) -> F::Output {
    let start = std::time::Instant::now();
    tokio::pin!(future);
    loop {
        tokio::select! {
            biased;
            result = &mut future => return result,
            _ = tokio::task::yield_now() => assert!(start.elapsed() < Duration::from_secs(8)),
        }
    }
}

const LEASE: [u8; 32] = [0x5a; 32];

/// Without `refresh` the socket is the server; with it, the socket is the
/// local relay of a lease.
async fn setup(
    refresh: Option<mpsc::Sender<Refresh>>,
) -> (Pools, UdpSocket, Driver, Client, Budget) {
    let pools = Pools::new(Handle::current(), 1, 1, 1);
    let socket = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let budget = Budget::default();
    let target = socket.local_addr().unwrap();
    let route = match refresh {
        None => Route::Direct(target),
        Some(refresh) => Route::Relay {
            port: target.port(),
            auth: LocalAuth::fixed(LEASE),
            refresh,
        },
    };
    let (driver, client) = Driver::open(
        Config {
            route,
            key: Zeroizing::new(vec![b'A'; 22]),
            layout: GRID,
            clock: Arc::new(TestClock(Instant::now())),
            budget: budget.clone(),
        },
        &pools,
    )
    .await
    .unwrap();
    (pools, socket, driver, client, budget)
}

fn datagram(bytes: &[u8], expected: u64) {
    assert!((39..=1200).contains(&bytes.len()));
    assert_eq!(u64::from_be_bytes(bytes[..8].try_into().unwrap()), expected);
}

async fn packet(socket: &UdpSocket, expected: u64) -> SocketAddr {
    let mut buf = [0; 2049];
    let (len, addr) = socket.recv_from(&mut buf).await.unwrap();
    datagram(&buf[..len], expected);
    addr
}

/// A datagram as the relay receives it: wrapped for the lease, from the
/// port it actually came from, to this relay's port, over loopback.
async fn relayed(socket: &UdpSocket, expected: u64) -> SocketAddr {
    let mut buf = [0; 2049];
    let (len, addr) = socket.recv_from(&mut buf).await.unwrap();
    let relay = socket.local_addr().unwrap().port();
    assert!(addr.ip().is_loopback());
    let open = |key: &[u8; 32], source| local_relay::open(key, source, relay, &buf[..len]);
    assert_eq!(open(&LEASE, addr.port().wrapping_add(1)), None);
    assert_eq!(open(&[0xa5; 32], addr.port()), None);
    datagram(
        open(&LEASE, addr.port()).expect("unwrapped datagram"),
        expected,
    );
    addr
}

#[tokio::test]
async fn a_socket_joins_the_family_of_its_target_and_keeps_its_scope() {
    let open = |target: &str| path::Sockets::new(target.parse().unwrap(), 0).unwrap();
    for (target, reached) in [
        ("192.0.2.7:60001", "192.0.2.7:60001"),
        // An IPv4 address a server socket reports in its IPv6 form.
        ("[::ffff:192.0.2.7]:60001", "192.0.2.7:60001"),
        ("[2001:db8::1]:60001", "[2001:db8::1]:60001"),
        ("[fe80::1%3]:60001", "[fe80::1%3]:60001"),
    ] {
        let sockets = open(target);
        assert_eq!(sockets.target.to_string(), reached);
        let local = sockets.current.local_addr().unwrap();
        assert_eq!(local.is_ipv4(), sockets.target.is_ipv4());
        assert!(local.ip().is_unspecified());
    }
}

#[tokio::test(start_paused = true)]
async fn an_unpolled_task_releases_the_cpu_slot_but_keeps_its_output() {
    bounded(async {
        let pools = Pools::new(Handle::current(), 1, 1, 1);
        let a = Owner::default();
        let b = Owner::default();
        let budget = Budget::default();
        let permit = cpu::acquire(&pools, &a).await.unwrap();
        let task = cpu::start(permit, &a, Job::Open(budget.clone())).unwrap();

        // A is suspended before the driver can poll the task even once.
        let _other = cpu::acquire(&pools, &b).await.unwrap();
        a.revoke();
        // The slot can wake B before the worker guard finishes dropping.
        while a.phase() == crate::executor::Phase::Revoked {
            tokio::task::yield_now().await;
        }
        assert_eq!(a.phase(), crate::executor::Phase::WorkersExited);
        let Output::Open(Ok(surface)) = task.await.unwrap() else {
            panic!("missing screen")
        };
        drop(surface);
        assert_eq!(a.phase(), crate::executor::Phase::Reclaimed);
        assert_eq!(budget.used(), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_refresh_and_resume_in_either_order_send_one_immediate_probe() {
    enum Order {
        ResumeFirst,
        ResultFirst,
        WhilePaused,
    }
    for order in [Order::ResumeFirst, Order::ResultFirst, Order::WhilePaused] {
        bounded(async {
            let (tx, mut rx) = mpsc::channel(1);
            let (pools, socket, mut driver, client, _) = setup(Some(tx)).await;
            let local = driver.sockets.as_ref().unwrap().current.local_addr();
            assert!(local.unwrap().ip().is_loopback());
            driver
                .sockets
                .as_ref()
                .unwrap()
                .current
                .writable()
                .await
                .unwrap();
            let facts = *driver.ports.facts.borrow_and_update();
            driver.transmit(Time::default(), facts).unwrap();
            let addr = relayed(&socket, 0).await;
            advance(Duration::from_secs(10)).await;
            let now = sample(&*driver.clock);
            driver.route(now, facts).unwrap();
            let refresh = rx.try_recv().unwrap();
            driver.transmit(now, facts).unwrap();
            assert_eq!(relayed(&socket, 1).await, addr);
            assert_ne!(driver.peer.delay_ms(now), Some(0));

            // Dispatch the two ready branches explicitly, without relying
            // on select order. No first screen or round trip has arrived.
            client.control.suspend();
            if !matches!(order, Order::WhilePaused) {
                client.control.resume();
            }
            refresh.finish(true);
            if matches!(order, Order::ResumeFirst) {
                let resumed = *driver.ports.facts.borrow_and_update();
                driver.route(now, resumed).unwrap();
                assert!(driver.blocked());
            }
            let backend = driver.backend.as_mut().unwrap();
            let result = (&mut backend.pending.as_mut().unwrap().1).await;
            driver.refresh_result(result);
            if matches!(order, Order::WhilePaused) {
                tokio::select! {
                    biased;
                    _ = driver.drive(&pools) => panic!("driver exited while paused"),
                    _ = std::future::ready(()) => (),
                }
                assert_ne!(driver.peer.delay_ms(now), Some(0));
                client.control.resume();
            }
            let resumed = *driver.ports.facts.borrow_and_update();
            driver.route(now, resumed).unwrap();
            assert!(!driver.blocked(), "successful refresh still blocked");
            assert_eq!(driver.peer.delay_ms(now), Some(0));
            driver.transmit(now, resumed).unwrap();
            assert_eq!(relayed(&socket, 2).await, addr);
            driver.route(now, resumed).unwrap();
            assert_ne!(driver.peer.delay_ms(now), Some(0));
            assert_eq!(
                socket.try_recv(&mut [0; 2049]).unwrap_err().kind(),
                io::ErrorKind::WouldBlock
            );
            assert!(rx.try_recv().is_err());
        })
        .await;
    }
}

#[tokio::test(start_paused = true)]
async fn loss_rebind_and_reordered_screen_keep_one_owner_through_shutdown() {
    bounded(async {
        let (pools, socket, mut driver, mut client, budget) = setup(None).await;
        let remote = socket.local_addr().unwrap();
        client.control.view(GRID, Some(1));
        // Observe the last fragment first. Lose visibility before fragment zero.
        let facts = *driver.ports.facts.borrow();
        driver.receive(Ok((P1_1.len(), remote)), P1_1, true, sample(&*driver.clock), facts);
        client.control.view(GRID, None);
        client.control.view(GRID, Some(3));
        let scenario = async {
            let first = packet(&socket, 0).await;
            advance(Duration::from_millis(1101)).await;
            assert_eq!(packet(&socket, 1).await, first);
            client.control.path_changed();
            let next = packet(&socket, 2).await;
            assert_ne!(first.port(), next.port());
            for bytes in [P1_0, P1_0, P1_1] {
                socket.send_to(bytes, first).await.unwrap();
            }
            let Event::Paint(screen) = client.reader.next().await else {
                panic!("missing screen")
            };
            client
                .writer
                .send(Write::Keys(Zeroizing::new(vec![b'A'; 1 << 20])))
                .await
                .unwrap();
            let blocked = client.writer.send(Write::Keys(Zeroizing::new(vec![b'B'])));
            tokio::pin!(blocked);
            assert!(
                std::future::poll_fn(|cx| std::task::Poll::Ready(blocked.as_mut().poll(cx)))
                    .await
                    .is_pending()
            );
            socket.send_to(P2_0, next).await.unwrap();
            assert!(matches!(client.reader.next().await, Event::Draining));
            assert_eq!(blocked.await, Err(Error::Closed));
            // The final acknowledgment precedes both display receipts.
            assert_eq!(packet(&socket, 3).await, next);
            assert!(
                screen
                    .present(GRID, Some(3), |d| {
                        assert!(d.bytes.windows(5).any(|w| w == b"first"));
                        assert!(!d.bytes.windows(4).any(|w| w == b"]52;"));
                        assert!(d.missed.is_some());
                        assert_eq!(&*d.title.unwrap().text, "A");
                        Ok(())
                    })
                    .unwrap()
            );
            let Event::Paint(tail) = client.reader.next().await else {
                panic!("missing tail")
            };
            assert!(
                tail.present(GRID, Some(3), |d| {
                    assert!(d.bytes.windows(4).any(|w| w == b"tail"));
                    assert!(d.title.is_none());
                    Ok(())
                })
                .unwrap()
            );
            assert!(matches!(client.reader.next().await, Event::Ended(Ok(()))));
            client.control.close();
            socket.send_to(P3_0, next).await.unwrap();
            assert_eq!(packet(&socket, 4).await, next);
            advance(Duration::from_millis(1001)).await;
        };
        let (result, ()) = tokio::join!(driver.run(&pools), scenario);
        assert_eq!(result, Ok(()));
        assert_eq!(budget.used(), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn revocation_releases_a_waiting_screen_without_a_cpu_slot() {
    bounded(async {
        let (pools, socket, mut driver, mut client, budget) = setup(None).await;
        let holder = Owner::default();
        let _held = pools.acquire(Work::Cpu, &holder).await.unwrap();
        let remote = socket.local_addr().unwrap();
        for bytes in [P1_0, P1_1] {
            let facts = *driver.ports.facts.borrow();
            driver.receive(Ok((bytes.len(), remote)), bytes, true, sample(&*driver.clock), facts);
        }
        assert!(driver.assembly.is_some());
        let scenario = async {
            packet(&socket, 0).await;
            client.control.suspend();
            advance(Duration::from_secs(4)).await;
            client.control.revoke();
            assert!(matches!(client.reader.next().await, Event::Draining));
            assert!(matches!(
                client.reader.next().await,
                Event::Ended(Err(Error::Closed))
            ));
        };
        let (result, ()) = tokio::join!(driver.run(&pools), scenario);
        assert_eq!(result, Err(Error::Closed));
        assert_eq!(budget.used(), 0);
        assert_eq!(
            socket.try_recv(&mut [0; 2049]).unwrap_err().kind(),
            io::ErrorKind::WouldBlock
        );
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn wake_waits_for_the_current_refresh_and_probes_once() {
    bounded(async {
        let (tx, mut rx) = mpsc::channel(1);
        let (pools, socket, driver, mut client, budget) = setup(Some(tx)).await;
        let scenario = async {
            let addr = relayed(&socket, 0).await;
            for bytes in [P1_0, P1_1] {
                socket.send_to(bytes, addr).await.unwrap();
            }
            let Event::Paint(held) = client.reader.next().await else {
                panic!("missing paint")
            };
            client.control.suspend();
            advance(Duration::from_secs(11)).await;
            client.control.resume();
            let first = rx.recv().await.unwrap();
            assert_eq!(first.request.path, 0);
            client.control.path_changed();
            first.finish(true);
            // The first response belongs to the previous path. No probe
            // or accumulated timer traffic can escape on the old backend.
            advance(Duration::from_secs(10)).await;
            let current = rx.recv().await.unwrap();
            assert_eq!(current.request.path, 1);
            assert_eq!(
                socket.try_recv(&mut [0; 2049]).unwrap_err().kind(),
                io::ErrorKind::WouldBlock
            );
            current.finish(true);
            assert_eq!(relayed(&socket, 1).await, addr);
            client.control.close();
            client.control.revoke();
            assert!(matches!(client.reader.next().await, Event::Draining));
            assert!(matches!(client.reader.next().await, Event::Ended(Err(_))));
            held
        };
        let (result, held) = tokio::join!(driver.run(&pools), scenario);
        assert_eq!(result, Err(Error::Closed));
        assert_eq!(budget.used(), 0);
        assert!(
            held.present(GRID, None, |_| panic!("stale display"))
                .is_err()
        );
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_reserved_write_observes_drain_before_the_reader_finishes() {
    bounded(async {
        let (mut ports, mut client) = Ports::new(GRID);
        let permit = client.writer.0.reserve().await.unwrap();
        let (accepted, prior) = oneshot::channel();
        accepted.send(Ok(())).unwrap();
        ports.drain();
        assert!(matches!(client.reader.next().await, Event::Draining));
        let (reply, done) = oneshot::channel();
        permit.send(Entry {
            write: Write::Resize(Grid::INITIAL),
            reply,
        });
        assert_eq!(client.writer.wait(prior).await, Ok(()));
        assert_eq!(client.writer.wait(done).await, Err(Error::Closed));
        assert!(ports.end.is_some());
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_pause_that_is_never_reviewed_still_ends_at_the_protocol_deadline() {
    const DAY: u64 = 86_400_000;
    // No first screen, a shutdown whose base never came, and a silent day.
    for (shown, closing, limit, reason) in [
        (false, false, 15_000, Error::NoAnswer),
        (false, true, 10_000, Error::Closed),
        (true, false, DAY, Error::Closed),
    ] {
        bounded(async {
            let (pools, socket, driver, mut client, budget) = setup(None).await;
            let scenario = async {
                let from = packet(&socket, 0).await;
                let packets: &[&[u8]] = match (shown, closing) {
                    (true, _) => &[P1_0, P1_1],
                    (_, true) => &[P2_0],
                    _ => &[],
                };
                for bytes in packets {
                    socket.send_to(bytes, from).await.unwrap();
                }
                if shown {
                    let Event::Paint(first) = client.reader.next().await else {
                        panic!("missing screen")
                    };
                    assert!(first.present(GRID, None, |_| Ok(())).unwrap());
                }
                if closing {
                    assert!(matches!(client.reader.next().await, Event::Draining));
                }
                client.control.suspend();
                // Nothing touches the controls from here on.
                for _ in 0..64 {
                    tokio::task::yield_now().await;
                }
                let mut buf = [0; 2049];
                while socket.try_recv_from(&mut buf).is_ok() {}
                advance(Duration::from_millis(limit - 1)).await;
                for _ in 0..64 {
                    tokio::task::yield_now().await;
                }
                assert!(client.reader.end.try_recv().is_err(), "ended early at {limit}");
                advance(Duration::from_millis(2)).await;
                let ended = loop {
                    match client.reader.next().await {
                        Event::Draining => {}
                        Event::Paint(last) => {
                            last.present(GRID, None, |_| Ok(())).unwrap();
                        }
                        Event::Ended(result) => break result,
                    }
                };
                assert_eq!(ended, Err(reason));
                assert!(socket.try_recv_from(&mut buf).is_err(), "sent while paused");
            };
            let (result, ()) = tokio::join!(driver.run(&pools), scenario);
            assert!(result.is_err());
            assert_eq!(budget.used(), 0);
        })
        .await;
    }
}

#[tokio::test(start_paused = true)]
async fn a_withdrawn_link_never_blames_the_first_screen_deadline_unless_it_came_first() {
    for (act, late) in [
        (Control::revoke as fn(&Control), false),
        (Control::close, false),
        (Control::revoke, true),
        (Control::close, true),
    ] {
        bounded(async {
            let (pools, socket, driver, mut client, _) = setup(None).await;
            let scenario = async {
                packet(&socket, 0).await;
                if !late {
                    act(&client.control);
                }
                // The driver next runs with the deadline already behind it.
                advance(Duration::from_millis(15_001)).await;
                for _ in 0..64 {
                    tokio::task::yield_now().await;
                }
                if late {
                    act(&client.control);
                }
                assert!(matches!(client.reader.next().await, Event::Draining));
                let Event::Ended(result) = client.reader.next().await else {
                    panic!("no end")
                };
                let expected = if late { Error::NoAnswer } else { Error::Closed };
                assert_eq!(result, Err(expected));
            };
            let (result, ()) = tokio::join!(driver.run(&pools), scenario);
            assert!(result.is_err());
        })
        .await;
    }
}

#[tokio::test(start_paused = true)]
async fn a_packet_is_judged_at_the_time_it_was_read() {
    bounded(async {
        let (pools, socket, mut driver, mut client, _) = setup(None).await;
        let remote = socket.local_addr().unwrap();
        advance(Duration::from_millis(14_999)).await;
        let (now, facts) = (sample(&*driver.clock), *driver.ports.facts.borrow());
        // Withdrawn before the deadline, but handled only after it.
        client.control.revoke();
        advance(Duration::from_millis(2)).await;
        driver.receive(Ok((P1_1.len(), remote)), P1_1, true, now, facts);
        let scenario = async {
            assert!(matches!(client.reader.next().await, Event::Draining));
            let Event::Ended(result) = client.reader.next().await else {
                panic!("no end")
            };
            assert_eq!(result, Err(Error::Closed));
        };
        let (result, ()) = tokio::join!(driver.run(&pools), scenario);
        assert_eq!(result, Err(Error::Closed));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn losing_leave_after_a_delivered_end_only_stops_the_answers() {
    for (act, delivered, late) in [
        (Control::revoke as fn(&Control), true, false),
        (Control::revoke, true, true),
        (Control::suspend, true, false),
        (Control::suspend, true, true),
        (Control::revoke, false, false),
    ] {
        bounded(async {
            let (pools, socket, driver, mut client, budget) = setup(None).await;
            let expected = if delivered { Ok(()) } else { Err(Error::Closed) };
            let scenario = async {
                let from = packet(&socket, 0).await;
                for bytes in [P1_0, P1_1] {
                    socket.send_to(bytes, from).await.unwrap();
                }
                let Event::Paint(first) = client.reader.next().await else {
                    panic!("missing screen")
                };
                assert!(first.present(GRID, None, |_| Ok(())).unwrap());
                socket.send_to(P2_0, from).await.unwrap();
                assert!(matches!(client.reader.next().await, Event::Draining));
                let Event::Paint(tail) = client.reader.next().await else {
                    panic!("missing tail")
                };
                // The answer to the shutdown is out; only repeats could follow.
                socket.recv_from(&mut [0; 2049]).await.unwrap();
                if !delivered {
                    act(&client.control);
                }
                assert!(tail.present(GRID, None, |_| Ok(())).unwrap());
                let Event::Ended(result) = client.reader.next().await else {
                    panic!("no end")
                };
                assert_eq!(result, expected);
                // The driver has not run since it delivered the end.
                if delivered {
                    act(&client.control);
                }
                if late {
                    advance(Duration::from_millis(1001)).await;
                }
            };
            let (result, ()) = tokio::join!(driver.run(&pools), scenario);
            assert_eq!(result, expected, "late {late}");
            assert_eq!(budget.used(), 0);
        })
        .await;
    }
}

#[tokio::test(start_paused = true)]
async fn a_failed_silent_refresh_blocks_resume_until_the_next_success() {
    bounded(async {
        let (tx, mut rx) = mpsc::channel(1);
        let (pools, socket, driver, mut client, budget) = setup(Some(tx)).await;
        let scenario = async {
            let addr = relayed(&socket, 0).await;
            for bytes in [P1_0, P1_1] {
                socket.send_to(bytes, addr).await.unwrap();
            }
            let Event::Paint(_held) = client.reader.next().await else {
                panic!("missing paint")
            };
            advance(Duration::from_secs(10)).await;
            let first = rx.recv().await.unwrap();
            assert_eq!(relayed(&socket, 1).await, addr);
            first.finish(false);
            advance(Duration::from_secs(1)).await;
            client.control.suspend();
            advance(Duration::from_secs(1)).await;
            client.control.resume();
            // Wait for an ordered command to cross the resume boundary.
            client
                .writer
                .send(Write::Keys(Zeroizing::new(Vec::new())))
                .await
                .unwrap();
            advance(Duration::from_millis(7999)).await;
            assert!(rx.try_recv().is_err());
            advance(Duration::from_millis(1)).await;
            let second = rx.recv().await.unwrap();
            assert_eq!(second.request, Request { id: 2, path: 0 });
            assert_eq!(
                socket.try_recv(&mut [0; 2049]).unwrap_err().kind(),
                io::ErrorKind::WouldBlock
            );
            second.finish(true);
            assert_eq!(relayed(&socket, 2).await, addr);
            assert_eq!(
                socket.try_recv(&mut [0; 2049]).unwrap_err().kind(),
                io::ErrorKind::WouldBlock
            );
            client.control.close();
            client.control.revoke();
        };
        let (result, ()) = tokio::join!(biased; driver.run(&pools), scenario);
        assert_eq!(result, Err(Error::Closed));
        assert_eq!(budget.used(), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn stopping_releases_the_lease_key_while_a_final_receipt_is_held() {
    bounded(async {
        let (tx, _rx) = mpsc::channel(1);
        let (pools, socket, mut driver, mut client, budget) = setup(Some(tx)).await;
        let remote = socket.local_addr().unwrap();
        let facts = *driver.ports.facts.borrow();
        for bytes in [P1_0, P1_1] {
            driver.receive(Ok((bytes.len(), remote)), bytes, true, sample(&*driver.clock), facts);
        }
        let first = tokio::select! {
            event = client.reader.next() => event,
            _ = driver.drive(&pools) => panic!("early exit"),
        };
        let Event::Paint(held) = first else {
            panic!("missing paint")
        };
        assert!(driver.seal.is_some());
        // Revoked while the screen's receipt is out: the driver keeps
        // waiting for it, but the transport and its key go at once.
        client.control.revoke();
        let stopped = tokio::select! {
            event = client.reader.next() => event,
            _ = driver.drive(&pools) => panic!("exited before the receipt"),
        };
        assert!(matches!(stopped, Event::Draining));
        assert!(driver.view.receipt.is_some());
        assert!(driver.sockets.is_none() && driver.backend.is_none());
        assert!(
            driver.seal.is_none(),
            "the lease key outlived the transport"
        );
        assert!(held.present(GRID, None, |_| Ok(())).unwrap());
        let finish = async {
            loop {
                match client.reader.next().await {
                    Event::Paint(offer) => assert!(offer.present(GRID, None, |_| Ok(())).unwrap()),
                    Event::Draining => {}
                    Event::Ended(result) => break result,
                }
            }
        };
        let (result, ended) = tokio::join!(driver.run(&pools), finish);
        assert_eq!((result, ended), (Err(Error::Closed), Err(Error::Closed)));
        assert_eq!(budget.used(), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn the_lease_key_stays_while_the_driver_may_still_answer() {
    bounded(async {
        let (tx, _rx) = mpsc::channel(1);
        let (pools, socket, driver, mut client, budget) = setup(Some(tx)).await;
        let remote = socket.local_addr().unwrap();
        let sealed = |bytes: &[u8], from: SocketAddr| {
            local_relay::open(&LEASE, from.port(), remote.port(), bytes).is_some()
        };
        let scenario = async {
            let mut buf = [0; 2049];
            let (len, local) = socket.recv_from(&mut buf).await.unwrap();
            assert!(sealed(&buf[..len], local));
            for bytes in [P1_0, P1_1] {
                socket.send_to(bytes, local).await.unwrap();
            }
            let Event::Paint(screen) = client.reader.next().await else {
                panic!("missing paint")
            };
            // The server shuts down: writing stops, answering does not.
            socket.send_to(P2_0, local).await.unwrap();
            assert!(matches!(client.reader.next().await, Event::Draining));
            assert!(screen.present(GRID, None, |_| Ok(())).unwrap());
            loop {
                match client.reader.next().await {
                    Event::Paint(offer) => {
                        assert!(offer.present(GRID, None, |_| Ok(())).unwrap())
                    }
                    Event::Draining => {}
                    Event::Ended(result) => {
                        assert_eq!(result, Ok(()));
                        break;
                    }
                }
            }
            // Lingering after the end, a repeated shutdown is still answered
            // wrapped for the lease.
            client.control.close();
            while let Ok(len) = socket.try_recv(&mut buf) {
                assert!(sealed(&buf[..len], local));
            }
            socket.send_to(P3_0, local).await.unwrap();
            let (len, from) = socket.recv_from(&mut buf).await.unwrap();
            assert!(
                sealed(&buf[..len], from),
                "a lingering answer left unwrapped"
            );
            advance(Duration::from_millis(1001)).await;
        };
        let (result, ()) = tokio::join!(driver.run(&pools), scenario);
        assert_eq!(result, Ok(()));
        assert_eq!(budget.used(), 0);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn cpu_timeout_preserves_the_offer_and_requires_a_final_receipt() {
    for abandon in [false, true] {
        bounded(async {
            let (pools, socket, mut driver, mut client, budget) = setup(None).await;
            let remote = socket.local_addr().unwrap();
            let facts = *driver.ports.facts.borrow();
            for bytes in [P1_0, P1_1] {
                driver.receive(Ok((bytes.len(), remote)), bytes, true, sample(&*driver.clock), facts);
            }
            let first = tokio::select! {
                event = client.reader.next() => event,
                _ = driver.drive(&pools) => panic!("early exit"),
            };
            let Event::Paint(held) = first else {
                panic!("missing paint")
            };
            let holder = Owner::default();
            let permit = pools.acquire(Work::Cpu, &holder).await.unwrap();
            if abandon {
                // A stranded slot refuses immediately instead of queuing.
                holder.revoke();
            }
            driver.receive(Ok((P2_0.len(), remote)), P2_0, true, sample(&*driver.clock), facts);
            assert!(driver.assembly.is_some());
            let scenario = async {
                advance(Duration::from_millis(9999)).await;
                assert!(matches!(
                    client.reader.draining.try_recv(),
                    Err(oneshot::error::TryRecvError::Empty)
                ));
                advance(Duration::from_millis(2)).await;
                assert!(matches!(client.reader.next().await, Event::Draining));
                assert!(matches!(
                    client.reader.end.try_recv(),
                    Err(oneshot::error::TryRecvError::Empty)
                ));
                if abandon {
                    client.control.close();
                    assert!(matches!(
                        client.reader.next().await,
                        Event::Ended(Err(Error::Closed))
                    ));
                    assert!(
                        held.present(GRID, None, |_| panic!("revoked paint"))
                            .is_err()
                    );
                    drop(permit);
                    return;
                }
                drop(permit);
                assert!(
                    held.present(GRID, None, |d| {
                        assert!(d.bytes.windows(5).any(|w| w == b"first"));
                        Ok(())
                    })
                    .unwrap()
                );
                let Event::Paint(last) = client.reader.next().await else {
                    panic!("missing final paint")
                };
                assert!(matches!(
                    client.reader.end.try_recv(),
                    Err(oneshot::error::TryRecvError::Empty)
                ));
                assert!(last.present(GRID, None, |_| Ok(())).unwrap());
                assert!(matches!(
                    client.reader.next().await,
                    Event::Ended(Err(Error::Limit))
                ));
            };
            let (result, ()) = tokio::join!(biased; driver.run(&pools), scenario);
            assert_eq!(result, Err(Error::Limit));
            assert_eq!(budget.used(), 0);
        })
        .await;
    }
}

#[tokio::test(start_paused = true)]
async fn explicit_close_wakes_backpressure_and_expires_without_confirmation() {
    bounded(async {
        let (pools, socket, driver, mut client, budget) = setup(None).await;
        let scenario = async {
            packet(&socket, 0).await;
            client
                .writer
                .send(Write::Keys(Zeroizing::new(vec![1; 1 << 20])))
                .await
                .unwrap();
            let write = client.writer.send(Write::Keys(Zeroizing::new(vec![2])));
            tokio::pin!(write);
            let close = async {
                client.control.close();
                client.control.close();
            };
            let (result, ()) = tokio::join!(biased; &mut write, close);
            assert_eq!(result, Err(Error::Closed));
            packet(&socket, 1).await;
            advance(Duration::from_secs(10)).await;
        };
        let (result, ()) = tokio::join!(driver.run(&pools), scenario);
        assert_eq!(result, Err(Error::Closed));
        assert_eq!(budget.used(), 0);
    })
    .await;
}

#[test]
fn lease_keys_are_drawn_per_lease_and_never_printed() {
    let (a, b) = (
        LocalAuth::generate().unwrap(),
        LocalAuth::generate().unwrap(),
    );
    assert_ne!(a.expose(), b.expose());
    assert_ne!(a.expose(), &[0; 32]);
    assert_eq!(format!("{a:?}"), "LocalAuth(..)");
}

#[test]
fn one_refresh_per_interval_only_the_current_result_can_probe() {
    let mut r = path::Refresh::default();
    assert!(r.start(9999, 0, 0).is_none());
    let first = r.start(10000, 0, 0).unwrap();
    assert!(r.start(20001, 1, 0).is_none());
    assert!(!r.finish(first, 1, true));
    let second = r.start(20002, 1, 20000).unwrap();
    assert!(!r.finish(first, 1, true));
    assert!(r.finish(second, 1, true));
    assert!(r.start(30001, 2, 20000).is_none());
    let third = r.start(30002, 2, 20000).unwrap();
    assert!(r.finish(third, 2, true));
    assert_eq!(r.due(2, 39900), Some(49900));
    let fourth = r.start(49900, 2, 39900).unwrap();
    assert!(!r.finish(fourth, 2, false));
    assert!(r.blocks_resume(51000, 2, 50000));
    assert_eq!(r.due(2, 50000), Some(59900));
    let fifth = r.start(59900, 2, 50000).unwrap();
    assert!(r.finish(fifth, 2, true));
    assert!(!r.blocks_resume(59901, 2, 50000));
}

// Synthetic server packets with a zero test key. Group one draws "first",
// title A and a clipboard update. Group two appends "tail" and closes.
// Group three repeats shutdown with a new datagram number.
const P1_0: &[u8] = &[
    128, 0, 0, 0, 0, 0, 0, 0, 173, 211, 2, 215, 215, 111, 156, 209, 253, 69, 46, 137, 187, 180, 75,
    236, 55, 79, 235, 68, 81, 152, 35, 50, 252, 182, 108, 162, 115, 31, 81, 33, 65, 150, 160, 195,
    105, 22, 251, 183, 38, 220, 176, 197, 7, 158, 7, 132, 250, 79, 87, 185, 118, 168, 12, 168,
];
const P1_1: &[u8] = &[
    128, 0, 0, 0, 0, 0, 0, 1, 130, 42, 99, 197, 196, 110, 168, 103, 177, 35, 254, 91, 161, 9, 208,
    8, 223, 21, 22, 145, 45, 54, 83, 165, 230, 53, 220, 81, 180, 28, 207, 0, 56, 228, 41, 131, 231,
    105, 35, 31, 28, 155, 148, 192, 108, 65, 38, 98, 155, 67, 49, 244, 31, 70, 27, 180,
];
const P2_0: &[u8] = &[
    128, 0, 0, 0, 0, 0, 0, 2, 243, 56, 9, 232, 125, 8, 94, 72, 196, 139, 87, 149, 109, 249, 80, 28,
    10, 144, 101, 178, 176, 151, 42, 29, 175, 237, 1, 31, 224, 49, 25, 48, 104, 229, 25, 127, 238,
    67, 8, 119, 197, 29, 230, 87, 22, 26, 20, 174, 9, 254, 223, 47, 41, 213, 225, 83, 215, 115,
    225, 141, 254, 176,
];
const P3_0: &[u8] = &[
    128, 0, 0, 0, 0, 0, 0, 3, 72, 5, 240, 138, 130, 211, 48, 137, 17, 129, 114, 92, 172, 17, 142,
    239, 185, 250, 180, 92, 129, 184, 239, 78, 211, 90, 15, 47, 144, 238, 171, 27, 158, 138, 188,
    246, 19, 235, 23, 14, 155, 92, 26, 229, 207, 194, 201, 109, 64, 63, 142, 83,
];

#[tokio::test(start_paused = true)]
async fn a_permanent_admission_error_wakes_the_reader() {
    bounded(async {
        let (pools, _socket, driver, mut client, _) = setup(None).await;
        let scenario = async {
            assert_eq!(
                client
                    .writer
                    .send(Write::Keys(Zeroizing::new(vec![0; (1 << 20) + 1])))
                    .await,
                Err(Error::Limit)
            );
            assert!(matches!(client.reader.next().await, Event::Draining));
            assert!(matches!(
                client.reader.next().await,
                Event::Ended(Err(Error::Limit))
            ));
        };
        let (result, ()) = tokio::join!(driver.run(&pools), scenario);
        assert_eq!(result, Err(Error::Limit));
    })
    .await;
}

/// What the driver hands out with the next paint of `surface`.
async fn target(
    driver: &mut Driver,
    client: &mut Client,
    surface: &mut Option<Surface>,
    layout: Layout,
) -> Option<Target> {
    let mut screen = surface.take().unwrap();
    let paint = screen.prepare(layout, false);
    let now = sample(&*driver.clock);
    let drawn = Output::Drawn(screen, paint, layout, false);
    assert!(driver.completed(now, drawn, true).unwrap().is_none());
    *surface = driver.view.surface.take();
    let Event::Paint(offer) = client.reader.next().await else {
        panic!("missing paint")
    };
    let target = offer.target;
    client.control.view(layout, None);
    assert!(offer.present(layout, None, |_| Ok(())).unwrap());
    let mut flight = driver.view.receipt.take().unwrap();
    let receipt = (&mut flight.reply).await.unwrap();
    surface.as_mut().unwrap().confirm(receipt).unwrap();
    target
}

#[tokio::test(start_paused = true)]
async fn a_screen_brings_the_key_bytes_it_shows_and_the_control_those_taken() {
    use moke_vt::replica::Operation::{Draw, Echo, Resize};
    bounded(async {
        let (_pools, _socket, mut driver, mut client, _) = setup(None).await;
        let facts = *driver.ports.facts.borrow_and_update();
        let writable = &driver.sockets.as_ref().unwrap().current;
        writable.writable().await.unwrap();
        // The first state is the size, the next two are keys.
        driver.transmit(sample(&*driver.clock), facts).unwrap();
        for (keys, taken) in [(&b"ab"[..], 2), (b"c", 3)] {
            let (reply, done) = oneshot::channel();
            let write = Write::Keys(Zeroizing::new(keys.to_vec()));
            driver.write = Some(Entry { write, reply });
            driver.admit(sample(&*driver.clock));
            assert_eq!(
                (done.await.unwrap(), client.control.taken()),
                (Ok(()), taken)
            );
            advance(Duration::from_millis(500)).await;
            driver.transmit(sample(&*driver.clock), facts).unwrap();
        }
        // A size is no key, and what has to wait is not taken yet.
        for (write, taken) in [
            (Write::Resize(Grid { cols: 9, rows: 4 }), Some(3)),
            (
                Write::Keys(Zeroizing::new(vec![0; (1 << 20) - 3])),
                Some(1 << 20),
            ),
            (Write::Keys(Zeroizing::new(vec![0])), None),
        ] {
            let (reply, done) = oneshot::channel();
            driver.write = Some(Entry { write, reply });
            driver.admit(sample(&*driver.clock));
            assert_eq!(driver.write.is_none(), taken.is_some());
            assert_eq!(client.control.taken(), taken.unwrap_or(1 << 20));
            drop(done);
        }

        let mut surface = driver.view.surface.take();
        let shown = |echoed| {
            Some(Target {
                echoed,
                interval_ms: 250,
            })
        };
        let wide = Layout {
            cols: 90,
            epoch: 2,
            ..GRID
        };
        for (number, layout, operations, expected) in [
            (1, GRID, vec![Draw(b"$ "), Echo(1)], shown(Some(0))),
            (2, GRID, vec![Echo(2)], shown(Some(2))),
            // A title alone settles nothing, not even an impossible report.
            (3, wide, vec![Draw(b"\x1b]2;A\x07"), Echo(99)], None),
            (4, wide, vec![Resize(90, 24)], shown(None)),
        ] {
            let screen = surface.as_mut().unwrap();
            let base = number - 1;
            screen.commit(base, number, 0, None, operations).unwrap();
            let found = target(&mut driver, &mut client, &mut surface, layout).await;
            assert_eq!(found, expected, "screen {number}");
        }
        assert_eq!(
            (driver.peer.phase(), driver.peer.fault()),
            (Phase::Active, None)
        );
    })
    .await;
}

#[test]
fn only_a_missing_way_to_the_server_names_a_send_failure() {
    use io::ErrorKind::*;
    let network = Some(MoshSendFailure::NoNetwork);
    let host = Some(MoshSendFailure::HostUnreachable);
    let down = if cfg!(target_vendor = "apple") { 64 } else if cfg!(windows) { 10064 } else { 112 };
    for (error, reason) in [
        (NetworkUnreachable.into(), network),
        (NetworkDown.into(), network),
        (AddrNotAvailable.into(), network),
        (HostUnreachable.into(), host),
        (io::Error::from_raw_os_error(down), host),
        (ConnectionRefused.into(), None),
        (PermissionDenied.into(), None),
        (Other.into(), None),
    ] {
        assert_eq!(unreachable(&error), reason, "{error}");
    }
}

#[tokio::test(start_paused = true)]
async fn a_lasting_send_failure_is_told_once_and_ends_with_the_first_send() {
    use MoshSendFailure::{HostUnreachable, NoNetwork};
    use MoshStatus::{NoContact, Online};
    use std::sync::atomic::Ordering::Relaxed;
    bounded(async {
        let trace = Arc::new(Trace::default());
        let (pools, socket, driver, mut client, _) = setup(None).await;
        let driver = driver.observed(trace.clone());
        let mut health = client.control.health();
        let refuse = |kind| *trace.refuse.lock().unwrap() = kind;
        // Lets the driver work through `ms` in steps shorter than any retry.
        // Returns how many sends failed meanwhile.
        let pass = async |ms: u64| {
            let before = trace.refused.load(Relaxed);
            for _ in 0..ms / 10 {
                advance(Duration::from_millis(10)).await;
                for _ in 0..4 {
                    tokio::task::yield_now().await;
                }
            }
            trace.refused.load(Relaxed) - before
        };
        let scenario = async {
            let first = packet(&socket, 0).await;
            for bytes in [P1_0, P1_1] {
                socket.send_to(bytes, first).await.unwrap();
            }
            let Event::Paint(_held) = client.reader.next().await else {
                panic!("missing screen")
            };
            assert_eq!(health.borrow_and_update().status, Online);
            let key = || Write::Keys(Zeroizing::new(vec![b'a']));

            // A network turned off and on again: over before it is worth telling.
            refuse(Some(io::ErrorKind::NetworkUnreachable));
            client.writer.send(key()).await.unwrap();
            assert!(pass(1400).await > 1);
            refuse(None);
            pass(300).await;
            assert!(!health.has_changed().unwrap());

            refuse(Some(io::ErrorKind::NetworkUnreachable));
            client.writer.send(key()).await.unwrap();
            pass(2400).await;
            assert!(!health.has_changed().unwrap());
            pass(400).await;
            let told = *health.borrow_and_update();
            assert_eq!((told.status, told.send_failure), (Online, Some(NoNetwork)));
            assert!(pass(1000).await > 1, "no retry to stay silent about");
            assert!(!health.has_changed().unwrap());

            // By now an idle session only sends every three seconds. The
            // new network is tried, and the reason gone, without that wait.
            refuse(Some(io::ErrorKind::HostUnreachable));
            pass(12_000).await;
            let told = *health.borrow();
            assert_eq!((told.status, told.send_failure), (NoContact, Some(HostUnreachable)));
            let restored = Instant::now();
            refuse(None);
            client.control.path_changed();
            health.wait_for(|s| s.send_failure.is_none()).await.unwrap();
            assert_eq!(restored.elapsed(), Duration::ZERO);

            // A loss without a known reason has none to tell.
            refuse(Some(io::ErrorKind::Other));
            client.writer.send(key()).await.unwrap();
            assert!(pass(4000).await > 0);
            assert_eq!(health.borrow().send_failure, None);

            client.control.revoke();
            assert!(matches!(client.reader.next().await, Event::Draining));
            client.control.close();
        };
        let (_, result) = tokio::join!(scenario, driver.run(&pools));
        assert!(result.is_err());
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn the_first_datagram_of_a_larger_batch_already_ends_a_send_failure() {
    bounded(async {
        let (_pools, _socket, mut driver, _client, _) = setup(None).await;
        driver.sockets.as_ref().unwrap().current.writable().await.unwrap();
        let facts = *driver.ports.facts.borrow_and_update();
        // One more than a turn sends, after a failure long enough to be told.
        driver.failing = Some((MoshSendFailure::NoNetwork, 0));
        driver.batch = Some(Batch {
            packets: vec![vec![0; 39]; 9].into(),
            until: 2 * TELL_FAILURE,
        });
        let now = Time {
            elapsed: TELL_FAILURE,
            runnable: TELL_FAILURE,
        };
        driver.transmit(now, facts).unwrap();
        assert_eq!(driver.batch.as_ref().unwrap().packets.len(), 1);
        assert_eq!(driver.failing, None);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn health_tracks_elapsed_progress_and_resume_even_without_a_paint_receipt() {
    use MoshStatus::*;
    bounded(async {
        let (pools, socket, driver, mut client, _) = setup(None).await;
        let mut health = client.control.health();
        let scenario = async {
            let first = packet(&socket, 0).await;
            assert_eq!(health.borrow().status, Connecting);
            advance(Duration::from_millis(250)).await;
            health.wait_for(|s| s.status == Waiting).await.unwrap();
            advance(Duration::from_millis(750)).await;
            health.wait_for(|s| s.age_seconds == 1).await.unwrap();
            for bytes in [P1_0, P1_1] {
                socket.send_to(bytes, first).await.unwrap();
            }
            let Event::Paint(_held) = client.reader.next().await else {
                panic!("missing screen")
            };
            assert_eq!(health.borrow().status, Online);
            advance(Duration::from_millis(6501)).await;
            health
                .wait_for(|s| s.status == NoContact && s.age_seconds == 6)
                .await
                .unwrap();
            client.control.suspend();
            client.control.path_changed();
            advance(Duration::from_secs(2)).await;
            assert_eq!(health.borrow().resumes, 0);
            client.control.resume();
            let resumed = *health.wait_for(|s| s.resumes == 1).await.unwrap();
            assert_eq!(
                (resumed.path, resumed.status, resumed.age_seconds),
                (1, NoContact, 8)
            );
            client.control.revoke();
            assert!(matches!(client.reader.next().await, Event::Draining));
            client.control.close();
        };
        let (_, result) = tokio::join!(scenario, driver.run(&pools));
        assert!(result.is_err());
    })
    .await;
}
