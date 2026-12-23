// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Single-writer screen storage. A committed state, a drawing in flight and
//! the last accepted drawing have separate lifetimes. A slow reader never
//! prevents a newer screen from replacing the one waiting to be drawn.

use super::{Checkpoint, Replica, Scroll, WORK_LIMIT};
use crate::{Error, MAX_CLIPBOARD, Result};
use base64ct::{Base64, Encoding};
use std::{
    collections::{BTreeMap, HashSet},
    sync::{
        Arc, Weak,
        atomic::{AtomicUsize, Ordering},
    },
};

const SESSION_LIMIT: usize = 16 << 20;
const GLOBAL_LIMIT: usize = 64 << 20;

/// One account shared by all active screen stores in a runtime.
#[derive(Clone, Default)]
pub struct Budget(Arc<AtomicUsize>);

impl Budget {
    pub fn used(&self) -> usize {
        self.0.load(Ordering::Relaxed)
    }
    pub(super) fn reserve(&self, amount: usize) -> Result<Charge> {
        let mut charge = Charge {
            budget: self.clone(),
            amount: 0,
        };
        charge.adjust(amount)?;
        Ok(charge)
    }
    /// Room for something that can be done without. Half of it all is left to
    /// whatever cannot.
    pub(super) fn spare(&self, amount: usize) -> Option<Charge> {
        (self.used() + amount <= GLOBAL_LIMIT / 2)
            .then(|| self.reserve(amount).ok())
            .flatten()
    }
}

pub(super) struct Charge {
    budget: Budget,
    amount: usize,
}

impl Charge {
    fn shrink(&mut self, next: usize) {
        self.budget
            .0
            .fetch_sub(self.amount - next, Ordering::Relaxed);
        self.amount = next;
    }

    fn adjust(&mut self, next: usize) -> Result<()> {
        self.budget
            .0
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |used| {
                used.checked_sub(self.amount)?
                    .checked_add(next)
                    .filter(|n| *n <= GLOBAL_LIMIT)
            })
            .map_err(|_| Error::Limit)?;
        self.amount = next;
        Ok(())
    }
}

impl Drop for Charge {
    fn drop(&mut self) {
        self.budget.0.fetch_sub(self.amount, Ordering::Relaxed);
    }
}

pub enum Operation<'a> {
    Draw(&'a [u8]),
    Resize(u16, u16),
    Echo(u64),
}

// The state that produced the rows can differ from the one that last
// changed the cursor, pen or modes. These numbers identify row revisions
// within one store; looking up a retired checkpoint is never necessary.
#[derive(Clone, Copy)]
struct RowOrigin {
    revision: u64,
    base: u64,
    /// The latest revision that erased the screen or changed the grid.
    cleared: u64,
    movement: Scroll,
}

struct Picture {
    grid: Arc<Checkpoint>,
    echo: u64,
    rows: RowOrigin,
}

type Pictures = BTreeMap<u64, Arc<Picture>>;

// What a drawing says about the rows it started from. Only the terminal
// interprets these commands: an erase is a conservative veto, and a scrolled
// region is a claim that the rows still have to confirm. The state has a
// fixed size and spans Draw boundaries.
#[derive(Default)]
struct Hints {
    sequence: Sequence,
    region: Region,
    erased: bool,
}

#[derive(Clone, Copy, Default)]
enum Sequence {
    #[default]
    Text,
    Escape,
    Control(Parameters),
    /// Skipped to its own end, however malformed, as the terminal does.
    Title {
        escaped: bool,
    },
}

#[derive(Clone, Copy, Default)]
struct Parameters {
    values: [u16; 2],
    index: usize,
    /// A question mark, or anything else that is not a plain number.
    mark: u8,
}

impl Parameters {
    fn push(&mut self, b: u8) {
        match (b, self.values.get_mut(self.index)) {
            (b'0'..=b'9', Some(value)) => {
                *value = value.saturating_mul(10).saturating_add((b - b'0').into());
            }
            (b';', Some(_)) => self.index += 1,
            _ => self.mark = b,
        }
    }
}

/// Progress through a single scroll of a region from the first row.
#[derive(Clone, Copy, Default)]
enum Region {
    #[default]
    Unset,
    Set(u16),
    /// The cursor is on the last row of the region.
    Scrolling {
        bottom: u16,
        count: u64,
    },
    Scrolled {
        bottom: u16,
        count: u64,
    },
    /// Any other use of a region. It cannot account for rows that left.
    Unclear,
}

impl Region {
    /// `command` is a line feed or the end of a control sequence with plain
    /// parameters, and zero for everything else.
    fn after(self, command: u8, values: [u16; 2]) -> Self {
        match (self, command, values) {
            // Drawing before and after the scroll.
            (Self::Unset | Self::Scrolled { .. }, b'r', [0 | 1, 0]) => self,
            (Self::Unset | Self::Scrolled { .. }, _, _) if command != b'r' => self,
            (Self::Unset, b'r', [0 | 1, bottom]) => Self::Set(bottom),
            (Self::Set(bottom), b'H', [row, _]) if row == bottom => {
                Self::Scrolling { bottom, count: 0 }
            }
            (Self::Scrolling { bottom, count }, b'\n', _) => Self::Scrolling {
                bottom,
                count: count + 1,
            },
            (Self::Scrolling { bottom, count }, b'r', [0 | 1, 0]) if count > 0 => {
                Self::Scrolled { bottom, count }
            }
            _ => Self::Unclear,
        }
    }
}

impl Hints {
    fn observe(&mut self, bytes: &[u8]) {
        for &b in bytes {
            if self.erased {
                return;
            }
            let sequence = std::mem::take(&mut self.sequence);
            let (command, values) = match (sequence, b) {
                (Sequence::Title { .. }, 0x07 | 0x18 | 0x1a)
                | (Sequence::Title { escaped: true }, b'\\') => continue,
                (Sequence::Title { .. }, _) => {
                    self.sequence = Sequence::Title { escaped: b == 0x1b };
                    continue;
                }
                (_, 0x1b) => {
                    self.sequence = Sequence::Escape;
                    continue;
                }
                (Sequence::Escape, b'[') => {
                    self.sequence = Sequence::Control(Parameters::default());
                    continue;
                }
                // Skip a title only while this scan is certain to be in step
                // with the terminal, or it could skip an erase.
                (Sequence::Escape, b']') if !matches!(self.region, Region::Unclear) => {
                    self.sequence = Sequence::Title { escaped: false };
                    (0, [0; 2])
                }
                (Sequence::Escape, b'c') | (Sequence::Control(_), b'J') => {
                    self.erased = true;
                    return;
                }
                (Sequence::Control(mut parameters), b' '..=b'?') => {
                    parameters.push(b);
                    self.sequence = Sequence::Control(parameters);
                    continue;
                }
                (Sequence::Control(Parameters { values, mark, .. }), b'@'..=b'~') => {
                    match (mark, b, values) {
                        // The cursor is hidden before it moves to the region.
                        (b'?', b'l', [25, 0]) => continue,
                        (0, ..) => (b, values),
                        _ => (0, values),
                    }
                }
                // Cancelled. What follows is text again.
                (Sequence::Escape | Sequence::Control(_), 0x18 | 0x1a) => {
                    self.region = Region::Unclear;
                    continue;
                }
                (Sequence::Escape | Sequence::Control(_), _) => {
                    // The peer draws without other escapes or controls inside
                    // a sequence. They can hide a region, so stop trusting
                    // this drawing, but keep looking for an erase.
                    self.region = Region::Unclear;
                    if !matches!(b, b' '..=b'~') {
                        self.sequence = sequence;
                    }
                    continue;
                }
                (Sequence::Text, b'\n') => (b, [0; 2]),
                (Sequence::Text, _) => (0, [0; 2]),
            };
            self.region = self.region.after(command, values);
        }
    }

    /// `moved` is how far the last row of the grid went up.
    fn movement(&self, moved: u64, rows: usize) -> Scroll {
        match self.region {
            Region::Unset => Scroll::Observed(moved),
            Region::Scrolled { bottom, count } => {
                let bottom = usize::from(bottom);
                // Nothing else may have moved the last row.
                let expected = if bottom == rows { count } else { 0 };
                if moved == expected {
                    Scroll::Region { count, bottom }
                } else {
                    Scroll::Observed(0)
                }
            }
            _ => Scroll::Observed(0),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Layout {
    pub cols: u16,
    pub rows: u16,
    /// Raised on every resize and reset, even when the grid returns to the
    /// same dimensions before the drawing arrives.
    pub epoch: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Title {
    pub revision: u64,
    pub text: Arc<str>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Gap {
    pub first: u64,
    pub last: u64,
}

struct Clipboard {
    id: u64,
    epoch: u64,
    wire: Vec<u8>,
    _charge: Charge,
}

#[derive(Default)]
struct Effects {
    bell: Option<u64>,
    clipboard: Option<Clipboard>,
}

impl Effects {
    fn ids(&self) -> [Option<u64>; 2] {
        [self.bell, self.clipboard.as_ref().map(|c| c.id)]
    }
}

/// An uncommitted reconstruction. The work allocation remains charged until
/// publication or cancellation. No native terminal crosses the thread boundary.
pub struct Reconstruction {
    _work: Charge,
    source: Arc<Picture>,
    grid: Arc<Checkpoint>,
    echo: u64,
    movement: Option<Scroll>,
    clipboard: Option<String>,
    missed: u64,
}

struct Accepted {
    number: u64,
    rows: RowOrigin,
    grid: Arc<Checkpoint>,
    layout: Layout,
}

struct Flight {
    token: Weak<()>,
    target: Option<Accepted>,
    ids: [Option<u64>; 2],
    gap: Option<Gap>,
}

/// A single-use, unforgeable delivery token. Dropping it rejects the drawing.
pub struct Paint {
    token: Arc<()>,
    bytes: Vec<u8>,
    layout: Option<Layout>,
    title: Option<Title>,
    missed: Option<Gap>,
    echo: Option<u64>,
    effects: Effects,
    _charge: Charge,
}

/// Consume inside the terminal owner's ordered turn. Store title (including
/// an empty title) and record any effect gap before confirming the turn.
pub struct Delivery {
    pub bytes: Vec<u8>,
    pub title: Option<Title>,
    pub missed: Option<Gap>,
    pub visibility: Option<u64>,
}

/// Returned only after the terminal owner has applied the complete batch.
pub struct Confirmation {
    token: Arc<()>,
    revision: Option<u64>,
}

impl Paint {
    /// The peer's echo report on the screen this reaches, even when nothing
    /// has to be drawn for it. None for a title or a gap alone.
    pub fn echo(&self) -> Option<u64> {
        self.echo
    }

    /// Consume in the terminal owner's turn, using its current visibility.
    /// A layout rejection or failed callback leaves no live confirmation.
    pub fn present(
        self,
        current: Layout,
        visibility: Option<u64>,
        apply: impl FnOnce(Delivery) -> Result<()>,
    ) -> Result<Option<Confirmation>> {
        if self.layout.is_some_and(|layout| layout != current) {
            return Ok(None);
        }
        let mut missed = self.missed;
        let mut bytes = self.bytes;
        if let Some(id) = self.effects.bell {
            if bytes.len() < WORK_LIMIT {
                bytes.push(7);
            } else {
                record(&mut missed, id);
            }
        }
        if let Some(clip) = self.effects.clipboard {
            if visibility == Some(clip.epoch) && bytes.len() + clip.wire.len() <= WORK_LIMIT {
                bytes.extend_from_slice(&clip.wire);
            } else {
                record(&mut missed, clip.id);
            }
        }
        let revision = self.title.as_ref().map(|title| title.revision);
        apply(Delivery {
            bytes,
            title: self.title,
            missed,
            visibility,
        })?;
        Ok(Some(Confirmation {
            token: self.token,
            revision,
        }))
    }
}

fn record(gap: &mut Option<Gap>, id: u64) {
    let gap = gap.get_or_insert(Gap {
        first: id,
        last: id,
    });
    gap.first = gap.first.min(id);
    gap.last = gap.last.max(id);
}

pub struct Surface {
    states: Pictures,
    latest: u64,
    accepted: Option<Accepted>,
    flight: Option<Flight>,
    title: Option<Title>,
    effects: Effects,
    sequence: u64,
    bells: u64,
    gap: Option<Gap>,
    charge: Charge,
}

impl Surface {
    /// State zero belongs to the peer. A locally requested size is not a
    /// change of the protocol grid until the corresponding delta arrives.
    pub fn new(budget: Budget, cols: u16, rows: u16) -> Result<Self> {
        let _work = budget.reserve(WORK_LIMIT)?;
        let mut working = Replica::new(cols, rows)?;
        let grid = Arc::new(working.freeze(None)?);
        let initial = Arc::new(Picture {
            grid,
            echo: 0,
            rows: RowOrigin {
                revision: 0,
                base: 0,
                cleared: 0,
                movement: Scroll::None,
            },
        });
        let states = BTreeMap::from([(0, initial)]);
        let charge = budget.reserve(retained(&states, None, None)?)?;
        Ok(Self {
            states,
            latest: 0,
            accepted: None,
            flight: None,
            title: None,
            effects: Effects::default(),
            sequence: 0,
            bells: 0,
            gap: None,
            charge,
        })
    }

    pub fn latest(&self) -> u64 {
        self.latest
    }
    pub fn echo(&self) -> u64 {
        self.states[&self.latest].echo
    }

    /// Success commits both the new state and the caller's retirement floor.
    /// A failed candidate leaves all previous checkpoints and deliveries valid.
    pub fn commit<'a>(
        &mut self,
        base: u64,
        number: u64,
        discard: u64,
        visibility: Option<u64>,
        operations: impl IntoIterator<Item = Operation<'a>>,
    ) -> Result<()> {
        if number <= base || discard > base || self.states.contains_key(&number) {
            return Err(Error::Stale);
        }
        let candidate = self.reconstruct(base, operations)?;
        self.install(base, number, discard, visibility, candidate)
    }

    pub fn reconstruct<'a>(
        &self,
        base: u64,
        operations: impl IntoIterator<Item = Operation<'a>>,
    ) -> Result<Reconstruction> {
        let source = self.states.get(&base).ok_or(Error::Stale)?;
        // Keep a full work slot charged through the atomic resident
        // adjustment, even for metadata-only commits. Once this turn
        // returns, at least one slot can be reused for painting or work.
        let work = self.charge.budget.reserve(WORK_LIMIT)?;
        let mut echo = source.echo;
        let mut clipboard = None;
        let mut resized = false;
        let mut hints = Hints::default();
        let mut worker = None;
        let mut shift = 0;
        for operation in operations {
            if let Operation::Echo(value) = operation {
                if value < echo {
                    return Err(Error::Stale);
                }
                echo = value;
                continue;
            }
            if worker.is_none() {
                let replica = source.grid.restore()?;
                shift = replica.shift();
                worker = Some(replica);
            }
            let t = worker.as_mut().unwrap();
            match operation {
                Operation::Draw(bytes) => {
                    hints.observe(bytes);
                    if let Some(value) = t.draw(bytes)? {
                        clipboard = Some(value);
                    }
                }
                Operation::Resize(cols, rows) => {
                    t.rebuild(cols, rows)?;
                    resized = true;
                }
                Operation::Echo(_) => unreachable!(),
            }
        }
        let (grid, movement) = if let Some(t) = &mut worker {
            // The decoded text is still live until publication. Charge its
            // allocation before sizing either snapshot bytes or grid rows.
            let held = clipboard.as_ref().map_or(0, String::capacity);
            let limit = WORK_LIMIT.checked_sub(held).ok_or(Error::Limit)?;
            let grid = Arc::new(t.freeze_with_limit(Some(&source.grid), limit)?);
            let movement = if resized || hints.erased {
                Scroll::None
            } else {
                hints.movement(t.shift().saturating_sub(shift), grid.rows().len())
            };
            let changed =
                !matches!(movement, Scroll::Observed(0)) || grid.rows() != source.grid.rows();
            (grid, changed.then_some(movement))
        } else {
            (source.grid.clone(), None)
        };
        let missed = worker.as_mut().map_or(0, |t| std::mem::take(&mut t.missed));
        Ok(Reconstruction {
            _work: work,
            source: source.clone(),
            grid,
            echo,
            movement,
            clipboard,
            missed,
        })
    }

    pub fn install(
        &mut self,
        base: u64,
        number: u64,
        discard: u64,
        visibility: Option<u64>,
        candidate: Reconstruction,
    ) -> Result<()> {
        let Reconstruction {
            _work,
            source,
            grid,
            echo,
            movement,
            clipboard,
            missed,
        } = candidate;
        if number <= base
            || discard > base
            || self.states.contains_key(&number)
            || !self
                .states
                .get(&base)
                .is_some_and(|old| Arc::ptr_eq(old, &source))
        {
            return Err(Error::Stale);
        }
        if self.states.range(discard..).count() >= 128 {
            return Err(Error::Limit);
        }
        let rows = movement.map_or(source.rows, |movement| RowOrigin {
            revision: number,
            base: source.rows.revision,
            cleared: if matches!(movement, Scroll::None) {
                number
            } else {
                source.rows.cleared
            },
            movement,
        });
        let mut next = self.states.clone();
        next.retain(|&n, _| n >= discard);
        next.insert(
            number,
            Arc::new(Picture {
                grid: grid.clone(),
                rows,
                echo,
            }),
        );
        let usage = retained(&next, self.accepted.as_ref(), self.flight.as_ref())?;
        // Grow while the work slot still exists. Do not return credit
        // for discarded checkpoints until the old map has been dropped.
        if usage > self.charge.amount {
            self.charge.adjust(usage)?;
        }
        if number > self.latest {
            if missed > 0 {
                self.miss(self.sequence + 1);
                self.sequence += missed;
                self.miss(self.sequence);
            }
            self.publish(number, &grid, visibility, clipboard);
            self.latest = number;
        }
        self.states = next;
        if usage < self.charge.amount {
            self.charge.shrink(usage);
        }
        Ok(())
    }

    fn miss(&mut self, id: u64) {
        record(&mut self.gap, id);
    }

    fn publish(
        &mut self,
        number: u64,
        grid: &Checkpoint,
        visibility: Option<u64>,
        clipboard: Option<String>,
    ) {
        let previous = self.states[&self.latest].grid.signals().clone();
        let signals = grid.signals();
        if previous.title != signals.title {
            self.title = Some(Title {
                revision: number,
                text: signals.title.clone().unwrap_or_default(),
            });
        }
        for id in std::mem::take(&mut self.effects)
            .ids()
            .into_iter()
            .flatten()
        {
            self.miss(id);
        }
        if signals.bells > self.bells {
            self.bells = signals.bells;
            self.sequence += 1;
            self.effects.bell = Some(self.sequence);
        }
        if signals.clipboard.is_some()
            && signals.clipboard != previous.clipboard
            && let Some(value) = clipboard
        {
            self.sequence += 1;
            let len = value.len().div_ceil(3) * 4;
            if let Some(epoch) = visibility
                && len + 5 <= MAX_CLIPBOARD
                && let Ok(charge) = self.charge.budget.reserve(len + 8)
            {
                let mut wire = vec![0; len + 8];
                wire[..7].copy_from_slice(b"\x1b]52;c;");
                Base64::encode(value.as_bytes(), &mut wire[7..7 + len])
                    .expect("exact encoded length");
                wire[len + 7] = 7;
                self.effects.clipboard = Some(Clipboard {
                    id: self.sequence,
                    epoch,
                    wire,
                    _charge: charge,
                });
            } else {
                self.miss(self.sequence);
            }
        }
    }

    fn reject(&mut self, flight: Flight) {
        if let Some(gap) = flight.gap {
            self.miss(gap.first);
            self.miss(gap.last);
        }
        for id in flight.ids.into_iter().flatten() {
            self.miss(id);
        }
        self.accepted = None;
    }

    /// Whether the terminal has the screen of the latest state already, which
    /// makes the next paint a matter of no time. Only a state without any
    /// output shares the screen of the one before it.
    pub fn settled(&self, layout: Layout) -> bool {
        let latest = &self.states[&self.latest];
        let shown = |a: &Accepted| a.layout == layout && Arc::ptr_eq(&a.grid, &latest.grid);
        self.accepted.as_ref().is_some_and(shown)
    }

    /// At most one live offer. A declined or abandoned offer forces a full
    /// repaint and never transfers its transient effects to the next batch.
    pub fn prepare(&mut self, layout: Layout, final_screen: bool) -> Result<Option<Paint>> {
        if let Some(flight) = self.flight.take() {
            if flight.token.strong_count() != 0 {
                self.flight = Some(flight);
                return Err(Error::FrameBusy);
            }
            self.reject(flight);
        }
        if self.accepted.as_ref().is_some_and(|a| a.layout != layout) {
            self.accepted = None;
        }
        let picture = &self.states[&self.latest];
        let grid = &picture.grid;
        let matches = (grid.size().cols, grid.size().rows) == (layout.cols, layout.rows);
        let redraw = (matches || final_screen)
            && self
                .accepted
                .as_ref()
                .is_none_or(|a| a.number != self.latest);
        if !redraw && self.title.is_none() && self.gap.is_none() && !final_screen {
            return Ok(None);
        }
        let mut charge = self.charge.budget.reserve(WORK_LIMIT)?;
        let mut bytes = Vec::new();
        let mut target = None;
        let mut effects = Effects::default();
        if redraw {
            let before = self.accepted.as_ref();
            let rows = picture.rows;
            let scroll = match before.map(|a| a.rows) {
                None => Scroll::None,
                Some(old) if old.revision == rows.revision => Scroll::None,
                Some(old) if old.revision == rows.base => rows.movement,
                // No overlap is evidence across an erase or a new grid.
                Some(old) if old.cleared != rows.cleared => Scroll::None,
                Some(_) => Scroll::Infer,
            };
            let room = usize::from(self.effects.bell.is_some())
                + self
                    .effects
                    .clipboard
                    .as_ref()
                    .map_or(0, |clip| clip.wire.len());
            bytes = grid.paint_with_room(
                before.map(|a| a.grid.as_ref()),
                scroll,
                layout.cols,
                layout.rows,
                room,
            )?;
            target = Some(Accepted {
                number: self.latest,
                rows,
                grid: grid.clone(),
                layout,
            });
        }
        // Reserve before removing effects from the queue. A failed
        // allocation must leave the offer eligible for a later attempt.
        charge.adjust(bytes.capacity())?;
        if redraw {
            effects = std::mem::take(&mut self.effects);
        }
        let token = Arc::new(());
        let layout = target.as_ref().map(|target| target.layout);
        let echo = target.as_ref().map(|_| picture.echo);
        let missed = self.gap.take();
        self.flight = Some(Flight {
            gap: missed,
            token: Arc::downgrade(&token),
            target,
            ids: effects.ids(),
        });
        Ok(Some(Paint {
            layout,
            missed,
            echo,
            title: self.title.clone(),
            token,
            bytes,
            effects,
            _charge: charge,
        }))
    }

    /// Check the exact owner, layout and original visibility synchronously.
    /// A successful callback means the bytes reached the terminal and the
    /// latest title was stored, independent of whether a view is attached.
    pub fn deliver(
        &mut self,
        paint: Paint,
        current: Layout,
        visibility: Option<u64>,
        apply: impl FnOnce(Delivery) -> Result<()>,
    ) -> Result<bool> {
        self.check(&paint.token)?;
        let mut paint = paint;
        paint.title = self.title.clone();
        if let Some(gap) = self.gap.take() {
            record(&mut paint.missed, gap.first);
            record(&mut paint.missed, gap.last);
            self.flight.as_mut().unwrap().gap = paint.missed;
        }
        let Some(receipt) = paint.present(current, visibility, apply)? else {
            return Ok(false);
        };
        self.confirm(receipt)?;
        Ok(true)
    }

    fn check(&self, token: &Arc<()>) -> Result<()> {
        let flight = self.flight.as_ref().ok_or(Error::Stale)?;
        if !flight.token.ptr_eq(&Arc::downgrade(token)) {
            return Err(Error::Stale);
        }
        Ok(())
    }

    pub fn confirm(&mut self, receipt: Confirmation) -> Result<()> {
        self.check(&receipt.token)?;
        let flight = self.flight.take().unwrap();
        if flight.target.is_some() {
            self.accepted = flight.target;
        }
        if self.title.as_ref().map(|t| t.revision) == receipt.revision {
            self.title = None;
        }
        self.charge
            .adjust(retained(&self.states, self.accepted.as_ref(), None)?)
    }
}

// Account each immutable allocation once even when both the view and
// several protocol states reference it.
fn retained(
    states: &Pictures,
    accepted: Option<&Accepted>,
    flight: Option<&Flight>,
) -> Result<usize> {
    let mut grids = HashSet::new();
    let mut rows = HashSet::new();
    // Include the strong and weak reference counters for each allocation.
    const COUNTERS: usize = 2 * size_of::<usize>();
    let mut sum = states.len()
        * (COUNTERS + size_of::<Picture>() + size_of::<u64>() + size_of::<Arc<Picture>>());
    for grid in states
        .values()
        .map(|p| &p.grid)
        .chain(accepted.map(|a| &a.grid))
        .chain(flight.and_then(|f| f.target.as_ref()).map(|a| &a.grid))
    {
        if !grids.insert(Arc::as_ptr(grid)) {
            continue;
        }
        sum += COUNTERS + grid.private_bytes();
        for row in grid.rows() {
            if rows.insert(Arc::as_ptr(row)) {
                #[cfg(test)]
                assert_eq!(row.bytes as usize, super::row_bytes(row));
                sum += COUNTERS + row.bytes as usize;
            }
        }
        if sum > SESSION_LIMIT {
            return Err(Error::Limit);
        }
    }
    Ok(sum)
}

#[cfg(test)]
mod tests {
    use super::{Operation::*, *};
    use crate::{
        Size, Terminal,
        engine::{EngineEffect, Mutation},
    };

    const GRID: Layout = Layout {
        cols: 8,
        rows: 4,
        epoch: 1,
    };
    fn term() -> Terminal {
        term_with(4)
    }
    fn term_with(rows: u16) -> Terminal {
        let mut t = Terminal::new(
            Size {
                cols: 8,
                rows,
                cell_width: 1,
                cell_height: 1,
            },
            32,
        )
        .unwrap();
        t.apply_mutation("test".into(), Mutation::PrimaryOnly(true))
            .unwrap();
        t
    }
    fn submit(t: &mut Terminal, d: Delivery) -> Vec<EngineEffect> {
        t.apply_mutation(
            "test".into(),
            Mutation::Feed {
                bytes: d.bytes,
                visible: d.visibility.is_some(),
                visibility_epoch: d.visibility.unwrap_or(0) as i64,
            },
        )
        .unwrap()
        .events
        .into_iter()
        .map(|e| e.effect)
        .collect()
    }

    #[test]
    fn branch_uses_the_named_base_and_paints_from_last_receipt() {
        let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
        let mut t = term();
        s.commit(0, 5, 0, None, [Draw(b"one\r\ntwo\r\nthree\r\nfour")])
            .unwrap();
        s.commit(5, 7, 0, None, [Draw(b"\x1b[1;1HONE")]).unwrap();
        let a = s.prepare(GRID, false).unwrap().unwrap();
        assert!(matches!(s.prepare(GRID, false), Err(Error::FrameBusy)));
        s.commit(5, 9, 5, None, [Draw(b"\r\nfive"), Echo(3)])
            .unwrap();
        s.commit(7, 8, 5, None, [Draw(b"stale\x07")]).unwrap();
        assert_eq!((s.latest(), s.echo()), (9, 3));
        assert_eq!(s.commit(0, 10, 0, None, []), Err(Error::Stale));
        s.deliver(a, GRID, None, |d| {
            submit(&mut t, d);
            Ok(())
        })
        .unwrap();
        let b = s.prepare(GRID, false).unwrap().unwrap();
        s.deliver(b, GRID, None, |d| {
            assert!(!submit(&mut t, d).contains(&EngineEffect::Bell));
            Ok(())
        })
        .unwrap();
        let f = t.read_rows(t.version(), -1, 5).unwrap();
        let text: Vec<String> = f
            .rows
            .iter()
            .map(|r| r.cells.iter().map(|c| c.text.as_str()).collect())
            .collect();
        assert_eq!(text, ["ONE", "two", "three", "four", "five"]);
        assert_eq!(f.history, 1);
        assert!(s.prepare(GRID, false).unwrap().is_none());
        let before = s.states[&9].grid.clone();
        assert!(s.commit(9, 10, 9, None, [Draw(b"\x1b[")]).is_err());
        assert_eq!(s.latest(), 9);
        s.commit(9, 10, 9, None, [Draw(b"!")]).unwrap();
        assert!(Arc::ptr_eq(
            &before.rows()[0],
            &s.states[&10].grid.rows()[0]
        ));
    }

    #[test]
    fn a_paint_names_the_echo_report_of_the_screen_it_reaches() {
        let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
        let wide = Layout { cols: 9, ..GRID };
        for (number, layout, operations, expected) in [
            (1, GRID, vec![Draw(b"a"), Echo(4)], (Some(4), false)),
            // Nothing to draw, yet another screen.
            (2, GRID, vec![Echo(7)], (Some(7), true)),
            // Only a title until the screen has the grid that is asked for.
            (3, wide, vec![Draw(b"\x1b]2;A\x07"), Echo(9)], (None, true)),
            (4, wide, vec![Resize(9, 4)], (Some(9), false)),
        ] {
            s.commit(number - 1, number, 0, None, operations).unwrap();
            let paint = s.prepare(layout, false).unwrap().unwrap();
            assert_eq!((paint.echo(), paint.bytes.is_empty()), expected);
            assert!(s.deliver(paint, layout, None, |_| Ok(())).unwrap());
        }
    }

    #[test]
    fn only_a_state_without_any_output_leaves_the_screen_settled() {
        let mut surface = Surface::new(Default::default(), 8, 4).unwrap();
        let mut terminal = term();
        let mut n = 0;
        let mut show = |surface: &mut Surface, operations: Vec<Operation>, settled| {
            surface.commit(n, n + 1, n, Some(1), operations).unwrap();
            n += 1;
            assert_eq!(surface.settled(GRID), settled, "{n}");
            // Whoever shows the screen in another size has none of it.
            assert!(!surface.settled(Layout { epoch: 2, ..GRID }));
            let paint = surface.prepare(GRID, false).unwrap().unwrap();
            assert!(!settled || paint.bytes.is_empty() && paint.missed.is_none());
            let echo = paint.echo();
            let apply = |d| {
                submit(&mut terminal, d);
                Ok(())
            };
            assert!(surface.deliver(paint, GRID, Some(1), apply).unwrap());
            echo
        };
        show(&mut surface, vec![Draw(b"text")], false);
        for output in [
            &b"\x1b]2;title\x07"[..],
            b"\x1b[2;2H",
            b"\x1b[?25l",
            b"\x1b[?2004h",
            b"\x1b[1m",
            b"\x07",
            b"\x1b]52;c;eA==\x07",
            b"\r\n\r\n\r\n\r\n",
            // Even when all is as it was in the end.
            b"x\x08 \x08",
            b"",
        ] {
            show(&mut surface, vec![Draw(output)], false);
            assert_eq!(show(&mut surface, vec![], true), Some(0));
        }
        assert_eq!(show(&mut surface, vec![Echo(7)], true), Some(7));
        assert_eq!(show(&mut surface, vec![], true), Some(7));
    }

    #[test]
    fn title_survives_rejection_and_clipboard_never_changes_epoch() {
        let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
        let mut t = term();
        s.commit(
            0,
            1,
            0,
            Some(1),
            [Draw(b"text\x07\x1b]2;A\x07\x1b]52;c;YQ==\x07")],
        )
        .unwrap();
        let a = s.prepare(GRID, false).unwrap().unwrap();
        s.deliver(a, GRID, Some(3), |d| {
            assert_eq!(d.title.as_ref().unwrap().text.as_ref(), "A");
            assert!(d.missed.is_some());
            let events = submit(&mut t, d);
            assert_eq!(
                events
                    .iter()
                    .filter(|e| matches!(e, EngineEffect::Bell))
                    .count(),
                1
            );
            assert!(
                !events
                    .iter()
                    .any(|e| matches!(e, EngineEffect::Clipboard { .. }))
            );
            Ok(())
        })
        .unwrap();
        assert_eq!(
            t.read_rows(t.version(), 0, 1).unwrap().rows[0].cells[0].text,
            "t"
        );
        s.commit(1, 2, 0, Some(3), [Draw(b"\x1b]2;B\x07\x1b]52;c;Yg==\x07")])
            .unwrap();
        let rejected = s.prepare(GRID, false).unwrap().unwrap();
        let next = Layout { epoch: 3, ..GRID };
        assert!(!s.deliver(rejected, next, Some(3), |_| panic!()).unwrap());
        s.commit(2, 3, 0, Some(3), [Echo(1)]).unwrap();
        let offer = s.prepare(next, false).unwrap().unwrap();
        s.deliver(offer, next, Some(3), |d| {
            assert_eq!(
                d.title,
                Some(Title {
                    revision: 2,
                    text: "B".into()
                })
            );
            assert!(d.missed.is_some());
            assert!(
                !submit(&mut t, d)
                    .iter()
                    .any(|e| matches!(e, EngineEffect::Clipboard { .. } | EngineEffect::Bell))
            );
            Ok(())
        })
        .unwrap();
        s.commit(3, 4, 0, Some(3), [Draw(b"\x1b]2;C\x07")]).unwrap();
        let old = s.prepare(next, false).unwrap().unwrap();
        s.commit(4, 5, 0, Some(3), [Draw(b"\x1b]2;\x07\x1b]52;c;Yw==\x07")])
            .unwrap();
        s.deliver(old, next, Some(3), |d| {
            assert_eq!(
                d.title,
                Some(Title {
                    revision: 5,
                    text: "".into()
                })
            );
            Ok(())
        })
        .unwrap();
        let final_offer = s.prepare(next, false).unwrap().unwrap();
        s.deliver(final_offer, next, Some(3), |d| {
            assert!(d.title.is_none());
            let events = submit(&mut t, d);
            let copies = events.iter().filter(|e| {
                matches!(e, EngineEffect::Clipboard { text, visibility_epoch: 3, .. } if text == "c")
            });
            assert_eq!(copies.count(), 1);
            Ok(())
        }).unwrap();
    }

    #[test]
    fn grid_zero_and_inflight_storage_are_independent_of_layout_and_owner() {
        let budget = Budget::default();
        let mut s = Surface::new(budget.clone(), 80, 24).unwrap();
        let actual = Layout {
            cols: 80,
            rows: 24,
            epoch: 2,
        };
        let startup = Layout {
            cols: 100,
            rows: 30,
            epoch: 1,
        };
        s.commit(0, 1, 0, None, [Draw(b"initial")]).unwrap();
        assert!(s.prepare(startup, false).unwrap().is_none());
        s.commit(1, 2, 1, None, [Draw(b" screen")]).unwrap();
        let abandoned = s.prepare(actual, false).unwrap().unwrap();
        s.commit(2, 3, 2, None, [Resize(80, 40), Draw(b"changed")])
            .unwrap();
        drop(abandoned);
        assert!(s.prepare(actual, false).unwrap().is_none());
        s.commit(3, 4, 3, None, [Resize(80, 24), Draw(b"final")])
            .unwrap();
        s.commit(4, 5, 4, None, [Draw(b" row")]).unwrap();
        let repaint = s.prepare(actual, false).unwrap().unwrap();
        let mut other = Surface::new(budget.clone(), 80, 24).unwrap();
        let foreign = other.prepare(actual, false).unwrap().unwrap();
        assert_eq!(
            s.deliver(foreign, actual, None, |_| panic!()),
            Err(Error::Stale)
        );
        s.deliver(repaint, actual, None, |d| {
            assert!(d.bytes.windows(9).any(|w| w == b"final row"));
            Ok(())
        })
        .unwrap();
        drop(other);
        let reserved = budget.reserve(GLOBAL_LIMIT - budget.used()).unwrap();
        assert_eq!(s.commit(5, 6, 5, None, [Draw(b"!")]), Err(Error::Limit));
        assert_eq!(s.latest(), 5);
        drop(reserved);
        s.commit(5, 6, 5, None, [Draw(b"!")]).unwrap();
        drop(s);
        assert_eq!(budget.used(), 0);
    }

    fn paint(s: &mut Surface, t: &mut Terminal, rows: u16) {
        let layout = Layout { rows, ..GRID };
        let paint = s.prepare(layout, false).unwrap().unwrap();
        s.deliver(paint, layout, None, |d| {
            submit(t, d);
            Ok(())
        })
        .unwrap();
        let shown = t.read_rows(t.version(), 0, rows.into()).unwrap().rows;
        for (y, (shown, row)) in shown
            .iter()
            .zip(s.states[&s.latest].grid.rows())
            .enumerate()
        {
            assert_eq!(shown, row.as_ref(), "row {y}");
        }
    }

    #[test]
    fn rows_leaving_a_partial_region_keep_every_cell_and_wrap() {
        let mut s = Surface::new(Budget::default(), 8, 8).unwrap();
        let mut t = term_with(8);
        // One wide glyph wraps out of the rows that leave, another across
        // the end of the region.
        let first = "\x1b[41mabcdefg界\x1b[0m\r\nthree\r\nfour\r\n1234567界\x1b[8;1Hold";
        s.commit(0, 1, 0, None, [Draw(first.as_bytes())]).unwrap();
        paint(&mut s, &mut t, 8);
        let before = s.states[&1].grid.clone();
        let next =
            "\x1b[0m\x1b[1;5r\x1b[?25l\x1b[5;1H\n\n\x1b[r\x1b[4;1Hnew\r\nrows\x1b[8;1Hchanged";
        s.commit(1, 2, 1, None, next.as_bytes().chunks(1).map(Draw))
            .unwrap();
        paint(&mut s, &mut t, 8);
        assert_eq!(t.history(), Ok(2));
        let past = t.read_rows(t.version(), -2, 2).unwrap().rows;
        assert_eq!(past[0], *before.rows()[0]);
        assert_eq!(past[1], *before.rows()[1]);
        assert!(past[0].wrapped && !past[1].wrapped);
    }

    // Each letter is a whole row and a dot is a blank one.
    fn letters(rows: &[crate::Row]) -> String {
        rows.iter()
            .map(|r| match r.cells[0].text.as_str() {
                "" => ".",
                text => text,
            })
            .collect()
    }
    fn place(rows: &str) -> String {
        let row = |(y, c): (usize, char)| format!("\x1b[{};1H{}", y + 1, c).replace('.', "\x1b[K");
        rows.chars().enumerate().map(row).collect()
    }

    fn screen(t: &mut Terminal, rows: u16) -> String {
        let history = t.history().unwrap();
        let rows = history + usize::from(rows);
        letters(
            &t.read_rows(t.version(), -(history as i32), rows)
                .unwrap()
                .rows,
        )
    }

    #[test]
    fn history_takes_only_rows_that_a_scroll_accounts_for() {
        // What the drawing did to the displayed screen decides.
        let own = [
            ("full height", "ABCD", "\x1b[4;1H\nE", "BCDE", "A"),
            (
                "full region",
                "ABCD",
                "\x1b[1;4r\x1b[4;1H\n\x1b[r\x1b[4;1HE",
                "BCDE",
                "A",
            ),
            (
                "not the longest overlap",
                "ABUBXS",
                "\x1b[1;2r\x1b[2;1H\n\x1b[r\x1b[2;1HX",
                "BXUBXS",
                "A",
            ),
            (
                "never scrolled",
                "ABCD",
                "\x1b[1;3r\x1b[r\x1b[1;1HB\x1b[2;1HC\x1b[3;1HX",
                "BCXD",
                "",
            ),
            (
                "two regions",
                "ABCD",
                "\x1b[1;3r\x1b[2;3r\x1b[3;1H\n\x1b[r\x1b[1;1HB\x1b[2;1HC\x1b[3;1HX",
                "BCXD",
                "",
            ),
            (
                "not from the top",
                "AABC",
                "\x1b[2;4r\x1b[4;1H\n\x1b[r\x1b[4;1HD",
                "ABCD",
                "",
            ),
            (
                "two scrolls",
                "AAAS",
                "\x1b[1;3r\x1b[3;1H\n\x1b[r\x1b[1;3r\x1b[3;1H\n\x1b[r\x1b[2;1HA\x1b[3;1HB",
                "AABS",
                "",
            ),
            (
                "then full height",
                "AAAAB",
                "\x1b[1;4r\x1b[4;1H\n\x1b[r\x1b[4;1HA\x1b[5;1H\n",
                "AAAB.",
                "",
            ),
            (
                "overwritten",
                "ABCD",
                "\x1b[1;3r\x1b[3;1H\n\x1b[r\x1b[1;1HX",
                "XC.D",
                "",
            ),
            (
                "same screen",
                "AAAB",
                "\x1b[1;3r\x1b[3;1H\n\x1b[r\x1b[3;1HA",
                "AAAB",
                "",
            ),
            (
                "blank rows",
                "A..B",
                "\x1b[1;3r\x1b[3;1H\n\x1b[r\x1b[3;1HX",
                "..XB",
                "",
            ),
            ("equal rows", "AAAA", "\x1b[4;1H\nB", "AAAB", "A"),
            (
                "after a title",
                "ABCD",
                "\x1b]2;title\x07\x1b[1;3r\x1b[3;1H\n\x1b[r\x1b[3;1HX",
                "BCXD",
                "A",
            ),
            (
                "only in a broken title",
                "ABCD",
                "\x1b]2;\x1b[1;3r\x1b[3;1H\n\x1b[r\x07\x1b[1;1HB\x1b[2;1HC\x1b[3;1HX",
                "BCXD",
                "",
            ),
            (
                "control in a sequence",
                "AABC",
                "\x1b[2;4\x7fr\x1b[4;1H\n\x1b[r\x1b[4;1HD",
                "ABCD",
                "",
            ),
            (
                "sequence from another string",
                "AABC",
                "\x1b_\u{9b}2;4r\x1b[4;1H\n\x1b[r\x1b[4;1HD",
                "ABCD",
                "",
            ),
        ]
        .map(|(name, old, drawing, next, past)| (name, old, 1, drawing.into(), next, past));
        // An older base leaves only the two screens to compare.
        let inferred = [
            ("most rows stay", "ABCDEF", "BCDEXY", "A"),
            ("single short overlap", "ABCDEF", "EFXYZW", "ABCD"),
            ("blank rows do not compete", "AB.CD.E", ".EXYZWV", "AB.CD"),
            ("several scrolls at once", "XYZYZS", "YZYZQS", "X"),
            ("equal overlaps", "ABCBCD", "BCXYZW", ""),
            ("half the rows stay", "PXPQ", "PQRS", "PX"),
            ("as long in place", "A.A.CD", "A.XYZW", ""),
            ("short, first row stays", "AXCDABE", "ABEFGHI", ""),
            ("short, another candidate", "PQERSTEF", "EFXYZWVU", ""),
            ("only blank rows", "A..B", "..XY", ""),
            ("two rows change in place", "AMNB", "BMNA", ""),
            ("one row changes in place", "AABB", "ABBB", ""),
        ]
        .map(|(name, old, next, past)| (name, old, 0, place(next), next, past));
        let next = "BCDEXY";
        let text = format!("\x1b[2\x18J{}", place(next));
        let cancelled = [("cancelled erase", "ABCDEF", 0, text, next, "A")];
        let all = own.into_iter().chain(inferred).chain(cancelled);
        for (name, old, base, drawing, next, past) in all {
            let rows = old.len() as u16;
            let mut s = Surface::new(Budget::default(), 8, rows).unwrap();
            let mut t = term_with(rows);
            s.commit(0, 1, 0, None, [Draw(place(old).as_bytes())])
                .unwrap();
            paint(&mut s, &mut t, rows);
            s.commit(base, 2, 0, None, [Draw(drawing.as_bytes())])
                .unwrap();
            paint(&mut s, &mut t, rows);
            assert_eq!(screen(&mut t, rows), format!("{past}{next}"), "{name}");
        }
    }

    #[test]
    fn a_region_that_never_scrolled_leaves_later_updates_on_the_same_base() {
        let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
        let mut t = term();
        s.commit(0, 1, 0, None, [Draw(place("ABCD").as_bytes())])
            .unwrap();
        paint(&mut s, &mut t, 4);
        // Neither update scrolls, and the first is never displayed.
        s.commit(1, 2, 0, None, [Draw(b"\x1b[1;3r\x1b[3;1H\x1b[r")])
            .unwrap();
        s.commit(2, 3, 0, None, [Draw(place("BCX").as_bytes())])
            .unwrap();
        paint(&mut s, &mut t, 4);
        assert_eq!(screen(&mut t, 4), "BCXD");
    }

    #[test]
    fn an_erase_or_new_grid_ends_inference_until_it_is_displayed() {
        let redraw = place("CXYZ");
        for clear in [
            vec![Draw(b"\x1b[2J"), Draw(redraw.as_bytes())],
            // The terminal leaves the escape, so this is no title.
            vec![Draw(b"\x1b\x18]\x1b[2J"), Draw(redraw.as_bytes())],
            vec![Draw(b"\x1b\x80]\x1b[2J"), Draw(redraw.as_bytes())],
            vec![Resize(8, 6), Resize(8, 4), Draw(redraw.as_bytes())],
        ] {
            let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
            let mut t = term();
            s.commit(0, 1, 0, None, [Draw(place("ABCD").as_bytes())])
                .unwrap();
            paint(&mut s, &mut t, 4);
            // The clearing screen is never displayed, only a later one.
            s.commit(1, 2, 0, None, clear).unwrap();
            s.commit(2, 3, 0, None, [Draw(b"\x1b[4;1HW")]).unwrap();
            paint(&mut s, &mut t, 4);
            assert_eq!(screen(&mut t, 4), "CXYW");
            s.commit(2, 4, 0, None, [Draw(place("XYWV").as_bytes())])
                .unwrap();
            paint(&mut s, &mut t, 4);
            assert_eq!(screen(&mut t, 4), "CXYWV");
        }
    }

    #[test]
    fn echo_and_retirement_do_not_make_an_erase_look_like_scroll() {
        for (alias, erase, hide) in [
            (true, true, false),
            (false, true, false),
            (true, false, false),
            (true, true, true),
            (true, false, true),
        ] {
            let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
            let mut t = term();
            s.commit(0, 1, 0, None, [Draw(b"A\r\nB\r\nC\r\nD")])
                .unwrap();
            let paint = s.prepare(GRID, false).unwrap().unwrap();
            s.deliver(paint, GRID, None, |d| {
                submit(&mut t, d);
                Ok(())
            })
            .unwrap();
            if alias {
                s.commit(1, 2, 1, None, [Echo(1)]).unwrap();
            } else {
                s.commit(0, 2, 0, None, [Draw(b"branch")]).unwrap();
            }
            // The alias case without ED isolates identity from the erase veto.
            let start = if erase {
                b"\x1b[H\x1b[2".as_slice()
            } else {
                b"\x1b[H".as_slice()
            };
            let end = if erase {
                b"J".as_slice()
            } else {
                b"".as_slice()
            };
            s.commit(
                2,
                3,
                2,
                None,
                [
                    Draw(start),
                    Draw(end),
                    Draw(b"\x1b[1;1HB\x1b[2;1HC\x1b[3;1HD\x1b[4;1HE"),
                ],
            )
            .unwrap();
            // Coalescing a cursor-only update must not turn a redraw into a scroll.
            if hide {
                s.commit(3, 4, 3, None, [Draw(b"\x1b[?25l")]).unwrap();
            }
            let paint = s.prepare(GRID, false).unwrap().unwrap();
            s.deliver(paint, GRID, None, |d| {
                submit(&mut t, d);
                Ok(())
            })
            .unwrap();
            assert_eq!(t.read_rows(t.version(), 0, 1).unwrap().visible, !hide);
            assert_eq!(t.history(), Ok(0));
            assert_eq!(
                t.read_rows(t.version(), 0, 1).unwrap().rows[0].cells[0].text,
                "B"
            );
            if hide {
                // A later mode change must preserve a real scroll as well.
                s.commit(4, 5, 4, None, [Draw(b"\r\nF")]).unwrap();
                s.commit(5, 6, 5, None, [Draw(b"\x1b[?25;2004h\x1b[31m")])
                    .unwrap();
                let paint = s.prepare(GRID, false).unwrap().unwrap();
                s.deliver(paint, GRID, None, |d| {
                    submit(&mut t, d);
                    Ok(())
                })
                .unwrap();
                assert_eq!(t.history(), Ok(1));
                let f = t.read_rows(t.version(), -1, 1).unwrap();
                assert_eq!(f.rows[0].cells[0].text, "B");
                assert!(f.visible && f.modes.paste);
                assert_eq!(super::super::Controls::read(&mut t).unwrap().pen.fg, 1);
            }
        }
    }

    #[test]
    fn shared_budget_never_admits_a_grid_at_the_expense_of_all_delivery() {
        let budget = Budget::default();
        let mut screens: Vec<_> = (0..10)
            .map(|_| Surface::new(budget.clone(), 300, 300).unwrap())
            .collect();
        let layout = Layout {
            cols: 300,
            rows: 300,
            epoch: 1,
        };
        let before = budget.used();
        let resize = [Resize(310, 300), Draw(b"\x1b[2Jnew")];
        assert_eq!(screens[0].commit(0, 1, 0, None, resize), Err(Error::Limit));
        assert_eq!(screens[0].latest(), 0);
        assert_eq!(budget.used(), before);
        for s in &mut screens {
            let p = s.prepare(layout, false).unwrap().unwrap();
            s.deliver(p, layout, None, |_| Ok(())).unwrap();
        }
        screens.pop();
        screens[0]
            .commit(0, 1, 0, None, [Resize(310, 300), Draw(b"\x1b[2Jnew")])
            .unwrap();
        let resized = Layout {
            cols: 310,
            ..layout
        };
        let p = screens[0].prepare(resized, false).unwrap().unwrap();
        screens[0].deliver(p, resized, None, |_| Ok(())).unwrap();
        drop(screens);
        assert_eq!(budget.used(), 0);
    }

    #[test]
    fn shared_limit_preserves_one_delivery_slot_and_retryable_effects() {
        let budget = Budget::default();
        let mut a = Surface::new(budget.clone(), 8, 4).unwrap();
        let mut b = Surface::new(budget.clone(), 8, 4).unwrap();
        a.commit(0, 1, 0, Some(7), [Draw(b"\x1b]52;c;YQ==\x07a")])
            .unwrap();
        // Simulate other sessions holding all but exactly one work slot.
        let pressure = budget
            .reserve(GLOBAL_LIMIT - WORK_LIMIT - budget.used())
            .unwrap();
        assert_eq!(b.commit(0, 1, 0, None, [Echo(1)]), Err(Error::Limit));
        assert_eq!(b.latest(), 0);
        let held = b.prepare(GRID, false).unwrap().unwrap();
        assert!(matches!(a.prepare(GRID, false), Err(Error::Limit)));
        b.deliver(held, GRID, None, |_| Ok(())).unwrap();
        assert_eq!(budget.used(), GLOBAL_LIMIT - WORK_LIMIT);
        let p = a.prepare(GRID, false).unwrap().unwrap();
        a.deliver(p, GRID, Some(7), |d| {
            assert!(d.bytes.ends_with(b"\x1b]52;c;YQ==\x07"));
            assert!(d.missed.is_none());
            Ok(())
        })
        .unwrap();
        drop(pressure);
        b.commit(0, 1, 0, None, [Echo(1)]).unwrap();
        drop((a, b));
        assert_eq!(budget.used(), 0);
    }

    #[test]
    fn freezing_a_large_grid_accounts_for_pending_clipboard_text() {
        let budget = Budget::default();
        let mut s = Surface::new(budget.clone(), 8, 4).unwrap();
        s.commit(0, 1, 0, None, [Draw(b"old"), Echo(1)]).unwrap();
        let old = s.states[&1].grid.clone();
        let before = budget.used();
        let command = format!("\x1b]52;c;{}\x07", "YWFh".repeat(131072));
        assert_eq!(
            s.commit(
                1,
                2,
                1,
                Some(1),
                [Resize(300, 420), Draw(command.as_bytes()), Echo(2)]
            ),
            Err(Error::Limit)
        );
        assert_eq!((s.latest(), s.echo(), budget.used()), (1, 1, before));
        assert!(Arc::ptr_eq(&old, &s.states[&1].grid));
        assert!(!s.states.contains_key(&2));
        assert!(s.effects.clipboard.is_none());
        // The same grid fits on its own. Retry using the original base.
        s.commit(1, 2, 1, None, [Resize(300, 420), Echo(2)])
            .unwrap();
        assert_eq!((s.latest(), s.echo()), (2, 2));
    }

    #[test]
    fn clipboard_delivery_owns_the_full_buffer_charge_through_apply() {
        let budget = Budget::default();
        let mut s = Surface::new(budget.clone(), 8, 4).unwrap();
        let command = format!("\x1b]52;c;{}\x07", "YWFh".repeat(2048));
        s.commit(0, 1, 0, Some(1), [Draw(command.as_bytes())])
            .unwrap();
        let stable = s.charge.amount;
        let p = s.prepare(GRID, false).unwrap().unwrap();
        let capacity = p.bytes.capacity();
        assert!(budget.used() >= stable + capacity + command.len());
        s.deliver(p, GRID, Some(1), |d| {
            assert_eq!(d.bytes.capacity(), capacity);
            assert!(d.bytes.ends_with(command.as_bytes()));
            assert!(
                budget.used() >= stable + d.bytes.capacity(),
                "charged {} stable {} capacity {}",
                budget.used(),
                stable,
                d.bytes.capacity()
            );
            Ok(())
        })
        .unwrap();
        drop(s);
        assert_eq!(budget.used(), 0);
    }

    #[test]
    fn empty_clipboard_resets_deduplication_even_across_restore() {
        for end_epoch in [1, 3] {
            let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
            let mut t = term();
            let a = b"\x1b]52;c;YQ==\x07".as_slice();
            for (n, bytes, epoch, expected) in [
                (1, a, 1, 1),
                (2, b"\x1b]52;c;\x07".as_slice(), 1, 0),
                (3, a, end_epoch, usize::from(end_epoch == 1)),
            ] {
                s.commit(n - 1, n, 0, Some(1), [Draw(bytes)]).unwrap();
                let p = s.prepare(GRID, false).unwrap().unwrap();
                s.deliver(p, GRID, Some(epoch), |d| {
                    if epoch != 1 {
                        assert!(d.missed.is_some());
                    }
                    let events = submit(&mut t, d);
                    let copies = events
                        .iter()
                        .filter(|e| matches!(e,EngineEffect::Clipboard{text,..} if text=="a"))
                        .count();
                    assert_eq!(copies, expected, "update {n}");
                    Ok(())
                })
                .unwrap();
                if n == 2 {
                    let mut restored = s.states[&n].grid.restore().unwrap();
                    assert_eq!(restored.freeze(None).unwrap().signals().clipboard, None);
                    assert_eq!(restored.draw(a).unwrap().as_deref(), Some("a"));
                }
            }
        }
    }

    #[test]
    fn oversized_clipboard_leaves_a_gap_but_keeps_text() {
        let mut s = Surface::new(Budget::default(), 8, 4).unwrap();
        let bytes = format!("\x1b]52;c;{}\x07ok", "YWFh".repeat(MAX_CLIPBOARD / 4));
        s.commit(0, 1, 0, Some(1), [Draw(bytes.as_bytes())])
            .unwrap();
        let p = s.prepare(GRID, false).unwrap().unwrap();
        s.deliver(p, GRID, Some(1), |d| {
            assert!(d.bytes.windows(2).any(|w| w == b"ok"));
            assert!(!d.bytes.windows(4).any(|w| w == b"]52;"));
            assert_eq!(d.missed, Some(Gap { first: 1, last: 1 }));
            Ok(())
        })
        .unwrap();
    }
}
