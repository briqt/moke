// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiTelnetCharset {
    Utf8,
    Gb18030,
}

impl From<FfiTelnetCharset> for moke_telnet::Charset {
    fn from(value: FfiTelnetCharset) -> Self {
        match value {
            FfiTelnetCharset::Utf8 => moke_telnet::Charset::Utf8,
            FfiTelnetCharset::Gb18030 => moke_telnet::Charset::Gb18030,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiTelnetBackspace {
    Del,
    CtrlH,
}

impl From<FfiTelnetBackspace> for moke_telnet::Backspace {
    fn from(value: FfiTelnetBackspace) -> Self {
        match value {
            FfiTelnetBackspace::Del => moke_telnet::Backspace::Del,
            FfiTelnetBackspace::CtrlH => moke_telnet::Backspace::CtrlH,
        }
    }
}

#[cfg(feature = "vt")]
pub use open::*;

/// Kernel Telnet terminals.
#[cfg(feature = "vt")]
mod open {
    use super::{FfiTelnetBackspace, FfiTelnetCharset};
    use crate::vt::{
        VtSize,
        engine::terminal::{TerminalHandle, TerminalSeed, open_session},
    };
    use crate::{Kernel, KernelError};
    use moke_domain::EffectiveTarget;
    use moke_kernel::{
        control::{Admission, OperationId},
        session::{TelnetCoding, TelnetOptions, Text},
    };
    use std::sync::Arc;

    fn coding(charset: FfiTelnetCharset, backspace: FfiTelnetBackspace) -> TelnetCoding {
        TelnetCoding {
            charset: charset.into(),
            backspace: backspace.into(),
        }
    }

    #[derive(uniffi::Record)]
    pub struct TelnetOpen {
        pub id: String,
        pub target: EffectiveTarget,
        pub epoch: u64,
        pub suppress_login: bool,
        pub text: Text,
        pub size: VtSize,
        pub cursor: u8,
        pub colors: Vec<i32>,
        pub charset: FfiTelnetCharset,
        pub backspace: FfiTelnetBackspace,
    }

    #[uniffi::export]
    impl Kernel {
        pub async fn open_telnet(
            &self,
            op: OperationId,
            spec: TelnetOpen,
        ) -> Result<Admission, KernelError> {
            let options = TelnetOptions {
                suppress_login: spec.suppress_login,
                coding: coding(spec.charset, spec.backspace),
            };
            let (membership, connector) = options.link(crate::runtime::kernel().ssh.clone());
            let seed = TerminalSeed {
                id: spec.id,
                target: spec.target,
                epoch: spec.epoch,
                text: spec.text,
                size: spec.size,
                cursor: spec.cursor,
                colors: spec.colors,
                forwards: Vec::new(),
            };
            open_session(self, op, seed, membership, connector).await
        }
    }

    #[uniffi::export]
    impl TerminalHandle {
        /// Replaces the Telnet character set and erase key, also while the
        /// terminal connects. The latest choice counts; other links ignore it.
        pub async fn telnet_coding(
            &self,
            charset: FfiTelnetCharset,
            backspace: FfiTelnetBackspace,
        ) {
            self.0.configure(Arc::new(coding(charset, backspace)));
        }
    }
}
