# Diksu Ultra 文档索引

> 最后更新：2026-12-12

本目录只保留仍可用于当前版本的文档。历史交接、已落地方案和旧审计记录不再作为现状依据。

## 从这里开始

- [`../README.md`](../README.md)：项目介绍、功能和版本概览。
- [`DEVELOPMENT.md`](DEVELOPMENT.md)：当前开发状态、构建入口和维护约定。
- [`partition-guard-v2.md`](partition-guard-v2.md)：模块安装前三级分区保护的当前规范。
- [`release-4.2.2.md`](release-4.2.2.md)：当前发布说明。
- [`partition-guard-cases.md`](partition-guard-cases.md)：分区保护规则与测试语料。

## 用户文档

站点文档位于 [`../website/docs/`](../website/docs/)：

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
4. 历史记录不得覆盖在项目根目录或通用交接入口中；需要保留时放入发布说明或归档目录。
