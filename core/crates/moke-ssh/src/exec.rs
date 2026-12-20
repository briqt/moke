// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Single-use, bounded command channels. Never replay an uncertain remote operation.

use std::sync::Mutex;
use std::time::Duration;

use russh::{Channel, ChannelMsg, client};
use tokio::time::timeout;
use zeroize::Zeroizing;

use crate::runtime::SshExecutor;
use crate::session::Stop;
use crate::{IoKind, SshError};

const OUTPUT_LIMIT: usize = 262_144;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ExecOutcome {
    StillOpen,
    Closed {
        exit_status: Option<u32>,
        stdout: Option<String>,
        stderr: Option<String>,
    },
}

/// Keep draining after overflow: an unread channel can stall all channels on this connection.
struct Output(Option<Zeroizing<Vec<u8>>>);

impl Output {
    fn append(&mut self, data: &[u8]) {
        if let Some(bytes) = &mut self.0 {
            if data.len() > OUTPUT_LIMIT - bytes.len() {
                self.0 = None;
            } else {
                bytes.extend_from_slice(data);
            }
        }
    }

    fn text(self) -> Option<String> {
        self.0
            .and_then(|mut bytes| String::from_utf8(std::mem::take(&mut *bytes)).ok())
    }

    fn sensitive(&self) -> Option<&str> {
        std::str::from_utf8(self.0.as_ref()?).ok()
    }
}

pub struct ExecChannel {
    executor: SshExecutor,
    channel: Mutex<Option<Channel<client::Msg>>>,
    connection: Stop,
    closed: Stop,
}

impl ExecChannel {
    pub(crate) fn new(
        executor: SshExecutor,
        channel: Channel<client::Msg>,
        connection: Stop,
    ) -> Self {
        Self {
            executor,
            channel: Mutex::new(Some(channel)),
            connection,
            closed: Stop::new(),
        }
    }

    pub async fn run(
        &self,
        command: &str,
        limit: Duration,
        read_stderr: bool,
    ) -> Result<ExecOutcome, SshError> {
        Ok(self
            .run_with(
                command,
                limit,
                read_stderr,
                false,
                |exit_status, stdout, stderr| ExecOutcome::Closed {
                    exit_status,
                    stdout: stdout.text(),
                    stderr: stderr.text(),
                },
            )
            .await?
            .unwrap_or(ExecOutcome::StillOpen))
    }

    /// Parse sensitive command output by reference. The buffers are wiped on
    /// every exit, including overflow, invalid text, cancellation and timeout.
    pub async fn run_sensitive<T>(
        &self,
        command: &str,
        limit: Duration,
        parse: impl FnOnce(Option<u32>, Option<&str>, Option<&str>) -> T,
    ) -> Result<Option<T>, SshError> {
        self.run_with(command, limit, true, true, |status, out, err| {
            parse(status, out.sensitive(), err.sensitive())
        })
        .await
    }

    async fn run_with<T>(
        &self,
        command: &str,
        limit: Duration,
        read_stderr: bool,
        sensitive: bool,
        finish: impl FnOnce(Option<u32>, Output, Output) -> T,
    ) -> Result<Option<T>, SshError> {
        if self.closed.stopped() || self.connection.stopped() {
            return Err(SshError::Cancelled);
        }
        let Some(mut channel) = self.channel.lock().unwrap().take() else {
            return Err(SshError::protocol("command channel already used"));
        };
        let result = tokio::select! {
            biased;
            _ = self.connection.cancelled() => Err(SshError::Cancelled),
            _ = self.closed.cancelled() => Err(SshError::Cancelled),
            outcome = timeout(limit, collect(&mut channel, command, read_stderr, sensitive)) => {
                outcome.map_or(Ok(None), |r| r.map(|(status, out, err)| Some(finish(status, out, err))))
            }
        };
        if !matches!(result, Ok(Some(_))) {
            close_channel(&self.executor, channel);
        }
        result
    }

    pub fn close(&self) {
        self.closed.cancel();
        if let Some(channel) = self.channel.lock().unwrap().take() {
            close_channel(&self.executor, channel);
        }
    }
}

impl Drop for ExecChannel {
    fn drop(&mut self) {
        self.close();
    }
}

fn close_channel(executor: &SshExecutor, channel: Channel<client::Msg>) {
    // Unblock the session reader before queuing CLOSE on a busy connection.
    let (reader, writer) = channel.split();
    drop(reader);
    executor.spawn(async move {
        // The caller has already returned. Allow a congested sender to recover
        // while still bounding the lifetime of this detached task.
        let _ = timeout(Duration::from_secs(30), writer.close()).await;
    });
}

async fn collect(
    channel: &mut Channel<client::Msg>,
    command: &str,
    read_stderr: bool,
    sensitive: bool,
) -> Result<(Option<u32>, Output, Output), SshError> {
    channel.exec(true, command).await?;
    // The bounded sensitive buffers never leave a former allocation behind.
    let buffer = || Zeroizing::new(Vec::with_capacity(if sensitive { OUTPUT_LIMIT } else { 0 }));
    let mut stdout = Output(Some(buffer()));
    let mut stderr = Output(read_stderr.then(buffer));
    let mut status = None;
    while let Some(msg) = channel.wait().await {
        match msg {
            ChannelMsg::Data { data } => stdout.append(&data),
            ChannelMsg::ExtendedData { data, ext: 1 } => stderr.append(&data),
            ChannelMsg::ExitStatus { exit_status } => status = Some(exit_status),
            ChannelMsg::Failure => return Err(SshError::protocol("exec request refused")),
            ChannelMsg::Close => {
                return Ok((status, stdout, stderr));
            }
            _ => {}
        }
    }
    // Only an explicit channel close proves that all the output was received.
    Err(SshError::Io {
        kind: IoKind::Reset,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn output_is_all_or_nothing_and_can_span_utf8_boundaries() {
        let mut out = Output(Some(Zeroizing::new(vec![b'x'; OUTPUT_LIMIT - 2])));
        out.append(&[0xc3]);
        out.append(&[0xa9]);
        let text = out.text().unwrap();
        assert_eq!(text.len(), OUTPUT_LIMIT);
        assert!(text.ends_with('é'));
        let mut out = Output(Some(Zeroizing::new(vec![b'x'; OUTPUT_LIMIT])));
        out.append(b"y");
        out.append(b"z");
        assert_eq!(out.text(), None);
        for invalid in [
            vec![0xff],
            vec![0xc3, 0x28],
            vec![0xe4, 0xb8],
            vec![0xc0, 0xaf],
            vec![0xed, 0xa0, 0x80],
            vec![0xf4, 0x90, 0x80, 0x80],
        ] {
            assert_eq!(Output(Some(Zeroizing::new(invalid))).text(), None);
        }
    }
}
