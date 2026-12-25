// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! What the hosts of a configuration mean for those that are saved, and carrying out the choice.

use super::list::{Entry, Listing, group_names, read};
use super::{
    SshConfigAction as Action, SshConfigChange, SshConfigContext, SshConfigError, SshConfigField,
    SshConfigGroup, SshConfigImport, SshConfigImported, SshConfigKey, SshConfigKeyUse,
    SshConfigPreview, SshConfigRow, SshConfigStatus as Status,
};
use crate::store::{
    ConfigOrigin, ConfigPlace, Error, NewId, Object, Record, RestoreAuthType, RestoreHost,
    RestoreHostProtocol, RestoreNetwork, Stored, display_name, folded, json, put_host,
};
use crate::{blank, form_username};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fmt::Write;

/// How a saved host is reached.
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
struct Route {
    via: Vec<ConfigPlace>,
    network: String,
}

struct Saved<'a> {
    host: &'a RestoreHost,
    place: ConfigPlace,
    /// None if its jump host is missing or has one itself.
    route: Option<Route>,
}

/// The address the way it is compared: `Example.com.` is `example.com`.
fn comparable(place: &ConfigPlace) -> ConfigPlace {
    let address = place.address.trim().trim_end_matches('.');
    ConfigPlace {
        address: address.to_ascii_lowercase(),
        port: place.port,
        username: place.username.clone(),
    }
}

fn place_of(h: &RestoreHost) -> ConfigPlace {
    comparable(&ConfigPlace {
        address: h.host.clone(),
        port: h.port,
        username: h.username.clone(),
    })
}

fn is_ssh(h: &RestoreHost) -> bool {
    h.host_protocol == RestoreHostProtocol::Ssh
}

/// What a configuration can lead to: no network of this app, and at most one jump host.
fn route_of(entry: &Entry) -> Route {
    let jump = entry.target.jump.iter();
    Route {
        via: jump.map(|j| comparable(&j.target.place)).collect(),
        network: String::new(),
    }
}

fn saved(hosts: &[Stored<RestoreHost>]) -> Vec<Saved<'_>> {
    let by_id: HashMap<_, _> = hosts
        .iter()
        .map(|h| (h.record.id.as_str(), &h.record))
        .collect();
    hosts
        .iter()
        .map(|h| {
            let h = &h.record;
            let route = if blank(&h.jump_host_id) {
                Some(Route {
                    via: Vec::new(),
                    network: h.network_id.clone(),
                })
            } else {
                by_id
                    .get(h.jump_host_id.as_str())
                    .filter(|j| is_ssh(j) && blank(&j.jump_host_id))
                    .map(|j| Route {
                        via: vec![place_of(j)],
                        network: j.network_id.clone(),
                    })
            };
            Saved {
                host: h,
                place: place_of(h),
                route,
            }
        })
        .collect()
}

#[derive(Clone)]
struct Verdict {
    status: Status,
    /// Index of the saved host it speaks of.
    host: Option<usize>,
}

struct Matcher<'a> {
    entries: &'a [Entry],
    saved: &'a [Saved<'a>],
    by_name: HashMap<&'a str, Vec<usize>>,
    verdicts: Vec<Verdict>,
    claimed: HashSet<usize>,
}

impl<'a> Matcher<'a> {
    fn new(entries: &'a [Entry], saved: &'a [Saved<'a>]) -> Self {
        let mut by_name: HashMap<_, Vec<_>> = HashMap::new();
        for (i, entry) in entries.iter().enumerate() {
            for name in &entry.names {
                by_name.entry(name.as_str()).or_default().push(i);
            }
        }
        let mut matcher = Self {
            entries,
            saved,
            by_name,
            verdicts: vec![
                Verdict {
                    status: Status::New,
                    host: None
                };
                entries.len()
            ],
            claimed: HashSet::new(),
        };
        matcher.run();
        matcher
    }

    /// The entry of a jump host, if it is used just as it stands there. Another configuration may
    /// have something else by that name.
    fn entry_of(&self, jump: &Entry) -> Option<usize> {
        let named = self.by_name.get(jump.names.first()?.as_str())?;
        let same = |i: &&usize| self.entries[**i].target == jump.target;
        named.iter().find(same).copied()
    }

    /// The saved host that an entry is, whatever has changed on either side since.
    fn standing(&self, index: usize) -> Option<usize> {
        let verdict = &self.verdicts[index];
        let named = matches!(verdict.status, Status::SameName);
        verdict.host.filter(|_| !named)
    }

    /// The entry of the jump host if it is still to be imported, and whether that is up to the
    /// user. A saved one is used as it is when the user has changed it.
    fn jump_row(&self, index: usize) -> Option<(usize, bool)> {
        let jump = self.entry_of(self.entries[index].target.jump.as_deref()?)?;
        match self.verdicts[jump].status {
            Status::New | Status::Changed => Some((jump, false)),
            Status::SameName => Some((jump, true)),
            _ => None,
        }
    }

    /// The way there if it goes by a saved jump host that is not where the file has it.
    fn detour(&self, index: usize) -> Option<Route> {
        if self.jump_row(index).is_some() {
            return None;
        }
        let entry = &self.entries[index];
        let jump = self.entry_of(entry.target.jump.as_deref()?)?;
        let jump = &self.saved[self.standing(jump)?];
        let way = Route {
            via: vec![jump.place.clone()],
            network: jump.host.network_id.clone(),
        };
        (serves_as_jump(jump.host) && way != route_of(entry)).then_some(way)
    }

    /// What can be done with an entry, the usual choice first.
    fn actions(&self, index: usize) -> Vec<Action> {
        match self.verdicts[index].status {
            Status::New => vec![Action::Add],
            Status::Changed => vec![Action::Update],
            Status::ChangedBoth => vec![Action::Update, Action::Add],
            Status::SameName => vec![Action::Add, Action::Update],
            _ => Vec::new(),
        }
    }

    /// The way of a saved host is that of the entry, or goes by the saved host that the jump host
    /// of the entry is.
    fn same_route(&self, saved: &Saved, entry: &Entry) -> bool {
        if saved.route.as_ref() == Some(&route_of(entry)) {
            return true;
        }
        let jump = entry.target.jump.as_deref();
        jump.and_then(|j| self.standing(self.entry_of(j)?))
            .is_some_and(|i| self.saved[i].host.id == saved.host.jump_host_id)
    }

    fn same(&self, saved: &Saved, entry: &Entry) -> bool {
        saved.place == comparable(&entry.target.place) && self.same_route(saved, entry)
    }

    fn run(&mut self) {
        let mut names: HashMap<&str, Vec<usize>> = HashMap::new();
        let mut labels: HashMap<String, Vec<usize>> = HashMap::new();
        let mut places: HashMap<&ConfigPlace, Vec<usize>> = HashMap::new();
        for (i, s) in self
            .saved
            .iter()
            .enumerate()
            .filter(|(_, s)| is_ssh(s.host))
        {
            places.entry(&s.place).or_default().push(i);
            match &s.host.ssh_config {
                Some(origin) => {
                    for name in &origin.names {
                        names.entry(name).or_default().push(i);
                    }
                }
                None if blank(&s.host.label) => {}
                None => labels
                    .entry(folded(&s.host.label).collect())
                    .or_default()
                    .push(i),
            }
        }
        let open = |e: &Entry| e.target.problem.is_none() && !e.target.needs_user;
        // Jump hosts come first: the way of the others depends on what became of them.
        let (first, then): (Vec<_>, Vec<_>) = (0..self.entries.len())
            .filter(|i| open(&self.entries[*i]))
            .partition(|i| self.entries[*i].target.jump.is_none());
        for turn in [first, then] {
            let named: Vec<(usize, Vec<usize>)> = turn
                .into_iter()
                .map(|index| {
                    let of = &self.entries[index].names;
                    let imported = of.iter().filter_map(|n| names.get(n.as_str()));
                    let labelled = of
                        .iter()
                        .filter_map(|n| labels.get(&folded(n).collect::<String>()));
                    let mut hosts: Vec<_> = imported.chain(labelled).flatten().copied().collect();
                    hosts.sort_by_key(|i| {
                        let origin = self.saved[*i].host.ssh_config.as_ref();
                        std::cmp::Reverse(origin.map(|o| o.imported_at))
                    });
                    (index, hosts)
                })
                .collect();
            // A saved host stands for one entry. Those where nothing is left to do choose first.
            let mut left = Vec::new();
            for (index, hosts) in named {
                let entry = &self.entries[index];
                let free = || hosts.iter().filter(|i| !self.claimed.contains(i)).copied();
                let settled = free()
                    .find(|i| self.same(&self.saved[*i], entry))
                    .or_else(|| free().find(|i| self.unchanged(*i, entry)));
                match settled {
                    Some(host) => self.claim(index, host),
                    None => left.push((index, hosts)),
                }
            }
            for (index, hosts) in left {
                if let Some(host) = hosts.iter().find(|i| !self.claimed.contains(i)) {
                    self.claim(index, *host);
                    continue;
                }
                let entry = &self.entries[index];
                let same = places
                    .get(&comparable(&entry.target.place))
                    .into_iter()
                    .flatten()
                    .find(|i| self.same_route(&self.saved[**i], entry));
                if let Some(host) = same {
                    self.verdicts[index] = Verdict {
                        status: Status::SameAsSaved,
                        host: Some(*host),
                    };
                }
            }
        }
        for (index, entry) in self.entries.iter().enumerate() {
            // Without a user name nobody can tell whether the rest is a problem.
            if entry.target.problem.is_some() {
                self.verdicts[index].status = Status::Unsupported;
            } else if entry.target.needs_user {
                self.verdicts[index].status = Status::NeedsUsername;
            }
        }
    }

    /// The configuration says what it said when the host was imported.
    fn unchanged(&self, host: usize, entry: &Entry) -> bool {
        self.saved[host].host.ssh_config.as_ref().is_some_and(|o| {
            comparable(&o.place) == comparable(&entry.target.place)
                && o.via.iter().map(comparable).eq(route_of(entry).via)
        })
    }

    fn claim(&mut self, index: usize, host: usize) {
        self.claimed.insert(host);
        let (entry, saved) = (&self.entries[index], &self.saved[host]);
        let same = self.same(saved, entry);
        let status = match &saved.host.ssh_config {
            None if same => Status::SameAsSaved,
            None => Status::SameName,
            Some(origin) => {
                let imported = Route {
                    via: origin.via.iter().map(comparable).collect(),
                    network: String::new(),
                };
                // The way there is still the imported one, also when the jump host itself was
                // changed here.
                let route = saved.route.as_ref() == Some(&imported)
                    || (imported == route_of(entry) && self.same_route(saved, entry));
                if same || self.unchanged(host, entry) {
                    Status::Imported
                } else if saved.place == comparable(&origin.place) && route {
                    Status::Changed
                } else {
                    Status::ChangedBoth
                }
            }
        };
        self.verdicts[index] = Verdict {
            status,
            host: Some(host),
        };
    }

    fn changes(&self, index: usize, networks: &HashMap<&str, &str>) -> Vec<SshConfigChange> {
        let verdict = &self.verdicts[index];
        let Some(saved) = verdict.host.map(|i| &self.saved[i]) else {
            return Vec::new();
        };
        let (target, entry) = (&self.entries[index].target, &self.entries[index]);
        let to = comparable(&target.place);
        let mut out = Vec::new();
        let mut change = |field, from: String, to: String| {
            out.push(SshConfigChange { field, from, to });
        };
        if saved.place.address != to.address {
            change(
                SshConfigField::Address,
                saved.host.host.clone(),
                target.place.address.clone(),
            );
        }
        if saved.place.port != to.port {
            change(
                SshConfigField::Port,
                saved.place.port.to_string(),
                to.port.to_string(),
            );
        }
        if saved.place.username != to.username {
            change(
                SshConfigField::Username,
                saved.place.username.clone(),
                to.username.clone(),
            );
        }
        if !self.same_route(saved, entry) {
            let from = saved.route.as_ref();
            let from = from.map_or("?".to_owned(), |r| written_route(r, networks));
            let to = self.detour(index).unwrap_or_else(|| route_of(entry));
            change(SshConfigField::Route, from, written_route(&to, networks));
        }
        out
    }

    /// Whether a jump host is there already, by the place it leads to.
    fn is_saved_jump(&self, jump: &Entry) -> bool {
        let place = comparable(&jump.target.place);
        let direct = |s: &Saved| serves_as_jump(s.host) && blank(&s.host.network_id);
        self.saved.iter().any(|s| direct(s) && s.place == place)
    }

    /// Whether the usual choice leaves the host in need of the key file.
    fn asks_key(&self, index: usize) -> bool {
        let verdict = &self.verdicts[index];
        let path = &self.entries[index].target.key_path;
        !path.is_empty()
            && match (verdict.status, verdict.host.map(|i| self.saved[i].host)) {
                (Status::New | Status::SameName, _) => true,
                (Status::Changed | Status::ChangedBoth, Some(host)) => wants_key(host),
                _ => false,
            }
    }
}

fn written(place: &ConfigPlace) -> String {
    let ConfigPlace {
        address,
        port,
        username,
    } = place;
    match port {
        22 => format!("{username}@{address}"),
        _ if address.contains(':') => format!("{username}@[{address}]:{port}"),
        _ => format!("{username}@{address}:{port}"),
    }
}

fn written_route(route: &Route, networks: &HashMap<&str, &str>) -> String {
    let network = networks.get(route.network.as_str()).copied();
    let network = network.unwrap_or(&route.network);
    let network = (!network.is_empty()).then(|| network.to_owned());
    let steps = network.into_iter().chain(route.via.iter().map(written));
    steps.collect::<Vec<_>>().join(" · ")
}

fn wants_key(h: &RestoreHost) -> bool {
    is_ssh(h)
        && h.auth_type == RestoreAuthType::Key
        && blank(&h.key_id)
        && blank(&h.private_key_pem)
}

fn preview(
    listing: &Listing,
    matcher: &Matcher,
    networks: &[Stored<RestoreNetwork>],
) -> SshConfigPreview {
    let networks: HashMap<_, _> = networks
        .iter()
        .map(|n| (n.record.id.as_str(), n.record.name.as_str()))
        .collect();
    let mut out = SshConfigPreview {
        revision: String::new(),
        groups: Vec::new(),
        code_hosts: Vec::new(),
        without_username: Vec::new(),
        keys: Vec::new(),
        unused: Vec::new(),
        missing_includes: listing.missing,
        skipped: listing.skipped.clone(),
    };
    let mut digest = Sha256::new();
    // Any host can be a jump host or the same machine, so the list only holds for these.
    for host in matcher.saved.iter().map(|s| s.host).filter(|h| is_ssh(h)) {
        digest.update(format!("{:?}", (&host.id, way(host))));
    }
    let mut shown = Vec::new();
    let mut per_file: HashMap<usize, usize> = HashMap::new();
    for (index, entry) in listing.entries.iter().enumerate() {
        let target = &entry.target;
        let actions = matcher.actions(index);
        let host = matcher.verdicts[index].host.map(|i| matcher.saved[i].host);
        digest.update(host.map_or("", |h| h.id.as_str()));
        // A jump host that is no entry of its own comes along with this one.
        let jump = target.jump.as_deref();
        let jump = jump.filter(|j| matcher.entry_of(j).is_none());
        if !entry.is_code_host() && target.problem.is_none() {
            let asking = [Some(entry), jump].into_iter().flatten();
            for title in asking.filter(|e| e.target.asks_user).map(|e| &e.title) {
                add(&mut out.without_username, title);
            }
        }
        if !actions.is_empty() {
            target.unused.iter().for_each(|s| add(&mut out.unused, s));
            let jump = jump.filter(|j| !matcher.is_saved_jump(j));
            let own = matcher.asks_key(index).then_some(&target.key_path);
            for path in own.into_iter().chain(jump.map(|j| &j.target.key_path)) {
                ask_key(&mut out.keys, path, index as u32);
            }
        }
        let jump_row = jump_rows(matcher, index, &actions);
        let detour = matcher.detour(index).filter(|_| !actions.is_empty());
        let row = SshConfigRow {
            id: index as u32,
            name: entry.title.clone(),
            aliases: entry.names[1..].to_vec(),
            address: target.place.address.clone(),
            port: target.place.port,
            username: target.place.username.clone(),
            via: detour.map_or_else(
                || target.via.clone(),
                |way| vec![written_route(&way, &networks)],
            ),
            status: matcher.verdicts[index].status,
            checked: actions.len() == 1 && !entry.is_code_host() && jump_row.1.is_none(),
            changes: if actions.is_empty() {
                Vec::new()
            } else {
                matcher.changes(index, &networks)
            },
            brings: jump_row.0,
            waits_for: jump_row.1,
            actions,
            saved_name: host.map(display_name).unwrap_or_default(),
            problem: target.problem.clone(),
        };
        if entry.is_code_host() {
            out.code_hosts.push(row);
        } else {
            *per_file.entry(entry.at.file).or_default() += 1;
            shown.push((entry.at.file, row));
        }
    }

    if out.without_username.is_empty() {
        // The name only matters on the way, to a jump host that is no entry.
        let asking = shown.iter().map(|(_, row)| row);
        let asking = asking.filter(|r| r.status == Status::NeedsUsername);
        out.without_username = asking.map(|r| r.name.clone()).collect();
    }

    let names = group_names(&listing.files);
    let main = listing.files.get(listing.main);
    let main = main.map_or("", |f| last_part(f));
    for (file, row) in shown {
        // A file with one host is not worth a heading.
        let name = match names[file].as_str() {
            "" => main,
            name if file != listing.main && per_file[&file] > 1 => name,
            _ => main,
        };
        match out.groups.iter_mut().find(|g| g.name == name) {
            Some(group) => group.rows.push(row),
            None => out.groups.push(SshConfigGroup {
                name: name.to_owned(),
                rows: vec![row],
            }),
        }
    }
    let paths: Vec<_> = out.keys.iter().map(|k| k.path.clone()).collect();
    for key in &mut out.keys {
        key.name = key_name(&key.path, &paths);
    }
    digest.update(format!("{out:?}"));
    for byte in digest.finalize() {
        write!(out.revision, "{byte:02x}").expect("text");
    }
    out
}

/// The row that comes along, and the one to decide on first.
fn jump_rows(matcher: &Matcher, index: usize, actions: &[Action]) -> (Option<u32>, Option<u32>) {
    match matcher.jump_row(index).filter(|_| !actions.is_empty()) {
        Some((row, false)) => (Some(row as u32), None),
        Some((row, true)) => (None, Some(row as u32)),
        None => (None, None),
    }
}

fn last_part(path: &str) -> &str {
    path.rsplit('/').next().unwrap_or_default()
}

fn key_name(path: &str, all: &[String]) -> String {
    let name = last_part(path);
    let twins = all.iter().filter(|p| last_part(p) == name).count();
    if twins > 1 { path } else { name }.to_owned()
}

fn add(list: &mut Vec<String>, value: &String) {
    if !list.contains(value) {
        list.push(value.clone());
    }
}

fn ask_key(keys: &mut Vec<SshConfigKey>, path: &str, row: u32) {
    match keys.iter_mut().find(|k| k.path == path) {
        _ if path.is_empty() => {}
        Some(key) if key.rows.last() == Some(&row) => {}
        Some(key) => key.rows.push(row),
        None => keys.push(SshConfigKey {
            path: path.to_owned(),
            name: String::new(),
            rows: vec![row],
        }),
    }
}

fn serves_as_jump(h: &RestoreHost) -> bool {
    is_ssh(h) && blank(&h.jump_host_id)
}

/// Compares a configuration with the saved hosts. Nothing changes.
pub fn preview_ssh_config(
    files: &[super::SshConfigFile],
    context: &SshConfigContext,
    hosts: &[Stored<RestoreHost>],
    networks: &[Stored<RestoreNetwork>],
) -> Result<SshConfigPreview, SshConfigError> {
    let listing = read(files, context)?;
    let saved = saved(hosts);
    let matcher = Matcher::new(&listing.entries, &saved);
    Ok(preview(&listing, &matcher, networks))
}

struct Import<'a> {
    matcher: Matcher<'a>,
    now: i64,
    new_id: NewId,
    /// What each chosen entry becomes, by ID.
    ids: BTreeMap<usize, String>,
    /// Saved hosts that this import updates.
    updating: HashSet<usize>,
    /// Hosts that can be the jump host for a place.
    jumps: HashMap<ConfigPlace, String>,
    added: Vec<RestoreHost>,
}

/// Carries out the choices made on a preview. `hosts` changes only if all of them can be.
pub fn import_ssh_config(
    request: &SshConfigImport,
    hosts: &mut Vec<Stored<RestoreHost>>,
    networks: &[Stored<RestoreNetwork>],
    new_id: NewId,
) -> Result<SshConfigImported, Error> {
    let context = SshConfigContext {
        username: request.username.clone(),
        ..Default::default()
    };
    if !context.username.is_empty() && !form_username(&context.username) {
        return Err(Error::Invalid);
    }
    let listing = read(&request.files, &context).map_err(|_| Error::Invalid)?;
    let saved = saved(hosts);
    let matcher = Matcher::new(&listing.entries, &saved);
    let preview = preview(&listing, &matcher, networks);
    if preview.revision != request.revision {
        return Err(Error::Conflict);
    }
    let mut import = Import {
        matcher,
        now: request.now,
        new_id,
        ids: BTreeMap::new(),
        updating: HashSet::new(),
        jumps: HashMap::new(),
        added: Vec::new(),
    };
    let mut choices = BTreeMap::new();
    for choice in &request.choices {
        let index = choice.row as usize;
        let known = index < listing.entries.len();
        if !known || !import.matcher.actions(index).contains(&choice.action) {
            return Err(Error::Invalid);
        }
        if choices.insert(index, choice.action).is_some() {
            return Err(Error::Invalid);
        }
    }
    for index in choices.keys().copied().collect::<Vec<_>>() {
        match import.matcher.jump_row(index) {
            Some((jump, true)) if !choices.contains_key(&jump) => return Err(Error::Invalid),
            Some((jump, _)) => {
                let usual = import.matcher.actions(jump)[0];
                choices.entry(jump).or_insert(usual);
            }
            None => {}
        }
    }
    for (index, action) in choices {
        let id = match (action, import.matcher.verdicts[index].host) {
            (Action::Update, Some(host)) => {
                import.updating.insert(host);
                saved[host].host.id.clone()
            }
            _ => new_id()?,
        };
        import.ids.insert(index, id);
    }
    let (added, updated) = import.run()?;
    let mut out = SshConfigImported::default();
    for next in updated {
        let id = next.id.clone();
        let next = Stored {
            record: next,
            extra: Object::new(),
        };
        put_host(hosts, next, true, None)?;
        out.updated.push(id);
    }
    for next in added {
        out.added.push(next.id.clone());
        hosts.push(Stored {
            record: next,
            extra: Object::new(),
        });
    }
    for host in hosts.iter().map(|h| &h.record).filter(|h| wants_key(h)) {
        let Some(origin) = &host.ssh_config else {
            continue;
        };
        if !out.added.contains(&host.id) && !out.updated.contains(&host.id) {
            continue;
        }
        let path = &origin.key_path;
        let index = out.keys.iter().position(|k| k.path == *path);
        let index = index.unwrap_or_else(|| {
            out.keys.push(SshConfigKeyUse {
                path: path.clone(),
                name: String::new(),
                hosts: Vec::new(),
                names: Vec::new(),
            });
            out.keys.len() - 1
        });
        out.keys[index].hosts.push(host.id.clone());
        out.keys[index].names.push(display_name(host));
    }
    let paths: Vec<_> = out.keys.iter().map(|k| k.path.clone()).collect();
    for key in &mut out.keys {
        key.name = key_name(&key.path, &paths);
    }
    Ok(out)
}

/// All that decides which machine a host leads to, and as whom.
fn way(h: &RestoreHost) -> (&str, i32, &str, &str, &str) {
    (&h.host, h.port, &h.username, &h.jump_host_id, &h.network_id)
}

impl Import<'_> {
    fn run(mut self) -> Result<(Vec<RestoreHost>, Vec<RestoreHost>), Error> {
        for (i, s) in self.matcher.saved.iter().enumerate() {
            let direct = serves_as_jump(s.host) && blank(&s.host.network_id);
            if direct && !self.updating.contains(&i) {
                self.jumps
                    .entry(s.place.clone())
                    .or_insert_with(|| s.host.id.clone());
            }
        }
        let entries = self.matcher.entries;
        for (index, id) in &self.ids {
            let target = &entries[*index].target;
            if target.jump.is_none() {
                self.jumps
                    .entry(comparable(&target.place))
                    .or_insert_with(|| id.clone());
            }
        }
        let mut updated = Vec::new();
        for (index, id) in self.ids.clone() {
            let entry = &entries[index];
            let jump = match &entry.target.jump {
                Some(jump) => self.jump(jump)?,
                None => String::new(),
            };
            let verdict = &self.matcher.verdicts[index];
            let host = verdict.host.map(|i| self.matcher.saved[i].host);
            match host.filter(|h| h.id == id) {
                Some(host) => updated.push(self.updated(host, entry, jump)),
                None => {
                    let next = self.new_host(id, entry, jump)?;
                    self.added.push(next);
                }
            }
        }
        Ok((self.added, updated))
    }

    /// The host to go by. One that is saved already is used, else it comes along.
    fn jump(&mut self, jump: &Entry) -> Result<String, Error> {
        let entry = self.matcher.entry_of(jump);
        if let Some(index) = entry {
            if let Some(id) = self.ids.get(&index) {
                return Ok(id.clone());
            }
            let standing = self.matcher.standing(index);
            let host = standing.filter(|i| !self.updating.contains(i));
            let host = host.map(|i| self.matcher.saved[i].host);
            if let Some(host) = host.filter(|h| serves_as_jump(h)) {
                return Ok(host.id.clone());
            }
        }
        let place = comparable(&jump.target.place);
        if let Some(id) = self.jumps.get(&place) {
            return Ok(id.clone());
        }
        let id = (self.new_id)()?;
        let jump = entry.map_or(jump, |i| &self.matcher.entries[i]);
        let next = self.new_host(id.clone(), jump, String::new())?;
        self.added.push(next);
        self.jumps.insert(place, id.clone());
        Ok(id)
    }

    fn origin(&self, entry: &Entry) -> ConfigOrigin {
        let jump = entry.target.jump.iter();
        ConfigOrigin {
            names: entry.names.clone(),
            place: entry.target.place.clone(),
            via: jump.map(|j| j.target.place.clone()).collect(),
            key_path: entry.target.key_path.clone(),
            imported_at: self.now,
        }
    }

    fn new_host(&self, id: String, entry: &Entry, jump: String) -> Result<RestoreHost, Error> {
        let target = &entry.target;
        let ports: Vec<_> = target.forward_ports.iter().map(i32::to_string).collect();
        let mut fields = json!({
            "id": id,
            "label": entry.title,
            "startupCommand": target.startup_command,
            "forwardPorts": ports.join(", "),
        });
        let fields = fields.as_object_mut().expect("object");
        let mut host = RestoreHost::decode(fields, |_, _| String::new(), || Err(Error::Invalid))?;
        self.connect(&mut host, entry, jump);
        self.log_in(&mut host, &target.key_path);
        Ok(host)
    }

    fn updated(&self, before: &RestoreHost, entry: &Entry, jump: String) -> RestoreHost {
        let mut host = before.clone();
        self.connect(&mut host, entry, jump);
        // It leads elsewhere now, or is for somebody else, and must not send the old password
        // there. A key gives nothing away, so the chosen one stays.
        if way(&host) != way(before) {
            host.password.clear();
        }
        let path = &entry.target.key_path;
        // That way of logging in is part of the network the host has left. And there is no use in
        // waiting for a key that the file does not name any more.
        if host.auth_type == RestoreAuthType::TailscaleSsh || (wants_key(&host) && path.is_empty())
        {
            self.log_in(&mut host, path);
        }
        host
    }

    fn connect(&self, host: &mut RestoreHost, entry: &Entry, jump: String) {
        let place = &entry.target.place;
        host.host.clone_from(&place.address);
        host.port = place.port;
        host.username.clone_from(&place.username);
        host.jump_host_id = jump;
        host.network_id.clear();
        host.ssh_config = Some(self.origin(entry));
    }

    fn log_in(&self, host: &mut RestoreHost, path: &str) {
        host.private_key_pem.clear();
        host.passphrase.clear();
        host.key_id.clear();
        // Which key belongs to the file is chosen afterwards.
        host.auth_type = if path.is_empty() {
            RestoreAuthType::Password
        } else {
            RestoreAuthType::Key
        };
    }
}

/// Logs in to these hosts with a saved key from now on.
pub fn use_key(hosts: &mut [Stored<RestoreHost>], ids: &[String], key: &str) -> Result<(), Error> {
    if blank(key) {
        return Err(Error::Invalid);
    }
    let chosen = |h: &&mut RestoreHost| is_ssh(h) && ids.contains(&h.id);
    let mut found = false;
    for host in hosts.iter_mut().map(|h| &mut h.record).filter(chosen) {
        found = true;
        host.auth_type = RestoreAuthType::Key;
        host.key_id = key.to_owned();
        host.private_key_pem.clear();
        host.passphrase.clear();
    }
    if found { Ok(()) } else { Err(Error::Missing) }
}
