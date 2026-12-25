// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use moke_domain::{TmuxScope, TmuxSystem, tmux_machine::TmuxReadPlan};
use tokio::sync::Semaphore;

/// Observations of one terminal that may wait for their channel to open. An
/// open that nobody answers keeps its place until the connection ends, and a
/// few of those must not end the observation.
pub(super) const OPENINGS: usize = 4;

pub(super) struct Access {
    /// Revokes forwarding when the access ends.
    pub(super) _grant: crate::forward::Grant,
    pub(super) lender: Lender,
    pub(super) openings: Arc<Semaphore>,
    pub(super) scope: TmuxScope,
    /// What the probe of this very connection found.
    pub(super) system: Option<TmuxSystem>,
}
impl Session {
    pub(crate) async fn observe(
        &self,
        scope: TmuxScope,
        plan: TmuxReadPlan,
    ) -> Result<String, Unreached> {
        let failed = Unreached::Failed;
        let ready = plan.ready.clone();
        let (lender, openings, system) = self
            .turn(move |d| {
                let access = d.access.as_ref()?;
                (d.stage == Stage::Ready
                    && access.scope == scope
                    && d.ready.as_ref() == Some(&ready))
                .then(|| {
                    let lender = match &access.lender {
                        Lender::Route(route) => Lender::Route(route.clone()),
                        Lender::Pool(pool) => Lender::Pool(pool.clone()),
                    };
                    (lender, access.openings.clone(), access.system)
                })
            })
            .await
            .ok()
            .flatten()
            .ok_or(failed)?;
        let script = plan.command(system).ok_or(failed)?;
        let route = match lender {
            Lender::Route(route) => route,
            Lender::Pool(pool) => {
                let result = pool.command(script).await?;
                return if *self.stop.borrow() {
                    Err(failed)
                } else {
                    Ok(result)
                };
            }
        };
        // The place stays with the open, also after nobody waits for it.
        let opening = openings.try_acquire_owned().map_err(|_| failed)?;
        let exec = route.clone();
        // Keep ownership of a pending channel OPEN even when the caller leaves.
        let result = route
            .executor()
            .handle()
            .spawn(async move {
                let opened = exec.open_exec_holding(opening).await;
                let (channel, opening) = opened.map_err(|_| failed)?;
                drop(opening);
                ssh::output(&channel, &script).await
            })
            .await
            .unwrap_or(Err(failed));
        if !route.alive() || *self.stop.borrow() {
            return Err(failed);
        }
        result
    }
}
