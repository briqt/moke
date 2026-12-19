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
        engine::terminal::{TerminalSeed, open_session},
    };
    use crate::{Kernel, KernelError};
    use moke_domain::EffectiveTarget;
    use moke_kernel::{
        control::{Admission, OperationId},
        session::{TelnetControls, TelnetOptions, Text},
    };
    use std::sync::Arc;

    /// Character set and erase key of one Telnet terminal. A change applies
    /// at once, also while the terminal is connecting.
    #[derive(uniffi::Object)]
    pub struct TelnetSettings(Arc<TelnetControls>);

    #[uniffi::export]
    impl TelnetSettings {
        #[uniffi::constructor]
        pub fn new(charset: FfiTelnetCharset, backspace: FfiTelnetBackspace) -> Self {
            Self(TelnetControls::new(charset.into(), backspace.into()))
        }
        pub fn set_charset(&self, charset: FfiTelnetCharset) {
            self.0.set_charset(charset.into());
        }
        pub fn set_backspace(&self, backspace: FfiTelnetBackspace) {
            self.0.set_backspace(backspace.into());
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
    }

    #[uniffi::export]
    impl Kernel {
        /// Each terminal needs its own `settings`.
        pub async fn open_telnet(
            &self,
            op: OperationId,
            spec: TelnetOpen,
            settings: Arc<TelnetSettings>,
        ) -> Result<Admission, KernelError> {
            let options = TelnetOptions {
                suppress_login: spec.suppress_login,
                controls: settings.0.clone(),
            };
            let (membership, connector) = options.link(crate::legacy::kernel().ssh.clone());
            let seed = TerminalSeed {
                id: spec.id,
                target: spec.target,
                epoch: spec.epoch,
                text: spec.text,
                size: spec.size,
                cursor: spec.cursor,
                colors: spec.colors,
            };
            open_session(self, op, seed, membership, connector).await
        }
    }
}
