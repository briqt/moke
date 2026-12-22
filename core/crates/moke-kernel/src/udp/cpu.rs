// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use crate::executor::{Owner, Permit, Pools, Rejection, Work};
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
    pub(super) fn run(self) -> Output {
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

pub(super) type Task = Pin<Box<dyn Future<Output = Result<Output, Error>> + Send>>;

// A stranded pool can refuse immediately. Back off without taking the
// display from its owner. The driver bounds this wait in runnable time.
pub(super) async fn acquire(pools: &Pools, owner: &Owner) -> Result<Permit, Error> {
    loop {
        match pools.acquire(Work::Cpu, owner).await {
            Ok(permit) => return Ok(permit),
            Err(Rejection::Closed) => return Err(Error::Closed),
            Err(Rejection::Busy) => tokio::time::sleep(Duration::from_millis(50)).await,
        }
    }
}

// Dispatch before yielding. A suspended driver may not poll the handle,
// but only the running worker needs to hold the shared slot.
pub(super) fn start(permit: Permit, owner: &Owner, job: Job) -> Result<Task, Error> {
    let guard = owner.reserve_resource().ok_or(Error::Closed)?;
    let worker = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        (job.run(), guard)
    });
    Ok(Box::pin(async move {
        // Keep detached output accounted for after the worker exits.
        let (result, _guard) = worker.await.map_err(|_| Error::Closed)?;
        Ok(result)
    }))
}
