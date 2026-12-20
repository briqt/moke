// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Kernel terminals whose link never leaves the device.
use crate::vt::{
    VtSize,
    engine::terminal::{TerminalSeed, open_session},
};
use crate::{Kernel, KernelError};
use moke_domain::{EffectiveTarget, RouteAuth, RouteEndpoint, RouteHost};
use moke_kernel::{
    control::{Admission, OperationId},
    session::{Local, Text},
};

#[derive(uniffi::Enum)]
pub enum LocalKind {
    /// Draws `sample` as link output in every size, until stopped.
    Preview { sample: Vec<u8> },
    /// Fails at once with the text's generic failure line.
    Refused,
}

#[derive(uniffi::Record)]
pub struct LocalOpen {
    pub id: String,
    pub kind: LocalKind,
    pub text: Text,
    pub size: VtSize,
    pub cursor: u8,
    pub colors: Vec<i32>,
}

/// A local link has no route. Admission outside the multiplexer reads only
/// the id, and the link makes no platform request that could read this.
fn no_target() -> EffectiveTarget {
    EffectiveTarget {
        host: RouteHost {
            id: String::new(),
            endpoint: RouteEndpoint {
                address: String::new(),
                port: 0,
                username: String::new(),
            },
            telnet: false,
            use_mosh: false,
            auth: RouteAuth::Password,
            jump_id: String::new(),
            network_id: String::new(),
        },
        jump: None,
        network: None,
    }
}

#[uniffi::export]
impl Kernel {
    /// `Invalid` for a sample over the preview limit.
    pub async fn open_local(
        &self,
        op: OperationId,
        spec: LocalOpen,
    ) -> Result<Admission, KernelError> {
        let local = match spec.kind {
            LocalKind::Preview { sample } => match Local::preview(sample) {
                Some(local) => local,
                None => return Ok(Admission::Invalid),
            },
            LocalKind::Refused => Local::Refused,
        };
        let (membership, connector) = local.link();
        let seed = TerminalSeed {
            id: spec.id,
            target: no_target(),
            epoch: 0,
            text: spec.text,
            size: spec.size,
            cursor: spec.cursor,
            colors: spec.colors,
            // A local link lends nothing, so it never forwards.
            forwards: Vec::new(),
        };
        open_session(self, op, seed, membership, connector).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use moke_kernel::session::PREVIEW_LIMIT;

    #[test]
    fn an_oversized_sample_is_invalid() {
        let kernel = crate::runtime::kernel();
        let open = |sample: Vec<u8>, serial| {
            let spec = LocalOpen {
                id: "preview".into(),
                kind: LocalKind::Preview { sample },
                text: Text {
                    connecting: String::new(),
                    failed: String::new(),
                    errors: Default::default(),
                    disconnected: String::new(),
                    normal: String::new(),
                    interrupted: String::new(),
                    command_exit: String::new(),
                    ended_code: String::new(),
                    ended_signal: String::new(),
                },
                size: VtSize {
                    columns: 20,
                    rows: 5,
                    width: 8,
                    height: 16,
                },
                cursor: 0,
                colors: vec![0; 259],
            };
            let op = OperationId {
                instance: kernel.port.instance(),
                serial,
            };
            let admission = kernel
                .handle()
                .block_on(Kernel(kernel.port.clone()).open_local(op, spec))
                .unwrap();
            (op, admission)
        };
        // Refused before the kernel sees the operation.
        let (op, admission) = open(vec![b'x'; PREVIEW_LIMIT + 1], u64::MAX - 1);
        assert_eq!(admission, Admission::Invalid);
        assert!(
            kernel
                .handle()
                .block_on(kernel.port.session(op))
                .unwrap()
                .is_none()
        );
    }
}
