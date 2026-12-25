// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{
    identity::SessionNetworkEpoch,
    platform::{DialApproval, HostAnswer, HostRequest, Platform},
    session::{self, Seed, Session, Unreached},
};
use moke_domain::EffectiveTarget;
use moke_ssh::{ConnectOptions, SshConnect, SshError, hooks::Expecting, runtime::SshExecutor};
use tokio::sync::mpsc;

impl From<Result<String, Unreached>> for TmuxAnswer {
    fn from(output: Result<String, Unreached>) -> Self {
        match output {
            Ok(text) => Self::Output { text: Some(text) },
            Err(Unreached::OtherServer) => Self::OtherServer,
            Err(Unreached::Unfinished) => Self::Unfinished,
            Err(Unreached::Asks | Unreached::Failed) => Self::Output { text: None },
        }
    }
}

/// What the kernel reports about a connection it serves.
pub(crate) enum Lifecycle {
    /// The address the link dialed comes with it, if it was not the name.
    Ready(TmuxReady, Option<String>),
    Ended,
    /// It ended before it was there: what answered was not the server that
    /// it was opened for.
    OtherServer,
}

#[derive(Clone)]
pub(super) struct Native {
    pub session: Session,
    op: OperationId,
    scope: TmuxScope,
    port: Port,
    target: Arc<EffectiveTarget>,
    executor: SshExecutor,
    /// The address the link dialed for the target, reused by owned writes.
    dial: Option<String>,
    ended: bool,
}

impl Driver {
    pub(crate) fn listed(&self, seed: &Seed) -> bool {
        self.links.contains_key(&seed.id)
    }
    /// A data connection joins only as a secure shell link, a control
    /// connection only as a mosh link.
    pub(crate) fn registered(&self, seed: &Seed, mosh: bool) -> bool {
        self.lost.listed(&seed.id)
            || self
                .links
                .get(&seed.id)
                .is_some_and(|l| l.mosh == mosh && l.native.is_none())
                && self.hub.lock().unwrap().assigned(&seed.scope()).is_some()
    }

    pub(crate) fn attach(
        &mut self,
        op: OperationId,
        seed: &Seed,
        session: Session,
        port: Port,
        executor: SshExecutor,
        mosh: bool,
    ) {
        let scope = seed.scope();
        if self.hub.lock().unwrap().assigned(&scope).is_none() {
            return;
        }
        if let Some(link) = self.links.get_mut(&seed.id)
            && link.mosh == mosh
            && link.native.is_none()
        {
            // Registration can publish changes before this terminal is attached.
            session.publish_pane(link.sample);
            link.native = Some(Native {
                op,
                session,
                scope,
                port,
                executor,
                target: Arc::new(seed.target.clone()),
                dial: None,
                ended: false,
            });
        }
    }
    pub(crate) fn lifecycle(&mut self, op: OperationId, now: Lifecycle) {
        let Some(native) = self
            .links
            .values_mut()
            .filter_map(|l| l.native.as_mut())
            .find(|n| n.op == op && !n.ended)
        else {
            return;
        };
        let scope = native.scope.clone();
        let input = match now {
            Lifecycle::Ready(ready, dial) => {
                native.dial = dial;
                I::Ready { scope, ready }
            }
            Lifecycle::Ended => I::Eof { scope },
            Lifecycle::OtherServer => I::OtherServer { scope },
        };
        native.ended = !matches!(input, I::Ready { .. });
        self.tick();
        self.input(input);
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
    pub(super) fn observe(
        self,
        id: OperationId,
        scope: TmuxScope,
        plan: TmuxReadPlan,
        observation: watch::Receiver<()>,
    ) {
        self.port.handle.clone().spawn(async move {
            let _observation = observation;
            self.session.await_review().await;
            let port = self.port.clone();
            let Some(execution) = port
                .dispatch(move |l, _| {
                    l.tmux.run(|t| {
                        if !self.session.approved() {
                            t.answer(id, None, TmuxAnswer::Failed, None);
                            return None;
                        }
                        t.claim_current(id, None)
                    })?
                })
                .await
                .ok()
                .flatten()
            else {
                return;
            };
            let session = self.port.session(self.op).await.ok().flatten();
            let output = if let Some(session) = session {
                port.handle
                    .spawn(async move { session.observe(scope, plan).await })
                    .await
                    .unwrap_or(Err(Unreached::Failed))
            } else {
                Err(Unreached::Failed)
            };
            let _ = port.tmux_answer(id, Some(execution), output.into()).await;
        });
    }

    async fn owned(
        &self,
        root: OperationId,
        script: String,
        cancel: watch::Sender<bool>,
        mut cancelled: watch::Receiver<bool>,
    ) -> Result<String, Unreached> {
        // It changes what is on the server the terminal shows, and on no other.
        let server = self.session.server().ok_or(Unreached::Failed)?;
        let (notices, mut progress) = mpsc::channel(4);
        let platform = Arc::new(Platform {
            port: self.port.clone(),
            root,
            target: self.target.clone(),
            epoch: SessionNetworkEpoch(self.scope.network_epoch as u64),
            notices,
            approval: DialApproval::new(&self.port),
            seen: Arc::default(),
            dial: crate::platform::NetworkDial::new(crate::network::Holder {
                root,
                kind: crate::network::HolderKind::TmuxWrite,
                revoke: Arc::new(move || {
                    cancel.send_replace(true);
                }),
            }),
        });
        let dial = async {
            let HostAnswer::Commands { trust_wait, .. } =
                platform.ask(HostRequest::Prepare).await?
            else {
                return Err(SshError::Callback);
            };
            let mut target = session::address(&self.target.host)?;
            if let Some(dial) = &self.dial {
                target.host = dial.clone();
            }
            let connect = SshConnect::with_provider(
                target,
                self.target
                    .jump
                    .as_ref()
                    .map(session::address)
                    .transpose()?,
                ConnectOptions {
                    keepalive: false,
                    trust_wait,
                },
                Expecting::over(Some(server), platform.clone()),
            );
            let route = connect.connect(self.executor.clone()).await?;
            platform.ask(platform.authenticated()).await?;
            Ok(route)
        };
        tokio::pin!(dial);
        let route = loop {
            tokio::select! {
                biased;
                _=cancelled.wait_for(|v|*v)=>return Err(Unreached::Failed),
                result=&mut dial=>break result?,
                Some(_)=progress.recv()=>{},
            }
        };
        let text = session::command(&route, &script).await;
        route.close();
        text.ok_or(Unreached::Failed)
    }
}

impl Port {
    pub async fn tmux_cancel_approval(&self, id: OperationId) -> Result<(), Closed> {
        self.dispatch(move |l, _| {
            l.tmux.run(|t| {
                if let Some(write) = t.lookup(id).and_then(|p| p.write.as_ref()) {
                    write.approval.send_replace(true);
                }
            });
        })
        .await
    }
    /// The independent authentication root is installed before entering
    /// the bridge. After admission only the operation owns its receipt.
    pub async fn tmux_write(
        &self,
        id: OperationId,
        root: OperationId,
        route: Option<TmuxClaimRoute>,
    ) -> Result<TmuxWrite, Closed> {
        if root.instance != self.instance() || root.serial == 0 || root.serial >= 1 << 63 {
            return Ok(TmuxWrite::Rejected);
        }
        let work = self
            .dispatch(move |l, _| {
                l.tmux.run(|t| {
                    let E::Operate { step, plan } = &t.lookup(id)?.task.effect else {
                        return None;
                    };
                    Some((t.native(&step.scope)?, plan.clone()))
                })?
            })
            .await?;
        let Some((native, plan)) = work else {
            return Ok(TmuxWrite::Rejected);
        };
        let Some(script) = plan.command() else {
            return Ok(TmuxWrite::Rejected);
        };
        let port = self.clone();
        self.dispatch(move |l, _| {
            if !native.session.approved() {
                return TmuxWrite::Rejected;
            }
            let (cancel, rx) = watch::channel(false);
            let claimed = l.tmux.run(|t| {
                let claimed = t.claim(id, route, &port.lineage, None);
                if let TmuxClaim::Claimed { .. } = claimed {
                    t.pending.get_mut(&id.serial).unwrap().write = Some(OwnedWrite {
                        root,
                        approval: cancel.clone(),
                    });
                }
                claimed
            });
            let execution = match claimed {
                Some(TmuxClaim::Claimed { execution, .. }) => execution,
                Some(TmuxClaim::Stale) => return TmuxWrite::Stale,
                Some(TmuxClaim::Rejected) | None => return TmuxWrite::Rejected,
            };
            let handle = port.handle.clone();
            let task = handle.spawn(async move { native.owned(root, script, cancel, rx).await });
            handle.spawn(async move {
                let output = task.await.unwrap_or(Err(Unreached::Failed));
                let _ = port.tmux_answer(id, Some(execution), output.into()).await;
            });
            TmuxWrite::Accepted
        })
        .await
    }
}
