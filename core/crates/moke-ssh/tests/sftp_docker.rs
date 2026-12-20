// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Requires a disposable server with a writable home directory and the SFTP subsystem.
//! Set MOKE_SSH_IT, MOKE_SSH_IT_USER and MOKE_SSH_IT_PASS as for the SSH tests.

mod common;
use common::block_on;
use moke_ssh::DialTicket;
use moke_ssh::hooks::{AsyncHooks, GatewayLease, Hook};

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime};

use moke_ssh::UploadCheckpoint;
use moke_ssh::{
    ConnectOptions, Credential, ExecOutcome, Hop, HostKeyInfo, HostKeyVerdict, SftpClient,
    SshConnect, SshError, SshSession, Target,
};

const READ: u32 = 1;
const WRITE: u32 = 2;
const EXCLUSIVE: u32 = WRITE | 8 | 32;

struct Fixture;

impl AsyncHooks for Fixture {
    fn before_dial(&self, _: Hop) -> Hook<()> {
        Box::pin(async { Ok(()) })
    }
    fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
        Box::pin(async { Ok(None) })
    }
    fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
        unreachable!()
    }
    fn verify_host_key(&self, _: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
        Box::pin(async { Ok(HostKeyVerdict::Trust) })
    }
    fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        Box::pin(async {
            Ok(Credential::Password(
                std::env::var("MOKE_SSH_IT_PASS").unwrap(),
            ))
        })
    }
    fn auth_banner(&self, _: Hop, _: String) -> Hook<()> {
        Box::pin(async { Ok(()) })
    }
}

async fn connect() -> (SshSession, SftpClient) {
    let addr = std::env::var("MOKE_SSH_IT").unwrap();
    connect_at(&addr).await
}

async fn connect_at(addr: &str) -> (SshSession, SftpClient) {
    let (host, port) = addr.rsplit_once(':').unwrap();
    let target = Target {
        host: host.trim_matches(['[', ']']).into(),
        port: port.parse().unwrap(),
        user: std::env::var("MOKE_SSH_IT_USER").unwrap(),
    };
    let session =
        SshConnect::with_provider(target, None, ConnectOptions::default(), Arc::new(Fixture))
            .connect(common::executor())
            .await
            .unwrap();
    let client = session.open_sftp().await.unwrap();
    (session, client)
}

fn unique_name() -> String {
    static NEXT: AtomicU64 = AtomicU64::new(0);
    format!(
        "file-test-{}-{}-{}",
        std::process::id(),
        SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .unwrap()
            .as_nanos(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    )
}

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn exclusive_creation_metadata_links_and_atomic_replacement() {
    block_on(async {
        let (session, client) = connect().await;
        let dir = unique_name();
        let old = format!("{dir}/old");
        let new = format!("{dir}/new");
        let link = format!("{dir}/link");
        client.mkdir(&dir, Some(0o700)).await.unwrap();
        let attrs = client.lstat(&dir).await.unwrap();
        assert_eq!(attrs.mode, Some(0o40700));
        assert!(attrs.uid.is_some() && attrs.gid.is_some());
        let file = client.open(&old, EXCLUSIVE, Some(0o600)).await.unwrap();
        let created = file.stat().await.unwrap();
        assert_eq!(created.mode, Some(0o100600));
        assert_eq!(created.uid, attrs.uid);
        assert!(matches!(
            client.open(&old, EXCLUSIVE, None).await,
            Err(SshError::Sftp { status: 4 })
        ));
        file.write_at(0, b"original").await.unwrap();
        file.close().await.unwrap();
        file.close().await.unwrap();
        let replacement = client.open(&new, EXCLUSIVE, None).await.unwrap();
        replacement.write_at(0, b"replacement").await.unwrap();
        replacement.set_len(7).await.unwrap();
        replacement.close().await.unwrap();
        client.chmod(&new, 0o600).await.unwrap();
        assert!(matches!(
            client.rename(&new, &old, false).await,
            Err(SshError::Sftp { .. })
        ));
        assert_eq!(client.stat(&old).await.unwrap().size, Some(8));
        client.rename(&new, &old, true).await.unwrap();
        assert_eq!(
            client.stat(&new).await.unwrap_err(),
            SshError::Sftp { status: 2 }
        );
        assert_eq!(client.stat(&old).await.unwrap().mode, Some(0o100600));

        let command = session.open_exec().await.unwrap();
        assert!(matches!(
            command
                .run(&format!("ln -s old {link}"), Duration::from_secs(5), false)
                .await
                .unwrap(),
            ExecOutcome::Closed {
                exit_status: Some(0),
                ..
            }
        ));
        let entries = client.list(&dir).await.unwrap();
        let entry = entries.iter().find(|entry| entry.name == "link").unwrap();
        assert_eq!(entry.attrs.mode.unwrap() & 0o170000, 0o120000);
        assert_eq!(client.lstat(&link).await.unwrap().mode, entry.attrs.mode);
        assert_eq!(client.stat(&link).await.unwrap().size, Some(7));
        assert_eq!(client.readlink(&link).await.unwrap(), "old");
        assert_eq!(
            client.canonicalize(&link).await.unwrap(),
            client.canonicalize(&old).await.unwrap()
        );
        let read = client.open(&link, READ, None).await.unwrap();
        assert_eq!(read.read_at(0, 16).await.unwrap(), b"replace");
        read.close().await.unwrap();
        client.remove(&link).await.unwrap();
        client.remove(&old).await.unwrap();
        client.rmdir(&dir).await.unwrap();
        client.close();
        assert!(session.alive());
    });
}

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn explicit_offsets_and_resume_after_abort() {
    block_on(async {
        let (session, client) = connect().await;
        let path = unique_name();
        let data: Vec<u8> = (0..1_300_000).map(|i| (i % 251) as u8).collect();
        let part = 524_295;
        let file = client.open(&path, EXCLUSIVE, None).await.unwrap();
        file.write_at(0, &data[..part]).await.unwrap();
        file.close().await.unwrap();
        let file = client.open(&path, WRITE, None).await.unwrap();
        assert_eq!(file.stat().await.unwrap().size, Some(part as u64));
        file.write_at(part as u64, &data[part..]).await.unwrap();
        file.close().await.unwrap();

        let file = client.open(&path, READ, None).await.unwrap();
        let mut downloaded = file.read_at(0, part as u32).await.unwrap();
        assert_eq!(downloaded, data[..part]);
        // Abort must return with the file still open. Keep the client alive through the read.
        let abort = tokio::task::spawn_blocking(move || {
            client.abort();
            client
        });
        let _client = tokio::time::timeout(Duration::from_secs(5), abort)
            .await
            .unwrap()
            .unwrap();
        assert!(!session.alive());
        assert_eq!(
            file.read_at(part as u64, 1024).await.unwrap_err(),
            SshError::Cancelled
        );

        let (_session, client) = connect().await;
        let file = client.open(&path, READ, None).await.unwrap();
        let tail = file
            .read_at(downloaded.len() as u64, 1_048_576)
            .await
            .unwrap();
        downloaded.extend_from_slice(&tail);
        assert_eq!(downloaded, data);
        assert!(
            file.read_at(data.len() as u64, 524_288)
                .await
                .unwrap()
                .is_empty()
        );
        file.close().await.unwrap();
        client.remove(&path).await.unwrap();
    });
}

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn interrupted_write_recovers_only_from_the_confirmed_boundary() {
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::{TcpListener, TcpStream};
    use tokio::time::{sleep, timeout};

    block_on(async {
        // Throttle the upload only after the first checkpoint. Observe actual
        // file length on a separate connection, independent of wire framing.
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap().to_string();
        let throttle = Arc::new(AtomicBool::new(false));
        let slow = throttle.clone();
        let relay = tokio::spawn(async move {
            let (mut client, _) = listener.accept().await.unwrap();
            let mut server = TcpStream::connect(std::env::var("MOKE_SSH_IT").unwrap())
                .await
                .unwrap();
            let (mut from_client, mut to_client) = client.split();
            let (mut from_server, mut to_server) = server.split();
            let upload = async {
                let mut buf = [0; 8192];
                while let Ok(n @ 1..) = from_client.read(&mut buf).await {
                    if slow.load(Ordering::Acquire) {
                        sleep(Duration::from_millis(20)).await;
                    }
                    if to_server.write_all(&buf[..n]).await.is_err() {
                        break;
                    }
                }
            };
            tokio::select! {
                _ = upload => {}
                _ = tokio::io::copy(&mut from_server, &mut to_client) => {}
            }
        });
        let (session, client) = connect_at(&address).await;
        let (_observer, observer) = connect().await;
        let path = unique_name();
        let checkpoint = 65_543;
        let data: Vec<u8> = (0..checkpoint + 524_288).map(|i| (i % 251) as u8).collect();
        let file = client.open(&path, EXCLUSIVE, None).await.unwrap();
        file.write_at(0, &data[..checkpoint]).await.unwrap();
        let done = checkpoint as u64;
        let batch = UploadCheckpoint::default();
        throttle.store(true, Ordering::Release);
        let (write, partial) = timeout(Duration::from_secs(8), async {
            tokio::join!(
                batch.write(&file, &path, done, data[checkpoint..].to_vec()),
                async {
                    loop {
                        let size = observer.stat(&path).await.unwrap().size.unwrap();
                        if size > done {
                            assert!(size < data.len() as u64);
                            client.abort();
                            return size;
                        }
                        sleep(Duration::from_millis(5)).await;
                    }
                }
            )
        })
        .await
        .unwrap();
        assert_eq!(write, Err(SshError::Cancelled));
        assert!(!session.alive());
        relay.abort();
        let _ = relay.await;

        let (_resumed, resumed) = connect().await;
        let attrs = resumed.lstat(&path).await.unwrap();
        let size = attrs.size.unwrap();
        assert!((partial..data.len() as u64).contains(&size));
        let sample = &data[checkpoint - 65536..checkpoint];
        let mut different = sample.to_vec();
        different[0] ^= 1;
        let total = Some(data.len() as u64);
        for (tail, proof) in [
            (different.as_slice(), &batch),
            (sample, &UploadCheckpoint::default()),
        ] {
            assert!(
                resumed
                    .open_upload_checked(&path, Some(&attrs), done, total, tail, proof)
                    .await
                    .unwrap()
                    .is_none()
            );
        }
        let alter = resumed.open(&path, WRITE, None).await.unwrap();
        alter.write_at(done, &[!data[checkpoint]]).await.unwrap();
        let changed = alter.stat().await.unwrap();
        assert!(
            resumed
                .open_upload_checked(&path, Some(&changed), done, total, sample, &batch)
                .await
                .unwrap()
                .is_none()
        );
        assert_eq!(alter.stat().await.unwrap().size, Some(size));
        alter
            .write_at(done, &data[checkpoint..checkpoint + 1])
            .await
            .unwrap();
        alter.close().await.unwrap();
        let attrs = resumed.lstat(&path).await.unwrap();
        let file = resumed
            .open_upload_checked(&path, Some(&attrs), done, total, sample, &batch)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(file.stat().await.unwrap().size, Some(done));
        file.write_at(done, &data[checkpoint..]).await.unwrap();
        file.close().await.unwrap();
        let file = resumed.open(&path, READ, None).await.unwrap();
        assert_eq!(file.read_at(0, data.len() as u32 + 1).await.unwrap(), data);
        file.close().await.unwrap();
        resumed.remove(&path).await.unwrap();
    });
}

#[test]
#[ignore = "needs MOKE_SSH_IT"]
fn same_length_replacement_is_not_truncated() {
    block_on(async {
        let (_session, client) = connect().await;
        let path = unique_name();
        let file = client.open(&path, EXCLUSIVE, None).await.unwrap();
        file.write_at(0, b"new tail").await.unwrap();
        file.close().await.unwrap();
        let attrs = client.lstat(&path).await.unwrap();
        let batch = UploadCheckpoint::default();
        assert!(
            client
                .open_upload_checked(&path, Some(&attrs), 8, Some(10), b"old tail", &batch)
                .await
                .unwrap()
                .is_none()
        );
        let opened = client
            .open_upload_checked(&path, Some(&attrs), 8, Some(10), b"new tail", &batch)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(opened.read_at(0, 8).await.unwrap(), b"new tail");
        batch
            .write(&opened, &path, 8, b"++".to_vec())
            .await
            .unwrap();
        opened.close().await.unwrap();
        assert!(
            client
                .open_upload_checked(&path, Some(&attrs), 0, Some(0), b"", &batch)
                .await
                .unwrap()
                .is_none()
        );
        let current = client.stat(&path).await.unwrap();
        let read = client.open(&path, READ, None).await.unwrap();
        assert!(
            !client
                .verify_download(&read, &path, &current, 8, b"old tail")
                .await
                .unwrap()
        );
        assert!(
            client
                .verify_download(&read, &path, &current, 8, b"new tail")
                .await
                .unwrap()
        );
        assert_eq!(read.read_at(0, 11).await.unwrap(), b"new tail++");
        read.close().await.unwrap();
        let opened = client
            .open_upload_checked(&path, Some(&current), 0, Some(0), b"", &batch)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(opened.stat().await.unwrap().size, Some(0));
        opened.close().await.unwrap();
        client.remove(&path).await.unwrap();
    });
}

#[test]
#[ignore = "needs a non-root MOKE_SSH_IT"]
fn editor_save_preserves_modes_links_and_the_original_on_disconnect() {
    use moke_ssh::save::{SaveRequest, SaveResult};

    async fn save(client: &SftpClient, path: &str, bytes: Vec<u8>) -> SaveResult {
        client
            .save_text(SaveRequest {
                path: path.into(),
                expected: client.save_evidence(path).await.unwrap(),
                bytes,
                review_only: false,
            })
            .await
    }

    block_on(async {
        let (session, client) = connect().await;
        let dir = unique_name();
        let path = format!("{dir}/doc");
        let link = format!("{dir}/link");
        client.mkdir(&dir, Some(0o700)).await.unwrap();
        client
            .open(&path, EXCLUSIVE, Some(0o600))
            .await
            .unwrap()
            .close()
            .await
            .unwrap();
        client.chmod(&path, 0o640).await.unwrap();
        let bytes = vec![0x41; 2_100_000];
        let result = save(&client, &path, bytes.clone()).await;
        assert!(matches!(result, SaveResult::Committed { .. }), "{result:?}");
        assert_eq!(client.stat(&path).await.unwrap().mode, Some(0o100640));
        let read = client.open(&path, READ, None).await.unwrap();
        for (i, chunk) in bytes.chunks(1_000_000).enumerate() {
            assert_eq!(
                read.read_at((i * 1_000_000) as u64, 1_000_000)
                    .await
                    .unwrap(),
                chunk
            );
        }
        read.close().await.unwrap();

        let command = session.open_exec().await.unwrap();
        assert!(matches!(
            command
                .run(&format!("ln -s doc {link}"), Duration::from_secs(5), false)
                .await
                .unwrap(),
            ExecOutcome::Closed {
                exit_status: Some(0),
                ..
            }
        ));
        assert!(matches!(
            save(&client, &link, vec![]).await,
            SaveResult::Committed { .. }
        ));
        assert_eq!(client.readlink(&link).await.unwrap(), "doc");
        assert_eq!(client.stat(&path).await.unwrap().size, Some(0));
        client.chmod(&dir, 0o500).await.unwrap();
        assert!(matches!(
            save(&client, &path, b"stable".to_vec()).await,
            SaveResult::Committed { .. }
        ));
        client.chmod(&dir, 0o700).await.unwrap();

        let (_other, writer) = connect().await;
        let interrupted = save(&writer, &path, vec![0x42; 5_000_000]);
        tokio::pin!(interrupted);
        let result = tokio::select! {
            result = &mut interrupted => panic!("missed pending save: {result:?}"),
            () = async {
                loop {
                    if client.list(&dir).await.unwrap().iter().any(|e| e.name.starts_with(".moke-tmp-")) {
                        writer.abort();
                        break;
                    }
                }
            } => interrupted.await,
        };
        assert!(matches!(
            result,
            SaveResult::NotWritten {
                temporary_left: true,
                ..
            }
        ));
        let read = client.open(&path, READ, None).await.unwrap();
        assert_eq!(read.read_at(0, 100).await.unwrap(), b"stable");
        read.close().await.unwrap();
        for entry in client.list(&dir).await.unwrap() {
            if entry.name.starts_with(".moke-tmp-") {
                client
                    .remove(&format!("{dir}/{}", entry.name))
                    .await
                    .unwrap();
            }
        }
        client.chmod(&path, 0).await.unwrap();
        assert!(matches!(
            save(&client, &path, vec![]).await,
            SaveResult::Committed { .. }
        ));
        assert_eq!(client.stat(&path).await.unwrap().mode, Some(0o100000));
        client.remove(&link).await.unwrap();
        client.remove(&path).await.unwrap();
        client.rmdir(&dir).await.unwrap();
    });
}
