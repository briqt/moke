// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A tailnet login attempt owned by the kernel: it saves the network,
//! prepares the identity, starts the node and waits for the browser until
//! it completes or ends. Pure: the login task and the sampler report results
//! and time, and carry out what it decides. A view, an activity or their
//! owner being rebuilt is not an event.
//!
//! An attempt ends in one of four ways: cancelled, revoked by logging out of
//! or deleting the network, completed, or out of time. A step that fails
//! after saving also ends it and stays shown until it is dismissed; a failed
//! save leaves no attempt to show, the form reports it.

use super::codes::NetCode;
use super::machine::{Completion, LOGIN_HOLD, LoginStep, NodeStatus, Prepared, login_step};
use super::names::DEVICE_NAME_BYTES;
use std::fmt;
use std::time::Duration;

/// An attempt ends at the latest this long after it began, suspend included.
pub const LIFETIME: Duration = LOGIN_HOLD;
/// While waiting for the browser the attempt's node is sampled this often.
pub const SAMPLE_EVERY: Duration = Duration::from_secs(2);

/// A login page address. It lives in kernel memory only: it is never part
/// of a published view and never printed.
#[derive(Clone, PartialEq, Eq)]
pub struct LoginUrl(String);

impl LoginUrl {
    pub fn new(url: impl Into<String>) -> Self {
        Self(url.into())
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }
}

impl fmt::Debug for LoginUrl {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(if self.0.is_empty() {
            "LoginUrl(empty)"
        } else {
            "LoginUrl(..)"
        })
    }
}

/// The key as entered, without the white space pasted around it.
pub fn auth_key(entered: &str) -> &str {
    entered.trim_matches(crate::whitespace)
}

/// The longest auth key the network bridge accepts, in UTF-8 bytes.
pub const AUTH_KEY_BYTES: usize = 4096;

/// Whether the network bridge starts a node with this device name, blank for
/// the default one, and this [auth_key]. What it refuses is not saved first.
pub fn startable(device_name: &str, auth_key: &str) -> bool {
    let control = |c: char| matches!(c, '\0' | '\r' | '\n' | '\t' | ' ');
    let name = |c: char| control(c) || matches!(c, '.' | '/' | '\\');
    (device_name.trim().is_empty()
        || device_name.len() <= DEVICE_NAME_BYTES && !device_name.contains(name))
        && auth_key.len() <= AUTH_KEY_BYTES
        && !auth_key.contains(control)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Stage {
    /// The network record is being written.
    Saving,
    /// The storage step that prepares the identity runs.
    Preparing,
    /// The node is being started and asked whether it needs a login page.
    Starting,
    /// Started: waiting for the person to finish in the browser.
    Browser,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum End<E> {
    /// A sample sent for this attempt found the node running and unexpired.
    Completed,
    /// Cancelled explicitly, or replaced by a newer attempt.
    Cancelled,
    /// The network was logged out of or deleted.
    Revoked,
    /// [LIFETIME] passed.
    TimedOut,
    /// A step after saving failed.
    Failed(E),
    /// Saving failed. The form reports why; there is no attempt to show.
    Unsaved,
}

/// A result of a step of the login, or something that happened to it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Event<E> {
    /// The network record was written with this control server.
    Saved {
        control: String,
    },
    SaveFailed,
    /// The storage step returned the identity the login may use.
    Prepared(Prepared),
    /// The start steps finished. `None`: they never asked for a page (the
    /// node runs, or waits for approval). `Some`: they asked, and the page
    /// may be empty when the node stopped needing login meanwhile; this
    /// attempt does not ask again.
    Started(Option<LoginUrl>),
    /// The step in progress failed: preparing or starting.
    Failed(E),
    /// The network state machine recorded a completion.
    Completed(Completion),
    /// An explicit cancel, or a newer attempt for the same network.
    Cancel,
    /// The network is being logged out of or deleted.
    Revoke,
    /// The time now, suspend included; sent on ticks and after a resume.
    Tick(Duration),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Change {
    /// Late, repeated or out of turn: nothing changed. A result arriving
    /// this way is only cleaned up after.
    Ignored,
    /// The attempt moved on, or what it shows changed.
    Moved,
    /// The attempt ended just now. Its hold goes and its watermark rises
    /// (`Machine::login_end`), even before it installed a hold, so a start
    /// still under way can no longer begin.
    Ended,
}

/// What a network's page shows of its latest attempt.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Flow {
    /// Preparing or starting, or waiting with no page to open.
    Busy,
    /// Waiting for the browser with a page to open. `auto_open` counts the
    /// pages offered for opening without being asked; a new value is
    /// handed out once ([Attempt::url]).
    Browser { auto_open: u64 },
    /// Ended by a failure: its reason stays shown until it is dismissed.
    Failed,
}

#[derive(Clone, Debug, PartialEq, Eq)]
enum State<E> {
    Live(Stage),
    Ended(End<E>),
}

/// The page of an attempt that is waiting for the browser.
#[derive(Clone, Debug, PartialEq, Eq)]
enum Page {
    /// Never asked for: a sample may call for it once.
    Unasked,
    Asking,
    /// Asked for; there was nothing to open.
    Empty,
    Open(LoginUrl),
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Attempt<E> {
    attempt: u64,
    network: String,
    deadline: Duration,
    /// The saved control server.
    control: Option<String>,
    prepared: Option<Prepared>,
    state: State<E>,
    page: Page,
    /// Pages offered for opening without being asked.
    offered: u64,
    /// The last of those handed out.
    taken: u64,
    /// A failure is no longer shown.
    dismissed: bool,
}

impl<E> Attempt<E> {
    /// A new attempt starts by saving; it has until `now` + [LIFETIME].
    pub fn new(network: impl Into<String>, attempt: u64, now: Duration) -> Self {
        Self {
            attempt,
            network: network.into(),
            deadline: now + LIFETIME,
            control: None,
            prepared: None,
            state: State::Live(Stage::Saving),
            page: Page::Unasked,
            offered: 0,
            taken: 0,
            dismissed: false,
        }
    }

    pub fn attempt(&self) -> u64 {
        self.attempt
    }

    pub fn network(&self) -> &str {
        &self.network
    }

    pub fn deadline(&self) -> Duration {
        self.deadline
    }

    /// `None` once ended.
    pub fn stage(&self) -> Option<Stage> {
        match self.state {
            State::Live(stage) => Some(stage),
            State::Ended(_) => None,
        }
    }

    pub fn end(&self) -> Option<&End<E>> {
        match &self.state {
            State::Live(_) => None,
            State::Ended(end) => Some(end),
        }
    }

    /// The identity the storage step prepared: what the start steps check
    /// and what a completion must carry.
    pub fn prepared(&self) -> Option<&Prepared> {
        self.prepared.as_ref()
    }

    /// Whether the attempt's node is sampled every [SAMPLE_EVERY].
    pub fn samples(&self) -> bool {
        self.stage() == Some(Stage::Browser)
    }

    /// The deadline passed at `now`, suspend included. Until it is settled
    /// ([Event::Tick]) nothing new is sent and no page handed out; only a
    /// completion still counts.
    pub fn overdue(&self, now: Duration) -> bool {
        self.stage().is_some() && now >= self.deadline
    }

    /// A sample taken for this attempt while it waits for the browser at
    /// `now`. The first that needs login, or whose login has expired at
    /// `unix`, calls for a page: `true` means run the start steps again from
    /// there, which log an expired node out first. They end with
    /// [Event::Started] once more. An attempt asks for a page at most once;
    /// steps that end without having asked do not count.
    pub fn ask(&mut self, status: &NodeStatus, unix: i64, now: Duration) -> bool {
        let step = login_step(Some(status), unix);
        let ask = self.samples()
            && !self.overdue(now)
            && self.page == Page::Unasked
            && matches!(step, LoginStep::FetchUrl | LoginStep::Relogin);
        if ask {
            self.page = Page::Asking;
        }
        ask
    }

    /// The page to open for `attempt`, while it waits for the browser at
    /// `now`. With `auto`, for opening without being asked, only one not
    /// [given](Self::given) yet; reopening gets it as long as the attempt
    /// waits.
    pub fn url(&self, attempt: u64, auto: bool, now: Duration) -> Option<String> {
        match &self.page {
            Page::Open(url)
                if attempt == self.attempt
                    && self.samples()
                    && !self.overdue(now)
                    && !(auto && self.taken >= self.offered) =>
            {
                Some(url.0.clone())
            }
            _ => None,
        }
    }

    /// The page offered last reached whoever opens it without being asked.
    pub fn given(&mut self) {
        self.taken = self.offered;
    }

    /// `None` when nothing is shown: saving, or ended other than by a
    /// failure still shown.
    pub fn flow(&self) -> Option<Flow> {
        match &self.state {
            State::Live(Stage::Saving) => None,
            State::Live(Stage::Preparing | Stage::Starting) => Some(Flow::Busy),
            State::Live(Stage::Browser) => Some(match self.page {
                Page::Open(_) => Flow::Browser {
                    auto_open: self.offered,
                },
                _ => Flow::Busy,
            }),
            State::Ended(End::Failed(_)) if !self.dismissed => Some(Flow::Failed),
            State::Ended(_) => None,
        }
    }

    /// The reason of a failure still shown.
    pub fn failure(&self) -> Option<&E> {
        match &self.state {
            State::Ended(End::Failed(e)) if !self.dismissed => Some(e),
            _ => None,
        }
    }

    fn finish(&mut self, end: End<E>) -> Change {
        self.state = State::Ended(end);
        self.page = Page::Empty;
        Change::Ended
    }

    fn open(&mut self, url: LoginUrl) {
        if url.is_empty() {
            return;
        }
        self.page = Page::Open(url);
        self.offered += 1;
    }

    // Ended: a failure still shown is dismissed by a cancel or a
    // revocation; anything else changes nothing.
    fn after_end(&mut self, event: &Event<E>) -> Change {
        let shown = matches!(self.state, State::Ended(End::Failed(_))) && !self.dismissed;
        if shown && matches!(event, Event::Cancel | Event::Revoke) {
            self.dismissed = true;
            Change::Moved
        } else {
            Change::Ignored
        }
    }
}

impl<E: From<NetCode>> Attempt<E> {
    /// The single transition. The first end that applies wins; results that
    /// arrive after it, or out of turn, change nothing.
    pub fn step(&mut self, event: Event<E>) -> Change {
        let State::Live(stage) = self.state else {
            return self.after_end(&event);
        };
        use Stage::*;
        match (stage, event) {
            (_, Event::Cancel) => self.finish(End::Cancelled),
            (_, Event::Revoke) => self.finish(End::Revoked),
            (_, Event::Tick(now)) if now >= self.deadline => self.finish(End::TimedOut),
            (Saving, Event::Saved { control }) => {
                self.control = Some(control);
                self.state = State::Live(Preparing);
                Change::Moved
            }
            (Saving, Event::SaveFailed) => self.finish(End::Unsaved),
            // The prepared identity must be the network this attempt saved:
            // a record changed in between is not logged in to silently.
            (Preparing, Event::Prepared(p)) => {
                if p.network == self.network
                    && p.tailnet
                    && self.control.as_ref() == Some(&p.control)
                {
                    self.prepared = Some(p);
                    self.state = State::Live(Starting);
                    Change::Moved
                } else {
                    self.finish(End::Failed(NetCode::RouteChanged.into()))
                }
            }
            (Preparing | Starting, Event::Failed(e)) => self.finish(End::Failed(e)),
            (Starting | Browser, Event::Started(url))
                if stage == Starting || self.page == Page::Asking =>
            {
                self.state = State::Live(Browser);
                match url {
                    Some(url) => {
                        self.page = Page::Empty;
                        self.open(url);
                    }
                    None => self.page = Page::Unasked,
                }
                Change::Moved
            }
            (Browser, Event::Failed(e)) if self.page == Page::Asking => self.finish(End::Failed(e)),
            (Starting | Browser, Event::Completed(c))
                if c.attempt == self.attempt && self.prepared.as_ref() == Some(&c.prepared) =>
            {
                self.finish(End::Completed)
            }
            _ => Change::Ignored,
        }
    }
}
