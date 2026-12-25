<div align="center">

# Moke Terminal

**Android 原生终端，用手机或平板通过 SSH、mosh 和 Telnet 连接服务器、照看远端会话。**

[![CI](https://github.com/briqt/moke-terminal/actions/workflows/ci.yml/badge.svg)](https://github.com/briqt/moke-terminal/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/briqt/moke-terminal?sort=semver)](https://github.com/briqt/moke-terminal/releases)
[![Android](https://img.shields.io/badge/Android-11%2B-blue)](#安装)

</div>

<p align="center"><a href="README.md">English</a> · <b>简体中文</b></p>

## 功能

- **连接**：SSH 和 mosh 可用密码、SSH 密钥或 Tailscale SSH 登录，确认主机密钥指纹，支持 SSH 跳板机，可按主机设置启动命令，也可从 SSH 配置文件或粘贴的内容导入主机。Telnet 编码可选 `UTF-8` 或 `GB18030`，也可经代理、内置 Tailscale 和 SSH 跳板机连接；它不加密，也没有文件、端口转发和 tmux 功能。
- **SSH 密钥**：可在本机生成 Ed25519 或 RSA 4096 密钥，也可导入 OpenSSH、PEM、PKCS#8 和 PPK 密钥。多台主机可共用一把密钥。
- **mosh**：客户端已内置。切换网络后会话可以继续，连不上服务器时会显示原因。网络较慢时，输入的文字可先于服务器回显显示。
- **内置 Tailscale**：可在应用内选择设备，也可用 Tailscale IP 地址或 MagicDNS 名称连接，支持官方与自建控制服务器。不占用系统 VPN。
- **代理**：支持 HTTP、HTTPS、SOCKS4 和 SOCKS5，可按主机选择。
- **会话与 tmux**：多个会话可在后台保持连接，按主机分组，并标出需要处理的会话。点按终端标题可切换会话，或打开同一主机上的 tmux 会话；tmux 会话也可新建、重命名和结束。端口转发只监听本机回环接口。
- **文件**：通过 SFTP 从会话的工作目录开始浏览，可新建、重命名和删除文件与目录。上传和下载可断点续传，续传前核对已传内容。可预览代码、Markdown、HTML、图片和 PDF。
- **文本编辑**：可编辑 5 MB 以内的远端文本文件。断线后可原地重连并保存，草稿不会丢失。
- **终端**：滚屏历史查找、自定义快捷键与组合键、输入法、长文本输入框、剪贴板与通知、字体和配色。
- **链接与附件**：可打开或复制网址和终端超链接（OSC 8），也可从远端路径预览文件。粘贴、分享或选择图片和文件，上传后会插入远端路径。
- **配置备份**：通过 HTTPS 将端到端加密的备份上传到 WebDAV 服务器。恢复前可预览改动，再按所选类别合并或替换。
- **界面**：浅色与深色主题，五种色调可选，Android 12 及以上也可跟随壁纸。宽屏上可并排显示主机、终端和文件。
- **语言**：简体中文、繁体中文、英语、日语、韩语、西班牙语、葡萄牙语、法语、德语、意大利语、俄语、波兰语、土耳其语和印尼语。除简体中文和英语外均为机器翻译，尚未经母语者审校，[欢迎指正](CONTRIBUTING.zh-CN.md#翻译)。

保存的密码、SSH 私钥、网络凭据与 Tailscale 登录状态均加密存储，密钥由 Android Keystore 保管。崩溃报告只存在本机，由你决定是否发送。

## 截图

<div align="center">
<img src="docs/screenshot-connections.png" alt="主机" width="160"/>&nbsp;<img src="docs/screenshot-terminal.png" alt="终端" width="160"/>&nbsp;<img src="docs/screenshot-tmux.png" alt="远端会话" width="160"/>&nbsp;<img src="docs/screenshot-files.png" alt="远端文件" width="160"/>&nbsp;<img src="docs/screenshot-appearance.png" alt="外观（浅色主题）" width="160"/>
<br/><sub>主机 · 终端 · 远端会话 · 远端文件 · 外观（浅色主题）</sub>
</div>

## 安装

需要 **Android 11 及以上**、**arm64-v8a** 设备。从 [Releases](https://github.com/briqt/moke-terminal/releases) 下载 APK，按系统提示允许安装。发布包使用固定签名，可覆盖升级。应用内默认检查正式版，可在「设置 → 关于」中开启包含预览版。本页按当前源码编写，部分功能可能只在预览版中提供。

发布的 APK 附有构建来源证明，可用 GitHub CLI 核对：

```bash
gh attestation verify moke-terminal-<tag>.apk --repo briqt/moke-terminal
```

v0.3.0-rc.1 及更早的版本在仓库改名前构建：文件名为 `moke-<tag>.apk`，仓库写 `briqt/moke`。

## 使用内置 Tailscale

1. 在「设置 → 网络」添加 Tailscale，选择官方或自建控制服务器并完成登录。
2. 新建或编辑主机，点按「主机地址」右侧的设备图标选择设备，网络会一并填好；也可以手动填写 Tailscale IP 或 MagicDNS 名称，再在「网络」中选择该网络。

远端已启用 Tailscale SSH 且允许指定系统用户登录时，可选择「Tailscale SSH」认证，无需填写密码或私钥。此方式需直接通过所选网络访问 22 端口，不经跳板机。普通 SSH 仍使用主机配置的密码或私钥。

内置网络仅供 Moke Terminal 的连接使用，不为其他应用提供网络接入。

## 使用 mosh

远端需安装 `mosh-server`，且设备能访问它的 UDP 端口（默认 60000–61000）。未安装 `mosh-server` 或首次连接无响应时，可在本次会话改用 SSH。

- **代理**：需使用支持 UDP 转发的 SOCKS5 代理。HTTP、HTTPS 与 SOCKS4 代理不能承载 mosh。
- **SSH 跳板机**：跳板机只承载启动 mosh 的 SSH 连接。UDP 数据由设备直接发往目标，目标须能直达。
- **滚屏历史**：mosh 只同步当前屏幕，快速滚过的输出可能不在本地历史中。需要完整历史时，请在远端使用 tmux。

## 程序等你时收到提醒

不在查看的会话中，有程序响铃或发出通知时，应用会在列表中标记该会话，并发送系统通知。提醒默认开启，可在「设置 → 终端与输入」中关闭「提醒通知」。系统也需允许本应用发送通知。

会自行报告状态（OSC 7501）的程序不用配置响铃：列表会显示它在运行、等待、已完成还是出错，后三种会发送提醒。mosh 与 tmux 3.8 及更早版本不传递这种报告，仍需使用响铃。

程序在等待，却未收到提醒时：

- **让程序响铃**：许多程序默认不响铃。请在程序自己的设置中找到通知方式，选择终端响铃。默认设置下，tmux 与 mosh 会传递响铃，但会丢弃其他通知。
- **测试**：运行 `sleep 5; printf '\a'`，并在结束前切换到其他会话或应用。如果收到提醒，说明是程序没有响铃。
- **tmux 选项**：如果更改过 `bell-action` 或 `visual-bell`，请恢复默认值 `any` 与 `off`。
- **连接**：会话断开期间收不到提醒，见下一节。

## 后台保持连接

会话能保持多久，取决于网络状况与 Android 后台限制。如果切到后台或息屏后断线，请在「设置 → 终端与输入」中确认「忽略电池优化」和「后台保持唤醒」已开启。

## 项目构成

界面使用 Kotlin 与 Jetpack Compose 编写。终端、SSH、mosh 与 Telnet 协议以及文件传输由 Rust 核心实现。内置网络使用 Go 编写。目录说明见 [CONTRIBUTING](CONTRIBUTING.zh-CN.md#目录结构)。

## 构建与反馈

构建条件与命令见 [CONTRIBUTING](CONTRIBUTING.zh-CN.md)。欢迎通过 [issue](https://github.com/briqt/moke-terminal/issues) 反馈问题、提出建议，不接受外部 Pull Request。

## 社区

[学 AI，上 Linux DO](https://linux.do/)

## 许可

Moke Terminal 采用 **GPL-3.0-or-later**，见 [LICENSE](LICENSE)。内置的 `terminal-view/` 模块采用 Apache-2.0。各目录适用的许可见 [COPYRIGHT.md](COPYRIGHT.md)，第三方组件、字体及其许可见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.zh-CN.md)。分发时须遵守各组件许可及对应源码提供义务。
