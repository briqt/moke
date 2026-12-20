// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A fresh test server prints its bootstrap on a private pipe and writes
//! a marker before waiting for input. Never persist the bootstrap or packets.

use moke_mosh::{Change, Grid, Peer, Phase, Receipt, SendResult, Time, Transport, Visibility};
use std::net::{Ipv4Addr, UdpSocket};
use std::time::{Duration, Instant};
use zeroize::Zeroizing;

#[test]
#[ignore = "requires a fresh, isolated test server on loopback"]
fn server_vectors() {
    let mut line = Zeroizing::new(String::new());
    std::io::stdin().read_line(&mut line).unwrap();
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
    let mut marker = false;
    let mut sized = false;
    let mut received = 0;
    let mut packet = [0u8; 2049];
    loop {
        let time = now();
        assert!(time.elapsed < 8000, "server did not acknowledge the vector");
        if let Some(batch) = peer.poll(time, &[]).unwrap() {
            for data in batch {
                socket.send(&data).unwrap();
            }
            peer.sent(now(), SendResult::Sent);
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
        peer.receive(now(), true, Visibility(None), &packet[..n], |u| {
            for change in u.changes {
                match change {
                    Change::Draw(data) => marker |= data.windows(8).any(|s| s == b"screenOK"),
                    Change::Resize(size) => sized |= *size == grid,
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
        if marker && sized {
            peer.close(now());
        }
    }
    assert!(marker && sized && received >= 2);
}
