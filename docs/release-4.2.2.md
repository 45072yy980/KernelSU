# Diksu Ultra 4.2.2

从 4.2.0 起的 181 个提交。本版主要做了四件事：**四条提权链全部落地**、
**内置环境检测**、**应用内语言切换与语言包**、**跟进上游 47 个提交**，
另外修了两个实际使用中会卡住人的问题。

> **仅支持越狱（late-load）模式。**
> 管理器与内核需一起升级。

---

## 激活路径

本版管理器将 SynOpt、GhostKey、GhostLock 和 DirtyFrag 纳入统一的路径选择与状态报告。设备是否适用取决于内核、系统补丁和设备环境；界面会报告当前路径是否可用。项目不保证所有设备都能激活。

激活依赖内核及设备安全边界，可能导致不稳定。请只在自己拥有或获授权的设备上使用，并先备份重要数据。此处不记录可复用的漏洞触发或利用步骤；维护者应以代码审查和受控测试环境验证实现。

---

## 环境检测

设置 → 其他功能 → 环境检测。

对若干常见系统状态执行只读检查，帮助用户了解当前设备环境。结果分为「已暴露 / 未发现 / 未验证」三态；「未验证」不等同于「未发现」。

检查结果仅供诊断，不代表安全认证，也不能保证设备状态对所有应用或检测方式都不可见。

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
- **顶栏外观统一** —— 二级页面回归 miuix 标准顶栏；未激活时导航入口常驻并说明原因。挖孔遮挡改由状态栏显示策略与各页安全区处理，不再靠自绘大标题规避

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

### 重启菜单缺少背景

点重启按钮后菜单是透明文字直接贴在页面上，没有 miuix 的柔光玻璃。
`LocalPageBackdrop` 此前只通过 CompositionLocal 提供，没有挂到
`Modifier.layerBackdrop()`，玻璃层采集不到页面画面。现已按标准结构接入，
菜单背景恢复正常。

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
- SynOpt 的 ROOT 阶段未启用（`PANIC_ON_OOPS=y`，写原语未验证）

## 模块更新检查

本版已将上游的 `UpdateCheck` 四档语义完整跟进（Skip / Background / Await / Force），
替代原先单一的布尔开关：

- **Skip**：不查更新（模块仓库页只要列表）
- **Background**：列表出来后另起协程检查，不阻塞界面
- **Await**：等检查完成再返回（首次进入、需要刷新时）
- **Force**：忽略去重缓存强制检查

原有的缓存、去重、超时保护保留；被取消的刷新不再误清当前加载状态。

## 验证

- CI：rustfmt + clippy、clang-format、shellcheck、ksud (aarch64/x86_64)、kernel (android15-6.6)、manager (kotlin compile) 全通过
- Release：8 个 KMI × 2 架构 LKM、8 个 ksud target、3 个 ksuinit、管理器 APK 全部产出
