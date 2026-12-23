// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Scripted connections, channels, listeners and local sockets.
use super::lease::{Borrowed, Channel, Op, Provider, Tunnel};
use super::listen::{Acceptor, Binder, Halves, Socket};
use crate::session::{Hold, Unreached};
use std::collections::{HashMap, HashSet};
use std::io;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, Weak};
use tokio::io::{DuplexStream, ReadHalf, WriteHalf};
use tokio::sync::{OwnedSemaphorePermit, mpsc, oneshot, watch};

/// What the remote side of one channel saw.
#[derive(Default)]
pub(super) struct Seen {
    pub(super) received: Vec<u8>,
    pub(super) eof: bool,
    pub(super) finished: bool,
    pub(super) closed: bool,
    /// Writes fail from now on; the peer closed cleanly or not.
    pub(super) refuse_writes: Option<bool>,
    /// The remote side closed the channel.
    pub(super) peer_closed: bool,
    pub(super) evicted: bool,
    on_eviction: Option<Box<dyn FnOnce() + Send + Sync>>,
}

/// The test's end of one channel.
#[derive(Clone)]
pub(super) struct Remote {
    pub(super) seen: Arc<watch::Sender<Seen>>,
    send: mpsc::UnboundedSender<Result<Option<Vec<u8>>, ()>>,
}
impl Remote {
    pub(super) fn send(&self, data: &[u8]) {
        let _ = self.send.send(Ok(Some(data.to_vec())));
    }
    pub(super) fn eof(&self) {
        let _ = self.send.send(Ok(None));
    }
    /// A full close after the data sent so far.
    pub(super) fn close(&self) {
        self.eof();
        self.seen.send_modify(|s| {
            s.refuse_writes = Some(true);
            s.peer_closed = true;
        });
    }
    pub(super) async fn until(&self, done: impl Fn(&Seen) -> bool) {
        let mut seen = self.seen.subscribe();
        seen.wait_for(|s| done(s)).await.unwrap();
    }
    pub(super) fn evict(&self) {
        let mut notify = None;
        self.seen.send_modify(|s| {
            s.evicted = true;
            notify = s.on_eviction.take();
        });
        if let Some(notify) = notify {
            notify();
        }
    }
    pub(super) fn ended(&self) -> (bool, bool) {
        let seen = self.seen.borrow();
        (seen.finished, seen.closed)
    }
}

pub(super) struct FakeChannel {
    seen: Arc<watch::Sender<Seen>>,
    incoming: tokio::sync::Mutex<mpsc::UnboundedReceiver<Result<Option<Vec<u8>>, ()>>>,
}
fn channel() -> (FakeChannel, Remote) {
    let seen = Arc::new(watch::Sender::new(Seen::default()));
    let (send, incoming) = mpsc::unbounded_channel();
    (
        FakeChannel {
            seen: seen.clone(),
            incoming: tokio::sync::Mutex::new(incoming),
        },
        Remote { seen, send },
    )
}
impl Channel for FakeChannel {
    fn read(&self, _: u32) -> Op<'_, Result<Option<Vec<u8>>, ()>> {
        Box::pin(async move {
            let next = self.incoming.lock().await.recv().await;
            if self.seen.borrow().evicted {
                return Err(());
            }
            next.unwrap_or(Err(()))
        })
    }
    fn write<'a>(&'a self, data: &'a [u8]) -> Op<'a, Result<(), ()>> {
        Box::pin(async move {
            let mut result = Ok(());
            self.seen.send_modify(|s| {
                if s.refuse_writes.is_some() || s.eof {
                    result = Err(());
                } else {
                    s.received.extend_from_slice(data);
                }
            });
            result
        })
    }
    fn shutdown_write(&self) -> Op<'_, Result<(), ()>> {
        Box::pin(async move {
            let mut result = Ok(());
            self.seen.send_modify(|s| {
                if s.refuse_writes.is_some() {
                    result = Err(());
                } else {
                    s.eof = true;
                }
            });
            result
        })
    }
    fn peer_closed_cleanly(&self) -> bool {
        self.seen.borrow().refuse_writes == Some(true)
    }
    fn closed(&self) -> Op<'_, ()> {
        let mut seen = self.seen.subscribe();
        Box::pin(async move {
            let _ = seen.wait_for(|s| s.peer_closed || s.evicted).await;
        })
    }
    fn evicted(&self) -> bool {
        self.seen.borrow().evicted
    }
    fn on_eviction(&self, notify: Box<dyn FnOnce() + Send>) {
        let notify = Mutex::new(Some(notify));
        self.seen.send_modify(|s| {
            s.on_eviction = Some(Box::new(move || {
                if let Some(n) = notify.lock().unwrap().take() {
                    n();
                }
            }))
        });
    }
    fn finish(&self) {
        self.seen.send_modify(|s| s.finished = true);
    }
    fn close(&self) {
        self.seen.send_modify(|s| s.closed = true);
    }
}
impl Drop for FakeChannel {
    fn drop(&mut self) {
        self.seen.send_if_modified(|s| {
            let close = !s.finished && !s.closed;
            s.closed |= close;
            close
        });
    }
}

/// A connection whose opens can be refused or held. Like the real one, a
/// held open keeps its permit after the caller left and closes a late channel.
pub(super) struct FakeTunnel {
    down: watch::Sender<bool>,
    pub(super) refuse: AtomicBool,
    held: watch::Sender<bool>,
    pub(super) opens: watch::Sender<usize>,
    opened: mpsc::UnboundedSender<Remote>,
    remotes: tokio::sync::Mutex<mpsc::UnboundedReceiver<Remote>>,
}
impl FakeTunnel {
    pub(super) fn new() -> Arc<Self> {
        let (opened, remotes) = mpsc::unbounded_channel();
        Arc::new(Self {
            down: watch::Sender::new(false),
            refuse: AtomicBool::new(false),
            held: watch::Sender::new(false),
            opens: watch::Sender::new(0),
            opened,
            remotes: tokio::sync::Mutex::new(remotes),
        })
    }
    pub(super) async fn opened(&self, count: usize) {
        let mut opens = self.opens.subscribe();
        opens.wait_for(|n| *n >= count).await.unwrap();
    }
    pub(super) fn disconnect(&self) {
        self.down.send_replace(true);
    }
    pub(super) fn hold_opens(&self, held: bool) {
        self.held.send_replace(held);
    }
    /// The remote end of the next channel that opened, also a late one.
    pub(super) async fn remote(&self) -> Remote {
        self.remotes.lock().await.recv().await.unwrap()
    }
}
impl Tunnel for FakeTunnel {
    fn alive(&self) -> bool {
        !*self.down.borrow()
    }
    fn disconnected(&self) -> Op<'_, ()> {
        let mut down = self.down.subscribe();
        Box::pin(async move {
            let _ = down.wait_for(|d| *d).await;
        })
    }
    fn open<'a>(
        &'a self,
        _: &'a str,
        _: u16,
        permit: OwnedSemaphorePermit,
    ) -> Op<'a, Result<Box<dyn Channel>, ()>> {
        self.opens.send_modify(|n| *n += 1);
        let refused = self.refuse.load(Ordering::Acquire);
        let mut held = self.held.subscribe();
        let mut down = self.down.subscribe();
        let opened = self.opened.clone();
        let (reply, answer) = oneshot::channel::<Box<dyn Channel>>();
        tokio::spawn(async move {
            let _permit = permit;
            tokio::select! {
                _ = held.wait_for(|h| !*h) => {}
                _ = down.wait_for(|d| *d) => return,
            }
            if refused {
                return;
            }
            let (channel, remote) = channel();
            let _ = opened.send(remote);
            // A late channel is dropped here, which closes it.
            let _ = reply.send(Box::new(channel));
        });
        Box::pin(async move { answer.await.map_err(|_| ()) })
    }
}

/// Counts live holds.
pub(super) struct Holding(Arc<AtomicUsize>);
impl Drop for Holding {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

/// Lends one tunnel, or nothing. A borrow can be held after its hold exists.
pub(super) struct FakeProvider {
    pub(super) tunnel: Mutex<Option<Arc<FakeTunnel>>>,
    /// Why there is no tunnel, when there is none.
    pub(super) refusal: Mutex<Unreached>,
    pub(super) holds: Arc<AtomicUsize>,
    pub(super) borrows: watch::Sender<usize>,
    gate: watch::Sender<bool>,
}
impl FakeProvider {
    pub(super) fn new(tunnel: Option<Arc<FakeTunnel>>) -> Arc<Self> {
        Arc::new(Self {
            tunnel: Mutex::new(tunnel),
            refusal: Mutex::new(Unreached::Failed),
            holds: Arc::default(),
            borrows: watch::Sender::new(0),
            gate: watch::Sender::new(true),
        })
    }
    pub(super) fn open_gate(&self, open: bool) {
        self.gate.send_replace(open);
    }
    pub(super) fn holds(&self) -> usize {
        self.holds.load(Ordering::Acquire)
    }
    pub(super) async fn borrowed(&self, count: usize) {
        let mut borrows = self.borrows.subscribe();
        borrows.wait_for(|n| *n >= count).await.unwrap();
    }
}
impl Provider for FakeProvider {
    fn borrow(&self) -> Op<'_, Result<Borrowed, Unreached>> {
        self.borrows.send_modify(|n| *n += 1);
        self.holds.fetch_add(1, Ordering::AcqRel);
        let hold = Holding(self.holds.clone());
        let mut gate = self.gate.subscribe();
        Box::pin(async move {
            let _ = gate.wait_for(|open| *open).await;
            let tunnel = self.tunnel.lock().unwrap().clone();
            let tunnel = tunnel.ok_or(*self.refusal.lock().unwrap())?;
            Ok((tunnel as Arc<dyn Tunnel>, Some(Box::new(hold) as Hold)))
        })
    }
}

/// How the local end of a connection closed, as the client would see it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum End {
    Open,
    Fin,
    Rst,
}

pub(super) struct FakeSocket {
    read: ReadHalf<DuplexStream>,
    write: WriteHalf<DuplexStream>,
    end: Arc<watch::Sender<End>>,
}
impl Socket for FakeSocket {
    fn halves(&mut self) -> Halves<'_> {
        (Box::new(&mut self.read), Box::new(&mut self.write))
    }
    fn reset(&mut self) {
        self.end.send_replace(End::Rst);
    }
}
impl Drop for FakeSocket {
    fn drop(&mut self) {
        self.end.send_if_modified(|e| {
            let fin = *e == End::Open;
            if fin {
                *e = End::Fin;
            }
            fin
        });
    }
}

/// The client side of one local connection.
pub(super) struct Client {
    pub(super) stream: DuplexStream,
    pub(super) end: Arc<watch::Sender<End>>,
}
impl Client {
    pub(super) async fn ended(&self) -> End {
        let mut end = self.end.subscribe();
        *end.wait_for(|e| *e != End::Open).await.unwrap()
    }
}

/// Ports in use until their listener drops; failures on request.
#[derive(Default)]
pub(super) struct FakeBinder {
    me: Weak<FakeBinder>,
    taken: Mutex<HashMap<u16, mpsc::UnboundedSender<io::Result<FakeSocket>>>>,
    /// Ports held by something else.
    pub(super) foreign: Mutex<HashSet<u16>>,
    next: AtomicUsize,
    pub(super) failures: Mutex<usize>,
    pub(super) binds: AtomicUsize,
}
impl FakeBinder {
    pub(super) fn new() -> Arc<Self> {
        Arc::new_cyclic(|me| Self {
            me: me.clone(),
            next: AtomicUsize::new(40000),
            ..Default::default()
        })
    }
    pub(super) fn bound(&self, port: u16) -> bool {
        self.taken.lock().unwrap().contains_key(&port)
    }
    /// The listener on `port` fails its next accept.
    pub(super) fn fail_accept(&self, port: u16) {
        let taken = self.taken.lock().unwrap();
        let error = io::Error::from(io::ErrorKind::Other);
        taken.get(&port).unwrap().send(Err(error)).unwrap();
    }
    /// `None` when nothing listens on `port`.
    pub(super) fn connect(&self, port: u16) -> Option<Client> {
        let (client, server) = tokio::io::duplex(64 * 1024);
        let (read, write) = tokio::io::split(server);
        let end = Arc::new(watch::Sender::new(End::Open));
        let socket = FakeSocket {
            read,
            write,
            end: end.clone(),
        };
        let taken = self.taken.lock().unwrap();
        taken.get(&port)?.send(Ok(socket)).ok()?;
        Some(Client {
            stream: client,
            end,
        })
    }
}
impl Binder for FakeBinder {
    fn bind(&self, port: u16) -> io::Result<Box<dyn Acceptor>> {
        self.binds.fetch_add(1, Ordering::AcqRel);
        {
            let mut failures = self.failures.lock().unwrap();
            if *failures > 0 {
                *failures -= 1;
                return Err(io::ErrorKind::AddrInUse.into());
            }
        }
        let port = match port {
            0 => self.next.fetch_add(1, Ordering::AcqRel) as u16,
            port => port,
        };
        let mut taken = self.taken.lock().unwrap();
        if taken.contains_key(&port) || self.foreign.lock().unwrap().contains(&port) {
            return Err(io::ErrorKind::AddrInUse.into());
        }
        let (send, sockets) = mpsc::unbounded_channel();
        taken.insert(port, send);
        Ok(Box::new(FakeAcceptor {
            port,
            sockets,
            binder: self.me.clone(),
        }))
    }
}

struct FakeAcceptor {
    port: u16,
    sockets: mpsc::UnboundedReceiver<io::Result<FakeSocket>>,
    binder: Weak<FakeBinder>,
}
impl Acceptor for FakeAcceptor {
    fn port(&self) -> u16 {
        self.port
    }
    fn accept(&mut self) -> Op<'_, io::Result<Box<dyn Socket>>> {
        Box::pin(async move {
            match self.sockets.recv().await {
                Some(socket) => Ok(Box::new(socket?) as Box<dyn Socket>),
                None => std::future::pending().await,
            }
        })
    }
}
impl Drop for FakeAcceptor {
    fn drop(&mut self) {
        if let Some(binder) = self.binder.upgrade() {
            binder.taken.lock().unwrap().remove(&self.port);
        }
    }
}
