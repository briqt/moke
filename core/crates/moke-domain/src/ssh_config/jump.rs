// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Hosts on the way to another, as `ProxyJump` names them.

use super::parse::{port, words};

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub(super) struct HopName {
    pub user: Option<String>,
    pub host: String,
    pub port: Option<i32>,
}

impl HopName {
    pub fn written(&self) -> String {
        let user = self
            .user
            .as_ref()
            .map_or(String::new(), |u| format!("{u}@"));
        let port = self.port.map_or(String::new(), |p| format!(":{p}"));
        let host = &self.host;
        if host.contains(':') && !port.is_empty() {
            format!("{user}[{host}]{port}")
        } else {
            format!("{user}{host}{port}")
        }
    }
}

/// `[user@]host[:port]` or an ssh URI, separated by commas. None when one of them is neither.
pub(super) fn parse_hops(text: &str) -> Option<Vec<HopName>> {
    text.trim_matches('"')
        .split(',')
        .map(|s| parse_hop(s.trim()))
        .collect()
}

fn parse_hop(text: &str) -> Option<HopName> {
    let text = match text.strip_prefix("ssh://") {
        // Nobody writes one with escapes, and they look like tokens.
        Some(uri) if uri.contains('%') => return None,
        Some(uri) => uri.strip_suffix('/').unwrap_or(uri),
        None => text,
    };
    let (user, place) = match text.rsplit_once('@') {
        Some((user, place)) => (Some(user.to_owned()), place),
        None => (None, text),
    };
    let (host, number) = if let Some(rest) = place.strip_prefix('[') {
        let (host, rest) = rest.split_once(']')?;
        (
            host,
            rest.strip_prefix(':').or(rest.is_empty().then_some("")),
        )
    } else {
        match place.split_once(':') {
            Some((host, number)) => (host, Some(number)),
            None => (place, Some("")),
        }
    };
    let number = number?;
    let port = if number.is_empty() {
        None
    } else {
        Some(port(number)?)
    };
    let usable = !host.is_empty()
        && !host.starts_with('-')
        && !host.contains(['/', ' ', '\t'])
        && user.as_ref().is_none_or(|u| !u.is_empty());
    usable.then(|| HopName {
        user,
        host: host.to_owned(),
        port,
    })
}

/// `ssh … X -W %h:%p` and `ssh … X nc %h %p` say the same as `ProxyJump X`. Anything else is a
/// command.
pub(super) fn command_as_jump(command: &str) -> Option<HopName> {
    let file = |path: &str| path.rsplit('/').next().unwrap_or_default().to_owned();
    let args = words(command)?;
    let mut args = args.iter().map(String::as_str).peekable();
    args.next_if_eq(&"exec");
    if file(args.next()?) != "ssh" {
        return None;
    }
    let (mut host, mut user, mut number, mut forwards) = (None, None, None, false);
    while let Some(arg) = args.peek().copied() {
        match arg {
            "-q" | "-A" | "-a" | "-x" | "-T" | "-v" => {}
            "-W" | "-p" | "-l" => {
                args.next();
                let value = *args.peek()?;
                match arg {
                    "-W" if matches!(value, "%h:%p" | "[%h]:%p") => forwards = true,
                    "-W" => return None,
                    "-p" => number = Some(port(value)?),
                    _ => user = Some(value.to_owned()),
                }
            }
            _ if arg.starts_with('-') => return None,
            _ if host.is_none() => host = Some(arg),
            _ => break,
        }
        args.next();
    }
    let rest: Vec<_> = args
        .filter(|a| !matches!(*a, "2>" | "/dev/null" | "2>/dev/null" | "2>&1" | "exec"))
        .collect();
    let relays = match rest.as_slice() {
        [] => forwards,
        [relay, options @ .., "%h", "%p"] => {
            !forwards
                && matches!(file(relay).as_str(), "nc" | "ncat" | "netcat")
                && options.iter().all(|o| {
                    // Only how long to wait.
                    let value = o.strip_prefix("-w").or(o.strip_prefix("-q")).unwrap_or(o);
                    value.bytes().all(|b| b.is_ascii_digit())
                })
        }
        _ => false,
    };
    let hop = parse_hop(host.filter(|h| relays && !h.contains('%'))?)?;
    Some(HopName {
        user: hop.user.or(user),
        port: hop.port.or(number),
        host: hop.host,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hops_are_read_the_way_ssh_reads_them() {
        let one = |s| {
            let hops = parse_hops(s)?;
            let hops = hops
                .iter()
                .map(|h| format!("{:?} {} {:?}", h.user, h.host, h.port));
            Some(hops.collect::<Vec<_>>().join("; "))
        };
        assert_eq!(one("b").unwrap(), "None b None");
        assert_eq!(
            one("me@b:2200, [::1]:22").unwrap(),
            "Some(\"me\") b Some(2200); None ::1 Some(22)"
        );
        assert_eq!(
            one("ssh://me@b:2200/").unwrap(),
            "Some(\"me\") b Some(2200)"
        );
        assert_eq!(
            one("me@corp.example@b").unwrap(),
            "Some(\"me@corp.example\") b None"
        );
        for bad in [
            "", "a,,b", "a,", "::1", "a:xx", "a:0", "-x", "[::1", "@b", "b/",
        ] {
            assert_eq!(one(bad), None, "{bad}");
        }
    }

    #[test]
    fn only_two_forms_of_command_are_a_jump() {
        let jump = |s| command_as_jump(s).map(|h| (h.user.unwrap_or_default(), h.host, h.port));
        let hop = |u: &str, h: &str, p| Some((u.to_owned(), h.to_owned(), p));
        assert_eq!(jump("ssh -W %h:%p b"), hop("", "b", None));
        assert_eq!(
            jump("exec /usr/bin/ssh -p 2200 -l me b -W [%h]:%p"),
            hop("me", "b", Some(2200))
        );
        assert_eq!(
            jump("ssh -q me@b nc -w 5 %h %p 2>/dev/null"),
            hop("me", "b", None)
        );
        for other in [
            "nc -X 5 -x 127.0.0.1:1080 %h %p",
            "ssh b",
            "ssh -W other:22 b",
            "ssh -i ~/.ssh/k -W %h:%p b",
            "ssh b nc -x proxy %h %p",
            "ssh b nc %h 22",
            "ssh -W %h:%p b nc %h %p",
            "ssh -W %h:%p gw-%h",
            "ssh -W",
            "",
        ] {
            assert_eq!(jump(other), None, "{other}");
        }
    }
}
