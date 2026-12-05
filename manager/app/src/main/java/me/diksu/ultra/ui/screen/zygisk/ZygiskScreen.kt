package me.diksu.ultra.ui.screen.zygisk

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.data.zygisk.DenylistPolicy
import me.diksu.ultra.data.zygisk.InjectionState
import me.diksu.ultra.data.zygisk.ZygiskRepository
import me.diksu.ultra.data.zygisk.ZygiskSettings
import me.diksu.ultra.data.zygisk.ZygiskStatus
import me.diksu.ultra.ui.component.FeatureActionButton
import me.diksu.ultra.ui.component.FeatureCard
import me.diksu.ultra.ui.component.FeatureMessage
import me.diksu.ultra.ui.component.FeatureProgress
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.component.FeatureSectionTitle
import me.diksu.ultra.ui.component.FeatureRadioRow
import me.diksu.ultra.ui.component.FeatureSwitchRow
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.component.FeatureValueRow
import me.diksu.ultra.ui.navigation3.LocalNavigator

/**
 * 内置 Zygisk。
 *
 * 这个页面最容易犯的错误是**把「已启用」当成「已生效」**。它们是两件
 * 完全不同的事：
 *
 * - 开关（[ZygiskStatus.enabled]）说的是**下次开机**要不要启动引擎；
 * - 注入状态（[ZygiskStatus.injectionState]）说的是**本次开机**实际注入成
 *   什么样。
 *
 * 用户点完开关，注入状态不会立刻变化 —— 因为引擎在 post-fs-data 阶段就
 * 起来了，改配置影响的是下一轮。界面必须把这句话说在前面，否则用户会以为
 * 功能坏了。
 *
 * 另外三种状态也必须分开说：
 *
 * 1. **外部实现优先**：装了 Zygisk Next / ReZygisk 之类，内置引擎会让位。
 *    这时候不显示任何注入状态（不是失败，是没轮到它）。
 * 2. **守卫已 latch**：连续失败太多次，停止自动重试。必须给手动恢复入口，
 *    否则用户只能重刷内核模块。
 * 3. **未验证**：没有可信状态。绝不渲染成「已启用」。
 */
@Composable
fun ZygiskScreen() {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val repository = remember { ZygiskRepository() }

    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<ZygiskStatus?>(null) }
    var settings by remember { mutableStateOf<ZygiskSettings?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        scope.launch {
            loading = true
            val outcome = withContext(Dispatchers.IO) { repository.read() }
            outcome.fold(
                onSuccess = { status = it; error = null },
                onFailure = { error = it.message ?: it::class.java.simpleName },
            )
            // 设置读不到不该让整页失败：开关和状态仍然有价值。
            withContext(Dispatchers.IO) { repository.readSettings() }
                .onSuccess { settings = it }
            loading = false
        }
    }

    /** 跑一次改动，成功刷新、失败报原因。 */
    fun mutate(action: suspend () -> Result<String>, done: (String) -> String) {
        if (busy) return
        scope.launch {
            busy = true
            notice = null
            error = null
            val outcome = withContext(Dispatchers.IO) { action() }
            outcome.fold(
                onSuccess = { notice = done(it) },
                onFailure = { error = it.message ?: it::class.java.simpleName },
            )
            busy = false
            // 无论成败都重读：失败时界面也要反映真实状态。
            withContext(Dispatchers.IO) { repository.read() }.onSuccess { status = it }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    FeatureScaffold(
        title = "内置 Zygisk",
        onBack = { navigator.pop() },
        onRefresh = { refresh() },
        refreshEnabled = !busy,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(horizontal = 12.dp),
            contentPadding = padding,
        ) {
            item {
                FeatureCard {
                    FeatureText(
                        text = "内置 Zygisk 让模块可以注入到 zygote，是 LSPosed 这类模块的前提。" +
                            "它跑在用户态（ptrace 注入），不额外加载内核模块。" +
                            "开关改的是下次开机，重启后才会生效。",
                        size = 13,
                        muted = true,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            if (loading) {
                item { FeatureProgress(visible = true) }
            }

            error?.let { item { FeatureMessage(text = it, error = true) } }
            notice?.let { item { FeatureMessage(text = it, error = false) } }

            status?.let { current ->
                // 外部实现优先：这时内置引擎根本没轮到，不显示注入状态。
                if (current.steppedAside) {
                    item {
                        FeatureSectionTitle("外部实现优先")
                        FeatureCard {
                            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                                FeatureText(
                                    text = "检测到 ${current.externalProviders.joinToString("、")}，" +
                                        "它已经接管了 Zygisk 注入。内置引擎会自动让位，" +
                                        "不抢、也不改别人的模块。",
                                    size = 13,
                                    color = AccentWarn,
                                )
                                Spacer(Modifier.height(6.dp))
                                FeatureText(
                                    text = "想让内置引擎生效，先禁用或卸载上面那个模块，" +
                                        "下次开机会自动恢复，不需要在这里重新打开。",
                                    size = 11,
                                    muted = true,
                                )
                            }
                        }
                    }
                }

                item {
                    FeatureSectionTitle("开关")
                    FeatureCard {
                        FeatureSwitchRow(
                            title = "内置 Zygisk",
                            summary = if (current.steppedAside) {
                                "已启用，但外部实现优先，本次不会注入"
                            } else {
                                "为下次开机启用；重启后生效"
                            },
                            checked = current.enabled,
                            enabled = !busy,
                            onCheckedChange = { want ->
                                if (want) {
                                    mutate(
                                        { repository.enable() },
                                        { "已启用，重启后生效。${it}".trim() },
                                    )
                                } else {
                                    mutate(
                                        { repository.disable() },
                                        { "已关闭，下次开机不再注入。" },
                                    )
                                }
                            },
                        )
                    }
                    // 阻断项要说清楚为什么点不动。
                    if (!current.canEnable && !current.enabled) {
                        FeatureText(
                            text = "现在不能启用：" + current.enableBlockers.joinToString("、") {
                                when (it) {
                                    "engine_missing" -> "引擎缺失（先点下面的「安装引擎」）"
                                    "startup_protection" -> "启动保护已触发（见下方恢复）"
                                    else -> it
                                }
                            },
                            size = 11,
                            color = AccentWarn,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }

                // 让位时不显示注入状态：不是失败，是没轮到它。
                if (!current.steppedAside) {
                    item {
                        FeatureSectionTitle("本次开机")
                        FeatureCard {
                            InjectionRows(current)
                        }
                    }
                }

                // 守卫 latch：这是最需要给出路的状态。
                if (current.startupBlocked) {
                    item {
                        FeatureSectionTitle("启动保护已触发")
                        FeatureCard {
                            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                                FeatureText(
                                    text = "连续 ${current.startupFailures} 次启动都没能完成注入，" +
                                        "已停止自动重试 —— 否则设备会一直卡在开机循环里。",
                                    size = 13,
                                    color = AccentWarn,
                                )
                                current.startupFailureDetail?.let { detail ->
                                    Spacer(Modifier.height(6.dp))
                                    FeatureText(
                                        text = "最后一次失败原因（${current.startupFailureCode ?: "未知"}）：$detail",
                                        size = 11,
                                        muted = true,
                                    )
                                }
                                Spacer(Modifier.height(12.dp))
                                FeatureActionButton(
                                    text = "恢复（装回引擎并重新启用）",
                                    enabled = !busy,
                                    onClick = {
                                        mutate(
                                            { repository.recover() },
                                            { "已恢复，重启后生效。$it".trim() },
                                        )
                                    },
                                )
                                Spacer(Modifier.height(8.dp))
                                FeatureActionButton(
                                    text = "只清除失败计数",
                                    enabled = !busy,
                                    onClick = {
                                        mutate(
                                            { repository.resetFailures() },
                                            { "已清除失败计数；开关状态未变。" },
                                        )
                                    },
                                )
                                Spacer(Modifier.height(6.dp))
                                FeatureText(
                                    text = "「恢复」会重新安装引擎并启用；「只清除」不动开关，" +
                                        "适合你已经自己修好引擎的情况。两者都是下次开机生效。",
                                    size = 11,
                                    muted = true,
                                )
                            }
                        }
                    }
                }

                item {
                    FeatureSectionTitle("隐藏环境")
                    FeatureCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            val current = settings
                            if (current == null) {
                                FeatureText(
                                    text = "读不到设置。",
                                    size = 11,
                                    muted = true,
                                    modifier = Modifier.padding(16.dp),
                                )
                            } else {
                                FeatureText(
                                    text = "被勾选进「排除/不加载模块」的应用，Zygisk 会按下面的策略处理。" +
                                        "这些改动下次开机生效。",
                                    size = 11,
                                    muted = true,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                                FeatureRadioRow(
                                    title = "强制（推荐）",
                                    summary = "既不注入、也回退挂载。检测最严的应用也看不到痕迹。",
                                    selected = current.policy == DenylistPolicy.ENFORCED,
                                    enabled = !busy,
                                    onClick = {
                                        mutate(
                                            { repository.writeSettings(policy = DenylistPolicy.ENFORCED) },
                                            { "已改为强制策略，下次开机生效。" },
                                        )
                                    },
                                )
                                FeatureRadioRow(
                                    title = "只回退挂载",
                                    summary = "隐藏挂载，但仍然注入模块。适合需要模块又想过检测的应用。",
                                    selected = current.policy == DenylistPolicy.UNMOUNT_ONLY,
                                    enabled = !busy,
                                    onClick = {
                                        mutate(
                                            { repository.writeSettings(policy = DenylistPolicy.UNMOUNT_ONLY) },
                                            { "已改为只回退挂载，下次开机生效。" },
                                        )
                                    },
                                )
                                FeatureRadioRow(
                                    title = "关闭",
                                    summary = "完全忽略列表。所有应用都能看到挂载和模块。",
                                    selected = current.policy == DenylistPolicy.DISABLED,
                                    enabled = !busy,
                                    onClick = {
                                        mutate(
                                            { repository.writeSettings(policy = DenylistPolicy.DISABLED) },
                                            { "已关闭 denylist，下次开机生效。" },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }

                item {
                    FeatureCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            val current = settings
                            if (current != null) {
                                FeatureSwitchRow(
                                    title = "未授权应用一律视为排除",
                                    summary = "没拿到 root 授权的应用全部按上面的策略处理。" +
                                        "KernelSU 的排除列表默认是空的，不开这个等于不隐藏。",
                                    checked = current.nonrootAsDenylist,
                                    enabled = !busy,
                                    onCheckedChange = { want ->
                                        mutate(
                                            { repository.writeSettings(nonrootAsDenylist = want) },
                                            { "已保存，下次开机生效。" },
                                        )
                                    },
                                )
                                FeatureSwitchRow(
                                    title = "模块加载进匿名内存",
                                    summary = "模块被复制到匿名内存再加载，进程的 maps 里不会出现 " +
                                        "/data/adb/modules/<id>/zygisk/*.so。关掉会暴露模块路径，" +
                                        "只在排查问题时关。",
                                    checked = current.anonymousMemory,
                                    enabled = !busy,
                                    onCheckedChange = { want ->
                                        mutate(
                                            { repository.writeSettings(anonymousMemory = want) },
                                            { "已保存，下次开机生效。" },
                                        )
                                    },
                                )
                                FeatureSwitchRow(
                                    title = "日志写入 dmesg",
                                    summary = "排查问题时用；平时开着会更容易被发现。",
                                    checked = current.logToKernel,
                                    enabled = !busy,
                                    onCheckedChange = { want ->
                                        mutate(
                                            { repository.writeSettings(logToKernel = want) },
                                            { "已保存，下次开机生效。" },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }

                item {
                    FeatureSectionTitle("引擎")
                    FeatureCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            FeatureValueRow(
                                label = "文件",
                                value = if (current.engineAvailable) "已安装" else "缺失",
                            )
                            FeatureValueRow(
                                label = "版本",
                                value = current.engine.shortVersion ?: "未安装",
                            )
                            current.engine.matchesEmbedded?.let { matches ->
                                FeatureValueRow(
                                    label = "与内置一致",
                                    value = if (matches) "是" else "否（需要更新）",
                                )
                            }
                            FeatureValueRow(
                                label = "启动代际",
                                value = "第 ${current.startupGeneration} 代",
                            )
                            if (!current.engineAvailable || current.engine.matchesEmbedded == false) {
                                Spacer(Modifier.height(8.dp))
                                FeatureActionButton(
                                    text = "安装 / 更新引擎",
                                    enabled = !busy && current.engine.canInstall,
                                    onClick = {
                                        mutate(
                                            { repository.installEngine() },
                                            { "引擎已安装：$it" },
                                        )
                                    },
                                )
                                Spacer(Modifier.height(6.dp))
                                // 引擎缺失 + 开关关着，是卸载之后的典型状态。
                                // 这时只给「安装」会让人以为装完就生效了，实际
                                // 开关还是关的。所以再给一条一步到位的路。
                                if (!current.engineAvailable && !current.enabled) {
                                    FeatureActionButton(
                                        text = "安装并启用（下次开机生效）",
                                        enabled = !busy && current.engine.canInstall,
                                        onClick = {
                                            mutate(
                                                { repository.recover() },
                                                { "已装回引擎并启用，重启后生效。$it".trim() },
                                            )
                                        },
                                    )
                                    Spacer(Modifier.height(6.dp))
                                }
                                FeatureText(
                                    text = if (current.engine.canInstall) {
                                        "「安装」只装引擎，不改开关、不立刻注入；" +
                                            "「安装并启用」会一并把开关打开。"
                                    } else {
                                        "现在不能安装：引擎正在运行，或者本次启动已经处理过。" +
                                            "先软重启再试。"
                                    },
                                    size = 11,
                                    muted = true,
                                )
                            }
                        }
                    }
                }

                item {
                    FeatureSectionTitle("卸载")
                    FeatureCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                            FeatureActionButton(
                                text = "停止引擎并删除引擎文件",
                                enabled = !busy,
                                onClick = {
                                    mutate(
                                        { repository.uninstallEngine() },
                                        { "已停止并删除。${it}".trim() },
                                    )
                                },
                            )
                            Spacer(Modifier.height(6.dp))
                            FeatureText(
                                text = "会先停掉正在运行的监控进程，再删除 /data/adb/ksu/bin/diksu-zygisk*。" +
                                    "不碰模块目录、也不碰别人的 Zygisk 实现。" +
                                    "只想临时关掉的话用上面的开关就够了。",
                                size = 11,
                                muted = true,
                            )
                        }
                    }
                }

                if (current.modules.isNotEmpty()) {
                    item {
                        FeatureSectionTitle("会注入的模块（${current.modules.size}）")
                        FeatureCard {
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                current.modules.forEach { module ->
                                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                                        FeatureText(text = module.name, size = 14)
                                        FeatureText(
                                            text = "${module.id} · ${module.abis.joinToString("/")}",
                                            size = 11,
                                            muted = true,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    FeatureCard {
                        FeatureText(
                            text = "这个列表只统计「装了 zygisk 库且没被禁用」的模块。" +
                                "注入是否真的成功，要看上面的「本次开机」。",
                            size = 11,
                            muted = true,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/**
 * 本次开机的注入状态。
 *
 * 五种状态各有各的说法，**不能合并成「已启用 / 未启用」两档**：
 * 把 `未验证` 说成成功是这个页面最严重的错误。
 */
@Composable
private fun InjectionRows(status: ZygiskStatus) {
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        when (status.injectionState) {
            InjectionState.INJECTED -> {
                FeatureText(text = "已注入：zygote 已确认接管。", size = 13, color = AccentGood)
            }
            InjectionState.PARTIAL -> {
                FeatureText(
                    text = "部分注入：只有一部分 ABI 成功。",
                    size = 13,
                    color = AccentWarn,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = "32 位应用能用 Zygisk、64 位不能（或反过来）。" +
                        "常见于只提供了单 ABI 库的模块。",
                    size = 11,
                    muted = true,
                )
            }
            InjectionState.STARTING -> {
                FeatureText(
                    text = "进行中：监控已就绪，还在等 zygote 确认。",
                    size = 13,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = "开机后一会儿再看；一直停在这里说明注入没完成。",
                    size = 11,
                    muted = true,
                )
            }
            InjectionState.FAILED -> {
                FeatureText(text = "失败：引擎没有完成注入。", size = 13, color = AccentWarn)
                status.runtime?.reason?.takeIf { it.isNotBlank() }?.let { reason ->
                    Spacer(Modifier.height(4.dp))
                    FeatureText(text = "原因：$reason", size = 11, muted = true)
                }
            }
            InjectionState.MODULES_FAILED -> {
                FeatureText(
                    text = "没有生效：库注入进去了，但模块一个都没加载起来。",
                    size = 13,
                    color = AccentWarn,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = "这通常意味着 zygote 读不到模块库。越狱模式下模块目录是 " +
                        "overlay 挂载的，zygote 的挂载命名空间里可能看不到它们，" +
                        "于是 dlopen 失败。表现就是应用（比如 LSPosed）认为自己没被激活。",
                    size = 11,
                    muted = true,
                )
            }
            InjectionState.UNVERIFIED -> {
                FeatureText(
                    text = "未验证：读不到可信的注入状态。",
                    size = 13,
                    color = AccentWarn,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = "这不代表成功，也不一定代表失败 —— 可能是引擎还没启动、" +
                        "状态文件属于上一轮开机，或者监控进程已经退出。" +
                        "重启后再看；若一直如此，检查引擎是否装好。",
                    size = 11,
                    muted = true,
                )
            }
        }

        // 每个受支持的 ABI 单独列出来：只看总数会漏掉「只有一个成功」的情况。
        val supported = status.runtime?.abis?.filterValues { it.supported }.orEmpty()
        if (supported.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            supported.forEach { (abi, detail) ->
                val label = if (abi == "64") "64 位" else "32 位"
                val state = when {
                    detail.injected -> "已注入"
                    !detail.daemonRunning -> "守护进程未运行"
                    else -> "等待 zygote"
                }
                // 模块加载数比「已注入」有用得多：用户关心的是模块跑没跑起来。
                val modules = if (detail.modulesRequested != null && detail.modulesLoaded != null) {
                    val requested = detail.modulesRequested
                    val loaded = detail.modulesLoaded
                    if (requested == 0) {
                        " · 无模块"
                    } else if (loaded == requested) {
                        " · 模块 $loaded/$requested 已加载"
                    } else {
                        " · 模块 $loaded/$requested（有失败）"
                    }
                } else {
                    " · 模块加载结果未上报"
                }
                FeatureText(
                    text = "· $label：$state$modules",
                    size = 11,
                    muted = true,
                )
            }
        }

        if (status.rebootRequired == true) {
            Spacer(Modifier.height(8.dp))
            FeatureText(
                text = "引擎有更新，重启后生效。",
                size = 11,
                color = AccentWarn,
            )
        }
    }
}

private val AccentWarn = Color(0xFFE53935)
private val AccentGood = Color(0xFF2FA84F)
