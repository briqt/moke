// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::local_relay::KEY_LEN;
use moke_mosh::Error;
use std::fmt;
use zeroize::Zeroizing;

/// The random key of one relay lease, drawn from the operating system for
/// each lease. It proves this client's datagrams to the local relay and is
/// unrelated to the session key. Never printed; wiped on drop.
pub struct LocalAuth(Zeroizing<[u8; KEY_LEN]>);

impl LocalAuth {
    pub fn generate() -> Result<Self, Error> {
        let mut key = Zeroizing::new([0; KEY_LEN]);
        getrandom::getrandom(&mut *key).map_err(|_| Error::Closed)?;
        Ok(Self(key))
    }

    /// For the single call that hands the key to the relay.
    pub fn expose(&self) -> &[u8; KEY_LEN] {
        &self.0
    }

    #[cfg(test)]
    pub(super) fn fixed(key: [u8; KEY_LEN]) -> Self {
        Self(Zeroizing::new(key))
    }
}

impl fmt::Debug for LocalAuth {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("LocalAuth(..)")
    }
}
