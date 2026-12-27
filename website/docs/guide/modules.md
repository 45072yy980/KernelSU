# 模块

Diksu Ultra 使用 Magisk 模块格式，但模块能否工作取决于其脚本、内核接口和设备环境；不要假设所有 Magisk 模块都兼容。

## 安装

三种入口：

1. **本地 zip**：模块页右下角，支持一次选多个，会逐个安装（失败即停）。
2. **仓库**：从配置的模块仓库直接下载安装。
3. **分享**：文件管理器里把 zip 分享给管理器。

安装前会跑一遍[分区保护](/guide/partition-guard)扫描：

- 绿：直接装。
- 黄：列出报告，要你按音量键确认。
- 红：**拒绝安装**，`--force` 也不放行。

## 安装之后

- 模块目录在 `/data/adb/modules/<id>`。
- 新模块默认下次开机生效；越狱模式下用「维护 → 重载模块」立即生效。
- 每个模块可以单独「禁用」（创建 `disable`）或「跳过挂载」（`skip_mount`）。

## 会改 `/system` 的模块

需要向系统路径提供文件的模块通常依赖兼容的 metamodule（例如 meta-overlayfs）。请按模块和 metamodule 的说明确认兼容性；分区保护扫描不会替代这一要求。

## 模块 WebUI

部分模块自带网页界面（`webroot/` 目录）。在模块详情里能打开，走的是管理器内置的 WebUI 容器。

## 模块配置

带 `module.prop` 里声明的配置项，可以在模块详情里直接改；等价于手改 `config.json`。

## 卸载

- 普通卸载：删掉模块目录，下次开机消失。
- 立即生效：卸载后「重载模块」。

## 软重启

Diksu Ultra 支持模拟软重启（管理器「维护」里的软重启，或 `ksud soft-reboot`），无需重启内核即可重启 Android 用户空间并重新执行用户空间启动阶段。待生效的模块安装、更新、卸载和启用/禁用变更会在软重启中应用；越狱（late-load）模式下也适用，不会卸载内核模块。

```txt
ksud soft-reboot:
  1. 重置 sys.boot_completed
  2. 执行 emulated-soft-reboot 阶段（阻塞，最多 5 秒）
  3. 停止 Android 用户空间服务并等待退出
  4. 执行 post-fs-data 阶段
  5. 启动 Android 用户空间服务
  6. 执行 service 阶段（非阻塞）
  7. 等待 sys.boot_completed 后执行 boot-completed 阶段（非阻塞）
```

因为 init 不会重启，`preinit` 和 `initrc` 注入不会在软重启中重新执行（相关改动需要下次完整重启）；已加载的 `sepolicy.rule` 仍保留在内核中。

### emulated-soft-reboot.sh

模块可以在根目录提供 `emulated-soft-reboot.sh`，在用户空间服务停止、`post-fs-data` 重新执行前做清理工作（例如停止守护进程、释放资源）。通用脚本也可以放在 `/data/adb/emulated-soft-reboot.d/`（需要可执行权限）。

脚本在全局 mount 命名空间中以 BusyBox `ash` 独立模式执行，顺序为：`emulated-soft-reboot.d/` → 元模块 → 已启用的常规模块。整个阶段共享 5 秒超时；超时后 `ksud` 停止等待并继续后续流程，不会杀掉仍在运行的脚本。
