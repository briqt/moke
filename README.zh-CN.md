<div align="center">

# Moke · 墨客

**Android 原生 SSH / mosh 终端，内置 Tailscale，支持代理、多会话、tmux 和 SFTP。**

[![CI](https://github.com/briqt/moke/actions/workflows/ci.yml/badge.svg)](https://github.com/briqt/moke/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/briqt/moke?sort=semver)](https://github.com/briqt/moke/releases)
[![Android](https://img.shields.io/badge/Android-11%2B-blue)](#安装)

</div>

<p align="center"><a href="README.md">English</a> · <b>简体中文</b></p>

## 功能

- **SSH / mosh / Telnet**：密码、SSH 密钥（统一管理、本机生成与多格式导入）及 Tailscale SSH 身份认证、主机密钥指纹确认、SSH 跳板机、按主机配置启动命令；支持 Telnet 连接内网设备（可复用代理、内置 Tailscale 与跳板机，支持 `UTF-8` / `GB18030` 编码切换）。
- **内置 Tailscale**：可在应用内选择可见设备，或使用 Tailscale IP 和 MagicDNS 主机名连接，支持官方与自建控制服务器。用户态客户端不占用系统 VPN。
- **代理**：支持 HTTP / HTTPS / SOCKS4 / SOCKS5，可按主机选择使用的网络。
- **会话与 tmux**：多会话、后台连接、远端 tmux 会话管理，以及仅监听设备本机回环接口的端口转发。
- **文件**：SFTP 目录浏览与工作目录跟随、新建 / 重命名 / 删除、支持断点续传的上传下载、内置文件预览（代码、Markdown、HTML、图片、PDF）与文本轻量编辑、发送文件路径到终端。
- **终端**：滚屏历史文本查找、可自定义底部快捷键与组合键、输入法输入、文本段输入、剪贴板与通知、字体和配色、中英双语界面。
- **终端链接与文件** — 长按网址可用系统浏览器打开，长按远端路径可预览文件。通过粘贴、系统分享或终端菜单上传图片和文件后，可直接插入远端路径。
- **配置备份**：支持通过 HTTPS WebDAV 上传端到端加密备份，按类别预览并合并或替换恢复。

连接凭据、SSH 私钥、网络凭据与 tailnet 登录状态经 Android Keystore 加密保存。

## 使用内置 Tailscale

1. 在「设置 → 网络」添加 Tailscale，选择官方或自建控制服务器并完成登录。
2. 新建或编辑主机，在「网络」中选择该 Tailscale 网络，点击「选择设备」；也可以手动填写 Tailscale IP 或 MagicDNS 名称。

远端已启用 Tailscale SSH 且允许指定系统用户登录时，可选择「Tailscale SSH」认证，无需填写密码或私钥。此方式需直接通过所选网络访问 22 端口，不经跳板机。普通 SSH 仍使用主机配置的密码或私钥。

内置网络仅供 Moke 的连接使用，不为其他应用提供网络接入。

## 截图

<div align="center">
<img src="docs/screenshot-connections.png" alt="主机" width="160"/>&nbsp;<img src="docs/screenshot-terminal.png" alt="终端" width="160"/>&nbsp;<img src="docs/screenshot-tmux.png" alt="tmux 面板" width="160"/>&nbsp;<img src="docs/screenshot-files.png" alt="远端文件" width="160"/>&nbsp;<img src="docs/screenshot-appearance.png" alt="外观（浅色主题）" width="160"/>
<br/><sub>主机 · 终端 · tmux 面板 · 远端文件 · 外观（浅色主题）</sub>
</div>

## 安装

需要 **Android 11 及以上**、**arm64-v8a** 设备。从 [Releases](https://github.com/briqt/moke/releases) 下载 APK，按系统提示允许安装。发布包使用固定签名，可覆盖升级。应用内默认检查正式版，可在设置中开启包含预览版。

mosh 需要远端安装 `mosh-server`，且 UDP 数据通路可达。经代理使用时，需 SOCKS5 服务端支持 UDP 转发；HTTP、HTTPS 与 SOCKS4 代理不能承载 mosh。SSH 跳板机只承载引导连接，不转发 mosh UDP 数据，目标仍需 UDP 直达。会话能否持续还受网络可用性与 Android 后台限制影响。

## 构建与反馈

构建条件、命令与贡献指南见 [CONTRIBUTING](CONTRIBUTING.zh-CN.md)。欢迎通过 [issue](https://github.com/briqt/moke/issues) 反馈问题、提出建议，或提交 Pull Request 参与贡献。

## 社区

[学 AI，上 Linux DO](https://linux.do/)

## 许可

产品层（`app/`）采用 **GPL-3.0-or-later**，见 [LICENSE](LICENSE) 与 [COPYRIGHT.md](COPYRIGHT.md)。内置的终端模块为 Apache-2.0，独立运行的 mosh 可执行文件为 GPLv3。组件来源、修改说明与字体许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。分发时须遵守各组件许可及对应源码提供义务。
