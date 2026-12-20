// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What spans networks: cleaning up after an earlier process, the idle
//! tick, recovery rounds after a resume, and reclaiming room when the
//! bridge has no more for a start.

use super::Runtime;
use super::actor::Now;
use super::bridge::{NetCall, NetReply, Settle, Settled};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;
use tokio::sync::{mpsc, oneshot};
use tokio::time::{Instant, MissedTickBehavior};

/// The idle tick.
pub(crate) const TICK: Duration = Duration::from_secs(15);

pub(crate) enum HubMsg {
    /// A resume: tick now and sweep tickets.
    Resume,
}

/// A receiver retains exactly the round it joined, even after the next begins.
type Results = HashMap<String, Option<bool>>;
#[derive(Default)]
pub(crate) struct Rounds {
    current: u64,
    reports: Option<watch::Sender<Results>>,
}

impl Rounds {
    pub(super) fn close(&mut self) {
        self.reports.take();
    }
}

pub(crate) fn begin_round(rt: &Arc<Runtime>) -> watch::Receiver<Results> {
    let actors = rt.actors_by_id();
    let mut rounds = rt.rounds.lock().unwrap();
    if let Some(reports) = &rounds.reports
        && reports.borrow().values().any(Option::is_none)
    {
        return reports.subscribe();
    }
    let (tx, rx) = watch::channel(actors.iter().map(|(id, _)| (id.clone(), None)).collect());
    if rt.closing() {
        return rx;
    }
    rounds.current += 1;
    let round = rounds.current;
    rounds.reports = Some(tx);
    drop(rounds);
    for (id, actor) in actors {
        if actor.now.send(Now::Resume { round }).is_err() {
            report(rt, round, &id, false);
        }
    }
    let _ = rt.hub.send(HubMsg::Resume);
    rx
}

pub(crate) fn report(rt: &Runtime, round: u64, id: &str, ok: bool) {
    let rounds = rt.rounds.lock().unwrap();
    if rounds.current == round
        && let Some(tx) = &rounds.reports
    {
        tx.send_modify(|results| {
            results.insert(id.into(), Some(ok));
        });
    }
}

pub(crate) async fn resumed(rt: &Arc<Runtime>, ids: Vec<String>) -> Vec<bool> {
    let mut results = begin_round(rt);
    let checked = results
        .wait_for(|map| ids.iter().all(|id| !matches!(map.get(id), Some(None))))
        .await;
    match checked {
        Ok(map) => ids
            .iter()
            .map(|id| map.get(id).copied().unwrap_or(Some(true)).unwrap_or(false))
            .collect(),
        Err(_) => vec![false; ids.len()],
    }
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
        let Ok(slot) = actor.control_slots.clone().try_acquire_owned() else {
            continue;
        };
        if actor
            .now
            .send(Now::Reclaim {
                reply: tx,
                _slot: slot,
            })
            .is_ok()
        {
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
            Some(mut msg) = settle.recv() => {
                rt.table.lock().unwrap().account(&mut msg);
                if !msg.settle.final_for_request() {
                    continue;
                }
                if Some(msg.due) == list {
                    list = None;
                    match msg.settle {
                        Settle::Answer(super::bridge::NetAnswer::Reply(NetReply::Ids(ids))) => {
                            startup(&rt, ids).await;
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
    let admitted = {
        let mut table = rt.table.lock().unwrap();
        if rt.closing() {
            return due;
        }
        if table.try_take(call.channel()) {
            table.register(due, &call);
            true
        } else {
            false
        }
    };
    if !admitted || rt.bridge.submit(due, call, settle.clone()).is_err() {
        let _ = settle.send(Settled {
            due,
            serial: 0,
            settle: Settle::Refused,
        });
    }
    due
}

fn running(rt: &Runtime) -> bool {
    rt.actors().iter().any(|a| a.live.borrow().running)
}

/// Each listed network cleans up before it may start again; every other
/// network may start once the listing is in.
async fn startup(rt: &Arc<Runtime>, ids: Vec<String>) {
    let mut pending = Vec::new();
    for id in ids {
        if let Ok(actor) = rt.actor(&id) {
            let (tx, rx) = oneshot::channel();
            if actor.now.send(Now::Startup(tx)).is_ok() {
                pending.push(rx);
            } else {
                return;
            }
        }
    }
    // Only wait for installation of the barriers, never for file I/O.
    for ready in pending {
        if ready.await.is_err() {
            return;
        }
    }
    rt.listed.send_if_modified(|state| {
        if *state != super::Listing::Pending {
            return false;
        }
        *state = super::Listing::Ready;
        true
    });
}
