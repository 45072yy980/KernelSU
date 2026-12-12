---
layout: home
title: Diksu Ultra
titleTemplate: 不用解锁 Bootloader 的 KernelSU 分支

hero:
  name: Diksu Ultra
  text: 不用解锁 Bootloader 的 KernelSU
  tagline: 面向不解锁 Bootloader 的 KernelSU 分支。仅支持运行时加载；完整重启后需要重新激活。
  image:
    src: /hero.svg
    alt: 越狱流程示意
  actions:
    - theme: brand
      text: 安装指南
      link: /guide/install
    - theme: alt
      text: 它是什么
      link: /guide/what-is-diksu

features:
  - title: 免解锁越狱
    details: 提供 SynOpt、GhostKey、GhostLock、DirtyFrag 四种激活路径；能否运行取决于设备和内核状态。
  - title: UTS 视图
    details: 按 uid 伪装 uname(2) 的六个字段，全局或指定应用；热路径走 RCU，不拖慢 uname。
  - title: 网络隔离
    details: 让选中的应用连不上外网：拦 connect 与未连接的 sendmsg，可放行回环与内网。
  - title: SUSFS 面板
    details: 路径隐藏、kstat 克隆、伪 uname、open 重定向，草稿式修改，支持导入导出。
  - title: 分区保护
    details: 安装前把脚本逐行读一遍，给出绿/黄/红三级结论；不可逆的写入直接拒绝。
  - title: 备份与维护
    details: 授权规则与模块可打包备份；重载模块、软重启、隐藏软重启收在一个入口。
---

## 它和官方 KernelSU 差在哪

| | 官方 KernelSU | Diksu Ultra |
|---|---|---|
| 内核模块怎么进去 | 依实现方式而定 | 系统启动后尝试运行时加载 |
| 重启后 | 依旧有 root | 回到未激活，需要重新提权 |
| 需要动分区 | 是（boot） | 否 |
| 适合 | 能解锁、要常驻 | 不能解锁、能接受重激活 |

管理器、内核模块与 `ksud` 必须使用匹配版本。模块兼容性取决于模块脚本和设备环境；安装前的静态扫描不能保证识别所有风险行为。

## 三种典型用法

::: tip 只想要一个 root
走一遍越狱激活，然后在「超级用户」里给需要的应用授权。不需要装任何模块。
:::

::: tip 想藏掉 root 痕迹
可在设置中配置隐身、[UTS 视图](/guide/uts) 与 [SUSFS](/guide/susfs) 等功能。它们不保证隐藏所有系统状态或检测结果。
:::

::: tip 想让某个应用断网
[网络隔离](/guide/netisolate) 里勾选它，关掉两个放行开关即可；不需要 VPN，也不占后台。
:::

<div class="diksu-actions">
  <a href="/KernelSU/guide/install">安装与首次启动 →</a>
  <a href="/KernelSU/guide/jailbreak">越狱模式怎么工作 →</a>
  <a href="/KernelSU/guide/cli">ksud 命令行 →</a>
  <a href="/KernelSU/guide/troubleshooting">出问题了 →</a>
</div>
