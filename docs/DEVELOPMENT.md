# 开发交接 · Diksu Ultra

> 最后更新：2026-12-12
>
> 当前发布基线：`v4.2.2-ultra`。开发分支可能已包含标签之后的改动。

## 当前定位

Diksu Ultra 是一个兼容 KernelSU 生态的分支，在不解锁 Bootloader、不改 boot/system 的设备上，通过内置提权链把内核模块挂入运行中的系统。

- 仓库：`45072yy980/KernelSU`
- 管理器包名：`me.diksu.ultra`
- PR 包名：`me.diksu.ultra.pr`
- 基线：`tiann/KernelSU`
- 原 DikSU 基线已停更，不再要求兼容其旧路径

## 主要目录

- `kernel/`：内核模块、supercall、提权特性和 SEPolicy 适配
- `userspace/ksud/`：模块、SUSFS、late-load、WebUI 和命令行
- `userspace/ksuinit/`：正常 boot-patch 路径；越狱 late-load 不依赖它
- `manager/app/src/main/`：Android 管理器、三套 UI、提权链和本地化
- `website/docs/`：VitePress 用户文档
- `docs/`：项目规范、发布说明和维护文档

## 核心约定

- 管理器、ksud 和内核必须一起升级；不要只替换其中一个产物。
- 越狱模式加载内核模块后才进入完整功能；未激活时入口应可见并说明原因。
- 分区保护以安装前静态扫描为准，红色不可绕过，黄色需要显式确认。
- 三套 UI（Miuix 美化版、Miuix 原版、Material 3）功能口径应一致。
- 构建产物、APK、AAB 和签名文件不得提交到仓库。
- 文档中的版本号和能力以源码、标签及当前发布说明为准。
- 公共文档避免记录设备专属日志、未经确认的利用细节和已失效的安全承诺。

## 版本号

版本号由适用的发布 tag 和 `git --first-parent` 提交数推导：

```text
versionCode = major * 10000 + minor * 1000 + patch * 100 + tag 之后的提交数
```

管理器与内核分别读取公式并在构建期校验一致性。发版前确认标签名符合发布工作流要求，并在最终提交上创建标签。

## 构建与检查

仓库提供以下主要入口：

- 管理器：`cd manager && ./gradlew :app:assembleRelease`
- Rust：在 `userspace/ksud` 使用 `cargo fmt --check` 和相应 clippy/测试任务
- C/C++：使用仓库现有格式检查和内核构建脚本
- 用户文档：`cd website && yarn docs:build`
- 发布：GitHub Actions 的 `build-manager.yml`、`release.yml` 等 workflow

实际以 `.github/workflows/` 中的工作流和项目根目录 `justfile` 为准。提交前运行覆盖改动的最小检查；Android、内核和交叉编译产物以 CI 为最终验证。

## 提交约定

- 提交信息使用中文或英文皆可，格式：`type(scope): 摘要`
- 不混入无关的格式化、依赖升级和历史文档迁移
- 修改文档时同步修正失效链接和过期版本线索
