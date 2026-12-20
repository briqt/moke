// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What spans networks: cleaning up after an earlier process, the idle
//! tick, recovery rounds after a resume, and reclaiming room when the
//! bridge has no more for a start.

use super::Runtime;
use super::actor::Now;
use super::bridge::{NetCall, NetReply, Settle, Settled};
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{mpsc, oneshot};
use tokio::time::{Instant, MissedTickBehavior};

/// The idle tick.
pub(crate) const TICK: Duration = Duration::from_secs(15);

pub(crate) enum HubMsg {
    /// A resume: tick now and sweep tickets.
    Resume,
}

/// The current recovery round and what each network reported for it.
#[derive(Default)]
pub(crate) struct Rounds {
    current: u64,
    expected: HashSet<String>,
    results: HashMap<String, bool>,
}

impl Rounds {
    fn done(&self) -> bool {
        self.expected.iter().all(|id| self.results.contains_key(id))
    }
}

/// Starts a recovery round, or joins the one in progress.
pub(crate) fn begin_round(rt: &Arc<Runtime>) -> u64 {
    let actors = rt.actors_by_id();
    let mut rounds = rt.rounds.lock().unwrap();
    if rounds.current > 0 && !rounds.done() {
        return rounds.current;
    }
    rounds.current += 1;
    rounds.results.clear();
    rounds.expected = actors.iter().map(|(id, _)| id.clone()).collect();
    let round = rounds.current;
    drop(rounds);
    for (_, actor) in actors {
        let _ = actor.now.send(Now::Resume { round });
    }
    let _ = rt.hub.send(HubMsg::Resume);
    round
}

/// Network `id` checked its instances in `round`.
pub(crate) fn report(rt: &Runtime, round: u64, id: &str, ok: bool) {
    let mut rounds = rt.rounds.lock().unwrap();
    if rounds.current == round {
        rounds.results.insert(id.into(), ok);
    }
    drop(rounds);
    rt.round_done.send_modify(|v| *v += 1);
}

/// The results of `round` for `ids` once all of them reported; a network
/// the round did not include counts as checked.
pub(crate) fn round_results(rt: &Runtime, round: u64, ids: &[String]) -> Option<Vec<bool>> {
    let rounds = rt.rounds.lock().unwrap();
    if rounds.current != round {
        return Some(vec![false; ids.len()]);
    }
    ids.iter()
        .map(|id| {
            if rounds.expected.contains(id) {
                rounds.results.get(id).copied()
            } else {
                Some(true)
            }
        })
        .collect()
}

/// Asks every other network to stop an instance that is certainly idle,
/// and waits until those stops settled.
pub(crate) async fn reclaim(rt: &Arc<Runtime>, except: &str) {
    let mut waits = Vec::new();
    for (id, actor) in rt.actors_by_id() {
        if id == except {
            continue;
        }
        let (tx, rx) = oneshot::channel();
        if actor.now.send(Now::Reclaim { reply: tx }).is_ok() {
            waits.push(rx);
        }
    }
    for rx in waits {
        let _ = rx.await;
    }
}

/// Lists retirement markers until that succeeds, then ticks.
pub(crate) async fn hub(rt: Arc<Runtime>, mut rx: mpsc::UnboundedReceiver<HubMsg>) {
    let (settle_tx, mut settle) = mpsc::unbounded_channel::<Settled>();
    let mut list = Some(send(&rt, NetCall::RetireList, &settle_tx));
    let mut list_retry: Option<Instant> = None;
    let mut list_failures = 0u32;
    let mut sweep: Option<u64> = None;
    let mut ticker = tokio::time::interval_at(Instant::now() + TICK, TICK);
    ticker.set_missed_tick_behavior(MissedTickBehavior::Delay);
    loop {
        let retry = async move {
            match list_retry {
                Some(at) => tokio::time::sleep_until(at).await,
                None => std::future::pending().await,
            }
        };
        tokio::select! {
            biased;
            Some(msg) = settle.recv() => {
                rt.table.lock().unwrap().account(&*rt.bridge, &msg);
                if !msg.settle.final_for_request() {
                    continue;
                }
                if Some(msg.due) == list {
                    list = None;
                    match msg.settle {
                        Settle::Answer(super::bridge::NetAnswer::Reply(NetReply::Ids(ids))) => {
                            startup(&rt, ids);
                        }
                        // A directory that cannot be listed is not empty.
                        _ => {
                            list_failures += 1;
                            let delay = moke_domain::network::due::return_delay(list_failures);
                            list_retry = Some(Instant::now() + delay);
                        }
                    }
                } else if Some(msg.due) == sweep {
                    sweep = None;
                }
            }
            Some(HubMsg::Resume) = rx.recv() => {
                if sweep.is_none() && running(&rt) {
                    sweep = Some(send(&rt, NetCall::SweepTickets, &settle_tx));
                }
            }
            _ = retry => {
                list_retry = None;
                list = Some(send(&rt, NetCall::RetireList, &settle_tx));
            }
            _ = ticker.tick() => {
                if sweep.is_none() && running(&rt) {
                    sweep = Some(send(&rt, NetCall::SweepTickets, &settle_tx));
                }
                for actor in rt.actors() {
                    let _ = actor.now.send(Now::Tick);
                }
            }
        }
    }
}

fn send(rt: &Runtime, call: NetCall, settle: &mpsc::UnboundedSender<Settled>) -> u64 {
    let due = rt.next_due();
    rt.table
        .lock()
        .unwrap()
        .send(&*rt.bridge, due, call, settle);
    due
}

fn running(rt: &Runtime) -> bool {
    rt.actors().iter().any(|a| a.live.borrow().running)
}

/// Each listed network cleans up before it may start again; every other
/// network may start once the listing is in.
fn startup(rt: &Arc<Runtime>, ids: Vec<String>) {
    for id in ids {
        if let Ok(actor) = rt.actor(&id) {
            let _ = actor.now.send(Now::Startup);
        }
    }
    rt.listed.send_replace(true);
}
