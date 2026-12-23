// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Guesses what a key will do to the screen, so that it can show before the
//! peer answers.
//!
//! Most programs either echo a key at the cursor or show nothing. Every key is
//! guessed to echo, but a guess stays hidden until one of the same run has come
//! true on the peer's screen. A run ends at each key after which the program
//! may treat input in another way, so the first keys of a line, or of a
//! password, are never taken for granted.
//!
//! Such a key may also take the cursor elsewhere. The guesses are then beside
//! their places, and one of them may find the same letter there. So a run shows
//! only if the peer's cursor is where one of its keys leaves it as well, with
//! all up to that key as guessed.
//!
//! A guess covers one cell, and the peer's screen decides on that cell alone.
//! Text after the cursor moves along on display only, and only while the peer's
//! row is what that makes of it. This is a heuristic: the protocol does not say
//! whether a program echoes, or makes room for what is typed.

use crate::Grid;
use std::collections::VecDeque;
use std::time::Duration;
use zeroize::{Zeroize, Zeroizing};

/// Guesses waiting for an answer. More of them drop all.
const LIMIT: usize = 256;
/// Bytes that a paste may have for its end to be guessed.
const SHORT: usize = 100;
/// Earlier contents remembered for a cell. One more stands for anything.
const EARLIER: usize = 4;
/// An answer that takes this long is late.
const LATE_AFTER: Duration = Duration::from_millis(250);
/// With no answer for this long the connection has stalled.
const STALL_AFTER: Duration = Duration::from_secs(5);
/// Pause between two prompt answers that count.
const CALM: Duration = Duration::from_millis(150);
/// Prompt answers it takes to forget a late one, and a stall.
const LATE: u8 = 10;
const STALL: u8 = 20;

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Position {
    pub row: u16,
    pub col: u16,
}

/// What a cell of the peer's screen holds.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Glyph {
    /// Nothing, or a space.
    Blank,
    /// One character in one column.
    Char(char),
    /// Half of a wide glyph, or more than one character.
    Other,
}

/// The screen as the peer sent it, without any guess.
pub trait Screen {
    type Style: Copy + PartialEq;
    fn grid(&self) -> Grid;
    fn cursor(&self) -> Position;
    /// The style of what the program prints next.
    fn pen(&self) -> Self::Style;
    /// Asked only for positions within the grid.
    fn cell(&self, at: Position) -> (Glyph, Self::Style);
}

/// One cell to draw in place of the peer's.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ShadowCell<S> {
    pub at: Position,
    /// Nothing shows a blank.
    pub text: Option<char>,
    pub style: S,
    /// Tell the user that the peer has not confirmed it.
    pub underline: bool,
}

/// Where the display differs from the peer's screen.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Shadow<S> {
    pub cursor: Option<Position>,
    /// By row, then column, each position once.
    pub cells: Vec<ShadowCell<S>>,
}

struct Guess<S> {
    at: Position,
    /// The guessed character, then what the cell may have shown before, filled
    /// up with spaces. A guessed space is never evidence, and never wrong. The
    /// length is fixed, so that nothing stays behind when a guess is moved.
    chars: Zeroizing<Vec<char>>,
    style: S,
    /// Only the cursor goes on. It never shows, whatever its run proves.
    pasted: bool,
    run: u64,
    /// A screen that covers this position decides.
    end: u64,
    made: Duration,
}

struct Cursor {
    at: Position,
    run: u64,
    end: u64,
}

/// What a key makes of its whole row, for display.
struct Draft<S> {
    cells: Vec<(Glyph, S)>,
    end: u64,
}

impl<S> Drop for Draft<S> {
    fn drop(&mut self) {
        #[cfg(test)]
        tests::WIPED.with(|count| count.set(count.get() + 1));
        for (glyph, _) in &mut self.cells {
            if let Glyph::Char(char) = glyph {
                char.zeroize();
            }
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Key {
    Char(char),
    Left,
    Right,
    Other,
}

/// How far the keys are within a control sequence.
#[derive(Clone, Copy, PartialEq)]
enum Sequence {
    Outside,
    Escape,
    /// One more character ends it.
    Last,
    Bracket,
    Parameters,
    Text,
}

/// Positions count the bytes of all input since the session began, whoever
/// wrote it. Times are of one monotonic clock. Nothing here fails: what cannot
/// be guessed is not shown.
pub struct Predictor<S> {
    grid: Grid,
    /// In the order of the keys, so `run`, `end` and `made` never decrease.
    cells: VecDeque<Guess<S>>,
    /// The last position of each run, in the same order.
    cursors: Vec<Cursor>,
    /// The row before the keys under way, then one for each of them. Empty if
    /// that is not known.
    drafts: Vec<Draft<S>>,
    /// The row and the run of them all.
    drafted: (u16, u64),
    /// Where the text begins that a key left in place. The peer may have moved
    /// it all the same, so a key that gets there ends the drafts.
    kept: usize,
    /// How many characters before the cursor are the same for the peer. None
    /// after an arrow, which may have gone nowhere.
    known: usize,
    /// Whether they show: the row was at rest, or has followed a letter since.
    sure: bool,
    /// The position of the last typed byte.
    last: u64,
    /// The last typed byte that no guess stands for, though it may change a
    /// row: before this run, or at the edge of the screen.
    unseen: u64,
    /// What the peer covers.
    echoed: u64,
    /// The return that began this run, if only letters came after it.
    onward: u64,
    sequence: Sequence,
    pasting: bool,
    run: u64,
    /// One of the guesses up to this run has come true.
    proven: u64,
    /// Guesses up to this run show. Never above the one before, and nothing but
    /// the shadow depends on it.
    open: u64,
    slow: bool,
    underline: bool,
    /// Above zero while the peer has lately been late to answer.
    late: u8,
    /// When the next prompt answer counts.
    calm: Duration,
}

impl<S> Default for Predictor<S> {
    fn default() -> Self {
        Self {
            grid: Grid { cols: 0, rows: 0 },
            cells: VecDeque::new(),
            cursors: Vec::new(),
            drafts: Vec::new(),
            drafted: (0, 0),
            kept: 0,
            known: 0,
            sure: false,
            last: 0,
            unseen: 0,
            echoed: 0,
            onward: u64::MAX,
            sequence: Sequence::Outside,
            pasting: false,
            run: 1,
            proven: 0,
            open: 0,
            slow: false,
            underline: false,
            late: 0,
            calm: Duration::ZERO,
        }
    }
}

impl<S: Copy + PartialEq> Predictor<S> {
    /// Typed bytes are leaving. The last of them has the position `end`.
    pub fn typed(
        &mut self,
        bytes: &[u8],
        end: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        self.fit(screen.grid());
        self.last = end;
        let Ok(chars) = std::str::from_utf8(bytes) else {
            return self.part();
        };
        for char in chars.chars() {
            let Some(key) = self.decode(char) else {
                continue;
            };
            let from = self.cursors.last().map_or(screen.cursor(), |c| c.at);
            if !self.within(from) {
                self.part();
                continue;
            }
            let beside = |col| Position { col, ..from };
            let left = from.col.checked_sub(1).map(beside);
            let right = (from.col + 1 < self.grid.cols).then(|| beside(from.col + 1));
            match key {
                Key::Char('\r') => {
                    self.part();
                    self.onward = end;
                    self.descend(from, end, now, screen);
                }
                Key::Char('\x7f') | Key::Left | Key::Right => {
                    self.onward = u64::MAX;
                    if key != Key::Char('\x7f') {
                        self.known = 0;
                    }
                    let to = if key == Key::Right { right } else { left };
                    if let Some(to) = to {
                        let over = from.min(to);
                        if self.guess(over).is_none() && screen.cell(over).0 == Glyph::Other {
                            self.part();
                            continue;
                        }
                        if key == Key::Char('\x7f') {
                            self.draft(from, None, end, screen);
                            self.put(to, ' ', from, end, now, screen);
                        }
                        self.go(to, end);
                    } else {
                        self.unseen = end;
                        if self.cursors.last().is_none_or(|c| c.run != self.run) {
                            // To stay is a guess as well.
                            self.go(from, end);
                        }
                    }
                }
                Key::Char(char) if narrow(char) => {
                    if let Some(right) = right {
                        self.draft(from, Some(char), end, screen);
                        self.put(from, char, from, end, now, screen);
                        self.go(right, end);
                    } else {
                        // Programs differ in when they wrap.
                        self.part();
                        self.put(from, char, from, end, now, screen);
                        self.part();
                        self.descend(from, end, now, screen);
                    }
                }
                _ => self.part(),
            }
        }
    }

    /// Text that is not from keys is leaving, a password for all we know. None
    /// of it shows, and it proves nothing for the keys before and after it. If
    /// it is short, those after it go on from its end.
    pub fn pasted(
        &mut self,
        bytes: &[u8],
        end: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        // No sequence goes on from keys into it, or out of it.
        self.sequence = Sequence::Outside;
        if bytes.len() > SHORT {
            return self.clear();
        }
        self.part();
        self.pasting = true;
        self.typed(bytes, end, now, screen);
        self.pasting = false;
        self.sequence = Sequence::Outside;
        self.part();
    }

    /// Something happened after which the program may treat keys in another
    /// way: the pointer, scrolling, a switch to another pane. The next keys
    /// have to prove themselves again.
    pub fn part(&mut self) {
        self.run += 1;
        self.unseen = self.last;
        self.onward = u64::MAX;
    }

    /// Drop every guess: input that is not from keys, a new size, a reset or
    /// the end of the session.
    pub fn clear(&mut self) {
        self.cells.clear();
        self.cursors.clear();
        self.drafts.clear();
        self.part();
    }

    /// The display now has a screen of the peer that covers the input up to
    /// `echoed`. It may already show the effect of any number of later bytes.
    pub fn shown(
        &mut self,
        echoed: u64,
        interval_ms: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        self.fit(screen.grid());
        let split = self.cells.partition_point(|guess| guess.end <= echoed);
        let mut decided: Vec<_> = self.cells.drain(..split).collect();
        let led = self.led(&decided, screen);
        // Of several that come true in a row, the nearest gives the style.
        decided.sort_unstable_by_key(|guess| guess.at);
        let mut failed = u64::MAX;
        for guess in decided {
            let char = guess.chars[0];
            if char == ' ' || guess.run >= failed {
                continue;
            }
            let (glyph, style) = screen.cell(guess.at);
            if glyph != Glyph::Char(char) {
                // What is not decided yet is of this run or later ones.
                self.clear();
                if guess.run <= self.proven {
                    break;
                }
                failed = guess.run;
                // Where to go on until the keys under way are covered. With
                // none of them it goes below.
                self.go(screen.cursor(), self.last);
            } else if guess.chars[1 + EARLIER] == ' ' && !guess.chars[1..].contains(&char) {
                self.proven = self.proven.max(guess.run);
                if led == Some(guess.run) {
                    self.open = self.open.max(guess.run);
                }
                for later in &mut self.cells {
                    if later.at.row == guess.at.row && later.at.col > guess.at.col {
                        later.style = style;
                    }
                }
                let prompt = now.saturating_sub(guess.made) < LATE_AFTER;
                if self.late > 0 && prompt && now >= self.calm {
                    self.late -= 1;
                    self.calm = now.saturating_add(CALM);
                }
            }
        }
        // A cell that matched by chance is found out here.
        if let Some(last) = self.cursors.last()
            && last.end <= echoed
            && last.at != screen.cursor()
        {
            self.clear();
        }
        self.cursors.retain(|cursor| cursor.end > echoed);
        self.echoed = echoed;
        self.sure = self.sure || self.follows(1, screen);
        let covered = self.drafts.partition_point(|draft| draft.end <= echoed);
        self.drafts.drain(..covered.saturating_sub(1));
        if self.cells.is_empty() {
            self.drafts.clear();
        } else if self.onward <= echoed && (!self.sure || self.drafted.1 != self.run) {
            self.take_up(screen);
        }

        // A guess on display does not go away because the connection got fast.
        self.slow = interval_ms > 30 || self.slow && (interval_ms > 20 || self.waits());
        self.underline = interval_ms > 80 || self.underline && interval_ms > 50;
        self.expire(now);
    }

    /// Whether anything is left for a screen to decide. If not, `shown` and
    /// `shadow` ask for no cell of it.
    pub fn waits(&self) -> bool {
        !(self.cells.is_empty() && self.cursors.is_empty())
    }

    /// The time from `due` has come. The next one is later.
    pub fn expire(&mut self, now: Duration) {
        let Some(oldest) = self.cells.front() else {
            return;
        };
        let age = now.saturating_sub(oldest.made);
        if age >= STALL_AFTER {
            self.late = STALL;
        } else if age >= LATE_AFTER {
            self.late = self.late.max(LATE);
        }
    }

    /// When the shadow may change although nothing else happens.
    pub fn due(&self) -> Option<Duration> {
        let wait = match self.late {
            ..LATE => LATE_AFTER,
            LATE..STALL => STALL_AFTER,
            _ => return None,
        };
        self.cells.front()?.made.checked_add(wait)
    }

    /// What to draw over `screen`, the one last given to `typed` or `shown`.
    pub fn shadow(&self, screen: &impl Screen<Style = S>) -> Shadow<S> {
        let mut shadow = Shadow {
            cursor: None,
            cells: Vec::new(),
        };
        if !(self.slow || self.late > 0) || self.grid != screen.grid() {
            return shadow;
        }
        let mut show = |at, glyph, style, underline| {
            let text = match glyph {
                Glyph::Char(char) => Some(char),
                Glyph::Blank | Glyph::Other => None,
            };
            if screen.cell(at).0 != glyph && !shadow.cells.iter().any(|cell| cell.at == at) {
                shadow.cells.push(ShadowCell {
                    at,
                    text,
                    style,
                    underline,
                });
            }
        };
        let draft = self.current(screen);
        let shown = |guess: &&Guess<S>| guess.run <= self.open && !guess.pasted;
        for guess in self.cells.iter().filter(shown) {
            let (at, glyph) = (guess.at, glyph(guess.chars[0]));
            // Where text has moved to, the guess is out of date.
            if at.row != self.drafted.0
                || draft.is_none_or(|row| row[usize::from(at.col)].0 == glyph)
            {
                show(at, glyph, guess.style, self.underline || self.late > LATE);
            }
        }
        for (col, (glyph, style)) in (0..).zip(draft.into_iter().flatten()) {
            show(
                Position {
                    row: self.drafted.0,
                    col,
                },
                *glyph,
                *style,
                false,
            );
        }
        shadow.cells.sort_unstable_by_key(|cell| cell.at);
        // On another row, the peer has all keys of the one that it left.
        let peer = screen.cursor();
        shadow.cursor = self
            .cursors
            .iter()
            .rfind(|cursor| cursor.run <= self.open)
            .map(|cursor| cursor.at)
            .filter(|at| at.row == peer.row && at.col != peer.col);
        shadow
    }

    /// The row as the last key leaves it. None unless the peer's is as one of
    /// the keys leaves it: the program may do something else with it. Once the
    /// peer's cursor is on another row, this one has all its keys.
    fn current(&self, screen: &impl Screen<Style = S>) -> Option<&Vec<(Glyph, S)>> {
        let here = screen.cursor().row == self.drafted.0 && self.drafted.1 <= self.open;
        let few = self.cells.len() + usize::from(self.grid.cols) <= LIMIT;
        let shows = here && few && self.sure && self.follows(0, screen);
        self.drafts.last().filter(|_| shows).map(|last| &last.cells)
    }

    /// Whether the peer's row is as one of the drafts, but for the first `skip`.
    fn follows(&self, skip: usize, screen: &impl Screen<Style = S>) -> bool {
        let row = self.drafted.0;
        let same = |(cell, col): (&(Glyph, S), u16)| cell.0 == screen.cell(Position { row, col }).0;
        let mut drafts = self.drafts.iter().skip(skip);
        drafts.any(|draft| draft.cells.iter().zip(0..).all(same))
    }

    /// Start from the row of the peer's cursor. One this wide never shows.
    fn read(&mut self, sure: bool, screen: &impl Screen<Style = S>) {
        let row = screen.cursor().row;
        self.drafts.clear();
        self.kept = usize::MAX;
        self.known = if self.cursors.is_empty() {
            usize::MAX
        } else {
            0
        };
        (self.drafted, self.sure) = ((row, self.run), sure);
        if usize::from(self.grid.cols) < LIMIT && row < self.grid.rows {
            let cells = (0..self.grid.cols)
                .map(|col| screen.cell(Position { row, col }))
                .collect();
            self.drafts.push(Draft { cells, end: 0 });
        }
    }

    /// The row that a return made was not at rest when the first letter came.
    /// Take it as the peer has it now, with the letters from its cursor on:
    /// nothing else is under way, so the cursor tells which it has.
    fn take_up(&mut self, screen: &impl Screen<Style = S>) {
        self.read(false, screen);
        for index in 0..self.cells.len() {
            let guess = &self.cells[index];
            let (at, char, end) = (guess.at, guess.chars[0], guess.end);
            if at >= screen.cursor() {
                self.draft(at, Some(char), end, screen);
            }
        }
    }

    /// Text under the cursor moves along with a letter, or closes up where one
    /// is erased, if it looks like what is before it. A suggestion does not.
    fn draft(
        &mut self,
        from: Position,
        char: Option<char>,
        end: u64,
        screen: &impl Screen<Style = S>,
    ) {
        if self.pasting {
            return;
        }
        // The row is at rest, but for arrows.
        if self.cells.is_empty() && self.unseen <= self.echoed {
            self.read(true, screen);
        }
        let Some(last) = self
            .drafts
            .last()
            .filter(|_| self.drafted == (from.row, self.run))
        else {
            return;
        };
        let cells = last.cells.clone();
        let mut draft = Draft { cells, end };
        let cells = &mut draft.cells;
        let under = usize::from(from.col);
        let at = under - usize::from(char.is_none());
        let style = under
            .checked_sub(1)
            .map_or(screen.pen(), |left| cells[left].1);
        let blank = |col: usize| cells.get(col).is_none_or(|cell| cell.0 == Glyph::Blank);
        let border = |col: usize| match cells[col].0 {
            // Any but the last in the row may be a pipe.
            Glyph::Char('|') => (col + 1..cells.len()).all(blank),
            glyph => matches!(glyph, Glyph::Char('│' | '┃' | '║')),
        };
        let text = under + usize::from(blank(under));
        let mut edge = at + 1;
        // An editor that closes brackets and quotes goes over them, and erases
        // both of an empty pair.
        let place = |set: &str, col: usize| match cells[col].0 {
            Glyph::Char(char) => set.find(char),
            _ => None,
        };
        let closing = place(")]}>\"'`", under);
        let over = closing.is_some() && char.map(glyph) == Some(cells[under].0);
        let pair = closing.is_some() && char.is_none() && closing == place("([{<\"'`", at);
        if !over && !blank(text) && !border(text) && cells[text].1 == style {
            // Up to a gap, which gives the room, or to a border.
            edge = (text + 1..cells.len())
                .find(|&col| border(col) || blank(col - 1) && blank(col))
                .unwrap_or(cells.len());
        }
        // Where a blank goes here, the peer may erase a letter. Then there would
        // be one too many.
        if self.drafts.len() > LIMIT
            || edge > self.kept
            || pair
            || char.is_none() && self.known == 0 && blank(at)
            || cells[at..edge].iter().any(|cell| cell.0 == Glyph::Other)
        {
            return self.drafts.clear();
        }
        self.kept = (edge..cells.len())
            .find(|&col| !blank(col))
            .unwrap_or(cells.len());
        if let Some(char) = char {
            cells[at..edge].rotate_right(1);
            cells[at] = (glyph(char), style);
            self.known = self.known.saturating_add(1);
        } else {
            cells[at..edge].rotate_left(1);
            cells[edge - 1] = (Glyph::Blank, style);
            self.known = self.known.saturating_sub(1);
        }
        self.drafts.push(draft);
    }

    /// The last run of which the peer's cursor is right after a guess, with all
    /// the earlier ones in place. One letter alone may be there for another key.
    /// So may three equal ones, but that is rare.
    fn led(&self, decided: &[Guess<S>], screen: &impl Screen<Style = S>) -> Option<u64> {
        let peer = screen.cursor();
        let (mut led, mut wrong) = (None, 0);
        for guess in decided.iter().chain(&self.cells) {
            if guess.at.row != peer.row || guess.run == wrong {
                continue;
            }
            if screen.cell(guess.at).0 != glyph(guess.chars[0]) {
                wrong = guess.run;
            } else if guess.at.col + 1 == peer.col {
                led = Some(guess.run);
            }
        }
        led
    }

    fn fit(&mut self, grid: Grid) {
        if self.grid != grid {
            self.clear();
            self.grid = grid;
        }
    }

    fn within(&self, at: Position) -> bool {
        at.row < self.grid.rows && at.col < self.grid.cols
    }

    fn guess(&self, at: Position) -> Option<usize> {
        self.cells.iter().position(|guess| guess.at == at)
    }

    /// Follows sequences from one write to the next. None within one.
    fn decode(&mut self, char: char) -> Option<Key> {
        use Sequence::*;
        let (next, key) = match (self.sequence, char) {
            // One that is broken off was not an arrow.
            (now, '\x1b') => (Escape, (now != Outside).then_some(Key::Other)),
            (_, '\x18' | '\x1a') | (Text, '\x07') => (Outside, Some(Key::Other)),
            (Outside, _) => (Outside, Some(Key::Char(char))),
            (Text, _) => (Text, None),
            // Control characters act at once and do not end it.
            (now, '\r') => (now, Some(Key::Char('\r'))),
            (now, _) if char.is_ascii_control() => (now, Some(Key::Other)),
            (Escape, 'O' | '[') => (Bracket, None),
            (Escape, 'P' | 'X' | ']' | '^' | '_') => (Text, None),
            (Escape | Last, ' '..='/') => (Last, None),
            (Bracket, 'C') => (Outside, Some(Key::Right)),
            (Bracket, 'D') => (Outside, Some(Key::Left)),
            (Escape | Last, _) | (_, '@'..='~') => (Outside, Some(Key::Other)),
            (Bracket | Parameters, _) => (Parameters, None),
        };
        self.sequence = next;
        key
    }

    /// The only place that says what a key does to the cells of a row. `from`
    /// is the cell under the cursor.
    fn put(
        &mut self,
        at: Position,
        char: char,
        from: Position,
        end: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        let look = |at| match self.guess(at) {
            Some(index) => self.cells[index].style,
            None => screen.cell(at).1,
        };
        let style = match at.col.checked_sub(1) {
            // An erased cell looks like the one after it.
            _ if at != from => look(from),
            Some(col) => look(Position { col, ..at }),
            None => screen.pen(),
        };
        let under = self.guess(from).map_or(' ', |i| self.cells[i].chars[0]);
        let mut chars = match self.guess(at).and_then(|index| self.cells.remove(index)) {
            Some(guess) => guess.chars,
            None => Zeroizing::new(vec![' '; 2 + EARLIER]),
        };
        let present = |at| match self.within(at).then(|| screen.cell(at).0) {
            Some(Glyph::Char(char)) => char,
            _ => ' ',
        };
        // The peer may erase at the cursor it shows, which is elsewhere while
        // arrows are under way.
        let shown = if at == from { at } else { screen.cursor() };
        for before in [chars[0], under, present(at), present(from), present(shown)] {
            let mut places = chars[1..].iter_mut();
            if let Some(place) = places.find(|place| **place == ' ' || **place == before) {
                *place = before;
            }
        }
        chars[0] = char;
        self.cells.push_back(Guess {
            at,
            chars,
            style,
            pasted: self.pasting,
            run: self.run,
            end,
            made: now,
        });
    }

    /// To the start of the next row. The last one stays in place: scrolling is
    /// not guessed, but nothing guessed there before holds any more.
    fn descend(
        &mut self,
        from: Position,
        end: u64,
        now: Duration,
        screen: &impl Screen<Style = S>,
    ) {
        let row = (from.row + 1).min(self.grid.rows - 1);
        if row == from.row {
            self.drafts.clear();
            let cells = self.cells.iter().map(|guess| guess.at);
            for at in cells.filter(|at| at.row == row).collect::<Vec<_>>() {
                self.put(at, ' ', at, end, now, screen);
            }
        }
        self.go(Position { row, col: 0 }, end);
    }

    fn go(&mut self, at: Position, end: u64) {
        let run = self.run;
        self.cursors.pop_if(|cursor| cursor.run == run);
        self.cursors.push(Cursor { at, run, end });
        if self.cells.len().max(self.cursors.len()) > LIMIT {
            self.clear();
        }
    }
}

fn glyph(char: char) -> Glyph {
    if char == ' ' {
        Glyph::Blank
    } else {
        Glyph::Char(char)
    }
}

/// Whether every terminal gives the character one column. Others, though they
/// may be narrow, are not guessed.
fn narrow(char: char) -> bool {
    matches!(char,
        ' '..='~'
        // Latin, without the soft hyphen, and phonetic letters.
        | '\u{a1}'..='\u{ac}' | '\u{ae}'..='\u{2ff}' | '\u{1e00}'..='\u{1eff}'
        // Greek and Cyrillic, without the combining marks.
        | '\u{370}'..='\u{482}' | '\u{48a}'..='\u{52f}'
        // Punctuation and currency, without separators and joiners.
        | '\u{2010}'..='\u{2027}' | '\u{2030}'..='\u{205e}' | '\u{20a0}'..='\u{20bf}')
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    thread_local! {
        pub static WIPED: Cell<usize> = const { Cell::new(0) };
    }

    /// Any answer that a caller could give, true or not.
    struct Noise {
        grid: Grid,
        cursor: Position,
        seed: u64,
    }

    impl Screen for Noise {
        type Style = u64;
        fn grid(&self) -> Grid {
            self.grid
        }
        fn cursor(&self) -> Position {
            self.cursor
        }
        fn pen(&self) -> u64 {
            self.seed
        }
        fn cell(&self, at: Position) -> (Glyph, u64) {
            assert!(at.row < self.grid.rows && at.col < self.grid.cols);
            let mixed = self.seed ^ u64::from(at.row) << 3 ^ u64::from(at.col);
            // Now and then a program that shows nothing, or every key.
            let glyph = match (self.seed % 3, mixed % 5) {
                (0, _) | (1, 0) => Glyph::Blank,
                (1, 1) => Glyph::Other,
                _ => Glyph::Char('a'),
            };
            (glyph, mixed)
        }
    }

    #[test]
    fn any_input_and_any_screen_keep_the_guesses_few_and_within_the_grid() {
        const KEYS: [&[u8]; 12] = [
            b"a", b"a", b"aaaa", b"a ", b"\x7f", b"\x1b[C", b"\x1bOD", b"", b"\r", b"\x1b[",
            b"\xc3", b"\t",
        ];
        let mut state = 7_u64;
        let mut chance = |limit: u64| {
            state = state.wrapping_mul(0x5851_f42d_4c95_7f2d).wrapping_add(1);
            (state >> 33) % limit
        };
        let mut p = Predictor::default();
        // The same, but one letter that came true is enough to show.
        let mut all = Predictor::default();
        let (mut typed, mut now) = (0_u64, Duration::ZERO);
        let (mut most, mut drawn, mut fewer) = (0, 0, 0);
        let mut screen = Noise {
            grid: Grid::INITIAL,
            cursor: Position { row: 0, col: 0 },
            seed: 0,
        };
        for _ in 0..60_000 {
            now += Duration::from_millis(chance(400));
            match chance(1_000) {
                0 => {
                    screen.grid = Grid {
                        cols: [0, 1, 2, 80, u16::MAX][chance(5) as usize],
                        rows: [0, 1, 24, u16::MAX][chance(4) as usize],
                    };
                }
                1..3 => {
                    typed += 270;
                    let keys = vec![b'a'; chance(270) as usize];
                    p.typed(&keys, typed, now, &screen);
                    all.typed(&keys, typed, now, &screen);
                }
                3 => {
                    p.clear();
                    all.clear();
                }
                4..20 => {
                    p.part();
                    all.part();
                }
                20..40 => {
                    screen.cursor = Position {
                        row: chance(30) as u16,
                        col: chance(90) as u16,
                    };
                }
                40..70 => {
                    // Mostly a few keys behind and as guessed, at times nonsense.
                    let echoed = match chance(9) {
                        0 => chance(u64::MAX),
                        _ => typed.saturating_sub(chance(30)),
                    };
                    screen.seed = chance(1 << 20);
                    if chance(4) > 0
                        && let Some(last) = p.cursors.last()
                    {
                        screen.cursor = last.at;
                    }
                    let interval = chance(260);
                    p.shown(echoed, interval, now, &screen);
                    all.shown(echoed, interval, now, &screen);
                }
                70..100 => {
                    p.expire(now);
                    all.expire(now);
                    assert!(p.due().is_none_or(|due| due > now));
                }
                _ => {
                    // Seldom one that ends a run.
                    let kinds = if chance(9) == 0 { 12 } else { 8 };
                    let key = KEYS[chance(kinds) as usize];
                    typed += key.len() as u64;
                    p.typed(key, typed, now, &screen);
                    all.typed(key, typed, now, &screen);
                }
            }
            assert!(p.cells.len() <= LIMIT && p.cursors.len() <= LIMIT);
            most = most.max(p.cells.len());
            // What shows less changes nothing else, so no key shows that would
            // not without it.
            all.open = all.proven;
            let state = |p: &Predictor<u64>| (p.run, p.proven, p.late, p.cells.len(), p.slow);
            assert_eq!(state(&p), state(&all));
            let cells = p.shadow(&screen).cells;
            let shown = all.shadow(&screen).cells;
            assert!(cells.iter().all(|cell| shown.contains(cell)));
            assert!(shown.is_sorted_by(|a, b| a.at < b.at));
            drawn += shown.len();
            fewer += usize::from(cells.len() < shown.len());
        }
        assert!(
            most == LIMIT && drawn > 1_000 && fewer > 100,
            "{most} {drawn} {fewer}"
        );
        // One cell can take any number of keys.
        p.clear();
        screen.grid = Grid::INITIAL;
        screen.cursor = Position { row: 0, col: 0 };
        screen.seed = 0;
        p.typed(&b"a\x7f".repeat(LIMIT), typed, now, &screen);
        assert!(p.cells.len() == 1 && p.drafts.len() <= LIMIT + 1);
        assert!(p.cells.capacity() <= 4 * LIMIT && p.cursors.capacity() <= 4 * LIMIT);
    }

    /// A blank screen with the cursor in its corner.
    fn blank(cols: u16) -> Noise {
        Noise {
            grid: Grid { cols, rows: 2 },
            cursor: Position { row: 0, col: 0 },
            seed: 0,
        }
    }

    #[test]
    fn a_draft_that_is_given_up_is_wiped_with_the_others() {
        let mut p = Predictor::default();
        p.typed(b"s", 1, Duration::ZERO, &blank(80));
        p.typed(&b"a\x7f".repeat(127), 2, Duration::ZERO, &blank(80));
        p.typed(b"a", 3, Duration::ZERO, &blank(80));
        assert_eq!(p.drafts.len(), LIMIT + 1);
        WIPED.set(0);
        p.typed(b"\x7f", 4, Duration::ZERO, &blank(80));
        // The one that found no place held the keys as well.
        assert_eq!((p.drafts.len(), WIPED.get()), (0, LIMIT + 2));
    }

    #[test]
    fn a_row_too_wide_to_show_is_not_kept() {
        for (cols, kept) in [(255, 2), (256, 0), (u16::MAX, 0)] {
            let mut p = Predictor::default();
            p.typed(b"a", 1, Duration::ZERO, &blank(cols));
            assert_eq!(p.drafts.len(), kept, "{cols}");
        }
    }

    #[test]
    fn a_row_outside_the_grid_is_not_read() {
        let mut p = Predictor::default();
        let mut screen = blank(80);
        p.typed(b"\r", 1, Duration::ZERO, &screen);
        p.typed(b"a", 2, Duration::ZERO, &screen);
        screen.cursor.row = screen.grid.rows;
        p.shown(1, 60, Duration::ZERO, &screen);
        assert_eq!((p.cells.len(), p.drafts.len()), (1, 0));
    }

    #[test]
    fn pasted_text_does_not_show_though_its_run_were_proven() {
        let mut p = Predictor::default();
        let screen = blank(80);
        p.shown(0, 90, Duration::ZERO, &screen);
        p.pasted(b"secret", 6, Duration::ZERO, &screen);
        p.typed(b"a", 7, Duration::ZERO, &screen);
        p.open = u64::MAX;
        let shown = p.shadow(&screen).cells;
        assert_eq!(
            (p.cells.len(), shown.len(), shown[0].text),
            (7, 1, Some('a'))
        );
    }
}
