# Diksu Ultra 文档索引

> 最后更新：2027-01-02

本目录只保留当前维护入口、用户指南和发布记录。历史交接、已落地方案、旧翻译副本及未持续验证的审计记录不再作为现状依据。

## 从这里开始

- [`../README.md`](../README.md)：项目介绍、功能和版本概览。
- [`DEVELOPMENT.md`](DEVELOPMENT.md)：当前开发状态、构建入口和维护约定。
- [`development-4.2.5.md`](development-4.2.5.md)：4.2.5 开发进度与发布前确认项。
- [`partition-guard-v2.md`](partition-guard-v2.md)：模块安装前三级分区保护的当前规范。
- [`release-4.2.3.md`](release-4.2.3.md)：当前发布说明。

## 用户文档

中文用户指南位于 [`../website/docs/`](../website/docs/)：

- 安装与首次启动：`guide/install.md`
- 越狱模式：`guide/jailbreak.md`
- 分区保护：`guide/partition-guard.md`
- UTS 与网络隔离：`guide/uts.md`、`guide/netisolate.md`
- SUSFS 与模块：`guide/susfs.md`、`guide/modules.md`
- 排障：`guide/troubleshooting.md`

## 文档维护规则

1. 现状以源码和构建产物为准，文档不得声称已实现但代码不存在的功能。
2. 每次发布更新后，同步更新 `README.md` 和 `release-<version>.md`。
3. 设计完成后将方案文档标记为已落地，继续保留的只保留能指导维护的规范。
4. 已失效的计划和验证结果应删除；只有仍能指导维护或解释发布差异的历史记录才保留。
5. 不发布未翻译内容的“多语言”副本；语言版本应由真实翻译和持续维护支撑。
