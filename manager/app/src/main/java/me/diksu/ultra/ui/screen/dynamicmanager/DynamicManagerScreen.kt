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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.R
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
                    } ?: throw IllegalStateException(
                        ksuApp.getString(R.string.dynamic_manager_cannot_read_apk),
                    )
                    target
                }
            }
            staged.fold(
                onSuccess = { file ->
                    val outcome = withContext(Dispatchers.IO) {
                        repository.addFromApk(file.absolutePath)
                    }
                    outcome.fold(
                        onSuccess = { notice = ksuApp.getString(R.string.dm_added) },
                        onFailure = { error = it.message ?: it::class.java.simpleName },
                    )
                    // 复制出来的临时文件用完就删：除了省空间，
                    // 也避免用户在缓存里留下一个可被其它应用读到的 APK 副本。
                    file.delete()
                },
                onFailure = {
                    error = ksuApp.getString(
                        R.string.dynamic_manager_staged_failed,
                        it.message ?: "",
                    )
                },
            )
            busy = false
            withContext(Dispatchers.IO) { repository.read() }.onSuccess { state = it }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    FeatureScaffold(
        title = stringResource(R.string.dm_title),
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
                        text = stringResource(R.string.dm_intro),
                        size = 13,
                        muted = true,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            item {
                FeatureCard {
                    FeatureText(
                        text = stringResource(R.string.dm_warning),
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
                    FeatureSectionTitle(
                        stringResource(R.string.dm_registered, current.configured.size, current.max),
                    )
                    FeatureCard {
                        if (current.configured.isEmpty()) {
                            FeatureText(
                                text = stringResource(R.string.dm_empty),
                                size = 13,
                                muted = true,
                                modifier = Modifier.padding(16.dp),
                            )
                        } else {
                            // stringResource 是 @Composable，只能在 Composable 上下文里调；
                            // onRemove 是普通 lambda，所以要取**格式化模板**（不带参数），
                            // 再在 lambda 里用 String.format 填值 —— 不能对已格式化好的
                            // 字符串做 replace，文案里出现同样的数字就会替换错。
                            val removedTemplate = stringResource(R.string.dm_removed_template)
                            current.configured.forEachIndexed { index, sign ->
                                SignRow(
                                    sign = sign,
                                    enabled = !busy,
                                    onRemove = {
                                        val text = String.format(removedTemplate, index + 1)
                                        mutate({ repository.remove(index) }, text)
                                    },
                                )
                            }
                        }
                    }
                }

                item {
                    FeatureSectionTitle(stringResource(R.string.dm_kernel_state))
                    FeatureCard {
                        KernelStateRows(current)
                    }
                }

                item {
                    FeatureSectionTitle(stringResource(R.string.dm_add_section))
                    FeatureCard {
                        FeatureActionButton(
                            text = stringResource(R.string.dm_add_from_apk),
                            enabled = !busy && current.configured.size < current.max,
                            onClick = { picker.launch(arrayOf("application/vnd.android.package-archive", "*/*")) },
                        )
                    }
                    FeatureText(
                        text = stringResource(R.string.dm_v3_limit),
                        size = 11,
                        color = AccentWarn,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    FeatureText(
                        text = stringResource(R.string.dm_add_hint),
                        size = 11,
                        muted = true,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }

                if (current.configured.isNotEmpty()) {
                    item {
                        FeatureCard {
                            val clearedText = stringResource(R.string.dm_cleared)
                            FeatureActionButton(
                                text = stringResource(R.string.dm_clear_all),
                                enabled = !busy,
                                onClick = { mutate({ repository.clear() }, clearedText) },
                            )
                        }
                        FeatureText(
                            text = stringResource(R.string.dm_clear_hint),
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
            FeatureText(text = stringResource(R.string.dm_cert_size, sign.size), size = 14)
            Spacer(Modifier.height(4.dp))
            Spacer(Modifier.height(4.dp))
            // 缩短显示：完整 64 位十六进制在手机上没法核对，也没必要占满一行。
            FeatureText(text = sign.shortHash, size = 11, muted = true)
            Spacer(Modifier.height(8.dp))
            FeatureActionButton(
                text = stringResource(R.string.dm_delete_row),
                enabled = enabled,
                onClick = onRemove,
            )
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
                    text = stringResource(R.string.dm_kernel_unsupported, state.kernelError.orEmpty()),
                    size = 13,
                    color = AccentWarn,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = stringResource(R.string.dm_kernel_unsupported_hint),
                    size = 11,
                    muted = true,
                )
            }
            state.inSync -> {
                FeatureText(
                    text = stringResource(R.string.dm_in_sync, state.kernel.size),
                    size = 13,
                    color = AccentGood,
                )
            }
            else -> {
                FeatureText(
                    text = stringResource(R.string.dm_out_of_sync, state.configured.size, state.kernel.size),
                    size = 13,
                    color = AccentWarn,
                )
                Spacer(Modifier.height(4.dp))
                FeatureText(
                    text = stringResource(R.string.dm_out_of_sync_hint),
                    size = 11,
                    muted = true,
                )
            }
        }
        if (state.kernel.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            state.kernel.forEach { sign ->
                FeatureText(
                    text = stringResource(R.string.dm_kernel_entry, sign.size, sign.shortHash),
                    size = 11,
                    muted = true,
                )
            }
        }
    }
}

private val AccentWarn = Color(0xFFE53935)
private val AccentGood = Color(0xFF2FA84F)
