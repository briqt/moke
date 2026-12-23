// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! File pages against a disposable server. A scripted host answers the
//! platform requests, hands over local files as descriptors and closes the
//! ones the kernel did not take.
use moke_domain::{EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost};
use moke_kernel::{
    Kernel,
    control::*,
    files::{
        FileError,
        local::{CreateKind, HostFd, HostFiles, Local},
        page::{Change, Changed, Directory, Kept, Page, Preview},
        registry::Kind,
        transfer::{TransferCall,Transfers},
        queue::{Row,Command},
        remote::{Dialer, SshHandshake},
    },
    platform::{HostAnswer, HostRequest},
    store::{StoreCall, StoreReply, TransferBlock},
};
use moke_ssh::{
    HostKeys,
    save::{SaveRequest, SaveResult},
};
use std::{
    collections::HashMap,
    env,
    os::fd::OwnedFd,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::Duration,
};

fn target() -> EffectiveTarget {
    let addr = env::var("MOKE_SSH_IT").unwrap();
    let (host, port) = addr.rsplit_once(':').unwrap();
    EffectiveTarget {
        host: RouteHost {
            id: "a".into(),
            endpoint: RouteEndpoint {
                address: host.into(),
                port: port.parse().unwrap(),
                username: env::var("MOKE_SSH_IT_USER").unwrap(),
            },
            telnet: false,
            use_mosh: false,
            auth: RouteAuth::Password,
            jump_id: String::new(),
            network_id: String::new(),
        },
        jump: None,
        network: None,
    }
}

/// Private copies the scripted host created, by token.
type Copies = Arc<Mutex<HashMap<u64, PathBuf>>>;

/// Answers every request of the kernel until the test ends.
async fn host(kernel: &'static Kernel, dir: PathBuf, copies: Copies) {
    let port = &kernel.port;
    let mut next = 0u64;
    let mut attempt = 0;
    let mut offered = std::collections::HashSet::new();
    loop {
        let batch = port.next_control().await.unwrap();
        for item in batch.items {
            match item {
                Notice::Request { id, .. } => {
                    let Some((request, _)) = port.host_request(id).await.unwrap() else {
                        continue;
                    };
                    let mut interrupt=false;
                    let answer = match request {
                        HostRequest::Storage { call } => HostAnswer::Storage {
                            reply: match call {
                                StoreCall::Transfers { op: TransferBlock::Read, .. } => StoreReply::Missing { version: 0 },
                                StoreCall::Transfers { op: TransferBlock::Write { .. }, .. } => StoreReply::Durable { version: 1 },
                                StoreCall::Transfers { op: TransferBlock::Seal, .. } | StoreCall::Seal { .. } => StoreReply::Sealed,
                                _ => panic!("unexpected storage request"),
                            }
                        },
                        HostRequest::Transfer { call } => match call {
                            TransferCall::Attempt{attempt:sequence,..}=>{
                                attempt=sequence;
                                assert!(offered.insert(id.owner));
                                HostAnswer::Attempt{resource:100+attempt,target:target(),epoch:0,binding:id.owner}
                            }
                            TransferCall::Destination{..}=>{
                                if attempt==1 && kernel.files.snapshot(1).unwrap().rows[0].done>0{
                                    kernel.files.command(1,Command::Interrupt);
                                    interrupt=true;
                                }
                                HostAnswer::Destination{target:target(),epoch:0,binding:id.owner}
                            }
                            TransferCall::Localize{problems}=>HostAnswer::Localized{messages:vec!["failure".into();problems.len()]},
                            TransferCall::DrainPipes|TransferCall::Drain=>HostAnswer::Done,
                            TransferCall::Measure{..}|TransferCall::Discard{..}=>HostAnswer::Failed,
                            TransferCall::Explain{..}=>HostAnswer::Explained{text:"transfer failed".into()},
                        },
                        HostRequest::FileStat{uri}=>{
                            let len=std::fs::metadata(uri).unwrap().len();
                            HostAnswer::Stat{size:Some(len),modified:Some(1),length:Some(len)}
                        }
                        HostRequest::Prepare => HostAnswer::Commands {
                            startup: None,
                            login: String::new(),
                            trust_wait: false,
                        },
                        HostRequest::Route {
                            jump: false,
                            approval: None,
                        } => HostAnswer::Route {
                            lineage: 0,
                            target: target(),
                            epoch: 0,
                        },
                        HostRequest::Verify { jump: false, .. } => HostAnswer::Verified {
                            trusted: true,
                            changed: false,
                            notice: None,
                        },
                        HostRequest::Authenticate { jump: false } => HostAnswer::Password {
                            value: env::var("MOKE_SSH_IT_PASS").unwrap(),
                        },
                        HostRequest::Authenticated { approval: None } => HostAnswer::Done,
                        HostRequest::FileOpen {
                            uri,
                            mode: moke_kernel::files::local::OpenMode::Read,
                        } => {
                            let input = dir.join("source");
                            assert_eq!(uri, input.display().to_string());
                            let fd = std::fs::File::open(&input).unwrap();
                            if attempt==2 {
                                // Replace the path after opening. Both the sample and all
                                // subsequent reads still have to use the original descriptor.
                                std::fs::rename(&input,dir.join("original")).unwrap();
                                std::fs::write(&input,vec![b'x';fd.metadata().unwrap().len() as usize]).unwrap();
                            }
                            HostAnswer::File {
                                resource: id.owner.serial,
                                fd: HostFd::from(OwnedFd::from(fd)),
                                uri,
                                token: 0,
                                seekable: true,
                                syncable: true,
                                adapted: false,
                                actual_tree: None,
                                size: None,
                                modified: None,
                            }
                        }
                        HostRequest::FileCreate {
                            kind: CreateKind::Cache { .. } | CreateKind::Shared { .. },
                            ..
                        } => {
                            next += 1;
                            let path = dir.join(next.to_string());
                            let file = std::fs::File::create(&path).unwrap();
                            copies.lock().unwrap().insert(next, path.clone());
                            HostAnswer::File {
                                resource: id.owner.serial,
                                fd: HostFd::from(OwnedFd::from(file)),
                                uri: path.display().to_string(),
                                token: next,
                                seekable: true,
                                syncable: true,
                                adapted: false,
                                actual_tree: None,
                                size: None,
                                modified: None,
                            }
                        }
                        _ => panic!("unexpected request"),
                    };
                    // Accepted: a descriptor is the kernel's unless a release follows.
                    let decision = port.host_answer(id, answer).await.unwrap();
                    if !interrupt {assert_eq!(decision, Decision::Accepted);}
                }
                Notice::Release{id,..} if offered.remove(&id.owner)=>(),
                Notice::Handoff {
                    id,
                    accepted: false,
                    ..
                }
                | Notice::Release { id, .. } => {
                    panic!("a handed-over file came back: {id:?}");
                }
                _ => {}
            }
        }
        assert!(port.ack(batch.instance, batch.sequence).await.unwrap());
    }
}

struct Fixture {
    kernel: &'static Kernel,
    host: tokio::task::JoinHandle<()>,
    root: OperationId,
    page: Page,
    copies: Copies,
    dir: PathBuf,
}
impl Fixture {
    fn open(serial: u64) -> Self {
        let kernel: &'static Kernel = Box::leak(Box::new(Kernel::new()));
        let dir =
            env::temp_dir().join(format!("moke-files-it-{}-{serial}", kernel.port.instance()));
        std::fs::create_dir_all(&dir).unwrap();
        let copies = Copies::default();
        let host = kernel
            .handle()
            .spawn(host(kernel, dir.clone(), copies.clone()));
        let root = OperationId {
            instance: kernel.port.instance(),
            serial,
        };
        let owner = kernel.files.admit(root, Kind::Page, None).unwrap();
        let target = Arc::new(target());
        let notice = Arc::new(Mutex::new(None));
        let connector = Dialer {
            port: kernel.port.clone(),
            root,
            target: target.clone(),
            epoch: 0,
            handshake: SshHandshake {
                target,
                executor: kernel.ssh.clone(),
            },
            notice: notice.clone(),
        };
        let local = HostFiles {
            port: kernel.port.clone(),
            root,
            lane: kernel.lane.clone(),
        };
        let page = Page::open(
            owner,
            connector,
            local,
            kernel.lane.clone(),
            &kernel.pools,
            notice,
            kernel.handle(),
        )
        .unwrap();
        Self {
            kernel,
            host,
            root,
            page,
            copies,
            dir,
        }
    }
    fn run<T>(&self, work: impl Future<Output = T>) -> T {
        self.kernel.handle().block_on(async {
            tokio::time::timeout(Duration::from_secs(90), work)
                .await
                .expect("the page answers in time")
        })
    }
    /// Closes the page and waits until its root reclaimed everything and the
    /// host saw every notice the root left.
    fn close(mut self) {
        self.kernel.files.cancel(self.root);
        let drained = self.run(self.kernel.files.drain(self.root));
        assert!(drained);
        assert!(self.kernel.files.is_empty());
        // Asked after everything of the drained root was queued: once the host
        // answers it, the host handled all of that.
        let last = OperationId {
            instance: self.kernel.port.instance(),
            serial: 1 << 62,
        };
        let owner = self.kernel.files.admit(last, Kind::Page, None).unwrap();
        let local = HostFiles {
            port: self.kernel.port.clone(),
            root: last,
            lane: self.kernel.lane.clone(),
        };
        let reservation = self.kernel.lane.reserve(&owner).unwrap();
        let kernel = self.kernel;
        let host = &mut self.host;
        kernel.handle().block_on(async {
            tokio::select! {
                answered = local.create(CreateKind::Shared { name: "last".into() }, 0, reservation) => {
                    assert!(answered.is_ok(), "the host answers its last request");
                }
                ended = host => match ended {
                    Err(error) if error.is_panic() => std::panic::resume_unwind(error.into_panic()),
                    ended => panic!("the host ended early: {ended:?}"),
                },
                _ = tokio::time::sleep(Duration::from_secs(90)) => panic!("the host answers in time"),
            }
        });
        self.host.abort();
        drop(owner);
        self.kernel.files.cancel(last);
        assert!(self.run(self.kernel.files.drain(last)));
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

fn done(kept: &Kept) -> &Changed {
    kept.as_ref().as_ref().expect("the change succeeds")
}

/// Names one path as its listing does.
async fn place(page: &Page, path: &str) -> (Directory, String, Option<u32>) {
    let (parent, name) = path.rsplit_once('/').unwrap();
    let listing = page.list(parent.into()).await.unwrap();
    let entry = listing.entries.iter().find(|e| e.name == name).unwrap();
    (listing.directory, name.into(), entry.mode)
}

async fn delete(page: &Page, path: &str) -> Change {
    let (dir, name, mode) = place(page, path).await;
    Change::Delete { dir, name, mode }
}

async fn remote(page: &Page, command: String) -> String {
    page.probe(command)
        .await
        .unwrap()
        .expect("the command succeeds")
}

#[test]
#[ignore = "requires a local secure shell fixture"]
fn page_lists_previews_renames_and_deletes() {
    let fixture = Fixture::open(1);
    let page = &fixture.page;
    fixture.run(async {
        let home = page.home().await.unwrap();
        let dir = format!("{home}/files-{}", fixture.root.instance);
        let home = page.list(home).await.unwrap();
        let server = home.server;
        let name = dir.rsplit('/').next().unwrap().into();
        let make = Change::Mkdir {
            dir: home.directory,
            name,
        };
        let kept = page.change(1, server.clone(), make).await.unwrap();
        assert!(matches!(done(&kept), Changed::Done));
        let kept = page
            .change(
                2,
                server.clone(),
                Change::Create {
                    dir: page.list(dir.clone()).await.unwrap().directory,
                    name: "a.txt".into(),
                },
            )
            .await
            .unwrap();
        let Changed::Created(created) = done(&kept) else {
            panic!("not created")
        };
        assert_eq!(created.server, server);
        let path = created.path.clone();
        let kept = page
            .change(
                3,
                server.clone(),
                Change::Save {
                    request: SaveRequest {
                        path: path.clone(),
                        expected: created.evidence.clone().unwrap(),
                        bytes: b"hello\n".to_vec(),
                        review_only: false,
                    },
                    answers: None,
                },
            )
            .await
            .unwrap();
        assert!(matches!(
            done(&kept),
            Changed::Saved { result: SaveResult::Committed { .. }, .. }
        ));
        assert_eq!(
            remote(page, format!("sha256sum {path} | cut -c1-12"))
                .await
                .trim(),
            "5891b5b522d5"
        );
        let entries = page.list(dir.clone()).await.unwrap().entries;
        let entry = entries.iter().find(|e| e.name == "a.txt").unwrap();
        assert_eq!((entry.size, entry.is_dir), (6, false));

        // Small text is read into memory; media goes through a handed-over copy.
        let Preview::Text { bytes, .. } = page.preview(path.clone(), false, 1, None).await.unwrap()
        else {
            panic!("not text")
        };
        assert_eq!(bytes, b"hello\n");
        let media = format!("{dir}/b.png");
        remote(
            page,
            format!("yes 0123456789 | head -c 70000 > {media} && echo ok"),
        )
        .await;
        let Preview::Stored { token, size, .. } =
            page.preview(media.clone(), false, 2, None).await.unwrap()
        else {
            panic!("not stored")
        };
        assert_eq!(size, 70000);
        let copy = fixture.copies.lock().unwrap()[&token].clone();
        let expected: Vec<u8> = b"0123456789\n"
            .iter()
            .copied()
            .cycle()
            .take(70000)
            .collect();
        assert!(std::fs::read(copy).unwrap() == expected);

        // Rename keeps the content; deleting the directory takes everything.
        let kept = page
            .change(
                4,
                server.clone(),
                Change::Rename {
                    dir: page.list(dir.clone()).await.unwrap().directory,
                    current: "a.txt".into(),
                    name: "c.txt".into(),
                },
            )
            .await
            .unwrap();
        let Changed::Path(renamed) = done(&kept) else {
            panic!("not renamed")
        };
        assert_eq!(remote(page, format!("cat {renamed}")).await, "hello\n");
        assert_eq!(
            remote(page, format!("stat -c %a {renamed}"))
                .await
                .trim()
                .len(),
            3
        );
        // The server ended the connection. The file is handed over all the
        // same, over a new one.
        for read in [3, 4] {
            let _ = page.probe("kill -9 $PPID".into()).await;
            let token = page
                .export(renamed.clone(), "c.txt".into(), read, server.clone())
                .await
                .unwrap();
            let copy = fixture.copies.lock().unwrap()[&token].clone();
            assert_eq!(std::fs::read(copy).unwrap(), b"hello\n");
        }
        changes_stay_where_they_were_listed(page, &dir, &server).await;
        let whole = delete(page, &dir).await;
        let kept = page.change(5, server.clone(), whole).await.unwrap();
        assert!(matches!(done(&kept), Changed::Done));
        assert_eq!(page.stat(dir).await.unwrap(), None);
    });
    fixture.close();
}

/// What is listed is replaced before the user's answer arrives.
async fn changes_stay_where_they_were_listed(page: &Page, dir: &str, server: &HostKeys) {
    let shown = format!("{dir}/current");
    let make = "mkdir -p a/cache b/cache && touch a/cache/1 b/cache/2 && ln -s a current";
    remote(page, format!("cd {dir} && {make} && echo ok")).await;
    let files = || remote(page, format!("cd {dir} && ls -d ?/cache/*"));

    let old = delete(page, &format!("{shown}/cache")).await;
    let Change::Delete { dir: listed, .. } = &old else {
        unreachable!()
    };
    assert_eq!(listed.path, shown);
    assert_eq!(listed.own, format!("{dir}/a"));
    remote(page, format!("ln -sfn b {shown} && echo ok")).await;
    let kept = page.change(20, server.clone(), old).await.unwrap();
    assert!(matches!(*kept, Err(FileError::Stale)), "{kept:?}");
    assert_eq!(files().await, "a/cache/1\nb/cache/2\n");
    let new = delete(page, &format!("{shown}/cache")).await;
    let kept = page.change(21, server.clone(), new).await.unwrap();
    assert!(matches!(done(&kept), Changed::Done));
    assert_eq!(files().await, "a/cache/1\n");

    // A draft of a new file, while the other directory has one just like it.
    let made = Change::Create {
        dir: page.list(shown.clone()).await.unwrap().directory,
        name: "new.txt".into(),
    };
    let kept = page.change(23, server.clone(), made).await.unwrap();
    let Changed::Created(made) = done(&kept) else {
        panic!("not created")
    };
    assert_eq!(made.path, format!("{shown}/new.txt"));
    let turn = "touch -r b/new.txt a/new.txt && ln -sfn a current && echo ok";
    remote(page, format!("cd {dir} && {turn}")).await;
    let mut expected = made.evidence.clone().unwrap();
    for (serial, asked) in [(24, true), (25, false)] {
        let save = Change::Save {
            request: SaveRequest {
                path: made.path.clone(),
                expected: expected.clone(),
                bytes: b"draft".to_vec(),
                review_only: false,
            },
            answers: None,
        };
        let kept = page.change(serial, server.clone(), save).await.unwrap();
        let Changed::Saved { result, .. } = done(&kept) else {
            panic!("not saved")
        };
        match result {
            SaveResult::Conflict { observed, .. } if asked => {
                assert_eq!(observed.attrs, expected.attrs);
                assert_eq!(observed.folder, Some(format!("{dir}/a")));
                expected = observed.clone();
            }
            SaveResult::Committed { .. } if !asked => {}
            _ => panic!("{result:?}"),
        }
        let sizes = remote(page, format!("cd {dir} && stat -c %s a/new.txt b/new.txt")).await;
        assert_eq!(sizes, if asked { "0\n0\n" } else { "5\n0\n" });
    }

    let link = delete(page, &shown).await;
    let replace = format!("rm {shown} && echo kept > {shown} && echo ok");
    remote(page, replace).await;
    let kept = page.change(22, server.clone(), link).await.unwrap();
    assert!(matches!(*kept, Err(FileError::Stale)), "{kept:?}");
    assert_eq!(remote(page, format!("cat {shown}")).await, "kept\n");
}

#[test]
#[ignore = "requires a local secure shell fixture"]
fn a_conflicting_save_is_not_written() {
    let fixture = Fixture::open(2);
    let page = &fixture.page;
    fixture.run(async {
        let home = page.home().await.unwrap();
        let home = page.list(home).await.unwrap();
        let server = home.server;
        let kept = page
            .change(
                1,
                server.clone(),
                Change::Create {
                    dir: home.directory,
                    name: format!("conflict-{}.txt", fixture.root.instance),
                },
            )
            .await
            .unwrap();
        let Changed::Created(created) = done(&kept) else {
            panic!("not created")
        };
        assert_eq!(created.server, server);
        let path = created.path.clone();
        let stale = created.evidence.clone().unwrap();
        let save = |serial, bytes: &[u8]| {
            page.change(
                serial,
                server.clone(),
                Change::Save {
                    request: SaveRequest {
                        path: path.clone(),
                        expected: stale.clone(),
                        bytes: bytes.to_vec(),
                        review_only: false,
                    },
                    answers: None,
                },
            )
        };
        let first = save(2, b"first").await.unwrap();
        assert!(matches!(
            done(&first),
            Changed::Saved { result: SaveResult::Committed { .. }, .. }
        ));
        let second = save(3, b"second version").await.unwrap();
        assert!(matches!(
            done(&second),
            Changed::Saved { result: SaveResult::Conflict { .. }, .. }
        ));
        assert_eq!(remote(page, format!("cat {path}")).await, "first");
        let left = delete(page, &path).await;
        let kept = page.change(4, server.clone(), left).await.unwrap();
        assert!(matches!(done(&kept), Changed::Done));
    });
    fixture.close();
}

#[test]
#[ignore = "requires a local secure shell fixture"]
fn attachment_uses_a_private_directory_and_cleans_up_on_cancel() {
    use moke_kernel::files::attach::{Attachment, Source};
    let fixture = Fixture::open(3);
    let kernel = fixture.kernel;
    let page = &fixture.page;
    let input = fixture.dir.join("source");
    std::fs::write(&input, b"abc").unwrap();
    let stamp = kernel.port.instance();
    let item = |name: &str| Source {
        uri: input.display().to_string(),
        name: Some(format!("{name}-{stamp}")),
        mime: None,
        fallback: "item".into(),
    };
    fixture.run(async {
        let home = page.home().await.unwrap();
        let server = page.list(home).await.unwrap().server;
        let known = || std::future::ready(Some(server.clone()));
        for cancel in [false, true] {
            let root = OperationId { instance: stamp, serial: if cancel { 5 } else { 4 } };
            let owner = kernel.files.admit(root, Kind::Attachment { session: None }, None).unwrap();
            let target = Arc::new(target());
            let username = target.host.endpoint.username.clone();
            let job = Attachment {
                owner,
                connector: Dialer {
                    port: kernel.port.clone(), root, target: target.clone(), epoch: 0,
                    handshake: SshHandshake { target, executor: kernel.ssh.clone() },
                    notice: Arc::default(),
                },
                local: HostFiles { port: kernel.port.clone(), root, lane: kernel.lane.clone() },
                pools: &kernel.pools, lane: kernel.lane.clone(), progress: tokio::sync::watch::Sender::new(0),
            };
            let dir = moke_domain::attachment_directory(&username).unwrap();
            if cancel {
                // Stop after the first write has been acknowledged, before the next source opens.
                let mut progress = job.progress.subscribe();
                let stop = async { progress.wait_for(|bytes| *bytes > 0).await.unwrap(); };
                let result = job.upload(&username, known(), vec![item("cancel"), item("later")], stop).await;
                assert!(matches!(result, Err(moke_kernel::files::attach::Error::File(moke_kernel::files::FileError::Cancelled))));
                assert_eq!(remote(page, format!("test ! -e {dir}/cancel-{stamp} && test ! -e {dir}/later-{stamp} && echo clean")).await.trim(), "clean");
            } else {
                let uploaded = job.upload(&username, known(), vec![item("upload")], std::future::pending()).await.unwrap();
                let path = &uploaded.paths[0];
                assert_eq!(remote(page, format!("stat -c %a {dir} {path}")).await.trim(), "700\n600");
                assert_eq!(remote(page, format!("sha256sum {path}")).await.split_whitespace().next(), Some("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
                remote(page, format!("rm -- {path}")).await;
            }
            kernel.files.cancel(root);
            assert!(kernel.files.drain(root).await);
        }
    });
    fixture.close();
}

#[test]
#[ignore = "requires a local secure shell fixture"]
fn transfer_resumes_after_abort_through_the_same_descriptor(){
    use moke_domain::{CheckpointState as State,transfer_destination};
    let fixture=Fixture::open(6);
    let kernel=fixture.kernel;
    let source=fixture.dir.join("source");
    let len=1_048_589;
    std::fs::write(&source,vec![b'a';len]).unwrap();
    fixture.run(async{
        let home=fixture.page.home().await.unwrap();
        let server=Some(fixture.page.list(home.clone()).await.unwrap().server);
        let path=format!("{home}/resume-{}",fixture.root.instance);
        let root=OperationId{serial:7,..fixture.root};
        let binding=OperationId{serial:8,..root};
        assert_eq!(kernel.store.open(&kernel.port,binding),Admission::Accepted);
        let queue=Transfers::start(kernel,root,String::new()).unwrap();
        let files=&kernel.files;
        let row=Row{
            id:"one".into(),host:"a".into(),label:String::new(),upload:true,path:path.clone(),
            name:"resume".into(),uri:source.display().to_string(),tree:String::new(),actual_tree:None,
            total:Some(len as i64),done:0,state:State::Queued,error:None,size:None,modified:None,
            verified:Some(false),uid:None,gid:None,append:true,created:0,
            destination:Some(transfer_destination(target().host.endpoint,None,None)),server,folder:Some(home.clone()),restart:None,left:None,
        };
        files.enqueue(queue.run,vec![(row,None)],None).unwrap();
        for pass in 0..2{
            let mut changes=files.changes();
            let ended=loop{
                changes.borrow_and_update();
                let task=files.snapshot(queue.run).unwrap().rows.remove(0);
                if !task.active(){break task}
                changes.changed().await.unwrap();
            };
            if pass==0{
                assert_eq!(ended.state,State::Failed);
                assert_eq!(ended.done,524288);
                assert_eq!(remote(&fixture.page,format!("stat -c %s {path}")).await.trim(),"524288");
                files.retry(queue.run,"one",None,None);
            }else{
                assert_eq!(ended.state,State::Done,"{:?}",ended.error);
                assert_eq!(ended.done,len as i64);
            }
        }
        queue.stop().await;
        assert!(kernel.store.finish(binding).await);
        let hashes=remote(&fixture.page,format!("sha256sum {path}; head -c {len} /dev/zero | tr '\\000' a | sha256sum")).await;
        let digests:Vec<_>=hashes.lines().map(|line|line.split_whitespace().next().unwrap()).collect();
        assert_eq!(digests.len(),2);
        assert_eq!(digests[0],digests[1]);
        remote(&fixture.page,format!("rm -- {path}")).await;
    });
    fixture.close();
}
