// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Pull-based terminal and forwarding channels. The SSH reader never calls the
//! platform. Terminals apply bounded backpressure. Forwarding channels keep
//! draining independently and shed an overloaded stream at the memory limit.

use std::collections::VecDeque;
use std::io;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex as StateLock, Weak};
use std::task::{Context, Poll, Waker};
use std::time::Duration;

use russh::{Channel, ChannelMsg, ChannelReadHalf, ChannelWriteHalf, client::Msg};
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::sync::{Mutex, Notify};
use tokio::time::{Instant, sleep, timeout, timeout_at};

use crate::runtime::SshExecutor;
use crate::{IoKind, SshError, session::Stop};

const MAX_READ: usize = 1024 * 1024;
const FORWARD_LIMIT: usize = 16 * 1024 * 1024;

const TERMINAL_LIMIT: usize = 2 * 1024 * 1024;
const JUMP_LIMIT: usize = 512 * 1024;
// Leave room for window adjustments behind in-flight encrypted output when
// the inner session cannot read until its current write makes progress.
const JUMP_WRITE_LIMIT: usize = 8 * 1024 * 1024;
const CHUNK_SIZE: usize = 64 * 1024;
// Only completed forwards may keep their receiver alive for a late CLOSE.

const CLOSE_WAIT: Duration = Duration::from_secs(2);
const EXIT_WAIT: Duration = Duration::from_secs(2);

/// Character grid and total pixel dimensions.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Pty {
    pub cols: u32,
    pub rows: u32,
    pub px: u32,
    pub py: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ChannelRead {
    Data(Vec<u8>),
    Eof { exit_status: Option<u32> },
}

type End = Result<Option<u32>, SshError>;

fn reset() -> SshError {
    SshError::Io {
        kind: IoKind::Reset,
    }
}

#[derive(Default)]
struct Pending {
    chunks: VecDeque<Vec<u8>>,
    offset: usize,
    unread: usize,
    end: Option<End>,
    // EOF alone still permits writes. Only a protocol CLOSE ends both directions.
    received_close: bool,
    // Only the jump stream uses poll_read; application readers use Notify.
    reader: Option<Waker>,
}

// Keep allocations small even during large terminal bursts. Pack small
// packets together and release consumed chunks without waiting for idle.
impl Pending {
    fn append(&mut self, mut data: &[u8]) {
        self.unread += data.len();
        while !data.is_empty() {
            if self
                .chunks
                .back()
                .is_none_or(|tail| tail.len() == CHUNK_SIZE)
            {
                self.chunks
                    .push_back(Vec::with_capacity(data.len().min(CHUNK_SIZE)));
            }
            let tail = self.chunks.back_mut().unwrap();
            let count = data.len().min(CHUNK_SIZE - tail.len());
            let needed = tail.len() + count;
            if needed > tail.capacity() {
                tail.reserve_exact(needed.next_power_of_two() - tail.len());
            }
            tail.extend_from_slice(&data[..count]);
            data = &data[count..];
        }
    }

    fn take(&mut self, max: usize) -> Vec<u8> {
        let count = max.min(self.unread);
        if self.offset == 0
            && self
                .chunks
                .front()
                .is_some_and(|chunk| chunk.len() == count)
        {
            self.unread -= count;
            return self.chunks.pop_front().unwrap();
        }
        let mut bytes = Vec::with_capacity(count);
        self.consume(count, |part| bytes.extend_from_slice(part));
        bytes
    }

    fn consume(&mut self, count: usize, mut copy: impl FnMut(&[u8])) {
        let mut remaining = count;
        while remaining != 0 {
            let head = self.chunks.front().unwrap();
            let n = remaining.min(head.len() - self.offset);
            copy(&head[self.offset..self.offset + n]);
            remaining -= n;
            self.offset += n;
            if self.offset == head.len() {
                self.chunks.pop_front();
                self.offset = 0;
            }
        }
        self.unread -= count;
    }
}

// Each inbox owns its unread bytes. Atomic reservations keep normal traffic
// independent; only admission under pressure needs a cross-stream scan.
pub(crate) struct ForwardBudget {
    limit: usize,
    used: AtomicUsize,
    streams: StateLock<Vec<Weak<Inbox>>>,
}

impl ForwardBudget {
    pub(crate) const fn new(limit: usize) -> Self {
        Self {
            limit,
            used: AtomicUsize::new(0),
            streams: StateLock::new(Vec::new()),
        }
    }

    fn reserve(&self, bytes: usize) -> bool {
        self.used
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |used| {
                (bytes <= self.limit - used).then(|| used + bytes)
            })
            .is_ok()
    }

    fn push(&self, inbox: &Inbox, data: &[u8]) -> Result<(), SshError> {
        {
            let pending = inbox.state.lock().unwrap();
            if pending.end.is_some() {
                return Err(reset());
            }
            if data.len() > FORWARD_LIMIT - pending.unread {
                self.evict(inbox, pending);
                return Err(reset());
            }
            if self.reserve(data.len()) {
                inbox.append(pending, data);
                return Ok(());
            }
        }

        // Never take the registry lock while holding an inbox. Another stream
        // may already be scanning and may have evicted us while we waited.
        let mut streams = self.streams.lock().unwrap();
        streams.retain(|stream| stream.strong_count() > 0);
        let pending = inbox.state.lock().unwrap();
        if pending.end.is_some() {
            return Err(reset());
        }
        while !self.reserve(data.len()) {
            let mut largest = pending.unread + data.len();
            let mut victim = None;
            for other in streams.iter().filter_map(Weak::upgrade) {
                if std::ptr::eq(inbox, &*other) {
                    continue;
                }
                let size = other.state.lock().unwrap().unread;
                if size > largest {
                    largest = size;
                    victim = Some(other);
                }
            }
            // A reader may have made space during the scan.
            if self.reserve(data.len()) {
                break;
            }
            let Some(other) = victim else {
                self.evict(inbox, pending);
                return Err(reset());
            };
            let queue = other.state.lock().unwrap();
            if queue.unread >= largest {
                self.evict(&other, queue);
            }
        }
        inbox.append(pending, data);
        Ok(())
    }

    fn evict(&self, inbox: &Inbox, mut pending: std::sync::MutexGuard<'_, Pending>) {
        let old = std::mem::take(&mut *pending);
        self.used.fetch_sub(old.unread, Ordering::Relaxed);
        // Publish eviction before a racing reader can observe the reset.
        inbox.evicted.cancel();
        pending.end = Some(Err(reset()));
        drop(pending);
        inbox.changed.notify_waiters();
    }
}

#[derive(Clone)]
enum Flow {
    Terminal,
    Jump,
    Forward(Arc<ForwardBudget>),
}

struct Inbox {
    flow: Flow,
    state: StateLock<Pending>,
    changed: Notify,
    space: Notify,
    writing: AtomicBool,
    evicted: Stop,
}

impl Drop for Inbox {
    fn drop(&mut self) {
        if let Flow::Forward(budget) = &self.flow {
            budget
                .used
                .fetch_sub(self.state.get_mut().unwrap().unread, Ordering::Relaxed);
            // A scan may drop the last strong reference under this same lock.
            if let Ok(mut streams) = budget.streams.try_lock() {
                streams.retain(|stream| stream.strong_count() > 0);
            }
        }
    }
}

impl Inbox {
    fn new(flow: Flow) -> Arc<Self> {
        let inbox = Arc::new(Self {
            flow,
            state: StateLock::default(),
            changed: Notify::new(),
            space: Notify::new(),
            writing: AtomicBool::new(false),
            evicted: Stop::new(),
        });
        if let Flow::Forward(budget) = &inbox.flow {
            let mut streams = budget.streams.lock().unwrap();
            streams.retain(|stream| stream.strong_count() > 0);
            streams.push(Arc::downgrade(&inbox));
        }
        inbox
    }

    async fn push(&self, mut data: &[u8]) -> Result<(), SshError> {
        if let Flow::Forward(budget) = &self.flow {
            return budget.push(self, data);
        }
        while !data.is_empty() {
            let space = self.space.notified();
            let waiting_on_write = self.writing.load(Ordering::Acquire);
            let limit = match self.flow {
                Flow::Terminal => TERMINAL_LIMIT,
                Flow::Jump if waiting_on_write => JUMP_WRITE_LIMIT,
                Flow::Jump => JUMP_LIMIT,
                Flow::Forward(_) => unreachable!(),
            };
            {
                let pending = self.state.lock().unwrap();
                if pending.end.is_some() {
                    return Err(reset());
                }
                let count = limit.saturating_sub(pending.unread).min(data.len());
                if count > 0 {
                    self.append(pending, &data[..count]);
                    data = &data[count..];
                    continue;
                }
            }
            if waiting_on_write {
                // Only a stuck outer write with its entire reserve exhausted
                // can time out. A slow terminal can wait indefinitely.
                timeout(Duration::from_secs(30), space).await?;
            } else {
                space.await;
            }
        }
        Ok(())
    }

    fn append(&self, mut pending: std::sync::MutexGuard<'_, Pending>, data: &[u8]) {
        let wake = pending.unread == 0;
        pending.append(data);
        let reader = pending.reader.take();
        drop(pending);
        if let Some(reader) = reader {
            reader.wake();
        }
        if wake {
            self.changed.notify_waiters();
        }
    }

    fn finish(&self, result: End) {
        let mut pending = self.state.lock().unwrap();
        pending.end.get_or_insert(result);
        let reader = pending.reader.take();
        drop(pending);
        if let Some(reader) = reader {
            reader.wake();
        }
        self.changed.notify_waiters();
    }

    async fn read(&self, max: usize) -> Result<ChannelRead, SshError> {
        loop {
            // Subscribe before checking the queue so a concurrent push cannot
            // slip between observing an empty queue and starting the wait.
            let changed = self.changed.notified();
            {
                let mut pending = self.state.lock().unwrap();
                if pending.unread != 0 {
                    let bytes = pending.take(max);
                    if let Flow::Forward(budget) = &self.flow {
                        budget.used.fetch_sub(bytes.len(), Ordering::Relaxed);
                    } else {
                        self.space.notify_one();
                    }
                    return Ok(ChannelRead::Data(bytes));
                }
                if let Some(end) = &pending.end {
                    return Ok(ChannelRead::Eof {
                        exit_status: end.clone()?,
                    });
                }
            }
            changed.await;
        }
    }
}

struct Stream {
    executor: SshExecutor,
    connection: Stop,
    closed: Stop,
    finished: Stop,
    peer_closed: Stop,
    inbox: Arc<Inbox>,
    close_sent: Stop,
    writer: Arc<ChannelWriteHalf<Msg>>,
    sent_eof: Mutex<bool>,
}

struct Pump {
    channel: ChannelReadHalf,
    inbox: Arc<Inbox>,
}

async fn close_writer(connection: &Stop, writer: &ChannelWriteHalf<Msg>) {
    // The reader is already gone. Let a congested session drain its command
    // queue, but never hold the writer after the route has been cancelled.
    tokio::select! {
        biased;
        _ = connection.cancelled() => {}
        _ = timeout(Duration::from_secs(30), writer.close()) => {}
    }
}

impl Stream {
    fn pair(
        executor: SshExecutor,
        channel: Channel<Msg>,
        connection: Stop,
        flow: Flow,
    ) -> (Self, Pump) {
        let (channel, writer) = channel.split();
        let inbox = Inbox::new(flow);
        let stream = Self {
            executor,
            connection,
            closed: Stop::new(),
            finished: Stop::new(),
            peer_closed: Stop::new(),
            inbox: inbox.clone(),
            close_sent: Stop::new(),
            writer: Arc::new(writer),
            sent_eof: Mutex::new(false),
        };
        (stream, Pump { channel, inbox })
    }

    fn start(&self, mut pump: Pump, shell: bool) {
        let connection = self.connection.clone();
        let closed = self.closed.clone();
        let peer_closed = self.peer_closed.clone();
        let writer = self.writer.clone();
        let close_sent = self.close_sent.clone();
        let evicted = self.inbox.evicted.clone();
        let finished = self.finished.clone();
        let executor = self.executor.clone();
        self.executor.spawn(async move {
            // Keep draining after both EOFs. A real peer CLOSE lets the SSH
            // session reply and remove its channel reference. Locally sending
            // CLOSE first can leave that reference alive until disconnect.
            let close_deadline = async {
                finished.cancelled().await;
                if let Ok(_permit) = executor.close_waiters().try_acquire() {
                    sleep(CLOSE_WAIT).await;
                }
            };
            let result = tokio::select! {
                biased;
                _ = connection.cancelled() => Err(SshError::Cancelled),
                _ = closed.cancelled() => Err(SshError::Cancelled),
                _ = evicted.cancelled() => Err(reset()),
                _ = close_deadline => Err(SshError::Cancelled),
                result = pump.drain(shell) => result,
            };
            let failed = result.is_err();
            pump.inbox.finish(result);
            // Drop the receiver before asking the session to send CLOSE: the
            // session may already be waiting to send us another packet.
            drop(pump);
            peer_closed.cancel();
            if failed && !connection.stopped() && close_sent.cancel_once() {
                close_writer(&connection, &writer).await;
            }
        });
    }

    async fn active<T>(
        &self,
        op: impl Future<Output = Result<T, SshError>>,
    ) -> Result<T, SshError> {
        tokio::select! {
            biased;
            _ = self.connection.cancelled() => Err(SshError::Cancelled),
            _ = self.closed.cancelled() => Err(SshError::Cancelled),
            result = op => result,
        }
    }

    async fn read(&self, max: u32) -> Result<ChannelRead, SshError> {
        if max == 0 || max as usize > MAX_READ {
            return Err(SshError::protocol("invalid channel read size"));
        }
        self.active(self.inbox.read(max as usize)).await
    }

    // A peer close must also wake a writer blocked waiting for window credit.
    async fn send(
        &self,
        op: impl Future<Output = Result<(), russh::Error>>,
    ) -> Result<(), SshError> {
        self.active(async {
            tokio::select! {
                biased;
                _ = self.peer_closed.cancelled() => Err(reset()),
                result = op => Ok(result?),
            }
        })
        .await
    }

    async fn write(&self, data: &[u8]) -> Result<(), SshError> {
        self.send(async {
            let sent_eof = self.sent_eof.lock().await;
            if *sent_eof {
                return Err(russh::Error::HUP);
            }
            self.writer.data_bytes(data.to_vec()).await
        })
        .await
    }

    fn peer_closed_cleanly(&self) -> bool {
        let pending = self.inbox.state.lock().unwrap();
        pending.received_close
            && matches!(pending.end, Some(Ok(None)))
            && !self.inbox.evicted.stopped()
            && !self.connection.stopped()
            && !self.closed.stopped()
    }

    async fn shutdown_write(&self) -> Result<(), SshError> {
        let result = self
            .send(async {
                let mut sent_eof = self.sent_eof.lock().await;
                if !*sent_eof {
                    self.writer.eof().await?;
                    *sent_eof = true;
                }
                Ok(())
            })
            .await;
        // A peer may close immediately after its response. No EOF is owed
        // to a closed channel, and its already queued output is still valid.
        if result.is_err() && self.peer_closed_cleanly() {
            return Ok(());
        }
        result
    }

    fn close(&self) {
        if self.closed.cancel_once() && !self.connection.stopped() && self.close_sent.cancel_once()
        {
            let writer = self.writer.clone();
            let connection = self.connection.clone();
            self.executor.spawn(async move {
                close_writer(&connection, &writer).await;
            });
        }
    }
}

impl Drop for Stream {
    fn drop(&mut self) {
        if !self.finished.stopped() {
            self.close();
        }
    }
}

impl Pump {
    /// Do not publish an established terminal until both requests succeeded.
    /// Retain any output that raced ahead of the acknowledgement.
    async fn expect_success(&mut self) -> Result<(), SshError> {
        loop {
            match self.channel.wait().await {
                Some(ChannelMsg::Success) => return Ok(()),
                Some(ChannelMsg::WindowAdjusted { .. }) => {}
                Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, ext: 1 }) => {
                    self.inbox.push(&data).await?;
                }
                None | Some(ChannelMsg::Close) => return Err(reset()),
                _ => return Err(SshError::protocol("terminal request refused")),
            }
        }
    }

    async fn drain(&mut self, shell: bool) -> End {
        let mut status = None;
        let mut deadline = None;
        loop {
            let msg = match deadline {
                None => self.channel.wait().await,
                Some(at) => match timeout_at(at, self.channel.wait()).await {
                    Ok(msg) => msg,
                    Err(_) => return Ok(status),
                },
            };
            match msg {
                Some(ChannelMsg::Data { data }) => self.inbox.push(&data).await?,
                Some(ChannelMsg::ExtendedData { data, ext: 1 }) if shell => {
                    self.inbox.push(&data).await?;
                }
                Some(ChannelMsg::ExitStatus { exit_status }) if shell => {
                    status = Some(exit_status);
                    if deadline.is_some() {
                        return Ok(status);
                    }
                }
                Some(ChannelMsg::Eof) if shell => {
                    if status.is_some() {
                        return Ok(status);
                    }
                    // Exit status often follows EOF. Do not wait indefinitely
                    // for a peer which never sends the final channel close.
                    deadline.get_or_insert_with(|| Instant::now() + EXIT_WAIT);
                }
                Some(ChannelMsg::Eof) => {
                    // A forwarded TCP peer can still receive our remaining bytes.
                    self.inbox.finish(Ok(None));
                }
                Some(ChannelMsg::Close) => {
                    self.inbox.state.lock().unwrap().received_close = true;
                    return Ok(status);
                }
                Some(_) => {}
                // Losing the session task without a protocol close is a disconnect.
                None => return Err(reset()),
            }
        }
    }
}

/// A nested SSH session can spend an entire window waiting for writes. Keep
/// draining the outer channel independently so its window updates can arrive.
pub(crate) fn jump_stream(
    executor: SshExecutor,
    channel: Channel<Msg>,
    connection: Stop,
) -> impl AsyncRead + AsyncWrite + Unpin + Send {
    let (stream, pump) = Stream::pair(executor, channel, connection, Flow::Jump);
    let writer = stream.writer.make_writer();
    let closed = stream.peer_closed.clone();
    stream.start(pump, false);
    JumpStream {
        stream,
        writer: Box::pin(writer),
        closed: Box::pin(async move { closed.cancelled().await }),
    }
}

struct JumpStream {
    stream: Stream,
    writer: Pin<Box<dyn AsyncWrite + Send>>,
    closed: Pin<Box<dyn Future<Output = ()> + Send>>,
}

impl AsyncRead for JumpStream {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let mut pending = self.stream.inbox.state.lock().unwrap();
        if pending.unread != 0 || buf.remaining() == 0 {
            let count = buf.remaining().min(pending.unread);
            pending.consume(count, |bytes| buf.put_slice(bytes));
            self.stream.inbox.space.notify_one();
            Poll::Ready(Ok(()))
        } else if let Some(end) = &pending.end {
            Poll::Ready(
                end.as_ref()
                    .map(|_| ())
                    .map_err(|_| io::ErrorKind::ConnectionReset.into()),
            )
        } else {
            pending.reader = Some(cx.waker().clone());
            Poll::Pending
        }
    }
}

impl JumpStream {
    // A writer can be asleep with no remaining credit when the peer exits.
    fn peer_closed(&mut self, cx: &mut Context<'_>) -> bool {
        self.stream.peer_closed.stopped() || self.closed.as_mut().poll(cx).is_ready()
    }
}

impl AsyncWrite for JumpStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        if self.peer_closed(cx) {
            return Poll::Ready(Err(io::ErrorKind::ConnectionReset.into()));
        }
        let result = self.writer.as_mut().poll_write(cx, buf);
        let inbox = &self.stream.inbox;
        if inbox.writing.swap(result.is_pending(), Ordering::AcqRel) != result.is_pending() {
            inbox.space.notify_one();
        }
        result
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        self.writer.as_mut().poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if self.peer_closed(cx) {
            return Poll::Ready(Ok(()));
        }
        self.writer.as_mut().poll_shutdown(cx)
    }
}

pub struct ShellChannel(Stream);

impl ShellChannel {
    pub fn executor(&self) -> &SshExecutor {
        &self.0.executor
    }
    pub(crate) async fn start(
        executor: SshExecutor,
        channel: Channel<Msg>,
        connection: Stop,
        pty: Pty,
        command: Option<&str>,
    ) -> Result<Self, SshError> {
        let (stream, mut pump) = Stream::pair(executor, channel, connection, Flow::Terminal);
        stream
            .writer
            .request_pty(
                true,
                "xterm-256color",
                pty.cols,
                pty.rows,
                pty.px,
                pty.py,
                &[],
            )
            .await?;
        pump.expect_success().await?;
        match command {
            Some(command) => stream.writer.exec(true, command).await?,
            None => stream.writer.request_shell(true).await?,
        }
        pump.expect_success().await?;
        stream.start(pump, true);
        Ok(Self(stream))
    }

    pub async fn read(&self, max: u32) -> Result<ChannelRead, SshError> {
        self.0.read(max).await
    }

    pub async fn write(&self, data: &[u8]) -> Result<(), SshError> {
        self.0.write(data).await
    }

    pub async fn resize(&self, pty: Pty) -> Result<(), SshError> {
        self.0
            .send(
                self.0
                    .writer
                    .window_change(pty.cols, pty.rows, pty.px, pty.py),
            )
            .await
    }

    pub fn close(&self) {
        self.0.close();
    }
}

pub struct ByteStream(Stream);

impl ByteStream {
    pub fn executor(&self) -> &SshExecutor {
        &self.0.executor
    }
    pub(crate) fn new(executor: SshExecutor, channel: Channel<Msg>, connection: Stop) -> Self {
        let (stream, pump) = Stream::pair(
            executor.clone(),
            channel,
            connection,
            Flow::Forward(executor.forwards()),
        );
        stream.start(pump, false);
        Self(stream)
    }

    /// A local TCP peer may have both copy directions blocked in socket I/O.
    /// Notify its owner independently, even if eviction raced registration.
    pub fn on_eviction(&self, notify: impl FnOnce() + Send + 'static) {
        let evicted = self.0.inbox.evicted.clone();
        let closed = self.0.closed.clone();
        let finished = self.0.finished.clone();
        let connection = self.0.connection.clone();
        let executor = self.0.executor.clone();
        self.0.executor.spawn(async move {
            tokio::select! {
                biased;
                _ = evicted.cancelled() => { executor.evict(notify); }
                _ = closed.cancelled() => {}
                _ = finished.cancelled() => {}
                _ = connection.cancelled() => {}
            }
        });
    }

    /// A copy failure can reach the owner before the asynchronous notification.
    pub fn evicted(&self) -> bool {
        self.0.inbox.evicted.stopped()
    }

    /// A failed upload must not discard the response to a completed request.
    pub fn peer_closed_cleanly(&self) -> bool {
        self.0.peer_closed_cleanly()
    }

    /// Completes once the channel has ended on the remote side: a full close,
    /// a transport loss or an eviction, never end of input alone. Received
    /// data stays readable; `peer_closed_cleanly` tells a full close apart.
    pub async fn closed(&self) {
        self.0.peer_closed.cancelled().await;
    }

    pub async fn read(&self, max: u32) -> Result<ChannelRead, SshError> {
        self.0.read(max).await
    }

    pub async fn write(&self, data: &[u8]) -> Result<(), SshError> {
        self.0.write(data).await
    }

    pub async fn shutdown_write(&self) -> Result<(), SshError> {
        self.0.shutdown_write().await
    }

    /// Hand a drained stream to its receiver after both EOFs or peer CLOSE.
    /// Unread data and explicit cancellation close immediately.
    pub fn finish(&self) {
        let sent_eof = self.0.sent_eof.try_lock().is_ok_and(|sent| *sent);
        let drained = {
            let pending = self.0.inbox.state.lock().unwrap();
            pending.unread == 0 && matches!(pending.end, Some(Ok(None)))
        };
        if drained && (sent_eof || self.peer_closed_cleanly()) && !self.evicted() {
            self.0.finished.cancel();
        } else {
            self.close();
        }
    }

    pub fn close(&self) {
        self.0.close();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normal_forward_admission_does_not_wait_for_the_registry() {
        let budget = Arc::new(ForwardBudget::new(32));
        let inbox = Inbox::new(Flow::Forward(budget.clone()));
        let registry = budget.streams.lock().unwrap();
        let (sent, received) = std::sync::mpsc::channel();
        let sender = budget.clone();
        let worker = std::thread::spawn(move || {
            sent.send(sender.push(&inbox, b"packet")).unwrap();
            inbox
        });
        let result = received.recv_timeout(Duration::from_secs(2));
        drop(registry);
        drop(worker.join().unwrap());
        assert_eq!(result.unwrap(), Ok(()));
        assert_eq!(budget.used.load(Ordering::Relaxed), 0);
        assert!(budget.streams.lock().unwrap().is_empty());
    }

    #[test]
    fn concurrent_forward_reservations_stay_within_budget() {
        let budget = Arc::new(ForwardBudget::new(4096));
        let start = std::sync::Barrier::new(8);
        let inboxes: Vec<_> = (0..8)
            .map(|_| Inbox::new(Flow::Forward(budget.clone())))
            .collect();
        std::thread::scope(|scope| {
            for inbox in &inboxes {
                scope.spawn(|| {
                    start.wait();
                    for _ in 0..64 {
                        if budget.push(inbox, &[0; 32]).is_err() {
                            assert!(inbox.evicted.stopped());
                            break;
                        }
                        assert!(budget.used.load(Ordering::Relaxed) <= budget.limit);
                    }
                });
            }
        });
        let unread: usize = inboxes
            .iter()
            .map(|inbox| inbox.state.lock().unwrap().unread)
            .sum();
        assert!(unread > 0 && unread <= budget.limit);
        assert_eq!(budget.used.load(Ordering::Relaxed), unread);
        drop(inboxes);
        assert_eq!(budget.used.load(Ordering::Relaxed), 0);
        assert!(budget.streams.lock().unwrap().is_empty());
    }

    #[test]
    fn shared_budget_evicts_only_the_largest_and_releases_unread_bytes() {
        let budget = Arc::new(ForwardBudget::new(20));
        crate::runtime::block_on(async {
            let a = Inbox::new(Flow::Forward(budget.clone()));
            let b = Inbox::new(Flow::Forward(budget.clone()));
            let c = Inbox::new(Flow::Forward(budget.clone()));
            a.push(&[1; 12]).await.unwrap();
            b.push(&[2; 5]).await.unwrap();
            c.push(&[3; 4]).await.unwrap();
            assert_eq!(a.read(1).await.unwrap_err(), reset());
            assert!(a.evicted.stopped());
            assert_eq!(budget.used.load(Ordering::Relaxed), 9);
            assert_eq!(b.read(2).await.unwrap(), ChannelRead::Data(vec![2; 2]));
            drop(b);
            assert_eq!(budget.used.load(Ordering::Relaxed), 4);
            assert_eq!(c.push(&[3; 17]).await.unwrap_err(), reset());
            assert_eq!(budget.used.load(Ordering::Relaxed), 0);
        });
    }

    #[test]
    fn short_packets_use_small_allocations_and_transfer_ownership() {
        let mut pending = Pending::default();
        pending.append(b"echo");
        let first = pending.chunks.front().unwrap();
        assert_eq!(first.capacity(), 4);
        let ptr = first.as_ptr();
        let bytes = pending.take(1024);
        assert_eq!(bytes.as_ptr(), ptr);
        assert_eq!(bytes, b"echo");
        assert_eq!(pending.unread, 0);
    }

    #[test]
    fn fragmented_reads_release_consumed_chunks_and_preserve_order() {
        let mut pending = Pending::default();
        let bytes: Vec<_> = (0..CHUNK_SIZE * 3 + 5).map(|i| i as u8).collect();
        for packet in bytes[..CHUNK_SIZE + 9].chunks(37) {
            pending.append(packet);
        }
        assert_eq!(pending.take(3), bytes[..3]);
        pending.append(&bytes[CHUNK_SIZE + 9..]);
        assert_eq!(pending.take(CHUNK_SIZE), bytes[3..CHUNK_SIZE + 3]);
        assert_eq!(pending.chunks.len(), 3);
        assert_eq!(pending.take(MAX_READ), bytes[CHUNK_SIZE + 3..]);
        assert_eq!(pending.unread, 0);
        assert!(pending.chunks.is_empty());
    }
}
