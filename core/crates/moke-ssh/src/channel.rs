// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Pull-based terminal and forwarding channels. The SSH reader never calls the
//! platform. A stalled channel is closed at its buffer limit, so it cannot
//! block packet delivery or keepalive replies on the rest of the connection.

use std::collections::VecDeque;
use std::sync::{Arc, Mutex as StateLock};
use std::time::Duration;

use russh::{Channel, ChannelMsg, ChannelReadHalf, ChannelWriteHalf, client::Msg};
use tokio::sync::{Mutex, Notify};
use tokio::time::{Instant, timeout, timeout_at};

use crate::{IoKind, SshError, runtime, session::Stop};

const MAX_READ: usize = 1024 * 1024;
const FORWARD_LIMIT: usize = 1024 * 1024;
// A terminal can fall behind during rendering and app transitions. Allow a
// longer burst, but never silently splice output across a discarded region.
const TERMINAL_LIMIT: usize = 128 * 1024 * 1024;
const CHUNK_SIZE: usize = 64 * 1024;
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

/// The SSH transport replenishes its window on arrival. Its per-channel
/// receiver must always be drained, even if nobody calls read() for a while.
struct Inbox {
    limit: usize,
    state: StateLock<Pending>,
    changed: Notify,
}

impl Inbox {
    fn push(&self, data: &[u8]) -> Result<(), SshError> {
        if data.is_empty() {
            return Ok(());
        }
        let mut pending = self.state.lock().unwrap();
        if pending.end.is_some() {
            return Err(reset());
        }
        if data.len() > self.limit - pending.unread {
            // Detach the backlog under the lock, then free it outside the lock.
            let backlog = std::mem::take(&mut *pending);
            drop(pending);
            drop(backlog);
            return Err(reset());
        }
        let wake = pending.unread == 0;
        pending.append(data);
        drop(pending);
        if wake {
            self.changed.notify_waiters();
        }
        Ok(())
    }

    fn finish(&self, result: End) {
        self.state.lock().unwrap().end.get_or_insert(result);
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
                    return Ok(ChannelRead::Data(pending.take(max)));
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
    connection: Stop,
    closed: Stop,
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

impl Stream {
    fn pair(channel: Channel<Msg>, connection: Stop, limit: usize) -> (Self, Pump) {
        let (channel, writer) = channel.split();
        let inbox = Arc::new(Inbox {
            limit,
            state: StateLock::default(),
            changed: Notify::new(),
        });
        let stream = Self {
            connection,
            closed: Stop::new(),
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
        tokio::spawn(async move {
            let result = tokio::select! {
                biased;
                _ = connection.cancelled() => Err(SshError::Cancelled),
                _ = closed.cancelled() => Err(SshError::Cancelled),
                result = pump.drain(shell) => result,
            };
            let failed = result.is_err();
            pump.inbox.finish(result);
            // Drop the receiver before asking the session to send CLOSE: the
            // session may already be waiting to send us another packet.
            drop(pump);
            peer_closed.cancel();
            if failed && !connection.stopped() && close_sent.cancel_once() {
                let _ = timeout(Duration::from_secs(1), writer.close()).await;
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

    async fn shutdown_write(&self) -> Result<(), SshError> {
        self.send(async {
            let mut sent_eof = self.sent_eof.lock().await;
            if !*sent_eof {
                self.writer.eof().await?;
                *sent_eof = true;
            }
            Ok(())
        })
        .await
    }

    fn close(&self) {
        if self.closed.cancel_once() && !self.connection.stopped() && self.close_sent.cancel_once()
        {
            let writer = self.writer.clone();
            runtime::runtime().spawn(async move {
                let _ = timeout(Duration::from_secs(1), writer.close()).await;
            });
        }
    }
}

impl Drop for Stream {
    fn drop(&mut self) {
        self.close();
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
                    self.inbox.push(&data)?;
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
                Some(ChannelMsg::Data { data }) => self.inbox.push(&data)?,
                Some(ChannelMsg::ExtendedData { data, ext: 1 }) if shell => {
                    self.inbox.push(&data)?;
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
                Some(ChannelMsg::Close) => return Ok(status),
                Some(_) => {}
                // Losing the session task without a protocol close is a disconnect.
                None => return Err(reset()),
            }
        }
    }
}

pub struct ShellChannel(Stream);

impl ShellChannel {
    pub(crate) async fn start(
        channel: Channel<Msg>,
        connection: Stop,
        pty: Pty,
        command: Option<&str>,
    ) -> Result<Self, SshError> {
        let (stream, mut pump) = Stream::pair(channel, connection, TERMINAL_LIMIT);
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
    pub(crate) fn new(channel: Channel<Msg>, connection: Stop) -> Self {
        let (stream, pump) = Stream::pair(channel, connection, FORWARD_LIMIT);
        stream.start(pump, false);
        Self(stream)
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

    pub fn close(&self) {
        self.0.close();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
