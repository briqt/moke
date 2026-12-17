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
    Unclaimed,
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
    Invalid,
    Observation {
        frame: TmuxWireObservation,
        verified: bool,
        binding: Option<Box<TmuxBinding>>,
    },
    Operation(TmuxWireOperation),
}

impl TmuxHub {
    pub fn decoder(&self, step: TmuxStep) -> TmuxDecoder {
        let kind = match self.jobs.get(&step.op_id) {
            Some(j) if j.claimed && j.step == step => match &j.stage {
                Stage::Read(plan) => Decode::Read(plan.clone()),
                Stage::Write { .. } => Decode::Write,
                _ => Decode::Unclaimed,
            },
            _ => Decode::Unclaimed,
        };
        TmuxDecoder {
            hub: self.identity.clone(),
            step,
            kind,
        }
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
    /// Pure worker-side decoding. Does not hold or access the hub.
    pub fn prepare(&self, frame: Option<&str>) -> TmuxPrepared {
        let reply = match (&self.kind, frame) {
            (Decode::Unclaimed, _) => None,
            (_, None) => Some(Reply::None),
            (Decode::Write, Some(raw)) => {
                Some(tmux_parse_operation(raw).map_or(Reply::Invalid, Reply::Operation))
            }
            (Decode::Read(plan), Some(raw)) => Some(self.observe(plan, raw)),
        };
        TmuxPrepared {
            hub: self.hub.clone(),
            step: self.step.clone(),
            reply,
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
