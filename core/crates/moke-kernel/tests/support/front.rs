// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

/// Runs a second secure shell server beside the fixture's own, on port 2222 of
/// its loopback and with a key of its own. It ends by itself.
const OTHER_SERVER: &str = "ssh-keygen -q -t ed25519 -N '' -f /tmp/other-$$ && \
    (timeout 100 /usr/sbin/sshd -D -p 2222 -h /tmp/other-$$ -f /dev/null \
    -o PidFile=none -o ListenAddress=127.0.0.1 >/dev/null 2>&1 &)";

/// Stands for the name of a host: connections to the returned port go on to
/// wherever it `leads` at the time.
async fn front(leads: tokio::sync::watch::Receiver<String>) -> u16 {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    tokio::spawn(async move {
        while let Ok((mut near, _)) = listener.accept().await {
            let leads = leads.borrow().clone();
            tokio::spawn(async move {
                if let Ok(mut far) = tokio::net::TcpStream::connect(leads).await {
                    let _ = tokio::io::copy_bidirectional(&mut near, &mut far).await;
                }
            });
        }
    });
    port
}

/// Reads until a forwarded secure shell server announces itself.
async fn banner(local: u16) -> bool {
    use tokio::io::AsyncReadExt;
    let Ok(mut stream) = tokio::net::TcpStream::connect(("127.0.0.1", local)).await else {
        return false;
    };
    let mut seen = Vec::new();
    let mut buffer = [0; 256];
    while seen.len() < 8 {
        match stream.read(&mut buffer).await {
            Ok(0) | Err(_) => break,
            Ok(n) => seen.extend_from_slice(&buffer[..n]),
        }
    }
    seen.starts_with(b"SSH-2.0-")
}
