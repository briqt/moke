// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The given files put in reading order, with every `Include` replaced by what it names.

use super::parse::{Keyword, Line, any_of, glob, line};
use super::{SshConfigContext, SshConfigError, SshConfigFile, SshConfigSkipped};
use std::collections::HashSet;

/// Far more than any real configuration, and little enough to read on a phone.
const MAX_BYTES: usize = 1 << 20;
/// Files that include one another can multiply.
const MAX_STEPS: usize = 200_000;
/// ssh gives up at the same depth.
const MAX_DEPTH: usize = 16;

pub(super) enum Op {
    /// The next file of its own right: what was active before does not matter to it.
    File,
    /// An included file starts and ends. It sees the state it was included in, and leaves it alone.
    Enter,
    Leave,
    Host(Vec<String>),
    Match(Vec<Test>),
    Set(Keyword, String),
    Bad(Keyword),
}

/// One condition of a `Match` line.
pub(super) struct Test {
    pub negated: bool,
    pub subject: Subject,
    /// Empty for those that take none.
    pub patterns: String,
}

#[derive(Clone, PartialEq, Eq)]
pub(super) enum Subject {
    All,
    Final,
    /// True in the same reading as `Final`, but does not ask for it.
    Canonical,
    Host,
    OriginalHost,
    User,
    LocalUser,
    Tagged,
    Command,
    SessionType,
    /// Not answered here, by the name to give as the reason. `Match exec` would run a command.
    Unanswered(String),
    /// The line could not be read.
    Broken,
}

pub(super) struct Step {
    pub op: Op,
    pub file: usize,
    pub line: u32,
    /// For a block that does not apply: the step after it.
    pub after: usize,
}

pub(super) struct Program {
    pub steps: Vec<Step>,
    /// `Match final` makes ssh read everything a second time. `Match !final` does not, though
    /// it did in older versions.
    pub twice: bool,
    /// Arguments of `Include` that lead too deep, by where they stand.
    pub cut: HashSet<(usize, u32, String)>,
}

pub(super) struct Sources<'a> {
    pub files: Vec<&'a SshConfigFile>,
    /// Files before this one are the user's, the others belong to the system.
    users: usize,
    lines: Vec<Vec<(u32, Line)>>,
    context: &'a SshConfigContext,
}

fn component(pattern: &str, name: &str) -> bool {
    glob(pattern, name) && (!name.starts_with('.') || pattern.starts_with('.'))
}

/// A pattern of `Include` against the name of a file. A name without a folder, all that a file
/// picker tells, is compared with the last part.
fn names_file(pattern: &str, name: &str) -> bool {
    if !name.contains('/') {
        let last = pattern.rsplit('/').next().unwrap_or_default();
        return !name.is_empty() && component(last, name);
    }
    let (pattern, name) = (pattern.split('/'), name.split('/'));
    pattern.clone().count() == name.clone().count()
        && pattern.zip(name).all(|(p, n)| component(p, n))
}

impl<'a> Sources<'a> {
    pub fn read(
        files: &'a [SshConfigFile],
        context: &'a SshConfigContext,
    ) -> Result<Self, SshConfigError> {
        let users = files.len();
        let files: Vec<_> = files.iter().chain(&context.system).collect();
        if files.iter().map(|f| f.content.len()).sum::<usize>() > MAX_BYTES {
            return Err(SshConfigError::TooLarge);
        }
        let lines = files
            .iter()
            .map(|f| {
                let text = String::from_utf8_lossy(&f.content);
                let text = text.strip_prefix('\u{feff}').unwrap_or(&text);
                (1..)
                    .zip(text.split('\n'))
                    .filter_map(|(n, raw)| Some((n, line(raw)?)))
                    .collect()
            })
            .collect();
        Ok(Self {
            files,
            users,
            lines,
            context,
        })
    }

    /// The files an argument of `Include` stands for. `chain` are those being read.
    fn find(&self, pattern: &str, chain: &[usize]) -> Vec<usize> {
        let home = self.context.home.as_str();
        let home = if home.is_empty() { "~" } else { home };
        let folder = if chain[0] < self.users {
            format!("{home}/.ssh")
        } else {
            "/etc/ssh".to_owned()
        };
        let pattern = pattern.replace("${HOME}", home).replace("%d", home);
        let pattern = if let Some(rest) = pattern.strip_prefix("~/") {
            format!("{home}/{rest}")
        } else if pattern.starts_with('/') || pattern.starts_with(&format!("{home}/")) {
            pattern
        } else {
            format!("{folder}/{pattern}")
        };
        let mut found: Vec<_> = (0..self.files.len())
            .filter(|i| !chain.contains(i) && names_file(&pattern, &self.files[*i].name))
            .collect();
        found.sort_by_key(|i| &self.files[*i].name);
        found
    }

    fn includes(&self, file: usize) -> impl Iterator<Item = &str> {
        let lines = self.lines[file].iter();
        lines
            .filter_map(|(_, line)| match line {
                Line::Include(args) => Some(args),
                _ => None,
            })
            .flatten()
            .map(String::as_str)
    }

    /// How many times the user's files name a file that is not here.
    pub fn missing(&self) -> u32 {
        (0..self.users)
            .flat_map(|file| self.includes(file).map(move |arg| (file, arg)))
            .filter(|(file, arg)| self.find(arg, &[*file]).is_empty())
            .count() as u32
    }

    /// Lines that are passed over, for each of the user's files.
    pub fn skipped(&self) -> Vec<SshConfigSkipped> {
        let ignored: Vec<_> = self
            .lines
            .iter()
            .flatten()
            .filter_map(|(_, line)| match line {
                Line::Set("IgnoreUnknown", patterns) => Some(patterns.to_ascii_lowercase()),
                _ => None,
            })
            .collect();
        let expected = |keyword: &str| {
            let keyword = keyword.to_ascii_lowercase();
            ignored.iter().any(|p| any_of(p.split(','), &keyword))
        };
        (0..self.users)
            .map(|file| SshConfigSkipped {
                file: self.files[file].name.clone(),
                lines: self.lines[file]
                    .iter()
                    .filter(|(_, line)| match line {
                        Line::Bad(..) => true,
                        Line::Unknown(keyword) => !expected(keyword),
                        Line::Match(args) => {
                            tests(args).iter().any(|t| t.subject == Subject::Broken)
                        }
                        _ => false,
                    })
                    .map(|(n, _)| *n)
                    .collect(),
            })
            .filter(|s| !s.lines.is_empty())
            .collect()
    }

    /// Each file that no other includes is a configuration of its own.
    fn roots(&self, files: std::ops::Range<usize>) -> Vec<usize> {
        let mut roots = Vec::new();
        let mut reached = HashSet::new();
        let included: HashSet<_> = files
            .clone()
            .flat_map(|file| {
                self.includes(file)
                    .flat_map(move |arg| self.find(arg, &[file]))
            })
            .collect();
        // Files that include one another in a circle start at the first of them.
        let first = files.clone().filter(|f| !included.contains(f));
        for root in first.chain(files.clone()) {
            if reached.contains(&root) {
                continue;
            }
            roots.push(root);
            let mut left = vec![root];
            while let Some(file) = left.pop() {
                if reached.insert(file) {
                    left.extend(self.includes(file).flat_map(|arg| self.find(arg, &[file])));
                }
            }
        }
        roots
    }

    pub fn programs(&self) -> Result<Vec<Program>, SshConfigError> {
        let system = self.roots(self.users..self.files.len());
        self.roots(0..self.users)
            .into_iter()
            .map(|root| {
                let (mut steps, mut cut) = (Vec::new(), HashSet::new());
                for file in std::iter::once(&root).chain(&system) {
                    steps.push(Step::new(Op::File, *file, 0));
                    self.emit(*file, &mut Vec::new(), &mut steps, &mut cut)?;
                }
                link(&mut steps);
                let asks = |t: &Test| t.subject == Subject::Final && !t.negated;
                let twice = steps
                    .iter()
                    .any(|s| matches!(&s.op, Op::Match(tests) if tests.iter().any(asks)));
                cut.retain(|(file, ..)| *file < self.users);
                Ok(Program { steps, twice, cut })
            })
            .collect()
    }

    fn emit(
        &self,
        file: usize,
        chain: &mut Vec<usize>,
        steps: &mut Vec<Step>,
        cut: &mut HashSet<(usize, u32, String)>,
    ) -> Result<(), SshConfigError> {
        chain.push(file);
        let push = |steps: &mut Vec<Step>, op, line| {
            steps.push(Step::new(op, file, line));
            if steps.len() > MAX_STEPS {
                return Err(SshConfigError::TooLarge);
            }
            Ok(())
        };
        for (n, line) in &self.lines[file] {
            let op = match line {
                Line::Host(patterns) => Op::Host(patterns.clone()),
                Line::Match(args) => Op::Match(tests(args)),
                // Without a wildcard it was about the hosts it names, and those are not listed.
                Line::Bad("Host", rest) if !rest.contains(['*', '?', '!']) => Op::Host(vec![]),
                Line::Bad("Host" | "Match", _) => Op::Match(vec![Test::new(Subject::Broken)]),
                Line::Set(keyword, value) => Op::Set(keyword, value.clone()),
                Line::Bad(keyword, _) => Op::Bad(keyword),
                Line::Unknown(_) => continue,
                Line::Include(args) => {
                    for arg in args {
                        let found = self.find(arg, chain);
                        if chain.len() == MAX_DEPTH && !found.is_empty() {
                            cut.insert((file, *n, arg.clone()));
                            continue;
                        }
                        for inner in found {
                            push(steps, Op::Enter, *n)?;
                            self.emit(inner, chain, steps, cut)?;
                            push(steps, Op::Leave, *n)?;
                        }
                    }
                    continue;
                }
            };
            push(steps, op, *n)?;
        }
        chain.pop();
        Ok(())
    }
}

impl Step {
    /// About how much work it is to go past it.
    pub fn weight(&self) -> usize {
        let one = |text: &String| 1 + text.len() / 64;
        1 + match &self.op {
            Op::Host(patterns) => patterns.iter().map(one).sum(),
            Op::Match(tests) => tests.iter().map(|t| one(&t.patterns)).sum(),
            _ => 0,
        }
    }

    fn new(op: Op, file: usize, line: u32) -> Self {
        Self {
            op,
            file,
            line,
            after: 0,
        }
    }
}

/// Points each block to the end of it, past the files it includes.
fn link(steps: &mut [Step]) {
    let mut ends = vec![steps.len()];
    for i in (0..steps.len()).rev() {
        let end = ends.last_mut().expect("balanced");
        match steps[i].op {
            Op::Leave => ends.push(i),
            Op::Enter => {
                ends.pop();
            }
            Op::File => *end = i,
            Op::Host(_) | Op::Match(_) => {
                steps[i].after = *end;
                *end = i;
            }
            _ => {}
        }
    }
}

impl Test {
    fn new(subject: Subject) -> Self {
        Self {
            negated: false,
            subject,
            patterns: String::new(),
        }
    }
}

fn tests(args: &[String]) -> Vec<Test> {
    let mut out = Vec::new();
    let mut args = args.iter();
    while let Some(arg) = args.next() {
        let (negated, arg) = match arg.strip_prefix('!') {
            Some(rest) => (true, rest),
            None => (false, arg.as_str()),
        };
        let (name, value) = match arg.split_once('=') {
            Some((name, value)) => (name, Some(value.to_owned())),
            None => (arg, None),
        };
        let name = name.to_ascii_lowercase();
        let mut test = Test::new(match name.as_str() {
            "all" => Subject::All,
            "final" => Subject::Final,
            "canonical" => Subject::Canonical,
            "host" => Subject::Host,
            "originalhost" => Subject::OriginalHost,
            "user" => Subject::User,
            "localuser" => Subject::LocalUser,
            "tagged" => Subject::Tagged,
            "command" => Subject::Command,
            "sessiontype" => Subject::SessionType,
            "exec" | "localnetwork" | "version" => Subject::Unanswered(format!("Match {name}")),
            _ => Subject::Broken,
        });
        test.negated = negated;
        match test.subject {
            Subject::All => {
                // Whatever comes after it is not looked at.
                out.push(test);
                break;
            }
            Subject::Final | Subject::Canonical => {}
            _ => match value.or_else(|| args.next().cloned()) {
                Some(value) => test.patterns = value,
                None => test.subject = Subject::Broken,
            },
        }
        out.push(test);
    }
    out
}
