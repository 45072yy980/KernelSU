# 内核模块的许可证

本目录（`kernel/`）下的全部代码为 **GPL-2.0-only**，全文见 [`LICENSE`](LICENSE)。

## 为什么不能改

Linux 内核模块必须与内核本身 GPL 兼容。本项目通过 late-load / 越狱模式
把内核模块挂进内核，走的是内核的 `MODULE_LICENSE` 声明检查；改成
GPL-3.0 或 AGPL 会让模块无法加载（内核只把 `GPL` / `GPL v2` 视为
GPL 兼容，且 GPL-2.0-only 与 GPL-3.0 不兼容）。

## 与仓库根许可的关系

仓库根许可是 [AGPL-3.0-or-later](../LICENSE)，覆盖管理器、ksud、脚本与文档。

`kernel/` 是**独立作品**，与用户态部分通过
[`kernel/include/uapi/supercall.h`](include/uapi/supercall.h) 定义的
稳定 ABI 通信（ioctl / prctl 号与结构体布局）。用户态程序调用这些接口
不构成派生作品，因此两者可以各自保持自己的许可。

这个结构来自 KernelSU 上游，本项目沿用。

## 分发注意

内核模块在 CI 中构建（`build-lkm.yml`），由 `ksud.yml` 的 `pack_lkm`
塞进 `userspace/ksud/bin/<arch>/`，再随 `libksud.so` 打进 APK。
所以 **APK 里确实含 `.ko`**。

这意味着分发 APK 就是在分发 GPL-2.0 二进制。对应的源码是：

- 本项目仓库（`kernel/` 目录，含全部改动）
- 上游 KernelSU：<https://github.com/tiann/KernelSU>
- SUSFS：<https://gitlab.com/simonpunk/susfs4ksu>

AGPL 的「对应源码」义务在这里同样适用：源码即本仓库，
构建步骤见 `.github/workflows/build-lkm.yml`。
