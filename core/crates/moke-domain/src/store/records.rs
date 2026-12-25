// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Compatibility with the existing flat records. Keep unknown fields outside
//! the portable record so an export cannot accidentally include them.
use super::*;
pub use moke_sync::restore_plan::*;
pub use serde_json::{Map, Value, json};
use std::collections::HashSet;

pub type Object = Map<String, Value>;
pub type KeyId = fn(&str, &str) -> String;
pub type NewId = fn() -> Result<String, Error>;

#[derive(Clone, PartialEq)]
pub struct Stored<T> {
    pub record: T,
    pub extra: Object,
}
pub trait Record: Sized {
    fn id(&self) -> &str;
    fn decode(o: &mut Object, key_id: KeyId, new_id: NewId) -> Result<Self, Error>;
    fn encode(&self, o: &mut Object);
}
impl<T: Record> Stored<T> {
    pub fn value(&self) -> Value {
        let mut fields = self.extra.clone();
        self.record.encode(&mut fields);
        Value::Object(fields)
    }
    pub fn decode(value: Value, key_id: KeyId, new_id: NewId) -> Result<Self, Error> {
        let Value::Object(mut extra) = value else {
            return Err(Error::Unreadable);
        };
        let record = T::decode(&mut extra, key_id, new_id)?;
        Ok(Self { record, extra })
    }
}
pub fn parse(raw: &[u8]) -> Result<Value, Error> {
    serde_json::from_slice(raw).map_err(|_| Error::Unreadable)
}
/// A stored list. Only an array is one: text that is blank says nothing about what
/// was saved, so it is no more an empty list than damaged text is.
pub fn rows<T: Record>(raw: &[u8], key_id: KeyId, new_id: NewId) -> Result<Vec<Stored<T>>, Error> {
    let Value::Array(items) = parse(raw)? else {
        return Err(Error::Unreadable);
    };
    items
        .into_iter()
        .map(|v| Stored::decode(v, key_id, new_id))
        .collect()
}
pub fn keys(raw: &[u8], key_id: KeyId, new_id: NewId) -> Result<Vec<Stored<RestoreKey>>, Error> {
    let mut ids = HashSet::new();
    let mut records = rows::<RestoreKey>(raw, key_id, new_id)?;
    records.retain(|row| {
        !crate::blank(&row.record.id)
            && !pem(&row.record.private_key_pem).is_empty()
            && ids.insert(row.record.id.clone())
    });
    Ok(records)
}
pub fn encode<T: Record>(rows: &[Stored<T>]) -> Vec<u8> {
    Value::Array(rows.iter().map(Stored::value).collect())
        .to_string()
        .into_bytes()
}

pub fn pem(s: &str) -> String {
    s.strip_prefix('\u{feff}')
        .unwrap_or(s)
        .replace("\r\n", "\n")
        .replace('\r', "\n")
        .trim_matches(crate::whitespace)
        .to_owned()
}
fn string(value: Value) -> String {
    match value {
        Value::String(s) => s,
        other => other.to_string(),
    }
}
pub fn text(o: &mut Object, key: &str) -> String {
    o.remove(key).map(string).unwrap_or_default()
}
fn id(o: &mut Object, random: NewId) -> Result<String, Error> {
    match o.remove("id") {
        Some(value) => Ok(string(value)),
        None => random(),
    }
}
fn boolean(o: &mut Object, k: &str) -> bool {
    text(o, k).eq_ignore_ascii_case("true")
}
pub fn integer(v: Option<Value>) -> Option<i64> {
    match v? {
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|x| x as i64)),
        Value::String(s) => s.trim().parse::<f64>().ok().map(|x| x as i64),
        _ => None,
    }
}
fn int(o: &mut Object, k: &str, default: i32) -> i32 {
    match o.remove(k) {
        Some(Value::Number(n)) => n
            .as_i64()
            .map(|x| x as i32)
            .or_else(|| n.as_f64().map(|x| x as i32)),
        Some(Value::String(s)) => s.trim().parse::<f64>().ok().map(|x| x as i32),
        _ => None,
    }
    .unwrap_or(default)
}
macro_rules! codes {
    ($ty:ident, $first:ident=$name:literal $(,$item:ident=$s:literal)*)=>{
        impl Code for $ty {
            fn read(s:&str)->Self{match s{$($s=>Self::$item,)* _=>Self::$first}}
            fn code(self)->&'static str{match self{Self::$first=>$name,$(Self::$item=>$s,)*}}
        }
    }
}
pub trait Code {
    fn read(s: &str) -> Self;
    fn code(self) -> &'static str;
}
codes!(
    RestoreAuthType,
    Password = "PASSWORD",
    Key = "KEY",
    TailscaleSsh = "TAILSCALE_SSH"
);
codes!(RestoreHostProtocol, Ssh = "SSH", Telnet = "TELNET");
codes!(RestoreSessionPersistence, None = "NONE", Tmux = "TMUX");
codes!(RestoreTelnetCharset, Utf8 = "UTF_8", Gb18030 = "GB18030");
codes!(RestoreTelnetBackspace, Del = "DEL", CtrlH = "CTRL_H");
codes!(RestoreNetworkKind, Proxy = "PROXY", Tailscale = "TAILSCALE");
codes!(
    RestoreProxyType,
    Socks5 = "SOCKS5",
    Socks4 = "SOCKS4",
    Http = "HTTP",
    Https = "HTTPS"
);

macro_rules! fields {
    ($o:ident, $($k:literal:$v:expr),* $(,)?)=>{$($o.insert($k.into(),json!($v));)*}
}
const ORIGIN: &str = "sshConfig";

fn place_fields(place: &ConfigPlace) -> Object {
    let mut o = Object::new();
    fields!(o,"host":&place.address,"port":place.port,"username":&place.username);
    o
}
/// The import of a host, only written for hosts that have one. One that cannot be read stays
/// among the unknown fields.
fn origin(o: &mut Object) -> Option<ConfigOrigin> {
    let place = |v: &Value| {
        Some(ConfigPlace {
            address: v["host"].as_str()?.to_owned(),
            port: v["port"].as_i64()?.try_into().ok()?,
            username: v["username"].as_str()?.to_owned(),
        })
    };
    let v = o.get(ORIGIN)?;
    let names = v["names"].as_array()?.iter();
    let origin = ConfigOrigin {
        names: names
            .map(|n| Some(n.as_str()?.to_owned()))
            .collect::<Option<_>>()?,
        place: place(v)?,
        via: v["via"]
            .as_array()?
            .iter()
            .map(place)
            .collect::<Option<_>>()?,
        key_path: v["keyPath"].as_str()?.to_owned(),
        imported_at: v["importedAt"].as_i64()?,
    };
    o.remove(ORIGIN);
    Some(origin)
}
impl Record for RestoreHost {
    fn id(&self) -> &str {
        &self.id
    }
    fn decode(o: &mut Object, _: KeyId, new: NewId) -> Result<Self, Error> {
        let host_protocol = RestoreHostProtocol::read(&text(o, "hostProtocol"));
        let telnet = host_protocol == RestoreHostProtocol::Telnet;
        let ssh = |o: &mut Object, k: &str| {
            let v = text(o, k);
            if telnet { String::new() } else { v }
        };
        Ok(Self {
            id: id(o, new)?,
            host_protocol,
            label: text(o, "label"),
            host: text(o, "host"),
            port: int(o, "port", if telnet { 23 } else { 22 }),
            username: ssh(o, "username"),
            auth_type: RestoreAuthType::read(&ssh(o, "authType")),
            password: ssh(o, "password"),
            key_id: ssh(o, "keyId"),
            private_key_pem: ssh(o, "privateKeyPem"),
            passphrase: ssh(o, "passphrase"),
            use_mosh: boolean(o, "useMosh") && !telnet,
            jump_host_id: text(o, "jumpHostId"),
            network_id: text(o, "networkId"),
            startup_command: ssh(o, "startupCommand"),
            login_command: text(o, "loginCommand"),
            group: text(o, "group"),
            last_connected_at: integer(o.remove("lastConnectedAt")).unwrap_or_default(),
            persistence: RestoreSessionPersistence::read(&ssh(o, "persistence")),
            tmux_session_name: ssh(o, "tmuxSessionName"),
            tmux_target_stamp: ssh(o, "tmuxTargetStamp"),
            forward_ports: ssh(o, "forwardPorts"),
            telnet_charset: RestoreTelnetCharset::read(&text(o, "telnetCharset")),
            telnet_backspace: RestoreTelnetBackspace::read(&text(o, "telnetBackspace")),
            ssh_config: origin(o),
        })
    }
    fn encode(&self, o: &mut Object) {
        fields!(o,"id":&self.id,"label":&self.label,"hostProtocol":self.host_protocol.code(),"host":&self.host,
        "port":self.port,"username":&self.username,"authType":self.auth_type.code(),"password":&self.password,
        "keyId":&self.key_id,"privateKeyPem":&self.private_key_pem,"passphrase":&self.passphrase,
        "useMosh":self.use_mosh,"jumpHostId":&self.jump_host_id,"networkId":&self.network_id,
        "startupCommand":&self.startup_command,"loginCommand":&self.login_command,"group":&self.group,
        "lastConnectedAt":self.last_connected_at,"persistence":self.persistence.code(),"tmuxSessionName":&self.tmux_session_name,
        "tmuxTargetStamp":&self.tmux_target_stamp,"forwardPorts":&self.forward_ports,"telnetCharset":self.telnet_charset.code(),
        "telnetBackspace":self.telnet_backspace.code());
        if let Some(from) = &self.ssh_config {
            let mut origin = place_fields(&from.place);
            fields!(origin,"names":&from.names,"via":from.via.iter().map(place_fields).collect::<Vec<_>>(),
            "keyPath":&from.key_path,"importedAt":from.imported_at);
            o.insert(ORIGIN.into(), Value::Object(origin));
        }
    }
}
impl Record for RestoreKey {
    fn id(&self) -> &str {
        &self.id
    }
    fn decode(o: &mut Object, key_id: KeyId, _: NewId) -> Result<Self, Error> {
        let private_key_pem = text(o, "privateKeyPem");
        let passphrase = text(o, "passphrase");
        let mut id = text(o, "id").trim_matches(crate::whitespace).to_owned();
        if id.is_empty() {
            let normalized = pem(&private_key_pem);
            if !normalized.is_empty() {
                id = key_id(&normalized, &passphrase)
            }
        }
        Ok(Self {
            id,
            private_key_pem,
            passphrase,
            name: text(o, "name"),
            public_key: text(o, "publicKey"),
            fingerprint: text(o, "fingerprint"),
            algorithm_label: text(o, "algorithmLabel"),
            created_at: integer(o.remove("createdAt")).unwrap_or_default(),
        })
    }
    fn encode(&self, o: &mut Object) {
        fields!(o,"id":&self.id,"name":&self.name,"privateKeyPem":&self.private_key_pem,"passphrase":&self.passphrase,
        "publicKey":&self.public_key,"fingerprint":&self.fingerprint,"algorithmLabel":&self.algorithm_label,"createdAt":self.created_at);
    }
}
impl Record for RestoreNetwork {
    fn id(&self) -> &str {
        &self.id
    }
    fn decode(o: &mut Object, _: KeyId, new: NewId) -> Result<Self, Error> {
        Ok(Self {
            id: id(o, new)?,
            name: text(o, "name"),
            kind: RestoreNetworkKind::read(&text(o, "kind")),
            revision: int(o, "revision", 1).max(1),
            control_url: text(o, "controlUrl"),
            device_name: text(o, "deviceName"),
            proxy_type: RestoreProxyType::read(&text(o, "proxyType")),
            proxy_host: text(o, "proxyHost"),
            proxy_port: int(o, "proxyPort", 1080),
            username: text(o, "username"),
            password: text(o, "password"),
            extra_ca_pem: text(o, "extraCaPem"),
        })
    }
    fn encode(&self, o: &mut Object) {
        fields!(o,"id":&self.id,"name":&self.name,"kind":self.kind.code(),"revision":self.revision,"controlUrl":&self.control_url,
        "deviceName":&self.device_name,"proxyType":self.proxy_type.code(),"proxyHost":&self.proxy_host,"proxyPort":self.proxy_port,
        "username":&self.username,"password":&self.password,"extraCaPem":&self.extra_ca_pem);
    }
}

pub fn network_rows(
    raw: &[u8],
    key_id: KeyId,
    new_id: NewId,
    default_control: &str,
) -> Result<Vec<Stored<RestoreNetwork>>, Error> {
    let Value::Array(items) = parse(raw)? else {
        return Err(Error::Unreadable);
    };
    items
        .into_iter()
        .map(|mut value| {
            if let Some(map) = value.as_object_mut() {
                map.entry("controlUrl")
                    .or_insert_with(|| default_control.into());
            }
            Stored::decode(value, key_id, new_id)
        })
        .collect()
}
