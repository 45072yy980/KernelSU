package me.diksu.ultra.ui.screen.flash

import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Adb
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.RemoveModerator
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.diksu.ultra.R
import me.diksu.ultra.ksuApp
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.util.FlashResult
import me.diksu.ultra.exploit.synopt.SynOptRunner
import me.diksu.ultra.exploit.ghostkey.GhostKeyRunner
import me.diksu.ultra.exploit.umh.UmhRunner
import me.diksu.ultra.ui.util.DirtyFragExploit
import me.diksu.ultra.ui.util.JailbreakExploit as JailbreakExploitRunner
import me.diksu.ultra.ui.util.LkmSelection
import me.diksu.ultra.ui.util.downloadBoot
import me.diksu.ultra.ui.util.flashModule
import me.diksu.ultra.ui.util.installBoot
import me.diksu.ultra.ui.util.restoreBoot
import me.diksu.ultra.ui.util.uninstallPermanently
import me.diksu.ultra.ui.isMiuixFamily
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.basic.TextButton as MiuixTextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

enum class FlashingStatus {
    FLASHING,
    SUCCESS,
    FAILED
}

enum class UninstallType(val icon: ImageVector, val title: Int, val message: Int) {
    TEMPORARY(
        Icons.Rounded.RemoveModerator,
        R.string.settings_uninstall_temporary,
        R.string.settings_uninstall_temporary_message
    ),
    PERMANENT(
        Icons.Rounded.DeleteForever,
        R.string.settings_uninstall_permanent,
        R.string.settings_uninstall_permanent_message
    ),
    RESTORE_STOCK_IMAGE(
        Icons.Rounded.RestartAlt,
        R.string.settings_restore_stock_image,
        R.string.settings_restore_stock_image_message
    ),
    NONE(Icons.Rounded.Adb, 0, 0)
}

@Parcelize
sealed class FlashIt : Parcelable {
    @Parcelize
    data class FlashBoot(
        val boot: Uri? = null,
        val lkm: LkmSelection,
        val ota: Boolean,
        val partition: String? = null,
        val allowShell: Boolean = false,
        val enableAdb: Boolean = false,
        val backup: Boolean = false,
    ) : FlashIt()

    @Parcelize
    data class DownloadBoot(
        val url: String,
        val partition: String,
        val lkm: LkmSelection,
        val allowShell: Boolean = false,
        val enableAdb: Boolean = false,
        val backup: Boolean = false,
    ) : FlashIt()

    @Parcelize
    data class FlashModules(val uris: List<Uri>) : FlashIt()

    @Parcelize
    data object FlashRestore : FlashIt()

    @Parcelize
    data object FlashUninstall : FlashIt()

    /**
     * Runs the bundled GhostLock exploit to gain root and hand off to the
     * Manager's own ksud late-load. Reused by the Flash progress screen so the
     * exploit gets the same live log, success/failure banner and save-log
     * button as a module install.
     */
    @Parcelize
    data object JailbreakExploit : FlashIt()

    /**
     * DirtyFrag（CVE-2026-43284）：另一条独立的提权路径。
     * 和 ghostlock 一样走这个进度页，日志、成功/失败横幅、保存日志都复用。
     */
    @Parcelize
    data object DirtyFrag : FlashIt()

    /**
     * CVE-2026-143204：应用域 UMH 链（6.6.118 专用 profile）。
     *
     * 引擎在应用进程里跑完三段后由内核 UMH 拉起 helper，helper 再调用
     * 本应用自带的 libksud.so late-load，最终仍由 KernelSU 接管 root。
     */
    @Parcelize
    data object Umh : FlashIt()

    /**
     * CVE-2026-98432：ireq_opt 的 use-after-free。
     *
     * 与另外两条链最大的不同是它**没有 root 可用**（本来就是来拿 root 的），
     * 也不能开 raw socket，所以要先起 VpnService 拿 tun，再让载荷把伪造的
     * 入站报文投进内核。
     */
    @Parcelize
    data class SynOpt(
        /**
         * 是否真的写内核。
         *
         * 默认 false：只跑到解基址 + 构造写原语，不碰内核。
         * true 时越界写会真的发生（16 字节），在 CONFIG_PANIC_ON_OOPS=y 的
         * 机器上写错就是重启 —— 所以必须由用户在确认框里显式选择。
         */
        val allowWrite: Boolean = false,
    ) : FlashIt()

    /**
     * 月虹的 GhostKey（CVE-2026-98260）：先校准 KASLR/page_offset，再注入、
     * 拉起 rootd，最后可选做 KernelSU 接管。校准必须走 Shizuku 的 shell 身份，
     * 应用进程没有 tracefs 权限。
     */
    @Parcelize
    data object GhostKey : FlashIt()
}

fun flashModulesSequentially(
    uris: List<Uri>,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit
): FlashResult {
    var needsReboot = false
    for (uri in uris) {
        flashModule(uri, onStdout, onStderr).apply {
            needsReboot = needsReboot || showReboot
            if (code != 0) {
                return FlashResult(code, err, needsReboot)
            }
        }
    }
    return FlashResult(0, "", needsReboot)
}

fun flashIt(
    flashIt: FlashIt,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit
): FlashResult {
    return when (flashIt) {
        is FlashIt.FlashBoot -> installBoot(
            flashIt.boot,
            flashIt.lkm,
            flashIt.ota,
            flashIt.partition,
            flashIt.allowShell,
            flashIt.enableAdb,
            flashIt.backup,
            onStdout,
            onStderr
        )

        is FlashIt.DownloadBoot -> downloadBoot(
            flashIt.url,
            flashIt.partition,
            flashIt.lkm,
            flashIt.allowShell,
            flashIt.enableAdb,
            flashIt.backup,
            onStdout,
            onStderr
        )

        is FlashIt.FlashModules -> {
            flashModulesSequentially(flashIt.uris, onStdout, onStderr)
        }

        FlashIt.FlashRestore -> restoreBoot(onStdout, onStderr)
        FlashIt.FlashUninstall -> uninstallPermanently(onStdout, onStderr)
        FlashIt.DirtyFrag -> {
            onStdout("==== jailbreak (DirtyFrag) ====")
            val appContext = ksuApp.applicationContext
            if (!DirtyFragExploit.isAvailable(appContext)) {
                onStderr("exploit binary not bundled for this ABI")
                FlashResult(1, "exploit binary not bundled", false)
            } else {
                val result = DirtyFragExploit.run(appContext) { line -> onStdout(line) }
                if (result.success) {
                    // 成功后链子会自己把 root 交给本应用的 ksud，不需要再手动重启。
                    FlashResult(0, "", false)
                } else {
                    FlashResult(result.exitCode.coerceAtLeast(1), result.output, false)
                }
            }
        }

        FlashIt.Umh -> {
            onStdout("==== jailbreak (UMH / CVE-2026-143204) ====")
            val appContext = ksuApp.applicationContext
            if (!UmhRunner.isAvailable(appContext)) {
                val why = "这颗内核没有对应的 UMH profile，或载荷缺失"
                onStderr(why)
                FlashResult(1, why, false)
            } else {
                val result = UmhRunner.run(
                    context = appContext,
                    managerPackage = appContext.packageName,
                    onLog = { line -> onStdout(line) },
                )
                if (result.success) {
                    // 成功后 helper 已经调 ksud late-load，Manager 会被重启。
                    FlashResult(0, "", false)
                } else {
                    FlashResult(1, result.message, false)
                }
            }
        }

        FlashIt.GhostKey -> {
            onStdout("==== jailbreak (GhostKey / 98260) ====")
            val appContext = ksuApp.applicationContext
            val runner = GhostKeyRunner(appContext)
            if (!runner.isSupported()) {
                val why = "这颗内核没有对应的 GhostKey profile，或载荷缺失"
                onStderr(why)
                FlashResult(1, why, false)
            } else {
                val result = runner.run { line -> onStdout(line) }
                when {
                    result.foreignKsu -> {
                        // 内核里已经是别人的 KernelSU，这条链在本会话里改不了管理器。
                        onStderr(result.message)
                        FlashResult(1, result.message, true)
                    }
                    result.ok -> {
                        // rootd 已经按需停掉：临时 root 通道随之关闭，root 由内核
                        // 模块提供。日志里要说明白，否则用户看到「root 可用」却
                        // 发现 su 没了会以为是 bug。
                        if (result.rootdStopped) {
                            onStdout("[*] rootd 已停止，临时 root 通道关闭；root 由内核模块提供")
                        }
                        FlashResult(0, "", false)
                    }
                    else -> {
                        val why = "${result.stage}：${result.message}"
                        onStderr(why)
                        FlashResult(1, why, false)
                    }
                }
            }
        }

        is FlashIt.SynOpt -> {
            onStdout("==== jailbreak (SynOpt) ====")
            val appContext = ksuApp.applicationContext
            val runner = SynOptRunner(appContext)
            // VPN 授权由 FlashScreen 在执行前用系统对话框拿到；走到这里
            // 还没授权说明用户刚在系统框里点了拒绝，或授权被系统撤销。
            val prep = runner.prepareIntent()
            if (prep != null) {
                val why = "VPN 通道尚未授权（系统对话框可能被拒绝），SynOpt 无法投递报文"
                onStderr(why)
                FlashResult(1, why, false)
            } else if (!runner.isSupported()) {
                val why = "这颗内核没有对应偏移表，未适配"
                onStderr(why)
                FlashResult(1, why, false)
            } else {
                // 跑到 root 阶段（解基址 + 构造写原语），但默认不真的写内核。
                val result = runner.run(
                    phase = SynOptRunner.Phase.ROOT,
                    allowWrite = flashIt.allowWrite,
                ) { line -> onStdout(line) }
                if (result.ok) {
                    val why = if (flashIt.allowWrite) {
                        "SynOpt 已完成一次越界写；还没有取得 root（写原语未定向到 cred）"
                    } else {
                        "SynOpt 探测完成：基址已解出，未写内核，还没有取得 root"
                    }
                    onStderr(why)
                    FlashResult(1, why, false)
                } else {
                    val why = "${result.stage}：${result.message}"
                    onStderr(why)
                    FlashResult(1, why, false)
                }
            }
        }

        FlashIt.JailbreakExploit -> {
            onStdout("==== jailbreak (exploit) ====")
            val appContext = ksuApp.applicationContext
            if (!JailbreakExploitRunner.isAvailable(appContext)) {
                onStderr("exploit binary not bundled for this ABI")
                FlashResult(1, "exploit binary not bundled", false)
            } else {
                val result = JailbreakExploitRunner.run(
                    context = appContext,
                    managerPackage = appContext.packageName,
                    onLog = { line -> onStdout(line) },
                )
                if (result.success) {
                    // On success the exploit itself restarts the Manager through
                    // ksud late-load, so no manual reboot is offered: a reboot would
                    // drop the just-acquired root. The screen simply ends on success.
                    FlashResult(0, "", false)
                } else {
                    FlashResult(result.exitCode.coerceAtLeast(1), result.output, false)
                }
            }
        }
    }
}

@Composable
fun FlashEffect(
    flashIt: FlashIt,
    text: String,
    logContent: StringBuilder,
    onTextUpdate: (String) -> Unit,
    onShowRebootChange: (Boolean) -> Unit,
    onFlashingStatusChange: (FlashingStatus) -> Unit,
    enabled: Boolean = true
) {
    LaunchedEffect(enabled) {
        if (!enabled || text.isNotEmpty()) {
            return@LaunchedEffect
        }
        var currentText = text
        val mainHandler = Handler(Looper.getMainLooper())
        withContext(Dispatchers.IO) {
            // Never let a failure in the work itself crash the app: the progress
            // screen should end on FAILED with the message in the log instead.
            val result = try {
                flashIt(flashIt, onStdout = {
                    val tempText = "$it\n"
                    if (tempText.startsWith("[H[J")) { // clear command
                        currentText = tempText.substring(6)
                    } else {
                        currentText += tempText
                    }
                    mainHandler.post {
                        onTextUpdate(currentText)
                    }
                    logContent.append(it).append("\n")
                }, onStderr = {
                    // stderr has to reach the progress screen too, not just the saved
                    // log: the partition guard asks the user for the volume keys on
                    // stdout today, but a prompt moved to eprintln!/warn! would
                    // otherwise be invisible while the install sits waiting.
                    currentText += "$it\n"
                    mainHandler.post {
                        onTextUpdate(currentText)
                    }
                    logContent.append(it).append("\n")
                })
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                logContent.append(msg).append("\n")
                FlashResult(1, msg, false)
            }
            result.apply {
                if (code != 0) {
                    currentText += "Error code: $code.\n $err Please save and check the log.\n"
                    mainHandler.post {
                        onTextUpdate(currentText)
                    }
                }
                if (showReboot) {
                    currentText += "\n\n\n"
                    mainHandler.post {
                        onTextUpdate(currentText)
                        onShowRebootChange(true)
                    }
                }
                mainHandler.post {
                    onFlashingStatusChange(if (code == 0) FlashingStatus.SUCCESS else FlashingStatus.FAILED)
                }
            }
        }
    }
}

fun saveLog(
    logContent: StringBuilder,
    scope: CoroutineScope,
    showMessage: (String) -> Unit
): () -> Unit {
    return {
        scope.launch {
            val format = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.getDefault())
            val date = format.format(Date())
            val file = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "KernelSU_install_log_${date}.log"
            )
            file.writeText(logContent.toString())
            showMessage("Log saved to ${file.absolutePath}")
        }
    }
}

private const val JAILBREAK_WARNING_COUNTDOWN = 10

/**
 * 越狱警告的倒计时秒数。
 *
 * 上游把它抽成独立函数供 Material/Miuix 两套对话框共用；我们的两套皮肤
 * 都走同一个 OverlayDialog，但进度页顶栏也要显示同一个倒计时，所以这个
 * 抽取同样有用。
 */
@Composable
internal fun rememberJailbreakWarningCountdown(show: Boolean): Int {
    var countdown by remember { mutableIntStateOf(JAILBREAK_WARNING_COUNTDOWN) }
    LaunchedEffect(show) {
        if (show) {
            countdown = JAILBREAK_WARNING_COUNTDOWN
            while (countdown > 0) {
                delay(1000.milliseconds)
                countdown--
            }
        }
    }
    return countdown
}

@Composable
fun JailbreakFlashWarningDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    var countdown by remember { mutableIntStateOf(JAILBREAK_WARNING_COUNTDOWN) }

    LaunchedEffect(Unit) {
        while (countdown > 0) {
            delay(1000.milliseconds)
            countdown--
        }
    }

    val confirmText = if (countdown > 0) {
        stringResource(R.string.jailbreak_flash_warning_countdown, countdown)
    } else {
        stringResource(R.string.install_next)
    }

    if (LocalUiMode.current.isMiuixFamily) {
        OverlayDialog(
            show = true,
            title = stringResource(android.R.string.dialog_alert_title),
            onDismissRequest = onDismiss,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    MiuixText(
                        text = stringResource(R.string.jailbreak_flash_warning),
                        color = colorScheme.onSurface,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        MiuixTextButton(
                            text = stringResource(android.R.string.cancel),
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                        )
                        MiuixTextButton(
                            text = confirmText,
                            onClick = onConfirm,
                            enabled = countdown == 0,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            },
        )
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(android.R.string.dialog_alert_title)) },
            text = {
                Text(
                    stringResource(R.string.jailbreak_flash_warning),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirm,
                    enabled = countdown == 0
                ) {
                    Text(confirmText)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}
