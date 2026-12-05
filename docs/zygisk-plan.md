# 内置 Zygisk 移植方案（基于 FinaSU / FolkZygisk）

> 状态：**方案定稿，尚未开始实现**
> 决策日期：2026-12-05
> 用户决策：**A + Y** —— DikSU 整体改 AGPL-3.0；引擎在我们的 CI 里自行构建

---

## 一、为什么选 FinaSU 而不是 YukiZygisk

| 对比项 | YukiZygisk | FinaSU / FolkZygisk |
|---|---|---|
| 实现层级 | 自带**内核模块**（独立 LKM） | **纯用户态**（ptrace 注入） |
| 与 DikSU 的关系 | 另一个 LKM，与我们的 ko 共存会冲突 | 不需要内核模块，零冲突 |
| 适配成本 | 要改内核 hook 点 | 只改用户态 + assets |

关键结论：**FinaSU 不碰内核**，对我们这种已经在跑自家 LKM 的项目友好得多。

---

## 二、许可证决策（已定）

FolkZygisk 是 ReZygisk 的适配版：

- ReZygisk：`PerformanC/ReZygisk` commit `5b0a02bd92b42382c1ffb42b555df54968c802dd`
  - LICENSE 文件是 GPLv3，NOTICE 声明 **AGPL-3.0-or-later**（FinaSU 两者都保留原文）
- CSOLoader：`ThePedroo/CSOLoader` commit `3762c529854666df067c29d0102e6baf5b5af2ab` —— **AGPLv3**
- PLTI：`PerformanC/PLTI` commit `3e7cc55d321e905df92ecba5fffc457b290468b0` —— BSD-3-Clause

**决定：DikSU 整体改为 AGPL-3.0-or-later。**

要做的：

1. 根目录 `LICENSE` 换成 AGPL-3.0 全文
2. `kernel/` 保持 GPL-2.0-only（内核模块必须 GPL 兼容）
3. README 里说明双许可结构
4. 保留所有上游 NOTICE，**不得**把原作者署名改成 DikSU
5. 引擎目录自带完整许可证副本（见 `zygisk_assets.rs` 的 `FILES`）

> ⚠️ AGPL 比 GPL 多一条：**网络服务也算分发**。如果将来 DikSU 有联网组件
> （比如模块仓库代理），源码必须可获取。

---

## 三、FinaSU 的架构（逆向结论）

### 3.1 引擎是预编译二进制，不是源码构建

`userspace/ksud/src/zygisk_assets.rs` 里 `FILES` 是 12 个固定文件：

```
bin/zygisk-ptrace64      bin/zygiskd64      lib64/libzygisk.so
bin/zygisk-ptrace32      bin/zygiskd32      lib/libzygisk.so
LICENSE  NOTICE  UPSTREAM.md  AGPL-3.0.txt
licenses/CSOLoader/LICENSE  licenses/PLTI/LICENSE
```

ksud 只负责把它们从 assets 安装到
`/data/adb/ksu/bin/folkzygisk-versions/<sha256>/`，再用符号链接
`/data/adb/ksu/bin/folkzygisk` 指向当前版本。

**引擎的编译不在 ksud 里**，FinaSU 是预先编好后塞进 assets 的。

### 3.2 引擎的命令行契约（移植时必须对齐）

```
zygisk-ptrace64 monitor           # 常驻监控，等 zygote 出现后注入
zygisk-ptrace64 trace <pid> [--restart] [--tango]
zygisk-ptrace64 ctl <start|stop|exit>    # 控制已运行的监控
zygisk-ptrace64 info              # 打印 root 实现与模块数
zygisk-ptrace64 version
```

ksud 侧只用到三个：`monitor`、`ctl exit`（停止监控）、`info`（取状态）。

### 3.3 与 root 方案的接口（关键：我们完全兼容）

`zygiskd/src/root_impl/kernelsu.c` 用的是：

```c
#define KSU_INSTALL_MAGIC1 0xDEADBEEF
#define KSU_INSTALL_MAGIC2 0xCAFEBABE
SYS_reboot(KSU_INSTALL_MAGIC1, KSU_INSTALL_MAGIC2, 0, &ksu_fd);

CMD_GET_VERSION        2
CMD_UID_GRANTED_ROOT   12
CMD_UID_SHOULD_UMOUNT  13
CMD_GET_MANAGER_UID    16
CMD_HOOK_MODE          0xC0DEAD1A
```

**这些 cmd 号与 DikSU 的 `uapi/supercall.h` 逐个对得上。**

要改的只有一处：`ksu_manager_pkgs[]` 里的包名
（FinaSU 写的是 `me.yuki.fina` 之类），改成 `me.diksu.ultra`。

### 3.4 ksud 侧的职责（`zygisk.rs`，61890 字节）

这是**我们可以直接借鉴的部分**，不依赖引擎二进制：

| 机制 | 作用 |
|---|---|
| `BootGuard` | 开机守卫：失败 3 次后 latch，不再自动重试，避免开机循环 |
| `StartupIssue` | 八种启动失败原因（engine_missing / monitor_start_failed / readiness_timeout / injection_unconfirmed …） |
| provider 选择 | 外部 provider 存在时内置引擎**让位**，不抢；外部移走后下一轮开机自动恢复 |
| `clear_stale_runtime` | 清理上一轮残留的 socket/lock/status，但**不删被监控占用的 lock inode** |
| 状态上报 | 单 JSON 对象，`injection_state` 有 failed/pending/injected 等 |

> 这套状态机与本项目已有的 `mount_guard` + `startup_epoch` 思路一致，
> **可以直接用我们的 `startup_epoch::current_or_create()` 做代际键**，
> FinaSU 也是这么做的（它引用了 `crate::startup_epoch`）。

---

## 四、移植计划（分四步，每步可独立验证）

### 第 0 步：许可证（先做，避免后面返工）

- [ ] 根 `LICENSE` → AGPL-3.0 全文
- [ ] README（中英）加许可证说明
- [ ] `kernel/` 目录加 GPL-2.0 说明文件
- [ ] 记录上游来源到 `THIRD_PARTY.md`

### 第 1 步：引擎构建（CI）

这是**最大的未知数**，先验证能编出来再往下走。

需要：

1. 把 ReZygisk（`5b0a02bd`）+ CSOLoader + PLTI 拉到 `.github/workflows/` 里
   作为 submodule 或构建时 clone
2. 用 NDK 编译出 `zygisk-ptrace64`、`zygiskd64`、`libzygisk.so`
3. 产物塞进 `manager/app/src/main/assets/zygisk/`（或直接用 jniLibs）

风险点：

- CI 时间会显著增加（NDK + 三个子项目）
- `libzygisk.so` 的 AGPL 声明必须随二进制分发
- **我们的 LKM 在 CI 构建但从不发给用户**，而引擎**必须**随 APK 发出去 ——
  两者性质不同，别混淆

### 第 2 步：ksud 集成层（可先于引擎完成）

照 `zygisk.rs` 的结构写，但：

- 路径改成 `/data/adb/ksu/bin/diksu-zygisk`
- 代际键复用我们已有的 `startup_epoch`
- 守卫记录复用 `mount_guard` 的思路（Stage 加一个 `Zygisk`）
- 状态输出走 `jsoncmd`（我们已有这个纪律）

**这一步不需要引擎二进制**，可以用假引擎（打印合法 JSON 的 shell 脚本）验证状态机。

### 第 3 步：管理器界面

参考 FinaSU 的 `FolkZygiskPanelScreen`，但按我们的 Miuix 风格：

- 引擎版本与状态（injected / pending / failed + 具体原因）
- provider 冲突提示（检测到外部 zygisk 实现时说明「已让位」）
- 引导开关（下一步才生效，不要假装立即生效）
- 失败计数与「已停止自动重试」的恢复入口

---

## 五、必须避开的坑（来自本项目的既有教训）

1. **JSON null 必须判 `isNull` 再取值**
   `org.json` 的 `optString` 把 JSON null 转成字符串 `"null"`。
   这个坑在 envcheck 的 `exposed`、dynamic_manager 的 `kernel_error` 上
   各踩过一遍。**任何可能为 null 的字段都要先 `isNull`。**

2. **旗标/状态不要只比数量**
   dynamic_manager 的 `in_sync` 原来只比条数，换一条签名会误报「已生效」。
   同理，zygisk 的模块列表比对要逐条比内容。

3. **开机守卫要有上限**
   失败 3 次 latch（FinaSU 的 `FAILURE_LIMIT = 3`），并给用户手动恢复入口。
   这与我们给 GhostKey 做的崩溃循环保护是同一个思路。

4. **不要假装成功**
   注入状态未确认时显示「未确认」，不要显示「已启用」。
   本项目反复强调的一条：宁可说未验证，也不要给假状态。

5. **清理残留时不能删活着的 lock**
   `clear_stale_runtime` 的核心：保留 lock inode，删之前先确认没人持有。

---

## 六、当前进度

| 步骤 | 状态 | 说明 |
|---|---|---|
| 方案定稿 | ✅ | 本文档 |
| 许可证 | ✅ | `a72b05352` —— 根 AGPL-3.0、`LICENSE.GPL-3.0`、`kernel/LICENSE.md`、`THIRD_PARTY.md` |
| 引擎源码入库 | ✅ | `5fce37180` —— vendor 到 `userspace/diksu-zygisk`，91 个文件，上游许可原样 |
| ksud 集成层 | ✅ | `5fce37180` + `fc05a2ee1` —— `zygisk.rs` / `zygisk_assets.rs`，27 个单测 |
| 引擎 CI 构建 | ✅ | `2763f2f9d` —— Build Manager #335 全绿；64/32 位两套 ABI 都编出来了 |
| 管理器界面 | ✅ | `35d88de4b` + `5247d6d0e` —— `ZygiskScreen` / `ZygiskRepository`，CI #139 全绿，Build Manager #336 出包 |

### 管理器界面（2026-12-06）

界面的核心约束：**不把「已启用」说成「已生效」**。

| 显示项 | 数据来源 | 注意 |
|---|---|---|
| 开关 | `enabled` | 说的是**下次开机**；summary 明写「重启后生效」 |
| 本次开机 | `injection_state` | 说的是**本次开机实际**；五档分开说 |
| 外部实现优先 | `external_providers` | 非空时**不显示注入状态**（不是失败，是没轮到它） |
| 启动保护 | `startup_blocked` | latch 时给「恢复」与「只清除失败计数」两个出路 |
| 引擎 | `engine.*` | 缺失/过期时给「安装/更新」，并解释 `can_install=false` 的原因 |
| 模块列表 | `modules` | 只统计「装了 zygisk 库且未禁用」，并注明不等于注入成功 |

`injection_state` 五档的文案（**`unverified` 绝不显示成已启用**）：

- `injected` → 绿色「已注入：zygote 已确认接管」
- `partial` → 红色「部分注入：只有一部分 ABI 成功」
- `starting` → 「进行中：监控已就绪，还在等 zygote 确认」
- `failed` → 红色「失败」+ 具体 reason
- `unverified` → 红色「未验证：读不到可信的注入状态」+ 明确写「这不代表成功」

每个受支持的 ABI 单独列一行 —— 只看总数会漏掉「只有一个成功」的情况。

### 引擎构建已验证（2026-12-06）

Build Manager #335（run `47542439129`，`abi=arm64-v8a`）全绿，产物
`DiksuUltra_4.2.0-2763f2f9d_42112-release.apk` 里确认：

- `libksud.so` 内嵌 12 个引擎资产路径全部存在（`diksu-zygisk/` 前缀）
- CI 的完整性校验步骤逐文件 `test -s` 通过，许可证非空且署名未被改写
- `install-engine` / `reset-failures` / `startup_protection` /
  `injection_state` / `unverified` 等 CLI 与状态字符串都在二进制里
- 引擎目录名 `diksu-zygisk-versions`、管理器包名 `me.diksu.ultra` 也在

构建期踩到的两个坑（都已修）：

1. **`-Wconversion -Werror`**：把 `enum kernelsu_variants` 传进 `uint8_t`
   形参是硬错误。改成直接收 enum，内部转 `int` 再钳位。
2. **上游测试硬编码 `/tmp/opencode`**：改成 `tempfile.gettempdir()`。

> 引擎构建约 1 分钟，不构成 CI 时间压力。

### 已落地的实现要点

**引擎**（`userspace/diksu-zygisk/`）：

- 从 FinaSU 的 `folkzygisk` vendor 而来，那本身是 ReZygisk 的适配版
- 改名：`diksu_zygisk_paths.h`、`DIKSU_ZYGISK_*` 宏、
  引擎目录 `/data/adb/ksu/bin/diksu-zygisk`
- `ksu_manager_pkgs[]` 缩成 `me.diksu.ultra` 一条，并加了索引钳位 ——
  原来的表按 `variant`（KOfficial/KNext）索引，缩表之后 KNext 会越界
- `package.py` 输出到 `assets/diksu-zygisk/`，12 个文件与
  `zygisk_assets::FILES` 一一对应

**ksud 集成层**：

- `BootGuard`：连续 3 次失败 latch；`(boot_id, generation)` 定位一轮用户态
- `StartupIssueCode`：八种启动失败原因，管理器可按码给具体建议
- 让位：检测到外部 provider 时**在碰守卫之前**返回，让位不算一次尝试
- `clear_stale_runtime`：先抢 `monitor.lock` 再删，抢不到说明有活监控
- 进程身份校验：pid + start_ticks，僵尸（Z/X/x）不算活的

**四条不变量**（改动这个模块时必须守住）：

1. `injection_state` 为 `unverified` 时绝不报成功
2. 让位不消耗开机尝试次数
3. 引擎运行时拒绝换版本（守护进程已 mmap 旧文件）
4. 清理残留不能删活着的 `monitor.lock`

### 一个教训（关于验证方式）

第一版把启动/监控那批函数整段挂在 `#[cfg(target_os = "android")]` 下，
结果本地 `cargo test` 编译不到它们，一个 `&Path`/`PathBuf` 的错
要等 CI 跑十分钟才暴露。

修法是引入 `platform` shim（Android 与桌面各一份），业务逻辑统一走
shim，函数门控放宽到 `any(android, test)`。这样整个模块在桌面上就参与
编译，纯逻辑也真的能测。**后续新增 Android 专属逻辑时照此办理**，
不要把 `cfg(target_os = "android")` 直接写在业务函数上。

---

## 七、参考坐标

- FinaSU：<https://github.com/LyraVoid/FinaSU>（master，2026-12-03 pushed）
- 引擎来源：<https://github.com/PerformanC/ReZygisk>（commit `5b0a02bd`）
- 我们的同源接口：`kernel/include/uapi/supercall.h`
- 我们的启动代际：`userspace/ksud/src/startup_epoch.rs`
- 我们的守卫：`userspace/ksud/src/mount_guard.rs`
- 我们的 JSON 纪律：`userspace/ksud/src/jsoncmd.rs`
