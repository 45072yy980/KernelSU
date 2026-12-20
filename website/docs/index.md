---
title: Diksu Ultra 文档
description: Diksu Ultra 的安装、配置、功能说明与排障指南。了解运行时加载的适用条件、安全边界和维护方法。
---

<div class="home-hero">
  <div class="home-hero__copy">
    <p class="home-eyebrow">KERNELSU · RUNTIME LOADER</p>
    <h1>掌控内核级能力，<br><span>从理解风险开始。</span></h1>
    <p class="home-lead">Diksu Ultra 是基于 KernelSU 的 Android 内核级 root 方案。本指南帮助你判断设备适用性、完成安装，并了解每项功能的边界。</p>
    <div class="home-actions">
      <a class="home-button home-button--primary" href="/KernelSU/guide/install.html">阅读安装指南</a>
      <a class="home-button home-button--secondary" href="/KernelSU/guide/safety.html">先了解安全边界</a>
    </div>
  </div>
  <div class="home-hero__art">
    <img src="/hero.svg" alt="Diksu Ultra 运行时架构示意图">
  </div>
</div>

<div class="home-notice">
  <strong>先确认你的设备条件</strong>
  <span>此项目依赖特定的 Android 内核和加载条件，不代表适用于所有设备。安装前请阅读当前版本说明，并准备设备专属的恢复方案。</span>
</div>

## 按目标开始

<div class="home-grid">
  <a class="home-card" href="/KernelSU/guide/install.html">
    <span class="home-card__index">01 / 入门</span>
    <strong>检查条件并安装</strong>
    <span>了解设备前提、安装步骤、首次启动验证和回退准备。</span>
    <span class="home-card__link">安装指南 →</span>
  </a>
  <a class="home-card" href="/KernelSU/guide/manager.html">
    <span class="home-card__index">02 / 管理</span>
    <strong>熟悉管理器</strong>
    <span>查看授权、模块、配置和应用内工具的入口及使用方式。</span>
    <span class="home-card__link">管理器导览 →</span>
  </a>
  <a class="home-card" href="/KernelSU/guide/envcheck.html">
    <span class="home-card__index">03 / 隐私</span>
    <strong>检查环境暴露面</strong>
    <span>理解本地环境检测能发现什么、不能证明什么。</span>
    <span class="home-card__link">环境检测 →</span>
  </a>
  <a class="home-card" href="/KernelSU/guide/troubleshooting.html">
    <span class="home-card__index">04 / 排障</span>
    <strong>定位问题并恢复</strong>
    <span>收集必要诊断信息，并按风险较低的顺序排查故障。</span>
    <span class="home-card__link">诊断与求助 →</span>
  </a>
</div>

## 功能一览

授权管理、模块、分区保护、UTS 视图、网络隔离和 SUSFS 等功能有各自的适用条件。它们不会自动提供设备兼容性、完整隐私保护或通过第三方完整性检查的保证。请在侧边栏阅读对应功能说明，并以当前构建和设备上的实际行为为准。

## 文档原则

- **先说明限制：** 标明前置条件、风险和不可保证的结果。
- **区分检测与证明：** 本地扫描只能报告已检查到的迹象；没有发现不代表不存在。
- **安全恢复优先：** 重要操作前备份数据，并确认设备有可用的恢复路径。
- **按版本核对：** 界面和功能可能随版本变化；遇到差异时参考项目仓库中的当前代码和发布说明。

<div class="home-footer-note">
  Diksu Ultra 具有较高系统权限。仅在你拥有或获授权管理的设备上使用，并确保理解修改启动镜像与内核可能带来的后果。
</div>
