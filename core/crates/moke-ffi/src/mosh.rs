// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Opening a mosh terminal. Its resource guard is admitted with it.
use crate::vt::{VtSize, engine::terminal::TerminalSeed};
use crate::{Kernel, KernelError};
use moke_domain::EffectiveTarget;
use moke_kernel::{
    control::{Admission, OperationId},
    session::{MoshOptions, MoshText, Text as TerminalText},
};
use moke_ssh::HostKeys;

#[uniffi::remote(Record)]
pub struct MoshText {
    pub failed: String,
    pub server_missing: String,
    pub bootstrap_timeout: String,
    pub unparsed: String,
    pub server_exit_status: String,
    pub via_network: String,
    pub bootstrapping: String,
    pub client_starting: String,
}

#[derive(uniffi::Record)]
pub struct MoshOpen {
    pub id: String,
    pub target: EffectiveTarget,
    pub epoch: u64,
    pub startup: Option<String>,
    pub observer: Option<String>,
    pub suppress_login: bool,
    pub mosh_text: MoshText,
    pub text: TerminalText,
    pub size: VtSize,
    pub cursor: u8,
    pub colors: Vec<i32>,
    /// Remote ports forwarded as `localhost:port` once the terminal is ready.
    pub forwards: Vec<u16>,
    /// The only server to connect to, for a terminal opened on behalf of
    /// another one. The claim of the step that opens it says which.
    pub server: Option<HostKeys>,
}

#[uniffi::export]
impl Kernel {
    /// Admits a mosh terminal `op` and its resource guard `guard`, a later
    /// root, together or not at all.
    pub async fn open_mosh(
        &self,
        op: OperationId,
        guard: OperationId,
        spec: MoshOpen,
    ) -> Result<Admission, KernelError> {
        let seed = TerminalSeed {
            id: spec.id,
            target: spec.target,
            epoch: spec.epoch,
            text: spec.text,
            size: spec.size,
            cursor: spec.cursor,
            colors: spec.colors,
            forwards: spec.forwards,
        };
        let Some(seed) = seed.seed() else {
            return Ok(Admission::Invalid);
        };
        let options = MoshOptions {
            startup: spec.startup,
            observer: spec.observer,
            suppress_login: spec.suppress_login,
            text: spec.mosh_text,
            server: spec.server,
        };
        let kernel = crate::runtime::kernel();
        let (executor, pools) = (kernel.ssh.clone(), kernel.pools.clone());
        Ok(self
            .0
            .open_mosh(op, guard, executor, pools, seed, options)
            .await?)
    }
}
