// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Loss-aware projections. The canonical state outlives the attached views.
use crate::control::{OperationId, OperationState};
use std::collections::{BTreeMap, VecDeque};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Binding {
    pub owner: OperationId,
    pub view: u64,
    pub generation: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ViewSnapshot {
    pub binding: Binding,
    pub through: u64,
    pub title: String,
    pub state: OperationState,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Change {
    State { state: OperationState },
    Title { title: String },
    Transient { message: String, expires_ms: u64 },
}

impl Change {
    fn bytes(&self) -> usize {
        size_of::<Self>()
            + match self {
                Self::State { .. } => 0,
                Self::Title { title } => title.len(),
                Self::Transient { message, .. } => message.len(),
            }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ViewBatch {
    Delta {
        binding: Binding,
        first: u64,
        through: u64,
        changes: Vec<Change>,
    },
    Gap {
        binding: Binding,
        first: u64,
        through: u64,
    },
}

struct Model {
    title: String,
    state: OperationState,
    through: u64,
}
struct Queue {
    binding: Binding,
    bytes: usize,
    changes: VecDeque<Change>,
}

pub(crate) struct Views {
    owners: BTreeMap<OperationId, Model>,
    bindings: BTreeMap<u64, Queue>,
    generation: u64,
    bytes: usize,
    max_items: usize,
    max_bytes: usize,
    global_bytes: usize,
}

impl Default for Views {
    fn default() -> Self {
        Self {
            owners: BTreeMap::new(),
            bindings: BTreeMap::new(),
            generation: 0,
            bytes: 0,
            max_items: 64,
            max_bytes: 16 * 1024,
            global_bytes: 256 * 1024,
        }
    }
}

impl Views {
    pub(crate) fn open(&mut self, owner: OperationId, state: OperationState) {
        self.owners.insert(
            owner,
            Model {
                title: String::new(),
                state,
                through: 0,
            },
        );
    }
    pub(crate) fn update(&mut self, owner: OperationId, state: OperationState) {
        if self.owners.get(&owner).is_some_and(|s| s.state != state) {
            self.publish(owner, Change::State { state });
        }
    }
    pub(crate) fn publish(&mut self, owner: OperationId, change: Change) {
        let Some(model) = self.owners.get_mut(&owner) else {
            return;
        };
        match &change {
            Change::State { state } => model.state = *state,
            Change::Title { title } => model.title.clone_from(title),
            Change::Transient { .. } => {}
        }
        model.through = model
            .through
            .checked_add(1)
            .expect("view sequence exhausted");
        let cost = change.bytes();
        for q in self
            .bindings
            .values_mut()
            .filter(|q| q.binding.owner == owner)
        {
            // Always keep a contiguous suffix. A gap consumes no queue capacity.
            while !q.changes.is_empty()
                && (q.changes.len() >= self.max_items
                    || q.bytes + cost > self.max_bytes
                    || self.bytes + cost > self.global_bytes)
            {
                let removed = q.changes.pop_front().unwrap().bytes();
                q.bytes -= removed;
                self.bytes -= removed;
            }
            if cost <= self.max_bytes && self.bytes + cost <= self.global_bytes {
                q.changes.push_back(change.clone());
                self.bytes += cost;
                q.bytes += cost;
            }
        }
    }
    pub(crate) fn bind(&mut self, owner: OperationId, view: u64) -> Option<ViewSnapshot> {
        self.owners.get(&owner)?;
        if self.bindings.len() >= 128 && !self.bindings.contains_key(&view) {
            return None;
        }
        self.generation = self.generation.checked_add(1)?;
        let binding = Binding {
            owner,
            view,
            generation: self.generation,
        };
        if let Some(old) = self.bindings.insert(
            view,
            Queue {
                binding,
                bytes: 0,
                changes: VecDeque::new(),
            },
        ) {
            self.bytes -= old.bytes;
        }
        self.snapshot(binding)
    }
    pub(crate) fn unbind(&mut self, b: Binding) -> bool {
        if self.bindings.get(&b.view).is_none_or(|q| q.binding != b) {
            return false;
        }
        self.bytes -= self.bindings.remove(&b.view).unwrap().bytes;
        true
    }
    pub(crate) fn dispose(&mut self, owner: OperationId) {
        self.owners.remove(&owner);
        self.bindings.retain(|_, q| {
            if q.binding.owner == owner {
                self.bytes -= q.bytes;
                false
            } else {
                true
            }
        });
    }
    pub(crate) fn snapshot(&self, b: Binding) -> Option<ViewSnapshot> {
        if self.bindings.get(&b.view)?.binding != b {
            return None;
        }
        let m = self.owners.get(&b.owner)?;
        Some(ViewSnapshot {
            binding: b,
            through: m.through,
            title: m.title.clone(),
            state: m.state,
        })
    }
    pub(crate) fn read(&mut self, b: Binding, after: u64, now_ms: u64) -> Option<ViewBatch> {
        let q = self.bindings.get_mut(&b.view)?;
        let through = self.owners.get(&b.owner)?.through;
        if q.binding != b || after > through {
            return None;
        }
        let base = through - q.changes.len() as u64;
        let skip = after.saturating_sub(base) as usize;
        let expired = q
            .changes
            .iter()
            .skip(skip)
            .any(|c| matches!(c,Change::Transient{expires_ms,..} if *expires_ms<=now_ms));
        if after < base || expired {
            self.bytes -= q.bytes;
            q.bytes = 0;
            q.changes.clear();
            return Some(ViewBatch::Gap {
                binding: b,
                first: after + 1,
                through,
            });
        }
        for _ in 0..skip {
            let n = q.changes.pop_front().unwrap().bytes();
            self.bytes -= n;
            q.bytes -= n;
        }
        Some(ViewBatch::Delta {
            binding: b,
            first: after.saturating_add(1),
            through,
            changes: q.changes.iter().cloned().collect(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{control::Outcome, executor::Phase};
    #[test]
    fn paused_views_report_loss_without_replaying_expired_effects() {
        let op = OperationId {
            instance: 1,
            serial: 1,
        };
        let mut views = Views {
            max_items: 1,
            max_bytes: 128,
            global_bytes: 128,
            ..Views::default()
        };
        views.open(
            op,
            OperationState {
                phase: Phase::Open,
                outcome: Outcome::Pending,
            },
        );
        let a = views.bind(op, 1).unwrap().binding;
        let b = views.bind(op, 2).unwrap().binding;
        for title in ["first", "last"] {
            views.publish(
                op,
                Change::Title {
                    title: title.into(),
                },
            );
        }
        assert!(matches!(
            views.read(a, 0, 0),
            Some(ViewBatch::Gap {
                first: 1,
                through: 2,
                ..
            })
        ));
        let snap = views.snapshot(a).unwrap();
        assert_eq!(snap.title, "last");
        views.unbind(b);
        views.publish(
            op,
            Change::Transient {
                message: "notice".into(),
                expires_ms: 5,
            },
        );
        assert!(matches!(
            views.read(a, snap.through, 5),
            Some(ViewBatch::Gap {
                first: 3,
                through: 3,
                ..
            })
        ));
        views.publish(
            op,
            Change::Transient {
                message: "x".repeat(256),
                expires_ms: 50,
            },
        );
        assert!(matches!(
            views.read(a, 3, 6),
            Some(ViewBatch::Gap {
                first: 4,
                through: 4,
                ..
            })
        ));
        let fresh = views.bind(op, 1).unwrap();
        assert!(!views.unbind(a));
        assert_eq!(fresh.through, 4);
        assert!(views.snapshot(a).is_none());
        assert_eq!(views.bytes, 0);
    }
}
