# 第三方组件与许可证

本文件记录 DikSU 引入的每一处外部代码、其许可证与固定版本。
**上游署名一律保留原样，不做改写。**

---

## 一、本项目自身的许可结构

| 范围 | 许可 | 文件 |
|---|---|---|
| 仓库根（管理器、ksud、脚本、文档） | AGPL-3.0-or-later | [`LICENSE`](LICENSE) |
| `kernel/`（内核模块） | GPL-2.0-only | [`kernel/LICENSE`](kernel/LICENSE) |
| KernelSU 派生部分 | GPL-3.0 | [`LICENSE.GPL-3.0`](LICENSE.GPL-3.0) |

为什么根许可是 AGPL 而不是 GPL：4.2 起内置 Zygisk 引擎，引擎移植自
ReZygisk / CSOLoader，两者都是 AGPL。AGPL 要求合并作品整体按同一许可分发。

`kernel/` 不能改：Linux 内核模块必须 GPL 兼容，GPL-2.0-only 是 KernelSU
上游的选择，改了会失去与内核的许可兼容性。

---

## 二、基线项目

### KernelSU

- 仓库：<https://github.com/tiann/KernelSU>
- 作者：tiann 及 KernelSU 贡献者
- 许可证：GPL-3.0
- 用途：本项目的基础代码

### DikSU（直接基线）

- 仓库：<https://github.com/wuhudiao/DikSU>
- 作者：wuhudiao（QQ 2847738211）
- 用途：本分支的全部代码以其为基线；WebUI、随机包名、keyMint、三档 UI、美化界面均来自原作者

---

## 三、Zygisk 引擎（4.2 新增）

引擎是**随 APK 分发**的原生二进制，不是内核模块。其许可证文本会一并打进
`/data/adb/ksu/bin/diksu-zygisk-versions/<sha256>/` 目录。

### ReZygisk

- 仓库：<https://github.com/PerformanC/ReZygisk>
- 固定 commit：`5b0a02bd92b42382c1ffb42b555df54968c802dd`
- 版权：Copyright (C) 2026 The PerformanC Organization
- 许可证：**AGPL-3.0-or-later**（仓库 `LICENSE` 文件是 GPLv3 全文，`NOTICE` 声明 AGPL-3.0-or-later —— 两份原文都保留，不合并、不改写）
- 移植范围：`loader/`、`zygiskd/`、`common.mk`

> ⚠️ 上游这两份文件本身不一致（LICENSE 写 GPLv3、NOTICE 写 AGPL）。我们不
> 「修正」它，两份都按原文保留，并按更严格的 AGPL 处理整体。

### CSOLoader

- 仓库：<https://github.com/ThePedroo/CSOLoader>
- 固定 commit：`3762c529854666df067c29d0102e6baf5b5af2ab`
- 作者：ThePedroo
- 许可证：AGPLv3
- 移植范围：vendor 在 `loader/src/external/csoloader`

### PLTI

- 仓库：<https://github.com/PerformanC/PLTI>
- 固定 commit：`3e7cc55d321e905df92ecba5fffc457b290468b0`
- 版权：Copyright (c) 2026 The PerformanC Organization
- 许可证：BSD-3-Clause
- 移植范围：vendor 在 `loader/src/external/plti`

### FinaSU（移植蓝本）

- 仓库：<https://github.com/LyraVoid/FinaSU>
- 用途：**只作为移植蓝本参考**，提供内置引擎与 ksud 的集成方式（`userspace/folkzygisk`、`userspace/ksud/src/zygisk.rs`）
- 我们不复制 FinaSU 的商标、包名或应用身份；只借鉴其集成结构，并按本项目重写

### 外部 provider 识别名单的来源

`zygisk.rs` 里的 provider 模块 ID 名单来自各上游的 `module.prop`：

| ID | 项目 |
|---|---|
| `zygisksu` | Zygisk Next / NeoZygisk / NyaZygisk |
| `rezygisk` | ReZygisk（BreZygisk 也用此 ID，另有旧 ID `brezygisk`） |
| `onyxzygisk` | OnyxZygisk |
| `yukizygisk` | YukiZygisk |
| `shirokozygisk` | ShirokoZygisk |

识别仅用于**让位判断**，不导入任何这些项目的代码。

---

## 四、提权链来源

| 提权链 | 来源 | 许可 |
|---|---|---|
| GhostLock（CVE-2026-43499） | <https://github.com/45072yy980/ghostlock-app> | 上游未声明 |
| DirtyFrag（CVE-2026-43284） | <https://github.com/mitschud/DirtyFrag>（上游 <https://github.com/diabl0w/DFRoot>） | 上游未声明 |
| GhostKey（CVE-2026-98260） | 移植自月虹 | 上游未声明 |
| SynOpt（CVE-2026-98432） | 本项目自有 | AGPL-3.0-or-later |

> 上游未声明许可证的，此处仅作来源标注，不主张任何权利。

---

## 五、其他

| 组件 | 来源 | 许可 |
|---|---|---|
| Kernel-Assisted Superuser | <https://git.zx2c4.com/kernel-assisted-superuser/about/> | — |
| Magisk | <https://github.com/topjohnwu/Magisk> | GPL-3.0 |
| genuine | <https://github.com/brevent/genuine/> | — |
| Diamorphine | <https://github.com/m0nad/Diamorphine> | — |
| Shizuku（内置） | <https://github.com/RikkaApps/Shizuku> | Apache-2.0 |
| SUSFS | <https://gitlab.com/simonpunk/susfs4ksu> | GPL-2.0 |

---

## 六、修改记录

引擎相对上游的改动（移植时逐条记录）：

- 路径常量集中在 `include/diksu_zygisk_paths.h`，运行时状态移到 `/data/adb/ksu/.zygisk`
- `ksu_manager_pkgs[]` 改为本项目的包名 `me.diksu.ultra`
- 去掉 module.prop 改写逻辑（内置引擎不装模块）
- 监控进程原子发布 mode-0600 的 `state.json`
- 开机守卫：连续 3 次失败后 latch，不再自动重试

> 二进制发布时必须同时提供对应的修改后源码、vendored 依赖与构建说明
> （AGPL 要求）。源码即本仓库，构建步骤见 `.github/workflows/`。
