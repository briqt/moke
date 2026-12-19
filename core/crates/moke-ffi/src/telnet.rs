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

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiTelnetInboundChunk {
    pub terminal_utf8: Vec<u8>,
    pub wire_reply: Vec<u8>,
    pub naws_requested: bool,
}

impl From<moke_telnet::InboundChunk> for FfiTelnetInboundChunk {
    fn from(chunk: moke_telnet::InboundChunk) -> Self {
        Self {
            terminal_utf8: chunk.terminal_utf8,
            wire_reply: chunk.wire_reply,
            naws_requested: chunk.naws_requested,
        }
    }
}

#[derive(uniffi::Object)]
pub struct FfiTelnetEngine {
    inner: moke_telnet::Engine,
}

#[uniffi::export]
impl FfiTelnetEngine {
    #[uniffi::constructor]
    pub fn new(
        initial_charset: FfiTelnetCharset,
        initial_backspace: FfiTelnetBackspace,
        initial_columns: i32,
        initial_rows: i32,
        terminal_type: String,
    ) -> Self {
        Self {
            inner: moke_telnet::Engine::new(
                initial_charset.into(),
                initial_backspace.into(),
                initial_columns,
                initial_rows,
                &terminal_type,
            ),
        }
    }

    pub fn build_initial_greeting(&self) -> Vec<u8> {
        self.inner.build_initial_greeting()
    }

    pub fn set_charset(&self, next: FfiTelnetCharset) {
        self.inner.set_charset(next.into());
    }

    pub fn set_backspace(&self, next: FfiTelnetBackspace) {
        self.inner.set_backspace(next.into());
    }

    pub fn encode_current_naws_if_enabled(&self) -> Vec<u8> {
        self.inner.encode_current_naws_if_enabled()
    }

    pub fn update_window_size(&self, new_columns: i32, new_rows: i32) -> Vec<u8> {
        self.inner.update_window_size(new_columns, new_rows)
    }

    pub fn process_inbound(
        &self,
        wire: Vec<u8>,
        defer_naws_to_send_queue: bool,
    ) -> FfiTelnetInboundChunk {
        self.inner
            .process_inbound(&wire, defer_naws_to_send_queue)
            .into()
    }

    pub fn encode_outbound(&self, utf8_bytes: Vec<u8>) -> Vec<u8> {
        self.inner.encode_outbound(&utf8_bytes)
    }
}

#[uniffi::export]
pub fn telnet_escape_raw_iac(data: Vec<u8>) -> Vec<u8> {
    moke_telnet::escape_raw_iac(&data)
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
