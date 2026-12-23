// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Evidence about a write belongs to its destination, even after its row is gone.
use super::queue::Ticket;
use moke_domain::{TransferDestination, UPLOAD_BATCH_BYTES, normalize_remote_path};
use moke_ssh::SftpAttrs;
use std::sync::Arc;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Key {
    /// With the host key of the machine that was there.
    Remote(Box<TransferDestination>, String, String),
    Local(String),
}
impl Key {
    pub fn remote(mut destination: TransferDestination, server: String, path: &str) -> Self {
        // Logged in to again, a tailnet leads to the same places.
        if destination.network_kind.as_deref() == Some("TAILSCALE") {
            destination.network_revision = None;
        }
        Self::Remote(Box::new(destination), server, normalize_remote_path(path))
    }
    /// Whether only one of the two may be written at a time. Which machine
    /// is at an address says nothing about what is still under way there.
    fn excludes(&self, other: &Self) -> bool {
        match (self, other) {
            (Self::Remote(a, _, from), Self::Remote(b, _, to)) => a == b && from == to,
            _ => self == other,
        }
    }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Purpose {
    Write,
    Resume,
    Replace,
}
#[derive(Clone, Debug)]
pub enum Operation {
    Open,
    Destructive,
    Batch(u64),
    Commit(String),
    Isolate,
}
impl Operation {
    pub fn open(expected: Option<&SftpAttrs>, offset: u64) -> Self {
        if expected.is_none()
            || offset == 0
            || expected.is_some_and(|e| e.size.is_none_or(|n| n > offset))
        {
            Self::Destructive
        } else {
            Self::Open
        }
    }
}
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    Done,
    Failed,
    Unknown,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Refused {
    Wait,
    Confirm,
    Full,
}

#[derive(Default)]
pub struct UploadProof {
    pub(crate) bytes: Arc<[u8]>,
    pub(crate) checkpoint: moke_ssh::UploadCheckpoint,
}
struct Batch {
    offset: u64,
    replay: bool,
    proof: Option<Arc<UploadProof>>,
}
#[derive(Default)]
pub struct Evidence {
    destructive: bool,
    rename: Option<String>,
    batches: Vec<Batch>,
    // A single conservative high water mark covers all earlier identical replays.
    covered: u64,
    task: Option<(u64, String)>,
    holder: Option<Ticket>,
    pending: Option<Operation>,
    age: u64,
}
impl Evidence {
    pub fn rename(&self) -> Option<&str> {
        self.rename.as_deref()
    }
    pub(super) fn can_discard_temporary(&self) -> bool {
        self.pending.is_none() && self.rename.is_none()
    }
    pub fn dirty(&self) -> bool {
        self.destructive || self.rename.is_some() || self.covered != 0 || !self.batches.is_empty()
    }
    fn own(&self, t: &Ticket) -> bool {
        self.task
            .as_ref()
            .is_some_and(|(run, id)| *run == t.run && id == &t.task)
    }
    pub fn guard(&self, t: &Ticket, p: Purpose) -> Result<(), Refused> {
        if self.holder.as_ref() != Some(t) || self.pending.is_some() {
            return Err(Refused::Wait);
        }
        if !self.dirty() || p == Purpose::Replace {
            return Ok(());
        }
        if p == Purpose::Resume
            && self.own(t)
            && !self.destructive
            && self.rename.is_none()
            && self.batches.iter().all(|b| b.proof.is_some())
        {
            return Ok(());
        }
        Err(Refused::Confirm)
    }
    pub fn proof(&self, offset: u64) -> Arc<UploadProof> {
        self.batches
            .iter()
            .find(|b| b.offset == offset)
            .and_then(|b| b.proof.clone())
            .unwrap_or_default()
    }
    pub fn retained(&self) -> Vec<(u64, Arc<[u8]>)> {
        let mut v: Vec<_> = self
            .batches
            .iter()
            .filter_map(|b| Some((b.offset, b.proof.as_ref()?.bytes.clone())))
            .collect();
        v.sort_by_key(|e| e.0);
        v
    }
    pub fn begin(&mut self, t: &Ticket, p: Purpose, op: Operation) -> Result<(), Refused> {
        self.guard(t, p)?;
        self.pending = Some(op);
        Ok(())
    }
    pub fn end(&mut self, outcome: Outcome) {
        let Some(op) = self.pending.take() else {
            return;
        };
        match op {
            Operation::Open => (),
            Operation::Destructive => self.destructive |= outcome == Outcome::Unknown,
            Operation::Isolate => {
                if outcome == Outcome::Done {
                    self.rename = None
                }
            }
            Operation::Commit(source) => match outcome {
                Outcome::Done => {
                    self.destructive = false;
                    self.batches.clear();
                    self.covered = 0;
                    self.task = None;
                    self.rename = None;
                }
                Outcome::Failed => (),
                Outcome::Unknown => self.rename = Some(source),
            },
            Operation::Batch(offset) => {
                if outcome != Outcome::Done {
                    return;
                }
                if let Some(i) = self.batches.iter().position(|b| b.offset == offset) {
                    let b = self.batches.remove(i);
                    if b.replay {
                        self.covered = self
                            .covered
                            .max(offset + b.proof.as_ref().map_or(1, |p| p.bytes.len() as u64));
                    }
                }
            }
        }
    }
}
#[derive(Default)]
pub struct Targets {
    slots: Vec<(Key, Evidence)>,
    clock: u64,
}
impl Targets {
    pub fn claim(&mut self, key: &Key, t: &Ticket) -> Result<(), Refused> {
        self.clock += 1;
        let taken = |e: &Evidence| e.holder.as_ref().is_some_and(|h| h != t);
        if self.slots.iter().any(|(k, e)| k.excludes(key) && taken(e)) {
            return Err(Refused::Wait);
        }
        let e = if let Some(i) = self.slots.iter().position(|(k, _)| k == key) {
            &mut self.slots[i].1
        } else {
            if self.slots.len() >= 256 {
                return Err(Refused::Full);
            }
            self.slots.push((key.clone(), Evidence::default()));
            &mut self.slots.last_mut().unwrap().1
        };
        e.holder = Some(t.clone());
        e.age = self.clock;
        Ok(())
    }
    pub fn held(&mut self, t: &Ticket) -> Result<&mut Evidence, Refused> {
        self.slots
            .iter_mut()
            .find(|(_, e)| e.holder.as_ref() == Some(t))
            .map(|(_, e)| e)
            .ok_or(Refused::Confirm)
    }
    pub fn batch(
        &mut self,
        t: &Ticket,
        p: Purpose,
        offset: u64,
        bytes: Arc<[u8]>,
        replay: bool,
    ) -> Result<(), Refused> {
        if bytes.is_empty()
            || bytes.len() > UPLOAD_BATCH_BYTES as usize
            || offset
                .checked_add(bytes.len() as u64)
                .is_none_or(|n| n > i64::MAX as u64)
        {
            return Err(Refused::Confirm);
        }
        let e = self.held(t)?;
        e.guard(t, p)?;
        if replay {
            let b = e
                .batches
                .iter_mut()
                .find(|b| {
                    b.offset == offset
                        && b.proof
                            .as_ref()
                            .is_some_and(|v| Arc::ptr_eq(&v.bytes, &bytes))
                })
                .ok_or(Refused::Confirm)?;
            b.replay = true;
        } else {
            if e.batches.len() >= 2
                || e.batches.iter().any(|b| b.offset == offset)
                || offset < e.covered
            {
                return Err(Refused::Confirm);
            }
            if self
                .slots
                .iter()
                .flat_map(|(_, e)| &e.batches)
                .filter(|b| b.proof.is_some())
                .count()
                >= 8
            {
                let victim = self
                    .slots
                    .iter_mut()
                    .map(|(_, e)| e)
                    .filter(|e| e.holder.is_none() && e.batches.iter().any(|b| b.proof.is_some()))
                    .min_by_key(|e| e.age)
                    .ok_or(Refused::Full)?;
                for b in &mut victim.batches {
                    b.proof = None;
                }
            }
            let e = self.held(t)?;
            e.task = Some((t.run, t.task.clone()));
            e.batches.push(Batch {
                offset,
                replay: false,
                proof: Some(Arc::new(UploadProof {
                    bytes,
                    checkpoint: Default::default(),
                })),
            });
        }
        self.held(t)?.pending = Some(Operation::Batch(offset));
        Ok(())
    }
    /// Called only after all descriptor workers and provider copies exited.
    pub fn exit(&mut self, t: &Ticket) {
        if let Ok(e) = self.held(t) {
            e.end(Outcome::Unknown);
            e.holder = None;
        }
        self.slots.retain(|(_, e)| e.holder.is_some() || e.dirty());
    }
    /// End the source version on removal or restart. Preserve every hazard
    /// until a replacement commits, including previously covered ranges.
    pub fn forget(&mut self, run: u64, task: &str) {
        for (_, e) in &mut self.slots {
            if e.task
                .as_ref()
                .is_some_and(|(r, id)| *r == run && id == task)
            {
                e.task = None;
                for b in &mut e.batches {
                    b.proof = None;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn ticket(n: u64) -> Ticket {
        Ticket {
            run: 1,
            task: "a".into(),
            attempt: n,
        }
    }
    #[test]
    fn writes_to_one_target_are_owned_by_the_target() {
        let mut targets = Targets::default();
        let key = Key::Local("uri".into());
        let a = ticket(1);
        let b = ticket(2);
        targets.claim(&key, &a).unwrap();
        let bytes: Arc<[u8]> = Arc::from(&b"abc"[..]);
        targets
            .batch(&a, Purpose::Write, 0, bytes.clone(), false)
            .unwrap();
        for n in 2..4 {
            assert_eq!(targets.claim(&key, &ticket(n)), Err(Refused::Wait));
        }
        targets.exit(&a);
        targets.claim(&key, &b).unwrap();
        let e = targets.held(&b).unwrap();
        assert_eq!(e.guard(&b, Purpose::Write), Err(Refused::Confirm));
        assert_eq!(e.retained()[0].1, bytes);
        targets
            .batch(&b, Purpose::Resume, 0, bytes.clone(), true)
            .unwrap();
        targets.exit(&b);
        targets.claim(&key, &b).unwrap();
        targets.batch(&b, Purpose::Resume, 0, bytes, true).unwrap();
        let e = targets.held(&b).unwrap();
        e.end(Outcome::Done);
        assert!(e.dirty() && e.retained().is_empty());
        targets
            .batch(&b, Purpose::Resume, 3, Arc::from([4]), false)
            .unwrap();
        targets.exit(&b);
        targets.forget(1, "a");
        let other = Ticket {
            task: "b".into(),
            ..ticket(4)
        };
        targets.claim(&key, &other).unwrap();
        let e = targets.held(&other).unwrap();
        assert!(e.guard(&other, Purpose::Resume).is_err());
        for result in [Outcome::Failed, Outcome::Unknown] {
            e.begin(&other, Purpose::Replace, Operation::Commit("old".into()))
                .unwrap();
            e.end(result);
            assert!(e.dirty());
        }
        assert_eq!(e.rename(), Some("old"));
        e.begin(&other, Purpose::Replace, Operation::Isolate)
            .unwrap();
        e.end(Outcome::Done);
        assert!(e.dirty());
        e.begin(&other, Purpose::Replace, Operation::Commit("new".into()))
            .unwrap();
        e.end(Outcome::Done);
        assert!(!e.dirty());
        let attrs = SftpAttrs {
            size: Some(2),
            mtime: None,
            mode: None,
            uid: None,
            gid: None,
        };
        e.begin(&other, Purpose::Write, Operation::open(Some(&attrs), 0))
            .unwrap();
        e.end(Outcome::Unknown);
        assert!(e.guard(&other, Purpose::Resume).is_err());
    }
    #[test]
    fn machines_at_one_address_take_turns_but_keep_what_is_unsettled_apart() {
        use moke_domain::{RouteEndpoint, RouteNetwork, RouteNetworkConfig, transfer_destination};
        let endpoint = RouteEndpoint {
            address: "server".into(),
            port: 22,
            username: "u".into(),
        };
        let network = |config, revision| RouteNetwork {
            id: "net".into(),
            revision,
            config,
        };
        let to =
            |network: RouteNetwork| transfer_destination(endpoint.clone(), None, Some(&network));
        let tailnet = |revision| {
            let control_url = String::new();
            to(network(
                RouteNetworkConfig::Tailscale { control_url },
                revision,
            ))
        };
        let proxy = |revision| {
            let config = RouteNetworkConfig::Proxy {
                proxy_type: "HTTP".into(),
                host: "proxy".into(),
                port: 80,
            };
            to(network(config, revision))
        };
        let at = |d: TransferDestination| Key::remote(d, "first".into(), "/item");
        assert_eq!(at(tailnet(1)), at(tailnet(2)));
        assert_ne!(at(proxy(1)), at(proxy(2)));
        let key = |server: &str| Key::remote(tailnet(1), server.into(), "/item");
        let mut targets = Targets::default();
        let (a, b) = (ticket(1), ticket(2));
        targets.claim(&key("first"), &a).unwrap();
        let e = targets.held(&a).unwrap();
        e.begin(&a, Purpose::Replace, Operation::Commit("old".into()))
            .unwrap();
        assert_eq!(targets.claim(&key("second"), &b), Err(Refused::Wait));
        targets.exit(&a);
        targets.claim(&key("second"), &b).unwrap();
        assert_eq!(targets.claim(&key("first"), &a), Err(Refused::Wait));
        assert!(!targets.held(&b).unwrap().dirty());
        targets.exit(&b);
        targets.claim(&key("first"), &b).unwrap();
        assert_eq!(targets.held(&b).unwrap().rename(), Some("old"));
    }
    #[test]
    fn lost_buffers_never_allow_automatic_reuse() {
        let mut targets = Targets::default();
        for n in 0..9 {
            let t = ticket(n);
            targets.claim(&Key::Local(n.to_string()), &t).unwrap();
            targets
                .batch(&t, Purpose::Write, 0, Arc::from([0]), false)
                .unwrap();
            targets.exit(&t);
        }
        let a = ticket(10);
        targets.claim(&Key::Local("0".into()), &a).unwrap();
        assert!(
            targets
                .held(&a)
                .unwrap()
                .guard(&a, Purpose::Resume)
                .is_err()
        );
        targets.exit(&a);
        targets.claim(&Key::Local("8".into()), &a).unwrap();
        targets
            .batch(&a, Purpose::Resume, 1, Arc::from([0]), false)
            .unwrap();
        targets.held(&a).unwrap().end(Outcome::Unknown);
        assert!(
            targets
                .batch(&a, Purpose::Resume, 2, Arc::from([0]), false)
                .is_err()
        );
    }
}
