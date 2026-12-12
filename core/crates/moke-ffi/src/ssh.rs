// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

/// Version of the SSH core linked into this library.
#[uniffi::export]
pub fn ssh_core_version() -> String {
    moke_ssh::version().to_owned()
}
