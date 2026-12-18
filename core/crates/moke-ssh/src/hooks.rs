// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The platform owns routes, trust decisions and credentials. The transport only asks for
//! authentication material after verifying the server key for the corresponding hop.

use crate::{Credential, HostKeyInfo, HostKeyVerdict, SshError};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Hop {
    Jump,
    Target,
}

/// One lease for a local network gateway. Never format or log its credentials.
pub struct DialTicket {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: String,
}

/// Callbacks may block. Ticket cleanup uses a separate worker.
pub trait SshHooks: Send + Sync + 'static {
    fn before_dial(&self, hop: Hop) -> Result<(), SshError>;
    /// Only the first hop uses a socket. None selects direct TCP.
    fn open_dial(&self, _hop: Hop) -> Result<Option<DialTicket>, SshError> {
        Ok(None)
    }
    fn dial_error(&self, _ticket: &DialTicket) -> Result<Option<String>, SshError> {
        Ok(None)
    }
    fn cancel_dial(&self, _ticket: &DialTicket) -> Result<(), SshError> {
        Ok(())
    }
    fn verify_host_key(&self, hop: Hop, key: &HostKeyInfo) -> Result<HostKeyVerdict, SshError>;
    fn credentials(&self, hop: Hop) -> Result<Credential, SshError>;
    fn auth_banner(&self, _hop: Hop, _text: &str) -> Result<(), SshError> {
        Ok(())
    }
}
