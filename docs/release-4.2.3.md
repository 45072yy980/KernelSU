# Diksu Ultra 4.2.3

从 4.2.2 起的 53 个提交。本版主要做了五件事：**新增应用域 UMH 激活链**、
**钩子类型改为内核直查**、**修复 Shizuku 自启与分权持久化**、**补齐运行时配置重放**，
以及**界面与性能修复**。

> **仅支持越狱（late-load）模式。**
> 管理器与内核需一起升级。

---

## 应用域 UMH 链（6.6.118）

新增 CVE-2026-143204 应用域 UMH 激活链。管理器内置引擎与 helper，完成后交给
`ksud late-load` 接管；随包 profile 只匹配
`6.6.118-android15-8-gf72a02f47f4b-abogki551678766-4k`，其它内核下该入口不可用。

该链在 6.6 上需要缩窄 BPF 过滤器，本版已适配 socket 的 `optmem_max` 限制。
SynOpt、GhostKey、GhostLock、DirtyFrag 仍是原有激活入口，是否可用取决于设备环境。

> 激活依赖内核及设备安全边界，可能导致不稳定。请只在自己拥有或获授权的设备上使用，
> 并先备份重要数据。此处不记录可复用的漏洞触发或利用步骤。

---

## 钩子类型

首页的「钩子类型」不再靠 `dmesg` 或 `/proc/kallsyms` 猜测：内核新增
`KSU_IOCTL_HOOK_TYPE`，直接按编译期配置返回
`Tracepoint Syscall Redirect` 或 `Syscall Table Patch`。旧内核没有这条命令时
仍保留原有探测路径，界面不会显示一个猜出来的答案。

---

## Shizuku 自启与配置持久化

- 开机自启改由 `JobService` 负责等待 root 并启动服务，不再在
  `BroadcastReceiver` 里长时间阻塞；越狱或软重启后管理器被 ksud 重新拉起时，
  也会立即补一次启动。
- 修复 `shizuku.json` 中缺少包名的条目会在下次启动被误删的问题；管理器里修改
  授权或 root/shell 分权时同步写盘。
- 管理器额外备份 root/shell 分权 uid，并在 Shizuku 服务启动后重新下发。

> 4.2.3 之前已经丢失的配置无法自动恢复，需要在新版本里重新设置一次；之后会保留。

---

## 运行时配置重放

- **UTS 视图 / 网络隔离**：配置会原子保存到
  `/data/adb/ksu/uts_view.json` 和 `/data/adb/ksu/netisolate.json`，
  并在开机 `post-fs-data` 和 `late-load` 后自动重新下发给内核。
- **动态管理器签名**：`late-load` 后补一次重放，不再只在正常开机时恢复。
- **SuSFS**：已保存的配置在 `late-load` 后重放（仅在检测到 SuSFS 已加载且存在
  保存配置时执行）。

---

## 界面与性能

- Miuix 美化版超级用户页：主列表拆成参数稳定的独立 composable，并 remember 住
  操作回调；搜索展开时不再重算整页应用列表，搜索栏和玻璃过渡动画保留。
- 更换应用图标为「主人」形象，修复关于页图标、自适应图标裁切与圆角暗边。
- 首页信息区新增钩子类型、模块/超级用户统计与一言横幅；一言设置挪进设置页，
  语录和出处不再截断。
- 莫奈取色改为读取首页背景图，主页卡片使用柔光玻璃；无背景图时有浅色底。
- 修复模块下载 Intent 指向未声明组件导致静默失败的问题。

---

## GhostKey 与其他

- GhostKey 改用开源实现替换预编译载荷，并收敛到 RootMaster 引擎；修复了一轮
  命中判定、状态偏移、执行时序和载荷超时清理方面的稳定性问题。
- 补齐 GhostKey 失败提示文案。
- 刷新文档站，清理过期文档和相互矛盾的说明。
- macOS 交叉构建任务改用标准 Intel runner（`macos-15-intel`），避开 `macos-latest` 的 arm64 容量排队。

---

## 兼容性

- 版本号 `versionCode 42300`，可直接覆盖 4.2.2 安装
- 管理器与内核需同时升级；内核模块请用管理器内的安装流程更新，不要手动替换 `.ko`
- UMH 链只随包提供 6.6.118 profile，其它内核版本不可用

---

## 已知问题

- `values-ja/strings.xml` 的日文翻译仍未完成，存在大量中文词条
- SynOpt 的写入阶段默认关闭，需要显式选择高风险选项；`PANIC_ON_OOPS=y` 时写错会重启

---

## 验证

- 代码对应的 CI 轻量门禁：`rustfmt + clippy`、管理器 Kotlin 编译、`ksud`、内核构建已通过
- Release：由 `v4.2.3-ultra` tag 触发的 Release workflow 构建管理器 APK、
  8 个 KMI × 2 架构 LKM、8 个 `ksud` target、3 个 `ksuinit`；资产以本 Release 附件为准
