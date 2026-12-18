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
}
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Source {
    User,
    Submit,
    Login,
    Reply,
    Scroll(u64, i64),
    Attachment(Context),
}
pub enum Write {
    Data(Vec<u8>, Source),
    Resize(Pty),
}
#[derive(Default)]
pub struct Writes {
    items: VecDeque<Write>,
    bytes: usize,
    replies: usize,
    scroll: usize,
    batches: usize,
}
impl Writes {
    pub fn resize(&mut self, size: Pty) -> InputResult {
        if let Some(Write::Resize(last)) = self.items.back_mut() {
            *last = size;
        } else if self.items.len() >= 8192 {
            return InputResult::Busy;
        } else {
            self.items.push_back(Write::Resize(size));
        }
        InputResult::Accepted
    }
    pub fn admit(&mut self, stage: Stage, bytes: Vec<u8>, source: Source) -> InputResult {
        if stage != Stage::Ready {
            return if stage.terminal() || matches!(stage, Stage::Draining | Stage::Closing) {
                InputResult::Closed
            } else {
                InputResult::NotReady
            };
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
        if n > limit - *used || self.items.len() >= jobs {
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
        self.items.push_back(Write::Data(bytes, source));
        InputResult::Accepted
    }
    pub fn invalidate_scroll(&mut self, token: u64, mode: i64) {
        self.items.retain(|w| match w {
            Write::Data(data, Source::Scroll(t, m)) if (*t, *m) != (token, mode) => {
                self.batches -= 1;
                self.scroll -= data.len();
                false
            }
            _ => true,
        });
    }
    pub fn take(&mut self, context: Context) -> Option<Write> {
        while let Some(item) = self.items.pop_front() {
            if let Write::Data(bytes, source) = &item {
                match source {
                    Source::Reply => self.replies -= bytes.len(),
                    Source::Scroll(..) => {
                        self.scroll -= bytes.len();
                        self.batches -= 1;
                    }
                    _ => self.bytes -= bytes.len(),
                }
                if let Source::Attachment(expected) = source
                    && (!context.visible || context != *expected)
                {
                    continue;
                }
            }
            return Some(item);
        }
        None
    }
}

#[derive(Default)]
pub struct Login {
    payload: Option<Vec<u8>>,
    first: Option<Duration>,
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
    pub fn remote(&mut self, now: Duration) {
        if self.payload.is_some() {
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
    }
}
