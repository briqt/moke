// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The hosts a configuration names, one entry for each.

use super::jump::HopName;
use super::parse::words;
use super::program::{Op, Program, Sources, Step};
use super::resolve::{At, Doubt, Resolved, resolve};
use super::{
    SshConfigContext, SshConfigError, SshConfigFile, SshConfigProblem, SshConfigReason,
    SshConfigSkipped,
};
use crate::store::ConfigPlace;
use crate::{form_host, form_username};
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

/// Names times what each of them is compared with. More would take seconds.
const MAX_WORK: usize = 200_000_000;
/// No real route is longer.
const MAX_HOPS: usize = 8;

/// Hosts of services that keep code. There is no shell to open on them.
const CODE_HOSTS: &[&str] = &[
    "github.com",
    "ssh.github.com",
    "gist.github.com",
    "gitlab.com",
    "altssh.gitlab.com",
    "bitbucket.org",
    "altssh.bitbucket.org",
    "codeberg.org",
    "gitea.com",
    "gitee.com",
    "git.sr.ht",
    "ssh.dev.azure.com",
    "vs-ssh.visualstudio.com",
    "gitcode.com",
    "codeup.aliyun.com",
];

/// Turned off, these are what happens here anyway.
const OFF_BY_DEFAULT: &[&str] = &[
    "BatchMode",
    "CheckHostIP",
    "ClearAllForwardings",
    "Compression",
    "ControlMaster",
    "ControlPath",
    "ControlPersist",
    "ExitOnForwardFailure",
    "ForkAfterAuthentication",
    "ForwardAgent",
    "ForwardX11",
    "ForwardX11Trusted",
    "GatewayPorts",
    "GSSAPIAuthentication",
    "HostbasedAuthentication",
    "IdentityAgent",
    "KnownHostsCommand",
    "PermitLocalCommand",
    "ProxyUseFdpass",
    "StdinNull",
    "Tunnel",
    "VerifyHostKeyDNS",
    "VisualHostKey",
];

/// Everything about a host but its names.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Target {
    pub place: ConfigPlace,
    /// Whether the user name is not from the file.
    pub asks_user: bool,
    /// Still without a user name, of its own or for the way there.
    pub needs_user: bool,
    /// The only jump host. More than one is a problem.
    pub jump: Option<Box<Entry>>,
    pub via: Vec<String>,
    pub key_path: String,
    pub startup_command: String,
    pub forward_ports: Vec<i32>,
    pub unused: Vec<String>,
    pub problem: Option<SshConfigProblem>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Entry {
    /// What to call it: the name in the file, or how a jump host is written.
    pub title: String,
    /// Names of the `Host` line it comes from. Empty for a jump host that has none, or that is
    /// used with another user name or port.
    pub names: Vec<String>,
    pub at: At,
    pub target: Target,
}

pub(super) struct Listing {
    pub entries: Vec<Entry>,
    pub files: Vec<String>,
    /// The main file.
    pub main: usize,
    pub missing: u32,
    pub skipped: Vec<SshConfigSkipped>,
}

pub(super) fn read(
    files: &[SshConfigFile],
    context: &SshConfigContext,
) -> Result<Listing, SshConfigError> {
    let sources = Sources::read(files, context)?;
    let mut entries: Vec<Entry> = Vec::new();
    let mut main = None;
    let mut cut = HashSet::new();
    for program in sources.programs()? {
        main.get_or_insert(program.steps[0].file);
        cut.extend(program.cut.iter().cloned());
        for entry in Names::new(&program, context, files.len(), &sources).entries()? {
            // Two configurations can have the same host.
            let known = |e: &Entry| e.names == entry.names && e.target == entry.target;
            if !entries.iter().any(known) {
                entries.push(entry);
            }
        }
    }
    Ok(Listing {
        entries,
        files: sources.files.iter().map(|f| f.name.clone()).collect(),
        main: main.unwrap_or_default(),
        missing: sources.missing() + cut.len() as u32,
        skipped: sources.skipped(),
    })
}

impl Entry {
    /// Judged by the address, whatever the name says.
    pub fn is_code_host(&self) -> bool {
        let place = &self.target.place;
        place.username == "git" || CODE_HOSTS.contains(&place.address.as_str())
    }
}

/// ssh takes `a@b` on its command line apart, so that a line `Host a@b` never applies. The others
/// it refuses, or they are patterns.
fn listable(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 253
        && !name.starts_with(['!', '-'])
        && !name.contains(|c: char| {
            c.is_whitespace() || c.is_control() || r#"*?@'"`$\;&<>|(){},"#.contains(c)
        })
}

type Asked = (String, Option<String>, Option<i32>);

struct Names<'a> {
    program: &'a Program,
    context: &'a SshConfigContext,
    users: usize,
    sources: &'a Sources<'a>,
    /// Many hosts share a jump host.
    known: HashMap<Asked, Rc<Resolved>>,
}

impl<'a> Names<'a> {
    fn new(
        program: &'a Program,
        context: &'a SshConfigContext,
        users: usize,
        sources: &'a Sources<'a>,
    ) -> Self {
        Self {
            program,
            context,
            users,
            sources,
            known: HashMap::new(),
        }
    }

    fn entries(&mut self) -> Result<Vec<Entry>, SshConfigError> {
        let steps = &self.program.steps;
        let mut seen = HashSet::new();
        let names: Vec<_> = steps
            .iter()
            .flat_map(|step| match &step.op {
                Op::Host(patterns) => patterns.as_slice(),
                _ => &[],
            })
            .filter(|name| listable(name) && seen.insert(name.as_str()))
            .collect();
        if names.len() * steps.iter().map(Step::weight).sum::<usize>() > MAX_WORK {
            return Err(SshConfigError::TooLarge);
        }
        let mut out: Vec<Entry> = Vec::new();
        let mut lines: HashMap<At, Vec<usize>> = HashMap::new();
        for name in names {
            let resolved = resolve(self.program, self.context, self.users, name, None, None);
            // Not every line can be reached, such as those of a file included for another host.
            let Some(at) = resolved.declared.clone() else {
                continue;
            };
            let target = self.target(&resolved);
            let line = lines.entry(at.clone()).or_default();
            if let Some(same) = line.iter().find(|i| out[**i].target == target) {
                out[*same].names.push(name.clone());
                continue;
            }
            line.push(out.len());
            out.push(Entry {
                title: name.clone(),
                names: vec![name.clone()],
                at,
                target,
            });
        }
        Ok(out)
    }

    fn resolve(&mut self, hop: &HopName) -> Rc<Resolved> {
        let key = (hop.host.clone(), hop.user.clone(), hop.port);
        if let Some(known) = self.known.get(&key) {
            return known.clone();
        }
        let user = hop.user.as_deref();
        let found = resolve(
            self.program,
            self.context,
            self.users,
            &hop.host,
            user,
            hop.port,
        );
        let found = Rc::new(found);
        self.known.insert(key, found.clone());
        found
    }

    fn user<'b>(&'b self, resolved: &'b Resolved) -> &'b str {
        resolved.user().unwrap_or(&self.context.username)
    }

    fn target(&mut self, resolved: &Resolved) -> Target {
        let own = self.reason(resolved);
        let mut target = self.direct(resolved);
        let mut open = resolved.leans_on_user();
        let route = self.route(resolved, &mut open);
        let mut problem = |jump: &str, reason| {
            target.problem.get_or_insert(SshConfigProblem {
                jump: jump.to_owned(),
                reason,
            });
        };
        if let Some(reason) = own {
            problem("", reason);
        }
        match route {
            Err((jump, reason)) => problem(&jump, reason),
            Ok(hops) => {
                target.via = hops.iter().map(HopName::written).collect();
                if hops.len() > 1 {
                    let count = hops.len() as u32;
                    problem("", SshConfigReason::JumpChain { count });
                } else if let Some(hop) = hops.first() {
                    let at = self.resolve(hop);
                    if let Some(reason) = self.reason(&at) {
                        problem(&hop.host, reason);
                    }
                    let entry = self.hop(hop, &at);
                    target.needs_user |= entry.target.needs_user;
                    target.jump = Some(Box::new(entry));
                }
            }
        }
        if open && self.context.username.is_empty() {
            // It can all be different with the answer.
            target.needs_user = true;
            target.problem = None;
        }
        target
    }

    fn hop(&self, hop: &HopName, resolved: &Resolved) -> Entry {
        let own = hop.user.is_none() && hop.port.is_none();
        let declared = resolved.declared.clone().filter(|_| own);
        Entry {
            title: hop.written(),
            names: declared.iter().map(|_| hop.host.clone()).collect(),
            at: declared.unwrap_or(At { file: 0, line: 0 }),
            target: self.direct(resolved),
        }
    }

    /// Everything but the way there.
    fn direct(&self, resolved: &Resolved) -> Target {
        let user = self.user(resolved);
        let mut unused = Vec::new();
        let mut keys = resolved.identities.iter().filter(|k| *k != "none");
        let key = keys
            .next()
            .filter(|_| resolved.get("PubkeyAuthentication") != Some("no"));
        let command = resolved.some("RemoteCommand");
        let (command, runnable) = resolved.fill(command.unwrap_or_default(), user);
        let ports: Vec<_> = resolved.forwards.iter().map(|f| same_port(f)).collect();
        for keyword in &resolved.set {
            let value = resolved.get(keyword).unwrap_or_default();
            let fits = match *keyword {
                "HostName" | "Port" | "User" | "ProxyJump" | "ProxyCommand" | "Tag" => true,
                "PubkeyAuthentication" | "IdentitiesOnly" | "IgnoreUnknown" => true,
                // The key is kept here, not in an agent of that computer.
                "AddKeysToAgent" | "UseKeychain" => true,
                "IdentityFile" => keys.clone().next().is_none(),
                "RemoteCommand" => runnable,
                "LocalForward" => ports.iter().all(Option::is_some),
                "RequestTTY" => value != "no",
                "AddressFamily" => value == "any",
                "SessionType" => value == "default",
                "StrictHostKeyChecking" => value == "ask",
                other => {
                    OFF_BY_DEFAULT.contains(&other) && matches!(value, "no" | "none" | "false")
                }
            };
            if !fits {
                unused.push((*keyword).to_owned());
            }
        }
        Target {
            place: ConfigPlace {
                address: resolved.address(),
                port: resolved.port(),
                username: user.to_owned(),
            },
            asks_user: resolved.asks_user(),
            needs_user: resolved.asks_user() && self.context.username.is_empty(),
            jump: None,
            via: Vec::new(),
            key_path: key.map_or(String::new(), |k| resolved.fill(k, user).0),
            startup_command: if runnable { command } else { String::new() },
            forward_ports: ports.into_iter().flatten().collect(),
            unused,
            problem: None,
        }
    }

    /// Why the host cannot be imported, whatever the way there.
    fn reason(&self, resolved: &Resolved) -> Option<SshConfigReason> {
        let line = |name: &str, at: &At| SshConfigReason::Line {
            name: name.to_owned(),
            file: self.sources.files[at.file].name.clone(),
            line: at.line,
        };
        if let Some(words) = resolved.get("RefuseConnection") {
            return Some(SshConfigReason::Refused {
                message: words.to_owned(),
            });
        }
        if let Some(doubt) = resolved.doubts.first() {
            return Some(match doubt {
                Doubt::Condition(name) => SshConfigReason::Setting { name: name.clone() },
                Doubt::Line(name, at) => line(name, at),
            });
        }
        let setting = [
            "CertificateFile",
            "PKCS11Provider",
            "SmartcardDevice",
            "SecurityKeyProvider",
            "CanonicalizeHostname",
        ];
        let used = setting.into_iter().find(|name| match *name {
            "CanonicalizeHostname" => resolved.yes(name),
            "SecurityKeyProvider" => resolved.some(name).is_some_and(|v| v != "internal"),
            _ => resolved.some(name).is_some(),
        });
        if let Some(name) = used {
            return Some(SshConfigReason::Setting { name: name.into() });
        }
        let user = resolved.user().is_none_or(form_username);
        if form_host(&resolved.address()) && user {
            return None;
        }
        let at = resolved.declared.clone();
        let name = if user { "HostName" } else { "User" };
        Some(line(name, &at.unwrap_or(At { file: 0, line: 0 })))
    }

    /// The hosts on the way, the first one first. Like ssh, only the first of a list goes by a
    /// jump host of its own. `open` tells whether it goes by a user name nobody has said yet.
    fn route(
        &mut self,
        target: &Resolved,
        open: &mut bool,
    ) -> Result<Vec<HopName>, (String, SshConfigReason)> {
        let mut route: Vec<HopName> = Vec::new();
        let mut from = String::new();
        let mut next = target.jump(self.user(target));
        loop {
            let Some(mut hops) = next else {
                let name = "ProxyCommand".to_owned();
                return Err((from, SshConfigReason::Setting { name }));
            };
            let Some(first) = hops.first().cloned() else {
                return Ok(route);
            };
            if route.contains(&first) {
                return Err((String::new(), SshConfigReason::JumpLoop));
            }
            hops.append(&mut route);
            route = hops;
            if route.len() > MAX_HOPS {
                return Ok(route);
            }
            let resolved = self.resolve(&first);
            *open |= resolved.leans_on_user();
            next = resolved.jump(self.user(&resolved));
            from = first.host;
        }
    }
}

/// The port of a forwarding from this device to the same port of the host itself.
fn same_port(forward: &str) -> Option<i32> {
    let words = words(forward)?;
    let [here, there] = words.as_slice() else {
        return None;
    };
    let local = |s: &str| {
        let (host, port) = s.rsplit_once(':').unwrap_or(("localhost", s));
        let host = matches!(host, "localhost" | "127.0.0.1" | "[::1]");
        super::parse::port(port).filter(|_| host)
    };
    local(here).filter(|port| there.contains(':') && local(there) == Some(*port))
}

/// Names of groups, by file. Files with a common name also show the folder they are in.
pub(super) fn group_names(files: &[String]) -> Vec<String> {
    let names: Vec<_> = files.iter().map(|f| group_name(f)).collect();
    let folder = |file: &str| {
        let folder = file.rsplit_once('/')?.0;
        Some(folder.rsplit('/').next()?.to_owned())
    };
    let with_folder = |(file, name): (&String, &String)| {
        let twin = names.iter().filter(|n| *n == name).count() > 1;
        match folder(file).filter(|_| twin) {
            Some(folder) => format!("{folder}/{name}"),
            None => name.clone(),
        }
    };
    files.iter().zip(&names).map(with_folder).collect()
}

fn group_name(file: &str) -> String {
    let mut parts = file.split('/').rev();
    let last = parts.next().unwrap_or_default();
    let mut stem = last;
    for ending in [".conf", ".config", ".cfg", ".txt"] {
        stem = last.strip_suffix(ending).unwrap_or(stem);
    }
    if matches!(stem, "config" | "ssh_config" | "ssh" | "hosts") {
        let folder = parts.find(|p| !matches!(*p, "ssh" | ".ssh"));
        stem = folder.unwrap_or(stem);
    }
    let digits = stem.trim_start_matches(|c: char| c.is_ascii_digit());
    let ordered = digits.len() < stem.len() && digits.starts_with(['-', '_', '.']);
    let name = if ordered { &digits[1..] } else { stem };
    name.trim_start_matches('.').to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_group_is_named_after_its_file_or_the_folder() {
        for (file, name) in [
            ("~/.ssh/config.d/10-acme.conf", "acme"),
            ("~/.box/ssh/config", "box"),
            ("/etc/ssh/ssh_config", "etc"),
            ("20_globex", "globex"),
            ("2024", "2024"),
            ("config", "config"),
        ] {
            assert_eq!(group_name(file), name, "{file}");
        }
        let files = ["a/x.conf", "b/x.conf", "c/y"].map(str::to_owned);
        assert_eq!(group_names(&files), ["a/x", "b/x", "y"]);
    }

    #[test]
    fn only_a_forwarding_to_the_same_port_of_the_host_is_kept() {
        assert_eq!(same_port("8080 localhost:8080"), Some(8080));
        assert_eq!(same_port("127.0.0.1:80 [::1]:80"), Some(80));
        for other in [
            "5432 db.internal:5432",
            "8080 localhost:80",
            "0.0.0.0:80 localhost:80",
            "*:80 localhost:80",
            "/run/a.sock localhost:80",
            "80 80",
            "80",
        ] {
            assert_eq!(same_port(other), None, "{other}");
        }
    }
}
