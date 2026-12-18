// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The terminal has one mutable owner. Only frozen rows leave its inbox.
use super::*;
use moke_vt::engine::{
    EngineEffect, EngineEvent, EngineUpdate, FrozenFrame, VtFrameRequest, VtFrameStamp, VtInput,
};
use std::collections::VecDeque;
use tokio::sync::OwnedSemaphorePermit;

pub struct Snapshot {
    pub routes: Vec<moke_vt::engine::VtScrollRoute>,
    pub established: bool,
    pub through: u64,
    pub gap: bool,
    pub title: String,
    pub update: EngineUpdate,
    pub stage: Stage,
    pub exit: Option<u32>,
    pub display_code: i32,
    pub nonce: Option<String>,
    pub capability: Option<TmuxCapability>,
    pub failure: Option<SshError>,
}

struct Queued {
    sequence: u64,
    expires: Duration,
    bytes: usize,
    event: EngineEvent,
    _permit: OwnedSemaphorePermit,
}

pub struct Display {
    pub(super) insert: Option<oneshot::Sender<InputResult>>,
    pub(super) established: bool,
    pub(super) access: Option<super::borrow::Access>,
    pub(crate) terminal: Terminal,
    pub(crate) stage: Stage,
    pub(crate) size: Size,
    pub(crate) queue: Writes,
    pub(crate) context: Context,
    pub(crate) token: u64,
    pub(crate) nonce: Option<String>,
    pub(crate) capability: Option<TmuxCapability>,
    pub(crate) failure: Option<SshError>,
    pub(crate) exit: Option<u32>,
    pub(crate) display_code: i32,
    pub(crate) changed: watch::Sender<u64>,
    root: String,
    title: String,
    update: EngineUpdate,
    events: VecDeque<Queued>,
    lost: u64,
    bytes: usize,
    port: Port,
    base: Option<OwnedSemaphorePermit>,
    pending: Option<(FrozenFrame, OwnedSemaphorePermit, Duration)>,
    binding: i64,
}

impl Display {
    pub fn failure(&self) -> Option<SshError> {
        self.failure.clone()
    }
    pub(super) fn new(
        spec: &Start,
        port: Port,
        changed: watch::Sender<u64>,
    ) -> moke_vt::Result<Self> {
        let mut terminal = Terminal::new(spec.size, 2000.max(spec.size.rows as usize))?;
        let update =
            terminal.apply_mutation(spec.id.clone(), Mutation::CursorStyle(spec.cursor))?;
        let mut d = Self {
            insert: None,
            established: false,
            access: None,
            root: spec.id.clone(),
            stage: Stage::Connecting,
            size: spec.size,
            terminal,
            update,
            changed,
            context: Context::default(),
            token: 0,
            queue: Writes::default(),
            nonce: None,
            capability: None,
            failure: None,
            display_code: 0,
            exit: None,
            title: String::new(),
            events: VecDeque::new(),
            lost: 0,
            bytes: 0,
            port,
            base: None,
            pending: None,
            binding: 0,
        };
        if let Some(palette) = spec.palette {
            d.apply(Mutation::Palette(Box::new(palette)))?;
        }
        d.local(&spec.text.connecting)?;
        d.dirty();
        Ok(d)
    }
    pub fn dirty(&self) {
        self.changed.send_modify(|v| *v += 1);
    }
    pub(crate) fn now(&self) -> Duration {
        self.port.clock.sample().elapsed
    }
    pub fn snapshot(&mut self, after: u64) -> Snapshot {
        let now = self.now();
        let through = *self.changed.borrow();
        let mut update = self.update.clone();
        for item in self.events.drain(..) {
            if item.sequence > after {
                if item.expires > now {
                    update.events.push(item.event);
                } else {
                    self.lost = self.lost.max(item.sequence);
                }
            }
        }
        self.bytes = 0;
        use moke_vt::engine::{VtScrollMode::*, VtScrollRoute};
        let routes = [Smart, Wheel, Arrows]
            .into_iter()
            .map(|mode| {
                self.terminal
                    .current_scroll_route(mode)
                    .unwrap_or(VtScrollRoute::Ignore)
            })
            .collect();
        Snapshot {
            routes,
            established: self.established,
            through,
            gap: after < self.lost,
            title: self.title.clone(),
            update,
            stage: self.stage,
            exit: self.exit,
            display_code: self.display_code,
            nonce: self.nonce.clone(),
            capability: self.capability,
            failure: self.failure.clone(),
        }
    }
    fn event(&mut self, event: EngineEvent) -> moke_vt::Result<()> {
        use EngineEffect as E;
        let bytes = 128
            + match &event.effect {
                E::Reply(bytes) => {
                    if self.stage == Stage::Ready
                        && self.queue.admit(self.stage, bytes.clone(), Source::Reply)
                            != InputResult::Accepted
                    {
                        return Err(moke_vt::Error::Limit);
                    }
                    return Ok(());
                }
                E::Title(text) => {
                    self.title = text.chars().take(1024).collect();
                    return Ok(());
                }
                E::Clipboard { text, .. } => text.len(),
                E::Directory { uri, .. } => uri.len(),
                E::Notification(title, body) => title.as_ref().map_or(0, String::len) + body.len(),
                E::Color { changes, .. } => changes.len() * 8,
                _ => 0,
            };
        let sequence = *self.changed.borrow() + 1;
        while self.events.len() >= 64 || self.bytes + bytes > 16384 {
            let Some(old) = self.events.pop_front() else {
                self.lost = sequence;
                return Ok(());
            };
            self.bytes -= old.bytes;
            self.lost = old.sequence;
        }
        let Ok(permit) = self
            .port
            .effects
            .clone()
            .try_acquire_many_owned(bytes as u32)
        else {
            self.lost = sequence;
            return Ok(());
        };
        self.bytes += bytes;
        self.events.push_back(Queued {
            sequence,
            expires: self.now() + Duration::from_secs(5),
            bytes,
            event,
            _permit: permit,
        });
        Ok(())
    }
    pub(super) fn apply(&mut self, m: Mutation) -> moke_vt::Result<()> {
        let mut update = self.terminal.apply_mutation(self.root.clone(), m)?;
        for event in update.events.drain(..) {
            self.event(event)?;
        }
        self.queue
            .invalidate_scroll(self.token, update.input_generation);
        self.update = update;
        self.dirty();
        Ok(())
    }
    pub(super) fn feed(&mut self, bytes: Vec<u8>) -> moke_vt::Result<()> {
        self.apply(Mutation::Feed {
            bytes,
            visible: self.context.visible,
            visibility_epoch: self.context.epoch,
        })
    }
    pub(super) fn local(&mut self, text: &str) -> moke_vt::Result<()> {
        if !text.is_empty() {
            self.feed(format!("\r\n{text}\r\n").into_bytes())?;
        }
        Ok(())
    }
    pub fn context(&mut self, context: Context, token: u64) -> moke_vt::Result<()> {
        if context.epoch < self.context.epoch || context.inputs < self.context.inputs {
            return Err(moke_vt::Error::Stale);
        }
        let visibility =
            (context.visible, context.epoch) != (self.context.visible, self.context.epoch);
        if context != self.context
            && let Some(receipt) = self.insert.take()
        {
            let _ = receipt.send(InputResult::Stale);
        }
        self.context = context;
        self.token = token;
        self.queue
            .invalidate_scroll(token, self.update.input_generation);
        if visibility && !self.stage.terminal() {
            self.feed(vec![])?;
        }
        Ok(())
    }
    pub fn control(&mut self, m: Mutation) -> moke_vt::Result<Option<moke_vt::Point>> {
        match &m {
            Mutation::Resize { size, .. } => {
                if self.stage == Stage::Ready
                    && self.queue.resize(pty(*size)) != InputResult::Accepted
                {
                    return Err(moke_vt::Error::Limit);
                }
                self.size = *size;
            }
            Mutation::Reset | Mutation::Palette(_) | Mutation::CursorStyle(_) => {}
            _ => return Err(moke_vt::Error::Bounds),
        }
        self.apply(m)?;
        Ok(self.update.anchor)
    }
    pub fn insert(
        &mut self,
        input: VtInput,
        expected: Context,
        receipt: oneshot::Sender<InputResult>,
    ) {
        if self.insert.is_some() {
            let _ = receipt.send(InputResult::Busy);
            return;
        }
        let result = self.input(Input::Encode(input, 1), Source::Attachment(expected));
        if result == InputResult::Accepted {
            self.insert = Some(receipt);
        } else {
            let _ = receipt.send(result);
        }
    }
    pub fn input(&mut self, input: Input, source: Source) -> InputResult {
        if self.stage != Stage::Ready {
            return if self.stage.terminal() {
                InputResult::Closed
            } else {
                InputResult::NotReady
            };
        }
        if let Source::Attachment(context) = source
            && (!context.visible || self.context != context)
        {
            return InputResult::Stale;
        }
        if let Source::Scroll(token, mode) = source
            && (self.token != token || self.update.input_generation != mode)
        {
            return InputResult::Stale;
        }
        let bytes = match input {
            Input::Bytes(data) => data,
            Input::Encode(value, count) => {
                if count == 0 || count > 1024 {
                    return InputResult::TooLarge;
                }
                let Ok(Some(bytes)) = self
                    .terminal
                    .encode_input(self.update.encoding_revision, value)
                else {
                    return InputResult::Stale;
                };
                if bytes.len().saturating_mul(count) > crate::rules::INPUT {
                    return InputResult::TooLarge;
                }
                bytes.repeat(count)
            }
        };
        self.queue.admit(self.stage, bytes, source)
    }
    pub fn detach(&mut self, binding: i64) {
        if self.binding == binding {
            let _ = self.terminal.detach_view(binding);
            self.base = None;
            self.pending = None;
            self.binding = 0;
        }
    }
    pub fn frame(&mut self, q: VtFrameRequest) -> moke_vt::Result<FrozenFrame> {
        use moke_vt::Error;
        if q.binding < self.binding || q.session_id != self.root {
            return Err(Error::Stale);
        }
        if q.binding != self.binding && self.binding != 0 {
            self.detach(self.binding);
        }
        if let Some((frame, _, expires)) = &self.pending {
            if self.now() < *expires
                && q.pending_id == frame.stamp().frame_id
                && self.binding == q.binding
            {
                return Ok(frame.clone());
            }
            if q.pending_id != 0 {
                return Err(Error::Stale);
            }
            self.terminal
                .discard_frame(self.binding, frame.stamp().frame_id)?;
            self.pending = None;
        }
        // Account for native storage, wire and decoded rows across all sessions.
        let available = self.port.frame_budget.available_permits().min(128 << 20);
        if available < 6144 {
            return Err(Error::Limit);
        }
        let mut permit = self
            .port
            .frame_budget
            .clone()
            .try_acquire_many_owned(available as u32)
            .map_err(|_| Error::Limit)?;
        let frame = self.terminal.freeze_frame(q, available / 3)?;
        self.binding = frame.stamp().binding;
        let charge = frame.retained_bytes() * 3;
        if charge > available {
            self.terminal
                .discard_frame(self.binding, frame.stamp().frame_id)?;
            return Err(Error::Limit);
        }
        drop(permit.split(available - charge));
        self.pending = Some((frame.clone(), permit, self.now() + Duration::from_secs(5)));
        Ok(frame)
    }
    pub fn confirm(&mut self, stamp: VtFrameStamp) -> moke_vt::Result<()> {
        if self.binding != stamp.binding {
            return Err(moke_vt::Error::Stale);
        }
        if let Some((frame, _, expires)) = &self.pending
            && frame.stamp() == &stamp
        {
            if self.now() >= *expires {
                self.terminal.discard_frame(stamp.binding, stamp.frame_id)?;
                self.pending = None;
                return Err(moke_vt::Error::Stale);
            }
            self.terminal.confirm_frame(&stamp)?;
            self.base = self.pending.take().map(|(_, permit, _)| permit);
            return Ok(());
        }
        self.terminal.confirm_frame(&stamp)
    }
    pub fn terminal(&mut self) -> &mut Terminal {
        &mut self.terminal
    }
}
pub enum Input {
    Bytes(Vec<u8>),
    Encode(VtInput, usize),
}
