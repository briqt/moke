// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{Kernel, KernelError, SshError};
use moke_domain::{EffectiveTarget, TmuxCapability};
use moke_kernel::{
    control::{Admission, OperationId},
    rules::{Context as TerminalContext, InputResult, Source, Stage},
    session::{Connector, Input, Membership, Seed, Session, SshOptions, Text as TerminalText},
};
use std::sync::Arc;

#[uniffi::remote(Enum)]
pub enum Stage {
    Unmeasured,
    Connecting,
    Trust,
    Authenticating,
    Opening,
    Ready,
    Draining,
    Ended,
    Rejected,
    Failed,
    EngineFault,
    Closing,
}
#[uniffi::remote(Enum)]
pub enum InputResult {
    Accepted,
    NotReady,
    Busy,
    TooLarge,
    Stale,
    Closed,
}

#[uniffi::remote(Record)]
pub struct TerminalContext {
    pub visible: bool,
    pub epoch: i64,
    pub inputs: u64,
    pub pane: u64,
    pub sample: u64,
}

#[uniffi::remote(Record)]
pub struct TerminalText {
    pub connecting: String,
    pub failed: String,
    pub errors: std::collections::HashMap<String, String>,
    pub disconnected: String,
    pub normal: String,
    pub interrupted: String,
    pub command_exit: String,
}

#[derive(uniffi::Record)]
pub struct TerminalOpen {
    pub id: String,
    pub target: EffectiveTarget,
    pub epoch: u64,
    pub startup: Option<String>,
    pub observer: Option<String>,
    pub observe_default: bool,
    pub suppress_login: bool,
    pub text: TerminalText,
    pub size: VtSize,
    pub cursor: u8,
    pub colors: Vec<i32>,
}

#[derive(uniffi::Record)]
pub struct TerminalProjection {
    pub routes: Vec<VtScrollRoute>,
    pub established: bool,
    pub through: u64,
    pub gap: bool,
    pub title: String,
    pub update: VtEngineUpdate,
    pub stage: Stage,
    pub exit: Option<u32>,
    pub display_code: i32,
    pub nonce: Option<String>,
    pub capability: Option<TmuxCapability>,
}

#[derive(uniffi::Object)]
pub struct TerminalHandle(pub(crate) Session);

/// Exported values every kernel terminal shares, whatever its link.
pub(crate) struct TerminalSeed {
    pub(crate) id: String,
    pub(crate) target: EffectiveTarget,
    pub(crate) epoch: u64,
    pub(crate) text: TerminalText,
    pub(crate) size: VtSize,
    pub(crate) cursor: u8,
    pub(crate) colors: Vec<i32>,
}
impl TerminalSeed {
    fn seed(self) -> Option<Seed> {
        let size = self.size.size().ok()?;
        let Ok(Mutation::Palette(colors)) = Mutation::try_from(VtMutation::Palette {
            colors: self.colors,
        }) else {
            return None;
        };
        Some(Seed {
            id: self.id,
            target: self.target,
            epoch: self.epoch,
            text: self.text,
            size,
            cursor: self.cursor,
            palette: Some(*colors),
        })
    }
}

/// Admits a terminal whose link comes from `connector`, for link exports in
/// any module. The host takes the handle from `Kernel::terminal`.
pub(crate) async fn open_session(
    kernel: &Kernel,
    op: OperationId,
    seed: TerminalSeed,
    membership: Membership,
    connector: Connector,
) -> Result<Admission, KernelError> {
    let Some(seed) = seed.seed() else {
        return Ok(Admission::Invalid);
    };
    Ok(kernel
        .0
        .open_session(op, seed, membership, connector)
        .await?)
}

#[uniffi::export]
impl Kernel {
    pub async fn open_terminal(
        &self,
        op: OperationId,
        spec: TerminalOpen,
    ) -> Result<Admission, KernelError> {
        let options = SshOptions {
            startup: spec.startup,
            observer: spec.observer,
            observe_default: spec.observe_default,
            suppress_login: spec.suppress_login,
        };
        let (membership, connector) = options.link(crate::legacy::kernel().ssh.clone());
        let seed = TerminalSeed {
            id: spec.id,
            target: spec.target,
            epoch: spec.epoch,
            text: spec.text,
            size: spec.size,
            cursor: spec.cursor,
            colors: spec.colors,
        };
        open_session(self, op, seed, membership, connector).await
    }
    pub async fn terminal(
        &self,
        op: OperationId,
    ) -> Result<Option<Arc<TerminalHandle>>, KernelError> {
        Ok(self
            .0
            .session(op)
            .await?
            .map(|s| Arc::new(TerminalHandle(s))))
    }
}

#[uniffi::export]
impl TerminalHandle {
    pub async fn next(&self, after: u64) -> Result<TerminalProjection, KernelError> {
        let s = self.0.next(after).await?;
        Ok(TerminalProjection {
            routes: s.routes,
            established: s.established,
            through: s.through,
            gap: s.gap,
            title: s.title,
            update: project(s.update),
            stage: s.stage,
            exit: s.exit,
            display_code: s.display_code,
            nonce: s.nonce,
            capability: s.capability,
        })
    }
    pub async fn cancel_approval(&self) -> Result<(), KernelError> {
        Ok(self.0.cancel_approval().await?)
    }
    pub async fn begin_resume(&self, epoch: u64) {
        self.0.begin_resume(epoch);
    }
    pub async fn reconcile_resume(&self, epoch: u64, authorized: bool) {
        self.0.reconcile_resume(epoch, authorized);
    }
    pub async fn failure(&self) -> Result<(), SshError> {
        let err = self
            .0
            .turn(|d| d.failure())
            .await
            .map_err(|_| SshError::Cancelled)?;
        match err {
            Some(error) => Err(error.into()),
            None => Ok(()),
        }
    }
    pub async fn stop(&self) {
        self.0.stop();
    }
    pub async fn change_context(
        &self,
        context: TerminalContext,
        token: u64,
    ) -> Result<(), VtError> {
        Ok(self
            .0
            .turn(move |d| d.context(context, token))
            .await
            .map_err(|_| VtError::Closed)??)
    }
    pub async fn control(&self, m: VtMutation) -> Result<Option<VtPoint>, VtError> {
        let mutation = m.try_into()?;
        Ok(self
            .0
            .turn(move |d| d.control(mutation))
            .await
            .map_err(|_| VtError::Closed)??
            .map(point))
    }
    pub async fn send(
        &self,
        intent: VtInput,
        count: u32,
        scroll: Option<u64>,
        mode: i64,
        attachment: Option<TerminalContext>,
    ) -> InputResult {
        let source = if let Some(expected) = attachment {
            let (send, received) = tokio::sync::oneshot::channel();
            if self
                .0
                .turn(move |d| d.insert(intent, expected, send))
                .await
                .is_err()
            {
                return InputResult::Closed;
            }
            return received.await.unwrap_or(InputResult::Closed);
        } else if let Some(token) = scroll {
            Source::Scroll(token, mode)
        } else {
            Source::User
        };
        self.0
            .turn(move |d| d.input(Input::Encode(intent, count as usize), source))
            .await
            .unwrap_or(InputResult::Closed)
    }
    pub async fn literal(&self, mut bytes: Vec<u8>, enter: bool) -> InputResult {
        if enter {
            bytes.push(b'\r');
        }
        if bytes.len() > moke_kernel::rules::INPUT {
            return InputResult::TooLarge;
        }
        self.0
            .turn(move |d| {
                d.input(
                    Input::Bytes(bytes),
                    if enter { Source::Submit } else { Source::User },
                )
            })
            .await
            .unwrap_or(InputResult::Closed)
    }
    pub async fn frame_part(&self, q: VtFrameRequest) -> Result<Vec<u8>, VtError> {
        let index = q.part;
        let frame = self
            .0
            .turn(move |d| d.frame(q))
            .await
            .map_err(|_| VtError::Closed)??;
        Ok(frame.part(index)?)
    }
    pub async fn confirm(&self, stamp: VtFrameStamp) -> Result<(), VtError> {
        Ok(self
            .0
            .turn(move |d| d.confirm(stamp))
            .await
            .map_err(|_| VtError::Closed)??)
    }
    pub async fn detach(&self, binding: i64) -> Result<(), KernelError> {
        Ok(self.0.turn(move |d| d.detach(binding)).await?)
    }
}

#[derive(uniffi::Object)]
pub struct ForwardLease(moke_kernel::session::Forward);

#[uniffi::export]
impl TerminalHandle {
    pub async fn borrow_forward(&self, host: String, port: u16) -> Option<Arc<ForwardLease>> {
        self.0
            .forward(host, port)
            .await
            .map(|v| Arc::new(ForwardLease(v)))
    }
}

#[uniffi::export]
impl ForwardLease {
    pub async fn ended(&self) {
        self.0.ended().await;
    }
    pub async fn release(&self) {
        self.0.stop();
    }
    pub async fn open(&self) -> Result<Arc<crate::SshStream>, SshError> {
        Ok(Arc::new(crate::SshStream(self.0.open().await?)))
    }
}

#[uniffi::export]
impl TerminalHandle {
    pub async fn overlay(
        &self,
        stamp: VtFrameStamp,
        overlay: VtOverlay,
    ) -> Result<VtSelection, VtError> {
        let action = action_for(overlay)?;
        let selected = self
            .0
            .turn(move |d| d.terminal().update_overlay(&stamp, action))
            .await
            .map_err(|_| VtError::Closed)??;
        selection_result(selected)
    }
    pub async fn copy(&self, stamp: VtFrameStamp) -> Result<String, VtError> {
        Ok(self
            .0
            .turn(move |d| d.terminal().copy_selection(&stamp))
            .await
            .map_err(|_| VtError::Closed)??)
    }
    pub async fn recognize(
        &self,
        stamp: VtFrameStamp,
        point: VtPoint,
        caps: SelectionCaps,
        evidence: VtEvidence,
    ) -> Result<VtRecognition, VtError> {
        let p = point.point()?;
        let request = stamp.clone();
        let window = self
            .0
            .turn(move |d| d.terminal().recognition_window(&request, p))
            .await
            .map_err(|_| VtError::Closed)??;
        recognize::hit(window, stamp, p, caps, evidence)
    }
    pub async fn search(
        &self,
        stamp: VtFrameStamp,
        query_id: i64,
        action: VtFind,
    ) -> Result<VtFindResult, VtError> {
        let request = stamp.clone();
        let found = self
            .0
            .turn(move |d| {
                d.terminal()
                    .find_text(&request, query_id, find_action(action))
            })
            .await
            .map_err(|_| VtError::Closed)??;
        find_result(found, stamp, query_id)
    }
    pub async fn clipboard_current(&self, session: String, epoch: i64) -> bool {
        self.0
            .turn(move |d| {
                d.terminal()
                    .clipboard_current(&session, epoch, true)
                    .unwrap_or(false)
            })
            .await
            .unwrap_or(false)
    }
}

#[uniffi::export]
impl Kernel {
    pub async fn tmux_cancel_approval(&self, id: OperationId) -> Result<(), KernelError> {
        Ok(self.0.tmux_cancel_approval(id).await?)
    }
    pub async fn tmux_write(
        &self,
        id: OperationId,
        root: OperationId,
        route: Option<moke_domain::tmux_machine::TmuxRoute>,
    ) -> Result<bool, KernelError> {
        Ok(self.0.tmux_write(id, root, route).await?)
    }
}
