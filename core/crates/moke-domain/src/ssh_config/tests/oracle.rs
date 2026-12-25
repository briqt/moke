// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Compares what is read here with what the installed ssh makes of the same files.
//!
//! ssh only sees files written for the test, and only prints its settings (`-G`). It would run the
//! command of a `Match exec`, so no such line is ever given to it, and it would look in the real
//! home folder for a relative `Include`, so every one of them is absolute.

use super::*;
use crate::ssh_config::jump::parse_hops;
use crate::ssh_config::parse::Line;
use crate::ssh_config::program::{Op, Program, Sources};
use crate::ssh_config::resolve::{Resolved, resolve};
use std::collections::HashMap;
use std::path::PathBuf;
use std::process::{Command, Stdio};

struct Folder(PathBuf);

impl Folder {
    fn new(name: &str) -> Self {
        let name = format!("moke-ssh-config-{name}-{}", std::process::id());
        let path = std::env::temp_dir().join(name);
        std::fs::create_dir_all(&path).unwrap();
        // The real name: ssh and this test have to agree on it.
        Self(path.canonicalize().unwrap())
    }
}

impl Drop for Folder {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// The settings of a host by lower-case keyword, or the message if ssh refuses the file.
fn ask(config: &str, name: &str) -> Result<HashMap<String, Vec<String>>, String> {
    let out = Command::new("ssh")
        .args(["-G", "-F", config, name])
        .stdin(Stdio::null())
        .output()
        .unwrap();
    if !out.status.success() {
        return Err(String::from_utf8_lossy(&out.stderr).into_owned());
    }
    let mut settings: HashMap<String, Vec<String>> = HashMap::new();
    for line in String::from_utf8_lossy(&out.stdout).lines() {
        let (keyword, value) = line.split_once(' ').unwrap_or((line, ""));
        settings
            .entry(keyword.into())
            .or_default()
            .push(value.into());
    }
    Ok(settings)
}

/// The same files as ssh sees them, with the names they have on disk.
struct Case {
    files: Vec<SshConfigFile>,
    context: SshConfigContext,
}

impl Case {
    /// Writes the files below `home`. Those of the system are included at the end of the first:
    /// ssh does not read its own when it is given a file.
    fn write(files: &[(&str, &str)], home: &str, user: &str) -> Self {
        let place = |name: &str| match name.strip_prefix("~/") {
            Some(rest) => format!("{home}/{rest}"),
            None => format!("{home}/system{name}"),
        };
        let folder = |name: &str| {
            if name.starts_with('~') {
                "~/.ssh/"
            } else {
                "/etc/ssh/"
            }
        };
        let mut out: Vec<SshConfigFile> = Vec::new();
        for (name, text) in files {
            let mut lines = Vec::new();
            for line in text.split('\n') {
                let include = line.trim_start().strip_prefix("Include ");
                lines.push(include.map_or(line.to_owned(), |arg| {
                    let whole = arg.starts_with(['~', '/']);
                    let arg = if whole {
                        arg.to_owned()
                    } else {
                        folder(name).to_owned() + arg
                    };
                    format!("Include {}", place(&arg))
                }));
            }
            if name.starts_with("/etc/ssh/ssh_config") && !name.contains(".d/") {
                let end = format!("\nMatch all\nInclude {}\n", place(name));
                out[0].content.extend(end.as_bytes());
            }
            out.push(file(&place(name), lines.join("\n")));
        }
        for file in &out {
            let path = PathBuf::from(&file.name);
            std::fs::create_dir_all(path.parent().unwrap()).unwrap();
            std::fs::write(&path, &file.content).unwrap();
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let own = std::fs::Permissions::from_mode(0o600);
                std::fs::set_permissions(&path, own).unwrap();
            }
        }
        Self {
            files: out,
            context: SshConfigContext {
                username: user.into(),
                local_user: user.into(),
                home: home.into(),
                system: vec![],
            },
        }
    }
}

fn names(program: &Program) -> Vec<String> {
    let mut names = vec!["other".to_owned(), "node7".to_owned(), "zz.corp".to_owned()];
    for step in &program.steps {
        if let Op::Host(patterns) = &step.op {
            names.extend(
                patterns
                    .iter()
                    .filter(|p| !p.contains(['*', '?', '!', '@']))
                    .cloned(),
            );
        }
    }
    names.sort();
    names.dedup();
    names
}

/// What differs for one name, as text.
fn differences(ours: &Resolved, theirs: &HashMap<String, Vec<String>>, user: &str) -> Vec<String> {
    let first = |keyword: &str| theirs.get(keyword).map(|v| v[0].clone());
    let mut out = Vec::new();
    let mut compare = |what: &str, ours: Option<String>, theirs: Option<String>| {
        if ours != theirs {
            out.push(format!("{what}: {ours:?}, ssh {theirs:?}"));
        }
    };
    let own = ours.user().unwrap_or(user);
    compare("hostname", Some(ours.address()), first("hostname"));
    compare("port", Some(ours.port().to_string()), first("port"));
    compare("user", Some(own.to_owned()), first("user"));
    let hops = |s: &str| format!("{:?}", parse_hops(s));
    let jump = ours.some("ProxyJump");
    compare(
        "proxyjump",
        jump.map(hops),
        first("proxyjump").as_deref().map(hops),
    );
    let command = ours.some("ProxyCommand").filter(|_| jump.is_none());
    compare(
        "proxycommand",
        command.map(str::to_owned),
        first("proxycommand"),
    );
    let command = ours.some("RemoteCommand").map(|c| ours.fill(c, own).0);
    compare("remotecommand", command, first("remotecommand"));
    compare("tag", ours.get("Tag").map(str::to_owned), first("tag"));
    if !ours.identities.is_empty() {
        let list = |l: &[String]| Some(l.join("|"));
        compare(
            "identityfile",
            list(&ours.identities),
            list(&theirs["identityfile"]),
        );
    }
    out
}

/// Compares every name of one configuration. True if ssh took the file for all of them.
fn check(case: &Case, user: &str, senseless: bool) -> bool {
    let sources = Sources::read(&case.files, &case.context).unwrap();
    let programs = sources.programs().unwrap();
    let text = || {
        let files = case.files.iter();
        files
            .map(|f| format!("--- {}\n{}\n", f.name, String::from_utf8_lossy(&f.content)))
            .collect::<String>()
    };
    // ssh passes over some senseless lines when they do not apply.
    assert_eq!(!sources.skipped().is_empty(), senseless, "{}", text());
    let mut accepted = true;
    for name in names(&programs[0]) {
        match ask(&case.files[0].name, &name) {
            Ok(theirs) => {
                let users = case.files.len();
                let ours = resolve(&programs[0], &case.context, users, &name, None, None);
                let found = differences(&ours, &theirs, user);
                assert!(found.is_empty(), "{name}: {found:#?}\n{}", text());
                assert!(
                    ours.doubts.is_empty(),
                    "{name}: {:?}\n{}",
                    ours.doubts,
                    text()
                );
            }
            Err(message) if message.contains("jumphost loop") => {
                let preview = preview_ssh_config(&case.files, &case.context, &[], &[]).unwrap();
                let rows = preview.groups.iter().flat_map(|g| &g.rows);
                for row in rows.filter(|r| r.name == name) {
                    assert_eq!(
                        row.problem,
                        problem(SshConfigReason::JumpLoop),
                        "{}",
                        text()
                    );
                }
            }
            Err(message) => {
                assert!(senseless, "ssh: {message}\n{}", text());
                accepted = false;
            }
        }
    }
    accepted
}

/// The local user as ssh sees it. None without ssh.
fn installed() -> Option<String> {
    let version = Command::new("ssh").arg("-V").stdin(Stdio::null()).output();
    let Ok(version) = version else {
        println!("skipped: there is no ssh to compare with");
        return None;
    };
    println!("{}", String::from_utf8_lossy(&version.stderr).trim());
    Some(ask("/dev/null", "other").unwrap()["user"][0].clone())
}

/// Pieces of configurations that every version since 9 understands, and some that none does.
const CONDITIONS: &[&str] = &[
    "Host web",
    "Host web db",
    "Host *",
    "Host * !web",
    "Host w?b node?",
    "Host *.example",
    "Host !db",
    "Host DB",
    "Host \"web\" 'db' # both",
    "Host=node7",
    "Match all",
    "Match host web",
    "Match host *.example,db",
    "Match !host web",
    "Match originalhost web,db",
    "Match originalhost WEB",
    "Match user root,ad*",
    "Match user !root,*",
    "Match host web user root",
    "Match localuser *",
    "Match localuser nobody-here",
    "Match final all",
    "Match final host real.example",
    "Match canonical all",
];
const SETTINGS: &[&str] = &[
    "HostName real.example",
    "HostName Real.%h.Example",
    "HostName \"10.0.0.1\"",
    "hostname=10.0.0.2",
    "HostName 100%%.example",
    "Port 2200",
    "PORT = 2201 # why",
    "User root",
    "User \"ad min\"",
    r"User corp\\admin",
    r"User corp\admin",
    "ProxyJump none",
    "ProxyJump gw",
    "ProxyJump me@corp.example@gw",
    "ProxyJump me@gw:2200,[::1]:22 # two",
    "ProxyJump ssh://me@gw:2200",
    "ProxyCommand none",
    "ProxyCommand nc -x \"proxy\" %h %p # all of it",
    "ProxyCommand=ssh -W %h:%p gw",
    "IdentityFile ~/.ssh/a",
    "IdentityFile \"~/.ssh/b c\"",
    "IdentityFile none",
    "RemoteCommand echo \"%h\" %n %p %r %% # hi",
    "RemoteCommand none",
    "ForwardAgent yes",
    "LocalForward 8080 localhost:80",
    "IgnoreUnknown Fut*,Other",
];
const SENSELESS: &[&str] = &[
    "Port",
    "Port 0",
    "Port 65536",
    "Port 22 23",
    "HostName",
    "HostName a b",
    "HostName \"a",
    "HostName \"\"",
    "User",
    "User a b",
    "ProxyJump",
    "ProxyJump @b",
    "ProxyJump a,,b",
    "ProxyJump ::1",
    "ProxyJump a:x",
    "IdentityFile a b",
    "Host",
    "Host \"web",
    "Match",
    "Match host",
    "Match nothing web",
    "Include",
    "NotAKeyword yes",
];

#[test]
fn every_sample_means_the_same_to_ssh() {
    let Some(user) = installed() else { return };
    let folder = Folder::new("samples");
    let home = |i: usize| {
        folder
            .0
            .join(format!("sample{i}"))
            .to_str()
            .unwrap()
            .to_owned()
    };
    for (i, files) in ACCEPTED.iter().enumerate() {
        assert!(!files.iter().any(|(_, text)| text.contains("exec")));
        let case = Case::write(files, &home(i), &user);
        assert!(check(&case, &user, false), "refused: {}", files[0].1);
    }
    // Known to newer versions only. An older one refuses the file, which says nothing.
    for (i, text) in [
        "Host web\n  Tag x\nMatch tagged x,y\n  Port 5\nMatch tagged \"\"\n  Port 6\n",
        "Match command \"\"\n  Port 4\nMatch command *\n  User x\n",
        "Match sessiontype shell\n  Port 5\nMatch sessiontype exec\n  User x\n",
        "Match host=web\n  Port 3\n",
        "Match host web all\n  Port 6\nMatch !all\n  User x\n",
    ]
    .iter()
    .enumerate()
    {
        let case = Case::write(&[("~/.ssh/config", text)], &home(100 + i), &user);
        if ask(&case.files[0].name, "web").is_ok() {
            assert!(check(&case, &user, false));
        }
    }
}

#[test]
fn any_mixture_of_lines_means_the_same_to_ssh() {
    let Some(user) = installed() else { return };
    let folder = Folder::new("mixtures");
    let mut seed = 1u32;
    let mut pick = |n: usize| {
        seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
        (seed >> 8) as usize % n
    };
    let mut taken = 0;
    for round in 0..160 {
        let mut text = String::new();
        let mut inner = String::new();
        // Every fourth has a line that makes no sense.
        let broken = (round % 4 == 3).then(|| pick(8));
        for i in 0..8 {
            let out = if pick(6) == 0 { &mut inner } else { &mut text };
            *out += CONDITIONS[pick(CONDITIONS.len())];
            *out += "\n";
            for _ in 0..pick(4) {
                *out += &format!("  {}\n", SETTINGS[pick(SETTINGS.len())]);
            }
            if broken == Some(i) {
                text += &format!("  {}\n", SENSELESS[pick(SENSELESS.len())]);
            }
            if pick(10) == 0 {
                text += "Include inner\n";
            }
        }
        let files = [
            ("~/.ssh/config", text.as_str()),
            ("~/.ssh/inner", inner.as_str()),
        ];
        let home = folder.0.join(round.to_string());
        let case = Case::write(&files, home.to_str().unwrap(), &user);
        taken += usize::from(check(&case, &user, broken.is_some()));
    }
    println!("{taken} of 160 mixtures were taken in by ssh");
    assert!(taken >= 100, "too few to tell: {taken}");
}

#[test]
fn every_keyword_is_known_to_both() {
    // ssh may have been built without some of them, so only the names it does know are compared.
    let Some(_) = installed() else { return };
    let folder = Folder::new("keywords");
    let path = folder.0.join("config");
    std::fs::write(&path, "").unwrap();
    let theirs = ask(path.to_str().unwrap(), "other").unwrap();
    for keyword in theirs.keys().filter(|k| *k != "host") {
        let line = crate::ssh_config::parse::line(&format!("{keyword} yes"));
        assert!(!matches!(line, Some(Line::Unknown(_))), "{keyword}");
    }
}
