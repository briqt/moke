// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Blocking file operations on the shared SSH runtime. File and directory handles
//! stay in Rust; each editor save crosses the platform boundary once.

use std::sync::Arc;

use moke_ssh::{self as ssh, SftpAttrs, save::*};

use crate::SshError;

#[uniffi::remote(Record)]
pub struct SftpAttrs {
    pub size: Option<u64>,
    pub mtime: Option<u32>,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub mode: Option<u32>,
}

#[uniffi::remote(Record)]
pub struct SaveLink {
    pub raw: String,
    pub resolved: String,
}

#[uniffi::remote(Record)]
pub struct SaveEvidence {
    pub path: String,
    pub attrs: Option<SftpAttrs>,
    pub link: Option<SaveLink>,
    /// Only a conflict with a missing entry can authorize recreation.
    pub recreate_mask: Option<u32>,
}

#[uniffi::remote(Record)]
pub struct SaveRequest {
    pub path: String,
    pub expected: SaveEvidence,
    pub bytes: Vec<u8>,
    pub review_only: bool,
}

#[uniffi::remote(Enum)]
pub enum SaveStage {
    Verify,
    Create,
    Open,
    Write,
    Permissions,
    Close,
    Rename,
    Truncate,
    Cleanup,
}

#[uniffi::remote(Enum)]
pub enum SaveField {
    Size,
    Mtime,
    Mode,
}

#[uniffi::remote(Enum)]
pub enum SaveReason {
    MissingAttributes { fields: Vec<SaveField> },
    InvalidTarget,
    Denied,
    Failed,
}

#[uniffi::remote(Enum)]
pub enum SaveResult {
    Conflict {
        observed: SaveEvidence,
        temporary_left: bool,
    },
    NotWritten {
        stage: SaveStage,
        reason: SaveReason,
        temporary_left: bool,
    },
    Committed {
        snapshot: SaveEvidence,
    },
    CommittedNeedsRefresh {
        reason: SaveReason,
    },
    PossiblyPartial {
        stage: SaveStage,
    },
    Unknown {
        stage: SaveStage,
        temporary_left: bool,
    },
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
    pub fn open_upload_checked(
        &self,
        path: String,
        expected: Option<SftpAttrs>,
        offset: u64,
        total: Option<u64>,
        sample: Vec<u8>,
        checkpoint: Arc<UploadCheckpoint>,
    ) -> Result<Option<Arc<SftpFile>>, SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.open_upload_checked(
                &path,
                expected.as_ref(),
                offset,
                total,
                &sample,
                &checkpoint.0,
            ),
        )?
        .map(|file| Arc::new(SftpFile(file))))
    }

    pub fn verify_download(
        &self,
        file: Arc<SftpFile>,
        path: String,
        expected: SftpAttrs,
        offset: u64,
        sample: Vec<u8>,
    ) -> Result<bool, SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0
                .verify_download(&file.0, &path, &expected, offset, &sample),
        )?)
    }

    pub fn save_evidence(&self, path: String) -> Result<SaveEvidence, SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.save_evidence(&path),
        )?)
    }

    pub fn save_text(&self, request: SaveRequest) -> SaveResult {
        crate::legacy::wait(self.0.executor(), self.0.save_text(request))
    }

    pub fn canonicalize(&self, path: String) -> Result<String, SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.canonicalize(&path),
        )?)
    }

    pub fn readlink(&self, path: String) -> Result<String, SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.readlink(&path),
        )?)
    }

    pub fn list_dir(&self, path: String) -> Result<Vec<SftpDirEntry>, SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.list(&path))?
            .into_iter()
            .map(|entry| SftpDirEntry {
                name: entry.name,
                attrs: entry.attrs,
            })
            .collect())
    }

    pub fn stat(&self, path: String) -> Result<SftpAttrs, SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.stat(&path))?)
    }

    pub fn lstat(&self, path: String) -> Result<SftpAttrs, SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.lstat(&path))?)
    }

    pub fn open(
        &self,
        path: String,
        flags: u32,
        mode: Option<u32>,
    ) -> Result<Arc<SftpFile>, SshError> {
        Ok(Arc::new(SftpFile(crate::legacy::wait(
            self.0.executor(),
            self.0.open(&path, flags, mode),
        )?)))
    }

    pub fn mkdir(&self, path: String, mode: Option<u32>) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.mkdir(&path, mode),
        )?)
    }

    pub fn rmdir(&self, path: String) -> Result<(), SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.rmdir(&path))?)
    }

    pub fn remove(&self, path: String) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.remove(&path),
        )?)
    }

    pub fn chmod(&self, path: String, mode: u32) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.chmod(&path, mode),
        )?)
    }

    pub fn rename(&self, from: String, to: String, overwrite: bool) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.rename(&from, &to, overwrite),
        )?)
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
        Ok(crate::legacy::wait(self.0.executor(), self.0.stat())?)
    }

    pub fn read_at(&self, offset: u64, length: u32) -> Result<Vec<u8>, SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.read_at(offset, length),
        )?)
    }

    pub fn write_at(&self, offset: u64, data: Vec<u8>) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.write_at(offset, &data),
        )?)
    }

    pub fn set_len(&self, length: u64) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            self.0.executor(),
            self.0.set_len(length),
        )?)
    }

    /// Wait for the server's CLOSE reply before publishing a completed write.
    pub fn finish(&self) -> Result<(), SshError> {
        Ok(crate::legacy::wait(self.0.executor(), self.0.close())?)
    }
}

#[derive(uniffi::Object, Default)]
pub struct UploadCheckpoint(ssh::UploadCheckpoint);

#[uniffi::export]
impl UploadCheckpoint {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub fn write(
        &self,
        file: Arc<SftpFile>,
        path: String,
        offset: u64,
        data: Vec<u8>,
    ) -> Result<(), SshError> {
        Ok(crate::legacy::wait(
            file.0.executor(),
            self.0.write(&file.0, &path, offset, data),
        )?)
    }
}
