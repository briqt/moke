// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The lines of an OpenSSH client configuration, and the patterns in them.

use super::jump::parse_hops;

/// Keywords as the manual spells them.
pub(super) type Keyword = &'static str;

/// Every keyword that ssh accepts, including those it has retired or that only some builds have.
const KEYWORDS: &[Keyword] = &[
    "AddKeysToAgent",
    "AddressFamily",
    "AfsTokenPassing",
    "AppleMultipath",
    "BatchMode",
    "BindAddress",
    "BindInterface",
    "CanonicalDomains",
    "CanonicalizeFallbackLocal",
    "CanonicalizeHostname",
    "CanonicalizeMaxDots",
    "CanonicalizePermittedCNAMEs",
    "CASignatureAlgorithms",
    "CertificateFile",
    "ChallengeResponseAuthentication",
    "ChannelTimeout",
    "CheckHostIP",
    "Cipher",
    "Ciphers",
    "ClearAllForwardings",
    "Compression",
    "CompressionLevel",
    "ConnectionAttempts",
    "ConnectTimeout",
    "ControlMaster",
    "ControlPath",
    "ControlPersist",
    "DSAAuthentication",
    "DynamicForward",
    "EnableEscapeCommandline",
    "EnableSSHKeysign",
    "EscapeChar",
    "ExitOnForwardFailure",
    "FallBackToRsh",
    "FingerprintHash",
    "ForkAfterAuthentication",
    "ForwardAgent",
    "ForwardX11",
    "ForwardX11Timeout",
    "ForwardX11Trusted",
    "GatewayPorts",
    "GlobalKnownHostsFile",
    "GlobalKnownHostsFile2",
    "GSSAPIAuthentication",
    "GSSAPIClientIdentity",
    "GSSAPIDelegateCredentials",
    "GSSAPIKexAlgorithms",
    "GSSAPIKeyExchange",
    "GSSAPIRenewalForcesRekey",
    "GSSAPIServerIdentity",
    "GSSAPITrustDns",
    "HashKnownHosts",
    "Host",
    "HostbasedAcceptedAlgorithms",
    "HostbasedAuthentication",
    "HostbasedKeyTypes",
    "HostKeyAlgorithms",
    "HostKeyAlias",
    "HostName",
    "IdentitiesOnly",
    "IdentityAgent",
    "IdentityFile",
    "IdentityFile2",
    "IgnoreUnknown",
    "Include",
    "IPQoS",
    "KbdInteractiveAuthentication",
    "KbdInteractiveDevices",
    "KeepAlive",
    "KerberosAuthentication",
    "KerberosTgtPassing",
    "KexAlgorithms",
    "KnownHostsCommand",
    "LocalCommand",
    "LocalForward",
    "LogLevel",
    "LogVerbose",
    "MACs",
    "Match",
    "NoHostAuthenticationForLocalhost",
    "NoHostAuthenticationForProxyCommand",
    "NumberOfPasswordPrompts",
    "ObscureKeystrokeTiming",
    "PasswordAuthentication",
    "PermitLocalCommand",
    "PermitRemoteOpen",
    "PKCS11Provider",
    "Port",
    "PreferredAuthentications",
    "Protocol",
    "ProxyCommand",
    "ProxyJump",
    "ProxyUseFdpass",
    "PubkeyAcceptedAlgorithms",
    "PubkeyAcceptedKeyTypes",
    "PubkeyAuthentication",
    "RefuseConnection",
    "RekeyLimit",
    "RemoteCommand",
    "RemoteForward",
    "RequestTTY",
    "RequiredRSASize",
    "RevokedHostKeys",
    "RhostsAuthentication",
    "RhostsRSAAuthentication",
    "RSAAuthentication",
    "SecurityKeyProvider",
    "SendEnv",
    "ServerAliveCountMax",
    "ServerAliveInterval",
    "SessionType",
    "SetEnv",
    "SkeyAuthentication",
    "SmartcardDevice",
    "StdinNull",
    "StreamLocalBindMask",
    "StreamLocalBindUnlink",
    "StrictHostKeyChecking",
    "SyslogFacility",
    "Tag",
    "TCPKeepAlive",
    "TISAuthentication",
    "Tunnel",
    "TunnelDevice",
    "UpdateHostKeys",
    "UseKeychain",
    "UsePrivilegedPort",
    "User",
    "UserKnownHostsFile",
    "UserKnownHostsFile2",
    "UseRoaming",
    "UseRsh",
    "VerifyHostKeyDNS",
    "VersionAddendum",
    "VisualHostKey",
    "WarnWeakCrypto",
    "XAuthLocation",
];

pub(super) enum Line {
    Host(Vec<String>),
    Match(Vec<String>),
    Include(Vec<String>),
    /// A setting. Words are joined by a blank, commands are kept as written.
    Set(Keyword, String),
    /// A known keyword followed by something that cannot be used.
    Bad(Keyword, String),
    Unknown(String),
}

/// Splits like ssh does: quotes, backslash escapes and a comment at the end. None when a quote is
/// left open.
pub(super) fn words(text: &str) -> Option<Vec<String>> {
    let mut out = Vec::new();
    let mut chars = text.chars().peekable();
    loop {
        while chars.next_if(|c| matches!(c, ' ' | '\t')).is_some() {}
        match chars.peek() {
            None | Some('#') => return Some(out),
            _ => {}
        }
        let mut word = String::new();
        let mut quote = None;
        while let Some(c) = chars.next() {
            match (c, quote) {
                ('\\', _) => {
                    let escaped = chars.next_if(|n| {
                        matches!(n, '\'' | '"' | '\\') || (quote.is_none() && *n == ' ')
                    });
                    word.push(escaped.unwrap_or('\\'));
                }
                (' ' | '\t', None) => break,
                ('\'' | '"', None) => quote = Some(c),
                _ if quote == Some(c) => quote = None,
                _ => word.push(c),
            }
        }
        if quote.is_some() {
            return None;
        }
        out.push(word);
    }
}

fn blank(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\r' | '\x0c')
}

/// The keyword and what follows it. One equals sign may stand between them.
fn split_keyword(line: &str) -> (&str, &str) {
    // ssh does not look for the equals sign after a keyword in quotes.
    if let Some((keyword, rest)) = line.strip_prefix('"').and_then(|s| s.split_once('"')) {
        return (keyword, rest.trim_start_matches(blank));
    }
    let end = line
        .find(|c| blank(c) || matches!(c, '=' | '"'))
        .unwrap_or(line.len());
    let rest = line[end..].trim_start_matches(blank);
    let rest = rest.strip_prefix('=').unwrap_or(rest);
    (&line[..end], rest.trim_start_matches(blank))
}

/// None for an empty line or a comment.
pub(super) fn line(raw: &str) -> Option<Line> {
    let raw = raw.trim_matches(blank);
    if raw.is_empty() || raw.starts_with('#') {
        return None;
    }
    let (name, rest) = split_keyword(raw);
    let Some(keyword) = KEYWORDS.iter().find(|k| k.eq_ignore_ascii_case(name)) else {
        return Some(Line::Unknown(name.to_owned()));
    };
    Some(read(keyword, rest).unwrap_or_else(|| Line::Bad(keyword, rest.to_owned())))
}

fn read(keyword: Keyword, rest: &str) -> Option<Line> {
    // The rest of the line belongs to these, comment signs and quotes included.
    if matches!(
        keyword,
        "ProxyCommand" | "RemoteCommand" | "LocalCommand" | "KnownHostsCommand"
    ) {
        return (!rest.is_empty()).then(|| Line::Set(keyword, rest.to_owned()));
    }
    if keyword == "ProxyJump" {
        let jump = rest.split('#').next().unwrap_or_default().trim();
        let known = jump.eq_ignore_ascii_case("none") || parse_hops(jump).is_some();
        return known.then(|| Line::Set(keyword, jump.to_owned()));
    }
    let args = words(rest).filter(|args| !args.is_empty())?;
    match keyword {
        "Host" => return Some(Line::Host(args)),
        "Match" => return Some(Line::Match(args)),
        "Include" => return Some(Line::Include(args)),
        "HostName" | "Port" | "User" | "IdentityFile" | "CertificateFile" => {
            let [value] = args.as_slice() else {
                return None;
            };
            if value.is_empty() || !usable(keyword, value) {
                return None;
            }
        }
        _ => {}
    }
    Some(Line::Set(keyword, args.join(" ")))
}

fn usable(keyword: Keyword, value: &str) -> bool {
    match keyword {
        "Port" => port(value).is_some(),
        "HostName" => expand(value, |c| (c == 'h').then_some("")).is_some(),
        // Newer versions of ssh replace these in a user name, older ones take them as they are.
        "User" => !value.contains('%') && !value.contains("${"),
        _ => true,
    }
}

pub(super) fn port(text: &str) -> Option<i32> {
    if text == "ssh" {
        return Some(22);
    }
    text.parse::<u16>().ok().filter(|p| *p != 0).map(i32::from)
}

/// Replaces `%` tokens. None when `token` does not know one of them.
pub(super) fn expand<'a>(text: &str, token: impl Fn(char) -> Option<&'a str>) -> Option<String> {
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        if c != '%' {
            out.push(c);
            continue;
        }
        match chars.next()? {
            '%' => out.push('%'),
            c => out.push_str(token(c)?),
        }
    }
    Some(out)
}

/// `*` and `?`, nothing else. Linear in the text for every star.
pub(super) fn glob(pattern: &str, text: &str) -> bool {
    if !pattern.contains(['*', '?']) {
        return pattern == text;
    }
    let (p, t) = (pattern.as_bytes(), text.as_bytes());
    let (mut i, mut j, mut star) = (0, 0, None);
    while j < t.len() {
        match p.get(i) {
            Some(b'*') => {
                star = Some((i, j));
                i += 1;
            }
            Some(c) if *c == b'?' || *c == t[j] => {
                i += 1;
                j += 1;
            }
            _ => {
                let Some((from, taken)) = &mut star else {
                    return false;
                };
                *taken += 1;
                (i, j) = (*from + 1, *taken);
            }
        }
    }
    p[i..].iter().all(|c| *c == b'*')
}

/// Whether one of the patterns applies and none of those with an exclamation mark does.
pub(super) fn any_of<'a>(patterns: impl IntoIterator<Item = &'a str>, text: &str) -> bool {
    let mut hit = false;
    for pattern in patterns {
        match pattern.strip_prefix('!') {
            Some(not) if glob(not, text) => return false,
            None if !hit => hit = glob(pattern, text),
            _ => {}
        }
    }
    hit
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn words_keep_what_ssh_keeps() {
        let split = |s| words(s).map(|w| w.join("|"));
        assert_eq!(split(r"C:\Users\me a\ b").unwrap(), r"C:\Users\me|a b");
        assert_eq!(split(r#""a b" 'c"d' e"f g" # x"#).unwrap(), "a b|c\"d|ef g");
        assert_eq!(split("a#b #c").unwrap(), "a#b");
        assert_eq!(split(r#"a "" b"#).unwrap(), "a||b");
        assert_eq!(split("\"open"), None);
    }

    #[test]
    fn stars_do_not_backtrack_without_end() {
        assert!(glob("*.corp", "db.corp") && glob("node?", "node7") && glob("*", ""));
        assert!(!glob("node?", "node10") && !glob("[1-3]", "1"));
        assert!(!glob(&"*a".repeat(5_000), &"a".repeat(4_999)));
        assert!(any_of(["*.corp", "!db.corp"], "app.corp"));
        assert!(!any_of(["*.corp", "!db.corp"], "db.corp") && !any_of(["!db"], "app"));
    }
}
