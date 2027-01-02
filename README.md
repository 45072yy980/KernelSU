# Diksu Ultra

Diksu Ultra 是基于 KernelSU 的 Android 内核 root 项目，主要面向无法或不希望解锁 Bootloader 的设备。它在系统启动后尝试加载内核模块；是否可用取决于设备、内核和安全补丁状态。

> **重要：** 当前发布版本仅支持越狱（late-load）模式，不会把内核模块永久写入 boot。每次完整重启后都需要重新激活。漏洞链和第三方模块都可能导致系统不稳定；请先阅读风险说明并备份重要数据。

- **当前发布：** [`v4.2.3-ultra`](https://github.com/45072yy980/KernelSU/releases/tag/v4.2.3-ultra)
- **完整发布说明：** [`docs/release-4.2.3.md`](docs/release-4.2.3.md)
- **4.2.5 开发进度（未发布）：** [`docs/development-4.2.5.md`](docs/development-4.2.5.md)
- **用户指南：** [Diksu Ultra 文档站](https://45072yy980.github.io/KernelSU/)
- **开发与维护：** [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md)
- **文档索引：** [`docs/INDEX.md`](docs/INDEX.md)
- **安全问题：** [`SECURITY.md`](SECURITY.md)

## 能力概览

- 当前开发分支按设备兼容性筛选 GhostKey、GhostLock、DirtyFrag 和 UMH；UMH 仅随包提供 6.6.118 专用 profile，其它设备不可用。SynOpt 保留在 4.2.3 发布基线，已从 4.2.5 开发分支移除。
- 基于 KernelSU 的超级用户授权、Magisk 模块格式支持及模块管理。
- UTS 视图、网络隔离、SUSFS 配置和 Shizuku 管理。
- 管理器内置 WebUI、诊断、备份与恢复。
- 模块安装前进行分区写入静态扫描，按绿 / 黄 / 红三级处理；静态扫描不能保证识别所有恶意或动态行为。

管理器、内核模块和 `ksud` 是相互配套的组件。升级时应使用同一发布版本的组件，不要混装不同版本。

## 安装和使用

1. 从 [GitHub Releases](https://github.com/45072yy980/KernelSU/releases) 下载对应设备架构的管理器 APK。
2. 查阅文档站的[安装指南](https://45072yy980.github.io/KernelSU/guide/install)，确认设备及版本条件。
3. 激活成功后再配置授权或安装模块。仅安装管理器 APK 不会获得 root。
4. 完整重启后，按需重新激活；升级管理器和内核组件时使用同一版本。

不要把未知来源的模块视为安全。分区保护是静态分析，不是沙箱，也不能替代备份。

## 版本号

版本号由 Git 标签及标签后的 first-parent 提交数计算，管理器与内核各自执行构建期一致性校验：

```text
versionCode = major * 10000 + minor * 1000 + patch * 100 + tag 后的提交数
```

当前发布标签 `v4.2.3-ultra` 对应 `versionCode 42300`。详见[发布说明](docs/release-4.2.3.md)。

## 开发

仓库主要组件：

- `manager/`：Android 管理器
- `kernel/`：内核模块
- `userspace/ksud/`：用户态工具和服务
- `website/docs/`：VitePress 用户文档
- `docs/`：维护规范和发布说明

本地检查和 CI 入口见 [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md) 与 `.github/workflows/`。构建过程可能需要 Android SDK、NDK、Rust 工具链、内核构建环境及相应交叉编译器。

## 来源与许可证

本项目基于 [KernelSU](https://github.com/tiann/KernelSU)，并包含来自 [DikSU](https://github.com/wuhudiao/DikSU) 及其他上游项目的工作。各组件按其适用许可证发布；仓库主要许可证为 GPL-3.0，具体来源和声明以各目录中的许可证文件为准。

感谢 KernelSU、DikSU、GhostLock、DirtyFrag、Aster 及相关贡献者和维护者。
