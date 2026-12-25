// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Deterministic terminal admission. The output pump owns at most one write.
use moke_ssh::Pty;
use std::{collections::VecDeque, time::Duration};

pub const INPUT: usize = 1 << 20;
pub const REPLIES: usize = 64 << 10;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stage {
    Unmeasured,
    Connecting,
    Trust,
    Authenticating,
    /// The server asks something to sign in. What is typed answers it.
    Asking,
    Opening,
    Ready,
    Draining,
    Ended,
    Rejected,
    Failed,
    EngineFault,
    Closing,
}
impl Stage {
    pub fn terminal(self) -> bool {
        matches!(
            self,
            Self::Ended | Self::Rejected | Self::Failed | Self::EngineFault
        )
    }
    pub fn finish(self, rejected: bool) -> Self {
        match self {
            Self::Ready | Self::Draining | Self::Closing => Self::Ended,
            state if state.terminal() => state,
            _ if rejected => Self::Rejected,
            _ => Self::Failed,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum InputResult {
    Accepted,
    NotReady,
    Busy,
    TooLarge,
    Stale,
    Closed,
}
#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub struct Context {
    pub visible: bool,
    pub epoch: i64,
    pub inputs: u64,
    pub pane: u64,
    pub sample: u64,
}
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Source {
    /// Typed on any keyboard.
    Key,
    /// A pointer button, reported to the program.
    Mouse,
    /// Text put in as a whole.
    User,
    Submit,
    Login,
    Reply,
    /// The user left or came back, for a program that wants to hear of it. It
    /// is never queued, as the program may be gone when its turn comes.
    Focus,
    Scroll(u64, i64),
    Attachment(Context),
}
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Write {
    Data(Vec<u8>, Source),
    /// A link protocol reply, already in its wire form.
    Wire(Vec<u8>),
    /// `forced` reports the size even if unchanged, because the peer asked for it.
    Resize {
        size: Pty,
        forced: bool,
    },
}
/// Sizes are markers in their place among the data and never pass it. No
/// two markers are adjacent, so they never outnumber the data by more than one.
#[derive(Default)]
pub struct Writes {
    items: VecDeque<Write>,
    // Admission limits count data only.
    data: usize,
    bytes: usize,
    replies: usize,
    wire: usize,
    scroll: usize,
    batches: usize,
}
impl Writes {
    pub fn resize(&mut self, size: Pty, forced: bool) {
        settle(&mut self.items, Write::Resize { size, forced });
    }
    /// Only a lone ordinary size can wait. Any following bytes need it written first.
    #[cfg(feature = "vt")]
    pub(crate) fn can_defer_resize(&self) -> bool {
        self.data == 0
            && matches!(
                self.items.front(),
                Some(Write::Resize { forced: false, .. })
            )
    }
    fn open(stage: Stage) -> Result<(), InputResult> {
        if stage == Stage::Ready {
            return Ok(());
        }
        Err(
            if stage.terminal() || matches!(stage, Stage::Draining | Stage::Closing) {
                InputResult::Closed
            } else {
                InputResult::NotReady
            },
        )
    }
    pub fn admit(&mut self, stage: Stage, bytes: Vec<u8>, source: Source) -> InputResult {
        if let Err(result) = Self::open(stage) {
            return result;
        }
        let n = bytes.len();
        let (used, limit) = match source {
            Source::Reply => (&mut self.replies, REPLIES),
            Source::Scroll(..) => (&mut self.scroll, 8192),
            _ => (&mut self.bytes, INPUT),
        };
        if n > limit || (matches!(source, Source::Scroll(..)) && n > 1024) {
            return InputResult::TooLarge;
        }
        let jobs = if source == Source::Reply { 8192 } else { 4095 };
        if n > limit - *used || self.data >= jobs {
            return InputResult::Busy;
        }
        if n == 0 {
            return InputResult::Accepted;
        }
        if matches!(source, Source::Scroll(..)) {
            if self.batches >= 8 {
                return InputResult::Busy;
            }
            self.batches += 1;
        }
        *used += n;
        self.data += 1;
        self.items.push_back(Write::Data(bytes, source));
        InputResult::Accepted
    }
    /// Link replies have their own budget, like terminal replies. No reply
    /// needs no room, even in a full queue.
    pub fn wire(&mut self, stage: Stage, bytes: Vec<u8>) -> InputResult {
        if let Err(result) = Self::open(stage) {
            return result;
        }
        let n = bytes.len();
        if n == 0 {
            return InputResult::Accepted;
        }
        if n > REPLIES {
            return InputResult::TooLarge;
        }
        if n > REPLIES - self.wire || self.data >= 8192 {
            return InputResult::Busy;
        }
        self.wire += n;
        self.data += 1;
        self.items.push_back(Write::Wire(bytes));
        InputResult::Accepted
    }
    /// Sizes that become adjacent merge at once, keeping the later value.
    pub fn invalidate_scroll(&mut self, token: u64, mode: i64) {
        if self.batches == 0 {
            return;
        }
        let capacity = self.items.len();
        for item in std::mem::replace(&mut self.items, VecDeque::with_capacity(capacity)) {
            match item {
                Write::Data(data, Source::Scroll(t, m)) if (t, m) != (token, mode) => {
                    self.batches -= 1;
                    self.scroll -= data.len();
                    self.data -= 1;
                }
                item => settle(&mut self.items, item),
            }
        }
    }
    /// Skip only stale attachments at the front. A preceding size must keep its place.
    pub(crate) fn discard_stale_attachments(&mut self, context: Context) {
        while let Some(Write::Data(_, Source::Attachment(expected))) = self.items.front()
            && (!context.visible || context != *expected)
        {
            self.pop();
        }
    }
    /// A size already taken is final. Merging never looks past queued data.
    pub fn take(&mut self, context: Context) -> Option<Write> {
        self.discard_stale_attachments(context);
        self.pop()
    }
    fn pop(&mut self) -> Option<Write> {
        let item = self.items.pop_front()?;
        if !matches!(item, Write::Resize { .. }) {
            self.data -= 1;
        }
        match &item {
            Write::Data(bytes, source) => match source {
                Source::Reply => self.replies -= bytes.len(),
                Source::Scroll(..) => {
                    self.scroll -= bytes.len();
                    self.batches -= 1;
                }
                _ => self.bytes -= bytes.len(),
            },
            Write::Wire(bytes) => self.wire -= bytes.len(),
            Write::Resize { .. } => {}
        }
        Some(item)
    }
    #[cfg(test)]
    pub(crate) fn pending(&self) -> usize {
        self.items.len()
    }
}

/// Appends an item, merging a size into a size before it. The merged size
/// keeps any request to report it.
fn settle(items: &mut VecDeque<Write>, item: Write) {
    if let Write::Resize { size, forced } = item
        && let Some(Write::Resize {
            size: last,
            forced: asked,
        }) = items.back_mut()
    {
        *last = size;
        *asked |= forced;
        return;
    }
    items.push_back(item);
}

/// Shorter than this nobody has left: a view may be made anew, or the user
/// only looks at another session.
const LEAVES: Duration = Duration::from_secs(1);

/// Tells a program that the user left and came back. It takes the user to be
/// there until it hears otherwise.
#[derive(Default)]
pub struct Focus {
    /// The program that asks, as `EngineUpdate::focus_request` numbers it.
    request: u64,
    /// The one that was told last that the user left, or 0. It may ask again
    /// under the same number after it seemed to be gone.
    told: u64,
    /// Since when nobody looks at the terminal.
    left: Option<Duration>,
    /// Since when the peer is in touch again. None while it is not: whatever
    /// asked may be gone by the time it is.
    reached: Option<Duration>,
}
impl Focus {
    /// Nobody looks yet, and the peer is in touch.
    pub fn new(now: Duration) -> Self {
        Self {
            left: Some(now),
            reached: Some(Duration::ZERO),
            ..Self::default()
        }
    }
    pub fn asked(&mut self, request: u64) {
        self.request = request;
    }
    pub fn seen(&mut self, seen: bool, now: Duration) {
        since(&mut self.left, !seen, now);
    }
    pub fn reached(&mut self, reached: bool, now: Duration) {
        since(&mut self.reached, reached, now);
    }
    /// When there is something to tell.
    pub fn deadline(&self) -> Option<Duration> {
        if self.request == 0 {
            return None;
        }
        let due = match (self.left, self.told == self.request) {
            (Some(left), false) => left + LEAVES,
            (None, true) => Duration::ZERO,
            _ => return None,
        };
        // What the peer has to say comes first, as the program may have ended.
        Some(due.max(self.reached? + LEAVES))
    }
    /// What to tell by now. It counts as told, so it has to go out at once.
    pub fn due(&mut self, now: Duration) -> Option<&'static [u8]> {
        if now < self.deadline()? {
            return None;
        }
        let back = self.told == self.request;
        self.told = if back { 0 } else { self.request };
        Some(if back { b"\x1b[I" } else { b"\x1b[O" })
    }
}
fn since(at: &mut Option<Duration>, holds: bool, now: Duration) {
    if holds {
        at.get_or_insert(now);
    } else {
        *at = None;
    }
}

#[derive(Default)]
pub struct Login {
    payload: Option<Vec<u8>>,
    first: Option<Duration>,
    fixed: Option<Duration>,
    pub deadline: Option<Duration>,
}
impl Login {
    pub fn new(command: String, suppressed: bool) -> Self {
        if suppressed || command.trim().is_empty() {
            return Self::default();
        }
        let mut text = command.replace("\r\n", "\n").replace('\n', "\r");
        if !text.ends_with('\r') {
            text.push('\r');
        }
        Self {
            payload: Some(text.into_bytes()),
            ..Self::default()
        }
    }
    /// Fires once, a fixed delay after the terminal becomes ready. Output does not move it.
    pub fn fixed(command: String, suppressed: bool, delay: Duration) -> Self {
        Self {
            fixed: Some(delay),
            ..Self::new(command, suppressed)
        }
    }
    pub fn ready(&mut self, now: Duration) {
        if let (Some(_), Some(delay)) = (&self.payload, self.fixed) {
            self.deadline = Some(now + delay);
        }
    }
    pub fn remote(&mut self, now: Duration) {
        if self.payload.is_some() && self.fixed.is_none() {
            let first = *self.first.get_or_insert(now);
            self.deadline =
                Some((first + Duration::from_secs(4)).min(now + Duration::from_millis(250)));
        }
    }
    pub fn due(&mut self, now: Duration) -> Option<Vec<u8>> {
        if now < self.deadline? {
            return None;
        }
        self.deadline = None;
        self.payload.take()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ready_and_budget_boundaries() {
        let mut q = Writes::default();
        assert_eq!(
            q.admit(Stage::Opening, vec![1], Source::User),
            InputResult::NotReady
        );
        for n in [1, 65536, INPUT - 1, INPUT, INPUT + 1] {
            let result = q.admit(Stage::Ready, vec![1; n], Source::User);
            assert_eq!(
                result,
                if n <= INPUT {
                    InputResult::Accepted
                } else {
                    InputResult::TooLarge
                }
            );
            if n == INPUT {
                assert_eq!(
                    q.admit(Stage::Ready, vec![1], Source::User),
                    InputResult::Busy
                );
                assert_eq!(
                    q.admit(Stage::Ready, vec![1; REPLIES], Source::Reply),
                    InputResult::Accepted
                );
                assert_eq!(
                    q.admit(Stage::Ready, vec![1], Source::Reply),
                    InputResult::Busy
                );
            }
            q = Writes::default();
        }
        for _ in 0..8 {
            assert_eq!(
                q.admit(Stage::Ready, vec![1; 1024], Source::Scroll(1, 1)),
                InputResult::Accepted
            );
        }
        q.invalidate_scroll(2, 1);
        assert!(q.take(Context::default()).is_none());
        assert_eq!(Stage::Opening.finish(false), Stage::Failed);
        assert_eq!(Stage::Ready.finish(false).finish(true), Stage::Ended);
    }

    #[test]
    fn invalidate_scroll_drops_only_stale_scrolls_and_preserves_other_writes() {
        let context = Context::default();
        let mut q = Writes::default();
        assert_eq!(
            q.admit(Stage::Ready, b"u1".to_vec(), Source::User),
            InputResult::Accepted
        );
        assert_eq!(
            q.admit(Stage::Ready, b"old-tok".to_vec(), Source::Scroll(1, 10)),
            InputResult::Accepted
        );
        assert_eq!(
            q.admit(Stage::Ready, b"r1".to_vec(), Source::Reply),
            InputResult::Accepted
        );
        assert_eq!(
            q.admit(Stage::Ready, b"old-mode".to_vec(), Source::Scroll(2, 9)),
            InputResult::Accepted
        );
        assert_eq!(
            q.admit(Stage::Ready, b"keep-sc".to_vec(), Source::Scroll(2, 10)),
            InputResult::Accepted
        );
        assert_eq!(q.wire(Stage::Ready, b"w1".to_vec()), InputResult::Accepted);
        assert_eq!(
            q.admit(Stage::Ready, b"u2".to_vec(), Source::User),
            InputResult::Accepted
        );
        assert_eq!(
            q.admit(Stage::Ready, b"old-tok2".to_vec(), Source::Scroll(1, 10)),
            InputResult::Accepted
        );
        assert_eq!(
            q.admit(Stage::Ready, b"r2".to_vec(), Source::Reply),
            InputResult::Accepted
        );

        q.invalidate_scroll(2, 10);
        assert_eq!((q.batches, q.scroll, q.data, q.pending()), (1, 7, 6, 6));
        assert_eq!((q.bytes, q.replies, q.wire), (4, 4, 2));

        let drained: Vec<_> = std::iter::from_fn(|| q.take(context)).collect();
        assert_eq!(
            drained,
            vec![
                Write::Data(b"u1".to_vec(), Source::User),
                Write::Data(b"r1".to_vec(), Source::Reply),
                Write::Data(b"keep-sc".to_vec(), Source::Scroll(2, 10)),
                Write::Wire(b"w1".to_vec()),
                Write::Data(b"u2".to_vec(), Source::User),
                Write::Data(b"r2".to_vec(), Source::Reply),
            ]
        );
        assert_eq!((q.batches, q.scroll, q.bytes, q.replies, q.wire, q.data), (0, 0, 0, 0, 0, 0));

        // Dropping stale batches reclaims scroll budget without touching interleaved ordinary writes.
        assert_eq!(
            q.admit(Stage::Ready, b"a".to_vec(), Source::User),
            InputResult::Accepted
        );
        for _ in 0..8 {
            assert_eq!(
                q.admit(Stage::Ready, b"s".to_vec(), Source::Scroll(2, 10)),
                InputResult::Accepted
            );
        }
        assert_eq!(
            q.admit(Stage::Ready, b"full".to_vec(), Source::Scroll(2, 10)),
            InputResult::Busy
        );
        assert_eq!(
            q.admit(Stage::Ready, b"b".to_vec(), Source::Reply),
            InputResult::Accepted
        );
        q.invalidate_scroll(3, 10);
        assert_eq!((q.batches, q.scroll), (0, 0));
        assert_eq!(
            q.admit(Stage::Ready, b"new".to_vec(), Source::Scroll(3, 10)),
            InputResult::Accepted
        );
        let drained: Vec<_> = std::iter::from_fn(|| q.take(context)).collect();
        assert_eq!(
            drained,
            vec![
                Write::Data(b"a".to_vec(), Source::User),
                Write::Data(b"b".to_vec(), Source::Reply),
                Write::Data(b"new".to_vec(), Source::Scroll(3, 10)),
            ]
        );
    }

    #[test]
    fn sizes_hold_their_place_merge_when_adjacent_and_stay_bounded() {
        let size = |cols| Pty {
            cols,
            rows: 24,
            px: 0,
            py: 0,
        };
        let resize = |size, forced| Write::Resize { size, forced };
        let context = Context::default();
        let mut q = Writes::default();
        // Every round leaves the scroll batch between two sizes stale.
        q.resize(size(1), false);
        for n in 2..10_000 {
            let scroll = Source::Scroll(u64::from(n), 0);
            assert_eq!(
                q.admit(Stage::Ready, vec![1; 1024], scroll),
                InputResult::Accepted
            );
            q.resize(size(n), n == 2);
            q.invalidate_scroll(u64::from(n) + 1, 0);
            assert_eq!((q.pending(), q.data, q.scroll, q.batches), (1, 0, 0, 0));
        }
        assert_eq!(q.take(context), Some(resize(size(9999), true)));
        assert_eq!(q.take(context), None);
        // Sizes never pass data, and only data counts against admission.
        for n in 0..4095 {
            q.resize(size(n), false);
            assert_eq!(
                q.admit(Stage::Ready, vec![1], Source::User),
                InputResult::Accepted
            );
        }
        q.resize(size(7), false);
        assert_eq!(q.pending(), 8191);
        assert_eq!(
            q.admit(Stage::Ready, vec![1], Source::User),
            InputResult::Busy
        );
        assert_eq!(
            q.admit(Stage::Ready, vec![2], Source::Reply),
            InputResult::Accepted
        );
        for n in 0..4095 {
            assert_eq!(q.take(context), Some(resize(size(n), false)));
            assert_eq!(q.take(context), Some(Write::Data(vec![1], Source::User)));
        }
        assert_eq!(q.take(context), Some(resize(size(7), false)));
        assert_eq!(q.take(context), Some(Write::Data(vec![2], Source::Reply)));
        assert_eq!(q.take(context), None);
    }

    #[test]
    fn login_requires_remote_output_and_fires_only_once() {
        let mut login = Login::new("a\r\nb".into(), false);
        assert!(login.due(Duration::from_secs(10)).is_none());
        for tick in 0..=20 {
            login.remote(Duration::from_millis(200 * tick));
        }
        assert_eq!(login.due(Duration::from_millis(3999)), None);
        assert_eq!(login.due(Duration::from_secs(4)).unwrap(), b"a\rb\r");
        login.remote(Duration::from_secs(5));
        assert!(login.deadline.is_none());
        let mut suppressed = Login::new("a".into(), true);
        suppressed.remote(Duration::ZERO);
        assert!(suppressed.deadline.is_none());
        let mut fixed = Login::fixed("a".into(), false, Duration::from_millis(1500));
        fixed.remote(Duration::ZERO);
        assert!(fixed.deadline.is_none());
        fixed.ready(Duration::from_secs(1));
        fixed.remote(Duration::from_secs(2));
        assert_eq!(fixed.due(Duration::from_millis(2499)), None);
        assert_eq!(fixed.due(Duration::from_millis(2500)).unwrap(), b"a\r");
        assert!(fixed.due(Duration::from_secs(9)).is_none());
    }
}
