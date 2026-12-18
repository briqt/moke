// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! One ordered writer. The ordinary inbox cannot consume completion capacity.
use crate::{
    clock::{Clock, Sample},
    control::*,
    projection::*,
};
use std::{sync::Arc, time::Duration};
use tokio::{
    runtime::Handle,
    sync::{mpsc, oneshot, watch},
};

type Dispatch = Box<dyn FnOnce(&mut Ledger, Duration) + Send>;

#[derive(Clone)]
pub struct Port {
    id: u64,
    ordinary: mpsc::Sender<Dispatch>,
    reserved: mpsc::Sender<Dispatch>,
    changes: watch::Receiver<()>,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Closed;

const SLOTS: usize = 128;
const QUEUE: usize = 64;
const MAX_TITLE: usize = 4096;

impl Port {
    pub(crate) fn start(handle: &Handle, id: u64, clock: Arc<dyn Clock>) -> Self {
        let (ordinary, rx) = mpsc::channel(QUEUE);
        let (reserved, urgent) = mpsc::channel(QUEUE);
        let (changed, changes) = watch::channel(());
        handle.spawn(run(Ledger::new(id, SLOTS), rx, urgent, clock, changed));
        Self {
            id,
            ordinary,
            reserved,
            changes,
        }
    }

    pub fn instance(&self) -> u64 {
        self.id
    }

    pub async fn submit(
        &self,
        op: OperationId,
        kind: ReplyKind,
        source: u64,
        timeout_ms: u64,
    ) -> Result<Admission, Closed> {
        if timeout_ms == 0 || timeout_ms > 86_400_000 {
            return Ok(Admission::Invalid);
        }
        let (tx, rx) = oneshot::channel();
        // No await before this enqueue. Cancellation drops the receipt only.
        match self.ordinary.try_send(Box::new(move |ledger, now| {
            let result = ledger.submit(
                op,
                kind,
                source,
                now.saturating_add(Duration::from_millis(timeout_ms)),
            );
            let _ = tx.send(result);
        })) {
            Ok(()) => rx.await.map_err(|_| Closed),
            Err(mpsc::error::TrySendError::Full(_)) => Ok(Admission::Busy),
            Err(mpsc::error::TrySendError::Closed(_)) => Err(Closed),
        }
    }

    async fn dispatch<T: Send + 'static>(
        &self,
        action: impl FnOnce(&mut Ledger, Duration) -> T + Send + 'static,
    ) -> Result<T, Closed> {
        let (tx, rx) = oneshot::channel();
        self.reserved
            .send(Box::new(move |ledger, now| {
                let _ = tx.send(action(ledger, now));
            }))
            .await
            .map_err(|_| Closed)?;
        rx.await.map_err(|_| Closed)
    }

    pub async fn operation(&self, op: OperationId) -> Result<Option<OperationState>, Closed> {
        self.dispatch(move |l, _| l.state(op)).await
    }
    /// Revoke the owner. An already resolved outcome stays final, but its
    /// resources must still be released through the reliable stream.
    pub async fn cancel(&self, op: OperationId) -> Result<Option<OperationState>, Closed> {
        self.dispatch(move |l, _| l.cancel(op)).await
    }
    pub async fn dispose(&self, op: OperationId) -> Result<bool, Closed> {
        self.dispatch(move |l, _| l.dispose(op)).await
    }
    pub async fn reply(&self, id: RequestId, value: PlatformReply) -> Result<Decision, Closed> {
        self.dispatch(move |l, _| l.reply(id, value)).await
    }
    pub async fn offer_status(
        &self,
        id: RequestId,
        resource: u64,
    ) -> Result<Option<Decision>, Closed> {
        self.dispatch(move |l, _| l.offer_status(id, resource))
            .await
    }
    /// A single application reader must deduplicate requests and resource
    /// releases by ID before acknowledging the batch. Views never call this.
    pub async fn next_control(&self) -> Result<ControlBatch, Closed> {
        let mut changes = self.changes.clone();
        loop {
            changes.borrow_and_update();
            if let Some(batch) = self.dispatch(|l, _| l.next()).await? {
                return Ok(batch);
            }
            changes.changed().await.map_err(|_| Closed)?;
        }
    }
    pub async fn ack(&self, instance: u64, sequence: u64) -> Result<bool, Closed> {
        self.dispatch(move |l, _| l.ack(instance, sequence)).await
    }
    pub async fn bind(&self, op: OperationId, view: u64) -> Result<Option<ViewSnapshot>, Closed> {
        self.dispatch(move |l, _| l.views.bind(op, view)).await
    }
    pub async fn unbind(&self, b: Binding) -> Result<bool, Closed> {
        self.dispatch(move |l, _| l.views.unbind(b)).await
    }
    pub async fn snapshot(&self, b: Binding) -> Result<Option<ViewSnapshot>, Closed> {
        self.dispatch(move |l, _| l.views.snapshot(b)).await
    }
    pub async fn read(&self, b: Binding, after: u64) -> Result<Option<ViewBatch>, Closed> {
        self.dispatch(move |l, now| l.views.read(b, after, now.as_millis() as u64))
            .await
    }
    /// Native publishers never wait for a view. Only bounded state may be retained.
    pub async fn title(&self, op: OperationId, title: String) -> Result<bool, Closed> {
        if title.len() > MAX_TITLE {
            return Ok(false);
        }
        self.dispatch(move |l, _| {
            if l.state(op)
                .is_none_or(|s| s.phase != crate::executor::Phase::Open)
            {
                return false;
            }
            l.views.publish(op, Change::Title { title });
            true
        })
        .await
    }
}

async fn run(
    mut ledger: Ledger,
    mut ordinary: mpsc::Receiver<Dispatch>,
    mut reserved: mpsc::Receiver<Dispatch>,
    clock: Arc<dyn Clock>,
    changed: watch::Sender<()>,
) {
    loop {
        let next = ledger.deadline();
        let timer = async {
            if let Some(deadline) = next {
                tokio::time::sleep(deadline.saturating_sub(clock.sample().elapsed)).await;
            } else {
                std::future::pending::<()>().await;
            }
        };
        let (job, urgent) = tokio::select! {
            biased;
            msg=reserved.recv()=>(msg,true),
            msg=ordinary.recv()=>(msg,false),
            _=timer=>{
                ledger.expire(clock.sample().elapsed);
                changed.send_replace(());
                continue;
            }
        };
        let Some(job) = job else { break };
        // Snapshot the backlog. A flood of later producers cannot postpone cancellation.
        if urgent {
            for _ in 0..ordinary.len() {
                let Ok(prior) = ordinary.try_recv() else {
                    break;
                };
                let now = clock.sample().elapsed;
                ledger.expire(now);
                prior(&mut ledger, now);
            }
        }
        let now = clock.sample().elapsed;
        ledger.expire(now);
        job(&mut ledger, now);
        if ledger.has_delivery() {
            changed.send_replace(());
        }
    }
}

pub(crate) struct SystemClock(pub tokio::time::Instant);

impl Clock for SystemClock {
    fn sample(&self) -> Sample {
        let runnable = self.0.elapsed();
        #[cfg(target_os = "android")]
        let elapsed = {
            let mut t = libc::timespec {
                tv_sec: 0,
                tv_nsec: 0,
            };
            // SAFETY: t is a valid writable timespec for this call.
            let status = unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut t) };
            assert_eq!(status, 0);
            Duration::new(t.tv_sec as u64, t.tv_nsec as u32)
        };
        #[cfg(not(target_os = "android"))]
        let elapsed = runnable;
        Sample { elapsed, runnable }
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        future::Future,
        task::{Context, Poll, Waker},
    };
    #[tokio::test(start_paused = true)]
    async fn a_lost_receipt_does_not_lose_admission_or_change_deadline() {
        let p = Port::start(
            &Handle::current(),
            3,
            Arc::new(SystemClock(tokio::time::Instant::now())),
        );
        let op = OperationId {
            instance: 3,
            serial: 1,
        };
        {
            let mut submission = Box::pin(p.submit(op, ReplyKind::Handle, 1, 100));
            assert_eq!(
                submission
                    .as_mut()
                    .poll(&mut Context::from_waker(Waker::noop())),
                Poll::Pending
            );
        }
        assert_eq!(
            p.operation(op).await.unwrap().unwrap().outcome,
            Outcome::Pending
        );
        let batch = p.next_control().await.unwrap();
        let Notice::Request { id, .. } = batch.items[0] else {
            unreachable!()
        };
        assert!(p.ack(3, batch.sequence).await.unwrap());
        tokio::time::advance(Duration::from_millis(100)).await;
        assert_eq!(
            p.reply(id, PlatformReply::Offer { resource: 2 })
                .await
                .unwrap(),
            Decision::Rejected
        );
        assert_eq!(
            p.operation(op).await.unwrap().unwrap().outcome,
            Outcome::TimedOut
        );
        let delivery = p.next_control().await.unwrap();
        assert!(p.ack(3, delivery.sequence).await.unwrap());
        assert!(p.dispose(op).await.unwrap());
    }
}
