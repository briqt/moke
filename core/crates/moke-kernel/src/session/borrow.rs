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
    pub(crate) async fn observe(&self, scope: TmuxScope, plan: TmuxReadPlan) -> Option<String> {
        let script = plan.command()?;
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
            .ok()??;
        let route = match lender {
            Lender::Route(route) => route,
            Lender::Pool(pool) => {
                let result = pool.command(script).await;
                return result.filter(|_| !*self.stop.borrow());
            }
        };
        let exec = route.clone();
        // Keep ownership of a pending channel OPEN even when the caller leaves.
        let result = route
            .executor()
            .handle()
            .spawn(async move { command(&exec, &script).await })
            .await
            .ok()??;
        if !route.alive() || *self.stop.borrow() {
            return None;
        }
        Some(result)
    }
}
