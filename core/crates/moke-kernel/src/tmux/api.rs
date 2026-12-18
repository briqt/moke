// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;

impl Port {
    pub async fn tmux_start(&self) -> Result<Arc<Mutex<TmuxHub>>, Closed> {
        let instance = self.instance();
        self.dispatch(move |l, now| {
            let t = l.tmux.get_or_insert_with(|| Driver::new(instance));
            t.time = now;
            t.hub.clone()
        })
        .await
    }
    pub async fn tmux_fact(&self, input: I) -> Result<TmuxReceipt, Closed> {
        self.dispatch(move |l, _| {
            let t = l.tmux.as_mut().ok_or(Closed)?;
            t.tick();
            Ok(match input {
                I::Register { connection } => t.register(connection),
                I::Close { ref scope } => {
                    let id = scope.connection_id.clone();
                    let receipt = t.input(input);
                    if receipt.accepted {
                        t.links.remove(&id);
                    }
                    receipt
                }
                I::Request {
                    scope,
                    action: TmuxAction::Track { enabled },
                } => {
                    if let Some(link) = t.links.get_mut(&scope.connection_id) {
                        link.scroll = Some(enabled);
                        let view = t.hub.lock().unwrap().snapshot(&scope);
                        if let Some(i) = view.and_then(|(_, v)| t.follow(&v)) {
                            t.input(i);
                        }
                    }
                    TmuxReceipt {
                        accepted: true,
                        ticket: None,
                    }
                }
                I::Issue { .. }
                | I::Visibility { .. }
                | I::SessionOrder { .. }
                | I::NetworkInvalidated { .. }
                | I::RouteChanged { .. }
                | I::Ready { .. }
                | I::Eof { .. } => t.input(input),
                _ => TmuxReceipt {
                    accepted: false,
                    ticket: None,
                },
            })
        })
        .await?
    }
    pub async fn tmux_submit(
        &self,
        id: OperationId,
        scope: TmuxScope,
        action: TmuxAction,
    ) -> Result<Admission, Closed> {
        self.dispatch(move |l, _| {
            l.tmux
                .as_mut()
                .map_or(Admission::Invalid, |t| t.submit(id, scope, action))
        })
        .await
    }
    pub async fn tmux_result(&self, id: OperationId) -> Result<Option<TmuxOutcome>, Closed> {
        let Some(mut rx) = self
            .dispatch(move |l, _| Some(l.tmux.as_ref()?.waiters.get(&id)?.result.subscribe()))
            .await?
        else {
            return Ok(None);
        };
        Ok(rx
            .wait_for(Option::is_some)
            .await
            .ok()
            .and_then(|v| v.as_deref().cloned()))
    }
    pub async fn tmux_retire(&self, id: OperationId, waiter_only: bool) -> Result<(), Closed> {
        self.dispatch(move |l, _| {
            if let Some(t) = &mut l.tmux
                && let Some(w) = t.waiters.remove(&id)
                && w.result.borrow().is_none()
            {
                t.input(I::Cancelled {
                    scope: w.source,
                    op_id: w.job,
                    waiter_only,
                });
            }
        })
        .await
    }
    pub async fn tmux_delivery(&self, sequence: u64) -> Result<Option<TmuxDelivery>, Closed> {
        self.dispatch(move |l, _| {
            Some(
                l.tmux
                    .as_ref()?
                    .out
                    .front()
                    .filter(|p| p.delivery.sequence == sequence)?
                    .delivery
                    .clone(),
            )
        })
        .await
    }
    pub async fn tmux_intent(&self, scope: TmuxScope) -> Result<Option<TmuxIntent>, Closed> {
        self.dispatch(move |l, _| {
            l.tmux
                .as_ref()?
                .hub
                .lock()
                .unwrap()
                .reconnect_intent(&scope)
        })
        .await
    }
    pub async fn tmux_claim(
        &self,
        id: OperationId,
        route: Option<TmuxRoute>,
    ) -> Result<Option<u64>, Closed> {
        self.dispatch(move |l, _| l.tmux.as_mut()?.claim(id, route))
            .await
    }
    pub async fn tmux_execution(&self, id: OperationId) -> Result<Option<u64>, Closed> {
        self.dispatch(move |l, _| l.tmux.as_ref()?.lookup(id)?.execution)
            .await
    }
    pub async fn tmux_answer(
        &self,
        id: OperationId,
        execution: Option<u64>,
        answer: TmuxAnswer,
    ) -> Result<bool, Closed> {
        let prepared = if execution.is_some()
            && matches!(answer, TmuxAnswer::Output { .. } | TmuxAnswer::Failed)
        {
            let decoder = self
                .dispatch(move |l, _| {
                    let t = l.tmux.as_ref()?;
                    let p = t.lookup(id)?;
                    if p.execution != execution {
                        return None;
                    }
                    t.hub.lock().unwrap().decoder(p.step.clone())
                })
                .await?;
            decoder.map(|d| {
                d.prepare(match &answer {
                    TmuxAnswer::Output { text } => text.as_deref(),
                    _ => None,
                })
            })
        } else {
            None
        };
        self.dispatch(move |l, _| {
            l.tmux
                .as_mut()
                .is_some_and(|t| t.answer(id, execution, answer, prepared))
        })
        .await
    }
}
