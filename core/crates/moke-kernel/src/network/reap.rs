// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What spans networks: cleaning up after an earlier process, the idle
//! tick, recovery rounds after a resume, and reclaiming room when the
//! bridge has no more for a start.

use super::actor::Now;
use super::bridge::{NetCall, NetReply, Settle, Settled};
use super::{NetworkList, Runtime};
use std::collections::{HashMap, HashSet};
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

/// Continue an incomplete check without starting another external resume.
/// Supersession or shutdown closes this receiver.
pub(super) async fn verified(rt: &Runtime, id: &str) -> bool {
    let Some(mut checks) = rt
        .rounds
        .lock()
        .unwrap()
        .reports
        .as_ref()
        .map(watch::Sender::subscribe)
    else {
        return false;
    };
    checks
        .wait_for(|map| matches!(map.get(id), Some(Some(true))))
        .await
        .is_ok()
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

/// Directory and catalog I/O run alongside ticks and settlement processing.
pub(crate) async fn hub(rt: Arc<Runtime>, mut rx: mpsc::UnboundedReceiver<HubMsg>) {
    let startup = startup(&rt);
    tokio::pin!(startup);
    let mut started = false;
    let (settle_tx, mut settle) = mpsc::unbounded_channel::<Settled>();
    let mut sweep: Option<u64> = None;
    let mut ticker = tokio::time::interval_at(Instant::now() + TICK, TICK);
    ticker.set_missed_tick_behavior(MissedTickBehavior::Delay);
    loop {
        tokio::select! {
            biased;
            Some(mut msg) = settle.recv() => {
                rt.table.lock().unwrap().account(&mut msg);
                if !msg.settle.final_for_request() {
                    continue;
                }
                if Some(msg.due) == sweep {
                    sweep = None;
                }
            }
            Some(HubMsg::Resume) = rx.recv() => {
                if sweep.is_none() && running(&rt) {
                    sweep = Some(send(&rt, NetCall::SweepTickets, &settle_tx));
                }
            }
            _ = &mut startup, if !started => started = true,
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

async fn backoff(failures: &mut u32) {
    *failures = failures.saturating_add(1);
    tokio::time::sleep(moke_domain::network::due::return_delay(*failures)).await;
}

async fn list(rt: &Runtime, call: NetCall) -> Option<HashSet<String>> {
    let (tx, mut receipts) = mpsc::unbounded_channel();
    let mut failures = 0;
    while !rt.closing() {
        let due = send(rt, call.clone(), &tx);
        loop {
            let mut msg = receipts.recv().await?;
            rt.table.lock().unwrap().account(&mut msg);
            if msg.due != due || !msg.settle.final_for_request() {
                continue;
            }
            if let Settle::Answer(super::bridge::NetAnswer::Reply(NetReply::Ids(ids))) = msg.settle
            {
                return Some(ids.into_iter().filter(|id| super::valid_id(id)).collect());
            }
            break;
        }
        backoff(&mut failures).await;
    }
    None
}

/// Only wait for installation of the barriers, never for their file I/O.
async fn install(rt: &Arc<Runtime>, ids: &HashSet<String>, marked: bool) -> Option<()> {
    let mut pending = Vec::new();
    for id in ids {
        let actor = rt.actor(id).ok()?;
        let (tx, rx) = oneshot::channel();
        actor.now.send(Now::Startup { marked, ready: tx }).ok()?;
        pending.push(rx);
    }
    for ready in pending {
        ready.await.ok()?;
    }
    Some(())
}

async fn startup(rt: &Arc<Runtime>) -> Option<()> {
    let marked = list(rt, NetCall::RetireList).await?;
    install(rt, &marked, true).await?;
    let mut candidates = list(rt, NetCall::IdentityList).await?;
    candidates.retain(|id| !marked.contains(id));
    if !candidates.is_empty() {
        let mut failures = 0;
        while !rt.closing() {
            match rt.catalog.tailnets().await {
                NetworkList::Values(stored) => {
                    candidates.retain(|id| !stored.contains(id));
                    install(rt, &candidates, false).await?;
                    break;
                }
                NetworkList::Missing => break,
                NetworkList::Unavailable => backoff(&mut failures).await,
            }
        }
    }
    rt.listed.send_if_modified(|state| {
        if *state != super::Listing::Pending {
            return false;
        }
        *state = super::Listing::Ready;
        true
    });
    Some(())
}
