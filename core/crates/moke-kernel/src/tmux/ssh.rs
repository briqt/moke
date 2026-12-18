// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{
    identity::SessionNetworkEpoch,
    platform::{Platform, SshAnswer, SshRequest},
    session::{self, Session, Start},
};
use moke_domain::EffectiveTarget;
use moke_ssh::{ConnectOptions, SshConnect, runtime::SshExecutor};
use tokio::sync::mpsc;

#[derive(Clone)]
pub(super) struct Native {
    pub session: Session,
    op: OperationId,
    scope: TmuxScope,
    port: Port,
    target: Arc<EffectiveTarget>,
    executor: SshExecutor,
    ended: bool,
}

impl Driver {
    pub(crate) fn registered(&self, spec: &Start) -> bool {
        self.links
            .get(&spec.id)
            .is_some_and(|l| !l.mosh && l.native.is_none())
            && self
                .hub
                .lock()
                .unwrap()
                .assigned(&TmuxScope {
                    connection_id: spec.id.clone(),
                    network_epoch: spec.epoch as i64,
                    target_stamp: moke_domain::tmux_target_stamp(
                        &spec.target.host,
                        spec.target.jump.as_ref(),
                        spec.target.network.as_ref(),
                    ),
                })
                .is_some()
    }

    pub(crate) fn attach(
        &mut self,
        op: OperationId,
        spec: &Start,
        session: Session,
        port: Port,
        executor: SshExecutor,
    ) {
        let scope = TmuxScope {
            connection_id: spec.id.clone(),
            network_epoch: spec.epoch as i64,
            target_stamp: moke_domain::tmux_target_stamp(
                &spec.target.host,
                spec.target.jump.as_ref(),
                spec.target.network.as_ref(),
            ),
        };
        if self.hub.lock().unwrap().assigned(&scope).is_none() {
            return;
        }
        if let Some(link) = self.links.get_mut(&spec.id)
            && !link.mosh
            && link.native.is_none()
        {
            link.native = Some(Native {
                op,
                session,
                scope,
                port,
                executor,
                target: Arc::new(spec.target.clone()),
                ended: false,
            });
        }
    }
    pub(crate) fn lifecycle(&mut self, op: OperationId, ready: Option<TmuxReady>) {
        let Some(native) = self
            .links
            .values_mut()
            .filter_map(|l| l.native.as_mut())
            .find(|n| n.op == op && !n.ended)
        else {
            return;
        };
        native.ended = ready.is_none();
        let scope = native.scope.clone();
        self.tick();
        self.input(match ready {
            Some(ready) => I::Ready { scope, ready },
            None => I::Eof { scope },
        });
    }
    pub(super) fn native(&self, scope: &TmuxScope) -> Option<Native> {
        self.links
            .get(&scope.connection_id)?
            .native
            .as_ref()
            .filter(|n| n.scope == *scope)
            .cloned()
    }
}

impl Native {
    pub(super) fn observe(self, id: OperationId, scope: TmuxScope, plan: TmuxReadPlan) {
        self.port.handle.clone().spawn(async move {
            self.session.await_review().await;
            let port = self.port.clone();
            let Some(execution) = port
                .dispatch(move |l, _| {
                    let t = l.tmux.as_mut()?;
                    if !self.session.approved() {
                        t.answer(id, None, TmuxAnswer::Failed, None);
                        return None;
                    }
                    t.claim(id, None)
                })
                .await
                .ok()
                .flatten()
            else {
                return;
            };
            let session = self.port.session(self.op).await.ok().flatten();
            let text = if let Some(session) = session {
                port.handle
                    .spawn(async move { session.observe(scope, plan).await })
                    .await
                    .ok()
                    .flatten()
            } else {
                None
            };
            let _ = port
                .tmux_answer(id, Some(execution), TmuxAnswer::Output { text })
                .await;
        });
    }

    async fn owned(
        &self,
        root: OperationId,
        script: String,
        mut cancelled: watch::Receiver<bool>,
    ) -> Option<String> {
        let (notices, mut progress) = mpsc::channel(4);
        let platform = Arc::new(Platform {
            port: self.port.clone(),
            root,
            target: self.target.clone(),
            epoch: SessionNetworkEpoch(self.scope.network_epoch as u64),
            notices,
        });
        let dial = async {
            let SshAnswer::Commands { trust_wait, .. } =
                platform.ask(SshRequest::Prepare).await.ok()?
            else {
                return None;
            };
            let connect = SshConnect::with_provider(
                session::address(&self.target.host).ok()?,
                self.target
                    .jump
                    .as_ref()
                    .map(session::address)
                    .transpose()
                    .ok()?,
                ConnectOptions {
                    keepalive: false,
                    trust_wait,
                },
                platform.clone(),
            );
            let route = connect.connect(self.executor.clone()).await.ok()?;
            platform.ask(SshRequest::Authenticated).await.ok()?;
            Some(route)
        };
        tokio::pin!(dial);
        let route = loop {
            tokio::select! {
                _=cancelled.wait_for(|v|*v)=>return None,
                result=&mut dial=>break result?,
                Some(_)=progress.recv()=>{},
            }
        };
        let text = session::command(&route, &script).await;
        route.close();
        text
    }
}

impl Port {
    pub async fn tmux_cancel_approval(&self, id: OperationId) -> Result<(), Closed> {
        self.dispatch(move |l, _| {
            if let Some(cancel) = l
                .tmux
                .as_ref()
                .and_then(|t| t.lookup(id))
                .and_then(|p| p.approval.as_ref())
            {
                cancel.send_replace(true);
            }
        })
        .await
    }
    /// The independent authentication root is installed before entering
    /// the bridge. After admission only the operation owns its receipt.
    pub async fn tmux_write(
        &self,
        id: OperationId,
        root: OperationId,
        route: Option<TmuxRoute>,
    ) -> Result<bool, Closed> {
        if root.instance != self.instance() || root.serial == 0 || root.serial >= 1 << 63 {
            return Ok(false);
        }
        let work = self
            .dispatch(move |l, _| {
                let t = l.tmux.as_ref()?;
                let pending = t.lookup(id)?;
                let E::Operate { step, plan } = &pending.task.effect else {
                    return None;
                };
                Some((t.native(&step.scope)?, plan.clone()))
            })
            .await?;
        let Some((native, plan)) = work else {
            return Ok(false);
        };
        let Some(script) = plan.command() else {
            return Ok(false);
        };
        let port = self.clone();
        self.dispatch(move |l, _| {
            let Some(t) = l.tmux.as_mut() else {
                return false;
            };
            if !native.session.approved() {
                return false;
            }
            let Some(execution) = t.claim(id, route) else {
                return false;
            };
            let handle = port.handle.clone();
            let (cancel, rx) = watch::channel(false);
            t.pending.get_mut(&id.serial).unwrap().approval = Some(cancel);
            let task = handle.spawn(async move { native.owned(root, script, rx).await });
            handle.spawn(async move {
                let text = task.await.ok().flatten();
                let _ = port
                    .tmux_answer(id, Some(execution), TmuxAnswer::Output { text })
                    .await;
                let _ = port
                    .dispatch(move |l, _| {
                        if let Some(t) = l.tmux.as_mut() {
                            t.tick();
                            t.resource(TmuxResource::Finished { root });
                        }
                    })
                    .await;
            });
            true
        })
        .await
    }
}
