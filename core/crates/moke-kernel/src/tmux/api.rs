// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use std::panic::{AssertUnwindSafe, catch_unwind};

impl Port {
    pub async fn tmux_start(&self) -> Result<Arc<Mutex<TmuxHub>>, Closed> {
        let instance = self.instance();
        let store_hub = self.store_hub.clone();
        self.dispatch(move |l, now| {
            l.tmux.start(instance, now, store_hub)
        })
        .await
    }
    pub async fn tmux_fact(&self, input: I) -> Result<TmuxReceipt, Closed> {
        self.dispatch(move |l, _| {
            if !l.tmux.started() {
                return Err(Closed);
            }
            let again = input.clone();
            let receipt = l.tmux.run(|t| {
                t.tick();
                match input {
                    I::Register { connection } => t.register(connection),
                    I::Close { ref scope } => {
                        let id = scope.connection_id.clone();
                        let mut receipt = t.input(input);
                        if receipt.accepted {
                            t.links.remove(&id);
                        }
                        receipt.accepted |= t.lost.close(&id);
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
                    I::Ready { ref scope, .. } | I::Eof { ref scope } if t.served(scope) => {
                        TmuxReceipt {
                            accepted: false,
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
                }
            });
            Ok(receipt
                .or_else(|| l.tmux.run(|t| t.again(again)))
                .unwrap_or(TmuxReceipt {
                    accepted: false,
                    ticket: None,
                }))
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
                .run(|t| t.submit(id, scope, action))
                .unwrap_or(Admission::Invalid)
        })
        .await
    }
    pub async fn tmux_result(&self, id: OperationId) -> Result<Option<TmuxOutcome>, Closed> {
        let Some(mut rx) = self
            .dispatch(move |l, _| l.tmux.run(|t| Some(t.waiters.get(&id)?.result.subscribe()))?)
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
            l.tmux.run(|t| {
                if let Some(w) = t.waiters.remove(&id)
                    && w.result.borrow().is_none()
                {
                    let cancelled = t.input(I::Cancelled {
                        scope: w.source,
                        op_id: w.job,
                        waiter_only,
                    });
                    if cancelled.accepted && !waiter_only {
                        // Only a step still awaiting its claim belongs to this waiter.
                        // An admitted write retains its own owner until completion.
                        let retired: Vec<_> = t
                            .pending
                            .extract_if(|_, p| p.step.op_id == w.job && p.execution.is_none())
                            .map(|(_, p)| p.task.id)
                            .collect();
                        for id in retired {
                            t.resource(TmuxResource::Retired { id });
                        }
                    }
                }
            });
        })
        .await
    }
    pub async fn tmux_delivery(&self, sequence: u64) -> Result<Option<TmuxDelivery>, Closed> {
        self.dispatch(move |l, _| {
            l.tmux.run(|t| {
                let front = t.out.front();
                let packet = front.filter(|p| p.delivery.sequence == sequence)?;
                Some(packet.delivery.clone())
            })?
        })
        .await
    }
    pub async fn tmux_intent(&self, scope: TmuxScope) -> Result<Option<TmuxIntent>, Closed> {
        self.dispatch(move |l, _| {
            l.tmux.run(|t| {
                let intent = t.hub.lock().unwrap().reconnect_intent(&scope);
                intent.or_else(|| t.lost.intent(&scope))
            })?
        })
        .await
    }
    pub async fn tmux_start_temp(&self, id: OperationId, scope: TmuxScope) -> Result<bool, Closed> {
        self.dispatch(move |l, _| l.tmux.run(|t| t.start_temp(id, &scope)) == Some(true))
            .await
    }
    /// A host may reconnect a projection only after earlier invalidations.
    pub async fn tmux_snapshot(&self, scope: TmuxScope) -> Result<Option<TmuxView>, Closed> {
        let Some((view, mut delivered, through)) = self
            .dispatch(move |l, _| {
                l.tmux.run(|t| {
                    let (_, view) = t.hub.lock().unwrap().snapshot(&scope)?;
                    Some((
                        view,
                        t.delivered.subscribe(),
                        t.out.back().map_or(0, |p| p.delivery.sequence),
                    ))
                })?
            })
            .await?
        else {
            return Ok(None);
        };
        delivered
            .wait_for(|seq| *seq >= through)
            .await
            .map_err(|_| Closed)?;
        Ok(Some(view))
    }
    pub async fn tmux_finish(&self) -> Result<bool, Closed> {
        // Native observations have no host worker. Wait outside the ledger so
        // they can settle, then include any deliveries their answers produced.
        let Some(observations) = self
            .dispatch(|l, _| l.tmux.run(|t| t.observations.clone()))
            .await?
        else {
            return Ok(true);
        };
        let drain = async {
            observations.closed().await;
            let owner = observations.clone();
            let pending = self
                .dispatch(move |l, _| {
                    l.tmux.run(|t| {
                        let last = t.out.back()?.delivery.sequence;
                        let same = t.observations.same_channel(&owner);
                        same.then(|| (t.delivered.subscribe(), last))
                    })?
                })
                .await?;
            if let Some((mut rx, last)) = pending {
                rx.wait_for(|n| *n >= last).await.map_err(|_| Closed)?;
            }
            Ok::<_, Closed>(())
        };
        // The host can poll this future on a thread outside the runtime.
        // Bind the timer to the kernel without keeping a guard across await.
        let bounded = {
            let _runtime = self.handle.enter();
            tokio::time::timeout(Duration::from_secs(5), drain)
        };
        match bounded.await {
            Ok(result) => result?,
            Err(_) => return Ok(false),
        }
        self.dispatch(move |l, _| {
            let idle = !l.tmux.started()
                || l.tmux.run(|t| {
                    t.observations.same_channel(&observations)
                        && t.observations.is_closed()
                        && t.pending.is_empty()
                        && t.deferred_tracks.is_empty()
                        && t.out.is_empty()
                        && t.waiters.is_empty()
                        && t.links.is_empty()
                        && !t.lost.writing()
                }) == Some(true);
            if idle {
                l.tmux.stop();
            }
            idle
        })
        .await
    }
    pub async fn tmux_claim(
        &self,
        id: OperationId,
        route: Option<TmuxClaimRoute>,
    ) -> Result<TmuxClaim, Closed> {
        let lineage = self.lineage.clone();
        self.dispatch(move |l, _| {
            let claimed = l.tmux.run(|t| {
                let Some(pending) = t.lookup(id) else {
                    return TmuxClaim::Rejected;
                };
                // Reads and writes on a connection the kernel serves stay with the kernel.
                if matches!(pending.task.effect, E::Observe { .. } | E::Operate { .. })
                    && t.served(&pending.step.scope)
                {
                    return TmuxClaim::Rejected;
                }
                // A connection opened on behalf of another one goes where that one
                // is. Without a proof of where, there is nothing to open.
                let server = match pending.task.effect {
                    E::OpenTemp { .. } | E::OpenSession { .. } => {
                        let Some(server) = t.server(&pending.step.scope) else {
                            return TmuxClaim::Rejected;
                        };
                        Some(server)
                    }
                    _ => None,
                };
                t.claim(id, route, &lineage, server)
            });
            claimed.unwrap_or(TmuxClaim::Rejected)
        })
        .await
    }
    pub async fn tmux_execution(&self, id: OperationId) -> Result<Option<u64>, Closed> {
        self.dispatch(move |l, _| l.tmux.run(|t| t.lookup(id)?.execution)?)
            .await
    }
    pub async fn tmux_answer(
        &self,
        id: OperationId,
        execution: Option<u64>,
        answer: TmuxAnswer,
    ) -> Result<bool, Closed> {
        let prepared = if execution.is_some()
            && matches!(
                answer,
                TmuxAnswer::Output { .. }
                    | TmuxAnswer::OtherServer
                    | TmuxAnswer::Unfinished
                    | TmuxAnswer::Failed
            ) {
            let decoder = self
                .dispatch(move |l, _| {
                    l.tmux.run(|t| {
                        let p = t.lookup(id)?;
                        if p.execution != execution {
                            return None;
                        }
                        t.hub.lock().unwrap().decoder(p.step.clone())
                    })?
                })
                .await?;
            decoder.map(|d| match &answer {
                // Whatever the remote wrote, the step gets an answer.
                TmuxAnswer::Output { text } => {
                    let read = AssertUnwindSafe(|| d.prepare(text.as_deref()));
                    catch_unwind(read).unwrap_or_else(|_| d.prepare(None))
                }
                TmuxAnswer::OtherServer => d.other_server(),
                TmuxAnswer::Unfinished => d.unfinished(),
                _ => d.prepare(None),
            })
        } else {
            None
        };
        self.dispatch(move |l, _| {
            l.tmux.answer(id, execution, answer, prepared)
        })
        .await
    }
}
