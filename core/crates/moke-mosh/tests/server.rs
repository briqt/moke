// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! An ephemeral test server prints its bootstrap on a private pipe. Replay
//! the received vector in memory only. Never persist the bootstrap or packets.

use moke_mosh::{Instruction, Time, Transport, Visibility};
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
    let mut link = Transport::new(key, Time::default()).unwrap();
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
    let deadline = start + Duration::from_secs(8);
    let mut ack = 0;
    let mut marker = false;
    let mut ending = false;
    let mut packet = [0u8; 2049];
    loop {
        assert!(
            Instant::now() < deadline,
            "server did not acknowledge the vector"
        );
        let request = if ending {
            Instruction {
                old: 1,
                new: u64::MAX,
                ack,
                discard: 1,
                diff: vec![],
            }
        } else {
            Instruction {
                old: 0,
                new: 1,
                ack,
                discard: 0,
                diff: vec![10, 6, 26, 4, 40, 80, 48, 24],
            }
        };
        for data in link.seal(now(), &request, &[]).unwrap() {
            socket.send(&data).unwrap();
        }
        socket
            .set_read_timeout(Some(Duration::from_millis(300)))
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
        let receive = |link: &mut Transport| {
            link.receive(now(), true, Visibility(None), &packet[..n])
                .unwrap()
        };
        let Some(reply) = receive(&mut link) else {
            continue;
        };
        assert!(receive(&mut link).is_none());
        let r = reply.instruction;
        assert!(r.old == 0 || r.old <= ack);
        ack = ack.max(r.new);
        marker |= r.diff.windows(8).any(|s| s == b"screenOK");
        if ending && r.ack == u64::MAX {
            break;
        }
        ending |= marker && r.ack == 1;
    }
    assert!(marker);
}
