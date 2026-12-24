// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! File pages: one connection and serial jobs per page, run by the kernel.
//! The host admits a page under a root it allocated and closes it through
//! that root.
use crate::SshError;
use moke_domain::{EffectiveTarget, PreviewFormat};
use moke_kernel::{
    control::OperationId,
    files::{
        self, LocalRefusal,
        local::HostFiles,
        page::{self as kernel_page, Page},
        registry::{Kind, Refusal},
        remote::{Dialer, SshHandshake},
    },
};
use moke_ssh::{
    HostKeys, SftpAttrs,
    save::{SaveEvidence, SaveRequest, SaveResult},
};
use std::sync::{Arc, Mutex};

#[derive(Debug, uniffi::Error)]
pub enum FileError {
    /// The connection could not be established. The host renders the
    /// failure it recorded for `dial`, the request number of that dial's
    /// preparation, otherwise this error; `None` when no preparation reached
    /// the host.
    Connect {
        error: SshError,
        dial: Option<u64>,
    },
    Operation {
        error: SshError,
    },
    Local {
        kind: LocalRefusal,
    },
    Directory,
    Busy,
    Gone,
    /// Not the server the text or the listing came from. Nothing was sent.
    OtherServer,
    /// The connection the answered question was asked on ended. Nothing was
    /// sent.
    OtherConnection,
    Cancelled,
    /// What was listed is no longer what it was, or that cannot be told.
    /// Nothing was changed.
    Stale,
    /// A directory changed while it was being deleted. Some of what it held
    /// may be gone.
    PartlyDeleted,
}
impl std::fmt::Display for FileError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}
impl std::error::Error for FileError {}
impl From<files::FileError> for FileError {
    fn from(error: files::FileError) -> Self {
        use files::FileError as E;
        match error {
            E::Connect { error, dial } => Self::Connect {
                error: error.into(),
                dial,
            },
            E::Operation { error } => Self::Operation {
                error: error.into(),
            },
            E::Local { kind } => Self::Local { kind },
            E::Directory => Self::Directory,
            E::Busy => Self::Busy,
            E::Gone => Self::Gone,
            E::OtherServer => Self::OtherServer,
            E::OtherConnection => Self::OtherConnection,
            E::Cancelled => Self::Cancelled,
            E::Stale => Self::Stale,
            E::PartlyDeleted => Self::PartlyDeleted,
        }
    }
}

#[derive(uniffi::Record)]
pub struct PageEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub is_link: bool,
    pub size: i64,
    pub mtime: i64,
    pub permissions: String,
    /// As the server told it, the entry's type included.
    pub mode: Option<u32>,
}

/// A directory as it was listed. A change in it names it again, and is made
/// only while `path` still leads there.
#[derive(uniffi::Record)]
pub struct PageDirectory {
    /// The path it was asked for by, which it is shown with.
    pub path: String,
    /// The path what it holds is changed below, free of links if possible.
    pub own: String,
    /// Where its server says that `path` leads, if it does.
    pub leads: Option<String>,
}
impl From<PageDirectory> for kernel_page::Directory {
    fn from(d: PageDirectory) -> Self {
        Self {
            path: d.path,
            own: d.own,
            leads: d.leads,
        }
    }
}

/// What a directory holds and who said so.
#[derive(uniffi::Record)]
pub struct PageListing {
    pub directory: PageDirectory,
    pub entries: Vec<PageEntry>,
    pub server: HostKeys,
}

#[derive(uniffi::Record)]
pub struct PageStat {
    pub size: i64,
    pub mtime: i64,
    pub is_dir: bool,
}

#[derive(uniffi::Record)]
pub struct PageSnapshot {
    pub path: String,
    pub attrs: SftpAttrs,
    pub link: bool,
    pub evidence: Option<SaveEvidence>,
    /// Who said so, and who what is read of the file comes from.
    pub server: HostKeys,
}
impl From<kernel_page::Snapshot> for PageSnapshot {
    fn from(s: kernel_page::Snapshot) -> Self {
        Self {
            path: s.path,
            attrs: s.attrs,
            link: s.link,
            evidence: s.evidence,
            server: s.server,
        }
    }
}

#[derive(uniffi::Enum)]
pub enum PagePreview {
    Confirm {
        snapshot: PageSnapshot,
        format: PreviewFormat,
        soft: i64,
        text: bool,
    },
    OversizedText {
        snapshot: PageSnapshot,
        hard: i64,
    },
    OversizedMedia {
        snapshot: PageSnapshot,
        format: PreviewFormat,
        hard: i64,
    },
    Binary {
        snapshot: PageSnapshot,
    },
    Text {
        snapshot: PageSnapshot,
        format: PreviewFormat,
        size: i64,
        bytes: Vec<u8>,
    },
    /// A private copy the host receives by `token`.
    Stored {
        snapshot: PageSnapshot,
        format: PreviewFormat,
        size: i64,
        token: u64,
        text: bool,
    },
}

#[derive(uniffi::Record)]
pub struct PageTail {
    pub snapshot: PageSnapshot,
    pub offset: i64,
    pub bytes: Vec<u8>,
}

#[derive(uniffi::Record)]
pub struct PageProgress {
    pub read: u64,
    pub loaded: i64,
    pub total: i64,
}

#[derive(uniffi::Enum)]
pub enum PageChange {
    Mkdir {
        dir: PageDirectory,
        name: String,
    },
    Create {
        dir: PageDirectory,
        name: String,
    },
    Rename {
        dir: PageDirectory,
        current: String,
        name: String,
    },
    Delete {
        dir: PageDirectory,
        name: String,
        /// What it was listed with.
        mode: Option<u32>,
    },
    Save {
        request: SaveRequest,
        /// The connection of the question this save answers, which it stays
        /// on.
        answers: Option<u64>,
    },
}

#[derive(uniffi::Enum)]
pub enum PageChanged {
    Done,
    Path { path: String },
    Created { snapshot: PageSnapshot },
    Exists,
    Invalid,
    Saved {
        result: SaveResult,
        /// The SHA-256 of the file a check found, if it could be read.
        content: Option<Vec<u8>>,
        /// The connection it ran on.
        connection: u64,
    },
}

fn copied(result: &SaveResult) -> SaveResult {
    match result {
        SaveResult::Conflict {
            observed,
            temporary_left,
        } => SaveResult::Conflict {
            observed: observed.clone(),
            temporary_left: *temporary_left,
        },
        SaveResult::NotWritten {
            stage,
            reason,
            temporary_left,
        } => SaveResult::NotWritten {
            stage: *stage,
            reason: reason.clone(),
            temporary_left: *temporary_left,
        },
        SaveResult::Committed { snapshot } => SaveResult::Committed {
            snapshot: snapshot.clone(),
        },
        SaveResult::CommittedNeedsRefresh { reason } => SaveResult::CommittedNeedsRefresh {
            reason: reason.clone(),
        },
        SaveResult::PossiblyPartial { stage } => SaveResult::PossiblyPartial { stage: *stage },
        SaveResult::Unknown {
            stage,
            temporary_left,
        } => SaveResult::Unknown {
            stage: *stage,
            temporary_left: *temporary_left,
        },
    }
}

fn kept(kept: &kernel_page::Kept) -> Result<PageChanged, FileError> {
    use kernel_page::Changed as C;
    match kept.as_ref() {
        Ok(C::Done) => Ok(PageChanged::Done),
        Ok(C::Path(path)) => Ok(PageChanged::Path { path: path.clone() }),
        Ok(C::Created(snapshot)) => Ok(PageChanged::Created {
            snapshot: snapshot.clone().into(),
        }),
        Ok(C::Exists) => Ok(PageChanged::Exists),
        Ok(C::Invalid) => Ok(PageChanged::Invalid),
        Ok(C::Saved {
            result,
            content,
            connection,
        }) => Ok(PageChanged::Saved {
            result: copied(result),
            content: content.map(|digest| digest.to_vec()),
            connection: *connection,
        }),
        Err(error) => Err(error.clone().into()),
    }
}

/// A file page admitted under the host's root. Dropping it does not close
/// it: the host cancels and drains its root.
#[derive(uniffi::Object)]
pub struct FilePage(Page);

/// Admits a file page under `root` that dials `target` through the host's
/// platform answers for `root`.
#[uniffi::export]
pub async fn open_file_page(
    root: OperationId,
    target: EffectiveTarget,
    epoch: u64,
    binding: OperationId,
) -> Result<Arc<FilePage>, FileError> {
    let kernel = crate::runtime::kernel();
    let owner = kernel.files.admit(root, Kind::Page, files::transfer::stamp(binding,&target,epoch)).map_err(|r| match r {
        Refusal::Busy | Refusal::Duplicate => FileError::Busy,
        Refusal::Revoked => FileError::Cancelled,
    })?;
    let target = Arc::new(target);
    let notice = Arc::new(Mutex::new(None));
    let connector = Dialer {
        port: kernel.port.clone(),
        root,
        target: target.clone(),
        epoch,
        handshake: SshHandshake {
            target,
            executor: kernel.ssh.clone(),
        },
        notice: notice.clone(),
    };
    let local = HostFiles {
        port: kernel.port.clone(),
        root,
        lane: kernel.lane.clone(),
    };
    let page = Page::open(
        owner,
        connector,
        local,
        kernel.lane.clone(),
        &kernel.pools,
        notice,
        kernel.handle(),
    )?;
    Ok(Arc::new(FilePage(page)))
}

#[uniffi::export]
impl FilePage {
    /// Connects once, without retrying a failed handshake.
    pub async fn connect(&self) -> Result<(), FileError> {
        Ok(self.0.connect().await?)
    }
    pub async fn home(&self) -> Result<String, FileError> {
        Ok(self.0.home().await?)
    }
    pub async fn canonicalize(&self, path: String) -> Result<String, FileError> {
        Ok(self.0.canonicalize(path).await?)
    }
    pub async fn list(&self, path: String) -> Result<PageListing, FileError> {
        let listing = self.0.list(path).await?;
        let entries = listing
            .entries
            .into_iter()
            .map(|e| PageEntry {
                name: e.name,
                path: e.path,
                is_dir: e.is_dir,
                is_link: e.is_link,
                size: e.size,
                mtime: e.mtime,
                permissions: e.permissions,
                mode: e.mode,
            })
            .collect();
        Ok(PageListing {
            directory: PageDirectory {
                path: listing.directory.path,
                own: listing.directory.own,
                leads: listing.directory.leads,
            },
            entries,
            server: listing.server,
        })
    }
    pub async fn stat(&self, path: String) -> Result<Option<PageStat>, FileError> {
        Ok(self.0.stat(path).await?.map(|s| PageStat {
            size: s.size,
            mtime: s.mtime,
            is_dir: s.is_dir,
        }))
    }
    /// The entry `name` of `dir` itself, not a link's target, or none when
    /// missing. Only `server` is asked, where a file is about to be put.
    pub async fn inspect(
        &self,
        dir: PageDirectory,
        name: String,
        server: HostKeys,
    ) -> Result<Option<SftpAttrs>, FileError> {
        Ok(self.0.inspect(dir.into(), name, server).await?)
    }
    pub async fn snapshot(&self, path: String) -> Result<PageSnapshot, FileError> {
        Ok(self.0.snapshot(path).await?.into())
    }
    /// `read` groups the private copies this read creates. With `server` the
    /// file is read from it and nobody else.
    pub async fn preview(
        &self,
        path: String,
        confirmed: bool,
        read: u64,
        server: Option<HostKeys>,
    ) -> Result<PagePreview, FileError> {
        use kernel_page::Preview as P;
        Ok(match self.0.preview(path, confirmed, read, server).await? {
            P::Confirm {
                snapshot,
                format,
                soft,
                text,
            } => PagePreview::Confirm {
                snapshot: snapshot.into(),
                format,
                soft,
                text,
            },
            P::OversizedText { snapshot, hard } => PagePreview::OversizedText {
                snapshot: snapshot.into(),
                hard,
            },
            P::OversizedMedia {
                snapshot,
                format,
                hard,
            } => PagePreview::OversizedMedia {
                snapshot: snapshot.into(),
                format,
                hard,
            },
            P::Binary { snapshot } => PagePreview::Binary {
                snapshot: snapshot.into(),
            },
            P::Text {
                snapshot,
                format,
                size,
                bytes,
            } => PagePreview::Text {
                snapshot: snapshot.into(),
                format,
                size,
                bytes,
            },
            P::Stored {
                snapshot,
                format,
                size,
                token,
                text,
            } => PagePreview::Stored {
                snapshot: snapshot.into(),
                format,
                size,
                token,
                text,
            },
        })
    }
    /// With `server` the file is read from it and nobody else.
    pub async fn tail(
        &self,
        path: String,
        server: Option<HostKeys>,
    ) -> Result<PageTail, FileError> {
        let tail = self.0.tail(path, server).await?;
        Ok(PageTail {
            snapshot: tail.snapshot.into(),
            offset: tail.offset,
            bytes: tail.bytes,
        })
    }
    /// Copies a file into a private copy named `name`; returns its token. It
    /// is read from `server`, where it was found, and nobody else.
    pub async fn export(
        &self,
        path: String,
        name: String,
        read: u64,
        server: HostKeys,
    ) -> Result<u64, FileError> {
        Ok(self.0.export(path, name, read, server).await?)
    }
    /// Standard output of `command` on this page's connection, if it
    /// succeeded.
    pub async fn probe(&self, command: String) -> Result<Option<String>, FileError> {
        Ok(self.0.probe(command).await?)
    }
    /// Runs `change` once for `serial`; a repeated serial returns the kept
    /// result instead of running again. `server` is who showed what is
    /// changed. The change is made there and nowhere else.
    pub async fn change(
        &self,
        serial: u64,
        server: HostKeys,
        change: PageChange,
    ) -> Result<PageChanged, FileError> {
        use kernel_page::Change as C;
        let change = match change {
            PageChange::Mkdir { dir, name } => C::Mkdir {
                dir: dir.into(),
                name,
            },
            PageChange::Create { dir, name } => C::Create {
                dir: dir.into(),
                name,
            },
            PageChange::Rename { dir, current, name } => C::Rename {
                dir: dir.into(),
                current,
                name,
            },
            PageChange::Delete { dir, name, mode } => C::Delete {
                dir: dir.into(),
                name,
                mode,
            },
            PageChange::Save { request, answers } => C::Save { request, answers },
        };
        kept(&self.0.change(serial, server, change).await?)
    }
    /// The kept result of `serial`, waiting while it runs; none once it is
    /// unknown or acknowledged.
    pub async fn outcome(&self, serial: u64) -> Result<Option<PageChanged>, FileError> {
        self.0.outcome(serial).await.map(|k| kept(&k)).transpose()
    }
    pub async fn ack(&self, serial: u64) -> bool {
        self.0.ack(serial)
    }
    /// Takes the notice of the last dial, once.
    pub async fn notice(&self) -> Option<String> {
        self.0.notice()
    }
    /// The progress of the latest content read once it differs from `seen`.
    pub async fn progress(&self, seen: PageProgress) -> PageProgress {
        let mut progress = self.0.progress();
        let current = progress
            .wait_for(|p| p.read != seen.read || p.loaded != seen.loaded || p.total != seen.total)
            .await
            .map(|p| *p)
            .unwrap_or_default();
        PageProgress {
            read: current.read,
            loaded: current.loaded,
            total: current.total,
        }
    }
}

#[cfg(feature = "vt")]
mod batches {
    use super::*;
    use moke_kernel::files::attach::{Attachment, Error, Source as AttachSource};
    use moke_kernel::rules::Context as TerminalContext;
    use tokio::sync::watch;

    #[uniffi::remote(Record)]
    pub struct AttachSource {
        pub uri: String,
        pub name: Option<String>,
        pub mime: Option<String>,
        pub fallback: String,
    }

    #[derive(uniffi::Enum)]
    pub enum AttachResult {
        Uploaded {
            directory: String,
            paths: Vec<String>,
            inserted: bool,
        },
        Unsafe {
            directory: String,
        },
        MissingUser,
        NoName,
    }

    #[derive(uniffi::Object)]
    pub struct AttachBatch {
        job: Mutex<Option<Attachment<'static, Dialer<SshHandshake>, HostFiles>>>,
        session: OperationId,
        insert: Option<TerminalContext>,
        progress: watch::Receiver<u64>,
    }

    /// The server the terminal `session` is on, as soon as it is ready. Stays
    /// after its end. None if it ends before that, or has none.
    #[uniffi::export]
    pub async fn terminal_server(session: OperationId) -> Option<HostKeys> {
        let port = &crate::runtime::kernel().port;
        let terminal = port.session(session).await.ok().flatten()?;
        terminal.server_once_ready().await
    }

    /// Admission only. No source or connection is opened until the host starts the batch.
    /// Its files go to the server the terminal `session` is with.
    #[uniffi::export]
    pub async fn open_attachment(
        root: OperationId,
        session: OperationId,
        insert: Option<TerminalContext>,
        target: EffectiveTarget,
        epoch: u64,
        binding: OperationId,
    ) -> Result<Arc<AttachBatch>, FileError> {
        let kernel = crate::runtime::kernel();
        let owner = kernel
            .files
            .admit(root, Kind::Attachment { session: Some(session) }, files::transfer::stamp(binding,&target,epoch))
            .map_err(|e| if e == Refusal::Revoked { FileError::Cancelled } else { FileError::Busy })?;
        let (progress, receiver) = watch::channel(0);
        let target = Arc::new(target);
        let job = Attachment {
            owner,
            connector: Dialer {
                port: kernel.port.clone(),
                root,
                target: target.clone(),
                epoch,
                handshake: SshHandshake {
                    target,
                    executor: kernel.ssh.clone(),
                },
                notice: Arc::default(),
            },
            local: HostFiles {
                port: kernel.port.clone(),
                root,
                lane: kernel.lane.clone(),
            },
            lane: kernel.lane.clone(),
            pools: &kernel.pools,
            progress,
        };
        Ok(Arc::new(AttachBatch {
            job: Mutex::new(Some(job)),
            session,
            insert,
            progress: receiver,
        }))
    }

    #[uniffi::export]
    impl AttachBatch {
        /// The latest byte count, or none after the last report.
        pub async fn progress_after(&self, after: u64) -> Option<u64> {
            let mut receiver = self.progress.clone();
            receiver.wait_for(|n| *n > after).await.ok().map(|v| *v)
        }

        pub async fn upload(&self, sources: Vec<AttachSource>) -> Result<AttachResult, FileError> {
            let job = self.job.lock().unwrap().take().ok_or(FileError::Gone)?;
            let kernel = crate::runtime::kernel();
            let session = self.session;
            let insert = self.insert;
            kernel
                .handle()
                .spawn(async move {
                    match job.run_batch(&kernel.files, session, insert, sources).await {
                        Ok((uploaded, inserted)) => Ok(AttachResult::Uploaded {
                            directory: uploaded.directory,
                            paths: uploaded.paths,
                            inserted,
                        }),
                        Err(Error::Unsafe(directory)) => Ok(AttachResult::Unsafe { directory }),
                        Err(Error::NoName) => Ok(AttachResult::NoName),
                        Err(Error::MissingUser) => Ok(AttachResult::MissingUser),
                        Err(Error::File(error)) => Err(error.into()),
                    }
                })
                .await
                .map_err(|_| FileError::Gone)?
        }
    }
}
