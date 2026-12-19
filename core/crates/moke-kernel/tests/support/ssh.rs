// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

fn target() -> EffectiveTarget {
    let addr = env::var("MOKE_SSH_IT").unwrap();
    let (host, port) = addr.rsplit_once(':').unwrap();
    EffectiveTarget {
        host: RouteHost {
            id: "a".into(),
            endpoint: RouteEndpoint {
                address: host.into(),
                port: port.parse().unwrap(),
                username: env::var("MOKE_SSH_IT_USER").unwrap(),
            },
            telnet: false,
            use_mosh: false,
            auth: RouteAuth::Password,
            jump_id: String::new(),
            network_id: String::new(),
        },
        jump: None,
        network: None,
    }
}

fn spec(serial: u64) -> Start {
    Start{id:serial.to_string(),target:target(),epoch:0,startup:Some(
        r#"head -c 3145728 /dev/zero | tr '\000' x; printf '\r\n'; read value; printf 'answer=%s\r\nTAIL\r\n' "$value"; exit 23"#.into()),
        observer:None,observe_default:false,suppress_login:false,
        text:Text{connecting:"connecting".into(),failed:"failed".into(),errors:Default::default(),normal:"finished".into(),interrupted:"interrupted".into(),disconnected:"lost".into(),command_exit:String::new(),ended_code:String::new(),ended_signal:String::new()},
        size:Size{cols:80,rows:24,cell_width:8,cell_height:16},cursor:0,palette:None,forwards:Vec::new()}
}
