// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The secure shell link: one interactive channel on an owned connection.
use super::*;
use moke_domain::{TmuxCapability, tmux_machine::TmuxReady, tmux_plan, tmux_probed};
use moke_ssh::{
    ChannelRead, ConnectOptions, ExecChannel, ExecOutcome, ShellChannel, SshConnect, Target,
    hooks::Expecting, runtime::SshExecutor,
};

/// Opening a secure shell terminal.
pub struct Start {
    pub id: String,
    pub target: EffectiveTarget,
    pub epoch: u64,
    pub startup: Option<String>,
    pub observer: Option<String>,
    pub observe_default: bool,
    pub suppress_login: bool,
    pub text: Text,
    pub size: Size,
    pub cursor: u8,
    pub palette: Option<moke_vt::Palette>,
    pub forwards: Vec<u16>,
    pub server: Option<HostKeys>,
}

/// How a secure shell terminal starts, besides its seed.
pub struct SshOptions {
    pub startup: Option<String>,
    pub observer: Option<String>,
    pub observe_default: bool,
    pub suppress_login: bool,
    /// The only server to connect to, for a terminal opened on behalf of
    /// another one that is there. `None` for any that the host trusts.
    pub server: Option<HostKeys>,
}
impl SshOptions {
    /// The multiplexer role and the link of a secure shell terminal.
    pub fn link(self, executor: SshExecutor) -> (Membership, Connector) {
        let connect = executor.clone();
        (
            Membership::Data(executor),
            Box::new(move |opening| Box::pin(connect_shell(self, opening, connect))),
        )
    }
}

impl Start {
    pub(super) fn split(self) -> (Seed, SshOptions) {
        (
            Seed {
                id: self.id,
                target: self.target,
                epoch: self.epoch,
                text: self.text,
                size: self.size,
                cursor: self.cursor,
                palette: self.palette,
                forwards: self.forwards,
            },
            SshOptions {
                startup: self.startup,
                observer: self.observer,
                observe_default: self.observe_default,
                suppress_login: self.suppress_login,
                server: self.server,
            },
        )
    }
}

impl Port {
    pub async fn open_ssh(
        &self,
        op: OperationId,
        executor: SshExecutor,
        spec: Start,
    ) -> Result<Admission, Closed> {
        let (seed, options) = spec.split();
        let (membership, connector) = options.link(executor);
        self.open_session(op, seed, membership, connector).await
    }
}

struct Shell {
    route: Arc<SshSession>,
    channel: ShellChannel,
}
impl Link for Shell {
    fn read(self: Arc<Self>) -> Io<Result<Received, SshError>> {
        Box::pin(async move {
            Ok(match self.channel.read(32 * 1024).await? {
                ChannelRead::Data(display) => Received::Output(Chunk {
                    display,
                    ..Chunk::default()
                }),
                ChannelRead::Eof { exit_status } => Received::Ended {
                    exit: exit_status,
                },
            })
        })
    }
    fn write(self: Arc<Self>, item: Write) -> Io<Result<(), WriteError>> {
        Box::pin(async move {
            // Every write failure stops the writer.
            match item {
                Write::Resize { size, .. } => self.channel.resize(size).await?,
                Write::Data(bytes, _) | Write::Wire(bytes) => self.channel.write(&bytes).await?,
            }
            Ok(())
        })
    }
    fn close(&self) {
        self.channel.close();
        self.route.close();
    }
}

pub(crate) fn address(host: &RouteHost) -> Result<Target, SshError> {
    let e = &host.endpoint;
    if host.telnet || !(1..=65535).contains(&e.port) {
        return Err(SshError::Callback);
    }
    Ok(Target {
        host: e.address.clone(),
        port: e.port as u16,
        user: e.username.clone(),
    })
}

pub(crate) async fn command(route: &SshSession, command: &str) -> Option<String> {
    let channel = route.open_exec().await.ok()?;
    output(&channel, command).await.ok()
}

/// The output of a command that succeeded on a channel of its own.
pub(super) async fn output(channel: &ExecChannel, command: &str) -> Result<String, Unreached> {
    match channel.run(command, Duration::from_secs(10), false).await {
        Ok(ExecOutcome::Closed {
            exit_status: Some(0),
            stdout: Some(text),
            ..
        }) => Ok(text),
        Ok(ExecOutcome::Closed { .. }) => Err(Unreached::Failed),
        Ok(ExecOutcome::StillOpen) | Err(_) => Err(Unreached::Unfinished),
    }
}

async fn connect_shell(
    options: SshOptions,
    opening: Opening,
    executor: SshExecutor,
) -> Result<Live, Failure> {
    let Opening { platform, size, .. } = opening;
    let target = platform.target.clone();
    let HostAnswer::Commands {
        startup,
        login,
        trust_wait,
    } = platform.ask(HostRequest::Prepare).await?
    else {
        return Err(SshError::Callback.into());
    };
    let attempt = SshConnect::with_provider(
        address(&target.host)?,
        target.jump.as_ref().map(address).transpose()?,
        ConnectOptions {
            keepalive: true,
            trust_wait,
        },
        Expecting::over(options.server.clone(), platform.clone()),
    );
    let route = Arc::new(attempt.connect(executor).await?);
    platform.ask(platform.authenticated()).await?;
    let override_command = options.startup.as_ref().filter(|s| !s.trim().is_empty());
    let original = override_command.cloned().or(startup);
    let mut nonce = None;
    let mut capability = None;
    let mut system = None;
    let window = || pty(*size.borrow());
    let observer = options
        .observer
        .as_ref()
        .filter(|_| options.observe_default || override_command.is_some());
    let channel = if let Some(token) = observer {
        let choose = |answer: Option<String>| {
            let (result, found) = answer
                .as_deref()
                .map_or((TmuxCapability::Failure, None), tmux_probed);
            capability = Some(result);
            system = found;
            let wrapper = (result == TmuxCapability::Supported)
                .then(|| tmux_plan::launch(token, original.as_deref()))
                .flatten();
            nonce = wrapper.is_some().then(|| token.clone());
            (window(), wrapper.or_else(|| original.clone()))
        };
        route
            .open_probed_shell(&tmux_plan::capability(), choose)
            .await?
    } else {
        route.open_shell(window(), original.as_deref()).await?
    };
    Ok(Live {
        link: Arc::new(Shell {
            route: route.clone(),
            channel,
        }),
        origin: if route.console_host() {
            Origin::Console
        } else {
            Origin::Remote
        },
        login: Login::new(login, options.suppress_login || options.startup.is_some()),
        tmux: Some(TmuxReady {
            nonce,
            capability,
            require_owner: false,
        }),
        system,
        server: Some(route.host_keys()),
        lend: Some(Lender::Route(route)),
        dial: None,
        exit_notice: original.filter(|_| options.startup.is_none()),
        extension: None,
    })
}
