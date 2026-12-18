// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::runtime::block_on;
use russh_sftp::protocol::Packet;
use tokio::io::{AsyncReadExt, AsyncWriteExt, DuplexStream, duplex};

// A scripted peer can reply out of order and withhold replies, neither of which
// can be made deterministic using the filesystem of a live server.
async fn request(peer: &mut DuplexStream) -> Packet {
    let mut bytes = vec![0; peer.read_u32().await.unwrap() as usize];
    peer.read_exact(&mut bytes).await.unwrap();
    Packet::try_from(&mut bytes.into()).unwrap()
}

async fn fixture() -> (SftpClient, SftpFile, DuplexStream) {
    fixture_with_limits(false, 4).await
}

async fn fixture_with_limits(posix: bool, limit: u64) -> (SftpClient, SftpFile, DuplexStream) {
    let (stream, mut peer) = duplex(128 * 1024);
    let (stream, transport) = SftpTransport::new(stream);
    let raw = RawSftpSession::new(stream);
    raw.set_timeout(2);
    let (version, ()) = tokio::join!(raw.init(), async {
        assert!(matches!(request(&mut peer).await, Packet::Init(_)));
        peer.write_all(&[0, 0, 0, 5, 2, 0, 0, 0, 3]).await.unwrap();
    });
    assert_eq!(version.unwrap().version, VERSION);
    let state = Arc::new(State::new(
        SshExecutor::new(tokio::runtime::Handle::current()),
        raw,
        transport,
        (Stop::new(), Stop::new()),
        Limits {
            read_len: Some(4),
            write_len: Some(limit),
            ..Default::default()
        },
        posix,
        1,
    ));
    let file = SftpFile {
        state: state.clone(),
        handle: Mutex::new(Some(vec![1].into())),
    };
    (SftpClient(state), file, peer)
}

#[test]
fn attributes_do_not_fill_missing_values() {
    let missing = SftpAttrs::from(FileAttributes::empty());
    assert_eq!(
        missing,
        SftpAttrs {
            size: None,
            mtime: None,
            uid: None,
            gid: None,
            mode: None
        }
    );
    let root = SftpAttrs::from(FileAttributes {
        uid: Some(0),
        gid: Some(0),
        permissions: Some(0o100600),
        ..FileAttributes::empty()
    });
    assert_eq!(root.uid, Some(0));
    assert_eq!(root.gid, Some(0));
    assert_eq!(root.mode, Some(0o100600));
    assert!(
        single_name(Name {
            id: 1,
            files: vec![russh_sftp::protocol::File::dummy(vec![0xff])]
        })
        .is_err()
    );
}

#[test]
fn request_sizes_obey_all_limits() {
    assert_eq!(block_size(None, None, 21).unwrap(), BLOCK);
    assert_eq!(block_size(Some(8192), Some(8192), 25).unwrap(), 8167);
    assert_eq!(block_size(Some(2048), Some(8192), 9).unwrap(), 2048);
    assert!(block_size(None, Some(9), 9).is_err());
    assert!(check_range(0, MAX_BATCH + 1).is_err());
    assert!(check_range(u64::MAX, 1).is_err());
}

#[test]
fn out_of_order_acks_cannot_hide_a_failed_middle_write() {
    block_on(async {
        let (_client, file, mut peer) = fixture().await;
        let (result, ()) = tokio::join!(file.write_at(123, b"aaaabbbbcccc"), async {
            let mut ids = Vec::new();
            for offset in [123, 127, 131] {
                let Packet::Write(packet) = request(&mut peer).await else {
                    panic!()
                };
                assert_eq!(packet.offset, offset);
                ids.push(packet.id);
            }
            for index in [2, 1, 0] {
                peer.write_u32(17).await.unwrap();
                peer.write_u8(101).await.unwrap(); // STATUS
                peer.write_u32(ids[index]).await.unwrap();
                peer.write_u32(if index == 1 { 3 } else { 0 })
                    .await
                    .unwrap();
                peer.write_u64(0).await.unwrap(); // empty message and language
            }
        });
        assert_eq!(result, Err(SshError::Sftp { status: 3 }));
    });
}

#[test]
fn short_read_never_joins_noncontiguous_blocks() {
    block_on(async {
        let (_client, file, mut peer) = fixture().await;
        let (result, ()) = tokio::join!(file.read_at(16, 12), async {
            let mut reads = Vec::new();
            for offset in [16, 20, 24] {
                let Packet::Read(packet) = request(&mut peer).await else {
                    panic!()
                };
                assert_eq!(packet.len, 4);
                assert_eq!(packet.offset, offset);
                reads.push(packet);
            }
            reads.sort_by_key(|r| std::cmp::Reverse(r.offset));
            for r in reads {
                let data: &[u8] = match r.offset {
                    16 => b"abcd",
                    20 => b"ef",
                    24 => b"ijkl",
                    _ => panic!(),
                };
                peer.write_u32(9 + data.len() as u32).await.unwrap();
                peer.write_u8(103).await.unwrap(); // DATA
                peer.write_u32(r.id).await.unwrap();
                peer.write_u32(data.len() as u32).await.unwrap();
                peer.write_all(data).await.unwrap();
            }
        });
        assert_eq!(result.unwrap(), b"abcdef");
    });
}

#[test]
fn abort_wakes_an_unacknowledged_write() {
    block_on(async {
        let (client, file, mut peer) = fixture().await;
        let (result, ()) = tokio::join!(file.write_at(0, b"data"), async {
            assert!(matches!(request(&mut peer).await, Packet::Write(_)));
            client.abort();
        });
        assert_eq!(result, Err(SshError::Cancelled));
        assert_eq!(file.stat().await, Err(SshError::Cancelled));
    });
}

async fn reply_data(peer: &mut DuplexStream, id: u32, bytes: &[u8]) {
    peer.write_u32(9 + bytes.len() as u32).await.unwrap();
    peer.write_u8(103).await.unwrap(); // DATA
    peer.write_u32(id).await.unwrap();
    peer.write_u32(bytes.len() as u32).await.unwrap();
    peer.write_all(bytes).await.unwrap();
}

#[test]
fn empty_data_is_eof_for_single_and_pipelined_reads() {
    block_on(async {
        let (_client, file, mut peer) = fixture().await;
        for size in [4, 8] {
            let (result, ()) = tokio::join!(file.read_at(0, size), async {
                let Packet::Read(packet) = request(&mut peer).await else {
                    panic!()
                };
                reply_data(&mut peer, packet.id, &[]).await;
            });
            assert!(result.unwrap().is_empty());
        }
    });
}

#[test]
fn slow_out_of_order_replies_refresh_the_idle_timeout() {
    block_on(async {
        // The first request in each direction waits over 1.5 s, while the
        // one-second idle timeout is refreshed by the other responses.
        let read = async {
            let (_client, file, mut peer) = fixture().await;
            let (result, ()) = tokio::join!(file.read_at(0, 64), async {
                let mut reads = Vec::new();
                for _ in 0..16 {
                    let Packet::Read(packet) = request(&mut peer).await else {
                        panic!()
                    };
                    reads.push(packet);
                }
                for packet in reads.into_iter().rev() {
                    tokio::time::sleep(Duration::from_millis(100)).await;
                    reply_data(&mut peer, packet.id, &[packet.offset as u8; 4]).await;
                }
            });
            let expected: Vec<_> = (0..16).flat_map(|i| [i * 4u8; 4]).collect();
            assert_eq!(result.unwrap(), expected);
        };
        let write = async {
            let (_client, file, mut peer) = fixture().await;
            let (result, ()) = tokio::join!(file.write_at(0, &[1; 64]), async {
                let mut ids = Vec::new();
                for _ in 0..16 {
                    let Packet::Write(packet) = request(&mut peer).await else {
                        panic!()
                    };
                    ids.push(packet.id);
                }
                for id in ids.into_iter().rev() {
                    tokio::time::sleep(Duration::from_millis(100)).await;
                    peer.write_u32(17).await.unwrap();
                    peer.write_u8(101).await.unwrap();
                    peer.write_u32(id).await.unwrap();
                    peer.write_u32(0).await.unwrap();
                    peer.write_u64(0).await.unwrap();
                }
            });
            result.unwrap();
        };
        timeout(Duration::from_secs(5), async { tokio::join!(read, write) })
            .await
            .unwrap();
    });
}

#[test]
fn missing_reply_and_idle_metadata_each_time_out() {
    block_on(async {
        let (_client, file, mut peer) = fixture().await;
        let (other, _handle, _peer) = fixture().await;
        let (read, stat, ()) = timeout(Duration::from_secs(3), async {
            tokio::join!(file.read_at(0, 8), other.stat("entry"), async {
                assert!(matches!(request(&mut peer).await, Packet::Read(_)));
                let Packet::Read(packet) = request(&mut peer).await else {
                    panic!()
                };
                reply_data(&mut peer, packet.id, b"next").await;
            })
        })
        .await
        .unwrap();
        let expected = SshError::Io {
            kind: crate::IoKind::Timeout,
        };
        assert_eq!(read.unwrap_err(), expected);
        assert_eq!(stat.unwrap_err(), expected);
    });
}

async fn status(peer: &mut DuplexStream, id: u32, code: u32) {
    peer.write_u32(17).await.unwrap();
    peer.write_u8(101).await.unwrap();
    peer.write_u32(id).await.unwrap();
    peer.write_u32(code).await.unwrap();
    peer.write_u64(0).await.unwrap();
}

#[test]
fn permissions_are_sent_on_the_handle_and_verified_even_for_zero() {
    block_on(async {
        for (requested, reply, actual) in [(0, 0, 0), (0o1640, 0, 0o1640), (0, 3, 0), (0, 0, 0o600)]
        {
            let (_client, file, mut peer) = fixture().await;
            let (result, ()) = tokio::join!(file.sync_permissions(requested), async {
                let Packet::FSetStat(set) = request(&mut peer).await else {
                    panic!()
                };
                assert_eq!(set.handle.as_bytes(), &[1]);
                assert_eq!(set.attrs.permissions, Some(requested));
                assert_eq!(set.attrs.size, None);
                assert_eq!(set.attrs.uid, None);
                assert_eq!(set.attrs.mtime, None);
                status(&mut peer, set.id, reply).await;
                if reply == 0 {
                    let Packet::Fstat(get) = request(&mut peer).await else {
                        panic!()
                    };
                    assert_eq!(get.handle.as_bytes(), &[1]);
                    peer.write_u32(13).await.unwrap();
                    peer.write_u8(105).await.unwrap(); // ATTRS
                    peer.write_u32(get.id).await.unwrap();
                    peer.write_u32(4).await.unwrap();
                    peer.write_u32(0o100000 | actual).await.unwrap();
                }
            });
            assert_eq!(result.is_ok(), reply == 0 && actual == requested);
            if reply == 3 {
                assert_eq!(result, Err(SshError::Sftp { status: 3 }));
            }
        }
    });
}

mod saves;

#[test]
fn transfer_samples_fill_short_reads_at_the_requested_offset_only() {
    block_on(async {
        let (_client, file, mut peer) = fixture_with_limits(true, BLOCK as u64).await;
        for pos in [7, 65536, 65537, 2_147_483_651u64] {
            let size = pos.min(65536);
            let sample = vec![42; size as usize];
            let (matched, ()) = tokio::join!(file.matches_tail(pos, &sample), async {
                let mut cursor = pos - size;
                while cursor < pos {
                    let Packet::Read(read) = request(&mut peer).await else {
                        panic!()
                    };
                    assert_eq!(read.offset, cursor);
                    assert!(cursor + read.len as u64 <= pos);
                    let count = read.len.min(9973) as usize;
                    reply_data(&mut peer, read.id, &sample[..count]).await;
                    cursor += count as u64;
                }
            });
            assert!(matched.unwrap());
        }
    });
}
