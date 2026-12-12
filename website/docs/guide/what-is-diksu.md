# Diksu Ultra 是什么

Diksu Ultra 是基于 KernelSU 的 Android 内核 root 项目，主要面向**没有解锁 Bootloader**、也不希望把内核模块永久写入 boot 的设备。

它沿用 KernelSU 的三件套：

| 组件 | 位置 | 作用 |
|---|---|---|
| 内核模块 | 运行时注入 | 超级用户、模块挂载、UTS、网络隔离、SUSFS 的底座 |
| `ksud` | `/data/adb/ksud` | 用户态守护进程与命令行 |
| 管理器 APK | 桌面图标 | 授权、模块、特性配置与诊断 |

当前发布仅支持**越狱（late-load）模式**：在系统运行后尝试加载内核模块。它不等于持久 root，完整重启后需要重新激活。是否适用于设备取决于内核、补丁和具体环境。

## 启动链

```
开机
 └─ 系统正常启动（boot 分区未被修改）
     └─ 你打开管理器，点「激活越狱」
         ├─ 选择一种可用的激活路径
         └─ SynOpt / GhostKey / GhostLock / DirtyFrag
             └─ ksu_late_loaded = true
                 └─ 管理器拿到 root，模块与特性全部可用
```

重启后回到第二步，需要重新激活。这是「不碰 boot」的代价，也是它能用在不许解锁设备上的原因。

## 和 Magisk / 官方 KernelSU 的区别

| | Magisk | 官方 KernelSU | Diksu Ultra |
|---|---|---|---|
| 实现层 | boot 镜像里的 init | 内核模块（编进内核或 LKM） | 内核模块（运行时注入） |
| 需要解锁 | 是 | 是 | **否** |
| root 是否常驻 | 是 | 是 | 否（重启失效） |
| 模块格式 | Magisk 模块 | Magisk 模块 | Magisk 模块 |
| 隐藏手段 | 随机包名 + Zygisk | 隐身模式 + SUSFS | 隐身模式 + SUSFS + UTS |

## 适合谁

- 手机不能解锁：运营商定制机、保修期内、企业设备。
- 只想要 root 能力，不想每次 OTA 之后重新刷 boot。
- 能接受「漏洞依赖内核版本，重启后要重新激活」。

## 不适合谁

- 需要 root 常驻、开机即生效的场景 —— 请用官方 KernelSU 刷 boot。
- 已经在用官方 KernelSU 且一切正常 —— 没有必要换。
- 设备当前没有可用激活路径 —— 安装管理器本身不会带来 root。

提权失败不代表绝对无风险；请仅在自己拥有或获授权的设备上使用，并先备份重要数据。

## 下一步

- [安装与首次启动](/guide/install)
- [越狱模式](/guide/jailbreak)
- [管理器导览](/guide/manager)
