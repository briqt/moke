// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Opening a mosh terminal. Its resource guard is admitted with it.
use crate::vt::{VtSize, engine::terminal::TerminalSeed};
use crate::{Kernel, KernelError};
use moke_domain::EffectiveTarget;
use moke_kernel::{
    control::{Admission, OperationId},
    session::{MoshClient, MoshOptions, MoshText, Text as TerminalText},
};

#[uniffi::remote(Record)]
pub struct MoshText {
    pub failed: String,
    pub unavailable: String,
    pub server_missing: String,
    pub bootstrap_timeout: String,
    pub unparsed: String,
    pub server_exit_status: String,
    pub connect_failed: String,
    pub via_network: String,
    pub bootstrapping: String,
    pub client_starting: String,
}

/// The packaged client: executable, working directory and environment.
#[derive(uniffi::Record)]
pub struct MoshProgram {
    pub program: String,
    pub cwd: String,
    pub env: Vec<String>,
}

#[derive(uniffi::Record)]
pub struct MoshOpen {
    pub id: String,
    pub target: EffectiveTarget,
    pub epoch: u64,
    pub startup: Option<String>,
    pub observer: Option<String>,
    pub suppress_login: bool,
    /// `None` when no client is packaged.
    pub client: Option<MoshProgram>,
    pub mosh_text: MoshText,
    pub text: TerminalText,
    pub size: VtSize,
    pub cursor: u8,
    pub colors: Vec<i32>,
    /// Remote ports forwarded as `localhost:port` once the terminal is ready.
    pub forwards: Vec<u16>,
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
            client: spec.client.map(|c| MoshClient {
                program: c.program,
                cwd: c.cwd,
                env: c.env,
            }),
            text: spec.mosh_text,
        };
        let executor = crate::runtime::kernel().ssh.clone();
        Ok(self.0.open_mosh(op, guard, executor, seed, options).await?)
    }
}
