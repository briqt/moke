// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Who a file belongs to that is to take the place of another. A new file gets
//! the account that makes it, and a group that may come from its directory. The
//! permissions of the original would then speak of other people.

use super::{FileAttributes, SftpAttrs, SftpFile, SshError, save};

/// Which of the owner and the group of the original a new file is known to
/// have. Where the server does not tell those of the original, there is nothing
/// to keep. Where it does and says nothing of the new file, they are not kept.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Ownership {
    pub uid: bool,
    pub gid: bool,
}

impl Ownership {
    /// `new` is `None` if the server does not describe the new file.
    pub fn between(original: &SftpAttrs, new: Option<&SftpAttrs>) -> Self {
        let uid = new.and_then(|new| new.uid);
        let gid = new.and_then(|new| new.gid);
        Self {
            uid: original.uid.is_none() || original.uid == uid,
            gid: original.gid.is_none() || original.gid == gid,
        }
    }

    pub(super) fn kept(self) -> bool {
        self.uid && self.gid
    }

    /// The permissions of the original that the new file can have without
    /// admitting anyone. In another group, the members of either one change
    /// sides with everybody else, so both sides get only what both had. And
    /// nothing runs as an account or a group it did not run as.
    pub fn permissions(self, original: &SftpAttrs) -> Option<u32> {
        original.mode.map(|mode| self.narrowed(mode & 0o7777))
    }

    fn narrowed(self, mut mode: u32) -> u32 {
        if !self.uid {
            mode &= !0o4000;
        }
        if !self.gid {
            let both = (mode >> 3) & mode & 0o007;
            mode = (mode & 0o5700) | (both << 3) | both;
        }
        mode
    }

    /// Whether the new file can have `mode` as it is. The old owner is now one
    /// of the group or of everybody, and whoever saves is not any more, so with
    /// another owner either all of them can read it or nobody can.
    pub(super) fn allows(self, mode: u32) -> bool {
        self.narrowed(mode) == mode && (self.uid || matches!(mode & 0o444, 0 | 0o444))
    }
}

impl SftpFile {
    /// Gives this file, which is to take the place of `original`, the owner
    /// and the group of that as far as the server allows it, and returns what
    /// it is then. To be done before others may open it.
    pub async fn adopt_owner(
        &self,
        original: &SftpAttrs,
    ) -> Result<(Ownership, SftpAttrs), SshError> {
        let mut now = self.stat().await?;
        if let Some((wanted, made)) = save::owner(original).zip(save::owner(&now)) {
            // Only an administrator gives files away, but whoever made one may
            // hand it to a group they are in.
            let mut tries = vec![wanted];
            if wanted.0 != made.0 {
                tries.push((made.0, wanted.1));
            }
            for next in tries {
                if save::owner(&now) != Some(next) {
                    match self.set_owner(next).await {
                        Ok(()) => now = self.stat().await?,
                        Err(error) if save::refused(&error) => continue,
                        Err(error) => return Err(error),
                    }
                }
                if save::owner(&now) == Some(next) {
                    break;
                }
            }
        }
        Ok((Ownership::between(original, Some(&now)), now))
    }

    async fn set_owner(&self, (uid, gid): (u32, u32)) -> Result<(), SshError> {
        self.state
            .run(async {
                let file = self.handle.lock().await;
                let file = file.as_ref().ok_or(SshError::Cancelled)?;
                let owner = FileAttributes {
                    uid: Some(uid),
                    gid: Some(gid),
                    ..FileAttributes::empty()
                };
                self.state.raw.fsetstat(file, owner).await?;
                Ok(())
            })
            .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn permissions_admit_nobody_on_account_of_another_owner_or_group() {
        let kept = |uid, gid| Ownership { uid, gid };
        // The mode, what is left of it with another group, and whether a file
        // may take the place of one of another group, and of another owner.
        for (mode, narrowed, group, owner) in [
            (0o644, 0o644, true, true),
            (0o755, 0o755, true, true),
            (0o600, 0o600, true, false),
            (0o000, 0o000, true, true),
            // The other way round: only the old owner could not read these.
            (0o044, 0o044, true, false),
            (0o055, 0o055, true, false),
            (0o640, 0o600, false, false),
            (0o660, 0o600, false, false),
            (0o664, 0o644, false, true),
            (0o750, 0o700, false, false),
            // Whoever is only in the old group could not read these two.
            (0o604, 0o600, false, false),
            (0o404, 0o400, false, false),
            (0o646, 0o644, false, true),
            (0o2755, 0o0755, false, true),
            (0o4755, 0o4755, true, false),
        ] {
            assert_eq!(kept(true, false).narrowed(mode), narrowed, "{mode:o}");
            assert_eq!(kept(true, false).allows(mode), group, "{mode:o}");
            assert_eq!(kept(false, true).allows(mode), owner, "{mode:o}");
            assert_eq!(kept(false, false).allows(mode), group && owner, "{mode:o}");
            assert!(kept(true, true).allows(mode), "{mode:o}");
        }
        let attrs = |uid, gid| SftpAttrs {
            size: None,
            mtime: None,
            uid,
            gid,
            mode: Some(0o100640),
        };
        let original = attrs(Some(0), Some(7));
        for (new, uid, gid, permissions) in [
            (attrs(Some(0), Some(7)), true, true, 0o640),
            (attrs(Some(0), Some(8)), true, false, 0o600),
            (attrs(Some(1), Some(7)), false, true, 0o640),
            (attrs(None, None), false, false, 0o600),
        ] {
            let ownership = Ownership::between(&original, Some(&new));
            assert_eq!(ownership, kept(uid, gid));
            assert_eq!(ownership.permissions(&original), Some(permissions));
        }
        // Only an original nobody was ever told of has nothing to keep.
        assert_eq!(Ownership::between(&original, None), kept(false, false));
        let untold = attrs(None, None);
        assert_eq!(Ownership::between(&untold, None), kept(true, true));
        assert_eq!(
            Ownership::between(&untold, Some(&original)),
            kept(true, true)
        );
    }
}
