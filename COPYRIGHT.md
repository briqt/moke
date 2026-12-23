# Copyright and licenses · 版权与许可说明

**English** · [中文](#中文)

Unless noted below, the code and documentation in this repository, including `app/`, `core/`, `netbridge/`, `webviewer/` and `scripts/`, are copyright briqt and contributors and released under the **GNU General Public License, version 3 or later** (GPL-3.0-or-later). The full text is in [LICENSE](LICENSE).

```
Copyright (C) 2026 briqt and contributors

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.
```

Contributors keep the copyright in their contributions, which are licensed under the terms that applied when they were submitted. See [CONTRIBUTING](CONTRIBUTING.md#license) for the terms of new contributions.

These parts keep their own licenses:

| Path | License |
|---|---|
| `terminal-view/` | Apache-2.0, adapted from [termux/termux-app](https://github.com/termux/termux-app); see [LICENSE-APACHE-2.0.txt](LICENSE-APACHE-2.0.txt) |
| `app/src/main/res/font/` | The license of each font |
| `app/src/main/assets/viewer/viewer.js` | Built from `webviewer/`, and includes libraries under MIT and Apache-2.0 |
| `core/crates/moke-vt/src/engine/symbols.rs` | Unicode-3.0, generated from Unicode data |
| `scripts/vt/*.patch` | Patches to libghostty-vt; the upstream code in them remains under MIT |
| `gradlew`, `gradlew.bat`, `gradle/wrapper/` | Apache-2.0, from Gradle |

[THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md) covers the third-party components in the APK.

## 中文

除下文注明的部分外，本仓库的代码与文档（包括 `app/`、`core/`、`netbridge/`、`webviewer/` 与 `scripts/`）版权归 briqt 及贡献者所有，以 **GNU General Public License v3.0 或更高版本**（GPL-3.0-or-later）发布。完整许可文本见 [LICENSE](LICENSE)，许可声明见上文英文部分。

贡献者保留其贡献的版权，贡献按提交时适用的条款授权。新贡献的条款见 [CONTRIBUTING](CONTRIBUTING.zh-CN.md#许可)。

以下部分保留各自的许可：

| 路径 | 许可 |
|---|---|
| `terminal-view/` | Apache-2.0，改自 [termux/termux-app](https://github.com/termux/termux-app)，见 [LICENSE-APACHE-2.0.txt](LICENSE-APACHE-2.0.txt) |
| `app/src/main/res/font/` | 各字体自身的许可 |
| `app/src/main/assets/viewer/viewer.js` | 由 `webviewer/` 构建，包含采用 MIT 与 Apache-2.0 的库 |
| `core/crates/moke-vt/src/engine/symbols.rs` | Unicode-3.0，由 Unicode 数据生成 |
| `scripts/vt/*.patch` | libghostty-vt 的补丁，其中的上游代码仍为 MIT |
| `gradlew`、`gradlew.bat`、`gradle/wrapper/` | Apache-2.0，来自 Gradle |

APK 中的第三方组件见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.zh-CN.md)。
