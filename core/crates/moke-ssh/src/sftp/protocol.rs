// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Distinguish a stopped SFTP decoder from an underlying stream failure.

use std::io;
use std::pin::Pin;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::task::{Context, Poll};

use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};

use crate::{IoKind, SshError};

#[derive(Clone, Default)]
pub(super) struct TransportStatus(Arc<AtomicBool>);

impl TransportStatus {
    fn disconnected(&self) {
        self.0.store(true, Ordering::Release);
    }

    /// The decoder drops pending reply senders on both EOF and invalid packets.
    /// Only report the former as a connection reset if the stream confirms it.
    pub(super) fn classify(&self, error: SshError) -> SshError {
        match error {
            SshError::Io {
                kind: IoKind::Reset,
            } if !self.0.load(Ordering::Acquire) => {
                SshError::protocol("SFTP reader stopped without a transport failure")
            }
            other => other,
        }
    }
}

pub(super) struct SftpTransport<T> {
    inner: T,
    status: TransportStatus,
}

impl<T> SftpTransport<T> {
    pub(super) fn new(inner: T) -> (Self, TransportStatus) {
        let status = TransportStatus::default();
        (
            Self {
                inner,
                status: status.clone(),
            },
            status,
        )
    }
}

impl<T: AsyncRead + Unpin> AsyncRead for SftpTransport<T> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let before = buf.remaining();
        let result = Pin::new(&mut self.inner).poll_read(cx, buf);
        if let Poll::Ready(ref read) = result
            && (read.is_err() || (before != 0 && before == buf.remaining()))
        {
            self.status.disconnected();
        }
        result
    }
}

impl<T: AsyncWrite + Unpin> AsyncWrite for SftpTransport<T> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        let result = Pin::new(&mut self.inner).poll_write(cx, data);
        if let Poll::Ready(ref write) = result
            && (write.is_err() || (!data.is_empty() && matches!(write, Ok(0))))
        {
            self.status.disconnected();
        }
        result
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        let result = Pin::new(&mut self.inner).poll_flush(cx);
        if matches!(result, Poll::Ready(Err(_))) {
            self.status.disconnected();
        }
        result
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        let result = Pin::new(&mut self.inner).poll_shutdown(cx);
        if matches!(result, Poll::Ready(Err(_))) {
            self.status.disconnected();
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::runtime::block_on;
    use russh_sftp::client::RawSftpSession;
    use tokio::io::{AsyncReadExt, AsyncWriteExt, duplex};

    async fn failed_request(malformed: bool) -> SshError {
        let (stream, mut peer) = duplex(128);
        let (stream, status) = SftpTransport::new(stream);
        let session = RawSftpSession::new(stream);
        session.set_timeout(2);
        let (reply, ()) = tokio::join!(session.init(), async {
            let mut init = [0; 9];
            peer.read_exact(&mut init).await.unwrap();
            if malformed {
                // An impossible frame length stops the decoder with the stream still open.
                peer.write_u32(u32::MAX).await.unwrap();
            } else {
                peer.shutdown().await.unwrap();
            }
        });
        let error = SshError::from(reply.unwrap_err());
        assert_eq!(
            error,
            SshError::Io {
                kind: IoKind::Reset
            }
        );
        status.classify(error)
    }

    #[test]
    fn decoder_exit_preserves_malformed_packet_and_transport_eof_distinction() {
        block_on(async {
            assert!(matches!(
                failed_request(true).await,
                SshError::Protocol { .. }
            ));
            assert_eq!(
                failed_request(false).await,
                SshError::Io {
                    kind: IoKind::Reset
                }
            );
        });
    }

    #[test]
    fn a_failed_write_also_marks_the_transport_disconnected() {
        block_on(async {
            let (stream, peer) = duplex(32);
            let (mut stream, status) = SftpTransport::new(stream);
            drop(peer);
            assert!(stream.write_all(b"data").await.is_err());
            let reset = SshError::Io {
                kind: IoKind::Reset,
            };
            assert_eq!(status.classify(reset.clone()), reset);
        });
    }
}
