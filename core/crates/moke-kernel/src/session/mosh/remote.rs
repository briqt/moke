// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Remote server rules: the bootstrap command, its reply, failure
//! classification and the identity that alone authorizes a cleanup.

/// A server without a client exits after this long. Nothing reuses a server,
/// so this only bounds what a lost client leaves behind.
pub(crate) const NETWORK_TIMEOUT_SECONDS: u32 = 86_400;
const PREFIX: &str = "__MOKE_MOSH_INSTANCE_V1__|";

fn hex(value: &str, len: usize) -> bool {
    value.len() == len && value.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}
pub(crate) fn instance_nonce(bytes: [u8; 16]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// The bootstrap command. The inert instance marker precedes the optional
/// child command so a cleanup can prove which server it found.
pub(crate) fn server_command(startup: Option<&str>, nonce: &str) -> Option<String> {
    if !hex(nonce, 32) {
        return None;
    }
    let mut command = format!(
        "MOSH_SERVER_NETWORK_TMOUT={NETWORK_TIMEOUT_SECONDS} mosh-server new -s -c 256 -l LANG=en_US.UTF-8 -l MOKE_MOSH_INSTANCE={nonce}"
    );
    if let Some(startup) = startup.filter(|s| !s.trim().is_empty()) {
        command.push_str(" -- ");
        command.push_str(startup);
    }
    Some(command)
}

/// The session key. It is never printed and is dropped after use.
pub(crate) struct MoshKey(String);
impl MoshKey {
    pub(crate) fn expose(&self) -> &str {
        &self.0
    }
}
pub(crate) struct Connect {
    pub(crate) port: u16,
    pub(crate) key: MoshKey,
}

/// The first `MOSH CONNECT <port> <key>` with a port in range and a 22
/// character key.
pub(crate) fn parse_connect(output: &str) -> Option<Connect> {
    const HEAD: &str = "MOSH CONNECT ";
    let mut rest = output;
    while let Some(at) = rest.find(HEAD) {
        let tail = &rest[at + HEAD.len()..];
        let digits = tail.bytes().take_while(u8::is_ascii_digit).count();
        if (1..=5).contains(&digits)
            && tail.as_bytes().get(digits) == Some(&b' ')
            && let Some(key) = tail.get(digits + 1..digits + 23)
            && key
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'/' || b == b'+')
            && let Ok(port) = tail[..digits].parse::<u16>()
            && port != 0
        {
            return Some(Connect {
                port,
                key: MoshKey(key.into()),
            });
        }
        rest = &rest[at + 1..];
    }
    None
}

/// The detached server's process ID from its diagnostics.
pub(crate) fn parse_pid(stderr: &str) -> Option<i32> {
    const HEAD: &str = "[mosh-server detached, pid = ";
    let mut rest = stderr;
    while let Some(at) = rest.find(HEAD) {
        let tail = &rest[at + HEAD.len()..];
        let digits = tail.bytes().take_while(u8::is_ascii_digit).count();
        if digits > 0 && tail.as_bytes().get(digits) == Some(&b']') {
            return tail[..digits].parse::<i32>().ok().filter(|pid| *pid > 1);
        }
        rest = &rest[at + 1..];
    }
    None
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Bootstrap {
    /// The login shell cannot find the server program.
    ServerMissing,
    /// The server failed. `status` is positive or absent.
    Exited {
        status: Option<u32>,
        diagnostics: String,
    },
}

fn lines(text: &str) -> impl Iterator<Item = &str> {
    text.split("\r\n").flat_map(|l| l.split(['\n', '\r']))
}

fn missing(stderr: &str) -> bool {
    let text = stderr.to_ascii_lowercase();
    let at = |from: usize, word: &str| text[from..].starts_with(word).then(|| from + word.len());
    let spaces = |from: usize| {
        from + text[from..]
            .bytes()
            .take_while(u8::is_ascii_whitespace)
            .count()
    };
    (0..text.len()).filter(|i| text.is_char_boundary(*i)).any(|i| {
        let server = at(i, "mosh-server").is_some_and(|mut p| {
            p = at(p, ":").unwrap_or(p);
            p = spaces(p);
            p = at(p, "command ").unwrap_or(p);
            at(p, "not found").is_some()
        });
        let shell = at(i, "not found:").is_some_and(|p| at(spaces(p), "mosh-server").is_some());
        let unknown = at(i, "unknown command").is_some_and(|mut p| {
            p = at(p, ":").unwrap_or(p);
            p = spaces(p);
            p = at(p, "'").unwrap_or(p);
            at(p, "mosh-server").is_some()
        });
        server || shell || unknown
    })
}

/// `None` for success. 127 is the shell's missing command status; csh
/// reports 1, so its message is recognized too.
pub(crate) fn classify(status: Option<u32>, stderr: &str) -> Option<Bootstrap> {
    match status {
        Some(0) => None,
        Some(127) => Some(Bootstrap::ServerMissing),
        _ if missing(stderr) => Some(Bootstrap::ServerMissing),
        _ => Some(Bootstrap::Exited {
            status,
            diagnostics: diagnostics(stderr),
        }),
    }
}

/// Whether a line may carry a session key: `MOSH` then `CONNECT` in any
/// case, with only spaces or tabs between them, anywhere in the line.
fn may_carry_key(line: &str) -> bool {
    let upper = line.to_ascii_uppercase();
    upper.match_indices("MOSH").any(|(at, mark)| {
        let rest = &upper[at + mark.len()..];
        let gap = rest.trim_start_matches([' ', '\t']);
        gap.len() < rest.len() && gap.starts_with("CONNECT")
    })
}

/// The last nonblank lines, bounded. Login scripts may print a lot before the
/// cause. A line that may carry the session key never appears, whichever
/// stream it came on and however malformed it is.
pub(crate) fn diagnostics(text: &str) -> String {
    const LINES: usize = 6;
    const CHARS: usize = 600;
    let kept: Vec<&str> = lines(text)
        .map(str::trim_end)
        .filter(|l| !l.trim().is_empty())
        .filter(|l| !may_carry_key(l))
        .collect();
    let joined = kept[kept.len().saturating_sub(LINES)..].join("\n");
    let count = joined.chars().count();
    if count <= CHARS {
        joined
    } else {
        let tail: String = joined.chars().skip(count - CHARS).collect();
        format!("…{tail}")
    }
}

/// What a bootstrap printed when its reply did not parse: both streams.
pub(crate) fn unparsed(stdout: &str, stderr: &str) -> String {
    let both: Vec<&str> = [stdout, stderr]
        .into_iter()
        .filter(|s| !s.trim().is_empty())
        .collect();
    diagnostics(&both.join("\n"))
}

/// A process ID alone never authorizes a cleanup.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Identity {
    pub(crate) pid: i32,
    pub(crate) uid: i64,
    pub(crate) boot: String,
    pub(crate) ticks: i64,
    pub(crate) nonce: String,
}
impl Identity {
    pub(crate) fn new(pid: i32, uid: i64, boot: &str, ticks: i64, nonce: &str) -> Option<Self> {
        let b = boot.as_bytes();
        let boot_ok = b.len() == 36
            && [8, 13, 18, 23].iter().all(|i| b[*i] == b'-')
            && boot
                .split('-')
                .zip([8, 4, 4, 4, 12])
                .all(|(part, len)| hex(part, len));
        (pid > 1 && uid >= 0 && ticks > 0 && boot_ok && hex(nonce, 32)).then(|| Self {
            pid,
            uid,
            boot: boot.into(),
            ticks,
            nonce: nonce.into(),
        })
    }
}

fn quote(value: &str) -> String {
    format!("'{}'", value.replace('\'', r"'\''"))
}

fn python(body: &str, args: &[String]) -> String {
    let mut command = format!("python3 -I -c {}", quote(body));
    for arg in args {
        command.push(' ');
        command.push_str(&quote(arg));
    }
    command.push_str(" 2>/dev/null");
    command
}

// Open the pidfd before reading /proc. A reuse before capture is rejected by
// the independent argv nonce; a reuse after capture is rejected by birth
// identity and cannot retarget the pidfd.
const WITNESS: &str = r#"import os, signal, sys
pid = int(sys.argv[1])
nonce = sys.argv[2]
if pid <= 1 or len(nonce) != 32 or any(c not in 'abcdef0123456789' for c in nonce):
    sys.exit(0)
if not hasattr(os, 'pidfd_open') or not hasattr(signal, 'pidfd_send_signal'):
    sys.exit(0)
fd = None
try:
    fd = os.pidfd_open(pid, 0)
    def witness():
        uid = os.getuid()
        if uid != os.geteuid() or os.stat('/proc/%d' % pid).st_uid != uid:
            raise ValueError('uid')
        with open('/proc/sys/kernel/random/boot_id', 'r', encoding='ascii') as f:
            boot = f.read(128).strip()
        with open('/proc/%d/comm' % pid, 'rb') as f:
            if f.read(128) != b'mosh-server\n':
                raise ValueError('comm')
        with open('/proc/%d/cmdline' % pid, 'rb') as f:
            argv = f.read(65536).split(b'\0')
        marker = ('MOKE_MOSH_INSTANCE=' + nonce).encode('ascii')
        if not any(a == b'-l' and b == marker for a, b in zip(argv, argv[1:])):
            raise ValueError('nonce')
        with open('/proc/%d/stat' % pid, 'rb') as f:
            stat = f.read(65536)
        head, tail = stat.rsplit(b') ', 1)
        if head != str(pid).encode('ascii') + b' (mosh-server':
            raise ValueError('stat comm')
        ticks = int(tail.split()[19])
        if ticks <= 0:
            raise ValueError('birth')
        return uid, boot, ticks
    actual = witness()"#;

const CAPTURE: &str = r#"    if actual == witness():
        signal.pidfd_send_signal(fd, 0, None, 0)
        print('__MOKE_MOSH_INSTANCE_V1__|%d|%d|%s|%d|%s' % (pid, actual[0], actual[1], actual[2], nonce))
except (OSError, ValueError, IndexError):
    pass
finally:
    if fd is not None:
        os.close(fd)"#;

const CLEANUP: &str = r#"    expected = (int(sys.argv[3]), sys.argv[4], int(sys.argv[5]))
    if actual == expected and witness() == expected:
        signal.pidfd_send_signal(fd, signal.SIGTERM, None, 0)
except (OSError, ValueError, IndexError):
    pass
finally:
    if fd is not None:
        os.close(fd)"#;

/// Prints one identity record for a verified server. Never signals it.
pub(crate) fn capture_command(pid: i32, nonce: &str) -> Option<String> {
    (pid > 1 && hex(nonce, 32))
        .then(|| python(&format!("{WITNESS}\n{CAPTURE}"), &[pid.to_string(), nonce.into()]))
}

/// Terminates only the exact server the identity names.
pub(crate) fn cleanup_command(identity: &Identity) -> String {
    python(
        &format!("{WITNESS}\n{CLEANUP}"),
        &[
            identity.pid.to_string(),
            identity.nonce.clone(),
            identity.uid.to_string(),
            identity.boot.clone(),
            identity.ticks.to_string(),
        ],
    )
}

/// Exactly one complete record for this process and nonce.
pub(crate) fn parse_capture(output: &str, pid: i32, nonce: &str) -> Option<Identity> {
    let normalized = output.replace("\r\n", "\n");
    let lines: Vec<&str> = normalized.split('\n').collect();
    let (last, complete) = lines.split_last()?;
    let records: Vec<&str> = complete
        .iter()
        .filter(|l| l.starts_with(PREFIX))
        .copied()
        .collect();
    if records.len() != 1 || last.starts_with(PREFIX) {
        return None;
    }
    let fields: Vec<&str> = records[0][PREFIX.len()..].split('|').collect();
    if fields.len() != 5 || fields[0] != pid.to_string() || fields[4] != nonce {
        return None;
    }
    Identity::new(
        pid,
        fields[1].parse().ok()?,
        fields[2],
        fields[3].parse().ok()?,
        nonce,
    )
}

/// Localized lines for a mosh session, preformatted by the host.
#[derive(Clone, Default)]
pub struct MoshText {
    /// Wraps a failure reason as one connection failure line; holds `{reason}`.
    pub failed: String,
    pub unavailable: String,
    pub server_missing: String,
    pub bootstrap_timeout: String,
    pub unparsed: String,
    /// Holds `{code}`.
    pub server_exit_status: String,
    /// Holds `{reason}`.
    pub connect_failed: String,
    /// Shown before a bootstrap through a network; holds `{name}` already filled.
    pub via_network: String,
    pub bootstrapping: String,
    /// Holds `{port}`.
    pub client_starting: String,
}
impl MoshText {
    pub(crate) fn failure(&self, reason: &str) -> String {
        self.failed.replace("{reason}", reason)
    }
    /// The line for a server that did not report how to connect.
    pub(crate) fn unparsed(&self, diagnostics: &str, status: Option<u32>) -> String {
        let detail = if diagnostics.trim().is_empty() {
            status
                .map(|code| self.server_exit_status.replace("{code}", &code.to_string()))
                .unwrap_or_default()
        } else {
            diagnostics.into()
        };
        if detail.trim().is_empty() {
            self.unparsed.clone()
        } else {
            format!("{}\n{detail}", self.unparsed)
        }
    }
}
