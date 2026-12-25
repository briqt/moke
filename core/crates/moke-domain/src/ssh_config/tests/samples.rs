// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Made-up configurations. A file under `/etc/ssh` is the system's.

pub type Files = &'static [(&'static str, &'static str)];

pub const PLAIN: Files = &[(
    "~/.ssh/config",
    "
Host web
  HostName 203.0.113.10
  User deploy
  IdentityFile ~/.ssh/id_web

Host DB
  HostName db.example.com
  Port 2222

Host nas.lan
  User admin

Host *
  ServerAliveInterval 30
  User root
",
)];

pub const NAMES: Files = &[(
    "~/.ssh/config",
    "
Host web web.example.com 203.0.113.10
  HostName 203.0.113.10
Host node1 node2 node3
  User ops
Host api api-old
  HostName %h.example.com
",
)];

pub const WILDCARDS: Files = &[(
    "~/.ssh/config",
    "
Host gw.corp
  HostName 198.51.100.1
  ProxyJump none
Host *.corp !db.corp
  User corp
  ProxyJump gw.corp
Host app.corp db.corp
  Port 2200
Host node?
  HostName 10.0.0.%h
",
)];

pub const FOLDERS: Files = &[
    (
        "~/.ssh/config",
        "
Include config.d/*.conf
Include ~/.box/ssh/config

Host home
  HostName 192.168.1.5
",
    ),
    (
        "~/.ssh/config.d/20-globex.conf",
        "Host globex-1\n  HostName 10.2.0.1\nHost globex-2\n  HostName 10.2.0.2\n",
    ),
    (
        "~/.ssh/config.d/10-acme.conf",
        "Host acme-web\n  HostName 10.1.0.1\nHost acme-db\n  HostName 10.1.0.2\n",
    ),
    (
        "~/.ssh/config.d/30-one.conf",
        "Host lonely\n  HostName 10.3.0.1\n",
    ),
    (
        "~/.box/ssh/config",
        "Host box\n  HostName 127.0.0.1\n  Port 32222\n  ProxyCommand '/opt/box/helper' ssh-proxy %h %p\n",
    ),
];

pub const ONE_FILE: Files = &[(
    "~/.ssh/config",
    "
# my ssh config, do not share

Host laptop
  HostName 192.168.1.9

# ===== Production =====
# the web tier
Host p1
  HostName 10.0.0.1
# Host p-old
#   HostName 10.0.0.99
Host p2
  HostName 10.0.0.2

##############
#  Staging   #
##############
Host s1
  HostName 10.0.1.1

# rebooted on Fridays
Host s2
  HostName 10.0.1.2
",
)];

pub const CODE: Files = &[(
    "~/.ssh/config",
    "
Host github.com
  IdentityFile ~/.ssh/id_github
Host gh-work
  HostName github.com
  User git
  IdentityFile ~/.ssh/id_work
Host github-443
  HostName ssh.github.com
  Port 443
  User git
Host git.corp.example
  User git
  Port 7999
Host gitlab-box
  HostName 10.0.0.30
  User root
",
)];

pub const JUMPS: Files = &[(
    "~/.ssh/config",
    "
Host edge
  HostName 198.51.100.7
  User hop
Host bastion
  HostName 10.9.0.1
  User ops
  ProxyJump edge
Host inner
  HostName 10.9.1.5
  User app
  ProxyJump bastion
Host inner2
  HostName 10.9.1.6
  User app
  ProxyJump admin@bastion:2200,mid
Host oldstyle
  HostName 10.9.1.7
  User app
  ProxyCommand ssh -W %h:%p bastion
Host oldnc
  HostName 10.9.1.10
  User app
  ProxyCommand ssh -q ops2@bastion nc -w 5 %h %p 2>/dev/null
Host socks
  HostName 10.9.1.8
  ProxyCommand nc -X 5 -x 127.0.0.1:1080 %h %p
Host selfloop
  HostName 10.9.1.9
  ProxyJump selfloop
",
)];

/// Must never reach ssh: it would run the commands.
pub const EXEC: Files = &[(
    "~/.ssh/config",
    "
Match host * exec \"true\"
Match originalhost office exec \"false\"
  ProxyJump gw
Host office
  HostName 10.5.0.1
  User me
Host pub
  HostName 203.0.113.50
  User me
",
)];

pub const KEYS: Files = &[(
    "~/.ssh/config",
    "
Host agent-only
  HostName 10.6.0.1
  User a
  IdentityAgent \"~/Library/Group Containers/agent/agent.sock\"
  IdentityFile ~/.ssh/work.pub
  IdentitiesOnly yes
Host cert
  HostName 10.6.0.2
  User b
  IdentityFile ~/.ssh/id_c
  CertificateFile ~/.ssh/id_c-cert.pub
Host token
  HostName 10.6.0.3
  User c
  PKCS11Provider /usr/lib/token.so
Host many
  HostName 10.6.0.4
  User d
  IdentityFile ~/.ssh/k1
  IdentityFile ~/.ssh/k2
",
)];

pub const MACHINE: Files = &[(
    "~/.ssh/config",
    "
Host vm
  HostName 127.0.0.1
  Port 2222
  User vagrant
  StrictHostKeyChecking no
  UserKnownHostsFile /dev/null
",
)];

pub const EXTRAS: Files = &[(
    "~/.ssh/config",
    "
Host work
  HostName 10.7.0.1
  User me
  RemoteCommand tmux new -A -s main
  RequestTTY yes
Host tunnel
  HostName 10.7.0.1
  User me
  LocalForward 5432 db.internal:5432
  LocalForward 8080 localhost:8080
  RemoteForward 9000 localhost:9000
  DynamicForward 1080
  SessionType none
Host agentfwd
  HostName 10.7.0.2
  User me
  ForwardAgent yes
  SetEnv LANG=C.UTF-8
",
)];

pub const ORDER: Files = &[
    (
        "~/.ssh/config",
        "
Host dup
  HostName 10.8.0.1
Host dup
  HostName 10.8.0.2
  Port 2022
Host only
  Include config.d/nested
Host reach
  HostName 10.8.0.3
",
    ),
    (
        "~/.ssh/config.d/nested",
        "Host hidden-here\n  HostName 10.8.9.9\n",
    ),
];

pub const SAVED: Files = &[(
    "~/.ssh/config",
    "
Host web
  HostName 203.0.113.10
  User deploy
Host web-tunnel
  HostName 203.0.113.10
  User deploy
  LocalForward 5432 localhost:5432
Host db
  HostName DB.example.com
  User root
Host moved
  HostName 10.0.0.9
  User root
Host mine
  HostName 10.0.0.40
  User root
Host inner
  HostName 192.168.1.10
  User root
  ProxyJump web
",
)];

pub const BROKEN: Files = &[(
    "~/.ssh/config",
    "\u{feff}Host first
  HostName 10.0.0.1
Host second
  NotAnOption yes
  HostName 10.0.0.2
Include missing/*.conf
Host \"third
Host fourth
  HostName 10.0.0.4
",
)];

pub const SYSTEM: Files = &[
    (
        "~/.ssh/config",
        "
Host srv
  HostName srv.example.com
  User me
",
    ),
    (
        "/etc/ssh/ssh_config",
        "Include /etc/ssh/ssh_config.d/*.conf\n",
    ),
    (
        "/etc/ssh/ssh_config.d/50-distro.conf",
        "
Match final all
  GSSAPIAuthentication yes
  ForwardX11Trusted yes
Host *
  SendEnv LANG LC_*
",
    ),
];

/// Those that ssh takes in as they are, at any version since 9.
pub const ACCEPTED: &[Files] = &[
    PLAIN, NAMES, WILDCARDS, FOLDERS, ONE_FILE, CODE, JUMPS, KEYS, MACHINE, EXTRAS, ORDER, SAVED,
    SYSTEM,
];
