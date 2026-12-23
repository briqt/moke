// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Wipe credential fields owned by the backup and its preview, including
//! copies in the change lists. This does not cover external record owners.
use super::Preview;
use moke_domain::store::{Bundle, RestoreHost, RestoreKey, RestoreNetwork, RestoreSnapshot, Value};
use zeroize::{Zeroize, Zeroizing};

pub(super) struct Opened(Bundle);

impl Opened {
    pub(super) fn protect(file: Bundle) -> Zeroizing<Self> {
        Zeroizing::new(Self(file))
    }
}

impl std::ops::Deref for Opened {
    type Target = Bundle;
    fn deref(&self) -> &Bundle {
        &self.0
    }
}

impl std::ops::DerefMut for Opened {
    fn deref_mut(&mut self) -> &mut Bundle {
        &mut self.0
    }
}

fn hosts(rows: &mut [RestoreHost]) {
    for row in rows {
        row.username.zeroize();
        row.password.zeroize();
        row.private_key_pem.zeroize();
        row.passphrase.zeroize();
        row.startup_command.zeroize();
        row.login_command.zeroize();
        row.forward_ports.zeroize();
    }
}

fn keys(rows: &mut [RestoreKey]) {
    for row in rows {
        row.private_key_pem.zeroize();
        row.passphrase.zeroize();
        row.public_key.zeroize();
    }
}

fn networks(rows: &mut [RestoreNetwork]) {
    for row in rows {
        row.username.zeroize();
        row.password.zeroize();
        row.control_url.zeroize();
        row.extra_ca_pem.zeroize();
    }
}

fn snapshot(data: &mut RestoreSnapshot) {
    hosts(&mut data.hosts);
    networks(&mut data.networks);
    keys(&mut data.keys);
}

fn strings(value: &mut Value) {
    match value {
        Value::String(s) => s.zeroize(),
        Value::Object(map) => map.values_mut().for_each(strings),
        Value::Array(items) => items.iter_mut().for_each(strings),
        _ => {}
    }
}

impl Zeroize for Opened {
    fn zeroize(&mut self) {
        snapshot(&mut self.0.snapshot);
        strings(&mut self.0.settings);
        #[cfg(test)]
        super::tests::after_wipe(&self.0);
    }
}

impl Zeroize for Preview {
    fn zeroize(&mut self) {
        snapshot(&mut self.local);
        strings(&mut self.prefs);
        if let Some(p) = &mut self.changes.hosts {
            for rows in [
                &mut p.result,
                &mut p.added,
                &mut p.updated,
                &mut p.removed,
                &mut p.skipped,
            ] {
                hosts(rows);
            }
        }
        if let Some(p) = &mut self.changes.keys {
            for rows in [&mut p.result, &mut p.added, &mut p.updated, &mut p.removed] {
                keys(rows);
            }
        }
        if let Some(p) = &mut self.changes.networks {
            for rows in [
                &mut p.result,
                &mut p.added,
                &mut p.updated,
                &mut p.removed,
                &mut p.identity_reset,
                &mut p.skipped,
            ] {
                networks(rows);
            }
        }
    }
}
