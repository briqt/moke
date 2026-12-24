// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{
    control::{Decision, Notice},
    files::{
        fake::{Fs, Node, UID, bounded, reset},
        local::{HostFd, Lane},
        queue::{Leftover, row},
        remote::connect_owned,
    },
    port::{Port, SystemClock},
};
use moke_domain::{RouteAuth, RouteEndpoint, RouteHost, transfer_destination};
use std::{fs, os::fd::OwnedFd, path::PathBuf};
use tokio::runtime::Handle;

fn root(serial: u64) -> OperationId {
    OperationId {
        instance: 1,
        serial,
    }
}
fn target() -> EffectiveTarget {
    EffectiveTarget {
        host: RouteHost {
            id: "host".into(),
            telnet: false,
            use_mosh: false,
            auth: RouteAuth::Password,
            network_id: String::new(),
            jump_id: String::new(),
            endpoint: RouteEndpoint {
                address: "server".into(),
                port: 22,
                username: String::new(),
            },
        },
        jump: None,
        network: None,
    }
}

struct Fixture {
    files: Registry,
    pools: crate::executor::Pools,
    local: HostFiles,
    fs: Arc<Fs>,
    path: PathBuf,
    /// How often an existing file was opened.
    opened: std::cell::Cell<u32>,
    /// What is wrong the next time one is.
    trouble: std::cell::Cell<Option<Trouble>>,
    /// How often the destination was asked for.
    asked: std::cell::Cell<u32>,
    /// Those of them that are answered too late, or without saying where.
    late: std::cell::Cell<(u32, u32)>,
    /// The first write after this one of them fails.
    broken_after: std::cell::Cell<u32>,
    /// What happens on the server while the next file is opened here. With a
    /// stream, only once its first bytes were read.
    meanwhile: std::cell::Cell<Option<fn(&Fs)>>,
    /// How much a stream in trouble sends.
    sent: std::cell::Cell<usize>,
}
#[derive(PartialEq, Eq, Copy, Clone, Debug)]
enum Trouble {
    Refused,
    /// No more files may be open.
    Full,
    /// It is opened, but reading it fails.
    Reading,
    /// What is opened is shorter than what was asked about.
    Shorter,
    /// A stream goes on past the length that was told for it.
    Longer,
}
impl Change {
    fn streams(self) -> bool {
        matches!(self, Self::Stream | Self::Blocks | Self::Untold)
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(self.path.parent().unwrap());
    }
}
#[derive(PartialEq, Eq, Copy, Clone)]
enum Change {
    None,
    Swap,
    ShortOutput,
    /// Its length is known, but what is opened cannot be positioned.
    Unseekable,
    /// A provider sends it through a pipe, from its start each time.
    Stream,
    /// As [Self::Stream], but it always comes in whole blocks.
    Blocks,
    /// As [Self::Stream], from a provider that does not tell its length.
    Untold,
    CloseError,
    Fallback,
    NewSource,
    SameAttributes,
    Replace,
    Before,
    After,
    /// The host has another address by now.
    Moved,
    /// The task is cancelled while the destination is asked for.
    Cancel,
    /// The host cannot tell the destination.
    Unknown,
}
impl Fixture {
    fn new() -> Self {
        let files = Registry::default();
        assert_eq!(files.start_queue(""), Some(1));
        files
            .book
            .lock()
            .unwrap()
            .queue
            .restore(1, vec![], None, false);
        let pools = crate::executor::Pools::new(Handle::current(), 1, 2, 1);
        let local = HostFiles {
            root: root(2),
            port: Port::start(&Handle::current(), 1, Arc::new(SystemClock(Instant::now()))),
            lane: Lane::new(pools.cleanup().clone()),
        };
        let dir = std::env::temp_dir().join(temporary("item").unwrap());
        fs::create_dir(&dir).unwrap();
        Self {
            files,
            pools,
            local,
            fs: Fs::new(),
            path: dir.join("actual"),
            opened: Default::default(),
            trouble: Default::default(),
            asked: Default::default(),
            late: Default::default(),
            broken_after: Default::default(),
            meanwhile: Default::default(),
            sent: std::cell::Cell::new(100),
        }
    }
    fn task(&self, upload: bool) -> Row {
        let mut r = row("id");
        r.upload = upload;
        r.destination = Some(transfer_destination(target().host.endpoint, None, None));
        if upload {
            r.uri = self.path.display().to_string();
            r.folder = Some("/".into());
        }
        r
    }
    fn start(&self, row: Row) -> (Job, Owner) {
        self.files.enqueue(1, vec![(row, None)], None).unwrap();
        self.next(2)
    }
    fn next(&self, n: u64) -> (Job, Owner) {
        let j = self.files.claim_task(1).unwrap();
        let owner = self.files.accept_attempt(&j.ticket, root(n), None).unwrap();
        (j, owner)
    }
    fn attempt<'a>(&'a self, job: &'a Job, owner: &'a Owner) -> Attempt<'a> {
        Attempt {
            job,
            files: &self.files,
            owner,
            local: &self.local,
            pools: &self.pools,
            started: Instant::now(),
            written: Arc::default(),
        }
    }
    async fn upload_once(&self, change: Change) -> Row {
        let (job, owner) = self.next(2);
        let conn = connect_owned(&owner, &self.fs.connector(), &Stop::default())
            .await
            .unwrap();
        let (result, observed) = self
            .drive(change, self.attempt(&job, &owner).execute(&*conn))
            .await;
        self.finish(&job, result, observed).await
    }
    /// As [Self::upload_once], but dialing as an attempt does.
    async fn dial_once(&self, change: Change) -> Row {
        let (job, owner) = self.next(2);
        let attempt = self.attempt(&job, &owner);
        let connector = self.fs.connector();
        let (result, observed) = self.drive(change, attempt.run(&connector)).await;
        self.finish(&job, result, observed).await
    }
    async fn download_once(&self) -> Row {
        let run = self.files.book.lock().unwrap().queue.run;
        let job = self.files.claim_task(run).unwrap();
        let owner = self
            .files
            .accept_attempt(&job.ticket, root(2), None)
            .unwrap();
        let conn = connect_owned(&owner, &self.fs.connector(), &Stop::default())
            .await
            .unwrap();
        let attempt = self.attempt(&job, &owner);
        let (result, observed) = self.drive(Change::None, attempt.execute(&*conn)).await;
        let result = result.map_err(|e| match e {
            Error::Reason(reason) => reason,
            _ => Failure::Interrupted,
        });
        settle(&self.files, &job.ticket, result, observed);
        self.files.cancel(root(2));
        assert!(self.files.drain(root(2)).await);
        leave(&self.files, &job.ticket, &attempt.written);
        self.files.snapshot(run).unwrap().rows.remove(0)
    }
    async fn finish(&self, job: &Job, result: ResultOf<i64>, observed: Option<SftpAttrs>) -> Row {
        let result = result.map_err(|e| match e {
            Error::Reason(reason) => reason,
            _ => Failure::Interrupted,
        });
        settle(&self.files, &job.ticket, result, observed);
        self.files.cancel(root(2));
        assert!(self.files.drain(root(2)).await);
        self.files.book.lock().unwrap().targets.exit(&job.ticket);
        self.files.snapshot(1).unwrap().rows.remove(0)
    }

    async fn lose_first_reply(&self) {
        fs::write(&self.path, b"aaaa").unwrap();
        self.files
            .enqueue(1, vec![(self.task(true), None)], None)
            .unwrap();
        self.fs.fail("write", reset());
        let failed = self.upload_once(Change::None).await;
        assert_eq!(failed.done, 0);
        assert_eq!(failed.state, moke_domain::CheckpointState::Failed);
        // The server applied the write despite the missing reply.
        self.fs.file("/item", b"aaaa");
    }

    async fn reject_create_then_lose_new_source_reply(&self) {
        fs::write(&self.path, b"aaaa").unwrap();
        self.files
            .enqueue(1, vec![(self.task(true), None)], None)
            .unwrap();
        self.fs.fail("open", SshError::Sftp { status: 4 });
        let rejected = self.upload_once(Change::None).await;
        assert_eq!(rejected.state, moke_domain::CheckpointState::Failed);
        assert_eq!(self.fs.node("/item"), None);
        assert_eq!(self.fs.calls("write"), 0);

        fs::write(&self.path, b"bbbb").unwrap();
        self.files.retry(1, "id", None, None);
        self.fs.fail("write", reset());
        let failed = self.upload_once(Change::NewSource).await;
        assert_eq!(failed.state, moke_domain::CheckpointState::Failed);
        assert_eq!(failed.done, 0);
        assert_eq!(self.fs.calls("write"), 1);
        // The server applied B's first batch but its acknowledgement was lost.
        self.fs.file("/item", b"bbbb");
    }

    async fn approve_new_source(&self) {
        self.lose_first_reply().await;
        fs::write(&self.path, b"bbbb").unwrap();
        self.files.retry(1, "id", None, None);
        let conflict = self.upload_once(Change::NewSource).await;
        let approval = conflict.restart.unwrap();
        self.files.retry(1, "id", Some(approval), None);
    }

    async fn cancel_replacement_at(
        &self,
        op: &'static str,
        replacement: Option<Node>,
    ) -> (Job, String, Duration) {
        let (job, owner) = self.next(2);
        let conn = connect_owned(&owner, &self.fs.connector(), &Stop::default())
            .await
            .unwrap();
        let attempt = self.attempt(&job, &owner);
        let before = self.fs.paths();
        let next = self.fs.calls(op) + 1;
        self.fs.hold(op);
        let ((result, _), (tmp, cancelled)) = tokio::join!(
            self.drive(Change::NewSource, attempt.execute(&*conn)),
            async {
                self.fs.entered(op, next).await;
                let tmp = self
                    .fs
                    .paths()
                    .into_iter()
                    .find(|p| !before.contains(p))
                    .unwrap();
                if let Some(node) = replacement {
                    assert!(
                        matches!(self.fs.node(&tmp), Some(Node::File { bytes, mode:0o600, mtime:200 }) if bytes == fs::read(&self.path).unwrap())
                    );
                    self.fs.put(&tmp, node);
                }
                self.files
                    .command(1, super::super::queue::Command::Cancel { id: "id".into() });
                (tmp, Instant::now())
            }
        );
        self.fs.release(op);
        assert!(matches!(result, Err(Error::Reason(Failure::Interrupted))));
        assert!(matches!(self.fs.node("/item"), Some(Node::File{bytes,..}) if bytes == b"aaaa"));
        (job, tmp, cancelled.elapsed())
    }

    async fn drive<T>(&self, change: Change, work: impl Future<Output = T>) -> T {
        let port = &self.local.port;
        let serve = async {
            let mut stats = 0;
            loop {
                let batch = port.next_control().await.unwrap();
                assert!(port.ack(1, batch.sequence).await.unwrap());
                for n in batch.items {
                    let Notice::Request { id, .. } = n else {
                        continue;
                    };
                    let (req, _) = port.host_request(id).await.unwrap().unwrap();
                    let uri = self.path.display().to_string();
                    let answer = match req {
                        HostRequest::FileStat { uri: given } => {
                            assert_eq!(uri, given);
                            stats += 1;
                            let len = fs::metadata(&self.path).unwrap().len();
                            let modified = if change == Change::NewSource
                                || (change == Change::Before && stats == 2)
                                || (change == Change::After && stats == 3)
                            {
                                2
                            } else {
                                1
                            };
                            Answer::Stat {
                                size: (change != Change::Untold).then_some(len),
                                modified: Some(modified),
                                length: (change != Change::ShortOutput).then_some(len),
                            }
                        }
                        HostRequest::FileOpen { .. }
                            if self.trouble.get() == Some(Trouble::Refused) =>
                        {
                            refused(LocalRefusal::Unreadable)
                        }
                        HostRequest::FileOpen { .. } if change.streams() => {
                            self.opened.set(self.opened.get() + 1);
                            let mut bytes = fs::read(&self.path).unwrap();
                            match self.trouble.get() {
                                Some(Trouble::Longer) => bytes.push(0),
                                Some(_) => bytes.truncate(self.sent.get()),
                                None => (),
                            }
                            let fd = if change != Change::Blocks {
                                let (fd, mut end) = std::io::pipe().unwrap();
                                std::thread::spawn(move || end.write_all(&bytes));
                                OwnedFd::from(fd)
                            } else {
                                let copy = self.path.with_extension("stream");
                                fs::write(&copy, &bytes).unwrap();
                                OwnedFd::from(fs::File::open(copy).unwrap())
                            };
                            Answer::File {
                                resource: id.owner.serial,
                                fd: HostFd::from(fd),
                                uri,
                                token: 0,
                                seekable: false,
                                syncable: false,
                                adapted: true,
                                actual_tree: None,
                                size: None,
                                modified: None,
                            }
                        }
                        // Only the provider knows whether all of it was sent.
                        HostRequest::FileFinish { ack, .. } if change.streams() => {
                            if !ack && self.trouble.get() == Some(Trouble::Reading) {
                                refused(LocalRefusal::Unreadable)
                            } else {
                                Answer::Done
                            }
                        }
                        HostRequest::FileOpen { .. } | HostRequest::FileCreate { .. } => {
                            if let Some(change) = self.meanwhile.take() {
                                change(&self.fs);
                            }
                            let mut options = fs::OpenOptions::new();
                            match req {
                                HostRequest::FileOpen { mode, .. } => {
                                    self.opened.set(self.opened.get() + 1);
                                    options
                                        .read(true)
                                        .write(matches!(mode, OpenMode::ReadWrite));
                                }
                                _ => {
                                    options.create_new(true).write(true);
                                }
                            }
                            match self.trouble.get() {
                                Some(Trouble::Reading) => {
                                    options.read(false).write(true);
                                }
                                Some(Trouble::Shorter) => fs::write(&self.path, b"a").unwrap(),
                                _ => (),
                            }
                            let fd = options.open(&self.path).unwrap();
                            if change == Change::Swap {
                                fs::rename(&self.path, self.path.with_extension("original"))
                                    .unwrap();
                                fs::write(&self.path, b"x").unwrap();
                            }
                            Answer::File {
                                resource: id.owner.serial,
                                fd: HostFd::from(OwnedFd::from(fd)),
                                uri,
                                token: 0,
                                seekable: !matches!(
                                    change,
                                    Change::ShortOutput | Change::Unseekable
                                ),
                                syncable: change != Change::ShortOutput,
                                adapted: matches!(change, Change::ShortOutput | Change::CloseError),
                                actual_tree: (change == Change::Fallback).then(String::new),
                                size: None,
                                modified: None,
                            }
                        }
                        HostRequest::FileFinish { ack: false, .. }
                            if matches!(change, Change::ShortOutput | Change::CloseError) =>
                        {
                            Answer::Refused {
                                reason: crate::files::LocalRefusal::Unreadable,
                            }
                        }
                        HostRequest::FileFinish { ack: true, .. }
                            if matches!(change, Change::ShortOutput | Change::CloseError) =>
                        {
                            Answer::Done
                        }
                        HostRequest::Transfer {
                            call: TransferCall::Destination { .. },
                        } => {
                            if self.opened.get() > 0
                                && let Some(change) = self.meanwhile.take()
                            {
                                change(&self.fs);
                            }
                            if change == Change::SameAttributes {
                                self.fs.file("/item", b"aaax");
                            }
                            if change == Change::Replace {
                                self.fs.file("/item", b"third party");
                            }
                            let asked = self.asked.get() + 1;
                            self.asked.set(asked);
                            if asked == self.broken_after.get() {
                                self.fs.fail("write", reset());
                            }
                            let mut target = target();
                            if change == Change::Moved {
                                target.host.endpoint.port += 1;
                            }
                            let answer = Answer::Destination {
                                target,
                                epoch: 0,
                                binding: root(1),
                            };
                            let (first, last) = self.late.get();
                            let missed = (first..=last).contains(&asked);
                            if missed && change != Change::Unknown {
                                if change == Change::Cancel {
                                    let id = "id".into();
                                    self.files
                                        .command(1, super::super::queue::Command::Cancel { id });
                                }
                                // As if the process had been suspended.
                                tokio::time::advance(Duration::from_secs(61)).await;
                                let late = port.host_answer(id, answer).await.unwrap();
                                assert_eq!(late, Decision::Rejected);
                                continue;
                            }
                            if missed { Answer::Failed } else { answer }
                        }
                        _ => panic!("unexpected request"),
                    };
                    assert_eq!(
                        port.host_answer(id, answer).await.unwrap(),
                        Decision::Accepted
                    );
                }
            }
        };
        tokio::select! {out=work=>out,_=serve=>unreachable!()}
    }
}

#[tokio::test(start_paused = true)]
async fn unknown_final_length_cannot_hide_a_refused_download_copy() {
    bounded(async {
        let f = Fixture::new();
        f.fs.file("/item", b"data");
        let (job, owner) = f.start(f.task(false));
        let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
            .await
            .unwrap();
        let result = f
            .drive(
                Change::ShortOutput,
                f.attempt(&job, &owner).download(&*conn),
            )
            .await;
        // The pipe accepted all four bytes. Only the provider's finish receipt
        // can tell us that its bounded output could not store them.
        assert_eq!(fs::read(&f.path).unwrap(), b"data");
        assert!(matches!(
            result,
            Err(Error::File(FileError::Local {
                kind: crate::files::LocalRefusal::Unreadable,
            }))
        ));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn seekable_downloads_still_require_the_provider_receipt() {
    bounded(async {
        for resume in [false, true] {
            let f = Fixture::new();
            let mut row = f.task(false);
            f.fs.file("/item", b"abcd");
            if resume {
                fs::write(&f.path, b"ab").unwrap();
                row.uri = f.path.display().to_string();
                row.done = 2;
                row.size = Some(4);
                row.modified = Some(100);
                row.verified = Some(true);
            }
            let (job, owner) = f.start(row);
            let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
                .await
                .unwrap();
            let result = f
                .drive(Change::CloseError, f.attempt(&job, &owner).download(&*conn))
                .await;
            assert_eq!(fs::read(&f.path).unwrap(), b"abcd");
            assert!(matches!(
                result,
                Err(Error::File(FileError::Local {
                    kind: crate::files::LocalRefusal::Unreadable,
                }))
            ));
            assert!(f.files.snapshot(1).unwrap().rows[0].append);
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_creation_fallback_matches_downloads_but_keeps_the_selected_tree_for_restart() {
    bounded(async {
        let f = Fixture::new();
        f.fs.file("/item", b"abcd");
        let mut selected = f.task(false);
        selected.tree = "selected".into();
        let (job, owner) = f.start(selected.clone());
        let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
            .await
            .unwrap();
        f.drive(Change::Fallback, f.attempt(&job, &owner).download(&*conn))
            .await
            .unwrap();
        let mut book = f.files.book.lock().unwrap();
        let queue = &mut book.queue;
        let saved = queue.checkpoint().unwrap().1;
        assert_eq!(saved[0].actual_tree.as_deref(), Some(""));
        assert_eq!(saved[0].tree, "selected");
        selected.id = "tree".into();
        queue.add(selected, None, None, true);
        assert_eq!(queue.entries.len(), 2);
        let mut default = f.task(false);
        default.id = "default".into();
        queue.add(default, None, None, true);
        assert_eq!(queue.entries.len(), 2);
        assert!(queue.settle(
            &job.ticket,
            Err(Failure::Result(ResultKind::NeedsConfirmation)),
            None
        ));
        assert!(queue.retry("id", Some(job.ticket.attempt), None, true));
        assert_eq!(queue.entries[0].row.tree, "selected");
        assert_eq!(queue.entries[0].row.actual_tree, None);
    })
    .await;
}

#[tokio::test]
async fn cancelled_download_notifies_after_the_write_and_descriptor_close() {
    use super::super::local::Descriptor;
    use std::sync::{
        atomic::{AtomicUsize, Ordering},
        mpsc,
    };
    use tokio::sync::oneshot;

    tokio::time::timeout(Duration::from_secs(15), async {
        let f = Fixture::new();
        let (job, owner) = f.start(f.task(false));
        let attempt = f.attempt(&job, &owner);
        let (writing, entered) = oneshot::channel();
        let (release_write, write_gate) = mpsc::channel();
        let (closing, mut close_entered) = tokio::sync::mpsc::unbounded_channel();
        let (release_close, close_gate) = mpsc::channel();
        let close_gate = std::sync::Mutex::new(close_gate);
        let closes = Arc::new(AtomicUsize::new(0));
        let count = closes.clone();
        let lane = Lane::with(
            f.pools.cleanup().clone(),
            1,
            Arc::new(move |fd| {
                closing.send(()).unwrap();
                close_gate
                    .lock()
                    .unwrap()
                    .recv_timeout(Duration::from_secs(5))
                    .unwrap();
                drop(fd);
                count.fetch_add(1, Ordering::SeqCst);
                Ok(())
            }),
        );
        let original = fs::File::create(&f.path).unwrap();
        let descriptor = Descriptor::adopt(
            original.try_clone().unwrap().into(),
            lane.reserve(&owner).unwrap(),
            lane,
        );
        // Drop the waiting future on cancellation while the blocking writer still owns the dup.
        tokio::select! {
            _ = attempt.blocking(move || {
                writing.send(()).unwrap();
                write_gate.recv_timeout(Duration::from_secs(5)).unwrap();
                descriptor.file().write_all(b"end").unwrap();
                Ok(())
            }) => panic!("write escaped its gate"),
            started = entered => {
                started.unwrap();
                f.files.command(1, super::super::queue::Command::Cancel { id: "id".into() });
            }
        }
        let notices = std::cell::Cell::new(0);
        let pipes = std::cell::Cell::new(0);
        let mut original = Some(original);
        let mut drain = std::pin::pin!(drain_attempt(&owner, |call| {
            match call {
                TransferCall::DrainPipes => pipes.set(pipes.get() + 1),
                TransferCall::Drain => {
                    notices.set(notices.get() + 1);
                    drop(original.take().unwrap());
                }
                _ => unreachable!(),
            }
            std::future::ready(())
        }));
        let mut cx = std::task::Context::from_waker(std::task::Waker::noop());
        let pending = drain.as_mut().poll(&mut cx).is_pending();
        let before_write = notices.get();
        let pipes_before_write = pipes.get();
        release_write.send(()).unwrap();
        close_entered.recv().await.unwrap();
        let before_close = if pending {
            assert!(drain.as_mut().poll(&mut cx).is_pending());
            notices.get()
        } else {
            before_write
        };
        release_close.send(()).unwrap();
        if pending {
            drain.await;
        }
        owner.reclaimed().await;
        assert_eq!((before_write, before_close, notices.get()), (0, 0, 1));
        assert_eq!((pipes_before_write, pipes.get()), (1, 1));
        assert_eq!(closes.load(Ordering::SeqCst), 1);
        assert_eq!(fs::read(&f.path).unwrap(), b"end");
    })
    .await
    .unwrap();
}

/// As version 0.2.6 left it when it was stopped, but for the values.
const FROM_0_2_6: &str = r#"[{"destination":{"host":"server","port":22,"username":"user"},"id":"6df1080a-82ca-4818-a94d-dff252e81193","hostId":"host","hostLabel":"main","direction":"DOWNLOAD","remotePath":"\/item","name":"item","localUri":"FILE","treeUri":"","total":4,"done":0,"state":"RUNNING","error":"","remoteSize":4,"remoteMtime":100,"appendSupported":true,"createdAt":1797998941089}]"#;

#[tokio::test(start_paused = true)]
async fn an_older_record_goes_on_only_where_everything_it_says_still_holds() {
    use crate::files::checkpoint::{decode, encode};
    use crate::files::queue::{Leftover, leftover};
    const DOWNLOADS: &str = "content://media/external/downloads/";
    bounded(async {
        let appends = r#""appendSupported":true"#;
        let time = r#""remoteMtime":100"#;
        for (said, instead, local, change, resumed) in [
            ("", "", "ab", Change::None, true),
            (appends, r#""x":0"#, "ab", Change::None, true),
            // The file that is opened decides whether it can be added to.
            (appends, r#""x":0"#, "ab", Change::Unseekable, false),
            (appends, r#""appendSupported":false"#, "ab", Change::None, false),
            // Another source, or none that was ever seen.
            (r#""remoteSize":4"#, r#""remoteSize":5"#, "ab", Change::None, false),
            (time, r#""remoteMtime":99"#, "ab", Change::None, false),
            (time, r#""remoteMtime":-1"#, "ab", Change::None, false),
            // Another file, or none of it.
            ("", "", "xb", Change::None, false),
            ("", "", "abcde", Change::None, false),
            ("", "", "", Change::None, false),
            // A later version did say, and it was not.
            (time, r#""remoteMtime":100,"sourceVerified":false"#, "ab", Change::None, false),
        ] {
            let case = format!("{instead} {local:?} {}", change == Change::None);
            let f = Fixture::new();
            f.fs.file("/item", b"abcd");
            fs::write(&f.path, local).unwrap();
            let record = FROM_0_2_6
                .replace("FILE", &f.path.display().to_string())
                .replace(said, instead);
            // The list is written again before anybody asks to go on.
            let written = encode(&decode(record.as_bytes(), "").unwrap().rows);
            let mut rows = decode(written.as_bytes(), "").unwrap().rows;
            assert!(rows[0].destination.is_some());
            rows[0].destination = f.task(false).destination;
            let id = rows[0].id.clone();
            f.files.stop_queue(1);
            let run = f.files.start_queue("").unwrap();
            f.files
                .book
                .lock()
                .unwrap()
                .queue
                .restore(run, rows, None, false);
            f.files.retry(run, &id, None, None);
            let job = f.files.claim_task(run).unwrap();
            let owner = f.files.accept_attempt(&job.ticket, root(2), None).unwrap();
            let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
                .await
                .unwrap();
            let (result, _) = f
                .drive(change, f.attempt(&job, &owner).execute(&*conn))
                .await;
            let row = f.files.snapshot(run).unwrap().rows[0].clone();
            // From here on it is for the server that was reached.
            assert!(row.server.is_some(), "{case}");
            if resumed {
                assert_eq!(result.unwrap(), 4, "{case}");
                assert_eq!(fs::read(&f.path).unwrap(), b"abcd", "{case}");
                assert_eq!((row.verified, row.modified), (Some(true), Some(100)));
                assert_eq!(f.opened.get(), 1);
            } else {
                let confirm = ResultKind::NeedsConfirmation;
                assert!(
                    matches!(result, Err(Error::Reason(Failure::Result(r))) if r == confirm),
                    "{case}"
                );
                assert_eq!(fs::read(&f.path).unwrap(), local.as_bytes(), "{case}");
                // Only a look into the file settles these two.
                let looked = local == "xb" || change == Change::Unseekable;
                assert_eq!(f.opened.get(), u32::from(looked), "{case}");
                // The task has learned nothing by which the file may be
                // deleted with it, now or when the list is read again.
                let failure = Failure::Result(confirm);
                settle(&f.files, &job.ticket, Err(failure), None);
                let mut rows = f.files.book.lock().unwrap().queue.checkpoint().unwrap().1;
                rows[0].error = None;
                rows.extend(decode(encode(&rows).as_bytes(), "").unwrap().rows);
                let said = instead.contains("sourceVerified").then_some(false);
                for mut row in rows {
                    assert_eq!(row.verified, said, "{case}");
                    row.uri = format!("{DOWNLOADS}21");
                    assert_eq!(leftover(&row, DOWNLOADS), Some(Leftover::Kept), "{case}");
                }
            }
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn interrupted_read_only_verification_never_grants_append_on_restore() {
    bounded(async {
        let f = Fixture::new();
        f.fs.file("/item", b"abcd");
        fs::write(&f.path, b"abcd").unwrap();
        let mut row = f.task(false);
        row.uri = f.path.display().to_string();
        row.done = 4;
        row.size = Some(4);
        row.modified = Some(100);
        row.verified = Some(true);
        row.append = false;
        let (job, owner) = f.start(row);
        let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
            .await
            .unwrap();
        let attempt = f.attempt(&job, &owner);
        // The remote sample is requested after the read-only local handle is positioned.
        f.fs.hold("read");
        let ((result, _), ()) =
            tokio::join!(f.drive(Change::None, attempt.execute(&*conn)), async {
                f.fs.entered("read", 1).await;
                f.files.command(1, super::super::queue::Command::Interrupt);
            });
        f.fs.release("read");
        assert!(matches!(result, Err(Error::Reason(Failure::Interrupted))));
        let saved = f.files.book.lock().unwrap().queue.checkpoint().unwrap().1;
        drop(conn);
        assert!(f.files.drain(root(2)).await);
        f.files.book.lock().unwrap().targets.exit(&job.ticket);
        f.files.stop_queue(1);
        fs::write(&f.path, b"ab").unwrap();
        let run = f.files.start_queue("").unwrap();
        f.files
            .book
            .lock()
            .unwrap()
            .queue
            .restore(run, saved, None, false);
        f.files.retry(run, "id", None, None);
        let job = f.files.claim_task(run).unwrap();
        let owner = f.files.accept_attempt(&job.ticket, root(2), None).unwrap();
        let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
            .await
            .unwrap();
        let result = f
            .drive(Change::None, f.attempt(&job, &owner).download(&*conn))
            .await;
        assert!(matches!(
            result,
            Err(Error::Reason(Failure::Result(
                ResultKind::NeedsConfirmation
            )))
        ));
        assert!(!job.row.append);
        assert_eq!(fs::read(&f.path).unwrap(), b"ab");
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn resume_verifies_and_writes_through_the_same_descriptor() {
    bounded(async {
        for resume in [false, true] {
            let f = Fixture::new();
            let mut row = f.task(false);
            f.fs.file("/item", b"abcd");
            if resume {
                fs::write(&f.path, b"ab").unwrap();
                row.uri = f.path.display().to_string();
                row.done = 2;
                row.size = Some(4);
                row.modified = Some(100);
                row.verified = Some(true);
            }
            let (job, owner) = f.start(row);
            let attempt = f.attempt(&job, &owner);
            let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
                .await
                .unwrap();
            let change = if resume { Change::Swap } else { Change::None };
            let result = f.drive(change, attempt.download(&*conn)).await;
            if resume {
                assert!(matches!(
                    result,
                    Err(Error::Reason(Failure::Result(
                        ResultKind::LengthMismatch { .. }
                    )))
                ));
                assert_eq!(
                    fs::read(f.path.with_extension("original")).unwrap(),
                    b"abcd"
                );
                assert_eq!(fs::read(&f.path).unwrap(), b"x");
            } else {
                assert_eq!(result.unwrap(), 4);
                let mut book = f.files.book.lock().unwrap();
                let uri = f.path.display().to_string();
                assert_eq!(book.queue.checkpoint().unwrap().1[0].uri, uri);
                let other = Ticket {
                    run: 1,
                    task: "other".into(),
                    attempt: 4,
                };
                assert_eq!(
                    book.targets.claim(&Key::Local(uri), &other),
                    Err(Refused::Wait)
                );
            }
        }
        for change in [Change::Before, Change::After] {
            let f = Fixture::new();
            fs::write(&f.path, b"abcd").unwrap();
            let (job, owner) = f.start(f.task(true));
            let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
                .await
                .unwrap();
            let result = f
                .drive(change, f.attempt(&job, &owner).upload(&*conn))
                .await;
            let Err(Error::Reason(Failure::Result(result))) = result else {
                panic!("expected failure")
            };
            if change == Change::Before {
                assert_eq!(result, ResultKind::NeedsConfirmation);
                assert_eq!(f.fs.calls("write"), 0)
            } else {
                assert_eq!(result, ResultKind::Changed)
            }
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn lost_batches_replay_original_bytes_and_replace_only_after_confirmation() {
    bounded(async {
        let f = Fixture::new();
        fs::write(&f.path, b"abcd").unwrap();
        let (job, owner) = f.start(f.task(true));
        let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
            .await
            .unwrap();
        f.fs.fail("write", reset());
        assert!(
            f.drive(Change::None, f.attempt(&job, &owner).upload(&*conn))
                .await
                .is_err()
        );
        let files = &f.files;
        settle(files, &job.ticket, Err(Failure::Interrupted), None);
        files.book.lock().unwrap().targets.exit(&job.ticket);
        files.cancel(root(2));
        files.drain(root(2)).await;
        fs::write(&f.path, b"edit").unwrap();
        files.retry(1, "id", None, None);
        let (next, owner) = f.next(3);
        let attempt = f.attempt(&next, &owner);
        assert_eq!(
            f.drive(Change::None, attempt.upload(&*conn)).await.unwrap(),
            4
        );
        let Some(Node::File { bytes, .. }) = f.fs.node("/item") else {
            panic!()
        };
        assert_eq!(bytes, b"abcd");
        let attrs = inspect(&*conn, "/item").await.unwrap();
        f.fs.file("/tmp1", b"new");
        f.fs.fail("rename", SshError::Sftp { status: 8 });
        assert!(
            f.drive(
                Change::None,
                attempt.commit(&*conn, "/tmp1", "/item", attrs.as_ref())
            )
            .await
            .is_err()
        );
        assert!(attempt.evidence(|e| Ok(e.dirty())).unwrap());
        f.fs.fail("rename", reset());
        assert!(
            f.drive(
                Change::None,
                attempt.commit(&*conn, "/tmp1", "/item", attrs.as_ref())
            )
            .await
            .is_err()
        );
        assert_eq!(
            attempt
                .evidence(|e| Ok(e.rename().map(str::to_owned)))
                .unwrap()
                .as_deref(),
            Some("/tmp1")
        );
        f.drive(Change::None, attempt.isolate(&*conn, "/tmp1"))
            .await
            .unwrap();
        assert!(conn.rename("/tmp1", "/item", true).await.is_err());
        f.fs.file("/tmp2", b"last");
        // The target changes while the host checks the route for commit.
        assert!(
            f.drive(
                Change::Replace,
                attempt.commit(&*conn, "/tmp2", "/item", attrs.as_ref())
            )
            .await
            .is_err()
        );
        let fresh = inspect(&*conn, "/item").await.unwrap();
        f.drive(
            Change::None,
            attempt.commit(&*conn, "/tmp2", "/item", fresh.as_ref()),
        )
        .await
        .unwrap();
        assert!(!attempt.evidence(|e| Ok(e.dirty())).unwrap());
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_timed_out_successor_does_not_release_the_original_writer() {
    bounded(async {
        let f = Fixture::new();
        let (first, _) = f.start(f.task(false));
        let key = Key::Local("provider".into());
        f.files
            .book
            .lock()
            .unwrap()
            .targets
            .claim(&key, &first.ticket)
            .unwrap();
        f.files.command(1, super::super::queue::Command::Interrupt);
        for serial in [3, 4] {
            f.files.retry(1, "id", None, None);
            let (job, owner) = f.next(serial);
            let a = f.attempt(&job, &owner);
            let start = Instant::now();
            assert!(matches!(
                a.claim(key.clone()).await,
                Err(Error::Reason(Failure::Result(
                    ResultKind::NeedsConfirmation
                )))
            ));
            assert_eq!(start.elapsed(), Duration::from_secs(10));
            f.files.command(1, super::super::queue::Command::Interrupt);
            f.files.book.lock().unwrap().targets.exit(&job.ticket);
            f.files.drain(root(serial)).await;
        }
        f.files.book.lock().unwrap().targets.exit(&first.ticket);
        f.files.drain(root(2)).await;
        f.files.retry(1, "id", None, None);
        let (job, owner) = f.next(5);
        f.attempt(&job, &owner).claim(key).await.unwrap();
    })
    .await
}

#[tokio::test(start_paused = true)]
async fn after_rejected_create_the_new_source_can_replay() {
    bounded(async {
        let f = Fixture::new();
        f.reject_create_then_lose_new_source_reply().await;
        f.files.retry(1, "id", None, None);
        let result = f.upload_once(Change::NewSource).await;
        assert_eq!(result.state, moke_domain::CheckpointState::Done);
        assert_eq!(result.done, 4);
        assert_eq!(f.fs.calls("write"), 2);
        assert!(matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == b"bbbb"));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn after_rejected_create_restoring_the_old_source_requires_confirmation() {
    bounded(async {
        let f = Fixture::new();
        f.reject_create_then_lose_new_source_reply().await;
        fs::write(&f.path, b"aaaa").unwrap();
        f.files.retry(1, "id", None, None);
        let result = f.upload_once(Change::None).await;
        assert_eq!(
            (f.fs.calls("set_len"), f.fs.calls("write"), result.state),
            (0, 1, moke_domain::CheckpointState::Failed)
        );
        assert_eq!(
            result.error,
            Some(Failure::Result(ResultKind::NeedsConfirmation))
        );
        assert!(result.restart.is_some());
        assert!(matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == b"bbbb"));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_upload_goes_on_once_its_source_can_be_read_again() {
    bounded(async {
        let mut bytes = vec![b'a'; UPLOAD_BATCH_BYTES as usize];
        bytes.extend(b"tail");
        // The connection was lost with the first batch, or with the second.
        for (broken_after, done) in [(2, 0), (3, UPLOAD_BATCH_BYTES)] {
            for (trouble, change) in [
                (Some(Trouble::Refused), Change::None),
                (Some(Trouble::Full), Change::None),
                (Some(Trouble::Reading), Change::None),
                // This is another file, or one that cannot be gone on with.
                (Some(Trouble::Shorter), Change::None),
                (None, Change::Unseekable),
                (None, Change::NewSource),
            ] {
                let case = format!("{done} {trouble:?} {}", change == Change::NewSource);
                let mut f = Fixture::new();
                f.local.lane = Lane::with(
                    f.pools.cleanup().clone(),
                    1,
                    Arc::new(crate::files::local::close),
                );
                fs::write(&f.path, &bytes).unwrap();
                f.files
                    .enqueue(1, vec![(f.task(true), None)], None)
                    .unwrap();
                f.broken_after.set(broken_after);
                let cut = f.upload_once(Change::None).await;
                assert_eq!((cut.done, cut.restart), (done, None), "{case}");
                let (left, log) = (f.fs.node("/item"), f.fs.log());

                f.files.retry(1, "id", None, None);
                f.trouble.set(trouble);
                let other = Owner::default();
                let held = (trouble == Some(Trouble::Full))
                    .then(|| f.local.lane.reserve(&other).unwrap());
                let kept = f.upload_once(change).await;
                drop(held);
                f.trouble.set(None);
                assert_eq!(kept.state, moke_domain::CheckpointState::Failed, "{case}");
                assert_eq!(kept.done, done, "{case}");
                assert_eq!((f.fs.node("/item"), f.fs.log()), (left, log), "{case}");
                let differs = trouble.is_none() || trouble == Some(Trouble::Shorter);
                assert_eq!(kept.restart.is_some(), differs, "{case}");
                if differs {
                    continue;
                }
                f.files.retry(1, "id", None, None);
                let row = f.upload_once(Change::None).await;
                assert_eq!(row.state, moke_domain::CheckpointState::Done, "{case}");
                assert!(
                    matches!(f.fs.node("/item"), Some(Node::File { bytes: now, .. }) if now == bytes)
                );
                // No byte was sent twice.
                assert_eq!(
                    f.fs.log(),
                    [
                        "create /item".into(),
                        format!("write /item 0+{UPLOAD_BATCH_BYTES}"),
                        format!("write /item {UPLOAD_BATCH_BYTES}+4"),
                    ],
                    "{case}"
                );
            }
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_upload_from_a_stream_goes_on_where_it_was_cut_off() {
    bounded(async {
        let bytes: Vec<u8> = (0..300_000u32).map(|n| (n % 251) as u8).collect();
        // The connection was lost with the first batch, or with the third.
        for broken_after in [2, 4] {
            for (trouble, altered) in [
                (None, None),
                // The provider breaks off before that place, or cannot open it.
                (Some(Trouble::Reading), None),
                (Some(Trouble::Refused), None),
                // It says the same of it, but sends something else: less, or
                // other bytes just before that place or after it.
                (Some(Trouble::Shorter), None),
                (None, Some(-1)),
                (None, Some(0)),
            ] {
                let case = format!("{broken_after} {trouble:?} {altered:?}");
                let f = Fixture::new();
                fs::write(&f.path, &bytes).unwrap();
                f.files
                    .enqueue(1, vec![(f.task(true), None)], None)
                    .unwrap();
                f.broken_after.set(broken_after);
                let cut = f.upload_once(Change::Stream).await;
                assert_eq!((cut.done > 0, cut.restart), (broken_after > 2, None), "{case}");
                let (left, log) = (f.fs.node("/item"), f.fs.log());
                if let Some(by) = altered {
                    let Some(at) = usize::try_from(cut.done + by).ok() else {
                        continue;
                    };
                    let mut other = bytes.clone();
                    other[at] ^= 1;
                    fs::write(&f.path, other).unwrap();
                }

                f.files.retry(1, "id", None, None);
                f.trouble.set(trouble);
                let mut row = f.upload_once(Change::Stream).await;
                f.trouble.set(None);
                if trouble.is_some() || altered.is_some() {
                    assert_eq!(row.state, moke_domain::CheckpointState::Failed, "{case}");
                    assert_eq!(row.done, cut.done, "{case}");
                    assert_eq!((f.fs.node("/item"), f.fs.log()), (left, log), "{case}");
                    let differs = altered.is_some() || trouble == Some(Trouble::Shorter);
                    assert_eq!(row.restart.is_some(), differs, "{case}");
                    if differs {
                        continue;
                    }
                    f.files.retry(1, "id", None, None);
                    row = f.upload_once(Change::Stream).await;
                }
                assert_eq!(row.state, moke_domain::CheckpointState::Done, "{case}");
                assert!(
                    matches!(f.fs.node("/item"), Some(Node::File { bytes: now, .. }) if now == bytes),
                    "{case}"
                );
                // Every byte was sent once.
                let mut sent = 0;
                for entry in f.fs.log().iter().skip(1) {
                    let (at, len) = entry
                        .strip_prefix("write /item ")
                        .and_then(|e| e.split_once('+'))
                        .unwrap_or_else(|| panic!("{case}: {entry}"));
                    assert_eq!(at.parse(), Ok(sent), "{case}");
                    sent += len.parse::<usize>().unwrap();
                }
                assert_eq!(sent, bytes.len(), "{case}");
            }
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_file_is_replaced_only_by_a_source_that_can_be_read() {
    bounded(async {
        let block = "b".repeat(UPLOAD_BATCH_BYTES as usize);
        let long = "l".repeat(UPLOAD_BATCH_BYTES as usize + 9);
        for (change, trouble, sent, contents) in [
            // It is opened, but reading it fails, at once or after a byte.
            (Change::None, Some(Trouble::Reading), 0, "new"),
            (Change::Stream, Some(Trouble::Reading), 0, "new"),
            (Change::Stream, Some(Trouble::Reading), 1, "new"),
            (Change::Untold, Some(Trouble::Reading), 1, "new"),
            (Change::Stream, Some(Trouble::Reading), block.len(), &long),
            // It has less or more, though its provider told a length.
            (Change::Stream, Some(Trouble::Shorter), 0, "new"),
            (Change::Stream, Some(Trouble::Shorter), 1, "new"),
            (Change::Stream, Some(Trouble::Shorter), 1, &block),
            (Change::Stream, Some(Trouble::Longer), 0, "new"),
            (Change::Stream, Some(Trouble::Longer), 0, &block),
            // It really is as it was said to be.
            (Change::Stream, None, 0, ""),
            (Change::Stream, None, 0, "new"),
            (Change::Stream, None, 0, &block),
            (Change::Stream, None, 0, &long),
            (Change::Untold, None, 0, "new"),
            (Change::None, None, 0, ""),
            (Change::None, None, 0, "new"),
            (Change::None, None, 0, &block),
            (Change::None, None, 0, &long),
        ] {
            let case = format!(
                "{} {} {trouble:?} {sent} of {}",
                change.streams(),
                change == Change::Untold,
                contents.len()
            );
            let f = Fixture::new();
            fs::write(&f.path, contents).unwrap();
            f.sent.set(sent);
            f.fs.file("/item", b"original");
            let approved = Some(Fs::attrs(&f.fs.node("/item").unwrap()));
            f.files
                .enqueue(1, vec![(f.task(true), approved)], None)
                .unwrap();
            f.trouble.set(trouble);
            let row = f.upload_once(change).await;
            let Some(Node::File { bytes, .. }) = f.fs.node("/item") else {
                panic!("{case}")
            };
            if sent == block.len() {
                // Only a source that is longer than what is read ahead can
                // still break off later. That upload goes on where it was.
                assert_eq!(row.state, moke_domain::CheckpointState::Failed, "{case}");
                assert_eq!(row.done, sent as i64, "{case}");
                assert!(bytes == long.as_bytes()[..sent], "{case}");
            } else if trouble.is_some() {
                assert_eq!(row.state, moke_domain::CheckpointState::Failed, "{case}");
                assert_eq!(f.fs.log(), [""; 0], "{case}");
                assert_eq!(bytes, b"original", "{case}");
            } else {
                assert_eq!(row.state, moke_domain::CheckpointState::Done, "{case}");
                assert!(bytes == contents.as_bytes(), "{case}");
                let writes = contents.len().div_ceil(block.len());
                assert_eq!(f.fs.calls("write"), writes, "{case}");
            }
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn two_versions_of_a_streamed_source_are_never_joined() {
    bounded(async {
        const LEN: usize = 1_700_000;
        let bytes: Vec<u8> = (0..LEN).map(|n| (n % 251) as u8).collect();
        // Its provider may stream it once and hand over a file the next time.
        for (first, then) in [
            (Change::Blocks, Change::Blocks),
            (Change::Blocks, Change::None),
            (Change::None, Change::Blocks),
        ] {
            // The third batch was lost, or the first one already.
            for (broken_after, done) in [(4, 2 * UPLOAD_BATCH_BYTES), (2, 0)] {
                // Nothing changed, or the very first byte, far from the place
                // where it goes on, or one that was never sent.
                for altered in [None, Some(0), Some(LEN - 1)] {
                    let case = format!(
                        "{} {} {done} {altered:?}",
                        first.streams(),
                        then.streams()
                    );
                    let f = Fixture::new();
                    fs::write(&f.path, &bytes).unwrap();
                    f.files
                        .enqueue(1, vec![(f.task(true), None)], None)
                        .unwrap();
                    f.broken_after.set(broken_after);
                    let cut = f.upload_once(first).await;
                    assert_eq!((cut.done, cut.restart), (done, None), "{case}");
                    let (left, log) = (f.fs.node("/item"), f.fs.log());
                    let mut now = bytes.clone();
                    if let Some(at) = altered {
                        now[at] ^= 1;
                        fs::write(&f.path, &now).unwrap();
                    }
                    f.files.retry(1, "id", None, None);
                    let row = f.upload_once(then).await;
                    if altered == Some(0) {
                        assert_eq!(row.state, moke_domain::CheckpointState::Failed, "{case}");
                        assert!(row.restart.is_some(), "{case}");
                        assert_eq!((f.fs.node("/item"), f.fs.log()), (left, log), "{case}");
                    } else {
                        assert_eq!(row.state, moke_domain::CheckpointState::Done, "{case}");
                        assert!(
                            matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == now),
                            "{case}"
                        );
                    }
                }
            }
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn what_was_sent_of_a_streamed_source_is_known_across_attempts() {
    bounded(async {
        const LEN: usize = 1_700_000;
        // With a write whose answer was lost, or a source that was replaced.
        for lost in [true, false] {
            let mut bytes: Vec<u8> = (0..LEN).map(|n| (n % 251) as u8).collect();
            let f = Fixture::new();
            fs::write(&f.path, &bytes).unwrap();
            f.files
                .enqueue(1, vec![(f.task(true), None)], None)
                .unwrap();
            // The provider breaks off again and again, each time a bit later.
            let cut_at = async |at: usize| {
                f.trouble.set(Some(Trouble::Reading));
                f.sent.set(at);
                let row = f.upload_once(Change::Blocks).await;
                f.trouble.set(None);
                assert_eq!((row.done, row.restart), (at as i64, None), "{lost}");
                f.files.retry(1, "id", None, None);
            };
            cut_at(600_000).await;
            if lost {
                // It is sent again, but counts once.
                f.broken_after.set(f.asked.get() + 2);
                let row = f.upload_once(Change::Blocks).await;
                assert_eq!((row.done, row.restart), (600_000, None));
                f.files.retry(1, "id", None, None);
                cut_at(1_200_000).await;
            } else {
                bytes[0] ^= 1;
                fs::write(&f.path, &bytes).unwrap();
                let changed = f.upload_once(Change::Blocks).await;
                assert_eq!(changed.done, 600_000);
                f.files.retry(1, "id", Some(changed.restart.unwrap()), None);
                {
                    let book = f.files.book.lock().unwrap();
                    assert!(book.queue.entries[0].sent.same(&Sent::default()));
                }
                cut_at(700_000).await;
            }
            cut_at(1_300_000).await;
            let row = f.upload_once(Change::Blocks).await;
            assert_eq!(row.state, moke_domain::CheckpointState::Done, "{lost}");
            assert!(
                matches!(f.fs.node("/item"), Some(Node::File { bytes: now, .. }) if now == bytes),
                "{lost}"
            );
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn only_another_place_says_that_the_destination_changed() {
    // Each answer that comes too late takes a minute.
    let test = async {
        for upload in [false, true] {
            // The last question before the only write.
            let last = if upload { 2 } else { 3 };
            for at in 1..=last {
                for (count, change, asked, error) in [
                    (2, Change::None, last + 2, None),
                    (99, Change::None, at + 2, Some(Failure::Interrupted)),
                    (1, Change::Unknown, last + 1, None),
                    (99, Change::Unknown, at + 2, Some(Failure::Interrupted)),
                    (
                        1,
                        Change::Moved,
                        at + 1,
                        Some(Failure::Destination {
                            upload,
                            missing: false,
                        }),
                    ),
                    (99, Change::Cancel, at, None),
                ] {
                    if change == Change::Moved && at > 1 {
                        continue;
                    }
                    let unknown = change == Change::Unknown;
                    let case = format!("{upload} {at} {count} {unknown}");
                    let f = Fixture::new();
                    if upload {
                        fs::write(&f.path, b"abcd").unwrap();
                    } else {
                        f.fs.file("/item", b"abcd");
                    }
                    let row = f.task(upload);
                    f.files.enqueue(1, vec![(row, None)], None).unwrap();
                    f.late.set((at, at + count - 1));
                    let row = f.upload_once(change).await;
                    assert_eq!(row.error, error, "{case}");
                    assert_eq!(f.asked.get(), asked, "{case}");
                    let written = if upload {
                        match f.fs.node("/item") {
                            Some(Node::File { bytes, .. }) => bytes,
                            _ => vec![],
                        }
                    } else {
                        fs::read(&f.path).unwrap_or_default()
                    };
                    let done = row.state == moke_domain::CheckpointState::Done;
                    assert_eq!(done, error.is_none() && change != Change::Cancel, "{case}");
                    assert_eq!(written, if done { &b"abcd"[..] } else { b"" }, "{case}");
                }
            }
        }
    };
    tokio::time::timeout(Duration::from_secs(3600), test)
        .await
        .unwrap();
}

/// A new task over four bytes, and the first question it asks the server.
fn fresh(upload: bool) -> (Fixture, &'static str) {
    let f = Fixture::new();
    if upload {
        fs::write(&f.path, b"abcd").unwrap();
    } else {
        f.fs.file("/item", b"abcd");
    }
    let row = f.task(upload);
    f.files.enqueue(1, vec![(row, None)], None).unwrap();
    (f, if upload { "lstat" } else { "stat" })
}

#[tokio::test(start_paused = true)]
async fn an_attempt_begins_again_once_if_the_network_fails_before_its_first_answer() {
    use moke_domain::CheckpointState::{Cancelled, Done, Failed};
    let dial = |error| Dialed {
        error,
        host: false,
        dial: None,
    };
    let unreachable = || SshError::Io {
        kind: moke_ssh::IoKind::Unreachable,
    };
    let denied = || SshError::Sftp { status: 3 };
    let refused = || SshError::Protocol {
        reason: String::new(),
    };
    bounded(async {
        for upload in [false, true] {
            // What a transfer asks when nothing is wrong.
            let all = if upload { 2 } else { 3 };
            // The dials that fail, the first questions that do, then how
            // often each was tried and how the attempt ended.
            for (dials, questions, change, dialed, asked, state) in [
                (vec![], vec![], Change::None, 1, all, Done),
                (vec![unreachable()], vec![], Change::None, 2, all, Done),
                (vec![], vec![reset()], Change::None, 2, all + 1, Done),
                (vec![unreachable(); 2], vec![], Change::None, 2, 0, Failed),
                (vec![], vec![reset(); 2], Change::None, 2, 2, Failed),
                (
                    vec![unreachable()],
                    vec![reset()],
                    Change::None,
                    2,
                    1,
                    Failed,
                ),
                // An answer, or something other than the network.
                (vec![], vec![denied()], Change::None, 1, 1, Failed),
                (vec![], vec![refused()], Change::None, 1, 1, Failed),
                (vec![refused()], vec![], Change::None, 1, 0, Failed),
                (vec![SshError::Callback], vec![], Change::None, 1, 0, Failed),
                (
                    vec![SshError::AuthFailed],
                    vec![],
                    Change::None,
                    1,
                    0,
                    Failed,
                ),
                // Nor is a user asked for another approval.
                (vec![SshError::AuthInput], vec![], Change::None, 1, 0, Failed),
                // The task leads elsewhere by now.
                (vec![unreachable()], vec![], Change::Moved, 1, 0, Failed),
                (vec![], vec![reset()], Change::Moved, 1, 1, Failed),
            ] {
                let case = format!("{upload} {dials:?} {questions:?} {}", change == Change::Moved);
                let (f, ask) = fresh(upload);
                for error in dials {
                    f.fs.fail_dial(dial(error));
                }
                for error in questions {
                    f.fs.fail(ask, error);
                }
                let row = f.dial_once(change).await;
                assert_eq!(row.state, state, "{case}");
                assert_eq!(
                    (f.fs.calls("connect"), f.fs.calls(ask)),
                    (dialed, asked),
                    "{case}"
                );
                assert_eq!(f.fs.connections(), f.fs.aborts(), "{case}");
                if state == Done {
                    assert_eq!(fs::read(&f.path).unwrap(), b"abcd", "{case}");
                    assert!(
                        matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == b"abcd"),
                        "{case}"
                    );
                } else {
                    // Not a byte was written, here or there.
                    assert_eq!((f.fs.calls("open"), f.fs.log()), (0, vec![]), "{case}");
                    assert_eq!(f.path.exists(), upload, "{case}");
                    let moved = (change == Change::Moved).then(|| row.changed());
                    assert_eq!(
                        row.error,
                        moved.or(Some(Failure::Interrupted)),
                        "{case}"
                    );
                }
            }

            // Nothing after the first answer begins again.
            let (f, ask) = fresh(upload);
            f.fs.fail(if upload { "write" } else { "read" }, reset());
            assert_eq!(f.dial_once(Change::None).await.state, Failed);
            let asked = if upload { 1 } else { 3 };
            assert_eq!((f.fs.calls("connect"), f.fs.calls(ask)), (1, asked));
            assert_eq!(f.fs.calls("write"), usize::from(upload));

            // Another machine is there the second time, whether or not the
            // task was already known to be for the first.
            for known in [true, false] {
                let (mut f, ask) = fresh(upload);
                if !known {
                    let old = Row {
                        server: None,
                        ..f.task(upload)
                    };
                    f.files = Registry::default();
                    f.files.start_queue("").unwrap();
                    let mut book = f.files.book.lock().unwrap();
                    book.queue.restore(1, vec![], None, false);
                    book.queue.add(f.task(upload), None, None, true);
                    book.queue.entries[0].row = old;
                }
                f.fs.fail(ask, reset());
                let remote = f.fs.clone();
                f.fs.stall(ask, move || remote.host_keys(server("second")));
                let row = f.dial_once(Change::None).await;
                assert_eq!(row.error, Some(Failure::OtherServer));
                assert_eq!(row.server, Some(server("first")));
                assert_eq!((f.fs.calls("connect"), f.fs.calls(ask)), (2, 1));
            }

            let (f, ask) = fresh(upload);
            f.fs.hold(ask);
            let (row, ()) = tokio::join!(f.dial_once(Change::None), async {
                f.fs.entered(ask, 1).await;
                f.files
                    .command(1, super::super::queue::Command::Cancel { id: "id".into() });
            });
            assert_eq!((f.fs.calls("connect"), row.state), (1, Cancelled));
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_attempt_that_renamed_a_file_does_not_begin_again() {
    bounded(async {
        let f = Fixture::new();
        f.approve_new_source().await;
        // It is not known whether the rename at the end was done.
        let (job, _, _) = f.cancel_replacement_at("rename", None).await;
        f.files.book.lock().unwrap().targets.exit(&job.ticket);
        f.files.cancel(root(2));
        assert!(f.files.drain(root(2)).await);
        f.files.retry(1, "id", None, None);
        let restart = f.dial_once(Change::NewSource).await.restart;
        assert!(restart.is_some());
        f.files.retry(1, "id", restart, None);
        let calls = |f: &Fixture| ["connect", "rename", "lstat", "write"].map(|op| f.fs.calls(op));
        let before = calls(&f);
        // The file is moved out of the way before the first question.
        f.fs.fail("lstat", reset());
        let row = f.dial_once(Change::NewSource).await;
        assert_eq!(row.state, moke_domain::CheckpointState::Failed);
        let [connects, renames, asked, writes] = before;
        assert_eq!(calls(&f), [connects + 1, renames + 1, asked + 1, writes]);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn failed_restart_cannot_replay_a_previous_source_version() {
    bounded(async {
        let f = Fixture::new();
        f.approve_new_source().await;
        f.fs.fail("write", reset());
        let failed = f.upload_once(Change::NewSource).await;
        assert_eq!(failed.state, moke_domain::CheckpointState::Failed);
        assert_eq!(f.fs.calls("write"), 2);
        assert_eq!(f.fs.calls("rename"), 0);
        let truncations = f.fs.calls("set_len");
        f.files.retry(1, "id", None, None);
        let again = f.upload_once(Change::NewSource).await;
        assert_eq!(
            (f.fs.calls("set_len"), f.fs.calls("write"), again.state),
            (truncations, 2, moke_domain::CheckpointState::Failed)
        );
        assert_eq!(
            again.error,
            Some(Failure::Result(ResultKind::NeedsConfirmation))
        );
        f.files.retry(1, "id", Some(again.restart.unwrap()), None);
        assert_eq!(
            f.upload_once(Change::NewSource).await.state,
            moke_domain::CheckpointState::Done
        );
        assert_eq!(f.fs.calls("rename"), 1);
        assert!(matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == b"bbbb"));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn first_replay_rechecks_the_prefix_after_route_resolution() {
    bounded(async {
        let f = Fixture::new();
        f.lose_first_reply().await;
        f.files.retry(1, "id", None, None);
        let writes = f.fs.calls("write");
        let result = f.upload_once(Change::SameAttributes).await;
        assert_eq!((f.fs.calls("set_len"), f.fs.calls("write")), (0, writes));
        assert_eq!(
            result.error,
            Some(Failure::Result(ResultKind::NeedsConfirmation))
        );
        assert!(matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == b"aaax"));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn first_replay_uses_one_read_write_handle_for_a_matching_prefix() {
    bounded(async {
        let f = Fixture::new();
        f.lose_first_reply().await;
        f.fs.file("/item", b"aa");
        f.files.retry(1, "id", Some(99), None);
        f.files.retry(1, "id", None, None);
        let opened = f.fs.handles().0;
        let result = f.upload_once(Change::None).await;
        assert_eq!(result.state, moke_domain::CheckpointState::Done);
        assert_eq!(f.fs.handles().0, opened + 1);
        assert_eq!(f.fs.calls("read"), 1);
        assert_eq!(f.fs.calls("set_len"), 1);
        assert!(matches!(f.fs.node("/item"), Some(Node::File{bytes,..}) if bytes == b"aaaa"));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn an_upload_goes_only_to_the_folder_it_was_selected_for() {
    bounded(async {
        // By the path that was shown, and by that of the folder itself. The
        // link is pointed elsewhere, or takes its place, while the file waits.
        for path in ["/srv/current", "/srv/a"] {
            for turned in [false, true] {
                let f = Fixture::new();
                fs::write(&f.path, b"text").unwrap();
                for dir in ["/srv/a", "/srv/b"] {
                    f.fs.dir(dir);
                }
                f.fs.link("/srv/current", "/srv/a");
                let row = Row {
                    path: format!("{path}/item"),
                    folder: Some("/srv/a".into()),
                    ..f.task(true)
                };
                f.files.enqueue(1, vec![(row, None)], None).unwrap();
                if turned {
                    f.fs.link(path, "/srv/b");
                }
                let row = f.upload_once(Change::None).await;
                let made = |dir: &str| f.fs.node(&format!("{dir}/item")).is_some();
                let ended = (row.error, made("/srv/a"), made("/srv/b"));
                let other = Some(Failure::OtherFolder);
                let expected = if turned {
                    (other, false, false)
                } else {
                    (None, true, false)
                };
                assert_eq!(ended, expected, "{path}");
            }
        }
        // While the source is made ready, before anything is opened to write:
        // a new file, one that is there, the rest of one, and a new one that is
        // to take the place of another.
        for (exists, source) in [
            (false, Change::None),
            (true, Change::None),
            (false, Change::Stream),
            (true, Change::Stream),
        ] {
            let f = Fixture::new();
            fs::write(&f.path, b"text").unwrap();
            for dir in ["/srv/a", "/srv/b"] {
                f.fs.dir(dir);
                if exists {
                    f.fs.file(&format!("{dir}/item"), b"old");
                }
            }
            f.fs.link("/srv/current", "/srv/a");
            let row = Row {
                path: "/srv/current/item".into(),
                folder: Some("/srv/a".into()),
                ..f.task(true)
            };
            let replace = f.fs.attrs_of("/srv/a/item");
            f.files.enqueue(1, vec![(row, replace)], None).unwrap();
            f.meanwhile
                .set(Some(|fs| fs.link("/srv/current", "/srv/b")));
            let row = f.upload_once(source).await;
            assert_eq!(row.error, Some(Failure::OtherFolder), "{exists}");
            assert_eq!((f.opened.get(), f.fs.calls("open")), (1, 0), "{exists}");
            for dir in ["/srv/a", "/srv/b"] {
                let old = match f.fs.node(&format!("{dir}/item")) {
                    Some(Node::File { bytes, .. }) => bytes == b"old",
                    None => !exists,
                    _ => false,
                };
                assert!(old, "{dir} {exists}");
            }
        }
        for change in [Change::None, Change::NewSource] {
            let f = Fixture::new();
            if change == Change::None {
                f.lose_first_reply().await;
                f.files.retry(1, "id", None, None);
            } else {
                f.approve_new_source().await;
            }
            let opened = f.fs.calls("open");
            f.meanwhile.set(Some(|fs| {
                fs.fail("canonicalize", SshError::Sftp { status: 2 })
            }));
            let row = f.upload_once(change).await;
            assert_eq!(row.error, Some(Failure::OtherFolder));
            assert_eq!(f.fs.calls("open"), opened);
        }
        // It is asked again right before a file takes the place of another.
        let f = Fixture::new();
        f.approve_new_source().await;
        let next = f.fs.calls("chmod") + 1;
        f.fs.hold("chmod");
        let (row, ()) = tokio::join!(f.upload_once(Change::NewSource), async {
            f.fs.entered("chmod", next).await;
            f.fs.fail("canonicalize", SshError::Sftp { status: 2 });
            f.fs.release("chmod");
        });
        assert_eq!(row.error, Some(Failure::OtherFolder));
        assert!(matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == b"aaaa"));
        // The new file is taken away again.
        assert_eq!(f.fs.calls("remove"), 1);
    })
    .await;
}

/// A file that takes the place of another belongs to a group of its own. Until
/// it has that of the other one, nobody but its owner may read it.
#[tokio::test(start_paused = true)]
async fn a_replacement_lets_no_other_group_in() {
    bounded(async {
        for (hidden, allowed, owner, mode) in [
            (false, true, (UID, 50), 0o640),
            (false, false, (UID, 9), 0o600),
            (true, false, (UID, 9), 0o600),
        ] {
            let f = Fixture::new();
            if hidden {
                f.fs.hide_owners();
            }
            f.lose_first_reply().await;
            f.fs.put(
                "/item",
                Node::File {
                    bytes: b"aaaa".into(),
                    mode: 0o640,
                    mtime: 100,
                },
            );
            f.fs.own("/item", (UID, 50));
            f.fs.group_new_files(9, allowed);
            fs::write(&f.path, b"bbbb").unwrap();
            f.files.retry(1, "id", None, None);
            let approval = f.upload_once(Change::NewSource).await.restart;
            f.files.retry(1, "id", approval, None);
            let before = f.fs.log().len();
            let replaced = f.upload_once(Change::NewSource).await;
            assert_eq!(replaced.state, moke_domain::CheckpointState::Done);
            let attrs = f.fs.attrs_of("/item").unwrap();
            assert_eq!(attrs.uid.zip(attrs.gid), Some(owner));
            assert_eq!(attrs.mode, Some(0o100000 | mode));
            let Some(Node::File { bytes, .. }) = f.fs.node("/item") else {
                panic!()
            };
            assert_eq!(bytes, b"bbbb");
            let log = f.fs.log().split_off(before);
            let order = log.iter().map(|l| l.split(' ').next().unwrap());
            let steps = ["create", "chown", "write", "chmod", "rename"];
            let steps = steps.into_iter().filter(|s| allowed || *s != "chown");
            assert!(order.eq(steps), "{log:?}");
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn cancelling_a_replacement_cleans_only_an_uncommitted_temporary() {
    bounded(async {
        for op in ["write", "chmod", "rename"] {
            let f = Fixture::new();
            f.approve_new_source().await;
            let (job, tmp, _) = f.cancel_replacement_at(op, None).await;
            if op == "rename" {
                let mut b = f.files.book.lock().unwrap();
                b.targets.exit(&job.ticket);
                let key = Key::remote(
                    job.row.destination.clone().unwrap(),
                    "first".into(),
                    "/item",
                );
                b.targets.claim(&key, &job.ticket).unwrap();
                let source = b.targets.held(&job.ticket).unwrap().rename().unwrap();
                assert_eq!(source, tmp);
                assert!(f.fs.node(source).is_some());
                assert_eq!(f.fs.calls("remove"), 0);
            } else if op == "write" {
                // No complete content evidence was collected for a partial upload.
                assert!(f.fs.node(&tmp).is_some());
                assert_eq!(f.fs.calls("remove"), 0);
            } else {
                assert_eq!(f.fs.node(&tmp), None);
                assert_eq!(f.fs.calls("remove"), 1);
            }
        }
    })
    .await;
}

fn server(key: &str) -> HostKeys {
    HostKeys {
        target: key.into(),
        jump: None,
    }
}

#[tokio::test(start_paused = true)]
async fn a_task_stays_with_the_server_it_was_made_for() {
    bounded(async {
        for upload in [false, true] {
            let f = Fixture::new();
            let mut row = f.task(upload);
            if upload {
                fs::write(&f.path, b"abcd").unwrap();
            } else {
                f.fs.file("/item", b"abcd");
                fs::write(&f.path, b"ab").unwrap();
                row.uri = f.path.display().to_string();
                row.done = 2;
                row.size = Some(4);
                row.modified = Some(100);
                row.verified = Some(true);
            }
            let before = row.clone();
            f.files.enqueue(1, vec![(row, None)], None).unwrap();
            for _ in 0..2 {
                // Another machine holds the same name, or has it free.
                f.fs.host_keys(server("second"));
                let kept = f.upload_once(Change::None).await;
                assert_eq!(kept.state, moke_domain::CheckpointState::Failed);
                assert_eq!(kept.error, Some(Failure::OtherServer));
                // Nothing but the right server helps, so nothing else is offered.
                assert_eq!((kept.restart, &kept.server), (None, &before.server));
                assert_eq!((kept.done, &kept.uri), (before.done, &before.uri));
                for op in ["lstat", "stat", "open", "read", "write", "rename", "remove"] {
                    assert_eq!(f.fs.calls(op), 0, "{op}");
                }
                f.files.retry(1, "id", None, None);
            }
            f.fs.host_keys(server("first"));
            let done = f.upload_once(Change::None).await;
            assert_eq!(
                done.state,
                moke_domain::CheckpointState::Done,
                "{:?}",
                done.error
            );
            assert_eq!(fs::read(&f.path).unwrap(), b"abcd");
            assert!(
                matches!(f.fs.node("/item"), Some(Node::File { bytes, .. }) if bytes == b"abcd")
            );
        }
    })
    .await;
}

#[test]
fn a_login_is_let_pass_only_for_a_known_server() {
    let to = |id: &str, revision, config: RouteNetworkConfig| EffectiveTarget {
        network: Some(moke_domain::RouteNetwork {
            id: id.into(),
            revision,
            config,
        }),
        ..target()
    };
    let tailnet = |control_url: &str| RouteNetworkConfig::Tailscale {
        control_url: control_url.into(),
    };
    let proxy = || RouteNetworkConfig::Proxy {
        proxy_type: "HTTP".into(),
        host: "proxy".into(),
        port: 80,
    };
    let made = |target: &EffectiveTarget, server| Row {
        destination: Some(transfer_destination(
            target.host.endpoint.clone(),
            None,
            target.network.as_ref(),
        )),
        server,
        ..row("id")
    };
    let known = || Some(server("first"));
    let before = to("net", 1, tailnet(""));
    assert!(authorized(
        &made(&before, known()),
        &to("net", 2, tailnet(""))
    ));
    assert!(!authorized(
        &made(&before, None),
        &to("net", 2, tailnet(""))
    ));
    assert!(authorized(&made(&before, None), &before));
    let mut port = to("net", 2, tailnet(""));
    port.host.endpoint.port = 23;
    for other in [
        to("other", 1, tailnet("")),
        to("net", 2, tailnet("https://control.example")),
        to("net", 1, proxy()),
        target(),
        port,
    ] {
        assert!(!authorized(&made(&before, known()), &other), "{other:?}");
    }
    let changed = to("net", 2, proxy());
    assert!(!authorized(
        &made(&to("net", 1, proxy()), known()),
        &changed
    ));
}

#[tokio::test(start_paused = true)]
async fn an_old_record_takes_the_first_server_it_reaches() {
    bounded(async {
        let mut f = Fixture::new();
        f.fs.file("/item", b"abcd");
        let old = Row {
            server: None,
            ..f.task(false)
        };
        f.files = Registry::default();
        f.files.start_queue("").unwrap();
        f.files
            .book
            .lock()
            .unwrap()
            .queue
            .restore(1, vec![old], None, false);
        let once = async |keys: HostKeys| {
            f.fs.host_keys(keys);
            f.files.retry(1, "id", None, None);
            f.upload_once(Change::None).await
        };
        // Known are all hops, or it is nobody in particular.
        let kept = once(server("")).await;
        assert_eq!(kept.server, None);
        assert_eq!(kept.error, Some(Failure::Result(ResultKind::Unverifiable)));
        assert_eq!(f.fs.calls("stat"), 0);
        // It is known from then on, however the attempt ends.
        f.fs.fail("open", reset());
        assert_eq!(once(server("first")).await.server, Some(server("first")));
        let saved = f.files.book.lock().unwrap().queue.checkpoint().unwrap().1;
        assert_eq!(saved[0].server, Some(server("first")));
        assert_eq!(
            once(server("second")).await.error,
            Some(Failure::OtherServer)
        );
        let done = once(server("first")).await;
        assert_eq!(done.state, moke_domain::CheckpointState::Done);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn what_one_machine_left_unsettled_is_not_settled_on_the_next() {
    bounded(async {
        let f = Fixture::new();
        f.approve_new_source().await;
        let (job, tmp, _) = f.cancel_replacement_at("rename", None).await;
        f.files.book.lock().unwrap().targets.exit(&job.ticket);
        f.files.cancel(root(2));
        assert!(f.files.drain(root(2)).await);
        // The next machine at the address holds the same names.
        f.fs.host_keys(server("second"));
        let next = Row {
            id: "next".into(),
            server: Some(server("second")),
            ..f.task(true)
        };
        f.files.enqueue(1, vec![(next, None)], None).unwrap();
        let shown = |f: &Fixture| f.files.snapshot(1).unwrap().rows.remove(1);
        f.upload_once(Change::None).await;
        let restart = shown(&f).restart;
        assert!(restart.is_some());
        f.files.retry(1, "next", restart, None);
        let before = f.fs.calls("rename");
        f.upload_once(Change::None).await;
        assert_eq!(shown(&f).state, moke_domain::CheckpointState::Done);
        assert_eq!(f.fs.calls("rename"), before);
        assert!(f.fs.node(&tmp).is_some());
        let mut b = f.files.book.lock().unwrap();
        let destination = job.row.destination.clone().unwrap();
        b.targets
            .claim(
                &Key::remote(destination, "first".into(), "/item"),
                &job.ticket,
            )
            .unwrap();
        assert_eq!(b.targets.held(&job.ticket).unwrap().rename(), Some(&*tmp));
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn cancellation_preserves_replacements_even_with_matching_attributes() {
    bounded(async {
        let mut removals = Vec::new();
        for (bytes, mode, mtime) in [
            (b"another file".as_slice(), 0o644, 100),
            (b"cccc", 0o600, 200),
            (b"cccc", 0o644, 200),
        ] {
            let f = Fixture::new();
            f.approve_new_source().await;
            let replacement = Node::File {
                bytes: bytes.to_vec(),
                mode,
                mtime,
            };
            let (_, tmp, _) = f
                .cancel_replacement_at("chmod", Some(replacement.clone()))
                .await;
            removals.push((f.fs.calls("remove"), f.fs.node(&tmp) == Some(replacement)));
        }
        assert_eq!(removals, [(0, true); 3]);
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_stalled_temporary_removal_has_a_deadline() {
    bounded(async {
        for op in ["read", "remove"] {
            let f = Fixture::new();
            f.approve_new_source().await;
            f.fs.hold(op);
            let (_, tmp, elapsed) = f.cancel_replacement_at("chmod", None).await;
            f.fs.release(op);
            assert_eq!(f.fs.calls(op), 1);
            assert_eq!(f.fs.calls("remove"), usize::from(op == "remove"));
            assert_eq!(elapsed, Duration::from_secs(3));
            assert!(f.fs.node(&tmp).is_some());
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_late_final_lstat_cannot_start_temporary_removal() {
    use std::{future::poll_fn, task::Poll};

    bounded(async {
        for (seconds, removals) in [(2, 1), (4, 0), (3, 0)] {
            let fs = Fs::new();
            let conn = connect_owned(&Owner::default(), &fs.connector(), &Stop::default())
                .await
                .unwrap();
            let path = "/temporary";
            fs.file(path, b"data");
            let mut digest = TransferDigest::default();
            digest.update(b"data");
            let tmp = Temporary {
                path: path.into(),
                before_close: conn.stat(path).await.unwrap(),
                digest: digest.finish(),
                chmod: None,
            };
            fs.stall("close", {
                let fs = fs.clone();
                move || fs.hold("lstat")
            });
            let mut cleanup = std::pin::pin!(tmp.cleanup(&*conn));
            poll_fn(|cx| {
                assert!(cleanup.as_mut().poll(cx).is_pending());
                if fs.calls("lstat") == 2 {
                    Poll::Ready(())
                } else {
                    Poll::Pending
                }
            })
            .await;
            // Do not poll the timeout until both the reply and (at or
            // beyond the deadline) the timer are ready.
            tokio::time::advance(Duration::from_secs(seconds)).await;
            fs.release("lstat");
            cleanup.await;
            assert_eq!(fs.calls("remove"), removals, "after {seconds}s");
            assert_eq!(fs.node(path).is_some(), removals == 0);
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn temporary_cleanup_checks_the_last_byte_across_multiple_batches() {
    bounded(async {
        for replace in [false, true] {
            let f = Fixture::new();
            f.approve_new_source().await;
            let mut bytes = vec![b'b'; UPLOAD_BATCH_BYTES as usize + 1];
            fs::write(&f.path, &bytes).unwrap();
            *bytes.last_mut().unwrap() = b'c';
            let replacement = replace.then_some(Node::File {
                bytes,
                mode: 0o600,
                mtime: 200,
            });
            let (_, tmp, _) = f.cancel_replacement_at("chmod", replacement).await;
            assert_eq!(f.fs.calls("remove"), usize::from(!replace));
            assert_eq!(f.fs.node(&tmp).is_some(), replace);
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_download_goes_on_only_with_the_file_it_left() {
    use super::super::queue::Command;
    const BLOCK: usize = 128 * 1024;
    /// What happens to the file after the first attempt, or during the next.
    #[derive(Clone, Copy, PartialEq, Debug)]
    enum Between {
        Nothing,
        /// Its first byte, far from the place where it goes on.
        Changed,
        /// The same after all of it was there, but closing it had failed.
        Finished,
        During,
        /// Something was added to it between two writes.
        Longer,
        /// It is shorter, but what is left is right.
        Shorter,
        /// The app was killed while it wrote more, after it had noted this.
        Killed,
        /// Its time is only as exact as the file system keeps it.
        Rounded,
        /// An earlier version noted nothing.
        Unknown,
    }
    bounded(async {
        let source: Vec<u8> = (0..3 * BLOCK + 9).map(|n| (n % 251) as u8).collect();
        for between in [
            Between::Nothing,
            Between::Changed,
            Between::Finished,
            Between::During,
            Between::Longer,
            Between::Shorter,
            Between::Killed,
            Between::Rounded,
            Between::Unknown,
        ] {
            let case = format!("{between:?}");
            let f = Fixture::new();
            f.fs.file("/item", &source);
            f.files
                .enqueue(1, vec![(f.task(false), None)], None)
                .unwrap();
            let blocks = if between == Between::Finished { 4 } else { 1 };
            let breaks = f.fs.clone();
            f.fs.after("read", blocks, move || breaks.fail("read", reset()));
            let first = f.download_once().await;
            assert_eq!(first.state, moke_domain::CheckpointState::Failed, "{case}");
            assert!(first.left.is_some(), "{case}");

            let touch = |path: &std::path::Path| {
                let mut bytes = fs::read(path).unwrap();
                bytes[0] ^= 1;
                fs::write(path, bytes).unwrap();
                later(path);
            };
            match between {
                Between::Changed | Between::Finished => touch(&f.path),
                Between::Shorter => {
                    let bytes = fs::read(&f.path).unwrap();
                    fs::write(&f.path, &bytes[..BLOCK / 2]).unwrap();
                    later(&f.path);
                }
                Between::Killed => {
                    fs::write(&f.path, &source[..2 * BLOCK]).unwrap();
                    later(&f.path);
                }
                Between::Rounded => {
                    let time = first.left.unwrap().modified as u64 / 1_000_000_000;
                    let time = std::time::UNIX_EPOCH + Duration::from_secs(time);
                    let file = fs::File::options().write(true).open(&f.path).unwrap();
                    file.set_modified(time).unwrap();
                }
                _ => (),
            }
            if between == Between::Unknown {
                f.files.book.lock().unwrap().queue.entries[0].row.left = None;
            }
            // The sample is read first, and then the next block.
            let path = f.path.clone();
            if between == Between::During {
                f.fs.after("read", 2, move || touch(&path));
            } else if between == Between::Longer {
                // What is added is right, so the end of the file does not tell.
                let more = source[..3 * BLOCK].to_vec();
                f.fs.after("read", 2, move || {
                    touch(&path);
                    let mut bytes = fs::read(&path).unwrap();
                    bytes.extend_from_slice(&more[bytes.len()..]);
                    fs::write(&path, bytes).unwrap();
                });
            }
            f.files.retry(1, "id", None, None);
            let before = fs::read(&f.path).unwrap();
            let next = f.download_once().await;
            let now = fs::read(&f.path).unwrap();
            if matches!(
                between,
                Between::Changed
                    | Between::Finished
                    | Between::During
                    | Between::Longer
                    | Between::Shorter
            ) {
                assert!(next.restart.is_some(), "{case}");
                // Removing the task is not to say that the file goes with it.
                assert_eq!((next.left, next.verified), (None, Some(false)), "{case}");
                assert_eq!(next.state, moke_domain::CheckpointState::Failed, "{case}");
                if matches!(between, Between::During | Between::Longer) {
                    let blocks = if between == Between::During { 2 } else { 3 };
                    assert_eq!(
                        (now[0], now.len()),
                        (source[0] ^ 1, blocks * BLOCK),
                        "{case}"
                    );
                } else {
                    assert_eq!(now, before, "{case}");
                }
                // Nor does it go on after the list was read again.
                let rows = f.files.book.lock().unwrap().queue.checkpoint().unwrap().1;
                f.files.stop_queue(1);
                let run = f.files.start_queue("").unwrap();
                f.files
                    .book
                    .lock()
                    .unwrap()
                    .queue
                    .restore(run, rows, None, false);
                f.files.retry(run, "id", None, None);
                let again = f.download_once().await;
                assert!(again.restart.is_some(), "{case}");
                assert_eq!(fs::read(&f.path).unwrap(), now, "{case}");
                f.files.command(run, Command::Remove { id: "id".into() });
            } else {
                assert_eq!(next.state, moke_domain::CheckpointState::Done, "{case}");
                assert!(now == source, "{case}");
            }
        }
    })
    .await;
}

/// Not every file system tells two writes in a row apart.
fn later(path: &std::path::Path) {
    let later = std::time::SystemTime::now() + Duration::from_secs(1);
    let file = fs::File::options().write(true).open(path).unwrap();
    file.set_modified(later).unwrap();
}

/// What the host answers about a file that is really there.
fn look(path: &std::path::Path) -> Answer {
    let found = fs::File::open(path).ok().and_then(|file| version(&file));
    Answer::Stat {
        size: None,
        modified: found.map(|v| v.modified),
        length: found.map(|v| v.length),
    }
}

#[tokio::test(start_paused = true)]
async fn a_file_that_anything_else_wrote_to_is_not_deleted_with_its_task() {
    const BLOCK: usize = 128 * 1024;
    /// Who writes to the file besides the task, and when.
    #[derive(Clone, Copy, PartialEq, Debug)]
    enum Other {
        Nobody,
        /// Before the first byte was there, or while the second block came.
        First,
        During,
        /// Once the task had failed, or before it is taken up again.
        Shorter,
        Same,
        Resumed,
    }
    bounded(async {
        let source: Vec<u8> = (0..3 * BLOCK + 9).map(|n| (n % 251) as u8).collect();
        for (other, blocks, again) in [
            // It fails before the first block, after it, and once more.
            (Other::Nobody, 0, false),
            (Other::Nobody, 1, false),
            (Other::Nobody, 2, true),
            (Other::First, 1, false),
            (Other::During, 2, false),
            (Other::Shorter, 1, false),
            (Other::Same, 1, false),
            (Other::Resumed, 1, true),
        ] {
            let case = format!("{other:?} {blocks} {again}");
            let mut f = Fixture::new();
            let dir = f.path.parent().unwrap().to_owned();
            f.path = dir.join("1");
            let list = |before, rows| {
                f.files.stop_queue(before);
                let run = f.files.start_queue(&format!("{}/", dir.display())).unwrap();
                let mut book = f.files.book.lock().unwrap();
                book.queue.restore(run, rows, None, false);
                run
            };
            let run = list(1, vec![]);
            f.fs.file("/item", &source);
            let task = f.task(false);
            f.files.enqueue(run, vec![(task, None)], None).unwrap();
            // Something else changes a byte, and not how many there are.
            let touch = |path: PathBuf| {
                move || {
                    let mut bytes = fs::read(&path).unwrap();
                    match bytes.first_mut() {
                        Some(byte) => *byte ^= 1,
                        None => bytes.push(1),
                    }
                    fs::write(&path, bytes).unwrap();
                    later(&path);
                }
            };
            let mut next = None;
            for attempt in 0..1 + u8::from(again) {
                // The connection breaks after so many blocks.
                fn cut(fs: Arc<Fs>, after: u32, mut other: Vec<(u32, Box<dyn FnOnce() + Send>)>) {
                    let next = fs.clone();
                    fs.stall("read", move || {
                        if other.last().is_some_and(|(at, _)| *at == after) {
                            (other.pop().unwrap().1)()
                        }
                        match after {
                            0 => next.fail("read", reset()),
                            _ => cut(next, after - 1, other),
                        }
                    });
                }
                let mut others: Vec<(u32, Box<dyn FnOnce() + Send>)> = vec![];
                match other {
                    Other::First => others.push((blocks, Box::new(touch(f.path.clone())))),
                    Other::During => others.push((blocks - 1, Box::new(touch(f.path.clone())))),
                    _ => (),
                }
                if attempt == 1 {
                    if other == Other::Resumed {
                        touch(f.path.clone())();
                    }
                    // The sample before the place where it goes on is read first.
                    cut(f.fs.clone(), 2, others);
                } else {
                    cut(f.fs.clone(), blocks, others);
                }
                let job = next.take().or_else(|| f.files.claim_task(run)).unwrap();
                let owner = f.files.accept_attempt(&job.ticket, root(2), None).unwrap();
                let conn = connect_owned(&owner, &f.fs.connector(), &Stop::default())
                    .await
                    .unwrap();
                let work = f.attempt(&job, &owner);
                let (result, _) = f.drive(Change::None, work.execute(&*conn)).await;
                assert!(result.is_err(), "{case}");
                settle(&f.files, &job.ticket, Err(Failure::Interrupted), None);
                f.files.cancel(root(2));
                assert!(f.files.drain(root(2)).await);
                if again && attempt == 0 {
                    // It is taken up while the first one still has the file.
                    f.files.retry(run, "id", None, None);
                    next = f.files.claim_task(run);
                } else if !again {
                    // What it leaves is only known once it let go of it.
                    let leftovers = f.files.snapshot(run).unwrap().leftovers;
                    assert_eq!(leftovers.get("id"), Some(&Leftover::Kept), "{case}");
                }
                leave(&f.files, &job.ticket, &work.written);
            }
            match other {
                Other::Shorter => fs::write(&f.path, b"somebody's").unwrap(),
                Other::Same => touch(f.path.clone())(),
                _ => (),
            }
            let left = fs::read(&f.path).unwrap();
            // What is known has to be the same after the list was read again.
            let mut rows = f.files.book.lock().unwrap().queue.checkpoint().unwrap().1;
            rows[0].error = None;
            let saved = checkpoint::encode(&rows);
            let rows = checkpoint::decode(saved.as_bytes(), "").unwrap().rows;
            let run = list(run, rows);
            let discard = match f.files.begin_discard(run, "id") {
                Ok(discard) => discard,
                Err(kept) => {
                    assert_eq!(kept, Discarded::Unchanged, "{case}");
                    let known = [Other::First, Other::During, Other::Resumed];
                    assert!(known.contains(&other), "{case}");
                    continue;
                }
            };
            let port = &f.local.port;
            let host = async {
                loop {
                    let (id, call) = taken(port).await;
                    let answer = match (call, look(&f.path)) {
                        (TransferCall::Measure { .. }, now) => now,
                        (TransferCall::Discard { length, modified, .. }, now) => {
                            assert!(
                                matches!(now, Answer::Stat { length: l, modified: m, .. } if (l, m) == (Some(length), Some(modified)))
                            );
                            fs::remove_file(&f.path).unwrap();
                            Answer::Done
                        }
                        _ => panic!("unexpected call"),
                    };
                    port.host_answer(id, answer).await.unwrap();
                }
            };
            let ended = tokio::select! {
                ended = delete(&f.files, port, root(9), discard) => ended,
                () = host => unreachable!(),
            };
            if other == Other::Nobody {
                assert_eq!(ended, Discarded::Deleted, "{case}");
                assert!(!f.path.exists(), "{case}");
            } else {
                assert_eq!(ended, Discarded::Kept, "{case}");
                assert_eq!(fs::read(&f.path).unwrap(), left, "{case}");
            }
            assert!(f.files.snapshot(run).unwrap().rows.is_empty(), "{case}");
        }
    })
    .await;
}

const OWNED: &str = "content://media/external/downloads/1";
/// A queue holding `a`, a failed download that left 2 of 4 bytes, and `b`.
fn failures() -> (Arc<Registry>, Port, u64) {
    let files = Arc::new(Registry::default());
    let run = files
        .start_queue("content://media/external/downloads/")
        .unwrap();
    let failed = |id: &str, uri: &str| Row {
        state: moke_domain::CheckpointState::Failed,
        uri: uri.into(),
        done: 2,
        total: Some(4),
        size: Some(4),
        verified: Some(true),
        left: Some(Version {
            length: 2,
            modified: 7,
        }),
        ..row(id)
    };
    let rows = vec![failed("a", OWNED), failed("b", "content://documents/b")];
    let mut book = files.book.lock().unwrap();
    book.queue.restore(run, rows, None, false);
    drop(book);
    let port = Port::start(&Handle::current(), 1, Arc::new(SystemClock(Instant::now())));
    (files, port, run)
}
fn discarding(files: &Arc<Registry>, port: &Port, run: u64) -> tokio::task::JoinHandle<Discarded> {
    let (files, port) = (files.clone(), port.clone());
    let discard = files.begin_discard(run, "a").unwrap();
    tokio::spawn(async move { delete(&files, &port, root(9), discard).await })
}
/// The next request, taken over as the host does.
async fn taken(port: &Port) -> (crate::control::RequestId, TransferCall) {
    loop {
        let batch = port.next_control().await.unwrap();
        assert!(port.ack(1, batch.sequence).await.unwrap());
        for n in batch.items {
            if let Notice::Request { id, .. } = n {
                let Some((HostRequest::Transfer { call }, _)) =
                    port.host_request(id).await.unwrap()
                else {
                    panic!("unexpected request");
                };
                return (id, call);
            }
        }
    }
}
fn shown(files: &Registry, run: u64, id: &str) -> Option<Option<Leftover>> {
    let s = files.snapshot(run).unwrap();
    let found = s.rows.iter().any(|r| r.id == id);
    found.then(|| s.leftovers.get(id).copied())
}
fn measured(length: Option<u64>) -> Answer {
    changed_at(length, Some(7))
}
fn changed_at(length: Option<u64>, modified: Option<i64>) -> Answer {
    Answer::Stat {
        size: None,
        modified,
        length,
    }
}
fn refused(reason: LocalRefusal) -> Answer {
    Answer::Refused { reason }
}

#[tokio::test(start_paused = true)]
async fn only_a_file_measured_as_it_was_left_is_deleted() {
    bounded(async {
        for (length, deletion, outcome, left) in [
            (measured(Some(4)), None, Discarded::Kept, None),
            (measured(Some(3)), None, Discarded::Kept, None),
            (changed_at(Some(2), Some(8)), None, Discarded::Kept, None),
            (changed_at(Some(2), None), None, Discarded::Kept, None),
            // The time was only rounded down.
            (
                changed_at(Some(2), Some(0)),
                Some(Answer::Done),
                Discarded::Deleted,
                None,
            ),
            (
                refused(LocalRefusal::Missing),
                None,
                Discarded::Deleted,
                None,
            ),
            (
                measured(None),
                None,
                Discarded::Failed,
                Some(Leftover::Kept),
            ),
            (
                refused(LocalRefusal::Unreadable),
                None,
                Discarded::Failed,
                Some(Leftover::Kept),
            ),
            (
                Answer::Failed,
                None,
                Discarded::Failed,
                Some(Leftover::Owned),
            ),
            (
                measured(Some(2)),
                Some(Answer::Done),
                Discarded::Deleted,
                None,
            ),
            (
                measured(Some(2)),
                Some(refused(LocalRefusal::Denied)),
                Discarded::Failed,
                Some(Leftover::Kept),
            ),
            (
                measured(Some(2)),
                Some(Answer::Failed),
                Discarded::Failed,
                Some(Leftover::Owned),
            ),
            // The file changed between the two requests and was not deleted.
            (
                measured(Some(2)),
                Some(measured(Some(4))),
                Discarded::Kept,
                None,
            ),
            (
                measured(Some(2)),
                Some(changed_at(Some(2), Some(8))),
                Discarded::Kept,
                None,
            ),
            (
                measured(Some(2)),
                Some(measured(None)),
                Discarded::Failed,
                Some(Leftover::Kept),
            ),
            (
                measured(Some(2)),
                Some(refused(LocalRefusal::Missing)),
                Discarded::Deleted,
                None,
            ),
        ] {
            let (files, port, run) = failures();
            let mut work = discarding(&files, &port, run);
            let (id, call) = taken(&port).await;
            assert!(matches!(call, TransferCall::Measure { uri } if uri == OWNED));
            port.host_answer(id, length).await.unwrap();
            if let Some(answer) = deletion {
                let (id, call) = taken(&port).await;
                assert!(matches!(call, TransferCall::Discard { uri, length: 2, modified: 0 | 7 } if uri == OWNED));
                port.host_answer(id, answer).await.unwrap();
            }
            let result = tokio::select! {
                biased;
                result = &mut work => result.unwrap(),
                (_, call) = taken(&port) => panic!(
                    "asked for {}",
                    if matches!(call, TransferCall::Discard { .. }) { "a deletion" } else { "more" },
                ),
            };
            assert_eq!(result, outcome);
            assert_eq!(shown(&files, run, "a"), left.map(Some));
        }
    })
    .await;
}

#[tokio::test(start_paused = true)]
async fn a_deletion_past_its_deadline_holds_only_its_own_row_until_the_host_returns() {
    use crate::files::queue::Command;
    let expire = async |port: &Port| {
        tokio::time::advance(Duration::from_secs(61)).await;
        port.resume().await.unwrap();
    };
    // Each round passes one deadline of virtual time.
    for (answer, outcome, left) in [
        (Answer::Done, Discarded::Deleted, None),
        (
            refused(LocalRefusal::Denied),
            Discarded::Failed,
            Some(Leftover::Kept),
        ),
        (Answer::Failed, Discarded::Failed, Some(Leftover::Owned)),
    ] {
        bounded(async {
            let (files, port, run) = failures();
            let mut work = discarding(&files, &port, run);
            let (id, _) = taken(&port).await;
            port.host_answer(id, measured(Some(2))).await.unwrap();
            let (id, call) = taken(&port).await;
            assert!(matches!(call, TransferCall::Discard { .. }));
            // The host is inside the deletion when the deadline passes. It is
            // told to give up, but nothing proves that it did.
            expire(&port).await;
            let told = async {
                loop {
                    let batch = port.next_control().await.unwrap();
                    assert!(port.ack(1, batch.sequence).await.unwrap());
                    if batch.items.contains(&Notice::Interrupt { id }) {
                        return;
                    }
                }
            };
            tokio::select! {
                biased;
                _ = &mut work => panic!("settled before the host returned"),
                _ = told => (),
            }
            files.retry(run, "a", None, None);
            files.command(run, Command::Remove { id: "a".into() });
            assert_eq!(shown(&files, run, "a"), Some(Some(Leftover::Deleting)));
            assert_eq!(
                files.begin_discard(run, "a").unwrap_err(),
                Discarded::Unchanged
            );
            // Other rows take every command meanwhile.
            files.enqueue(run, vec![(row("c"), None)], None).unwrap();
            assert_eq!(files.claim_task(run).unwrap().row.id, "c");
            files.command(run, Command::Cancel { id: "c".into() });
            files.retry(run, "b", None, None);
            assert_eq!(files.claim_task(run).unwrap().row.id, "b");
            files.command(run, Command::Remove { id: "b".into() });
            assert_eq!(shown(&files, run, "b"), None);

            assert_eq!(
                port.host_answer(id, answer).await.unwrap(),
                Decision::Rejected
            );
            assert_eq!(work.await.unwrap(), outcome);
            assert_eq!(shown(&files, run, "a"), left.map(Some));
            files.retry(run, "a", None, None);
            assert_eq!(files.claim_task(run).is_some(), left.is_some());
        })
        .await;
    }

    // A request the host never took is withdrawn at the deadline.
    bounded(async {
        let (files, port, run) = failures();
        let work = discarding(&files, &port, run);
        let (id, _) = taken(&port).await;
        port.host_answer(id, measured(Some(2))).await.unwrap();
        for _ in 0..100 {
            if port.dispatch(|l, _| l.len()).await.unwrap() == 2 {
                break;
            }
            tokio::task::yield_now().await;
        }
        assert_eq!(port.dispatch(|l, _| l.len()).await.unwrap(), 2);
        assert!(!work.is_finished());
        expire(&port).await;
        assert_eq!(work.await.unwrap(), Discarded::Failed);
        assert_eq!(shown(&files, run, "a"), Some(Some(Leftover::Owned)));
        while port.dispatch(|l, _| l.has_delivery()).await.unwrap() {
            let batch = port.next_control().await.unwrap();
            assert!(port.ack(1, batch.sequence).await.unwrap());
            assert!(
                !batch
                    .items
                    .iter()
                    .any(|n| matches!(n, Notice::Request { .. }))
            );
        }
    })
    .await;
}
