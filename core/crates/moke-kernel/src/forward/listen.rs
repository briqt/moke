// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Loopback listeners and the local end of each forwarded connection.
use super::lease::Op;
use std::{io, net::SocketAddr};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::{TcpListener, TcpSocket, TcpStream};

/// Binds listeners. Port 0 lets the system choose.
pub(crate) trait Binder: Send + Sync + 'static {
    fn bind(&self, port: u16) -> io::Result<Box<dyn Acceptor>>;
}

/// One bound listener. Dropping it releases the port.
pub(crate) trait Acceptor: Send + 'static {
    fn port(&self) -> u16;
    fn accept(&mut self) -> Op<'_, io::Result<Box<dyn Socket>>>;
}

pub(crate) type Halves<'a> = (
    Box<dyn AsyncRead + Send + Unpin + 'a>,
    Box<dyn AsyncWrite + Send + Unpin + 'a>,
);

/// A local connection. Dropped as is, it closes in order.
pub(crate) trait Socket: Send + 'static {
    /// Both directions at once, borrowed from the socket.
    fn halves(&mut self) -> Halves<'_>;
    /// Makes the coming close a reset.
    fn reset(&mut self);
}

/// The loopback interface only, as before; other applications on the device
/// can still connect.
pub(crate) struct Loopback;
impl Binder for Loopback {
    fn bind(&self, port: u16) -> io::Result<Box<dyn Acceptor>> {
        let socket = TcpSocket::new_v4()?;
        socket.set_reuseaddr(true)?;
        socket.bind(SocketAddr::from(([127, 0, 0, 1], port)))?;
        let listener = socket.listen(50)?;
        let port = listener.local_addr()?.port();
        Ok(Box::new(Listening { listener, port }))
    }
}

struct Listening {
    listener: TcpListener,
    port: u16,
}
impl Acceptor for Listening {
    fn port(&self) -> u16 {
        self.port
    }
    fn accept(&mut self) -> Op<'_, io::Result<Box<dyn Socket>>> {
        Box::pin(async move {
            let (stream, _) = self.listener.accept().await?;
            Ok(Box::new(stream) as Box<dyn Socket>)
        })
    }
}

impl Socket for TcpStream {
    fn halves(&mut self) -> Halves<'_> {
        let (read, write) = self.split();
        (Box::new(read), Box::new(write))
    }
    fn reset(&mut self) {
        let _ = self.set_zero_linger();
    }
}

/// A local connection that resets unless it was released cleanly, also when
/// its task is aborted.
pub(crate) struct Local {
    pub(crate) socket: Box<dyn Socket>,
    clean: bool,
}
impl Local {
    pub(crate) fn new(socket: Box<dyn Socket>) -> Self {
        Self {
            socket,
            clean: false,
        }
    }
    /// The close becomes orderly.
    pub(crate) fn clean(&mut self) {
        self.clean = true;
    }
}
impl Drop for Local {
    fn drop(&mut self) {
        if !self.clean {
            self.socket.reset();
        }
    }
}
