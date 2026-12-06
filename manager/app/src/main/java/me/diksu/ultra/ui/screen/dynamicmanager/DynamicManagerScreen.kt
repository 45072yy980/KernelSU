package me.diksu.ultra.ui.screen.dynamicmanager

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.data.dynamicmanager.DynamicManagerRepository
import me.diksu.ultra.ksuApp
import me.diksu.ultra.data.dynamicmanager.DynamicManagerState
import me.diksu.ultra.data.dynamicmanager.ManagerSign
import me.diksu.ultra.ui.component.FeatureActionButton
import me.diksu.ultra.ui.component.FeatureCard
import me.diksu.ultra.ui.component.FeatureMessage
import me.diksu.ultra.ui.component.FeatureProgress
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.component.FeatureSectionTitle
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.navigation3.LocalNavigator

/**
 * 动态管理器签名。
 *
 * 解决的问题：内核只认编译期内置的那一份管理器签名。用户换密钥重签管理器
 * 之后，内核就认不出来了 —— 表现为「管理器失联」：拿不到 root、面板全空。
 * 这里让用户把新签名登记进去。
 *
 * 界面上有三件事必须说清楚，否则用户会误操作：
 *
 * 1. **登记进来的签名会获得管理器的全部权力**（读写 /data/adb、管模块、
 *    下发 su 授权）。所以只该添加自己签的 APK。
 * 2. **内核侧和配置侧可能不一致**。配置写了但没生效是真实会发生的故障
 *    （开机重放失败、老内核没这个接口），只看配置文件永远发现不了。
 * 3. **编译期内置的那份不可删除**，所以最坏情况也能救回来 —— 这条要
 *    明确写出来，用户才敢试。
 */
@Composable
fun DynamicManagerScreen() {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val repository = remember { DynamicManagerRepository() }

    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf<DynamicManagerState?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        scope.launch {
            loading = true
            val outcome = withContext(Dispatchers.IO) { repository.read() }
            outcome.fold(
                onSuccess = { state = it; error = null },
                onFailure = { error = it.message ?: it::class.java.simpleName },
            )
            loading = false
        }
    }

    /** 跑一次改动，成功刷新、失败报原因。 */
    fun mutate(action: suspend () -> Result<Unit>, done: String) {
        if (busy) return
        scope.launch {
            busy = true
            notice = null
            error = null
            val outcome = withContext(Dispatchers.IO) { action() }
            outcome.fold(
                onSuccess = { notice = done },
                onFailure = { error = it.message ?: it::class.java.simpleName },
            )
            busy = false
            // 无论成败都重读：失败时界面也要反映内核的真实状态。
            val reloaded = withContext(Dispatchers.IO) { repository.read() }
            reloaded.onSuccess { state = it }
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // 以前这里直接把 uri.path 交给 ksud。那是错的：文件选择器给的是
        // content:// URI，uri.path 是 "/document/primary:Download/x.apk"
        // 这种**文档 id**，不是文件系统路径，ksud 以 root 也打不开它。
        // 表现就是「选完 APK 什么都没发生」。
        //
        // 正确做法：管理器用 contentResolver 把内容复制到自己的缓存目录，
        // 再把那个真实路径交给 ksud。不直接 readBytes() 是因为 APK 可能
        // 几百 MB，而签名只需要文件尾部 —— 落盘比塞进内存更稳。
        scope.launch {
            busy = true
            error = null
            notice = null
            val staged = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(ksuApp.cacheDir, "apk_sign").apply { mkdirs() }
                    val target = File(dir, "picked.apk")
                    ksuApp.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("无法读取所选文件")
                    target
                }
            }
            staged.fold(
                onSuccess = { file ->
                    val outcome = withContext(Dispatchers.IO) {
                        repository.addFromApk(file.absolutePath)
                    }
                    outcome.fold(
                        onSuccess = { notice = "已从 APK 登记签名" },
                        onFailure = { error = it.message ?: it::class.java.simpleName },
                    )
                    // 复制出来的临时文件用完就删：除了省空间，
                    // 也避免用户在缓存里留下一个可被其它应用读到的 APK 副本。
                    file.delete()
                },
                onFailure = { error = "读取所选文件失败：${it.message}" },
            )
            busy = false
            withContext(Dispatchers.IO) { repository.read() }.onSuccess { state = it }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    FeatureScaffold(
        title = "动态管理器签名",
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
                        text = "内核只认编译期内置的那一份管理器签名。你换密钥重签管理器之后，" +
                            "内核就认不出来了 —— 表现是管理器拿不到 root、面板全空。" +
                            "在这里登记新的签名即可。",
                        size = 13,
                        muted = true,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            item {
                FeatureCard {
                    FeatureText(
                        text = "⚠ 登记进来的签名会获得管理器的全部权力：读写 /data/adb、" +
                            "管理模块、下发 su 授权。只添加你自己签的 APK。" +
                            "编译期内置的那份不可删除，所以最坏情况也能救回来。",
                        size = 12,
                        color = AccentWarn,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            if (loading) {
                item { FeatureProgress(visible = true) }
            }

            error?.let {
                item { FeatureMessage(text = it, error = true) }
            }
            notice?.let {
                item { FeatureMessage(text = it, error = false) }
            }

            state?.let { current ->
                item {
                    FeatureSectionTitle("已登记（${current.configured.size}/${current.max}）")
                    FeatureCard {
                        if (current.configured.isEmpty()) {
                            FeatureText(
                                text = "还没有登记额外签名。",
                                size = 13,
                                muted = true,
                                modifier = Modifier.padding(16.dp),
                            )
                        } else {
                            current.configured.forEachIndexed { index, sign ->
                                SignRow(
                                    sign = sign,
                                    enabled = !busy,
                                    onRemove = {
                                        mutate(
                                            { repository.remove(index) },
                                            "已删除第 ${index + 1} 条",
                                        )
                                    },
                                )
                            }
                        }
                    }
                }

                item {
                    FeatureSectionTitle("内核状态")
                    FeatureCard {
                        KernelStateRows(current)
                    }
                }

                item {
                    FeatureSectionTitle("添加")
                    FeatureCard {
                        FeatureActionButton(
                            text = "从 APK 文件登记",
                            enabled = !busy && current.configured.size < current.max,
                            onClick = { picker.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                        )
                    }
                    FeatureText(
                        text = "选中的 APK 会由 ksud 以 root 身份读出 v2 签名。" +
                            "如果管理器已经失联、连这个页面都进不来，" +
                            "可以用命令行：ksud dynamic-manager add-manual <长度>:<sha256>",
                        size = 11,
                        muted = true,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }

                if (current.configured.isNotEmpty()) {
                    item {
                        FeatureCard {
                            FeatureActionButton(
                                text = "清空所有额外签名",
                                enabled = !busy,
                                onClick = {
                                    mutate({ repository.clear() }, "已清空额外签名")
                                },
                            )
                        }
                        FeatureText(
                            text = "只清空你登记的额外签名；编译期内置的那份不受影响。",
                            size = 11,
                            muted = true,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** 一条签名：长度 + 缩短的哈希 + 删除。 */
@Composable
private fun SignRow(sign: ManagerSign, enabled: Boolean, onRemove: () -> Unit) {
    FeatureCard {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            // FeatureActionButton 内部会 fillMaxWidth，放进 Row 会抢满整行，
            // 所以标题与删除按钮上下排列，不做左右分栏。
            FeatureText(text = "证书 ${sign.size} 字节", size = 14)
            Spacer(Modifier.height(4.dp))
            Spacer(Modifier.height(4.dp))
            // 缩短显示：完整 64 位十六进制在手机上没法核对，也没必要占满一行。
            FeatureText(text = sign.shortHash, size = 11, muted = true)
            Spacer(Modifier.height(8.dp))
            FeatureActionButton(text = "删除这一条", enabled = enabled, onClick = onRemove)
        }
    }
}

/**
 * 内核侧的实际情况。
 *
 * 这里必须区分三种状态，不能笼统说「已生效」：
 * - 内核读不到 → 老内核没有这个接口，登记了也不会生效
 * - 两侧条数不一致 → 配置写了但没推上去（开机重放失败之类）
 * - 一致 → 真的生效了
 */
@Composable
private fun KernelStateRows(state: DynamicManagerState) {
    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        when {
            state.kernelUnsupported -> {
                FeatureText(
                    text = "内核不支持动态签名表：${state.kernelError}",
                    size = 13,
                    color = AccentWarn,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = "登记不会生效。通常是内核模块版本太旧，需要更新内嵌 LKM。",
                    size = 11,
                    muted = true,
                )
            }
            state.inSync -> {
                FeatureText(
                    text = "已生效：内核里有 ${state.kernel.size} 条，与配置一致。",
                    size = 13,
                    color = AccentGood,
                )
            }
            else -> {
                FeatureText(
                    text = "不一致：配置 ${state.configured.size} 条，内核 ${state.kernel.size} 条。",
                    size = 13,
                    color = AccentWarn,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = "配置写了但内核没生效。重启一次通常会重推；" +
                        "若重启后仍不一致，说明内核侧拒绝了这份表。",
                    size = 11,
                    muted = true,
                )
            }
        }
        if (state.kernel.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            state.kernel.forEach { sign ->
                FeatureText(
                    text = "· ${sign.size} 字节 ${sign.shortHash}",
                    size = 11,
                    muted = true,
                )
            }
        }
    }
}

private val AccentWarn = Color(0xFFE53935)
private val AccentGood = Color(0xFF2FA84F)
