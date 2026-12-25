// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The terminal has one mutable owner. Only frozen rows leave its inbox.
use super::predict::{Predictor, Screen};
use super::status::ProgramStatus;
use super::*;
use crate::port::FRAME_BUDGET;
use moke_vt::engine::{
    EngineEffect, EngineEvent, EngineUpdate, FrozenFrame, Shadow, VtExtraKey, VtFrameRequest,
    VtFrameStamp, VtInput,
};
use std::collections::VecDeque;
use tokio::sync::OwnedSemaphorePermit;

const FRAME_COPIES: usize = 3;
/// The most a frame may take that also holds rows around the screen. Once
/// confirmed it stays until the next one is, which needs its own room. This
/// leaves enough for the screens that devices reach, not for every size.
const AROUND_BYTES: usize = 8 << 20;

// A confirmed base stays pinned until the candidate is acknowledged. No
// other session can free those bytes for us, so only external pressure is retryable.
fn charge_frame(
    budget: &Arc<tokio::sync::Semaphore>,
    permit: &mut OwnedSemaphorePermit,
    base: usize,
    bytes: usize,
) -> moke_vt::Result<()> {
    use moke_vt::Error;
    let remaining = FRAME_BUDGET
        .saturating_sub(base)
        .saturating_sub(permit.num_permits());
    if bytes > remaining / FRAME_COPIES {
        return Err(Error::Limit);
    }
    let cost = (bytes * FRAME_COPIES) as u32;
    permit.merge(
        budget
            .clone()
            .try_acquire_many_owned(cost)
            .map_err(|_| Error::FrameBusy)?,
    );
    Ok(())
}

pub struct Snapshot {
    pub mosh: Option<crate::udp::MoshHealth>,
    pub routes: Vec<moke_vt::engine::VtScrollRoute>,
    pub established: bool,
    pub through: u64,
    pub gap: bool,
    pub title: String,
    pub update: EngineUpdate,
    /// What the programs report of themselves, while the link is up.
    pub program: Option<ProgramStatus>,
    pub percent: Option<u8>,
    /// Where the text is now that the host reads.
    pub reading: Option<moke_vt::engine::Reading>,
    pub stage: Stage,
    /// Counts the questions of the server while one is asked, and is 0 else.
    pub question: u64,
    pub exit: Option<u32>,
    pub display_code: i32,
    pub nonce: Option<String>,
    pub capability: Option<TmuxCapability>,
    pub failure: Option<SshError>,
    /// The localized failure line's key, empty unless the connection failed.
    pub failure_key: String,
}

struct Queued {
    sequence: u64,
    expires: Duration,
    bytes: usize,
    event: EngineEvent,
    _permit: Option<OwnedSemaphorePermit>,
}

#[derive(Default)]
struct Effects {
    queue: VecDeque<Queued>,
    clipboard: Option<Queued>,
    bytes: usize,
    lost: u64,
}
impl Effects {
    fn miss(&mut self, sequence: u64) {
        self.lost = self.lost.max(sequence);
    }

    fn push(
        &mut self,
        event: EngineEvent,
        sequence: u64,
        now: Duration,
        budget: &Arc<tokio::sync::Semaphore>,
    ) {
        use EngineEffect as E;
        let expires = now + Duration::from_secs(5);
        let bytes = 128
            + match &event.effect {
                E::Clipboard { text, .. } => {
                    if text.len() > moke_vt::MAX_CLIPBOARD {
                        self.miss(sequence);
                        return;
                    }
                    // A newer clipboard value supersedes the previous one by design.
                    self.clipboard = Some(Queued {
                        sequence,
                        expires,
                        event,
                        bytes: 0,
                        _permit: None,
                    });
                    return;
                }
                E::Directory { uri, .. } => uri.len(),
                E::Notification(title, body) => title.as_ref().map_or(0, String::len) + body.len(),
                E::Color { changes, .. } => changes.len() * 8,
                _ => 0,
            };
        if bytes > 16384 {
            self.miss(sequence);
            return;
        }
        while self.queue.len() >= 64 || self.bytes + bytes > 16384 {
            let old = self.queue.pop_front().expect("nonempty event queue");
            self.bytes -= old.bytes;
            self.miss(old.sequence);
        }
        let Ok(permit) = budget.clone().try_acquire_many_owned(bytes as u32) else {
            self.miss(sequence);
            return;
        };
        self.bytes += bytes;
        self.queue.push_back(Queued {
            sequence,
            expires,
            event,
            bytes,
            _permit: Some(permit),
        });
    }

    fn drain(&mut self, after: u64, now: Duration, out: &mut Vec<EngineEvent>) -> bool {
        // Delivery may be cancelled after this turn. A reader returning
        // without the receipt must see a gap, never a silent empty replay.
        let mut gap = after < self.lost;
        for item in self.queue.drain(..).chain(self.clipboard.take()) {
            self.lost = self.lost.max(item.sequence);
            if item.sequence > after {
                if item.expires > now {
                    out.push(item.event);
                } else {
                    gap = true;
                }
            }
        }
        self.bytes = 0;
        out.sort_unstable_by_key(|e| e.sequence);
        gap
    }
}

pub struct Display {
    pub(super) approval_cancelled: bool,
    pub(super) insert: Option<oneshot::Sender<InputResult>>,
    /// Decides the queued insert once, between its dequeue and a withdrawal.
    pub(super) claim: Option<Arc<AttachClaim>>,
    #[cfg(test)]
    pub(super) before_claim: Option<(oneshot::Sender<()>, oneshot::Receiver<()>)>,
    pub(super) established: bool,
    pub(super) presentation: Option<crate::udp::Control>,
    pub(super) mosh: Option<crate::udp::MoshHealth>,
    pub(super) focus: Focus,
    pub(super) status: super::status::Status,
    /// None shows only what the peer sent, for the rest of the session.
    pub(super) predictor: Option<Predictor>,
    /// The bytes of all input that left the queue for the link.
    pub(super) handed: u64,
    /// The input that the last presented screen covers.
    #[cfg(test)]
    pub(super) covered: u64,
    /// The states presented so far, drawn or not.
    #[cfg(test)]
    pub(super) presented: usize,
    /// Everything that was ever shown over the screen, however briefly.
    #[cfg(test)]
    pub(super) shadows: Vec<Shadow>,
    /// The pane that the last input or screen belonged to.
    followed: u64,
    layout_epoch: u64,
    deferred_size: Option<Size>,
    /// The host should hear of the size only once it stays.
    pub(super) unsettled: bool,
    /// Given up when the terminal fails for good, which no caller of a turn
    /// can repair. The session ends then.
    pub(super) sound: Option<Sound>,
    pub(super) access: Option<super::borrow::Access>,
    pub(super) extension: Option<Arc<dyn std::any::Any + Send + Sync>>,
    pub(crate) terminal: Terminal,
    pub(crate) stage: Stage,
    pub(crate) size: Size,
    pub(crate) queue: Writes,
    pub(crate) context: Context,
    pub(super) pane: Arc<Mutex<u64>>,
    pub(crate) token: u64,
    pub(crate) nonce: Option<String>,
    pub(crate) capability: Option<TmuxCapability>,
    pub(crate) failure: Option<SshError>,
    pub(crate) failure_key: String,
    /// It was on show at least once.
    pub(super) seen: Arc<std::sync::atomic::AtomicBool>,
    pub(super) asking: Option<ask::Asking>,
    pub(super) questions: u64,
    pub(crate) ready: Option<moke_domain::tmux_machine::TmuxReady>,
    pub(crate) exit: Option<u32>,
    pub(crate) display_code: i32,
    pub(crate) changed: watch::Sender<u64>,
    root: String,
    title: String,
    drawn_title: u64,
    update: EngineUpdate,
    effects: Effects,
    pub(super) rejected_writes: u64,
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
        spec: &Seed,
        port: Port,
        changed: watch::Sender<u64>,
    ) -> moke_vt::Result<Self> {
        let mut terminal = Terminal::new(spec.size, 2000.max(spec.size.rows as usize))?;
        let update =
            terminal.apply_mutation(spec.id.clone(), Mutation::CursorStyle(spec.cursor))?;
        let now = port.clock.sample().elapsed;
        let mut d = Self {
            approval_cancelled: false,
            insert: None,
            claim: None,
            #[cfg(test)]
            before_claim: None,
            established: false,
            presentation: None,
            mosh: None,
            focus: Focus::new(now),
            status: Default::default(),
            predictor: None,
            handed: 0,
            #[cfg(test)]
            covered: 0,
            #[cfg(test)]
            presented: 0,
            #[cfg(test)]
            shadows: Vec::new(),
            followed: 0,
            layout_epoch: 1,
            deferred_size: None,
            unsettled: false,
            sound: None,
            access: None,
            extension: None,
            root: spec.id.clone(),
            stage: Stage::Connecting,
            size: spec.size,
            terminal,
            update,
            changed,
            context: Context::default(),
            pane: Arc::default(),
            token: 0,
            queue: Writes::default(),
            nonce: None,
            capability: None,
            failure: None,
            failure_key: String::new(),
            seen: Arc::default(),
            asking: None,
            questions: 0,
            ready: None,
            display_code: 0,
            exit: None,
            title: String::new(),
            drawn_title: 0,
            effects: Effects::default(),
            rejected_writes: 0,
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
        let gap = self.effects.drain(after, now, &mut update.events);
        use moke_vt::engine::{VtScrollMode::*, VtScrollRoute};
        let routes = [Smart, Wheel, Arrows]
            .into_iter()
            .map(|mode| {
                self.terminal
                    .current_scroll_route(mode)
                    .unwrap_or(VtScrollRoute::Ignore)
            })
            .collect();
        let up = self.stage == Stage::Ready;
        Snapshot {
            mosh: self.mosh.filter(|_| up),
            routes,
            established: self.established,
            through,
            gap,
            title: self.title.clone(),
            update,
            program: self.status.shown().filter(|_| up).cloned(),
            percent: self.status.percent().filter(|_| up),
            reading: self.terminal.reading(),
            stage: self.stage,
            question: self.question(),
            exit: self.exit,
            display_code: self.display_code,
            nonce: self.nonce.clone(),
            capability: self.capability,
            failure: self.failure.clone(),
            failure_key: self.failure_key.clone(),
        }
    }
    pub(super) fn generated(&mut self, bytes: Vec<u8>, source: Source) {
        if self.queue.admit(self.stage, bytes, source) != InputResult::Accepted {
            self.rejected_writes = self.rejected_writes.saturating_add(1);
        }
    }
    fn event(&mut self, event: EngineEvent) {
        match event.effect {
            EngineEffect::Reply(bytes) => {
                if self.stage == Stage::Ready {
                    self.generated(bytes, Source::Reply);
                }
            }
            EngineEffect::Title(text) => self.title = text.chars().take(1024).collect(),
            _ => {
                let sequence = *self.changed.borrow() + 1;
                self.effects
                    .push(event, sequence, self.now(), &self.port.effects);
            }
        }
    }
    pub(super) fn apply(&mut self, m: Mutation) -> moke_vt::Result<()> {
        self.mutate(m, true)
    }

    fn mutate(&mut self, m: Mutation, replies: bool) -> moke_vt::Result<()> {
        self.terminal.at(self.now());
        let result = self.terminal.apply_mutation(self.root.clone(), m);
        if matches!(result, Err(moke_vt::Error::Native)) {
            // Recorded before any caller hears of it and can stop the session.
            self.sound = None;
        }
        let mut update = result?;
        for event in update.events.drain(..) {
            if replies || !matches!(event.effect, EngineEffect::Reply(_)) {
                self.event(event);
            }
        }
        self.queue
            .invalidate_scroll(self.token, update.input_generation);
        self.focus.asked(update.focus_request);
        let now = self.now();
        for signal in update.programs.drain(..) {
            self.status.hear(signal, now);
        }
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
    pub(super) fn report_focus(&mut self) -> Option<Write> {
        let report = self.focus.due(self.now())?;
        Some(Write::Data(report.to_vec(), Source::Focus))
    }
    pub(super) fn hear(&mut self, health: Option<crate::udp::MoshHealth>) {
        if let Some(health) = health {
            let online = health.status == crate::udp::MoshStatus::Online;
            let reached = online && health.send_failure.is_none();
            self.focus.reached(reached, self.now());
        }
        self.mosh = health;
    }
    fn layout(&self) -> moke_vt::replica::Layout {
        moke_vt::replica::Layout {
            cols: self.size.cols,
            rows: self.size.rows,
            epoch: self.layout_epoch,
        }
    }

    fn visible(&self) -> Option<u64> {
        self.context.visible.then_some(self.context.epoch as u64)
    }

    fn change_layout(&mut self) {
        self.layout_epoch += 1;
        self.publish_view();
        self.forget_predictions();
    }

    pub(super) fn publish_view(&self) {
        if let Some(control) = &self.presentation {
            control.view(self.layout(), self.visible());
        }
    }

    /// A rendered batch is local display output, never a source of wire replies.
    fn render(&mut self, bytes: Vec<u8>, visible: Option<u64>) -> moke_vt::Result<()> {
        self.mutate(
            Mutation::Feed {
                bytes,
                visible: visible.is_some(),
                visibility_epoch: self.context.epoch,
            },
            false,
        )
    }

    pub(super) fn paint(&mut self, offer: crate::udp::Offer) -> moke_vt::Result<()> {
        let target = offer.target;
        let presented = offer.present(self.layout(), self.visible(), |delivery| {
            // A quiet server still sends states. The host need not hear of them.
            if delivery.bytes.is_empty() && delivery.title.is_none() && delivery.missed.is_none() {
                return Ok(());
            }
            if let Some(title) = delivery.title
                && title.revision > self.drawn_title
            {
                self.drawn_title = title.revision;
                self.title = title.text.chars().take(1024).collect();
            }
            if delivery.missed.is_some() {
                self.effects.miss(*self.changed.borrow() + 1);
            }
            self.render(delivery.bytes, delivery.visibility)
        })?;
        if let Some(target) = target.filter(|_| presented) {
            #[cfg(test)]
            {
                self.covered = target.echoed.unwrap_or(self.covered);
                self.presented += 1;
            }
            self.follow_pane();
            match target.echoed {
                Some(echoed) => {
                    // Output alone leaves nothing to compare it with.
                    let waits = self.predictor.as_ref().is_some_and(Predictor::waits);
                    let rows = if waits { self.size.rows } else { 0 };
                    self.predict(rows, |p, now, screen| {
                        p.shown(echoed, target.interval_ms, now, screen);
                    });
                }
                None => self.stop_predicting(),
            }
        }
        Ok(())
    }

    /// Input is leaving for the link and cannot be withdrawn any more.
    pub(super) fn hand_over(&mut self, bytes: &[u8], source: Source) {
        self.handed += bytes.len() as u64;
        self.follow_pane();
        match source {
            Source::Key => {
                let end = self.handed;
                self.predict(self.size.rows, |p, now, screen| {
                    p.typed(bytes, end, now, screen);
                });
            }
            Source::Mouse | Source::Scroll(..) => {
                if let Some(predictor) = &mut self.predictor {
                    predictor.part();
                }
            }
            Source::User => {
                let end = self.handed;
                self.predict(self.size.rows, |p, now, screen| {
                    p.pasted(bytes, end, now, screen);
                });
            }
            Source::Focus => {}
            Source::Submit
            | Source::Login
            | Source::Reply
            | Source::Attachment(_) => self.forget_predictions(),
        }
    }

    /// The link has taken all input it was handed. Positions mean nothing
    /// unless both sides count the same.
    pub(super) fn check_taken(&mut self) {
        if let Some(control) = &self.presentation
            && control.taken() != self.handed
        {
            self.stop_predicting();
        }
    }

    pub(super) fn prediction_due(&self) -> Option<Duration> {
        self.predictor.as_ref()?.due()
    }

    pub(super) fn expire_predictions(&mut self) {
        if self.prediction_due().is_some_and(|due| due <= self.now()) {
            self.predict(self.size.rows, |p, now, _| p.expire(now));
        }
    }

    fn forget_predictions(&mut self) {
        if let Some(predictor) = &mut self.predictor {
            predictor.clear();
        }
        self.cast(None);
    }

    pub(super) fn stop_predicting(&mut self) {
        self.predictor = None;
        self.cast(None);
    }

    /// Replaces what is shown over the screen.
    fn cast(&mut self, shadow: Option<Shadow>) {
        #[cfg(test)]
        self.shadows.extend(shadow.clone());
        if self.terminal.shadow() != shadow.as_ref() {
            // This fails only without a terminal, and then nothing shows.
            let _ = self.apply(Mutation::Shadow(shadow));
        }
    }

    /// Another pane may hold another program.
    fn follow_pane(&mut self) {
        let pane = *self.pane.lock().unwrap();
        if std::mem::replace(&mut self.followed, pane) != pane
            && let Some(predictor) = &mut self.predictor
        {
            predictor.part();
        }
    }

    fn predict(&mut self, rows: u16, step: impl FnOnce(&mut Predictor, Duration, &Screen)) {
        let now = self.now();
        let Some(predictor) = &mut self.predictor else {
            return;
        };
        match Screen::read(&mut self.terminal, rows) {
            Ok(screen) => {
                step(predictor, now, &screen);
                let shadow = super::predict::shadow(predictor, &screen);
                self.cast(shadow);
            }
            Err(_) => self.stop_predicting(),
        }
    }

    pub(super) fn enter_drawn_mode(&mut self) -> moke_vt::Result<()> {
        self.publish_view();
        // Calling this hidden would bar the session from the clipboard until
        // the host next says who is in front.
        self.render(b"\x1b[?1h".to_vec(), self.visible())?;
        let budget = self.port.screen_budget.clone();
        self.apply(Mutation::Drawn(Some(budget)))
    }

    pub(super) fn leave_drawn_mode(&mut self) -> moke_vt::Result<()> {
        self.stop_predicting();
        // Resetting the scrolling region homes the cursor. Save it first,
        // then clear the restored pen without clearing text or history.
        self.render(b"\x1b7\x1b[r\x1b8\x1b[0m\x1b[?9;1000;1002;1003;1005;1006;1015;1016l\x1b[?1;66;1004;2004;5l\x1b>\x1b[?25h".to_vec(), self.visible())?;
        // Nobody draws the rows of a new size again, so they move as usual.
        self.apply(Mutation::Drawn(None))?;
        if let Some(size) = self.deferred_size.take() {
            self.control(Mutation::Resize { size, anchor: None })?;
        }
        Ok(())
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
        if context.visible {
            self.seen.store(true, std::sync::atomic::Ordering::Release);
        }
        if context != self.context
            && let Some(receipt) = self.insert.take()
        {
            self.claim = None;
            let _ = receipt.send(InputResult::Stale);
        }
        self.context = context;
        self.focus.seen(context.visible, self.now());
        if visibility {
            self.publish_view();
        }
        self.token = token;
        self.queue
            .invalidate_scroll(token, self.update.input_generation);
        if visibility && !self.stage.terminal() {
            self.feed(vec![])?;
        }
        Ok(())
    }
    pub fn control(&mut self, m: Mutation) -> moke_vt::Result<()> {
        match m {
            Mutation::Resize { size, .. }
                if self.stage == Stage::Draining && self.presentation.is_some() =>
            {
                self.deferred_size = Some(size);
            }
            Mutation::Resize { size, .. } => {
                self.apply(m)?;
                self.unsettled |= self.terminal.defers();
                self.size = size;
                self.change_layout();
                if self.stage == Stage::Ready {
                    self.queue.resize(pty(size), false);
                }
            }
            Mutation::Reset => {
                self.apply(m)?;
                self.change_layout();
            }
            Mutation::Palette(_) | Mutation::CursorStyle(_) => self.apply(m)?,
            _ => return Err(moke_vt::Error::Bounds),
        }
        Ok(())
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
    /// Queues an insert that `claim` decides once at its dequeue. A claim
    /// that was already decided cannot insert again.
    pub(super) fn insert_claimed(
        &mut self,
        input: VtInput,
        expected: Context,
        receipt: oneshot::Sender<InputResult>,
        claim: Arc<AttachClaim>,
    ) {
        if !claim.pending() {
            let _ = receipt.send(InputResult::Stale);
            return;
        }
        if self.insert.is_some() {
            let _ = receipt.send(InputResult::Busy);
            return;
        }
        self.insert(input, expected, receipt);
        if self.insert.is_some() {
            self.claim = Some(claim);
        }
    }
    pub fn input(&mut self, input: Input, mut source: Source) -> InputResult {
        let asking = self.stage == Stage::Asking && matches!(source, Source::User | Source::Submit);
        if self.stage != Stage::Ready && !asking {
            return if self.stage.terminal() || self.stage == Stage::Draining {
                InputResult::Closed
            } else {
                InputResult::NotReady
            };
        }
        if let Source::Attachment(context) = source
            && (!context.visible
                || self.context != context
                || context.sample != *self.pane.lock().unwrap())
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
                if source == Source::User {
                    source = origin(&value);
                }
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
                times(bytes, count)
            }
        };
        let result = match source {
            Source::Mouse if asking => InputResult::NotReady,
            _ if asking => self.answer(bytes),
            _ => self.queue.admit(self.stage, bytes, source),
        };
        if result == InputResult::Accepted
            && matches!(source, Source::Key | Source::User | Source::Submit)
            && self.status.typed(self.now())
        {
            self.dirty();
        }
        result
    }
    pub fn detach(&mut self, binding: i64) {
        let _ = self.terminal.detach_view(binding);
        if self.binding == binding {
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
        let budget = &self.port.frame_budget;
        let mut permit = budget
            .clone()
            .try_acquire_many_owned(0)
            .map_err(|_| Error::Limit)?;
        let base = self
            .base
            .as_ref()
            .map_or(0, OwnedSemaphorePermit::num_permits);
        let mut limit = (FRAME_BUDGET - base) / FRAME_COPIES;
        // One extra row is on the screen in part.
        let around = q.extra_rows > 1;
        if around {
            limit = limit.min(AROUND_BYTES);
        }
        let again = self.terminal.shadowed().then(|| q.clone());
        let mut frame = self.terminal.freeze_charged(q, limit, |bytes| {
            charge_frame(budget, &mut permit, base, bytes)
        });
        if let Some(q) = again
            && (matches!(frame, Err(Error::Native)) || !around && matches!(frame, Err(Error::Limit)))
        {
            // What is only expected must never keep the screen from being
            // shown. Start again without it and without its reservation.
            drop(permit.split(permit.num_permits()));
            self.stop_predicting();
            let budget = &self.port.frame_budget;
            frame = self.terminal.freeze_charged(q, limit, |bytes| {
                charge_frame(budget, &mut permit, base, bytes)
            });
        }
        let frame = frame?;
        debug_assert_eq!(permit.num_permits(), frame.retained_bytes() * FRAME_COPIES);
        self.binding = frame.stamp().binding;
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
/// What the user did to make this input.
fn origin(input: &VtInput) -> Source {
    let whole = |key: &VtExtraKey| matches!(key, VtExtraKey::Macro { .. });
    match input {
        VtInput::Paste { .. } => Source::User,
        VtInput::Extra { key, .. } if whole(key) => Source::User,
        VtInput::Combo { steps, .. } if steps.iter().any(|step| whole(&step.key)) => Source::User,
        VtInput::Physical { .. }
        | VtInput::Character { .. }
        | VtInput::Extra { .. }
        | VtInput::Combo { .. } => Source::Key,
        VtInput::Mouse { .. } => Source::Mouse,
    }
}
/// A single key moves on as it is, since it may be a secret.
fn times(bytes: Vec<u8>, count: usize) -> Vec<u8> {
    if count == 1 {
        return bytes;
    }
    bytes.repeat(count)
}

pub enum Input {
    Bytes(Vec<u8>),
    Encode(VtInput, usize),
}

#[cfg(test)]
mod tests {
    use super::*;
    use moke_vt::engine::ShadowCell;
    #[test]
    fn a_single_key_is_not_copied() {
        let key = b"x".to_vec();
        let at = key.as_ptr();
        let moved = times(key, 1);
        assert_eq!(moved.as_ptr(), at);
        assert_eq!(times(b"x".to_vec(), 3), b"xxx");
    }
    #[test]
    fn frame_pressure_is_temporary_only_when_other_owners_can_release_enough() {
        use moke_vt::Error;
        let budget = Arc::new(tokio::sync::Semaphore::new(FRAME_BUDGET));
        let mut permit = budget.clone().try_acquire_many_owned(0).unwrap();
        let max = FRAME_BUDGET / FRAME_COPIES;
        assert_eq!(
            charge_frame(&budget, &mut permit, 0, max + 1),
            Err(Error::Limit)
        );
        let other = budget.clone().try_acquire_many_owned(3).unwrap();
        assert_eq!(
            charge_frame(&budget, &mut permit, 0, max),
            Err(Error::FrameBusy)
        );
        drop(other);
        charge_frame(&budget, &mut permit, 0, max).unwrap();
        assert_eq!(charge_frame(&budget, &mut permit, 0, 1), Err(Error::Limit));
        drop(permit);
        let mut next = budget.clone().try_acquire_many_owned(0).unwrap();
        assert_eq!(charge_frame(&budget, &mut next, 3, max), Err(Error::Limit));
    }

    #[tokio::test]
    async fn rows_around_the_screen_leave_room_for_the_next_frame() {
        use moke_vt::Error;
        let mut d = Display::new(
            &super::fake::seed(),
            super::fake::port(),
            watch::channel(0).0,
        )
        .unwrap();
        let size = moke_vt::Size {
            cols: 1000,
            rows: 200,
            cell_width: 8,
            cell_height: 16,
        };
        d.apply(Mutation::Resize { size, anchor: None }).unwrap();
        let root = d.root.clone();
        let show = |d: &mut Display, first_row: i32, extra_rows| {
            let frame = d.frame(VtFrameRequest {
                session_id: root.clone(),
                binding: 1,
                window_id: 1,
                first_row,
                shift: None,
                extra_rows,
                base_id: 0,
                pending_id: 0,
                part: 0,
            })?;
            let bytes = frame.retained_bytes();
            d.confirm(frame.stamp().clone()).map(|()| bytes)
        };
        // Rows of one color each are small enough to come with more of them.
        let plain = format!("{}\r\n", "x".repeat(999)).repeat(600);
        d.feed(plain.into()).unwrap();
        let around = show(&mut d, -300, 100).unwrap();
        assert!(around <= AROUND_BYTES);
        // Rows with a color for every cell are not. As many as the screen has
        // fit again and again, whatever frame came before.
        let dense = format!("{}\r\n", "\x1b[31mx\x1b[32my".repeat(499)).repeat(600);
        d.feed(dense.into()).unwrap();
        // The refusal is no reason to give up what is only expected.
        d.predictor = Some(Predictor::default());
        let expected = Shadow {
            cells: vec![ShadowCell {
                row: 0,
                col: 0,
                text: Some('a'),
                style: d.terminal.pen().unwrap(),
            }],
            ..Shadow::default()
        };
        d.apply(Mutation::Shadow(Some(expected))).unwrap();
        assert_eq!(show(&mut d, -300, 200), Err(Error::Limit));
        assert!(d.terminal.shadowed() && d.predictor.is_some());
        for first_row in [-300, -300, -299] {
            let bytes = show(&mut d, first_row, 1).unwrap();
            assert!(bytes > AROUND_BYTES, "{bytes}");
        }
    }

    #[tokio::test]
    async fn a_first_frame_that_comes_after_its_view_is_gone_holds_nothing() {
        let mut d = Display::new(
            &super::fake::seed(),
            super::fake::port(),
            watch::channel(0).0,
        )
        .unwrap();
        let root = d.root.clone();
        let request = |binding| VtFrameRequest {
            session_id: root.clone(),
            binding,
            window_id: binding,
            first_row: 0,
            shift: None,
            extra_rows: 0,
            base_id: 0,
            pending_id: 0,
            part: 0,
        };
        let free = |d: &Display| d.port.frame_budget.available_permits();
        // The view left before the request it had sent was served.
        d.detach(1);
        assert_eq!(d.frame(request(1)).err(), Some(moke_vt::Error::Stale));
        assert_eq!(free(&d), FRAME_BUDGET);
        // The next one is served, and nothing late ends it.
        let frame = d.frame(request(2)).unwrap();
        d.detach(1);
        d.confirm(frame.stamp().clone()).unwrap();
        assert!(free(&d) < FRAME_BUDGET);
        d.detach(2);
        assert_eq!(free(&d), FRAME_BUDGET);
    }

    #[tokio::test]
    async fn a_frame_that_cannot_show_what_is_expected_shows_the_screen() {
        let mut d = Display::new(
            &super::fake::seed(),
            super::fake::port(),
            watch::channel(0).0,
        )
        .unwrap();
        let cell = ShadowCell {
            row: 0,
            col: 0,
            text: Some('\u{7}'),
            style: moke_vt::Style {
                fg: -1,
                bg: -1,
                underline: -1,
                flags: 0,
                protected: false,
            },
        };
        let shadow = Shadow {
            cursor: Some(moke_vt::Point { row: 0, col: 5 }),
            cells: vec![cell],
        };
        d.predictor = Some(Predictor::default());
        d.apply(Mutation::Shadow(Some(shadow))).unwrap();
        let expected = d.snapshot(0).update.view_revision;
        let request = VtFrameRequest {
            session_id: d.root.clone(),
            binding: 1,
            window_id: 1,
            first_row: 0,
            shift: None,
            extra_rows: 0,
            base_id: 0,
            pending_id: 0,
            part: 0,
        };
        let frame = d.frame(request).unwrap();
        assert!(!d.terminal.shadowed() && d.predictor.is_none());
        // The host hears of a view it has not asked for yet, and the failed
        // attempt keeps no part of the budget.
        assert!(d.snapshot(0).update.view_revision > expected);
        let held = FRAME_BUDGET - d.port.frame_budget.available_permits();
        assert_eq!(held, frame.retained_bytes() * FRAME_COPIES);
    }

    #[test]
    fn latest_clipboard_is_independent_and_a_lost_receipt_reports_a_gap() {
        let mut effects = Effects::default();
        let budget = Arc::new(tokio::sync::Semaphore::new(128));
        let push = |effects: &mut Effects, sequence: i64, effect| {
            effects.push(
                EngineEvent { sequence, effect },
                sequence as u64,
                Duration::ZERO,
                &budget,
            )
        };
        let clip = |len| EngineEffect::Clipboard {
            text: "x".repeat(len),
            visibility_epoch: 3,
            session_id: "s".into(),
        };
        push(&mut effects, 1, clip(20_000));
        push(&mut effects, 2, EngineEffect::Bell);
        assert_eq!(budget.available_permits(), 0);
        push(&mut effects, 3, clip(1 << 20));
        let mut output = vec![];
        assert!(!effects.drain(0, Duration::ZERO, &mut output));
        assert_eq!(output.len(), 2);
        assert!(matches!(output[0].effect, EngineEffect::Bell));
        assert!(matches!(&output[1].effect,EngineEffect::Clipboard{text,..} if text.len()==1<<20));
        assert_eq!(budget.available_permits(), 128);
        push(&mut effects, 4, clip((1 << 20) + 1));
        assert!(effects.drain(3, Duration::ZERO, &mut vec![]));
        push(&mut effects, 5, EngineEffect::Bell);
        assert!(!effects.drain(4, Duration::ZERO, &mut vec![]));
        assert!(effects.drain(4, Duration::ZERO, &mut vec![]));
        assert!(!effects.drain(5, Duration::ZERO, &mut vec![]));
    }

    #[tokio::test]
    async fn advancing_context_token_drops_queued_scroll_and_rejects_late_scroll_only() {
        let port = super::fake::port();
        let (changed, _) = watch::channel(0);
        let mut display = Display::new(&super::fake::seed(), port, changed).unwrap();
        display.stage = Stage::Ready;
        let ctx = Context {
            visible: true,
            epoch: 1,
            inputs: 0,
            pane: 0,
            sample: 0,
        };
        let mode = display.snapshot(0).update.input_generation;
        display.context(ctx, 1).unwrap();
        assert_eq!(
            display.input(Input::Bytes(b"u1".to_vec()), Source::User),
            InputResult::Accepted
        );
        assert_eq!(
            display.input(Input::Bytes(b"s1".to_vec()), Source::Scroll(1, mode)),
            InputResult::Accepted
        );
        assert_eq!(
            display.input(Input::Bytes(b"r1".to_vec()), Source::Reply),
            InputResult::Accepted
        );

        // Advancing context token drops queued stale scroll while preserving ordinary writes.
        display.context(ctx, 2).unwrap();
        assert_eq!(
            display.input(Input::Bytes(b"late".to_vec()), Source::Scroll(1, mode)),
            InputResult::Stale
        );
        assert_eq!(
            display.input(
                Input::Bytes(b"wrong-mode".to_vec()),
                Source::Scroll(2, mode + 1)
            ),
            InputResult::Stale
        );
        assert_eq!(
            display.input(Input::Bytes(b"s2".to_vec()), Source::Scroll(2, mode)),
            InputResult::Accepted
        );
        assert_eq!(
            display.input(Input::Bytes(b"u2".to_vec()), Source::User),
            InputResult::Accepted
        );

        let drained: Vec<_> = std::iter::from_fn(|| display.queue.take(ctx)).collect();
        assert_eq!(
            drained,
            vec![
                Write::Data(b"u1".to_vec(), Source::User),
                Write::Data(b"r1".to_vec(), Source::Reply),
                Write::Data(b"s2".to_vec(), Source::Scroll(2, mode)),
                Write::Data(b"u2".to_vec(), Source::User),
            ]
        );
    }

    #[tokio::test]
    async fn paint_uses_the_original_focus_and_separate_receipts() {
        use moke_vt::engine::VtInput;
        use moke_vt::replica::{Operation, Surface};
        let exercise = async {
            let mut display = Display::new(
                &super::fake::seed(),
                super::fake::port(),
                watch::channel(0).0,
            )
            .unwrap();
            display.stage = Stage::Ready;
            let ctx = |epoch, visible| Context {
                visible,
                epoch,
                ..Default::default()
            };
            display.context(ctx(1, true), 1).unwrap();
            display.enter_drawn_mode().unwrap();
            let cursor = |d: &Display| {
                d.terminal
                    .encode_input(
                        d.update.encoding_revision,
                        VtInput::Physical {
                            key: "DPAD_UP".into(),
                            modifiers: 0,
                        },
                    )
                    .unwrap()
                    .unwrap()
            };
            assert_eq!(cursor(&display), b"\x1bOA");
            let mut surface = Surface::new(Default::default(), 80, 24).unwrap();
            surface
                .commit(
                    0,
                    1,
                    0,
                    Some(1),
                    [Operation::Draw(b"first\x1b]2;A\x07\x1b]52;c;eA==\x07")],
                )
                .unwrap();
            let layout = display.layout();
            let (control, offer, receipt) =
                crate::udp::offered(surface.prepare(layout, false).unwrap().unwrap(), layout, 1);
            display.presentation = Some(control);
            display.context(ctx(2, false), 2).unwrap();
            display.context(ctx(3, true), 3).unwrap();
            display.paint(offer).unwrap();
            surface.confirm(receipt.await.unwrap()).unwrap();
            let first = display.snapshot(0);
            assert_eq!(first.title, "A");
            assert!(
                first.gap
                    && first
                        .update
                        .events
                        .iter()
                        .all(|e| !matches!(e.effect, EngineEffect::Clipboard { .. }))
            );
            assert!(
                display
                    .terminal
                    .transcript_text()
                    .unwrap()
                    .contains("first")
            );
            surface
                .commit(
                    1,
                    2,
                    1,
                    Some(3),
                    [Operation::Draw(b"second\x1b]2;B\x07\x1b]52;c;eQ==\x07")],
                )
                .unwrap();
            let (control, offer, receipt) =
                crate::udp::offered(surface.prepare(layout, false).unwrap().unwrap(), layout, 3);
            display.presentation = Some(control);
            for cols in [81, 80] {
                display
                    .control(Mutation::Resize {
                        size: Size {
                            cols,
                            ..display.size
                        },
                        anchor: None,
                    })
                    .unwrap();
            }
            display.paint(offer).unwrap();
            assert!(receipt.await.is_none());
            let layout = display.layout();
            let (control, offer, receipt) =
                crate::udp::offered(surface.prepare(layout, false).unwrap().unwrap(), layout, 3);
            display.presentation = Some(control);
            display.paint(offer).unwrap();
            surface.confirm(receipt.await.unwrap()).unwrap();
            let next = display.snapshot(first.through);
            assert_eq!(next.title, "B");
            assert!(
                next.gap
                    && next
                        .update
                        .events
                        .iter()
                        .all(|e| !matches!(e.effect, EngineEffect::Clipboard { .. }))
            );
            surface
                .commit(
                    2,
                    3,
                    2,
                    Some(3),
                    [Operation::Draw(b"third\x1b]2;\x07\x1b]52;c;eg==\x07")],
                )
                .unwrap();
            let (control, offer, receipt) =
                crate::udp::offered(surface.prepare(layout, false).unwrap().unwrap(), layout, 3);
            display.presentation = Some(control);
            display.paint(offer).unwrap();
            surface.confirm(receipt.await.unwrap()).unwrap();
            let current = display.snapshot(next.through);
            assert_eq!(current.title, "");
            assert_eq!(current.update.events.len(), 1);
            assert!(
                matches!(&current.update.events[0].effect,EngineEffect::Clipboard{text,visibility_epoch:3,..} if text=="z")
            );
            let mut late = Surface::new(Default::default(), 80, 24).unwrap();
            late.commit(0, 1, 0, Some(3), [Operation::Draw(b"\x1b]2;old\x07")])
                .unwrap();
            let (_, offer, receipt) =
                crate::udp::offered(late.prepare(layout, false).unwrap().unwrap(), layout, 3);
            display.paint(offer).unwrap();
            assert!(receipt.await.is_some());
            assert_eq!(display.snapshot(current.through).title, "");
            display.queue = Writes::default();
            display.render(b"\x1b[5n\x1b[6n".to_vec(), None).unwrap();
            assert!(display.queue.take(display.context).is_none());
        };
        tokio::time::timeout(Duration::from_secs(5), exercise)
            .await
            .unwrap();
    }

    async fn paint(d: &mut Display, surface: &mut moke_vt::replica::Surface, last: bool) {
        let layout = d.layout();
        let offer = surface.prepare(layout, last).unwrap().unwrap();
        let (control, offer, receipt) = crate::udp::offered(offer, layout, 0);
        d.presentation = Some(control);
        d.paint(offer).unwrap();
        surface.confirm(receipt.await.unwrap()).unwrap();
    }

    #[tokio::test]
    async fn a_scroll_goes_on_while_only_other_modes_are_drawn() {
        use moke_vt::replica::{Operation::Draw, Surface};
        let port = super::fake::port();
        let mut d = Display::new(&super::fake::seed(), port, watch::channel(0).0).unwrap();
        d.stage = Stage::Ready;
        d.enter_drawn_mode().unwrap();
        let mut surface = Surface::new(Default::default(), 80, 24).unwrap();
        let mut states = 0;
        let mut commit = |surface: &mut Surface, bytes: &[u8]| {
            surface
                .commit(states, states + 1, states, None, [Draw(bytes)])
                .unwrap();
            states += 1;
        };
        let exercise = async {
            commit(&mut surface, b"\x1b[?1002;1006;2004h$ ");
            paint(&mut d, &mut surface, false).await;
            while d.queue.take(d.context).is_some() {}
            let wheel = Source::Scroll(d.token, d.update.input_generation);
            let turn = |d: &mut Display, notch: u8| d.input(Input::Bytes(vec![notch]), wheel);
            assert_eq!(turn(&mut d, 1), InputResult::Accepted);
            // The program shows its history and is back at its prompt.
            for (notch, bytes) in [
                (2, &b"\x1b[?2004l\x1b[?25l\x1b[Hhistory"[..]),
                (3, b"\x1b[?2004h\x1b[?25h\x1b[H$      "),
            ] {
                commit(&mut surface, bytes);
                paint(&mut d, &mut surface, false).await;
                assert_eq!(turn(&mut d, notch), InputResult::Accepted);
            }
            for notch in 1..=3 {
                let next = d.queue.take(d.context);
                assert_eq!(next, Some(Write::Data(vec![notch], wheel)));
            }
            // Without the mouse the wheel means something else.
            assert_eq!(turn(&mut d, 4), InputResult::Accepted);
            commit(&mut surface, b"\x1b[?1002l");
            paint(&mut d, &mut surface, false).await;
            assert_eq!(d.queue.take(d.context), None);
            assert_eq!(turn(&mut d, 5), InputResult::Stale);
        };
        tokio::time::timeout(Duration::from_secs(5), exercise)
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn a_drawn_screen_keeps_history_apart_until_its_peer_is_gone() {
        use moke_vt::replica::{Operation::Draw, Surface};
        let port = super::fake::port();
        let budget = port.screen_budget.clone();
        let mut d = Display::new(&super::fake::seed(), port, watch::channel(0).0).unwrap();
        d.stage = Stage::Ready;
        d.enter_drawn_mode().unwrap();
        let mut surface = Surface::new(Default::default(), 80, 24).unwrap();
        let commit = |surface: &mut Surface, base, bytes: &[u8]| {
            surface
                .commit(base, base + 1, base, None, [Draw(bytes)])
                .unwrap()
        };
        let height = |d: &mut Display, rows| {
            let size = Size { rows, ..d.size };
            let seen = d.snapshot(0).through;
            d.control(Mutation::Resize { size, anchor: None }).unwrap();
            // Taking the screen away and back is nothing the peer did.
            let next = d.snapshot(seen);
            assert!(!next.gap && next.update.events.is_empty());
            while let Some(write) = d.queue.take(d.context) {
                assert!(matches!(write, Write::Resize { .. }));
            }
            d.update.history
        };
        let lines: Vec<_> = (1..=24).map(|i| format!("row {i}")).collect();
        let text = |d: &Display| d.terminal.transcript_text().unwrap();
        let exercise = async {
            let first = lines.join("\r\n");
            commit(&mut surface, 0, first.as_bytes());
            paint(&mut d, &mut surface, false).await;
            commit(&mut surface, 1, b"\r\nrow 25");
            paint(&mut d, &mut surface, false).await;
            let shown = text(&d);
            assert_eq!((d.update.history, shown.matches("row ").count()), (1, 25));
            // Nothing arrives while the size changes and returns.
            for _ in 0..3 {
                assert_eq!(height(&mut d, 14), 1);
                assert!(text(&d).ends_with("row 25"));
                assert_eq!(height(&mut d, 24), 1);
                assert_eq!(text(&d), shown);
            }
            assert!(budget.used() > 0);
            // The full drawing adds nothing, the next real movement one row.
            paint(&mut d, &mut surface, false).await;
            assert_eq!((d.update.history, text(&d)), (1, shown));
            assert_eq!(budget.used(), 0);
            commit(&mut surface, 2, b"\r\nrow 26");
            paint(&mut d, &mut surface, false).await;
            assert_eq!(d.update.history, 2);

            // The last size waits for the last drawing and then for the peer
            // to be gone, when rows move into history again.
            d.stage = Stage::Draining;
            assert_eq!(height(&mut d, 14), 2);
            assert_eq!(d.size.rows, 24);
            commit(&mut surface, 3, b"!");
            paint(&mut d, &mut surface, true).await;
            d.presentation = None;
            d.leave_drawn_mode().unwrap();
            assert_eq!((d.size.rows, d.update.history), (14, 12));
            assert_eq!(height(&mut d, 24), 2);
            assert!(text(&d).ends_with("row 26!"));
        };
        tokio::time::timeout(Duration::from_secs(5), exercise)
            .await
            .unwrap();
    }
}
