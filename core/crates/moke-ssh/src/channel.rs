// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Pull-based terminal and forwarding channels. The SSH reader never calls the
//! platform. Each channel drains bursts into its own bounded, lossless buffer.

use std::sync::{Arc, OnceLock};
use std::time::Duration;

use russh::{Channel, ChannelMsg, ChannelReadHalf, ChannelWriteHalf, client::Msg};
use tokio::io::{AsyncReadExt, AsyncWriteExt, DuplexStream, duplex};
use tokio::sync::Mutex;
use tokio::time::{Instant, timeout, timeout_at};

use crate::{IoKind, SshError, runtime, session::Stop};

const BUFFER_BYTES: usize = 1024 * 1024;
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

struct Stream {
    connection: Stop,
    closed: Stop,
    peer_closed: Stop,
    reader: Mutex<DuplexStream>,
    end: Arc<OnceLock<End>>,
    writer: Arc<ChannelWriteHalf<Msg>>,
    sent_eof: Mutex<bool>,
}

struct Pump {
    channel: ChannelReadHalf,
    output: DuplexStream,
}

impl Stream {
    fn pair(channel: Channel<Msg>, connection: Stop) -> (Self, Pump) {
        let (channel, writer) = channel.split();
        let (reader, output) = duplex(BUFFER_BYTES);
        let stream = Self {
            connection,
            closed: Stop::new(),
            peer_closed: Stop::new(),
            reader: Mutex::new(reader),
            end: Arc::new(OnceLock::new()),
            writer: Arc::new(writer),
            sent_eof: Mutex::new(false),
        };
        (stream, Pump { channel, output })
    }

    fn start(&self, mut pump: Pump, shell: bool) {
        let connection = self.connection.clone();
        let closed = self.closed.clone();
        let peer_closed = self.peer_closed.clone();
        let end = self.end.clone();
        tokio::spawn(async move {
            let result = tokio::select! {
                biased;
                _ = connection.cancelled() => Err(SshError::Cancelled),
                _ = closed.cancelled() => Err(SshError::Cancelled),
                result = pump.drain(shell, &end) => result,
            };
            // Store the outcome before dropping the producing end. A reader
            // sees queued bytes first and the final status on its next read.
            let _ = end.set(result);
            peer_closed.cancel();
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
        if max == 0 || max as usize > BUFFER_BYTES {
            return Err(SshError::protocol("invalid channel read size"));
        }
        self.active(async {
            let mut reader = self.reader.lock().await;
            let mut bytes = Vec::with_capacity(max as usize);
            if reader.read_buf(&mut bytes).await? != 0 {
                return Ok(ChannelRead::Data(bytes));
            }
            let exit_status = self.end.get().cloned().ok_or_else(reset)??;
            Ok(ChannelRead::Eof { exit_status })
        })
        .await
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
        if self.closed.cancel_once() && !self.connection.stopped() {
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
                    self.output.write_all(&data).await?;
                }
                None | Some(ChannelMsg::Close) => return Err(reset()),
                _ => return Err(SshError::protocol("terminal request refused")),
            }
        }
    }

    async fn drain(&mut self, shell: bool, end: &OnceLock<End>) -> End {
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
                Some(ChannelMsg::Data { data }) => self.output.write_all(&data).await?,
                Some(ChannelMsg::ExtendedData { data, ext: 1 }) if shell => {
                    self.output.write_all(&data).await?;
                }
                Some(ChannelMsg::ExitStatus { exit_status }) if shell => status = Some(exit_status),
                Some(ChannelMsg::Eof) if shell => {
                    // Exit status often follows EOF. Do not wait indefinitely
                    // for a peer which never sends the final channel close.
                    deadline.get_or_insert_with(|| Instant::now() + EXIT_WAIT);
                }
                Some(ChannelMsg::Eof) => {
                    // A forwarded TCP peer can still receive our remaining bytes.
                    let _ = end.set(Ok(None));
                    self.output.shutdown().await?;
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
        let (stream, mut pump) = Stream::pair(channel, connection);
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
        let (stream, pump) = Stream::pair(channel, connection);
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
