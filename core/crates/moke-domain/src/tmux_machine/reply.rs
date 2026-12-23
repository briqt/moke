// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use std::sync::Arc;

/// Captured from the claimed step. The host cannot substitute a different
/// request ID, owner policy, socket or connection for verification.
pub struct TmuxDecoder {
    hub: Arc<()>,
    step: TmuxStep,
    kind: Decode,
}

enum Decode {
    Read(TmuxReadPlan),
    Write,
}

/// Move the verified frame into the hub once without copying it at delivery.
pub struct TmuxPrepared {
    hub: Arc<()>,
    step: TmuxStep,
    reply: Option<Reply>,
}

pub(super) enum Reply {
    None,
    OtherServer,
    Unfinished,
    Invalid,
    Observation {
        frame: TmuxWireObservation,
        verified: bool,
        binding: Option<Box<TmuxBinding>>,
    },
    Operation(TmuxWireOperation),
}

impl TmuxHub {
    /// Only a claimed and still pending bridge step can supply proof context.
    pub fn decoder(&self, step: TmuxStep) -> Option<TmuxDecoder> {
        let job = self.jobs.get(&step.op_id)?;
        if !job.claimed || job.step != step {
            return None;
        }
        let kind = match &job.stage {
            Stage::Read(plan) => Decode::Read(plan.clone()),
            Stage::Write { .. } => Decode::Write,
            _ => return None,
        };
        Some(TmuxDecoder {
            hub: self.identity.clone(),
            step,
            kind,
        })
    }

    pub fn apply(&mut self, prepared: &mut TmuxPrepared) -> TmuxBatch {
        let accepted = Arc::ptr_eq(&self.identity, &prepared.hub)
            && prepared
                .reply
                .take()
                .is_some_and(|reply| self.complete(prepared.step.clone(), reply));
        self.batch(accepted)
    }
}

impl TmuxDecoder {
    /// The step never ran, as another server than the terminal's answered.
    pub fn other_server(&self) -> TmuxPrepared {
        self.without_frame(Reply::OtherServer)
    }

    /// The command was given up before it ended by itself.
    pub fn unfinished(&self) -> TmuxPrepared {
        self.without_frame(Reply::Unfinished)
    }

    fn without_frame(&self, reply: Reply) -> TmuxPrepared {
        TmuxPrepared {
            hub: self.hub.clone(),
            step: self.step.clone(),
            reply: Some(reply),
        }
    }

    /// Pure worker-side decoding. Does not hold or access the hub.
    pub fn prepare(&self, frame: Option<&str>) -> TmuxPrepared {
        let reply = match (&self.kind, frame) {
            (_, None) => Reply::None,
            (Decode::Write, Some(raw)) => {
                tmux_parse_operation(raw).map_or(Reply::Invalid, Reply::Operation)
            }
            (Decode::Read(plan), Some(raw)) => self.observe(plan, raw),
        };
        TmuxPrepared {
            hub: self.hub.clone(),
            step: self.step.clone(),
            reply: Some(reply),
        }
    }

    fn observe(&self, read: &TmuxReadPlan, raw: &str) -> Reply {
        let Some(frame) = tmux_parse_observation(raw, &read.request_id) else {
            return Reply::Invalid;
        };
        let verified = tmux_verified(
            &frame,
            read.ready.nonce.as_deref(),
            read.ready.require_owner,
            read.socket.as_deref(),
        );
        let binding = if verified {
            tmux_binding(&self.step.scope, &frame).map(Box::new)
        } else {
            None
        };
        Reply::Observation {
            frame,
            verified,
            binding,
        }
    }
}
