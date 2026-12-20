// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Single-writer screen storage. A committed state, a drawing in flight and
//! the last accepted drawing have separate lifetimes. A slow reader never
//! prevents a newer screen from replacing the one waiting to be drawn.

use super::{Checkpoint, Replica, Scroll, WORK_LIMIT, row_bytes};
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
    fn reserve(&self, amount: usize) -> Result<Charge> {
        let mut charge = Charge {
            budget: self.clone(),
            amount: 0,
        };
        charge.adjust(amount)?;
        Ok(charge)
    }
}

struct Charge {
    budget: Budget,
    amount: usize,
}

impl Charge {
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

struct Picture {
    grid: Arc<Checkpoint>,
    echo: u64,
    base: u64,
    movement: Scroll,
}

type Pictures = BTreeMap<u64, Arc<Picture>>;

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

struct Accepted {
    number: u64,
    grid: Arc<Checkpoint>,
    layout: Layout,
}

struct Flight {
    token: Weak<()>,
    target: Option<Accepted>,
    ids: [Option<u64>; 2],
}

/// A single-use, unforgeable delivery token. Dropping it rejects the drawing.
pub struct Paint {
    token: Arc<()>,
    bytes: Vec<u8>,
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

pub struct Surface {
    states: Pictures,
    latest: u64,
    working: Option<(u64, Replica)>,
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
            base: 0,
            movement: Scroll::None,
        });
        let states = BTreeMap::from([(0, initial)]);
        let charge = budget.reserve(retained(&states, None, None)?)?;
        Ok(Self {
            states,
            latest: 0,
            working: Some((0, working)),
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
        let source = self.states.get(&base).ok_or(Error::Stale)?.clone();
        if self.states.range(discard..).count() >= 128 {
            return Err(Error::Limit);
        }
        let mut echo = source.echo;
        let mut clipboard = None;
        let mut resized = false;
        let mut worker = None;
        let mut shift = 0;
        let mut workspace = None;
        for operation in operations {
            if let Operation::Echo(value) = operation {
                if value < echo {
                    return Err(Error::Stale);
                }
                echo = value;
                continue;
            }
            if worker.is_none() {
                workspace = Some(self.charge.budget.reserve(WORK_LIMIT)?);
                let replica = match self.working.take() {
                    Some((id, work)) if id == base => work,
                    _ => source.grid.restore()?,
                };
                shift = replica.shift();
                worker = Some(replica);
            }
            let t = worker.as_mut().unwrap();
            match operation {
                Operation::Draw(bytes) => {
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
            let scroll = if resized {
                Scroll::None
            } else {
                Scroll::Observed(t.shift().saturating_sub(shift))
            };
            (Arc::new(t.freeze(Some(&source.grid))?), scroll)
        } else {
            (source.grid.clone(), Scroll::Observed(0))
        };
        let mut next = self.states.clone();
        next.retain(|&n, _| n >= discard);
        next.insert(
            number,
            Arc::new(Picture {
                grid: grid.clone(),
                base,
                echo,
                movement,
            }),
        );
        let usage = retained(&next, self.accepted.as_ref(), self.flight.as_ref())?;
        drop(workspace);
        self.charge.adjust(usage)?;
        if number > self.latest {
            self.publish(number, &grid, visibility, clipboard);
            self.latest = number;
        }
        self.states = next;
        if let Some(replica) = worker {
            self.working = Some((number, replica));
        } else if let Some((id, _)) = &mut self.working
            && *id == base
        {
            *id = number;
        }
        Ok(())
    }

    fn miss(&mut self, id: u64) {
        let gap = self.gap.get_or_insert(Gap {
            first: id,
            last: id,
        });
        gap.first = gap.first.min(id);
        gap.last = gap.last.max(id);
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
        if signals.clipboard != previous.clipboard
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
        for id in flight.ids.into_iter().flatten() {
            self.miss(id);
        }
        self.accepted = None;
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
            let scroll = match before {
                None => Scroll::None,
                Some(a) if a.number == picture.base => picture.movement,
                Some(_) if matches!(picture.movement, Scroll::None) => Scroll::None,
                Some(_) => Scroll::Infer,
            };
            bytes = grid.paint(
                before.map(|a| a.grid.as_ref()),
                scroll,
                layout.cols,
                layout.rows,
            )?;
            target = Some(Accepted {
                number: self.latest,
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
        self.flight = Some(Flight {
            token: Arc::downgrade(&token),
            target,
            ids: effects.ids(),
        });
        Ok(Some(Paint {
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
        let flight = self.flight.as_ref().ok_or(Error::Stale)?;
        if !flight.token.ptr_eq(&Arc::downgrade(&paint.token)) {
            return Err(Error::Stale);
        }
        let flight = self.flight.take().unwrap();
        if flight.target.as_ref().is_some_and(|a| a.layout != current) {
            self.reject(flight);
            return Ok(false);
        }
        let mut bytes = paint.bytes;
        if let Some(id) = paint.effects.bell {
            if bytes.len() < WORK_LIMIT {
                bytes.push(7);
            } else {
                self.miss(id);
            }
        }
        if let Some(clip) = paint.effects.clipboard {
            if visibility == Some(clip.epoch) && bytes.len() + clip.wire.len() <= WORK_LIMIT {
                bytes.extend_from_slice(&clip.wire);
            } else {
                self.miss(clip.id);
            }
        }
        let delivery = Delivery {
            bytes,
            title: self.title.clone(),
            missed: self.gap,
            visibility,
        };
        if let Err(e) = apply(delivery) {
            self.reject(flight);
            return Err(e);
        }
        if flight.target.is_some() {
            self.accepted = flight.target;
        }
        self.title = None;
        self.gap = None;
        self.charge
            .adjust(retained(&self.states, self.accepted.as_ref(), None)?)?;
        Ok(true)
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
    let mut sum =
        states.len() * (size_of::<Picture>() + size_of::<u64>() + size_of::<Arc<Picture>>());
    for grid in states
        .values()
        .map(|p| &p.grid)
        .chain(accepted.map(|a| &a.grid))
        .chain(flight.and_then(|f| f.target.as_ref()).map(|a| &a.grid))
    {
        if !grids.insert(Arc::as_ptr(grid)) {
            continue;
        }
        sum += grid.private_bytes();
        for row in grid.rows() {
            if rows.insert(Arc::as_ptr(row)) {
                sum += row_bytes(row);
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
        let mut t = Terminal::new(
            Size {
                cols: 8,
                rows: 4,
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
}
