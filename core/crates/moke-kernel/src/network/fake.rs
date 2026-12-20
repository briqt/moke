// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A bridge for tests: it records every call and settles one only when the
//! test says so, in any order.

use super::bridge::{NetAnswer, NetBridge, NetCall, NetReply, Refused, Settle, Settled};
use std::sync::Mutex;
use tokio::sync::mpsc::UnboundedSender;

#[derive(Default)]
pub struct FakeBridge {
    state: Mutex<State>,
}

#[derive(Default)]
struct State {
    serial: u64,
    refuse: usize,
    sent: Vec<Sent>,
}

struct Sent {
    due: u64,
    serial: u64,
    call: NetCall,
    settle: UnboundedSender<Settled>,
}

impl FakeBridge {
    pub fn new() -> Self {
        Self::default()
    }

    /// The next `count` submissions are refused admission.
    pub fn refuse(&self, count: usize) {
        self.state.lock().unwrap().refuse = count;
    }

    /// Every call sent so far, with its request number.
    pub fn calls(&self) -> Vec<(u64, NetCall)> {
        let state = self.state.lock().unwrap();
        state
            .sent
            .iter()
            .map(|s| (s.serial, s.call.clone()))
            .collect()
    }

    /// Request numbers of the calls matching `pick`, oldest first.
    pub fn find(&self, pick: impl Fn(&NetCall) -> bool) -> Vec<u64> {
        let state = self.state.lock().unwrap();
        state
            .sent
            .iter()
            .filter(|s| pick(&s.call))
            .map(|s| s.serial)
            .collect()
    }

    /// Sends a ledger message for request `serial`; false if there is none.
    pub fn settle(&self, serial: u64, settle: Settle) -> bool {
        let state = self.state.lock().unwrap();
        let Some(sent) = state.sent.iter().find(|s| s.serial == serial) else {
            return false;
        };
        sent.settle
            .send(Settled {
                due: sent.due,
                serial,
                settle,
            })
            .is_ok()
    }

    /// Answers request `serial` with `reply`.
    pub fn reply(&self, serial: u64, reply: NetReply) -> bool {
        self.settle(serial, Settle::Answer(NetAnswer::Reply(reply)))
    }
}

impl NetBridge for FakeBridge {
    fn submit(
        &self,
        due: u64,
        call: NetCall,
        settle: UnboundedSender<Settled>,
    ) -> Result<u64, Refused> {
        let mut state = self.state.lock().unwrap();
        if state.refuse > 0 {
            state.refuse -= 1;
            return Err(Refused::NotExecuted);
        }
        state.serial += 1;
        let serial = state.serial;
        state.sent.push(Sent {
            due,
            serial,
            call,
            settle,
        });
        Ok(serial)
    }
}
