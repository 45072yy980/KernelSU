# Diksu Ultra 4.2.2

从 4.2.0 起的 181 个提交。本版主要做了四件事：**四条提权链全部落地**、
**内置环境检测**、**应用内语言切换与语言包**、**跟进上游 47 个提交**，
另外修了两个实际使用中会卡住人的问题。

> **仅支持越狱（late-load）模式。**
> 管理器与内核需一起升级。

---

## 提权链

4.2.0 时弹窗里只有名字，这一版四条链真正能跑了。

### SynOpt（CVE-2026-98432，自有实现）

`ireq_opt` 的 use-after-free，也是唯一一条**不需要先有 root** 的链。

应用进程没有 `CAP_NET_RAW`，raw socket 走不通，所以借 `VpnService` 的 tun
把伪造的入站 SYN 投进内核；tun fd 由 native fork 后 `dup2` 到 3 交给载荷
（`ProcessBuilder` 只能继承 0/1/2）。

四个阶段 probe / race / leak / root。这台机器 `PANIC_ON_OOPS=y`，写原语
在没有实机验证前不启用，ROOT 阶段直接报不支持 —— 宁可不做，不要猜。

竞态这块踩过的坑都记在代码里：喷淋要后台持续占位（命中后才喷就晚了）；
回读只发 ACK 不发 RST（RST 会走 `inet_sock_destruct` 再 kfree 一次，
`PANIC_ON_OOPS=y` 上就是 double free 重启）；喷淋对象在 `kmalloc-96`
而不是 64。

性能从 6 分钟压到 25 秒：喷淋改原地复用 socket、线程钉到独立核、
并行批处理。

### GhostKey（CVE-2026-98260，移植自月虹）

逆向月虹提权助手 v1.6.8。载荷 `libcve98260.so`，profile 是 312 字节的
C982 blob（4 字节大端长度 + 308 字节主体）。

流程：`calibrate-a` → `calibrate-b` → `exploit` → rootd socket 判活 →
`su` 复检 uid=0 →（可选）KernelSU 接管。

**接管必须用 DikSU 自带的 `libksud.so`** —— 用月虹包里那个官方 ksud
会接管成官方 KernelSU，管理器就不是 DikSU 了。代码里用
`Natives.isManager` 判断，`foreignKsu` 时自动提权不计成功，并在进度页
提示重启。

两个性能优化：载荷改从 `nativeLibraryDir` 原地执行（不再每次部署），
shell 往返从两次合成一次。

### GhostLock（CVE-2026-43499）与 DirtyFrag（CVE-2026-43284）

走 `KernelProfileRunner` 统一驱动：`--load-prebuilt-profile`、`setsid`
脱离、用 `su` 与 `/proc/modules` 判活（不等退出码 —— 加载调用可能
不返回）。

### 统一的引擎层

`ExploitEngine` 按链给状态（缺料直接说缺什么），`AutoEscalation`
注册全部四条，进自动顺序与选择列表。

---

## 环境检测

设置 → 其他功能 → 环境检测。

回答的不是「root 能看到什么」（当然全都能看到），而是**「检测方能看到
什么」**。探针 fork 子进程后 `setgroups` → `setgid` → `setuid` 降到普通
应用 UID，回读确认降权生效，再尝试切到 `untrusted_app` 域；结果经管道
回传，子进程 stdout 指向 `/dev/null`。

九项只读探针：su 二进制、`/data/adb` 可列、`/data/adb/ksu` 可见、模块
overlay 挂载、ksud 进程、zygisk 进程、SELinux enforce、`ro.debuggable`、
Magisk 残留路径。

**三态是硬约定**：`exposed=true`（确实看到）/ `false`（确实看不到）/
`null`（未验证）。界面写「已暴露 / 干净 / 未验证」，颜色只是辅助。

有个容易写错的点：`JSONObject.isNull("exposed")` 必须放在 `optBoolean`
之前，否则 JSON null 会被读成 `false` —— 那就把「未验证」说成「干净」了。

---

## 语言与本地化

### 应用内语言切换

不再只能跟随系统。设置 → 其他功能 → 语言，可选 48 个内置语种，或导入
自己的语言包。

实现是在 `attachBaseContext` 换一份 Configuration，再用
`OverlayResources` 盖住语言包词条 —— 这样全项目 1400 余处
`stringResource` 与 113 处 `getString` 都不用改，Toast 与非 Compose
代码也一并生效。

格式化占位符不匹配时退回内置文案，不让界面因翻译写错而崩。

### 语言包导入导出

JSON 格式，512KB 上限、坏文件跳过、重名不覆盖，持久化到
`filesDir/language-packs`。导出的包带条目数与未翻译清单。

### 界面文案全部纳入管控

之前有一批硬编码中文，现在全部进 `strings.xml`。英文基准文件里写中文
导致「英文界面泄漏中文」的根因也修了。

---

## 其他功能

- **动态管理器签名** —— 换密钥重签管理器后仍能被内核认出来。CLI 与界面都补齐，同时回报「配置里登记的」与「内核里实际生效的」，外加 `in_sync`
- **恢复前自动备份** —— 点「恢复」时先打一份 `.pre-restore` 快照，成功才开始解包；打不出来直接中止，当前数据一字未动
- **安全模式拒绝装模块** —— 显式「强制安装」仍放行
- **用户态启动代际** —— `(boot_id, generation)` 区分同一内核启动里的多轮用户态。软重启后 `boot_id` 不变但 zygote/system_server 全换了一轮，只看 `boot_id` 会让「本轮已做过」的保护失效
- **危险步骤守卫** —— 加载内嵌 LKM 这类可能卡死内核的步骤做持久化记录
- **Shizuku 授权修复** —— 配置以文件为准、一键重置授权、`getApplications` 写扫描诊断、列表为空时显示 server 返回的真实错误
- **顶栏避挖孔** —— 标题改左对齐

---

## 上游跟进

[tiann/KernelSU](https://github.com/tiann/KernelSU) `730f6446..419f6772`，47 个提交。

**内核**：selinux hide 单次解析、`inode_setxattr` LSM hook、符号改走
kallsyms（`cap_capable` 等部分 GKI 不导出）、精确符号查找命中即停、
arm64 7.3+ syscall 首参读 `orig_x0`、x64 preinit runner 页对齐、
android17-6.18 命名空间、logd 读 root 进程属性、fsnotify 释放修复、
manager appid 原子读写。

**ksud**：profile 名称路径穿越校验、`prop-rs-android` 换 rev、`zip` 8→9。

**管理器**：KsuCli 统一 shellQuote、外链失败提示、原生 markdown 渲染
（替代 WebView）、SVG 渲染器（替代 AndroidSVG）、Miuix 迁到 HyperOS 4
glass 风格、Material3 文本框迁移。

**「miuix(美化版)」界面不受上游影响，本版未改动。**

---

## 重要修复

### 内核未激活时底栏整体消失

未激活状态下从「miuix(美化版)」切到「miuix(原版)」后切不回去 ——
底部导航整条消失，进不去设置页。

根因是 `BottomBarMiuix` 里残留了 3.x 的 `if (!Natives.isFullFeatured()) return`。
4.1 引入的 NavGate 本来就是解决这个（入口常驻、不可用时置灰），
两套机制打架导致门禁没机会生效。

现在底栏常驻，首页与设置任何时候都能点；超级用户与模块未激活时置灰，
点进去说明原因并提供恢复入口。

### UID/GID 输入框清空会写 0

应用配置里把 UID 输入框清空（或只打到半个数），旧实现
`it.toIntOrNull() ?: 0` 会立刻把 UID 写成 0。改为只有解析成功才提交，
空输入标红提示「留空会沿用上一个值」。

### 其他

`v3` 签名块不再让整个 APK 校验失败；缓存版本升级不再整份删除；
同一开机只注入一次、成功后停掉 rootd（修「激活后随机重启」）；
崩溃循环保护（panic 重启后不再无限重试自动提权）；Shizuku 在
Android 17 上的两条兼容路径（权限 AIDL + 已安装应用列表）。

---

## 兼容性

- 版本号 `versionCode 42200`，可直接覆盖 4.2.0 安装
- 上游改了 `KSU_GET_INFO_FLAG_*` 与几个 supercall 结构，**管理器与内核需同时升级**
- 内核模块请用管理器内的「安装」流程更新，不要手动替换 `.ko`

## 已知问题

- `values-ja/strings.xml` 仍有 139 条内容为中文（日文翻译未完成）
- 上游的 `UpdateCheck`（Skip/Background/Await/Force 四档刷新语义）本版只做了编译兼容，整套机制未跟进
- SynOpt 的 ROOT 阶段在这台机器上未启用（`PANIC_ON_OOPS=y`，写原语未验证）

## 验证

- CI：rustfmt + clippy、clang-format、shellcheck、ksud (aarch64/x86_64)、kernel (android15-6.6)、manager (kotlin compile) 全通过
- Release：8 个 KMI × 2 架构 LKM、8 个 ksud target、3 个 ksuinit、管理器 APK 全部产出
