// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use moke_domain::{TmuxScope, tmux_machine::TmuxReadPlan};
use moke_ssh::ByteStream;
use tokio::sync::Semaphore;

pub(super) struct Access {
    pub(super) route: Arc<SshSession>,
    pub(super) scope: TmuxScope,
    pub(super) openings: Arc<Semaphore>,
}
impl Session {
    pub(crate) async fn observe(&self, scope: TmuxScope, plan: TmuxReadPlan) -> Option<String> {
        let script = plan.command()?;
        let route = self
            .turn(move |d| {
                let access = d.access.as_ref()?;
                (d.stage == Stage::Ready
                    && access.scope == scope
                    && !plan.ready.require_owner
                    && plan.ready.nonce == d.nonce
                    && plan.ready.capability == d.capability)
                    .then(|| access.route.clone())
            })
            .await
            .ok()??;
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

    pub async fn forward(&self, host: String, port: u16) -> Option<Forward> {
        if host.is_empty() || host.len() > 255 || port == 0 {
            return None;
        }
        let (route, openings) = self
            .turn(|d| {
                d.access
                    .as_ref()
                    .filter(|_| d.stage == Stage::Ready)
                    .map(|a| (a.route.clone(), a.openings.clone()))
            })
            .await
            .ok()??;
        Some(Forward {
            route,
            host,
            port,
            openings,
            stopped: watch::Sender::new(false),
            owner: self.stop.subscribe(),
        })
    }
}

/// One fixed destination. A listener cannot issue commands or close its route.
pub struct Forward {
    route: Arc<SshSession>,
    host: String,
    port: u16,
    openings: Arc<Semaphore>,
    stopped: watch::Sender<bool>,
    owner: watch::Receiver<bool>,
}
impl Forward {
    pub fn stop(&self) {
        self.stopped.send_replace(true);
    }
    pub async fn ended(&self) {
        let mut owner = self.owner.clone();
        let mut local = self.stopped.subscribe();
        tokio::select! {
            _=owner.wait_for(|v|*v)=>{},
            _=local.wait_for(|v|*v)=>{},
            _=self.route.wait_disconnected()=>{},
        }
    }
    pub async fn open(&self) -> Result<ByteStream, SshError> {
        if *self.stopped.borrow() || *self.owner.borrow() || !self.route.alive() {
            return Err(SshError::Cancelled);
        }
        let permit = self
            .openings
            .clone()
            .try_acquire_owned()
            .map_err(|_| SshError::Cancelled)?;
        let route = self.route.clone();
        let host = self.host.clone();
        let port = self.port;
        let open = self.route.executor().handle().spawn(async move {
            let _permit = permit;
            route.open_direct_tcpip(&host, port).await
        });
        tokio::select! {
            biased;
            _=self.ended()=>Err(SshError::Cancelled),
            stream=open=>stream.map_err(|_|SshError::Cancelled)?,
        }
    }
}
