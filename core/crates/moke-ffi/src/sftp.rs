// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Blocking file operations on the shared SSH runtime. File and directory handles
//! stay in Rust; only metadata and bounded chunks cross the platform boundary.

use std::sync::Arc;

use moke_ssh::{self as ssh, runtime::block_on};

use crate::SshError;

#[derive(uniffi::Record)]
pub struct SftpAttrs {
    pub size: Option<u64>,
    pub mtime: Option<u32>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub mode: Option<u32>,
}

impl From<ssh::SftpAttrs> for SftpAttrs {
    fn from(a: ssh::SftpAttrs) -> Self {
        Self {
            size: a.size,
            mtime: a.mtime,
            uid: a.uid,
            gid: a.gid,
            mode: a.mode,
        }
    }
}

#[derive(uniffi::Record)]
pub struct SftpDirEntry {
    pub name: String,
    pub attrs: SftpAttrs,
}

#[derive(uniffi::Object)]
pub struct SftpClient(pub(crate) ssh::SftpClient);

#[uniffi::export]
impl SftpClient {
    pub fn canonicalize(&self, path: String) -> Result<String, SshError> {
        Ok(block_on(self.0.canonicalize(&path))?)
    }

    pub fn readlink(&self, path: String) -> Result<String, SshError> {
        Ok(block_on(self.0.readlink(&path))?)
    }

    pub fn list_dir(&self, path: String) -> Result<Vec<SftpDirEntry>, SshError> {
        Ok(block_on(self.0.list(&path))?
            .into_iter()
            .map(|entry| SftpDirEntry {
                name: entry.name,
                attrs: entry.attrs.into(),
            })
            .collect())
    }

    pub fn stat(&self, path: String) -> Result<SftpAttrs, SshError> {
        Ok(block_on(self.0.stat(&path))?.into())
    }

    pub fn lstat(&self, path: String) -> Result<SftpAttrs, SshError> {
        Ok(block_on(self.0.lstat(&path))?.into())
    }

    pub fn open(
        &self,
        path: String,
        flags: u32,
        mode: Option<u32>,
    ) -> Result<Arc<SftpFile>, SshError> {
        Ok(Arc::new(SftpFile(block_on(
            self.0.open(&path, flags, mode),
        )?)))
    }

    pub fn mkdir(&self, path: String, mode: Option<u32>) -> Result<(), SshError> {
        Ok(block_on(self.0.mkdir(&path, mode))?)
    }

    pub fn rmdir(&self, path: String) -> Result<(), SshError> {
        Ok(block_on(self.0.rmdir(&path))?)
    }

    pub fn remove(&self, path: String) -> Result<(), SshError> {
        Ok(block_on(self.0.remove(&path))?)
    }

    pub fn chmod(&self, path: String, mode: u32) -> Result<(), SshError> {
        Ok(block_on(self.0.chmod(&path, mode))?)
    }

    pub fn rename(&self, from: String, to: String, overwrite: bool) -> Result<(), SshError> {
        Ok(block_on(self.0.rename(&from, &to, overwrite))?)
    }

    pub fn abort(&self) {
        self.0.abort()
    }

    pub fn shutdown(&self) {
        self.0.close()
    }
}

#[derive(uniffi::Object)]
pub struct SftpFile(ssh::SftpFile);

#[uniffi::export]
impl SftpFile {
    pub fn stat(&self) -> Result<SftpAttrs, SshError> {
        Ok(block_on(self.0.stat())?.into())
    }

    pub fn read_at(&self, offset: u64, length: u32) -> Result<Vec<u8>, SshError> {
        Ok(block_on(self.0.read_at(offset, length))?)
    }

    pub fn write_at(&self, offset: u64, data: Vec<u8>) -> Result<(), SshError> {
        Ok(block_on(self.0.write_at(offset, &data))?)
    }

    pub fn rewind_upload(
        &self,
        offset: u64,
        expected: u64,
        sample: Vec<u8>,
    ) -> Result<bool, SshError> {
        Ok(block_on(self.0.rewind_upload(offset, expected, &sample))?)
    }

    pub fn set_len(&self, length: u64) -> Result<(), SshError> {
        Ok(block_on(self.0.set_len(length))?)
    }

    /// Wait for the server's CLOSE reply before publishing a completed write.
    pub fn finish(&self) -> Result<(), SshError> {
        Ok(block_on(self.0.close())?)
    }
}
