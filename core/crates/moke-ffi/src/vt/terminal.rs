// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use crate::{Kernel, KernelError, SshError};
use moke_domain::{EffectiveTarget, TmuxCapability};
use moke_kernel::{
    control::{Admission, OperationId},
    rules::{Context as TerminalContext, InputResult, Source, Stage},
    session::{Input, Session, Start, Text as TerminalText},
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
}

#[uniffi::remote(Record)]
pub struct TerminalText {
    pub connecting: String,
    pub failed: String,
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

#[uniffi::export]
impl Kernel {
    pub async fn open_terminal(
        &self,
        op: OperationId,
        spec: TerminalOpen,
    ) -> Result<Admission, KernelError> {
        let Ok(size) = spec.size.size() else {
            return Ok(Admission::Invalid);
        };
        let Ok(Mutation::Palette(colors)) = Mutation::try_from(VtMutation::Palette {
            colors: spec.colors,
        }) else {
            return Ok(Admission::Invalid);
        };
        let start = Start {
            id: spec.id,
            target: spec.target,
            epoch: spec.epoch,
            startup: spec.startup,
            observer: spec.observer,
            observe_default: spec.observe_default,
            suppress_login: spec.suppress_login,
            text: spec.text,
            size,
            cursor: spec.cursor,
            palette: Some(*colors),
        };
        Ok(self
            .0
            .open_ssh(op, crate::legacy::kernel().ssh.clone(), start)
            .await?)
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
            Source::Attachment(expected)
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
    pub async fn literal(&self, bytes: Vec<u8>) -> InputResult {
        if bytes.len() > moke_kernel::rules::INPUT {
            return InputResult::TooLarge;
        }
        self.0
            .turn(move |d| d.input(Input::Bytes(bytes), Source::User))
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
    pub async fn observe(
        &self,
        scope: moke_domain::TmuxScope,
        plan: moke_domain::tmux_machine::TmuxReadPlan,
    ) -> Option<String> {
        self.0.observe(scope, plan).await
    }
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
