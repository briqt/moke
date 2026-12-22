// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A client program in a pseudoterminal subprocess. The thread that forks
//! is the only reaper. Reads and writes are driven by runtime readiness on a
//! nonblocking master, so no worker or thread waits on them.
use super::client::*;
use crate::session::Io;
use moke_ssh::Pty;
use std::{
    fs::File,
    future::Future,
    io::{Read, Write},
    net::SocketAddr,
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    sync::{Arc, Mutex, atomic::AtomicBool, atomic::Ordering},
    time::Duration,
};
use tokio::{
    io::unix::AsyncFd,
    sync::{oneshot, watch},
    time::Instant,
};

/// Ends the client and asks the server to end with it.
const QUIT: [u8; 2] = [0x1e, b'.'];

/// The client program and its environment. The key is added per launch.
pub(crate) struct Program {
    pub(crate) path: String,
    pub(crate) cwd: String,
    pub(crate) env: Vec<String>,
}

/// An address as the program's numeric host: a mapped IPv4 address in its
/// own form, a scoped IPv6 address with its zone.
pub(super) fn numeric(addr: SocketAddr) -> String {
    match addr {
        SocketAddr::V4(v4) => v4.ip().to_string(),
        SocketAddr::V6(v6) => match v6.ip().to_ipv4_mapped() {
            Some(v4) => v4.to_string(),
            None if v6.scope_id() != 0 => format!("{}%{}", v6.ip(), v6.scope_id()),
            None => v6.ip().to_string(),
        },
    }
}

pub(crate) struct PtyLauncher {
    program: Arc<Program>,
    handle: tokio::runtime::Handle,
    /// The quit sequence and the exit it asks for share this bound.
    grace: Duration,
    /// After the exit, output still draining from the master gets this long.
    drain: Duration,
    #[cfg(test)]
    pub(crate) hooks: Arc<Hooks>,
}

#[cfg(test)]
#[derive(Default)]
pub(crate) struct Hooks {
    pub(crate) script: Option<String>,
    pub(crate) fail_after_spawn: bool,
    pub(crate) sent: Mutex<Option<std::sync::mpsc::Sender<()>>>,
    pub(crate) fail_resize: AtomicBool,
}

impl PtyLauncher {
    pub(crate) fn new(program: Program, handle: tokio::runtime::Handle) -> Self {
        Self {
            program: Arc::new(program),
            handle,
            grace: Duration::from_millis(1200),
            drain: Duration::from_secs(2),
            #[cfg(test)]
            hooks: Arc::default(),
        }
    }
    #[cfg(test)]
    pub(crate) fn with(mut self, grace: Duration, hooks: Hooks) -> Self {
        self.grace = grace;
        self.hooks = Arc::new(hooks);
        self
    }
}

/// An exit status and the one point after which output no longer holds it
/// back. Negative codes are signals.
#[derive(Clone, Copy, Debug)]
pub(crate) struct Exit {
    pub(crate) code: i32,
    pub(crate) drained: Instant,
}

/// The reaper marks the exit before it reaps, and a signal is only sent
/// before that mark, so it can never reach a reused process ID.
struct Process {
    pid: i32,
    exiting: Mutex<bool>,
    status: watch::Sender<Option<Exit>>,
}
impl Process {
    fn kill(&self) {
        let exiting = self.exiting.lock().unwrap();
        if !*exiting {
            moke_pty::kill(self.pid);
        }
    }
}

/// A new child in transit. Unless adopted, dropping it stops the child and
/// closes the master.
struct Spawned {
    process: Arc<Process>,
    fd: Option<OwnedFd>,
    released: Option<std::sync::mpsc::Sender<()>>,
}
impl Spawned {
    fn adopt(mut self) -> (Arc<Process>, OwnedFd, std::sync::mpsc::Sender<()>) {
        (
            self.process.clone(),
            self.fd.take().unwrap(),
            self.released.take().unwrap(),
        )
    }
}
impl Drop for Spawned {
    fn drop(&mut self) {
        if self.fd.is_some() {
            self.process.kill();
        }
    }
}

/// The master closes when the last reader, writer or closer lets go. Only
/// then may the reaper release its reclaim token.
struct Master {
    fd: AsyncFd<File>,
    _released: std::sync::mpsc::Sender<()>,
}

#[allow(clippy::too_many_arguments)]
fn reap(
    program: Arc<Program>,
    args: Vec<String>,
    env: Vec<String>,
    size: Pty,
    reply: oneshot::Sender<Result<Spawned, ClientError>>,
    reclaim: Reclaim,
    (handle, drain): (tokio::runtime::Handle, Duration),
    #[cfg(test)] hooks: Arc<Hooks>,
) {
    let cell = |total: u32, count: u32| (total / count.max(1)) as i32;
    let sub = match moke_pty::spawn_subprocess(
        &program.path,
        &program.cwd,
        &args,
        &env,
        size.rows as i32,
        size.cols as i32,
        cell(size.px, size.cols),
        cell(size.py, size.rows),
    ) {
        Ok(sub) => sub,
        Err(error) => {
            let _ = reply.send(Err(ClientError(error.to_string())));
            return;
        }
    };
    reclaim.spawned();
    let process = Arc::new(Process {
        pid: sub.pid,
        exiting: Mutex::new(false),
        status: watch::Sender::new(None),
    });
    let (released, owners) = std::sync::mpsc::channel::<()>();
    // SAFETY: the launcher returned a master descriptor that nothing else owns.
    let fd = unsafe { OwnedFd::from_raw_fd(sub.master_fd) };
    // A refused or unclaimed handoff drops the child, which stops it.
    let _ = reply.send(Ok(Spawned {
        process: process.clone(),
        fd: Some(fd),
        released: Some(released),
    }));
    #[cfg(test)]
    if let Some(sent) = hooks.sent.lock().unwrap().take() {
        let _ = sent.send(());
    }
    let status = match moke_pty::wait_exited(sub.pid) {
        Ok(()) => {
            *process.exiting.lock().unwrap() = true;
            moke_pty::wait_for(sub.pid).unwrap_or(1)
        }
        Err(_) => {
            *process.exiting.lock().unwrap() = true;
            1
        }
    };
    reclaim.exited(status);
    // The drain bound starts once, when the status is published, on the
    // runtime's clock.
    let drained = {
        let _runtime = handle.enter();
        Instant::now() + drain
    };
    process.status.send_replace(Some(Exit {
        code: status,
        drained,
    }));
    // Every descriptor owner has let go once all senders are gone.
    let _ = owners.recv();
    drop(reclaim);
}

impl Launcher for PtyLauncher {
    fn launch(&self, launch: Launch, reclaim: Reclaim) -> Io<Result<Arc<dyn Client>, ClientError>> {
        let Launch {
            endpoint,
            setup: _,
            key,
            size,
        } = launch;
        let args = vec![
            "mosh-client".to_string(),
            numeric(endpoint),
            endpoint.port().to_string(),
        ];
        #[cfg(test)]
        let args = match &self.hooks.script {
            Some(script) => vec!["sh".into(), "-c".into(), script.clone()],
            None => args,
        };
        let mut env: Vec<String> = self
            .program
            .env
            .iter()
            .filter(|e| !e.starts_with("MOSH_KEY="))
            .cloned()
            .collect();
        env.push(format!("MOSH_KEY={}", key.expose()));
        drop(key);
        let (reply, spawned) = oneshot::channel();
        let program = self.program.clone();
        let clock = (self.handle.clone(), self.drain);
        #[cfg(test)]
        let hooks = self.hooks.clone();
        // The thread starts now, so a positive process ID always has its reaper.
        let started = std::thread::Builder::new()
            .name("moke-mosh-waiter".into())
            .spawn(move || {
                reap(
                    program,
                    args,
                    env,
                    size,
                    reply,
                    reclaim,
                    clock,
                    #[cfg(test)]
                    hooks,
                )
            });
        let handle = self.handle.clone();
        let grace = self.grace;
        #[cfg(test)]
        let hooks = self.hooks.clone();
        Box::pin(async move {
            started.map_err(|e| ClientError(e.to_string()))?;
            let spawned = spawned
                .await
                .map_err(|_| ClientError("client launcher ended".into()))??;
            #[cfg(test)]
            if hooks.fail_after_spawn {
                return Err(ClientError("injected".into()));
            }
            moke_pty::set_nonblocking(spawned.fd.as_ref().unwrap().as_raw_fd())
                .map_err(|e| ClientError(e.to_string()))?;
            let (process, fd, released) = spawned.adopt();
            // SAFETY: the file owns the master and the registration owns the
            // file, so the descriptor stays open and unchanged while registered.
            let fd = match unsafe { AsyncFd::register(File::from(fd)) } {
                Ok(fd) => fd,
                Err(error) => {
                    process.kill();
                    return Err(ClientError(error.into_parts().1.to_string()));
                }
            };
            let client: Arc<dyn Client> = Arc::new(PtyClient {
                master: Arc::new(Master {
                    fd,
                    _released: released,
                }),
                process,
                handle,
                grace,
                quitting: AtomicBool::new(false),
                #[cfg(test)]
                hooks,
            });
            Ok(client)
        })
    }
}

struct PtyClient {
    master: Arc<Master>,
    process: Arc<Process>,
    handle: tokio::runtime::Handle,
    grace: Duration,
    quitting: AtomicBool,
    #[cfg(test)]
    hooks: Arc<Hooks>,
}

async fn read(master: &Master) -> Result<Option<Vec<u8>>, ClientError> {
    loop {
        let mut ready = master
            .fd
            .readable()
            .await
            .map_err(|e| ClientError(e.to_string()))?;
        let mut buf = vec![0; 8192];
        match ready.try_io(|fd| fd.get_ref().read(&mut buf)) {
            Ok(Ok(0)) => return Ok(None),
            Ok(Ok(n)) => {
                buf.truncate(n);
                return Ok(Some(buf));
            }
            // Linux reports a closed slave as EIO, other systems as end of file.
            Ok(Err(e)) if moke_pty::is_hangup(&e) => return Ok(None),
            Ok(Err(e)) if e.kind() == std::io::ErrorKind::Interrupted => {}
            Ok(Err(e)) => return Err(ClientError(e.to_string())),
            Err(_) => {}
        }
    }
}

async fn write(master: &Master, bytes: &[u8]) -> Result<(), ClientError> {
    let mut rest = bytes;
    while !rest.is_empty() {
        let mut ready = master
            .fd
            .writable()
            .await
            .map_err(|e| ClientError(e.to_string()))?;
        let closed = ready.ready().is_write_closed();
        match ready.try_io(|fd| fd.get_ref().write(rest)) {
            Ok(Ok(n)) => rest = &rest[n..],
            Ok(Err(e)) if e.kind() == std::io::ErrorKind::Interrupted => {}
            Ok(Err(e)) => return Err(ClientError(e.to_string())),
            // Once the other side is gone some systems refuse the bytes for
            // good while the closed readiness never clears, so retrying would
            // spin without ever yielding.
            Err(_) if closed => return Err(ClientError("terminal closed".into())),
            Err(_) => {}
        }
    }
    Ok(())
}

/// The next event. A known exit's deadline is checked first, so output that
/// a surviving descendant keeps writing cannot hold the exit back past it;
/// before that, output wins over the remaining time.
pub(crate) async fn output(
    mut status: watch::Receiver<Option<Exit>>,
    read: impl Future<Output = Result<Option<Vec<u8>>, ClientError>>,
) -> Result<ClientEvent, ClientError> {
    let known = *status.borrow_and_update();
    if let Some(exit) = known
        && Instant::now() >= exit.drained
    {
        return Ok(ClientEvent::Exited(exit.code));
    }
    let mut waiting = status.clone();
    let expired = async move {
        let exit = match known {
            Some(exit) => Some(exit),
            None => waiting
                .wait_for(Option::is_some)
                .await
                .ok()
                .and_then(|v| *v),
        };
        match exit {
            Some(exit) => tokio::time::sleep_until(exit.drained).await,
            None => std::future::pending().await,
        }
    };
    tokio::select! {
        biased;
        read = read => {
            if let Some(bytes) = read? {
                return Ok(ClientEvent::Output(bytes));
            }
        }
        _ = expired => {}
    }
    let code = status
        .wait_for(Option::is_some)
        .await
        .ok()
        .and_then(|v| *v)
        .map_or(1, |exit| exit.code);
    Ok(ClientEvent::Exited(code))
}

impl Client for PtyClient {
    fn next(self: Arc<Self>) -> Io<Result<ClientEvent, ClientError>> {
        Box::pin(async move { output(self.process.status.subscribe(), read(&self.master)).await })
    }
    fn send(self: Arc<Self>, bytes: Vec<u8>) -> Io<Result<(), ClientError>> {
        Box::pin(async move { write(&self.master, &bytes).await })
    }
    fn resize(self: Arc<Self>, size: Pty) -> Io<Result<(), ClientError>> {
        Box::pin(async move {
            #[cfg(test)]
            if self.hooks.fail_resize.swap(false, Ordering::AcqRel) {
                return Err(ClientError("injected".into()));
            }
            let cell = |total: u32, count: u32| (total / count.max(1)) as i32;
            moke_pty::set_window_size(
                self.master.fd.get_ref().as_raw_fd(),
                size.rows as i32,
                size.cols as i32,
                cell(size.px, size.cols),
                cell(size.py, size.rows),
            )
            .map_err(|e| ClientError(e.to_string()))
        })
    }
    fn quit(&self) {
        if self.quitting.swap(true, Ordering::AcqRel) {
            return;
        }
        let master = self.master.clone();
        let process = self.process.clone();
        let grace = self.grace;
        // Neither a closer nor a pending write waits on this sequence. Output
        // keeps draining meanwhile: a client blocked on a full terminal would
        // never read the sequence, and some systems hold a session leader's
        // exit until its terminal output drains.
        self.handle.spawn(async move {
            let mut status = process.status.subscribe();
            let drain = async {
                while let Ok(Some(_)) = read(&master).await {}
                std::future::pending::<()>().await
            };
            let quit = async {
                let ended = async {
                    let _ = write(&master, &QUIT).await;
                    let _ = status.wait_for(Option::is_some).await;
                };
                if tokio::time::timeout(grace, ended).await.is_err() {
                    process.kill();
                    let _ = status.wait_for(Option::is_some).await;
                }
            };
            tokio::select! {
                _ = quit => {}
                _ = drain => {}
            }
        });
    }
}
