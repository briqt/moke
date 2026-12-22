// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A fresh test server prints its bootstrap on a private pipe and writes
//! a marker before waiting for input. Never persist the bootstrap or packets.

use moke_mosh::{
    Change, Grid, Input, Peer, Phase, Receipt, SendResult, Time, Transport, Visibility,
};
use std::io::{BufRead, Read};
use std::net::{Ipv4Addr, UdpSocket};
use std::time::{Duration, Instant};
use zeroize::Zeroizing;

#[test]
#[ignore = "requires a fresh, isolated test server on loopback"]
fn server_vectors() {
    let (tx, rx) = std::sync::mpsc::sync_channel(1);
    std::thread::spawn(move || {
        let mut line = Zeroizing::new(String::new());
        let mut pipe = std::io::stdin().lock().take(129);
        if pipe.read_line(&mut line).is_ok() && line.len() <= 128 && line.ends_with('\n') {
            let _ = tx.send(line);
        }
    });
    let line = rx
        .recv_timeout(Duration::from_secs(5))
        .expect("missing bounded bootstrap");
    let mut words = line.split_whitespace();
    assert!(words.next() == Some("MOSH") && words.next() == Some("CONNECT"));
    let port: u16 = words.next().unwrap().parse().unwrap();
    let key = Zeroizing::new(words.next().unwrap().as_bytes().to_vec());
    drop(line);
    let link = Transport::new(key, Time::default()).unwrap();
    let grid = Grid { cols: 91, rows: 32 };
    let mut peer = Peer::new(link, grid, Time::default()).unwrap();
    let socket = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    socket.connect((Ipv4Addr::LOCALHOST, port)).unwrap();
    let start = Instant::now();
    let now = || {
        let ms = start.elapsed().as_millis() as u64;
        Time {
            runnable: ms,
            elapsed: ms,
        }
    };
    peer.input(now(), Input::Keys(b"first\r")).unwrap();
    let mut attempts = 0;
    let mut second = false;
    let mut ordered = false;
    let mut marker = false;
    let mut sized = false;
    let mut received = 0;
    let mut covered = 0;
    let mut packet = [0u8; 2049];
    loop {
        let time = now();
        assert!(time.elapsed < 8000, "server did not acknowledge the vector");
        if let Some(batch) = peer.poll(time, &[]).unwrap() {
            // Drop the first batch after local success. Probe before reading
            // a reply to the retry, so the same prefix reaches the server twice.
            attempts += 1;
            if attempts > 1 {
                for data in batch {
                    socket.send(&data).unwrap();
                }
            }
            peer.sent(now(), SendResult::Sent);
            if attempts == 1 {
                continue;
            }
            if attempts == 2 {
                peer.path_changed(now());
                continue;
            }
        }
        if peer.phase() == Phase::Finished {
            break;
        }
        let wait = peer.delay_ms(now()).unwrap().clamp(1, 500);
        socket
            .set_read_timeout(Some(Duration::from_millis(wait)))
            .unwrap();
        let n = match socket.recv(&mut packet) {
            Err(e)
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) =>
            {
                continue;
            }
            r => r.unwrap(),
        };
        received += 1;
        let mut report = None;
        peer.receive(now(), true, Visibility(None), &packet[..n], |u| {
            for change in u.changes {
                match change {
                    Change::Draw(data) => {
                        marker |= data.windows(8).any(|s| s == b"screenOK");
                        ordered |= data.windows(7).any(|s| s == b"inputOK");
                    }
                    Change::Resize(size) => sized |= *size == grid,
                    Change::Echo(number) if u.publish => report = Some(*number),
                    Change::Echo(_) => {}
                }
            }
            Receipt::Stored
        })
        .unwrap();
        peer.receive(now(), true, Visibility(None), &packet[..n], |_| {
            panic!("duplicate delivery")
        })
        .unwrap();
        // Whole lines only, although the first one went out twice and a
        // probe with a number of its own came in between.
        if let Some(number) = report {
            let keys = peer.echoed(number).expect("an impossible echo report");
            assert!(covered <= keys && [0, 6, 13].contains(&keys));
            covered = keys;
        }
        if marker && sized && !second {
            peer.input(now(), Input::Keys(b"second\r")).unwrap();
            second = true;
        }
        if ordered && covered == 13 {
            peer.close(now());
        }
    }
    assert!(marker && sized && ordered && received >= 3);
}
