// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! The devices a tailnet node can see, as the network bridge lists them:
//! `{"peers": [{"id", "hostname", "dnsName", "ips", "os", "online",
//! "tailscaleSsh"}]}`. A listed device is not a promise that its SSH service
//! or a particular account is reachable.

use super::json_text;
use crate::blank;
use serde_json::{Map, Value};
use std::cmp::Ordering;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Device {
    pub id: String,
    pub hostname: String,
    /// Without trailing dots.
    pub dns_name: String,
    pub ips: Vec<String>,
    pub os: String,
    pub online: bool,
    /// The device advertises SSH through the tailnet; not a login grant.
    pub tailscale_ssh: bool,
}

impl Device {
    /// The DNS name, or the first address when there is none.
    pub fn address(&self) -> &str {
        if blank(&self.dns_name) {
            self.ips.first().map_or("", String::as_str)
        } else {
            &self.dns_name
        }
    }

    /// The host name, the first DNS label, or the address.
    pub fn name(&self) -> &str {
        if !blank(&self.hostname) {
            return &self.hostname;
        }
        let label = self.dns_name.split('.').next().unwrap_or("");
        if blank(label) { self.address() } else { label }
    }
}

/// Devices with an ID and an address, the first of each ID, online devices
/// first, then by name ignoring case, address and ID. `None` when the listing
/// is malformed: no peer array, a peer without a string ID or an address list.
pub fn parse_devices(json: &str) -> Option<Vec<Device>> {
    let Value::Object(listing) = serde_json::from_str(json).ok()? else {
        return None;
    };
    let mut devices: Vec<Device> = Vec::new();
    for peer in listing.get("peers")?.as_array()? {
        let device = device(peer.as_object()?)?;
        if !device.id.is_empty()
            && !blank(device.address())
            && devices.iter().all(|d| d.id != device.id)
        {
            devices.push(device);
        }
    }
    devices.sort_by(|a, b| {
        b.online
            .cmp(&a.online)
            .then_with(|| utf16_cmp(&a.name().to_lowercase(), &b.name().to_lowercase()))
            .then_with(|| utf16_cmp(a.address(), b.address()))
            .then_with(|| utf16_cmp(&a.id, &b.id))
    });
    Some(devices)
}

fn device(peer: &Map<String, Value>) -> Option<Device> {
    let ips = peer.get("ips")?.as_array()?;
    Some(Device {
        id: peer.get("id")?.as_str()?.to_owned(),
        hostname: json_text(peer.get("hostname")),
        dns_name: json_text(peer.get("dnsName"))
            .trim_end_matches('.')
            .to_owned(),
        ips: ips
            .iter()
            .map(|ip| ip.as_str().map(str::to_owned))
            .collect::<Option<_>>()?,
        os: json_text(peer.get("os")),
        online: flag(peer.get("online")),
        tailscale_ssh: flag(peer.get("tailscaleSsh")),
    })
}

fn flag(value: Option<&Value>) -> bool {
    match value {
        Some(Value::Bool(b)) => *b,
        Some(Value::String(s)) => s.eq_ignore_ascii_case("true"),
        _ => false,
    }
}

// Names and addresses sort by UTF-16 code units, as the listing always has.
fn utf16_cmp(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

/// Devices whose host name, DNS name, operating system or an address
/// contains the trimmed query, ignoring case; all of them for a blank query.
pub fn filter_devices<'a>(devices: &'a [Device], query: &str) -> Vec<&'a Device> {
    let needle: Vec<char> = query.trim_matches(crate::whitespace).chars().collect();
    if needle.is_empty() {
        return devices.iter().collect();
    }
    let found = |text: &str| contains_ignoring_case(text, &needle);
    devices
        .iter()
        .filter(|d| {
            [&d.hostname, &d.dns_name, &d.os].iter().any(|t| found(t))
                || d.ips.iter().any(|ip| found(ip))
        })
        .collect()
}

fn contains_ignoring_case(text: &str, needle: &[char]) -> bool {
    let text: Vec<char> = text.chars().collect();
    text.windows(needle.len())
        .any(|w| w.iter().zip(needle).all(|(a, b)| same_letter(*a, *b)))
}

// Single-character case mappings, compared one character at a time: a
// character whose uppercase is longer compares as itself. The only longer
// lowercase, that of U+0130, is replaced by its single-character mapping.
fn same_letter(a: char, b: char) -> bool {
    fn single(mut mapped: impl Iterator<Item = char>, c: char) -> char {
        match (mapped.next(), mapped.next()) {
            (Some(m), None) => m,
            _ => c,
        }
    }
    let upper = |c: char| single(c.to_uppercase(), c);
    let lower = |c: char| match c {
        '\u{130}' => 'i',
        _ => single(c.to_lowercase(), c),
    };
    a == b || upper(a) == upper(b) || lower(upper(a)) == lower(upper(b))
}
