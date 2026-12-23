// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One fresh server bootstrap on stdin. Only the independent loopback key
//! travels to the test relay, on a separate inherited pipe.
#![cfg(feature = "vt")]

use moke_kernel::{
    clock::{Clock, Sample},
    executor::Pools,
    udp::{Config, Driver, Event, LocalAuth, Reader, Route, Write},
};
use moke_vt::{
    Size, Terminal,
    replica::{Budget, Layout},
};
use std::{
    io::{BufRead, Read, Write as _},
    process::{Child, Command, Stdio},
    sync::{Arc, mpsc},
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

const LIMIT: Duration = Duration::from_secs(8);
const GRID: Layout = Layout {
    cols: 80,
    rows: 24,
    epoch: 1,
};

struct Timer(Instant);
impl Clock for Timer {
    fn sample(&self) -> Sample {
        let elapsed = self.0.elapsed();
        Sample {
            elapsed,
            runnable: elapsed,
        }
    }
}

struct Relay {
    child: Child,
    answers: mpsc::Receiver<u64>,
}
impl Drop for Relay {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
impl Relay {
    fn open(server: u16, auth: &LocalAuth) -> (Self, u16) {
        let (send, answers) = mpsc::sync_channel(1);
        let child =
            Command::new(std::env::var_os("MOKE_RELAY_HELPER").expect("missing relay helper"))
                .stdin(Stdio::piped())
                .stdout(Stdio::piped())
                .spawn()
                .unwrap();
        let mut relay = Self { child, answers };
        let mut output = relay.child.stdout.take().unwrap();
        std::thread::spawn(move || {
            let mut value = [0; 8];
            while output.read_exact(&mut value).is_ok() {
                if send.send(u64::from_be_bytes(value)).is_err() {
                    break;
                }
            }
        });
        let input = relay.child.stdin.as_mut().unwrap();
        input.write_all(&u64::from(server).to_be_bytes()).unwrap();
        input.write_all(auth.expose()).unwrap();
        let port = relay
            .answers
            .recv_timeout(LIMIT)
            .unwrap()
            .try_into()
            .unwrap();
        (relay, port)
    }

    fn exchange(&mut self, command: u64) -> u64 {
        self.child
            .stdin
            .as_mut()
            .unwrap()
            .write_all(&command.to_be_bytes())
            .unwrap();
        self.answers.recv_timeout(LIMIT).expect("relay response")
    }
}

/// `covered` follows the key bytes that the screens show the effect of.
async fn draw(reader: &mut Reader, screen: &mut Terminal, covered: &mut u64, marker: Option<&str>) {
    loop {
        match reader.next().await {
            Event::Paint(offer) => {
                if let Some(target) = offer.target {
                    let keys = target.echoed.expect("an impossible echo report");
                    assert!(*covered <= keys && [0, 6, 13].contains(&keys));
                    *covered = keys;
                }
                assert!(
                    offer
                        .present(GRID, None, |d| screen.feed(&d.bytes).map(|_| ()))
                        .unwrap()
                );
                if let Some(text) = marker
                    && !screen.search(screen.version(), text).unwrap().is_empty()
                {
                    return;
                }
            }
            Event::Draining if marker.is_none() => {}
            Event::Ended(Ok(())) if marker.is_none() => return,
            _ => panic!("unexpected relay session end"),
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
#[ignore = "requires the isolated server and relay helper"]
async fn rust_client_round_trips_through_go_relay() {
    let (send, server) = mpsc::sync_channel(1);
    std::thread::spawn(move || {
        let mut pipe = std::io::stdin().lock().take(256);
        for _ in 0..2 {
            let mut line = Zeroizing::new(String::with_capacity(256));
            if pipe.read_line(&mut line).is_err()
                || !line.ends_with('\n')
                || send.send(line).is_err()
            {
                break;
            }
        }
    });
    let line = server.recv_timeout(LIMIT).unwrap();
    let mut words = line.split_whitespace();
    assert!(words.next() == Some("MOSH") && words.next() == Some("CONNECT"));
    let remote = words.next().unwrap().parse().unwrap();
    let key = Zeroizing::new(words.next().unwrap().as_bytes().to_vec());
    assert!(words.next().is_none());
    drop(line);

    let auth = LocalAuth::generate().unwrap();
    let (mut relay, port) = Relay::open(remote, &auth);
    let (refresh, mut requests) = tokio::sync::mpsc::channel(1);
    let config = Config {
        route: Route::Relay {
            port,
            auth,
            refresh,
        },
        layout: GRID,
        key,
        clock: Arc::new(Timer(Instant::now())),
        budget: Budget::default(),
    };
    let pools = Pools::new(tokio::runtime::Handle::current(), 1, 1, 1);
    let (driver, mut client) = Driver::open(config, &pools).await.unwrap();
    let running = tokio::spawn(async move { driver.run(&pools).await });
    let mut screen = Terminal::new(
        Size {
            cols: 80,
            rows: 24,
            cell_width: 8,
            cell_height: 16,
        },
        200,
    )
    .unwrap();
    let mut covered = 0;
    tokio::time::timeout(Duration::from_secs(35), async {
        draw(&mut client.reader, &mut screen, &mut covered, Some("READY")).await;
        assert_eq!(relay.exchange(1), 1);
        client
            .writer
            .send(Write::Keys(Zeroizing::new(b"apply\r".to_vec())))
            .await
            .unwrap();
        assert_eq!(client.control.taken(), 6);
        // The command has run on the original association, yet its output
        // and acknowledgment cannot return until the driver asks to refresh.
        let pid = server
            .recv_timeout(LIMIT)
            .unwrap()
            .trim()
            .parse::<u32>()
            .unwrap();
        assert_eq!(relay.exchange(2), 2);
        client.control.path_changed();
        let refresh = requests.recv().await.unwrap();
        let asked = moke_kernel::udp::Request {
            id: 1,
            path: 1,
            needed: true,
        };
        assert_eq!(refresh.request, asked);
        let backend = relay.exchange(refresh.request.id);
        assert_eq!(backend, 2);
        refresh.finish(true);
        while covered != 6 {
            draw(
                &mut client.reader,
                &mut screen,
                &mut covered,
                Some(&format!("APPLIED-{pid}")),
            )
            .await;
        }
        client
            .writer
            .send(Write::Keys(Zeroizing::new(b"finish\r".to_vec())))
            .await
            .unwrap();
        assert_eq!(client.control.taken(), 13);
        draw(&mut client.reader, &mut screen, &mut covered, None).await;
        assert_eq!(
            screen
                .search(screen.version(), &format!("DONE-{pid}-1-end"))
                .unwrap()
                .len(),
            1
        );
        running.await.unwrap().unwrap();
        assert!(requests.recv().await.is_none());
        assert_eq!(relay.exchange(3), 3);
    })
    .await
    .unwrap();
    assert!(relay.child.wait().unwrap().success());
    println!("relay path: one bootstrap, silent backend 1, backend 2, one input, released");
}
