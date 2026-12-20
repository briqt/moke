// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Exercise authentication callbacks without an external approval service.

mod common;
use common::block_on;
use moke_ssh::DialTicket;
use moke_ssh::hooks::{AsyncHooks, GatewayLease, Hook};

use std::sync::{Arc, Mutex};
use std::time::Duration;

use moke_ssh::{
    ConnectOptions, Credential, Hop, HostKeyInfo, HostKeyVerdict, SshConnect, SshError,
    TailscaleAuthKind, Target,
};
use russh::{keys::ssh_key::private::Ed25519Keypair, server};

const BANNER: &str = "approval required";

struct Server(bool);
impl server::Handler for Server {
    type Error = russh::Error;
    async fn authentication_banner(&mut self) -> Result<Option<String>, Self::Error> {
        Ok(Some(BANNER.into()))
    }
    async fn auth_none(&mut self, _: &str) -> Result<server::Auth, Self::Error> {
        Ok(if self.0 {
            server::Auth::Accept
        } else {
            server::Auth::reject()
        })
    }
}

struct Approval {
    events: Mutex<Vec<String>>,
    fail_banner: bool,
}

impl AsyncHooks for Approval {
    fn before_dial(&self, _: Hop) -> Hook<()> {
        Box::pin(async { Ok(()) })
    }
    fn open_dial(&self, _: Hop) -> Hook<Option<GatewayLease>> {
        Box::pin(async { Ok(None) })
    }
    fn dial_error(&self, _: Arc<DialTicket>) -> Hook<Option<String>> {
        unreachable!()
    }
    fn verify_host_key(&self, _: Hop, _: HostKeyInfo) -> Hook<HostKeyVerdict> {
        Box::pin(async { Ok(HostKeyVerdict::Trust) })
    }
    fn credentials(&self, _: Hop, _: Box<dyn Fn() -> bool + Send>) -> Hook<Credential> {
        self.events.lock().unwrap().push("none".into());
        Box::pin(async { Ok(Credential::None) })
    }
    fn auth_banner(&self, _: Hop, text: String) -> Hook<()> {
        self.events.lock().unwrap().push(text);
        Box::pin(std::future::ready(if self.fail_banner {
            Err(SshError::Callback)
        } else {
            Ok(())
        }))
    }
}

fn login(accept: bool, fail_banner: bool) -> Result<(), SshError> {
    block_on(async {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            let config = server::Config {
                keys: vec![Ed25519Keypair::from_seed(&[1; 32]).into()],
                auth_rejection_time: Duration::ZERO,
                ..Default::default()
            };
            let run = server::run_stream(Arc::new(config), stream, Server(accept))
                .await
                .unwrap();
            let _ = run.await;
        });
        let hooks = Arc::new(Approval {
            events: Mutex::new(Vec::new()),
            fail_banner,
        });
        let connect = SshConnect::with_provider(
            Target {
                host: "127.0.0.1".into(),
                port,
                user: "user".into(),
            },
            None,
            ConnectOptions::default(),
            hooks.clone(),
        );
        let result =
            tokio::time::timeout(Duration::from_secs(5), connect.connect(common::executor()))
                .await
                .unwrap();
        assert_eq!(*hooks.events.lock().unwrap(), ["none", BANNER]);
        let result = result.map(|session| session.close());
        tokio::time::timeout(Duration::from_secs(5), server)
            .await
            .unwrap()
            .unwrap();
        result
    })
}

#[test]
fn approval_requires_server_success_and_does_not_leak_the_banner() {
    assert_eq!(login(true, false), Ok(()));
    assert_eq!(
        login(false, false),
        Err(SshError::TailscaleAuth {
            kind: TailscaleAuthKind::Rejected,
            detail: String::new()
        })
    );
    assert_eq!(login(true, true), Err(SshError::Callback));
}
