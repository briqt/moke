// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Copies one forwarded connection in both directions and ends it once.
use super::lease::Channel;
use super::listen::Local;
use super::rules::{self, Remote, Step, Upload};
use std::{sync::Arc, time::Duration};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::Notify;

const CHUNK: usize = 32 * 1024;
/// How long unread request bytes are drained after an early response.
pub(crate) const DRAIN: Duration = Duration::from_secs(2);

/// How a finished connection ended, for the owner's eviction count.
pub(crate) struct Ended {
    pub(crate) evicted: bool,
}

async fn upload(
    read: &mut (dyn AsyncRead + Send + Unpin),
    channel: &dyn Channel,
) -> Result<bool, ()> {
    let mut buffer = vec![0; CHUNK];
    loop {
        // A client that keeps its side open and silent must not hold the
        // connection after the remote side closed.
        let count = tokio::select! {
            biased;
            count = read.read(&mut buffer) => count.ok(),
            () = channel.closed() => {
                let cleanly = channel.peer_closed_cleanly();
                return match rules::upload(Upload::Closed { cleanly }) {
                    Step::EarlyResponse => Ok(true),
                    _ => Err(()),
                };
            }
        };
        let (ok, eof) = match rules::upload(Upload::Read(count)) {
            Step::Write => {
                let count = count.unwrap_or(0);
                (channel.write(&buffer[..count]).await.is_ok(), false)
            }
            Step::ShutdownWrite => (channel.shutdown_write().await.is_ok(), true),
            _ => return Err(()),
        };
        let peer_closed_cleanly = !ok && channel.peer_closed_cleanly();
        match rules::upload(Upload::Sent {
            ok,
            eof,
            peer_closed_cleanly,
        }) {
            Step::Continue => {}
            Step::Done => return Ok(false),
            Step::EarlyResponse => return Ok(true),
            _ => return Err(()),
        }
    }
}

/// `Ok(output_shut)` once the remote end of input was copied.
async fn download(
    channel: &dyn Channel,
    write: &mut (dyn AsyncWrite + Send + Unpin),
) -> Result<bool, ()> {
    while let Some(data) = channel.read(CHUNK as u32).await? {
        write.write_all(&data).await.map_err(|_| ())?;
    }
    // The client may have closed after the final byte.
    Ok(write.shutdown().await.is_ok())
}

/// Closing with unread request bytes can reset even an orderly close. The
/// response end was already sent; let the client see it and stop sending,
/// without waiting for a client that ignores it.
async fn drain(read: &mut (dyn AsyncRead + Send + Unpin)) {
    let mut buffer = vec![0; CHUNK];
    let _ = tokio::time::timeout(DRAIN, async {
        while matches!(read.read(&mut buffer).await, Ok(n) if n > 0) {}
    })
    .await;
}

/// Either side may finish sending first and still receive. A failure in
/// either direction, or an eviction while both wait on the local socket,
/// ends both.
pub(crate) async fn pipe(mut local: Local, channel: Box<dyn Channel>) -> Ended {
    let evicted = Arc::new(Notify::new());
    let notify = evicted.clone();
    channel.on_eviction(Box::new(move || notify.notify_one()));
    let (mut read, mut write) = local.socket.halves();
    let mut up = Box::pin(upload(&mut *read, &*channel));
    let mut down = Box::pin(download(&*channel, &mut *write));
    let (mut early, mut shut) = (None, None);
    let completed = loop {
        tokio::select! {
            biased;
            _ = evicted.notified() => break false,
            result = &mut up, if early.is_none() => match result {
                Ok(value) => early = Some(value),
                Err(()) => break false,
            },
            result = &mut down, if shut.is_none() => match result {
                Ok(value) => shut = Some(value),
                Err(()) => break false,
            },
        }
        if early.is_some() && shut.is_some() {
            break true;
        }
    };
    drop((up, down));
    if completed && rules::drain(early == Some(true), shut == Some(true)) {
        drain(&mut *read).await;
    }
    drop((read, write));
    let evicted = channel.evicted();
    let (local_end, remote_end) = rules::release(evicted, shut.is_some(), completed);
    if local_end == rules::Local::Fin {
        local.clean();
    }
    drop(local);
    match remote_end {
        Remote::Finish => channel.finish(),
        Remote::Close => channel.close(),
    }
    Ended { evicted }
}
