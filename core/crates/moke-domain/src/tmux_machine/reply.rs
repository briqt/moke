// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;

/// Snapshot decoding context under the lock. Parsing and proving the frame
/// happen outside it. Applying the result checks the exact step again.
pub struct TmuxDecoder {
    step: Option<TmuxStep>,
    read: Option<TmuxReadPlan>,
}

pub struct TmuxPrepared {
    pub(super) input: TmuxInput,
    pub(super) reply: Reply,
}

pub(super) enum Reply {
    Unclaimed,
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
    pub fn decoder(&self, input: &TmuxInput) -> TmuxDecoder {
        if let TmuxInput::Completed { step, .. } = input
            && let Some(j) = self.jobs.get(&step.op_id)
            && j.claimed
            && j.step == *step
        {
            return TmuxDecoder {
                step: Some(step.clone()),
                read: match &j.stage {
                    Stage::Read(plan) => Some(plan.clone()),
                    _ => None,
                },
            };
        }
        TmuxDecoder {
            step: None,
            read: None,
        }
    }
}

impl TmuxDecoder {
    pub fn decode(self, mut input: TmuxInput) -> TmuxPrepared {
        let mut reply = Reply::Unclaimed;
        if let TmuxInput::Completed { step, frame } = &mut input
            && self.step.as_ref() == Some(step)
        {
            let Some(raw) = frame.take() else {
                return TmuxPrepared {
                    input,
                    reply: Reply::None,
                };
            };
            reply = if let Some(read) = self.read {
                match tmux_parse_observation(&raw, &read.request_id) {
                    None => Reply::Invalid,
                    Some(frame) => {
                        let verified = tmux_verified(
                            &frame,
                            read.ready.nonce.as_deref(),
                            read.ready.require_owner,
                            read.socket.as_deref(),
                        );
                        let binding = if verified {
                            tmux_binding(&step.scope, &frame).map(Box::new)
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
            } else {
                tmux_parse_operation(&raw).map_or(Reply::Invalid, Reply::Operation)
            };
        }
        TmuxPrepared { input, reply }
    }
}
