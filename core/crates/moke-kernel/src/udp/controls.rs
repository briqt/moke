// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::{MoshHealth, path::Request};
use crate::executor::Guard;
use moke_mosh::{Error, Grid, Status};
use moke_vt::replica::{Confirmation, Delivery, Layout, Paint};
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicU64, Ordering},
};
use tokio::sync::{mpsc, oneshot, watch};
use zeroize::Zeroizing;

pub enum Write {
    Keys(Zeroizing<Vec<u8>>),
    Resize(Grid),
}

pub(super) struct Entry {
    pub write: Write,
    pub reply: oneshot::Sender<Result<(), Error>>,
}

pub struct Writer(pub(super) mpsc::Sender<Entry>);

impl Writer {
    pub async fn send(&mut self, write: Write) -> Result<(), Error> {
        let (reply, done) = oneshot::channel();
        self.0
            .send(Entry { write, reply })
            .await
            .map_err(|_| Error::Closed)?;
        self.wait(done).await
    }

    pub(super) async fn wait(
        &self,
        mut done: oneshot::Receiver<Result<(), Error>>,
    ) -> Result<(), Error> {
        // A sender can reserve before drain and publish after the queue
        // was emptied. Preserve any admission completed before close.
        tokio::select! {
            result = &mut done => result.unwrap_or(Err(Error::Closed)),
            _ = self.0.closed() => done.try_recv().unwrap_or(Err(Error::Closed)),
        }
    }
}

#[derive(Clone, Copy, Eq, PartialEq)]
pub(super) struct Facts {
    pub layout: Layout,
    pub visible: Option<u64>,
    pub path: u64,
    pub resume: u64,
    pub paused: bool,
    pub revoked: bool,
    pub closed: bool,
}

#[derive(Clone)]
pub struct Control(
    pub(super) watch::Sender<Facts>,
    watch::Receiver<MoshHealth>,
    Arc<AtomicU64>,
);

impl Control {
    pub fn health(&self) -> watch::Receiver<MoshHealth> {
        self.1.clone()
    }

    /// Key bytes taken over for sending, counted before their write returns.
    /// [Target::echoed] counts in the same bytes.
    pub fn taken(&self) -> u64 {
        self.2.load(Ordering::Acquire)
    }

    pub fn view(&self, layout: Layout, visible: Option<u64>) {
        self.0.send_modify(|s| {
            s.layout = layout;
            s.visible = visible;
        });
    }
    pub fn path_changed(&self) {
        self.0.send_modify(|s| s.path += 1);
    }
    pub fn suspend(&self) {
        self.0.send_modify(|s| s.paused = true);
    }
    /// Called after reconciling permission, generation and outstanding resources.
    pub fn resume(&self) {
        self.0.send_if_modified(|s| {
            if !s.paused {
                return false;
            }
            s.resume += 1;
            s.paused = false;
            true
        });
    }
    #[cfg(test)]
    pub(crate) fn revoked(&self) -> bool {
        self.0.borrow().revoked
    }
    pub fn revoke(&self) {
        self.0.send_modify(|s| s.revoked = true);
    }
    pub fn close(&self) {
        self.0.send_modify(|s| s.closed = true);
    }
}

/// A refresh result can only complete its own request, once.
pub struct Refresh {
    pub request: Request,
    pub(super) reply: oneshot::Sender<bool>,
}

impl Refresh {
    pub(crate) async fn cancelled(&mut self) {
        self.reply.closed().await;
    }

    pub fn finish(self, usable: bool) {
        let _ = self.reply.send(usable);
    }
}

/// What the peer says about the input a screen already shows.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Target {
    /// Key bytes that had been with the program for some time when the peer
    /// made this screen, counted from the start of the session. Never fewer
    /// than on the screen before. None when the peer reported what no
    /// correct peer does; nothing else about the session depends on it.
    pub echoed: Option<u64>,
    /// Pause between sends, in milliseconds: half the round trip.
    pub interval_ms: u64,
}

type Slot = Arc<Mutex<Option<(Paint, Guard)>>>;

/// Closing an abandoned reader cancels its offer even if the reader still
/// holds the handle. A callback already in progress holds its own guard.
pub(super) struct Flight {
    slot: Slot,
    pub last: bool,
    pub reply: oneshot::Receiver<Confirmation>,
}

impl Drop for Flight {
    fn drop(&mut self) {
        self.slot.lock().unwrap().take();
    }
}

pub struct Offer {
    /// None for a title or a gap without a screen. It holds for a session
    /// that has presented this offer, not before.
    pub target: Option<Target>,
    slot: Slot,
    reply: oneshot::Sender<Confirmation>,
    facts: watch::Receiver<Facts>,
}

impl Offer {
    pub fn present(
        self,
        layout: Layout,
        visible: Option<u64>,
        apply: impl FnOnce(Delivery) -> Result<(), moke_vt::Error>,
    ) -> Result<bool, moke_vt::Error> {
        let (paint, _guard) = self
            .slot
            .lock()
            .unwrap()
            .take()
            .ok_or(moke_vt::Error::Closed)?;
        let facts = *self.facts.borrow();
        if self.reply.is_closed() || facts.closed {
            return Err(moke_vt::Error::Closed);
        }
        if facts.layout != layout {
            return Ok(false);
        }
        let visible = visible.filter(|epoch| Some(*epoch) == facts.visible);
        let Some(receipt) = paint.present(layout, visible, apply)? else {
            return Ok(false);
        };
        self.reply
            .send(receipt)
            .map_err(|_| moke_vt::Error::Closed)?;
        Ok(true)
    }
}

pub enum Event {
    Draining,
    Paint(Offer),
    Ended(Result<(), Error>),
}

pub struct Reader {
    pub(super) draining: oneshot::Receiver<()>,
    pub(super) drained: bool,
    pub(super) paint: mpsc::Receiver<Offer>,
    pub(super) end: oneshot::Receiver<Result<(), Error>>,
}

impl Reader {
    /// A drain indication has its own slot even with a full display queue.
    pub async fn next(&mut self) -> Event {
        tokio::select! {
            biased;
            result = &mut self.draining, if !self.drained => {
                self.drained = true;
                if result.is_ok() { Event::Draining } else { Event::Ended(Err(Error::Closed)) }
            }
            result = &mut self.end, if self.drained => Event::Ended(result.unwrap_or(Err(Error::Closed))),
            Some(offer) = self.paint.recv() => Event::Paint(offer),
        }
    }
}

pub struct Client {
    pub writer: Writer,
    pub reader: Reader,
    pub control: Control,
}

pub(super) struct Ports {
    pub writes: mpsc::Receiver<Entry>,
    pub facts: watch::Receiver<Facts>,
    pub status: watch::Sender<MoshHealth>,
    taken: Arc<AtomicU64>,
    pub draining: Option<oneshot::Sender<()>>,
    pub paint: mpsc::Sender<Offer>,
    pub end: Option<oneshot::Sender<Result<(), Error>>>,
}

impl Ports {
    pub fn new(layout: Layout) -> (Self, Client) {
        let (control, facts) = watch::channel(Facts {
            layout,
            visible: None,
            path: 0,
            resume: 0,
            paused: false,
            revoked: false,
            closed: false,
        });
        let (writer, writes) = mpsc::channel(1);
        let (draining, drain) = oneshot::channel();
        let (paint, offers) = mpsc::channel(1);
        let (end, completion) = oneshot::channel();
        let (status, health) = watch::channel(MoshHealth {
            status: Status::Connecting,
            age_seconds: 0,
            path: 0,
            resumes: 0,
            send_failure: None,
        });
        let taken = Arc::new(AtomicU64::new(0));
        (
            Self {
                writes,
                facts,
                status,
                taken: taken.clone(),
                draining: Some(draining),
                paint,
                end: Some(end),
            },
            Client {
                writer: Writer(writer),
                reader: Reader {
                    draining: drain,
                    drained: false,
                    paint: offers,
                    end: completion,
                },
                control: Control(control, health, taken),
            },
        )
    }

    pub fn take(&self, keys: usize) {
        self.taken.fetch_add(keys as u64, Ordering::Release);
    }

    pub fn offer(
        &self,
        paint: Paint,
        target: Option<Target>,
        last: bool,
        guard: Guard,
    ) -> Result<Flight, Error> {
        let slot = Arc::new(Mutex::new(Some((paint, guard))));
        let (reply, rx) = oneshot::channel();
        self.paint
            .try_send(Offer {
                target,
                slot: slot.clone(),
                reply,
                facts: self.facts.clone(),
            })
            .map_err(|_| Error::Closed)?;
        Ok(Flight {
            slot,
            last,
            reply: rx,
        })
    }

    pub fn drain(&mut self) {
        if let Some(signal) = self.draining.take() {
            self.writes.close();
            while self.writes.try_recv().is_ok() {}
            let _ = signal.send(());
        }
    }

    pub fn end(&mut self, result: Result<(), Error>) {
        self.drain();
        if let Some(signal) = self.end.take() {
            let _ = signal.send(result);
        }
    }
}

#[cfg(test)]
impl Refresh {
    pub(crate) fn test_request(id: u64) -> (Self, oneshot::Receiver<bool>) {
        let (reply, rx) = oneshot::channel();
        (
            Self {
                request: Request {
                    id,
                    path: id,
                    needed: id == 1,
                },
                reply,
            },
            rx,
        )
    }
}
