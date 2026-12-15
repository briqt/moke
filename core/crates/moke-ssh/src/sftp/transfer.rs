// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Checked transfer handles. No path is reopened between sampling and mutation.
use super::{Mutex, OpenFlags, SftpAttrs, SftpClient, SftpFile, SshError, save};

const SAMPLE: u64 = 64 * 1024;
const BATCH: usize = 512 * 1024;

struct Pending {
    path: String,
    offset: u64,
    bytes: Vec<u8>,
}

/// One instance per queued upload. Never serialized or shared with a new task.
#[derive(Default)]
pub struct UploadCheckpoint(Mutex<Option<Pending>>);

impl UploadCheckpoint {
    pub async fn write(
        &self,
        file: &SftpFile,
        path: &str,
        offset: u64,
        bytes: Vec<u8>,
    ) -> Result<(), SshError> {
        if bytes.is_empty()
            || bytes.len() > BATCH
            || offset
                .checked_add(bytes.len() as u64)
                .is_none_or(|p| p > i64::MAX as u64)
        {
            return Err(SshError::protocol("invalid upload batch"));
        }
        let mut pending = self.0.lock().await;
        let batch = pending.insert(Pending {
            path: path.into(),
            offset,
            bytes,
        });
        // The queue can still be cancelled before it records this acknowledgement.
        // Keep the last batch until the next write or a verified reopen supersedes it.
        file.write_at(offset, &batch.bytes).await
    }
}

impl Pending {
    fn prefix(&self, path: &str, offset: u64, end: u64) -> Option<&[u8]> {
        if self.path != path || self.offset != offset {
            return None;
        }
        self.bytes
            .get(..usize::try_from(end.checked_sub(offset)?).ok()?)
    }
}

impl SftpFile {
    async fn matches_range(&self, offset: u64, sample: &[u8]) -> Result<bool, SshError> {
        let mut matched = 0;
        while matched < sample.len() {
            let data = self
                .read_at(
                    offset + matched as u64,
                    (sample.len() - matched).min(super::BLOCK) as u32,
                )
                .await?;
            if data.is_empty() || !sample[matched..].starts_with(&data) {
                return Ok(false);
            }
            matched += data.len();
        }
        Ok(true)
    }

    pub(super) async fn matches_tail(&self, offset: u64, sample: &[u8]) -> Result<bool, SshError> {
        let len = offset.min(SAMPLE);
        if sample.len() as u64 != len {
            return Ok(false);
        }
        self.matches_range(offset - len, sample).await
    }
}

fn compatible_source(a: &SftpAttrs, b: &SftpAttrs, resume: bool) -> bool {
    fn agree<T: PartialEq>(a: Option<T>, b: Option<T>) -> bool {
        a.zip(b).is_none_or(|(x, y)| x == y)
    }
    [a, b].iter().all(|s| {
        s.mode.is_none_or(|m| m & 0o170000 == 0o100000)
            && s.size.is_none_or(|v| v <= i64::MAX as u64)
            && (!resume || (s.size.is_some() && s.mtime.is_some()))
    }) && agree(a.size, b.size)
        && agree(a.mtime, b.mtime)
        && agree(a.mode, b.mode)
        && agree(a.uid.zip(a.gid), b.uid.zip(b.gid))
}

impl SftpClient {
    /// A missing expectation authorizes only exclusive creation. Existing files
    /// must match both the path and the handle before a write or a tail repair.
    pub async fn open_upload_checked(
        &self,
        path: &str,
        expected: Option<&SftpAttrs>,
        offset: u64,
        total: Option<u64>,
        sample: &[u8],
        checkpoint: &UploadCheckpoint,
    ) -> Result<Option<SftpFile>, SshError> {
        if offset > i64::MAX as u64 || total.is_some_and(|n| n > i64::MAX as u64) {
            return Ok(None);
        }
        let Some(expected) = expected else {
            if offset != 0 || !sample.is_empty() {
                return Ok(None);
            }
            let flags = OpenFlags::WRITE | OpenFlags::CREATE | OpenFlags::EXCLUDE;
            return match self.open(path, flags.bits(), None).await {
                Ok(file) => Ok(Some(file)),
                Err(SshError::Sftp { status: 3 | 4 }) if self.lstat(path).await.is_ok() => Ok(None),
                Err(error) => Err(error),
            };
        };
        if save::regular(expected).is_err() || !save::same(expected, &self.lstat(path).await?) {
            return Ok(None);
        }
        let size = expected.size.unwrap();
        if offset > 0
            && (size < offset
                || total.is_none_or(|length| size > length)
                || size - offset > BATCH as u64)
        {
            return Ok(None);
        }
        let flags = if offset == 0 {
            OpenFlags::WRITE
        } else {
            OpenFlags::READ | OpenFlags::WRITE
        };
        let file = self.open(path, flags.bits(), None).await?;
        let checked = async {
            if !save::same(expected, &file.stat().await?)
                || !file.matches_tail(offset, sample).await?
            {
                return Ok(false);
            }
            let mut pending = checkpoint.0.lock().await;
            if offset > 0 && size > offset {
                let Some(extra) = pending.as_ref().and_then(|p| p.prefix(path, offset, size))
                else {
                    return Ok(false);
                };
                if !file.matches_range(offset, extra).await? {
                    return Ok(false);
                }
            }
            if !save::same(expected, &self.lstat(path).await?)
                || !save::same(expected, &file.stat().await?)
            {
                return Ok(false);
            }
            if offset == 0 || size > offset {
                file.set_len(offset).await?;
            }
            *pending = None;
            Ok(true)
        }
        .await;
        match checked {
            Ok(true) => Ok(Some(file)),
            other => {
                let _ = file.close().await;
                other.map(|_| None)
            }
        }
    }

    /// Verify the already open read handle before opening the local sink.
    pub async fn verify_download(
        &self,
        file: &SftpFile,
        path: &str,
        expected: &SftpAttrs,
        offset: u64,
        sample: &[u8],
    ) -> Result<bool, SshError> {
        if !std::sync::Arc::ptr_eq(&self.0, &file.state)
            || offset > i64::MAX as u64
            || (offset > 0 && expected.size.is_none_or(|size| size < offset))
        {
            return Ok(false);
        }
        let resume = offset > 0;
        let before = file.stat().await?;
        if !compatible_source(expected, &before, resume)
            || !file.matches_tail(offset, sample).await?
        {
            return Ok(false);
        }
        let entry = self.stat(path).await?;
        let handle = file.stat().await?;
        // Either reply can supply ownership. A saved owner must remain verifiable.
        let owner = entry.uid.zip(entry.gid).or(handle.uid.zip(handle.gid));
        Ok(compatible_source(expected, &entry, resume)
            && compatible_source(expected, &handle, resume)
            && compatible_source(&entry, &handle, resume)
            && compatible_source(&before, &handle, resume)
            && (!resume || expected.uid.zip(expected.gid).is_none() || owner.is_some()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn downloads_compare_shared_metadata_but_require_resume_identity() {
        let path = SftpAttrs {
            size: Some(7),
            mtime: Some(0),
            uid: Some(0),
            gid: Some(1),
            mode: Some(0o100600),
        };
        let handle = SftpAttrs {
            uid: None,
            gid: None,
            mode: None,
            ..path.clone()
        };
        assert!(compatible_source(&handle, &handle, false));
        assert!(compatible_source(&path, &handle, true));
        for partial in [
            SftpAttrs {
                size: None,
                ..handle.clone()
            },
            SftpAttrs {
                mtime: None,
                ..handle.clone()
            },
        ] {
            assert!(compatible_source(&path, &partial, false));
            assert!(!compatible_source(&path, &partial, true));
        }
        for changed in [
            SftpAttrs {
                size: Some(8),
                ..path.clone()
            },
            SftpAttrs {
                mtime: Some(1),
                ..path.clone()
            },
            SftpAttrs {
                uid: Some(1),
                ..path.clone()
            },
            SftpAttrs {
                mode: Some(0o100644),
                ..path.clone()
            },
            SftpAttrs {
                mode: Some(0o40700),
                ..path.clone()
            },
        ] {
            assert!(!compatible_source(&path, &changed, false));
            assert!(!compatible_source(&path, &changed, true));
        }
    }

    #[test]
    fn only_the_adjacent_pending_prefix_can_be_repaired() {
        let p = Pending {
            path: "file".into(),
            offset: 7,
            bytes: vec![1, 2, 3],
        };
        assert_eq!(p.prefix("file", 7, 9), Some(&[1, 2][..]));
        assert_eq!(p.prefix("file", 7, 10), Some(&[1, 2, 3][..]));
        for (path, start, end) in [
            ("file", 7, 11),
            ("file", 7, 6),
            ("other", 7, 9),
            ("file", 6, 7),
        ] {
            assert!(p.prefix(path, start, end).is_none());
        }
    }
}
