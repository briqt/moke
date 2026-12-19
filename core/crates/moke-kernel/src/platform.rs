// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! A request has one receiver. Secrets move into that receiver and never into
//! the replayable control batch.
use crate::{
    control::*,
    identity::{SessionNetworkEpoch, current_route},
    port::Port,
};
use moke_domain::EffectiveTarget;
use moke_ssh::{
    Credential, DialTicket, Hop, HostKeyInfo, HostKeyVerdict, SshError,
    hooks::{AsyncHooks, GatewayLease, Hook},
};
use std::{sync::Arc, time::Duration};
use tokio::sync::oneshot;

/// One request to the host platform. Connection requests (`Prepare`, `Route`,
/// `Gateway`, `Diagnostic`) serve every link. `Verify`, `Authenticate`,
/// `Banner` and `Authenticated` serve one secure shell hop. `Resolve`,
/// `RelayOpen` and `RelayStart` serve a datagram link through a network.
#[derive(Clone)]
pub enum HostRequest {
    Prepare,
    Route {
        jump: bool,
    },
    Gateway {
        jump: bool,
    },
    Diagnostic,
    Verify {
        jump: bool,
        algorithm: String,
        fingerprint: String,
        legacy: Option<String>,
    },
    Authenticate {
        jump: bool,
    },
    Banner {
        jump: bool,
        text: String,
    },
    Authenticated,
    /// The target's literal address inside its network, so that every
    /// connection of one link reaches the same address.
    Resolve,
    /// Opens a datagram relay through the network to `target`. The relay is
    /// a resource released with its request.
    RelayOpen {
        target: String,
    },
    /// Starts relaying to the server's port. `key` authenticates its packets.
    RelayStart {
        resource: u64,
        port: u16,
        key: String,
    },
}

#[allow(
    clippy::large_enum_variant,
    reason = "The host exchanges one owned route by value per hop."
)]
pub enum HostAnswer {
    Commands {
        startup: Option<String>,
        login: String,
        trust_wait: bool,
    },
    Route {
        target: EffectiveTarget,
        epoch: u64,
    },
    Ticket {
        resource: u64,
        host: String,
        port: u16,
        username: String,
        password: String,
    },
    Diagnostic {
        code: Option<String>,
    },
    Verified {
        trusted: bool,
        changed: bool,
        notice: Option<String>,
    },
    Password {
        value: String,
    },
    Key {
        pem: String,
        passphrase: Option<String>,
    },
    Approval,
    Resolved {
        address: String,
    },
    /// An open relay and its local port.
    Relay {
        resource: u64,
        port: u16,
    },
    Done,
    Failed,
    Failure {
        message: String,
        code: Option<String>,
    },
}

impl HostRequest {
    pub(crate) fn accepts(&self, answer: &HostAnswer) -> bool {
        use HostAnswer as A;
        matches!(
            (self, answer),
            (_, A::Failed | A::Failure { .. })
                | (Self::Prepare, A::Commands { .. })
                | (Self::Route { .. }, A::Route { .. })
                | (Self::Gateway { .. }, A::Ticket { .. })
                | (Self::Diagnostic, A::Diagnostic { .. })
                | (Self::Verify { .. }, A::Verified { .. })
                | (
                    Self::Authenticate { .. },
                    A::Key { .. } | A::Password { .. } | A::Approval
                )
                | (
                    Self::Banner { .. } | Self::Authenticated | Self::RelayStart { .. },
                    A::Done
                )
                | (Self::Resolve, A::Resolved { .. })
                | (Self::RelayOpen { .. }, A::Relay { .. })
        )
    }
    pub(crate) fn timeout(&self) -> Duration {
        Duration::from_secs(match self {
            Self::Verify { .. } => 150,
            Self::Gateway { .. } | Self::RelayOpen { .. } | Self::Resolve => 60,
            _ => 30,
        })
    }
    /// A gateway and a relay hand over a resource.
    pub(crate) fn kind(&self) -> ReplyKind {
        if matches!(self, Self::Gateway { .. } | Self::RelayOpen { .. }) {
            ReplyKind::Handle
        } else {
            ReplyKind::Permission
        }
    }
}

impl HostAnswer {
    /// How the control plane records this answer. A ticket or relay needs a resource.
    pub(crate) fn report(&self) -> Option<PlatformReply> {
        Some(match self {
            Self::Ticket { resource, .. } | Self::Relay { resource, .. } if *resource != 0 => {
                PlatformReply::Offer {
                    resource: *resource,
                }
            }
            Self::Ticket { .. } | Self::Relay { .. } => return None,
            Self::Failed | Self::Failure { .. } => PlatformReply::Abandoned,
            _ => PlatformReply::Permission { granted: true },
        })
    }
}

pub(crate) struct Pending {
    pub request: HostRequest,
    pub sink: Option<oneshot::Sender<HostAnswer>>,
}

/// Owned by the caller until a ticket is transferred to the socket.
pub(crate) struct Child {
    pub port: Port,
    pub op: OperationId,
    pub handle: tokio::runtime::Handle,
    pub armed: bool,
}
impl Drop for Child {
    fn drop(&mut self) {
        if self.armed {
            let port = self.port.clone();
            let op = self.op;
            self.handle.spawn(async move {
                let _ = port.cancel(op).await;
            });
        }
    }
}

pub enum Progress {
    Stage(crate::rules::Stage),
    Notice(String),
    Failure(String),
}
#[derive(Clone)]
pub struct Platform {
    pub port: Port,
    pub root: OperationId,
    pub target: Arc<EffectiveTarget>,
    pub epoch: SessionNetworkEpoch,
    pub notices: tokio::sync::mpsc::Sender<Progress>,
}
impl Platform {
    pub async fn ask(&self, request: HostRequest) -> Result<HostAnswer, SshError> {
        use crate::rules::Stage;
        let stage = match &request {
            HostRequest::Route { .. } => Some(Stage::Connecting),
            HostRequest::Verify { .. } => Some(Stage::Trust),
            HostRequest::Authenticate { .. } => Some(Stage::Authenticating),
            HostRequest::Authenticated => Some(Stage::Opening),
            _ => None,
        };
        if let Some(step) = stage {
            self.notices
                .send(Progress::Stage(step))
                .await
                .map_err(|_| SshError::Cancelled)?;
        }
        self.exchange(request).await.map(|(answer, _)| answer)
    }

    /// The answer and the request that owns any resource it handed over.
    pub(crate) async fn exchange(
        &self,
        request: HostRequest,
    ) -> Result<(HostAnswer, Child), SshError> {
        let (answer, child) = self.port.ask(self.root, request).await?;
        if let HostAnswer::Failure { message, code } = answer {
            self.notices
                .send(Progress::Failure(message))
                .await
                .map_err(|_| SshError::Cancelled)?;
            return Err(code.map_or(SshError::Callback, |code| SshError::Dial { code }));
        }
        Ok((answer, child))
    }
}
impl AsyncHooks for Platform {
    fn before_dial(&self, hop: Hop) -> Hook<()> {
        let this = self.clone();
        Box::pin(async move {
            if let HostAnswer::Route { target, epoch } = this
                .ask(HostRequest::Route {
                    jump: hop == Hop::Jump,
                })
                .await?
                && current_route(
                    &this.target,
                    this.epoch,
                    &target,
                    SessionNetworkEpoch(epoch),
                )
            {
                return Ok(());
            }
            Err(SshError::Callback)
        })
    }
    fn open_dial(&self, hop: Hop) -> Hook<Option<GatewayLease>> {
        let this = self.clone();
        Box::pin(async move {
            if this.target.network.is_none() {
                return Ok(None);
            }
            let (response, mut owner) = this
                .exchange(HostRequest::Gateway {
                    jump: hop == Hop::Jump,
                })
                .await?;
            let HostAnswer::Ticket {
                host,
                port,
                username,
                password,
                ..
            } = response
            else {
                return Err(SshError::Callback);
            };
            Ok(Some(GatewayLease::new(
                DialTicket {
                    host,
                    port,
                    username,
                    password,
                },
                Box::new(move |_, consumed| {
                    let op = owner.op;
                    let port = owner.port.clone();
                    let finish = owner.handle.spawn(async move {
                        port.finish_ticket(op, consumed)
                            .await
                            .map_err(|_| SshError::Callback)
                    });
                    owner.armed = false;
                    drop(owner);
                    Box::pin(async move { finish.await.map_err(|_| SshError::Callback)? })
                }),
            )))
        })
    }
    fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
        let this = self.clone();
        Box::pin(async move {
            match this.ask(HostRequest::Diagnostic).await? {
                HostAnswer::Diagnostic { code } => Ok(code),
                _ => Err(SshError::Callback),
            }
        })
    }
    fn verify_host_key(&self, hop: Hop, key: HostKeyInfo) -> Hook<HostKeyVerdict> {
        let this = self.clone();
        Box::pin(async move {
            let request = HostRequest::Verify {
                jump: hop == Hop::Jump,
                fingerprint: key.fingerprint(),
                algorithm: key.key_type,
                legacy: key.legacy_spki_sha256,
            };
            let HostAnswer::Verified {
                trusted,
                changed,
                notice,
            } = this.ask(request).await?
            else {
                return Err(SshError::Callback);
            };
            let verdict = if changed {
                HostKeyVerdict::Changed
            } else if trusted {
                HostKeyVerdict::Trust
            } else {
                HostKeyVerdict::Reject
            };
            if let Some(line) = notice {
                let progress = if verdict == HostKeyVerdict::Trust {
                    Progress::Notice(line)
                } else {
                    Progress::Failure(line)
                };
                this.notices
                    .send(progress)
                    .await
                    .map_err(|_| SshError::Cancelled)?;
            }
            Ok(verdict)
        })
    }
    fn credentials(&self, hop: Hop, cancelled: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        let this = self.clone();
        Box::pin(async move {
            if cancelled() {
                return Err(SshError::Cancelled);
            }
            match this
                .ask(HostRequest::Authenticate {
                    jump: hop == Hop::Jump,
                })
                .await?
            {
                HostAnswer::Password { value } => Ok(Credential::Password(value)),
                HostAnswer::Key { pem, passphrase } => Ok(Credential::Key { pem, passphrase }),
                HostAnswer::Approval => Ok(Credential::None),
                _ => Err(SshError::Callback),
            }
        })
    }
    fn auth_banner(&self, hop: Hop, text: String) -> Hook<()> {
        let this = self.clone();
        Box::pin(async move {
            if text.len() > 65536 {
                return Err(SshError::Callback);
            }
            this.ask(HostRequest::Banner {
                jump: hop == Hop::Jump,
                text,
            })
            .await
            .map(|_| ())
        })
    }
}
