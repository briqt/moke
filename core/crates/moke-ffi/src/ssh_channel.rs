// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Blocking channel operations. Reads and writes may run on separate platform threads.

use std::sync::Arc;

use crate::SshError;
use moke_ssh as ssh;

#[derive(uniffi::Record)]
pub struct SshPty {
    pub cols: u32,
    pub rows: u32,
    pub px: u32,
    pub py: u32,
}

impl From<SshPty> for ssh::Pty {
    fn from(pty: SshPty) -> Self {
        Self {
            cols: pty.cols,
            rows: pty.rows,
            px: pty.px,
            py: pty.py,
        }
    }
}

#[derive(uniffi::Enum)]
pub enum SshChannelRead {
    Data { bytes: Vec<u8> },
    Eof { exit_status: Option<u32> },
}

impl From<ssh::ChannelRead> for SshChannelRead {
    fn from(result: ssh::ChannelRead) -> Self {
        match result {
            ssh::ChannelRead::Data(bytes) => Self::Data { bytes },
            ssh::ChannelRead::Eof { exit_status } => Self::Eof { exit_status },
        }
    }
}

#[derive(uniffi::Object)]
pub struct SshShell(pub(crate) ssh::ShellChannel);

#[uniffi::export]
impl SshShell {
    pub fn read(&self, max: u32) -> Result<SshChannelRead, SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.read(max))?.into())
    }

    pub fn write(&self, data: Vec<u8>) -> Result<(), SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.write(&data))?)
    }

    pub fn resize(&self, pty: SshPty) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.resize(pty.into()),
        )?)
    }

    pub fn cancel(&self) {
        self.0.close()
    }
}

#[uniffi::export(foreign)]
pub trait SshStreamObserver: Send + Sync {
    fn on_eviction(&self);
}

#[derive(uniffi::Object)]
pub struct SshStream(pub(crate) ssh::ByteStream);

#[uniffi::export]
impl SshStream {
    pub fn observe_eviction(&self, observer: Arc<dyn SshStreamObserver>) {
        self.0.on_eviction(move || observer.on_eviction());
    }

    pub fn evicted(&self) -> bool {
        self.0.evicted()
    }

    pub fn peer_closed_cleanly(&self) -> bool {
        self.0.peer_closed_cleanly()
    }

    pub fn read(&self, max: u32) -> Result<SshChannelRead, SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.read(max))?.into())
    }

    pub fn write(&self, data: Vec<u8>) -> Result<(), SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.write(&data))?)
    }

    pub fn shutdown_write(&self) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.shutdown_write(),
        )?)
    }

    pub fn finish(&self) {
        self.0.finish()
    }

    pub fn cancel(&self) {
        self.0.close()
    }
}
