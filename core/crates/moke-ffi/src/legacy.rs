// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Synchronous adapters for external calling threads only.
use moke_ssh::runtime::SshExecutor;
use std::sync::LazyLock;

pub(crate) static KERNEL: LazyLock<moke_kernel::Kernel> = LazyLock::new(moke_kernel::Kernel::new);

pub(crate) fn wait<F: Future>(executor: &SshExecutor, work: F) -> F::Output {
    assert!(
        tokio::runtime::Handle::try_current().is_err(),
        "blocking entry requires an external thread"
    );
    executor.handle().block_on(work)
}
