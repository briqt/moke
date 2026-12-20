// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::executor::{Owner, Pools, Work};
use moke_mosh::{Assembly, Change, Decoded, Error, Pending};
use moke_vt::replica::{Budget, Layout, Operation, Paint, Reconstruction, Surface};
use std::{pin::Pin, time::Duration};

type Screen<T> = Result<T, moke_vt::Error>;

pub(super) enum Job {
    Open(Budget),
    Decode(Assembly, u64),
    Restore(Surface, Pending, u64),
    Draw(Surface, Layout, bool),
}

pub(super) enum Output {
    Open(Screen<Surface>),
    Decoded(Result<Decoded, Error>, u64),
    Restored(Surface, Pending, Screen<Reconstruction>, u64),
    Drawn(Surface, Screen<Option<Paint>>, Layout, bool),
}

impl Job {
    fn run(self) -> Output {
        match self {
            Self::Open(budget) => {
                let grid = moke_mosh::Grid::INITIAL;
                Output::Open(Surface::new(budget, grid.cols, grid.rows))
            }
            Self::Decode(group, generation) => Output::Decoded(group.expand(), generation),
            Self::Restore(surface, work, generation) => {
                let operations = work.changes().iter().map(|change| match change {
                    Change::Draw(bytes) => Operation::Draw(bytes),
                    Change::Resize(grid) => Operation::Resize(grid.cols, grid.rows),
                    Change::Echo(value) => Operation::Echo(*value),
                });
                let result = surface.reconstruct(work.base(), operations);
                Output::Restored(surface, work, result, generation)
            }
            Self::Draw(mut surface, layout, last) => {
                let result = surface.prepare(layout, last);
                Output::Drawn(surface, result, layout, last)
            }
        }
    }
}

pub(super) type Task<'a> = Pin<Box<dyn Future<Output = Result<Output, Error>> + Send + 'a>>;

/// A single queued acquisition per session. Cancellation drops the waiter.
/// Once started, the actual worker holds the permit through completion.
pub(super) fn start<'a>(pools: &'a Pools, owner: Owner, job: Job) -> Task<'a> {
    Box::pin(async move {
        let permit =
            tokio::time::timeout(Duration::from_secs(10), pools.acquire(Work::Cpu, &owner))
                .await
                .map_err(|_| Error::Limit)?
                .map_err(|_| Error::Closed)?;
        // A detached worker's output may still own screen allocations
        // after its CPU permit is released. Count that output as well.
        let guard = owner.reserve_resource().ok_or(Error::Closed)?;
        let (result, _guard) = tokio::task::spawn_blocking(move || {
            let _permit = permit;
            (job.run(), guard)
        })
        .await
        .map_err(|_| Error::Closed)?;
        Ok(result)
    })
}
