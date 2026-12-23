// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use moke_domain::{TmuxScope, tmux_machine::TmuxReadPlan};

pub(super) struct Access {
    /// Revokes forwarding when the access ends.
    pub(super) _grant: crate::forward::Grant,
    pub(super) lender: Lender,
    pub(super) scope: TmuxScope,
}
impl Session {
    pub(crate) async fn observe(
        &self,
        scope: TmuxScope,
        plan: TmuxReadPlan,
    ) -> Result<String, Unreached> {
        let failed = Unreached::Failed;
        let script = plan.command().ok_or(failed)?;
        let lender = self
            .turn(move |d| {
                let access = d.access.as_ref()?;
                (d.stage == Stage::Ready
                    && access.scope == scope
                    && d.ready.as_ref() == Some(&plan.ready))
                .then(|| match &access.lender {
                    Lender::Route(route) => Lender::Route(route.clone()),
                    Lender::Pool(pool) => Lender::Pool(pool.clone()),
                })
            })
            .await
            .ok()
            .flatten()
            .ok_or(failed)?;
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
        let exec = route.clone();
        // Keep ownership of a pending channel OPEN even when the caller leaves.
        let result = route
            .executor()
            .handle()
            .spawn(async move { command(&exec, &script).await })
            .await
            .ok()
            .flatten()
            .ok_or(failed)?;
        if !route.alive() || *self.stop.borrow() {
            return Err(failed);
        }
        Ok(result)
    }
}
