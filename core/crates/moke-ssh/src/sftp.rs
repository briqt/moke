// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! SFTP v3 on one authenticated route. File operations use explicit offsets and
//! acknowledge a complete batch before advancing the caller's transfer checkpoint.

use std::future::poll_fn;
use std::sync::Arc;
use std::task::Poll;

use russh::{Channel, ChannelMsg, client::Msg};
use russh_sftp::client::{RawSftpSession, error::Error, rawsession::Limits};
use russh_sftp::extensions;
use russh_sftp::protocol::{FileAttributes, Name, OpenFlags, SftpHandle, StatusCode, VERSION};
use tokio::sync::Mutex;

use crate::{SshError, runtime, session::Stop};

const MAX_BATCH: usize = 2 * 1024 * 1024;
const BLOCK: usize = 32 * 1024;
const WINDOW: usize = 16;
const TIMEOUT_SECS: u64 = 30;

/// Mode includes the file type. Missing values must not become evidence of
/// private permissions or a match with the account whose numeric ID is zero.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SftpAttrs {
    pub size: Option<u64>,
    pub mtime: Option<u32>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub mode: Option<u32>,
}

impl From<FileAttributes> for SftpAttrs {
    fn from(attrs: FileAttributes) -> Self {
        Self {
            size: attrs.size,
            mtime: attrs.mtime,
            uid: attrs.uid,
            gid: attrs.gid,
            mode: attrs.permissions,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SftpEntry {
    pub name: String,
    pub attrs: SftpAttrs,
}

fn permissions(mode: Option<u32>) -> FileAttributes {
    FileAttributes {
        permissions: mode,
        ..FileAttributes::empty()
    }
}

fn single_name(name: Name) -> Result<String, SshError> {
    let [file] = name
        .files
        .try_into()
        .map_err(|_| SshError::protocol("expected a single path"))?;
    file.filename
        .into_string()
        .map_err(|_| SshError::protocol("invalid path encoding"))
}

struct State {
    raw: RawSftpSession,
    connection: Stop,
    jump: Stop,
    closed: Stop,
    limits: Limits,
    posix_rename: bool,
}

impl State {
    async fn run<T>(
        &self,
        operation: impl Future<Output = Result<T, SshError>>,
    ) -> Result<T, SshError> {
        tokio::select! {
            biased;
            _ = self.connection.cancelled() => Err(SshError::Cancelled),
            _ = self.closed.cancelled() => Err(SshError::Cancelled),
            result = operation => result,
        }
    }
}

pub struct SftpClient(Arc<State>);

impl SftpClient {
    pub(crate) async fn start(
        mut channel: Channel<Msg>,
        connection: Stop,
        jump: Stop,
    ) -> Result<Self, SshError> {
        channel.request_subsystem(true, "sftp").await?;
        loop {
            match channel.wait().await {
                Some(ChannelMsg::Success) => break,
                Some(ChannelMsg::WindowAdjusted { .. }) => continue,
                _ => return Err(SshError::protocol("SFTP subsystem unavailable")),
            }
        }
        let mut raw = RawSftpSession::new(channel.into_stream());
        raw.set_timeout(TIMEOUT_SECS);
        let version = raw.init().await?;
        if version.version != VERSION {
            return Err(SshError::protocol("unsupported SFTP version"));
        }
        let supports = |name: &str| version.extensions.get(name).is_some_and(|v| v == "1");
        let limits = if supports(extensions::LIMITS) {
            let limits = Limits::from(raw.limits().await?);
            raw.set_limits(limits);
            limits
        } else {
            Limits::default()
        };
        Ok(Self(Arc::new(State {
            raw,
            connection,
            jump,
            closed: Stop::new(),
            limits,
            posix_rename: supports(extensions::POSIX_RENAME),
        })))
    }

    pub async fn canonicalize(&self, path: &str) -> Result<String, SshError> {
        self.0
            .run(async { single_name(self.0.raw.realpath(path).await?) })
            .await
    }

    pub async fn readlink(&self, path: &str) -> Result<String, SshError> {
        self.0
            .run(async { single_name(self.0.raw.readlink(path).await?) })
            .await
    }

    pub async fn stat(&self, path: &str) -> Result<SftpAttrs, SshError> {
        self.0
            .run(async { Ok(self.0.raw.stat(path).await?.attrs.into()) })
            .await
    }

    pub async fn lstat(&self, path: &str) -> Result<SftpAttrs, SshError> {
        self.0
            .run(async { Ok(self.0.raw.lstat(path).await?.attrs.into()) })
            .await
    }

    /// Include dot entries. An unrepresentable name stays invalid: never substitute
    /// a different, addressable name or silently omit it from a recursive operation.
    pub async fn list(&self, path: &str) -> Result<Vec<SftpEntry>, SshError> {
        self.0
            .run(async {
                let raw = &self.0.raw;
                let handle = raw.opendir(path).await?.handle;
                let mut entries = Vec::new();
                let result = loop {
                    match raw.readdir(&handle).await {
                        Ok(page) if page.files.is_empty() => {
                            break Err(SshError::protocol("empty directory page"));
                        }
                        Ok(page) => entries.extend(page.files.into_iter().map(|file| SftpEntry {
                            name: file.filename.into_string().unwrap_or_default(),
                            attrs: file.attrs.into(),
                        })),
                        Err(Error::Status(s)) if s.status_code == StatusCode::Eof => {
                            break Ok(entries);
                        }
                        Err(err) => break Err(err.into()),
                    }
                };
                let close = raw.close(handle).await;
                let entries = result?;
                close?;
                Ok(entries)
            })
            .await
    }

    pub async fn mkdir(&self, path: &str, mode: Option<u32>) -> Result<(), SshError> {
        self.0
            .run(async {
                self.0.raw.mkdir(path, permissions(mode)).await?;
                Ok(())
            })
            .await
    }

    pub async fn rmdir(&self, path: &str) -> Result<(), SshError> {
        self.0
            .run(async {
                self.0.raw.rmdir(path).await?;
                Ok(())
            })
            .await
    }

    pub async fn remove(&self, path: &str) -> Result<(), SshError> {
        self.0
            .run(async {
                self.0.raw.remove(path).await?;
                Ok(())
            })
            .await
    }

    pub async fn chmod(&self, path: &str, mode: u32) -> Result<(), SshError> {
        self.0
            .run(async {
                self.0.raw.setstat(path, permissions(Some(mode))).await?;
                Ok(())
            })
            .await
    }

    pub async fn rename(&self, old: &str, new: &str, overwrite: bool) -> Result<(), SshError> {
        self.0
            .run(async {
                if overwrite {
                    if !self.0.posix_rename {
                        return Err(SshError::Sftp {
                            status: StatusCode::OpUnsupported as u32,
                        });
                    }
                    self.0.raw.posix_rename(old, new).await?;
                } else {
                    self.0.raw.rename(old, new).await?;
                }
                Ok(())
            })
            .await
    }

    pub async fn open(
        &self,
        path: &str,
        flags: u32,
        mode: Option<u32>,
    ) -> Result<SftpFile, SshError> {
        self.0
            .run(async {
                let flags = OpenFlags::from_bits(flags)
                    .ok_or_else(|| SshError::protocol("invalid open flags"))?;
                let handle = self
                    .0
                    .raw
                    .open(path, flags, permissions(mode))
                    .await?
                    .handle;
                Ok(SftpFile {
                    state: self.0.clone(),
                    handle: Mutex::new(Some(handle)),
                })
            })
            .await
    }

    /// Wake waiters first and close the route without performing blocking I/O.
    pub fn abort(&self) {
        self.0.connection.cancel();
        self.0.jump.cancel();
        self.close();
    }

    pub fn close(&self) {
        if !self.0.closed.stopped() {
            self.0.closed.cancel();
            let _ = self.0.raw.close_session();
        }
    }
}

impl Drop for SftpClient {
    fn drop(&mut self) {
        self.close();
    }
}

/// Serialize explicit-offset operations with close. Cancellation never waits on this lock.
pub struct SftpFile {
    state: Arc<State>,
    handle: Mutex<Option<SftpHandle>>,
}

fn check_range(offset: u64, len: usize) -> Result<(), SshError> {
    if len > MAX_BATCH || offset.checked_add(len as u64).is_none() {
        return Err(SshError::protocol("invalid file range"));
    }
    Ok(())
}

/// Cap each request independently of the transfer batch. Packet length excludes
/// the four-byte framing length. DATA has 9 header bytes, WRITE has 21 plus handle.
fn block_size(limit: Option<u64>, packet: Option<u64>, header: usize) -> Result<usize, SshError> {
    let size = (BLOCK as u64)
        .min(limit.unwrap_or(u64::MAX))
        .min(packet.unwrap_or(u64::MAX).saturating_sub(header as u64));
    if size == 0 {
        return Err(SshError::protocol("invalid SFTP packet limit"));
    }
    Ok(size as usize)
}

impl SftpFile {
    pub async fn stat(&self) -> Result<SftpAttrs, SshError> {
        self.state
            .run(async {
                let file = self.handle.lock().await;
                let file = file.as_ref().ok_or(SshError::Cancelled)?;
                Ok(self.state.raw.fstat(file).await?.attrs.into())
            })
            .await
    }

    pub async fn set_len(&self, len: u64) -> Result<(), SshError> {
        self.state
            .run(async {
                let file = self.handle.lock().await;
                let file = file.as_ref().ok_or(SshError::Cancelled)?;
                self.state
                    .raw
                    .fsetstat(
                        file,
                        FileAttributes {
                            size: Some(len),
                            ..FileAttributes::empty()
                        },
                    )
                    .await?;
                Ok(())
            })
            .await
    }

    /// An empty result means EOF. A short read returns only the contiguous prefix,
    /// so the next request starts at the first unseen byte even on short-packet servers.
    pub async fn read_at(&self, offset: u64, len: u32) -> Result<Vec<u8>, SshError> {
        let len = len as usize;
        check_range(offset, len)?;
        self.state
            .run(async {
                let file = self.handle.lock().await;
                let file = file.as_ref().ok_or(SshError::Cancelled)?;
                let limits = self.state.limits;
                let block = block_size(limits.read_len, limits.packet_len, 9)?;
                if len <= block {
                    return read_block(&self.state.raw, file, offset, len).await;
                }
                let mut bytes = Vec::with_capacity(len);
                while bytes.len() < len {
                    // The first poll submits a request. Poll in offset order on this
                    // task so sequential servers see an ordered pipeline. Replies
                    // may arrive in any order, but only a contiguous prefix is used.
                    let mut pending = Vec::with_capacity(WINDOW);
                    for pos in (bytes.len()..len).step_by(block).take(WINDOW) {
                        let size = block.min(len - pos);
                        let mut read =
                            Box::pin(read_block(&self.state.raw, file, offset + pos as u64, size));
                        let first = poll_fn(|cx| Poll::Ready(read.as_mut().poll(cx))).await;
                        pending.push((size, first, read));
                    }
                    for (size, first, read) in pending {
                        let data = match first {
                            Poll::Ready(result) => result?,
                            Poll::Pending => read.await?,
                        };
                        bytes.extend_from_slice(&data);
                        if data.len() < size {
                            return Ok(bytes);
                        }
                    }
                }
                Ok(bytes)
            })
            .await
    }

    /// Requests are issued in file order. A missing or negative acknowledgement
    /// fails the entire batch, even if later offsets have already been written.
    pub async fn write_at(&self, offset: u64, data: &[u8]) -> Result<(), SshError> {
        check_range(offset, data.len())?;
        self.state
            .run(async {
                let file = self.handle.lock().await;
                let file = file.as_ref().ok_or(SshError::Cancelled)?;
                let limits = self.state.limits;
                let block = block_size(
                    limits.write_len,
                    limits.packet_len,
                    21 + file.as_bytes().len(),
                )?;
                let mut next = offset;
                for window in data.chunks(WINDOW * block) {
                    let mut acks = Vec::with_capacity(WINDOW);
                    for chunk in window.chunks(block) {
                        acks.push(self.state.raw.write_nowait(file, next, chunk)?);
                        next += chunk.len() as u64;
                    }
                    for ack in acks {
                        ack.await?;
                    }
                }
                Ok(())
            })
            .await
    }

    pub async fn close(&self) -> Result<(), SshError> {
        self.state
            .run(async {
                let mut file = self.handle.lock().await;
                if let Some(handle) = file.take() {
                    self.state.raw.close(handle).await?;
                }
                Ok(())
            })
            .await
    }
}

impl Drop for SftpFile {
    fn drop(&mut self) {
        if let Some(handle) = self.handle.get_mut().take() {
            let state = self.state.clone();
            runtime::runtime().spawn(async move {
                let _ = state
                    .run(async {
                        state.raw.close(handle).await?;
                        Ok(())
                    })
                    .await;
            });
        }
    }
}

async fn read_block(
    raw: &RawSftpSession,
    handle: &SftpHandle,
    offset: u64,
    len: usize,
) -> Result<Vec<u8>, SshError> {
    if len == 0 {
        return Ok(Vec::new());
    }
    match raw.read(handle, offset, len as u32).await {
        Ok(packet) if packet.data.is_empty() || packet.data.len() > len => {
            Err(SshError::protocol("invalid SFTP data length"))
        }
        Ok(packet) => Ok(packet.data),
        Err(Error::Status(s)) if s.status_code == StatusCode::Eof => Ok(Vec::new()),
        Err(error) => Err(error.into()),
    }
}

#[cfg(test)]
mod tests;
