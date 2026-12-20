// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use super::*;
use sha2::{Digest, Sha256};
use std::fmt::Write;

pub fn fingerprint_namespace(telnet: bool, jump_id: &str, network_id: &str) -> Option<String> {
    (!telnet && blank(jump_id) && !blank(network_id)).then(|| network_id.to_owned())
}

pub fn fingerprint_key(host: &str, port: i32, network_id: Option<&str>) -> String {
    match network_id.filter(|id| !blank(id)) {
        Some(id) => format!("{id}/{host}:{port}"),
        None => format!("{host}:{port}"),
    }
}

pub(crate) fn address(raw: &str) -> String {
    let trimmed = raw.trim_matches(whitespace);
    match trimmed.split_once('%') {
        Some((host, zone)) => format!("{}%{zone}", host.to_lowercase()),
        None => trimmed.to_lowercase(),
    }
}

fn control_url(raw: &str, parsed: Option<&RouteUriParts>) -> String {
    let Some(uri) = parsed else {
        return raw.trim_matches(whitespace).to_owned();
    };
    let scheme = uri.scheme.to_ascii_lowercase();
    let mut result = format!("{scheme}://{}", address(&uri.host));
    if !matches!(
        (scheme.as_str(), uri.port),
        (_, -1) | ("https", 443) | ("http", 80)
    ) {
        write!(result, ":{}", uri.port).unwrap();
    }
    if uri.path != "/" {
        result.push_str(&uri.path);
    }
    if let Some(query) = &uri.query {
        result.push('?');
        result.push_str(query);
    }
    result
}

pub fn tmux_target_stamp(
    host: &RouteHost,
    jump: Option<&RouteHost>,
    network: Option<&RouteNetwork>,
) -> String {
    const VERSION: &str = "tmux-target-v1";
    let mut input = String::new();
    let mut field =
        |value: &str| write!(input, "{}:{value}", value.encode_utf16().count()).unwrap();
    field(VERSION);
    field(&address(&host.endpoint.address));
    field(&host.endpoint.port.to_string());
    field(&host.endpoint.username);
    if host.telnet {
        field("telnet");
    }
    let jump_id = (!blank(&host.jump_id)).then_some(&host.jump_id);
    field(jump_id.map(String::as_str).unwrap_or(""));
    let first_hop = if let Some(id) = jump_id {
        let actual = jump.filter(|j| &j.id == id);
        if let Some(j) = actual {
            field("jump");
            field(&address(&j.endpoint.address));
            field(&j.endpoint.port.to_string());
            field(&j.endpoint.username);
        } else {
            field("missing-jump");
        }
        actual
    } else {
        Some(host)
    };
    field(if first_hop.is_some() {
        "first-hop"
    } else {
        "missing-first-hop"
    });
    let network_id = first_hop
        .map(|h| h.network_id.as_str())
        .filter(|id| !blank(id));
    field(network_id.unwrap_or(""));
    if let Some(id) = network_id {
        if let Some(net) = network.filter(|n| n.id == id) {
            field("network");
            field(net.config.kind());
            field(&net.revision.to_string());
            match &net.config {
                RouteNetworkConfig::InvalidControl => field("invalid-control"),
                RouteNetworkConfig::Proxy {
                    proxy_type,
                    host,
                    port,
                } => {
                    field(proxy_type);
                    field(&address(host));
                    field(&port.to_string());
                }
                RouteNetworkConfig::Tailscale {
                    control_url: raw,
                    parts,
                } => field(&control_url(raw, parts.as_ref())),
            }
        } else {
            field("missing-network");
        }
    }
    format!("{VERSION}:{:x}", Sha256::digest(input.as_bytes()))
}

impl RouteNetworkConfig {
    fn kind(&self) -> &'static str {
        match self {
            Self::InvalidControl => "INVALID",
            Self::Proxy { .. } => "PROXY",
            Self::Tailscale { .. } => "TAILSCALE",
        }
    }
}

pub fn transfer_destination(
    endpoint: RouteEndpoint,
    jump: Option<RouteEndpoint>,
    network: Option<&RouteNetwork>,
) -> TransferDestination {
    let mut dest = TransferDestination {
        endpoint,
        jump,
        network_id: network.map(|n| n.id.clone()),
        network_kind: network.map(|n| n.config.kind().to_owned()),
        network_revision: network.map(|n| n.revision),
        proxy_type: None,
        proxy_host: None,
        proxy_port: None,
        control_url: None,
    };
    match network.map(|n| &n.config) {
        Some(RouteNetworkConfig::Proxy {
            proxy_type,
            host,
            port,
        }) => {
            dest.proxy_type = Some(proxy_type.clone());
            dest.proxy_host = Some(host.clone());
            dest.proxy_port = Some(*port);
        }
        Some(RouteNetworkConfig::Tailscale { control_url, .. }) => {
            dest.control_url = Some(control_url.clone())
        }
        Some(RouteNetworkConfig::InvalidControl) | None => {}
    }
    dest
}

/// Delimiters in an escaped path are data; literal userinfo, query or fragment are not allowed.
pub fn control_url_has_private_parts(url: &str) -> bool {
    let url = url.trim_matches(super::whitespace);
    let rest = url
        .strip_prefix("//")
        .or_else(|| url.split_once("://").map(|(_, rest)| rest));
    url.contains(['?', '#'])
        || rest
            .is_some_and(|authority| authority.split('/').next().is_some_and(|s| s.contains('@')))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_private_uri_components() {
        for url in ["https://a@b/", "https://b/?", "https://b/#", "//a@b"] {
            assert!(control_url_has_private_parts(url));
        }
        assert!(!control_url_has_private_parts("https://b/path@v/%23%3f"));
    }
}
