<div align="center">

# Moke Terminal

**A native Android terminal for reaching servers and looking after remote sessions from a phone or tablet, over SSH, mosh and Telnet.**

[![CI](https://github.com/briqt/moke-terminal/actions/workflows/ci.yml/badge.svg)](https://github.com/briqt/moke-terminal/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/briqt/moke-terminal?sort=semver)](https://github.com/briqt/moke-terminal/releases)
[![Android](https://img.shields.io/badge/Android-11%2B-blue)](#install)

</div>

<p align="center"><b>English</b> · <a href="README.zh-CN.md">简体中文</a></p>

## Features

- **Connections**: SSH and mosh, with password, SSH key or Tailscale SSH login, host-key fingerprint confirmation, an SSH jump host, and a startup command per host. Hosts can be imported from an SSH config file or pasted text. Telnet, in `UTF-8` or `GB18030`, also works over proxies, built-in Tailscale and SSH jump hosts. It is unencrypted and has no file, port forwarding or tmux features.
- **SSH keys**: generate Ed25519 or RSA 4096 keys on the device, or import OpenSSH, PEM, PKCS#8 and PPK keys. Several hosts can share one key.
- **mosh**: the client is built in. A session carries on after a network change and says why when it cannot reach the server. On slow links, typed text can appear before the server echoes it.
- **Built-in Tailscale**: pick a device in the app, or connect by Tailscale IP address or MagicDNS name, with the official or a self-hosted control server. It does not use the system VPN slot.
- **Proxies**: HTTP, HTTPS, SOCKS4 and SOCKS5, selectable per host.
- **Sessions and tmux**: multiple sessions stay connected in the background, grouped by host, with a mark on those that need you. Tap the title of a terminal to switch to another one or to a tmux session on the same host. tmux sessions can also be created, renamed and ended. Port forwarding listens only on the device's loopback interface.
- **Files**: browse over SFTP from the session's working directory, and create, rename or delete files and folders. Uploads and downloads can resume after checking the part already transferred. Preview code, Markdown, HTML, images and PDF.
- **Text editing**: edit remote text files up to 5 MB. If the connection drops, reconnect in place and save without losing the draft.
- **Terminal**: scrollback search, customizable shortcut keys and key combinations, input method support, a text box for longer input, clipboard and notification support, fonts and color schemes.
- **Links and attachments**: open or copy web addresses and terminal hyperlinks (OSC 8), and preview remote files from their paths. Paste, share or pick images and files to upload them and insert their remote paths.
- **Config backup**: upload end-to-end encrypted backups to a WebDAV server over HTTPS. Preview the changes, then merge or replace the categories you select.
- **Interface**: light and dark themes in five tones, or in the colors of the wallpaper from Android 12. Wide screens can show hosts, the terminal and files side by side.
- **Languages**: English, Simplified and Traditional Chinese, Japanese, Korean, Spanish, Portuguese, French, German, Italian, Russian, Polish, Turkish and Indonesian. All but English and Simplified Chinese are machine-translated and have not been checked by native speakers yet. [Corrections are welcome](CONTRIBUTING.md#translations).

Saved passwords, SSH private keys, network credentials and the Tailscale login state are encrypted with a key held in the Android Keystore. Crash reports stay on the device unless you choose to send them.

## Screenshots

<div align="center">
<img src="docs/screenshot-connections.png" alt="Hosts" width="160"/>&nbsp;<img src="docs/screenshot-terminal.png" alt="Terminal" width="160"/>&nbsp;<img src="docs/screenshot-tmux.png" alt="Remote sessions" width="160"/>&nbsp;<img src="docs/screenshot-files.png" alt="Remote files" width="160"/>&nbsp;<img src="docs/screenshot-appearance.png" alt="Appearance (light theme)" width="160"/>
<br/><sub>Hosts · Terminal · Remote sessions · Remote files · Appearance (light theme)</sub>
</div>

## Install

Requires **Android 11 or newer** and an **arm64-v8a** device. Download the APK from [Releases](https://github.com/briqt/moke-terminal/releases) and allow installation from that source. Published APKs use a stable signing key and support in-place upgrades. In-app update checks offer stable releases by default; pre-releases can be enabled under **Settings → About**. This page describes the current source, so some features may only be in a pre-release.

Release APKs are published with a build provenance attestation, which you can check with the GitHub CLI:

```bash
gh attestation verify moke-terminal-<tag>.apk --repo briqt/moke-terminal
```

Releases up to v0.3.0-rc.1 were built under the earlier repository name: the file is `moke-<tag>.apk` and the repository `briqt/moke`.

## Use built-in Tailscale

1. Open **Settings → Network**, add Tailscale, choose the official or a self-hosted control server, and log in.
2. Add or edit a host and tap the device icon in the **Host** field; the network is filled in with the device. You can also enter a Tailscale IP address or MagicDNS name and select the network under **Network**.

If the target has Tailscale SSH enabled and its policy permits the requested system user, choose **Tailscale SSH** authentication without a password or private key. This requires a direct connection over the selected network on port 22, without a jump host. Ordinary SSH still uses the password or private key configured for the host.

The built-in network is used only for connections of Moke Terminal; it does not provide network access for other apps.

## Use mosh

Install `mosh-server` on the remote host and make sure the device can reach its UDP ports, 60000–61000 by default. If `mosh-server` is missing or the first connection gets no response, you can switch to SSH for that session.

- **Proxies**: mosh needs a SOCKS5 proxy that supports UDP forwarding. HTTP, HTTPS and SOCKS4 proxies cannot carry it.
- **SSH jump hosts**: the jump host only carries the SSH connection that starts mosh. UDP traffic goes straight from the device to the target, which must be directly reachable.
- **Scrollback**: mosh synchronizes the current screen, so output that scrolls by quickly may be missing from the local history. Use tmux on the remote host to keep the full history.

## Know when a program is waiting

When a program rings the terminal bell or sends a notification in a session you are not viewing, the app marks that session in the list and sends you a notification. Alerts are on by default. You can turn them off with **Alert notifications** under **Settings → Terminal & input**. Android also has to allow notifications from the app.

Programs that report their own status (OSC 7501) need no bell. The list shows whether they are working, waiting, finished or failed, and you get an alert for all but the first. mosh and tmux 3.8 or earlier do not pass these reports on, so the bell is still needed there.

If a program is waiting and you get no alert:

- **Have the program ring the bell**: many programs do not do so by default. Look for the notification method in the program's own settings and choose the terminal bell. With default settings, tmux and mosh pass on the bell but drop other notifications.
- **Test it**: run `sleep 5; printf '\a'` and switch to another session or app before it finishes. If you get an alert, the program is not ringing the bell.
- **tmux options**: if you changed `bell-action` or `visual-bell`, set them back to the defaults, `any` and `off`.
- **Connection**: no alert arrives while the session is disconnected. See the next section.

## Stay connected in the background

How long a session lasts depends on the network and on Android background restrictions. If sessions drop in the background or with the screen off, make sure **Ignore battery optimizations** and **Keep awake in background** are on under **Settings → Terminal & input**.

## How it is built

The interface is written in Kotlin with Jetpack Compose. The terminal, the SSH, mosh and Telnet protocols, and file transfer run in a Rust core. The built-in network is written in Go. [CONTRIBUTING](CONTRIBUTING.md#repository-layout) describes the repository layout.

## Build & feedback

See [CONTRIBUTING](CONTRIBUTING.md) for build instructions. Report bugs and suggest changes in an [issue](https://github.com/briqt/moke-terminal/issues). Outside pull requests are not accepted.

## Community

[学 AI，上 Linux DO](https://linux.do/), a Chinese-language community

## License

Moke Terminal is released under **GPL-3.0-or-later**; see [LICENSE](LICENSE). The vendored `terminal-view/` module is under Apache-2.0. [COPYRIGHT.md](COPYRIGHT.md) lists what applies to each directory, and [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md) lists third-party components, fonts and their licenses. Anyone distributing Moke Terminal must meet the applicable license and corresponding-source requirements.
