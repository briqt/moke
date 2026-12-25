// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One state of a session, made of what the programs in it report.
//!
//! What goes away, and when, is decided here for every host:
//! - What is done or failed, once the terminal is on show.
//! - What a program needs, once the user presses a key.
//! - What runs, waits or rests, with its program: once that has let go of the
//!   terminal, or at the next prompt of a shell.
use moke_vt::status::{ProgramNeed, ProgramRecord, ProgramSignal, ProgramState};
use std::time::Duration;

/// Another state counts once it has stayed for this long. A program that
/// starts may say for a moment that it needs a login, and one that opens an
/// editor lets go of the terminal in between.
const STAYS: Duration = Duration::from_secs(1);
const RECORDS: usize = 64;
/// Characters of a text that a host gets.
const SHOWN: usize = 256;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProgramStatus {
    /// `Idle` is no news. It only tells that programs report here themselves,
    /// so that a bell adds nothing.
    pub state: ProgramState,
    pub need: Option<ProgramNeed>,
    pub app: String,
    pub title: String,
    /// One plain line. It may hold a whole command, so it is private.
    pub message: String,
    /// When this state began, by the clock that goes on while the device sleeps.
    pub since: Duration,
}

/// Without what cannot be seen or puts the text around it in another order.
fn plain(text: &str) -> String {
    let unseen = |c: &char| {
        matches!(c, '\u{ad}' | '\u{61c}' | '\u{180e}' | '\u{200b}' | '\u{200e}'..='\u{200f}'
            | '\u{2028}'..='\u{202e}' | '\u{2060}'..='\u{206f}' | '\u{feff}' | '\u{e0000}'..='\u{e007f}')
    };
    text.chars().filter(|c| !unseen(c)).take(SHOWN).collect()
}

struct Entry {
    id: String,
    record: ProgramRecord,
    /// The report that this is from.
    turn: u64,
    since: Duration,
}
impl Entry {
    fn runs(&self) -> bool {
        !matches!(self.record.state, ProgramState::Done | ProgramState::Failed)
    }
    fn urgency(&self) -> u8 {
        match self.record.state {
            ProgramState::Idle => 0,
            ProgramState::Done => 1,
            ProgramState::Working => 2,
            ProgramState::Failed => 3,
            ProgramState::Blocked => 4,
        }
    }
}

#[derive(Default)]
pub struct Status {
    entries: Vec<Entry>,
    /// Counts what programs report.
    turn: u64,
    percent: Option<(u8, u64)>,
    /// When the last entry went.
    emptied: Duration,
    /// What `ProgramSignal::Holds` said last. One that was killed never lets go.
    held: bool,
    /// When it let go, and the last report by then. Later ones are of another
    /// program.
    gone: Option<(Duration, u64)>,
    shown: Option<ProgramStatus>,
}
impl Status {
    pub fn hear(&mut self, signal: ProgramSignal, now: Duration) {
        match signal {
            ProgramSignal::Report(id, record) => {
                self.turn += 1;
                let turn = self.turn;
                if let Some(entry) = self.entries.iter_mut().find(|e| e.id == id) {
                    if (entry.record.state, entry.record.need) != (record.state, record.need) {
                        entry.since = now;
                    }
                    (entry.record, entry.turn) = (record, turn);
                    return;
                }
                if self.entries.len() == RECORDS {
                    let oldest = (0..RECORDS).min_by_key(|i| self.entries[*i].turn);
                    self.entries.swap_remove(oldest.unwrap());
                }
                self.entries.push(Entry { id, record, turn, since: now });
            }
            ProgramSignal::Clear(id) => self.keep(now, |e| !within(&e.id, &id)),
            ProgramSignal::Percent(percent) => {
                self.turn += 1;
                self.percent = percent.map(|p| (p, self.turn));
            }
            ProgramSignal::Holds(held) => {
                self.gone = (!held).then_some((now, self.turn));
                self.held = held;
            }
            // Some programs mark their own input like a prompt.
            ProgramSignal::Prompt if self.held => {}
            ProgramSignal::Prompt => self.end(now, self.turn),
            ProgramSignal::Reset => {
                self.keep(now, |_| false);
                (self.percent, self.shown) = (None, None);
            }
        }
    }

    fn keep(&mut self, now: Duration, stays: impl Fn(&Entry) -> bool) {
        if !self.entries.is_empty() {
            self.entries.retain(stays);
            self.emptied = now;
        }
    }

    /// The programs with reports up to `last` are gone, and only what they
    /// left to see stays.
    fn end(&mut self, now: Duration, last: u64) {
        self.gone = None;
        self.percent = self.percent.filter(|p| p.1 > last);
        self.keep(now, |e| !e.runs() || e.turn > last);
        self.shown = self.shown.take().filter(|s| matches!(s.state, ProgramState::Done | ProgramState::Failed));
    }

    /// What is in one of these states is no news any more. The program may
    /// still be there and report again.
    fn rest(&mut self, now: Duration, states: &[ProgramState]) {
        let old = |state| states.contains(&state);
        if !self.held {
            self.keep(now, |e| !old(e.record.state));
            self.shown = self.shown.take().filter(|s| !old(s.state));
            return;
        }
        for entry in self.entries.iter_mut().filter(|e| old(e.record.state)) {
            entry.record.state = ProgramState::Idle;
            entry.record.need = None;
            entry.since = now;
        }
        if let Some(shown) = self.shown.as_mut().filter(|s| old(s.state)) {
            (shown.state, shown.need, shown.since) = (ProgramState::Idle, None, now);
            shown.message.clear();
        }
    }

    /// The user pressed a key. Says whether the host has to hear of it.
    pub fn typed(&mut self, now: Duration) -> bool {
        let before = self.told();
        self.rest(now, &[ProgramState::Blocked]);
        if !self.held {
            // Nothing else tells whether this program is still there.
            self.end(now, self.turn);
        }
        self.told() != before
    }

    /// The one that matters most, and the last one of those.
    fn first(&self) -> Option<&Entry> {
        self.entries.iter().max_by_key(|e| (e.urgency(), e.turn))
    }

    /// Whether another state than the one shown is there, and since when.
    fn next(&self) -> Option<Duration> {
        let first = self.first();
        let state = first.map(|e| (e.record.state, e.record.need));
        let shown = self.shown.as_ref().map(|s| (s.state, s.need));
        (state != shown).then(|| first.map_or(self.emptied, |e| e.since))
    }

    pub fn deadline(&self) -> Option<Duration> {
        self.next().into_iter().chain(self.gone.map(|g| g.0)).min().map(|at| at + STAYS)
    }

    /// Goes on to `now`. Says whether the host has to hear of it.
    pub fn settle(&mut self, seen: bool, now: Duration) -> bool {
        let before = self.told();
        if let Some((at, last)) = self.gone
            && now >= at + STAYS
        {
            self.end(now, last);
        }
        if seen {
            self.rest(now, &[ProgramState::Done, ProgramState::Failed]);
        }
        if self.next().is_none_or(|at| now >= at + STAYS) {
            self.shown = self.first().map(|e| self.status(e));
        }
        self.told() != before
    }

    fn told(&self) -> (Option<ProgramStatus>, Option<u8>) {
        (self.shown.clone(), self.percent())
    }

    fn status(&self, entry: &Entry) -> ProgramStatus {
        let record = &entry.record;
        // One that does not name its program belongs to that of the closest above.
        let above = self.entries.iter().filter(|e| within(&entry.id, &e.id));
        let named = above.filter(|e| !e.record.app.is_empty());
        let news = record.state != ProgramState::Idle;
        ProgramStatus {
            state: record.state,
            need: record.need,
            app: named.max_by_key(|e| e.id.len()).map_or(String::new(), |e| e.record.app.clone()),
            title: plain(&record.title),
            message: if news { plain(&record.message) } else { String::new() },
            since: entry.since,
        }
    }

    pub fn shown(&self) -> Option<&ProgramStatus> {
        self.shown.as_ref()
    }

    /// How far the work is, as the program shown says or as any did without a state.
    pub fn percent(&self) -> Option<u8> {
        self.first().and_then(|e| e.record.percent).or(self.percent.map(|p| p.0))
    }
}

/// Whether `id` is `root` or below it.
fn within(id: &str, root: &str) -> bool {
    root.is_empty() || id.strip_prefix(root).is_some_and(|rest| rest.is_empty() || rest.starts_with('/'))
}

#[cfg(test)]
mod tests {
    use super::*;
    use moke_vt::{Size, Terminal, engine::Mutation};

    enum Do<'a> {
        /// The terminal gets this.
        Feed(&'a str),
        Type,
        /// The terminal is on show from now on, or not.
        Look(bool),
        Wait,
    }
    use Do::*;

    /// Feeds a terminal. Every step comes so many milliseconds after the last
    /// one, and is followed by what is shown.
    fn follow(name: &str, steps: &[(u64, Do, &str)]) {
        let size = Size { cols: 80, rows: 24, cell_width: 8, cell_height: 16 };
        let mut terminal = Terminal::new(size, 100).unwrap();
        let (mut status, mut now, mut seen) = (Status::default(), Duration::ZERO, false);
        let settle = |status: &mut Status, seen, now| {
            let before = status.told();
            assert_eq!(status.settle(seen, now), status.told() != before, "{name}");
        };
        for (i, (wait, step, expected)) in steps.iter().enumerate() {
            let at = now + Duration::from_millis(*wait);
            while let Some(due) = status.deadline().filter(|due| *due <= at) {
                now = due;
                settle(&mut status, seen, now);
            }
            now = at;
            match step {
                Feed(text) => {
                    terminal.at(now);
                    let feed = Mutation::Feed {
                        bytes: text.as_bytes().to_vec(),
                        visible: seen,
                        visibility_epoch: i as i64,
                    };
                    for signal in terminal.apply_mutation("s".into(), feed).unwrap().programs {
                        status.hear(signal, now);
                    }
                }
                Type => _ = status.typed(now),
                Look(on) => seen = *on,
                Wait => {}
            }
            settle(&mut status, seen, now);
            let mut shown = status.shown().map_or(String::new(), |s| {
                let need = s.need.map_or(String::new(), |n| format!(" {n:?}"));
                format!("{:?}{need} {} {}", s.state, s.app, s.message).trim_end().into()
            });
            shown.extend(status.percent().map(|p| format!(" {p}%")));
            assert_eq!(shown.trim_start(), *expected, "{name}, step {i}");
        }
    }

    const START: &str = "\x1b[?2004h\x1b[?1004h";
    const END: &str = "\x1b[?2004l\x1b[?1004l";
    const PROMPT: &str = "\r\n\x1b]133;A\x07$ \x1b[?2004h";

    #[test]
    fn a_session_shows_what_its_program_reports_while_that_lasts() {
        // One that marks every step, and takes back all of it in the end.
        follow("clears", &[
            (0, Feed(START), ""),
            (10, Feed("\x1b]7501;state=working:app=one\x1b\\"), ""),
            (999, Wait, ""),
            (1, Wait, "Working one"),
            (5000, Feed("\x1b]7501;state=blocked:app=one:kind=permission\x1b\\"), "Working one"),
            (1000, Wait, "Blocked Permission one"),
            (5000, Feed("\x1b]7501;state=working:app=one\x1b\\"), "Blocked Permission one"),
            // It asks again soon, which is another need of the same kind.
            (500, Feed("\x1b]7501;state=blocked:app=one:kind=permission:msg=cm0geA\x07"), "Blocked Permission one rm x"),
            (5000, Feed("\x1b]7501;state=done:app=one\x1b\\"), "Blocked Permission one rm x"),
            (1000, Wait, "Done one"),
            (90_000, Look(true), "Idle one"),
            (1000, Look(false), "Idle one"),
            (5000, Feed("\x1b]7501;state=idle:app=one\x1b\\\x1b]7501;state=clear\x1b\\"), "Idle one"),
            (10, Feed(END), "Idle one"),
            (990, Wait, ""),
        ]);
        // One that needs a login for a moment, and rests in the end.
        follow("rests", &[
            (0, Feed(START), ""),
            (0, Feed("\x1b]7501;state=blocked:kind=auth:app=two\x07"), ""),
            (40, Feed("\x1b]7501;state=idle:app=two\x07"), ""),
            (999, Wait, ""),
            (1, Wait, "Idle two"),
            (5000, Feed("\x1b]7501;state=blocked:kind=permission:app=two:title=VHdv:msg=cm0geA==\x07"), "Idle two"),
            (1000, Wait, "Blocked Permission two rm x"),
            // Being seen does not meet a need. A key may.
            (5000, Look(true), "Blocked Permission two rm x"),
            (5000, Type, "Idle two"),
            // What ends while the user looks on is no news later.
            (5000, Feed("\x1b]7501;state=done:app=two\x07"), "Idle two"),
            (5000, Look(false), "Idle two"),
            (5000, Feed("\x1b]7501;state=idle:app=two\x07"), "Idle two"),
            (5000, Feed(END), "Idle two"),
            (999, Wait, "Idle two"),
            (1, Wait, ""),
        ]);
    }

    #[test]
    fn what_a_program_left_goes_without_its_help() {
        const WORKING: &str = "\x1b]7501;state=working:app=a\x07";
        const DONE: &str = "\x1b]7501;state=done:app=a\x07";
        // Nothing tells the shell that follows from the program.
        follow("killed", &[
            (0, Feed(START), ""),
            (0, Feed(WORKING), ""),
            (5000, Feed(PROMPT), "Working a"),
            (5000, Type, "Working a"),
            (5000, Feed("\x1bc"), ""),
        ]);
        // It sets its modes again, as a line editor does.
        follow("types after a while", &[
            (0, Feed(START), ""),
            (0, Feed(WORKING), ""),
            (9000, Type, "Working a"),
            (0, Feed("\x1b[?2004h"), "Working a"),
            (9000, Wait, "Working a"),
        ]);
        follow("percentage", &[
            (0, Feed(START), ""),
            (0, Feed("\x1b]9;4;1;40\x07"), "40%"),
            (5000, Feed(END), "40%"),
            (1000, Wait, ""),
        ]);
        // It opens an editor, which takes the terminal at once.
        follow("editor", &[
            (0, Feed(START), ""),
            (0, Feed(WORKING), ""),
            (5000, Feed(END), "Working a"),
            (500, Feed("\x1b[?1049h"), "Working a"),
            (5000, Feed("\x1b[?1049l"), "Working a"),
            (500, Feed(START), "Working a"),
        ]);
        follow("marks its input", &[
            (0, Feed("\x1b[?1049h"), ""),
            (0, Feed(WORKING), ""),
            (5000, Feed(PROMPT), "Working a"),
            (5000, Feed("\x1b]133;D;0\x07"), "Working a"),
        ]);
        // A script has no such modes. What it finished stays to be seen.
        follow("script", &[
            (0, Feed(WORKING), ""),
            (5000, Feed(PROMPT), ""),
            (0, Feed(WORKING), ""),
            (5000, Feed("\x1b]9;4;1;40\x07"), "Working a 40%"),
            (5000, Type, ""),
            (0, Feed(DONE), ""),
            (5000, Feed(PROMPT), "Done a"),
            (5000, Type, "Done a"),
            (5000, Look(true), ""),
            (0, Feed("\x1b]7501;state=error:app=a\x07"), ""),
            (0, Look(false), ""),
            (5000, Wait, ""),
        ]);
        // A shell that wants to hear of focus itself lets go for every command.
        follow("another one", &[
            (0, Feed("\x1b[?1004h$ \x1b]7501;state=working:id=old:app=b\x07"), ""),
            (5000, Feed("\x1b[?1004l"), "Working b"),
            (10, Feed(WORKING), "Working a"),
            (5000, Wait, "Working a"),
            (0, Feed("\x1b]7501;state=clear\x07"), "Working a"),
            (1000, Wait, ""),
        ]);
        follow("reset", &[
            (0, Feed(DONE), ""),
            (5000, Feed("\x1b[!p"), "Done a"),
            (5000, Feed("\x1bc"), ""),
        ]);
    }

    #[test]
    fn it_does_not_matter_how_the_output_is_split() {
        const HELD: &str = "\x1b[?1004h\x1b]7501;state=working:app=a\x07";
        for (name, before, mode, rest, then, later) in [
            ("another program", HELD, "\x1b[?1004l", "\x1b]7501;state=blocked:app=b\x07", "Working a", "Blocked b"),
            ("marks its input", "", "\x1b[?1049h", "\x1b]7501;state=blocked:app=b\x07\x1b]133;A\x07", "", "Blocked b"),
            ("shell with focus", HELD, "\x1b[?1004l", "\x1b]133;A\x07\x1b[?1004h", "", ""),
            ("editor", HELD, "\x1b[?1004l", "\x1b[?1049h", "Working a", "Working a"),
        ] {
            let shown = if before.is_empty() { "" } else { "Working a" };
            let start = || [(0, Feed(before), ""), (5000, Wait, shown)];
            let whole = [mode, rest].concat();
            let once = [(0, Feed(&whole), then), (1000, Wait, later)];
            let twice = [(0, Feed(mode), shown), (0, Feed(rest), then), (1000, Wait, later)];
            follow(name, &start().into_iter().chain(once).collect::<Vec<_>>());
            follow(name, &start().into_iter().chain(twice).collect::<Vec<_>>());
        }
    }

    #[test]
    fn the_most_urgent_of_several_records_is_shown() {
        follow("records", &[
            (0, Feed("\x1b]7501;state=working:app=a\x07"), ""),
            (0, Feed("\x1b]7501;state=blocked:id=b/c:msg=cg\x07"), ""),
            (0, Feed("\x1b]7501;state=error:id=bc:app=d\x07"), ""),
            (1000, Wait, "Blocked a r"),
            (0, Feed("\x1b]7501;state=clear:id=b\x07"), "Failed d"),
            (0, Feed("\x1b]7501;state=clear:id=bc\x07"), "Working a"),
            (0, Feed("\x1b]7501;state=clear\x07"), "Working a"),
            (1000, Wait, ""),
        ]);
        let mut status = Status::default();
        let record = |state| ProgramRecord {
            state,
            need: None,
            percent: None,
            app: String::new(),
            title: String::new(),
            message: format!("a\u{202e}b\u{200b}{}", "c".repeat(999)),
        };
        for i in 0..=RECORDS {
            let state = if i == 1 { ProgramState::Blocked } else { ProgramState::Working };
            status.hear(ProgramSignal::Report(i.to_string(), record(state)), Duration::ZERO);
        }
        assert_eq!(status.entries.len(), RECORDS);
        assert!(status.entries.iter().all(|e| e.id != "0"));
        status.settle(false, STAYS);
        let shown = status.shown().unwrap();
        assert_eq!(shown.state, ProgramState::Blocked);
        assert_eq!(shown.message, format!("ab{}", "c".repeat(SHOWN - 2)));
    }
}
