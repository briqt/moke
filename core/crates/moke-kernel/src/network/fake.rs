// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A bridge for tests: it records every call and settles one only when the
//! test says so, in any order.

use super::bridge::{NetAnswer, NetBridge, NetCall, NetReply, Refused, Settle, Settled};
use std::sync::Mutex;
use std::time::Duration;
use tokio::sync::{mpsc::UnboundedSender, watch};

pub struct FakeBridge {
    state: Mutex<State>,
    sent: watch::Sender<usize>,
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

impl Default for FakeBridge {
    fn default() -> Self {
        Self {
            state: Mutex::default(),
            sent: watch::Sender::new(0),
        }
    }
}

impl FakeBridge {
    pub fn new() -> Self {
        Self::default()
    }

    /// The next `count` submissions are refused.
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

    /// The request numbers of the `count`-th and later calls matching
    /// `pick`, once there are that many; `None` if none came in `limit`.
    pub async fn wait(
        &self,
        count: usize,
        limit: Duration,
        pick: impl Fn(&NetCall) -> bool,
    ) -> Option<Vec<u64>> {
        let mut sent = self.sent.subscribe();
        let wait = async {
            loop {
                let found = self.find(&pick);
                if found.len() >= count {
                    return found;
                }
                if sent.changed().await.is_err() {
                    std::future::pending::<()>().await;
                }
            }
        };
        tokio::time::timeout(limit, wait).await.ok()
    }

    /// Changes whenever a call is sent.
    pub fn subscribe(&self) -> watch::Receiver<usize> {
        self.sent.subscribe()
    }

    /// The call sent as request `serial`.
    pub fn call(&self, serial: u64) -> Option<NetCall> {
        let state = self.state.lock().unwrap();
        state
            .sent
            .iter()
            .find(|s| s.serial == serial)
            .map(|s| s.call.clone())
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

    /// Answers request `serial` with the bridge error `code`.
    pub fn error(&self, serial: u64, code: &str) -> bool {
        self.reply(
            serial,
            NetReply::Error {
                raw: format!(r#"{{"code":"{code}","detail":"test"}}"#),
            },
        )
    }
}

impl NetBridge for FakeBridge {
    fn submit(
        &self,
        due: u64,
        call: NetCall,
        settle: UnboundedSender<Settled>,
    ) -> Result<(), Refused> {
        let mut state = self.state.lock().unwrap();
        if state.refuse > 0 {
            state.refuse -= 1;
            return Err(Refused::NotExecuted);
        }
        state.serial += 1;
        let serial = state.serial;
        let _ = settle.send(Settled {
            due,
            serial,
            settle: Settle::Admitted,
        });
        state.sent.push(Sent {
            due,
            serial,
            call,
            settle,
        });
        let count = state.sent.len();
        drop(state);
        self.sent.send_replace(count);
        Ok(())
    }
}
