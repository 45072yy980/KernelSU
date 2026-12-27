package me.diksu.ultra.ui.util

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.Parcelable
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.Os
import android.util.Log
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ShellUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.diksu.ultra.data.repository.isPartitionGuardEnabled
import me.diksu.ultra.BuildConfig
import me.diksu.ultra.Natives
import me.diksu.ultra.core.tasks.BootKernelVersion
import me.diksu.ultra.core.tasks.ExtractImage
import me.diksu.ultra.core.tasks.ProbeResult
import me.diksu.ultra.core.utils.DataSourceChannel
import me.diksu.ultra.data.registry.DownloadVerificationException
import me.diksu.ultra.data.registry.RegistryDownloadStore
import me.diksu.ultra.data.registry.copyForInstall
import me.diksu.ultra.ksuApp
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * @author weishu
 * @date 2023/1/1.
 */
private const val TAG = "KsuCli"

/** `ksud install` 落地的位置，和 APK 里自带的 libksud.so 不是同一份。 */
private val KSUD_CANDIDATES = listOf(
    "/data/adb/ksud",
    "/data/adb/ksu/bin/ksud",
)

/** 钩子类型：内核用 tracepoint 改写系统调用号，把被拦的调用转进自己的 dispatcher。 */
const val HOOK_TYPE_TRACEPOINT = "Tracepoint Syscall Redirect"

/** 钩子类型：只能打系统调用表的补丁。 */
const val HOOK_TYPE_SYSCALL_TABLE = "Syscall Table Patch"

/** 一次探测的结果：读到就带版本，读不到就带能照着查的原因（路径 + 退出码/stderr）。 */
data class KsudProbe(
    val version: String?,
    /** 成功时是来源路径，失败时是每条路径的失败原因。 */
    val detail: String,
    /**
     * 其它候选路径读到的版本（`路径 → 版本`）。
     *
     * `/data/adb/ksu/bin/ksud` 只是 `link_ksud_to_bin()` 当初建的软链，可能指向很久以前那份；
     * 两处日期不同是正常现象，但把两个版本都摆出来才看得出哪份是旧的。
     */
    val others: List<String> = emptyList(),
)

internal fun getKsuDaemonPath(): String {
    return ksuApp.applicationInfo.nativeLibraryDir + File.separator + "libksud.so"
}

// Single-quote a value for safe interpolation
private fun String.shellQuote(): String = "'" + replace("'", "'\\''") + "'"

data class FlashResult(val code: Int, val err: String, val showReboot: Boolean) {
    constructor(result: Shell.Result, showReboot: Boolean) : this(result.code, result.err.joinToString("\n"), showReboot)
    constructor(result: Shell.Result) : this(result, result.isSuccess)
}

object KsuCli {
    val SHELL: Shell = createRootShell()
    val GLOBAL_MNT_SHELL: Shell = createRootShell(true)
}

fun getRootShell(globalMnt: Boolean = false): Shell {
    return if (globalMnt) KsuCli.GLOBAL_MNT_SHELL else {
        KsuCli.SHELL
    }
}

inline fun <T> withNewRootShell(
    globalMnt: Boolean = false,
    block: Shell.() -> T
): T {
    return createRootShell(globalMnt).use(block)
}

fun Uri.getFileName(context: Context): String? {
    var fileName: String? = null
    val contentResolver: ContentResolver = context.contentResolver
    val cursor: Cursor? = contentResolver.query(this, null, null, null, null)
    cursor?.use {
        if (it.moveToFirst()) {
            fileName = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
    }
    return fileName
}

fun createRootShell(globalMnt: Boolean = false): Shell {
    Shell.enableVerboseLogging = BuildConfig.DEBUG
    val builder = Shell.Builder.create()
    return try {
        if (globalMnt) {
            builder.build(getKsuDaemonPath(), "debug", "su", "-g")
        } else {
            builder.build(getKsuDaemonPath(), "debug", "su")
        }
    } catch (e: Throwable) {
        Log.w(TAG, "ksu failed: ", e)
        try {
            if (globalMnt) {
                builder.build("su", "-mm")
            } else {
                builder.build("su")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "su failed: ", e)
            builder.build("sh")
        }
    }
}

fun execKsud(args: String, newShell: Boolean = false, globalMnt: Boolean = false): Boolean {
    return if (newShell) {
        withNewRootShell(globalMnt = globalMnt) {
            ShellUtils.fastCmdResult(this, "${getKsuDaemonPath()} $args")
        }
    } else {
        ShellUtils.fastCmdResult(getRootShell(globalMnt), "${getKsuDaemonPath()} $args")
    }
}

suspend fun getFeatureStatus(feature: String): String = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val out = shell.newJob()
        .add("${getKsuDaemonPath()} feature check $feature").to(ArrayList<String>(), null).exec().out
    out.firstOrNull()?.trim().orEmpty()
}

suspend fun getFeaturePersistValue(feature: String): Long? = readFeatureValue("--config $feature")

// Current value in kernel
suspend fun getFeatureValue(feature: String): Long? = readFeatureValue(feature)

private suspend fun readFeatureValue(args: String): Long? = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val out = shell.newJob()
        .add("${getKsuDaemonPath()} feature get $args").to(ArrayList<String>(), null).exec().out
    val valueLine = out.firstOrNull { it.trim().startsWith("Value:") } ?: return@withContext null
    valueLine.substringAfter("Value:").trim().toLongOrNull()
}

/**
 * Installs the bundled ksud userspace binary (and, when the kernel side needs it, the rest of
 * the payload). Called on start-up and from the home screen when the manager and ksud versions
 * disagree. Returns whether the command itself succeeded, so the caller can report a failure
 * instead of pretending the update went through.
 */
fun install(): Boolean {
    val start = SystemClock.elapsedRealtime()
    val libadbroot = File(ksuApp.applicationInfo.nativeLibraryDir, "libadbroot.so").absolutePath
    val result = execKsud("install --libadbroot $libadbroot --data-path ${ksuApp.applicationInfo.deviceProtectedDataDir}", true)
    Log.w(TAG, "install result: $result, cost: ${SystemClock.elapsedRealtime() - start}ms")
    return result
}

/**
 * 已安装的 ksud 用户态版本：`/data/adb/ksud --version` 的第一行，去掉 uapi 后缀。
 *
 * 内核模块上报的版本要重新提权才会变，用户态二进制用 `ksud install` 就能换 —— 所以判断
 * 「管理器与 ksud 不一致」必须看这一份，看内核那份永远等不到它变。读不到返回 null。
 */
fun getInstalledKsudVersion(): String? = probeInstalledKsudVersion().version

/**
 * 探测已安装的 ksud：真机上它的落地位置不只一处（late-load 下可能只有 bin/），所以逐个试，
 * 都不通时把每条路径的失败原因攒起来——那正是「未读取到」要回答的问题。
 */
fun probeInstalledKsudVersion(): KsudProbe {
    val shell = getRootShell()
    val failures = mutableListOf<String>()
    val found = mutableListOf<Pair<String, String>>()
    for (path in KSUD_CANDIDATES) {
        // 必须挂 .to(...)，否则 libsu 不收集输出：命令退出码 0，out/err 却是空的。
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val result = runCatching {
            shell.newJob().add("$path --version").to(out, err).exec()
        }.getOrNull()
        if (result == null) {
            failures += "$path: 无法执行"
            continue
        }
        // 有的构建把版本打到 stderr，两处都认。
        val line = (out.firstOrNull { it.isNotBlank() }
            ?: err.firstOrNull { it.isNotBlank() })?.trim()
        // clap 的输出是「ksud 4.1.0-ultra-71-g9f0e8871 (uapi: 6)」：去掉 uapi 后缀和程序名。
        val noSuffix = line?.substringBefore(" (")?.trim().orEmpty()
        val version = noSuffix.substringAfter(' ', noSuffix).trim().ifEmpty { null }
        if (result.isSuccess && !version.isNullOrEmpty()) {
            found += path to version
            continue
        }
        val reason = err.firstOrNull { it.isNotBlank() }?.trim() ?: "exit ${result.code}，无输出"
        failures += "$path: $reason"
    }
    if (found.isEmpty()) return KsudProbe(null, failures.joinToString("；"))
    val (path, version) = found.first()
    // 软链指向同一份时两处版本相同，没必要重复列一遍。
    val others = found.drop(1)
        .filter { (_, v) -> v != version }
        .map { (p, v) -> "$p → $v" }
    return KsudProbe(version, path, others)
}

/**
 * 读模块列表。
 *
 * [requireSuccess] 为 true 时，**命令失败或输出为空都抛异常**，而不是
 * 返回 "[]"。
 *
 * 为什么要有这个开关：原来不管成败一律 `ifBlank { "[]" }`，于是「ksud 没
 * 起来」「命令被拒」「输出被截断」全都被当成「一个模块都没有」。上层再
 * 把 hasLoaded 置 true，界面就永远显示空列表、也不会重试 —— 用户以为
 * 自己没装模块。上游 #4057 修的就是这条链路。
 *
 * 默认 false 保留原行为，给那些「空就是空」的调用方用。
 */
fun listModules(requireSuccess: Boolean = false): String {
    val shell = getRootShell()

    val job = shell.newJob()
        .add("${getKsuDaemonPath()} module list").to(ArrayList(), null)
    val result = job.exec()
    val text = result.out.joinToString("\n").trim()
    if (requireSuccess && (text.isBlank() || result.code != 0)) {
        throw IllegalStateException(
            "module list failed (code=${result.code}, output=${text.take(120)})",
        )
    }
    return text.ifBlank { "[]" }
}

fun getSuperuserCount(): Int {
    val snapshot = runCatching { Natives.getUidPolicySnapshot() }.getOrNull()
    if (snapshot != null) {
        val manager = snapshot.managerAppid
        return snapshot.entries.count { entry ->
            entry.allowSu && (manager == 0xffffffff.toInt() || entry.uid % 100000 != manager)
        }
    }
    return runCatching { Natives.getSuperuserCount() }.getOrDefault(0)
}

fun toggleModule(id: String, enable: Boolean): Boolean {
    val cmd = if (enable) {
        "module enable $id"
    } else {
        "module disable $id"
    }
    val result = execKsud(cmd, true)
    Log.i(TAG, "$cmd result: $result")
    return result
}

fun undoUninstallModule(id: String): Boolean {
    val cmd = "module undo-uninstall $id"
    val result = execKsud(cmd, true)
    Log.i(TAG, "undo uninstall module $id result: $result")
    return result
}

fun uninstallModule(id: String): Boolean {
    val cmd = "module uninstall $id"
    val result = execKsud(cmd, true)
    Log.i(TAG, "uninstall module $id result: $result")
    return result
}

private fun flashWithIO(
    cmd: String,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit
): Shell.Result {

    val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStdout(s ?: "")
        }
    }

    val stderrCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStderr(s ?: "")
        }
    }

    return withNewRootShell {
        newJob().add(cmd).to(stdoutCallback, stderrCallback).exec()
    }
}

fun flashModule(
    uri: Uri,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit
): FlashResult {
    // Registry downloads live in app-private storage and carry their expected size + SHA-256;
    // the exact copy handed to ksud is re-hashed right before installing.
    val storeRoot = File(ksuApp.filesDir, RegistryDownloadStore.DIR_NAME)
    val expected = if (uri.scheme == ContentResolver.SCHEME_FILE) {
        uri.path?.let { RegistryDownloadStore.expectedFor(storeRoot, File(it)) }
    } else {
        null
    }
    val file = File.createTempFile("module-", ".zip", ksuApp.cacheDir)
    try {
        try {
            val input = ksuApp.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
            input.use { copyForInstall(it, file, expected) }
        } catch (e: IOException) {
            Log.w("KernelSU", "module $uri not installed: ${e.message}")
            if (e is DownloadVerificationException) {
                // Corrupted or tampered after download: never keep it around for a retry.
                uri.path?.let { RegistryDownloadStore.delete(storeRoot, File(it)) }
            }
            val message = "! ${e.message ?: "Failed to read module"}"
            onStderr(message)
            return FlashResult(1, message, false)
        }
        val cmd = "module install ${file.absolutePath}"
        // ksud scans by default and only an explicit KSU_PARTITION_GUARD=0 turns it
        // off, so the value is always passed - leaving it unset would install with
        // the guard on even after the user turned it off here. Jailbreak (late-load)
        // mode is forced on by isPartitionGuardEnabled().
        val guardEnv = if (isPartitionGuardEnabled()) "KSU_PARTITION_GUARD=1 " else "KSU_PARTITION_GUARD=0 "
        val result = flashWithIO("$guardEnv${getKsuDaemonPath()} $cmd", onStdout, onStderr)
        Log.i("KernelSU", "install module $uri result: $result")
        return FlashResult(result, result.isSuccess && moduleNeedsReboot(file))
    } finally {
        file.delete()
    }
}

private val MODULE_ID_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9._-]+$")

// A hot installed module goes live without leaving the "update" flag behind
private fun moduleNeedsReboot(zip: File): Boolean {
    val id = runCatching {
        ZipFile(zip).use { archive ->
            val entry = archive.getEntry("module.prop") ?: return@use null
            archive.getInputStream(entry).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.firstOrNull { it.startsWith("id=") }?.substringAfter('=')?.trim()
            }
        }
    }.getOrNull()
    if (id == null || !MODULE_ID_REGEX.matches(id)) return true
    val dir = "/data/adb/modules/$id"
    // Any failure to check counts as needing a reboot
    return !ShellUtils.fastCmdResult(getRootShell(), "[ -d $dir ] && [ ! -e $dir/update ]")
}

fun runModuleAction(
    moduleId: String, onStdout: (String) -> Unit, onStderr: (String) -> Unit
): Boolean {
    if (!MODULE_ID_REGEX.matches(moduleId)) {
        Log.e(TAG, "runModuleAction: rejecting invalid module id: $moduleId")
        return false
    }
    val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStdout(s ?: "")
        }
    }

    val stderrCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStderr(s ?: "")
        }
    }

    val result = withNewRootShell(true) {
        newJob().add("${getKsuDaemonPath()} module action '$moduleId'")
            .to(stdoutCallback, stderrCallback).exec()
    }

    Log.i("KernelSU", "Module runAction result: $result")

    return result.isSuccess
}

/**
 * Runs a prepared one-shot script command (see ScriptCommand) in a new root shell in the
 * global mount namespace, like a module action. Returns the exit code.
 */
fun runOneshotScript(
    command: String, onStdout: (String) -> Unit, onStderr: (String) -> Unit
): Int {
    val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStdout(s ?: "")
        }
    }

    val stderrCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStderr(s ?: "")
        }
    }

    val result = withNewRootShell(true) {
        newJob().add(command).to(stdoutCallback, stderrCallback).exec()
    }
    Log.i(TAG, "one-shot script exit code: ${result.code}")
    return result.code
}

/** Removes a script's extraction directory, including files the script created as root. */
fun removeAsRoot(path: String): Boolean {
    return ShellUtils.fastCmdResult(getRootShell(), "rm -rf ${path.shellQuote()}")
}

fun restoreBoot(
    onStdout: (String) -> Unit, onStderr: (String) -> Unit
): FlashResult {
    val result = flashWithIO("${getKsuDaemonPath()} boot-restore -f", onStdout, onStderr)
    return FlashResult(result)
}

fun uninstallPermanently(
    onStdout: (String) -> Unit, onStderr: (String) -> Unit
): FlashResult {
    // The Manager can be running under a name of its own, so ask the app what it is called.
    val result = flashWithIO("${getKsuDaemonPath()} uninstall --package-name ${ksuApp.packageName}", onStdout, onStderr)
    return FlashResult(result)
}

@Parcelize
sealed class LkmSelection : Parcelable {
    @Parcelize
    data class LkmUri(val uri: Uri) : LkmSelection()

    @Parcelize
    data class KmiString(val value: String) : LkmSelection()

    @Parcelize
    data object KmiNone : LkmSelection()
}

private fun writeLkmFile(lkm: LkmSelection): File? {
    if (lkm !is LkmSelection.LkmUri) return null
    val file = File(ksuApp.cacheDir, "kernelsu-tmp-lkm.ko")
    ksuApp.contentResolver.openInputStream(lkm.uri)?.use { input ->
        file.outputStream().use { output -> input.copyTo(output) }
    }
    return file
}

private fun bootPatchFlags(
    allowShell: Boolean,
    enableAdb: Boolean,
    forceBackup: Boolean,
): String = buildString {
    if (allowShell) append(" --allow-shell")
    if (enableAdb) append(" --enable-adbd")
    if (forceBackup) append(" --backup")
}

fun installBoot(
    bootUri: Uri?,
    lkm: LkmSelection,
    ota: Boolean,
    partition: String?,
    allowShell: Boolean,
    enableAdb: Boolean,
    forceBackup: Boolean,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit,
): FlashResult {
    val resolver = ksuApp.contentResolver

    val bootFile = bootUri?.let { uri ->
        with(resolver.openInputStream(uri)) {
            val bootFile = File(ksuApp.cacheDir, "boot.img")
            bootFile.outputStream().use { output ->
                this?.copyTo(output)
            }

            bootFile
        }
    }

    var cmd = "boot-patch"

    cmd += if (bootFile == null) {
        // no boot.img, use -f to flash
        " -f"
    } else {
        " -b ${bootFile.absolutePath}"
    }
    cmd += bootPatchFlags(allowShell, enableAdb, forceBackup)

    if (ota) {
        cmd += " -u"
    }

    val lkmFile = writeLkmFile(lkm)
    if (lkmFile != null) {
        cmd += " -m ${lkmFile.absolutePath}"
    } else if (lkm is LkmSelection.KmiString) {
        cmd += " --kmi ${lkm.value}"
    }

    if (bootFile != null) {
        val downloadsDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        cmd += " -o $downloadsDir"
    }

    partition?.let { part ->
        cmd += " --partition $part"
    }

    val result = flashWithIO("${getKsuDaemonPath()} $cmd", onStdout, onStderr)
    Log.i("KernelSU", "install boot result: ${result.isSuccess}")

    bootFile?.delete()
    lkmFile?.delete()

    // if boot uri is empty, it is direct install, when success, we should show reboot button
    val showReboot = bootUri == null && result.isSuccess // we create a temporary val here, to avoid calc showReboot double
    if (showReboot) { // because we decide do not update ksud when startActivity
        install() // install ksud here
    }
    return FlashResult(result, showReboot)
}

fun downloadBoot(
    url: String,
    partition: String,
    lkm: LkmSelection,
    allowShell: Boolean,
    enableAdb: Boolean,
    forceBackup: Boolean,
    onStdout: (String) -> Unit,
    onStderr: (String) -> Unit,
): FlashResult {
    val bootFile = File(ksuApp.cacheDir, "download-boot.img")
    var probedKmi: String? = null
    try {
        onStdout("- Downloading and extracting boot image")
        val channel = DataSourceChannel(newDownloadClient(), url)
        val magic = readMagic(channel)
        val image = ExtractImage(bootFile, onStdout)
        // Extract the KMI here while the payload is open. ZipFile closes the
        // channel it is built on, so probe on a separate channel.
        val probeChannel = DataSourceChannel(newDownloadClient(), url)
        probedKmi = try {
            if (magic == "CrAU") {
                ExtractImage.probePayload(
                    probeChannel,
                    withKmi = lkm is LkmSelection.KmiNone,
                    onProgress = onStdout,
                ).kmi
            } else {
                ExtractImage.probe(
                    probeChannel,
                    withKmi = lkm is LkmSelection.KmiNone,
                    onProgress = onStdout,
                ).kmi
            }
        } finally {
            probeChannel.close()
        }
        if (magic == "CrAU") {
            image.consumePayload(channel, partition)
        } else {
            image.consume(channel, partition)
        }
    } catch (e: Exception) {
        bootFile.delete()
        return FlashResult(-1, e.message ?: "Download failed", false)
    }

    // init_boot/vendor_boot carry no kernel, so their KMI comes from the
    // payload's boot probe and must be passed explicitly. A remote download
    // is unrelated to this device, so ksud must not use the local kernel.
    val autoKmi = if (lkm is LkmSelection.KmiNone) {
        (probedKmi ?: BootKernelVersion.parseKmiFromBoot(bootFile))?.also {
            onStdout("- Auto detected KMI: $it")
        }
    } else {
        null
    }
    if (autoKmi == null && lkm is LkmSelection.KmiNone) {
        bootFile.delete()
        return FlashResult(-1, "Failed to determine KMI from the package", false)
    }

    var cmd = "${getKsuDaemonPath()} boot-patch -b ${bootFile.absolutePath}"
    cmd += bootPatchFlags(allowShell, enableAdb, forceBackup)

    val lkmFile = writeLkmFile(lkm)
    if (lkmFile != null) {
        cmd += " -m ${lkmFile.absolutePath}"
    } else if (lkm is LkmSelection.KmiString) {
        cmd += " --kmi ${lkm.value}"
    }
    if (autoKmi != null) cmd += " --kmi $autoKmi"
    cmd += " --partition $partition"
    // ksud defaults to cwd, which is read-only in the su session; use Downloads.
    val downloadsDir =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    cmd += " -o $downloadsDir"

    val stdoutCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStdout(s ?: "")
        }
    }
    val stderrCallback: CallbackList<String?> = object : CallbackList<String?>() {
        override fun onAddElement(s: String?) {
            onStderr(s ?: "")
        }
    }

    val result = Shell.getShell().newJob().add(cmd).to(stdoutCallback, stderrCallback).exec()
    lkmFile?.delete()
    bootFile.delete()
    return FlashResult(result, false)
}

suspend fun probeRemoteBootPartitions(url: String): ProbeResult = withContext(Dispatchers.IO) {
    Log.d(TAG, "probe start: $url")
    val channel = DataSourceChannel(newDownloadClient(), url)
    Log.d(TAG, "probe connected, size=${channel.size()}")
    val magic = readMagic(channel)
    Log.d(TAG, "probe magic: $magic")
    // Only list the partitions here; the KMI is extracted later when the
    // payload is downloaded for patching.
    val result = if (magic == "CrAU") {
        ExtractImage.probePayload(channel, withKmi = false)
    } else {
        ExtractImage.probe(channel, withKmi = false)
    }
    Log.d(TAG, "probe partitions: ${result.partitions}")
    result
}

private fun newDownloadClient(): OkHttpClient {
    return OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
}

private fun readMagic(channel: DataSourceChannel): String {
    val buffer = ByteBuffer.allocate(4)
    channel.read(buffer)
    channel.position(0)
    return String(buffer.array(), StandardCharsets.ISO_8859_1)
}

fun reboot(reason: String = "") {
    if (reason == "soft_reboot") {
        execKsud("soft-reboot", true, true)
        return
    }
    val shell = getRootShell()
    if (reason == "recovery") {
        // KEYCODE_POWER = 26, hide incorrect "Factory data reset" message
        ShellUtils.fastCmd(shell, "/system/bin/input keyevent 26")
    }
    ShellUtils.fastCmd(shell, "/system/bin/svc power reboot $reason || /system/bin/reboot $reason")
}

fun rootAvailable(): Boolean {
    val shell = getRootShell()
    return shell.isRoot
}

suspend fun getCurrentKmi(): String = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = "boot-info current-kmi"
    ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd")
}

suspend fun getSupportedKmis(): List<String> = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = "boot-info supported-kmis"
    val out = shell.newJob().add("${getKsuDaemonPath()} $cmd").to(ArrayList(), null).exec().out
    out.filter { it.isNotBlank() }.map { it.trim() }
}

suspend fun isAbDevice(): Boolean = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = "boot-info is-ab-device"
    ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim().toBoolean()
}

suspend fun getDefaultPartition(): String = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    if (shell.isRoot) {
        val cmd = "boot-info default-partition"
        ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim()
    } else {
        if (!Os.uname().release.contains("android12-")) "init_boot" else "boot"
    }
}

suspend fun getSlotSuffix(ota: Boolean): String = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = if (ota) {
        "boot-info slot-suffix --ota"
    } else {
        "boot-info slot-suffix"
    }
    ShellUtils.fastCmd(shell, "${getKsuDaemonPath()} $cmd").trim()
}

suspend fun getAvailablePartitions(): List<String> = withContext(Dispatchers.IO) {
    val shell = getRootShell()
    val cmd = "boot-info available-partitions"
    val out = shell.newJob().add("${getKsuDaemonPath()} $cmd").to(ArrayList(), null).exec().out
    out.filter { it.isNotBlank() }.map { it.trim() }
}

fun hasMagisk(): Boolean {
    val shell = getRootShell(true)
    val result = shell.newJob().add("which magisk").exec()
    Log.i(TAG, "has magisk: ${result.isSuccess}")
    return result.isSuccess
}

fun isSepolicyValid(rules: String?): Boolean {
    if (rules == null) {
        return true
    }
    val shell = getRootShell()
    val result =
        shell.newJob().add("${getKsuDaemonPath()} sepolicy check ${rules.shellQuote()}").to(ArrayList(), null)
            .exec()
    return result.isSuccess
}

fun getSepolicy(pkg: String): String {
    val shell = getRootShell()
    val result =
        shell.newJob().add("${getKsuDaemonPath()} profile get-sepolicy ${pkg.shellQuote()}").to(ArrayList(), null)
            .exec()
    Log.i(TAG, "code: ${result.code}, out: ${result.out}, err: ${result.err}")
    return result.out.joinToString("\n")
}

fun setSepolicy(pkg: String, rules: String): Boolean {
    val shell = getRootShell()
    val result = shell.newJob().add("${getKsuDaemonPath()} profile set-sepolicy ${pkg.shellQuote()} ${rules.shellQuote()}")
        .to(ArrayList(), null).exec()
    Log.i(TAG, "set sepolicy result: ${result.code}")
    return result.isSuccess
}

fun listAppProfileTemplates(): List<String> {
    val shell = getRootShell()
    return shell.newJob().add("${getKsuDaemonPath()} profile list-templates").to(ArrayList(), null)
        .exec().out
}

fun getAppProfileTemplate(id: String): String {
    val shell = getRootShell()
    return shell.newJob().add("${getKsuDaemonPath()} profile get-template ${id.shellQuote()}")
        .to(ArrayList(), null).exec().out.joinToString("\n")
}

fun setAppProfileTemplate(id: String, template: String): Boolean {
    val shell = getRootShell()
    val cmd = """${getKsuDaemonPath()} profile set-template ${id.shellQuote()} ${template.shellQuote()}"""
    return shell.newJob().add(cmd)
        .to(ArrayList(), null).exec().isSuccess
}

fun deleteAppProfileTemplate(id: String): Boolean {
    val shell = getRootShell()
    return shell.newJob().add("${getKsuDaemonPath()} profile delete-template ${id.shellQuote()}")
        .to(ArrayList(), null).exec().isSuccess
}

fun forceStopApp(packageName: String, userId: Int? = null) {
    val shell = getRootShell()
    val userArg = userId?.let { " --user $it" } ?: ""
    val result = shell.newJob().add("am force-stop$userArg $packageName").exec()
    Log.i(TAG, "force stop $packageName result: $result")
}

fun launchApp(packageName: String, userId: Int? = null) {
    val shell = getRootShell()
    val userArg = userId?.let { " --user $it" } ?: ""
    val result =
        shell.newJob()
            .add("cmd package resolve-activity --brief$userArg $packageName | tail -n 1 | xargs cmd activity start-activity$userArg -n")
            .exec()
    Log.i(TAG, "launch $packageName result: $result")
}

fun restartApp(packageName: String, userId: Int? = null) {
    forceStopApp(packageName, userId)
    launchApp(packageName, userId)
}

/**
 * Whether this app should pretend it is not the manager.
 *
 * Two switches answer this, and either one is enough:
 *
 *   - the kernel's stealth mode (`ksud stealth get`), which is the thorough one: it stops
 *     GET_INFO from reporting the manager and late-load flags, so nothing outside can tell
 *     this device is rooted;
 *   - the file `/data/adb/ksu/hide_manager` owned by the web UI, which only fools this app —
 *     it hides the screens but leaves every other process able to detect KernelSU.
 *
 * Read through su because /data/adb is root-only. Every screen that asks whether this app is
 * the manager has to consult this, or the disguise only covers part of the app.
 */
fun isManagerHidden(): Boolean = isStealthEnabled() || runCatching {
    com.topjohnwu.superuser.ShellUtils.fastCmd(
        getRootShell(),
        "test -f /data/adb/ksu/hide_manager && echo 1",
    ).contains("1")
}.getOrDefault(false)

/**
 * Kernel stealth mode, read through ksud.
 *
 * Returns false when the kernel predates the command as well as when the switch is off —
 * `ksud stealth get` exits non-zero in the first case and prints nothing usable, which reads
 * the same as "not hidden". That is the safe direction: an old kernel simply has no disguise.
 */
fun isStealthEnabled(): Boolean = runCatching {
    ShellUtils.fastCmd(getRootShell(), "${getKsuDaemonPath()} stealth get").trim() == "1"
}.getOrDefault(false)

/**
 * Turn kernel stealth mode on or off.
 *
 * Returns whether the kernel reports the state the caller asked for, so a failure on an old
 * kernel is visible rather than silent.
 */
fun setStealthEnabled(enabled: Boolean): Boolean = runCatching {
    val want = if (enabled) "1" else "0"
    ShellUtils.fastCmd(getRootShell(), "${getKsuDaemonPath()} stealth set $want").trim() == want
}.getOrDefault(false)

/**
 * Whether the running kernel understands the stealth command at all.
 *
 * Used to hide the switch in settings rather than offer one that does nothing.
 */
fun isStealthSupported(): Boolean = runCatching {
    ShellUtils.fastCmd(getRootShell(), "${getKsuDaemonPath()} stealth get").trim() in setOf("0", "1")
}.getOrDefault(false)

/**
 * Drops the disguise, whatever state the app is in.
 *
 * The home screen's not-installed card calls this after five taps in a row: with the disguise on
 * there is no settings page to switch it off from, and the calculator that opens the web UI may
 * already be uninstalled — this is the way back that does not depend on either.
 *
 * There are two disguises and either one alone hides the app, so both are cleared. This used to
 * only delete /data/adb/ksu/hide_manager, which left the kernel switch on: GET_INFO kept hiding
 * the manager and the app stayed disguised however many times the card was tapped.
 */
fun clearManagerHidden() {
    runCatching { ShellUtils.fastCmd(getRootShell(), "rm -f /data/adb/ksu/hide_manager") }
    runCatching { setStealthEnabled(false) }
}

/**
 * Whether [typed] is the code the calculator was given.
 *
 * Same file the calculator watches, so there is one secret to remember rather than two. The
 * fallback matches the code the calculator is built with, for the case where the file was never
 * written — without it, a device that never set a code could not be un-disguised at all.
 */
fun matchesTriggerCode(typed: String): Boolean {
    val clean = typed.filter { it.isDigit() }
    if (clean.isEmpty()) {
        return false
    }
    return clean == triggerCode()
}

/**
 * The code the recovery prompt expects.
 *
 * Read from the file the calculator watches, so there is one secret rather than two. The
 * fallback is what the calculator is built with: a device whose file was never written would
 * otherwise have no way out at all.
 */
fun triggerCode(): String {
    val stored = runCatching {
        ShellUtils.fastCmd(getRootShell(), "cat /data/adb/ksu/webui.trigger 2>/dev/null")
    }.getOrDefault("").filter { it.isDigit() }
    return stored.ifEmpty { "1234" }
}

/**
 * The name of the module providing Zygisk, or null when nothing is providing it.
 *
 * There is no Zygisk in this project: the hooks live in a module, and which module that is
 * varies. Two are known by id, the same two every KernelSU fork looks for.
 *
 * A module that is disabled or queued for removal is skipped rather than reported — it is not
 * providing anything — and the prop is read for its human name, so the row shows what the module
 * calls itself instead of an id.
 */
fun zygiskImplementation(): String? {
    val ids = listOf("zygisksu", "rezygisk")
    val shell = getRootShell()
    for (id in ids) {
        val dir = "/data/adb/modules/$id"
        if (ShellUtils.fastCmd(shell, "test -f $dir/disable -o -f $dir/remove && echo y").trim() == "y") {
            continue
        }
        val name = ShellUtils.fastCmd(
            shell,
            "sed -n 's/^name=//p' $dir/module.prop 2>/dev/null | head -n 1",
        ).trim()
        if (name.isNotEmpty()) {
            return name
        }
    }
    return null
}

/**
 * The SuSFS version the kernel reports, or null when nothing answers.
 *
 * Read through `ksud susfs version`, which prints the load state on the first
 * line and the version on the second. Unlike the module rows above, this one
 * lives in the kernel: it is the same call whether SuSFS was built in or came
 * in as the standalone LKM after boot (jailbreak mode included).
 */
fun susfsVersion(): String? {
    val shell = getRootShell()
    val out = shell.newJob()
        .add("${getKsuDaemonPath()} susfs version")
        .to(mutableListOf<String>(), null)
        .exec().out
    if (out.firstOrNull()?.trim() != "1") {
        return null
    }
    val version = out.getOrNull(1)?.trim().orEmpty()
    return version.ifEmpty { null }
}

/**
 * 内核用哪种机制接管系统调用，读不出来时返回 null。
 *
 * 新内核通过 KSU_IOCTL_HOOK_TYPE 直接汇报（SukiSU / BakaSU 等分支也是这个思路），
 * 钩子类型是编译期决定的，不依赖会被轮转的 dmesg 或可能被优化掉的符号。
 * 旧内核没有这条命令，才退回下面基于日志/符号的探测。
 *
 * 旧内核探测：钩子管理器初始化成功时会打印
 * 「sys_enter tracepoint registered」，失败时打印「failed to register sys_enter tracepoint」。
 * 两种情况分别对应「用 tracepoint 改写系统调用号」和「只能靠系统调用表打补丁」。
 *
 * 日志缓冲被冲掉之后退到 /proc/kallsyms：只要编译进了 tracepoint 那条处理函数，就按
 * tracepoint 算——它编译进来就是为了注册，注册失败才会退到打补丁那条路。
 * 至于 dispatcher（系统调用表上的一个空位）打上了补丁，说明表补丁这条路是通的，
 * 但也可能是和 tracepoint 一起用的，所以只有在明确没注册成功时才这么报。
 * 两处都读不到就返回 null，界面上不显示这一行，不拿猜的答案糊弄人。
 */
fun hookType(): String? {
    val kernelType = runCatching { Natives.getHookType() }.getOrNull()
    if (!kernelType.isNullOrBlank()) {
        return kernelType
    }
    val shell = getRootShell()
    val log = runCatching {
        ShellUtils.fastCmd(shell, "dmesg 2>/dev/null | grep -F 'KernelSU' | tail -n 200")
    }.getOrDefault("")
    if (log.contains("sys_enter tracepoint registered")) {
        return HOOK_TYPE_TRACEPOINT
    }
    if (log.contains("failed to register sys_enter tracepoint")) {
        return HOOK_TYPE_SYSCALL_TABLE
    }
    val symbol = runCatching {
        ShellUtils.fastCmd(
            shell,
            "grep -w ksu_sys_enter_handler /proc/kallsyms 2>/dev/null | head -n 1",
        )
    }.getOrDefault("")
    if (symbol.isNotBlank()) {
        return HOOK_TYPE_TRACEPOINT
    }
    // 钩子管理器跑起来了，却没提 tracepoint：那就是内核没编进 tracepoint 那条路，
    // 只能靠系统调用表打补丁。
    if (log.contains("hook_manager: ksu_hook_manager_init called") ||
        log.contains("dispatcher installed at slot")
    ) {
        return HOOK_TYPE_SYSCALL_TABLE
    }
    return null
}

/**
 * The name of the installed metamodule, or null when there is none.
 *
 * The metamodule is reachable through its own symlink, which is what ksud maintains; reading the
 * link's target rather than scanning every module keeps this to one command.
 */
fun metaModuleImplementation(): String? {
    val name = runCatching {
        ShellUtils.fastCmd(
            getRootShell(),
            "sed -n 's/^name=//p' /data/adb/metamodule/module.prop 2>/dev/null | head -n 1",
        ).trim()
    }.getOrDefault("")
    return name.ifEmpty { null }
}

/**
 * Reload every module lifecycle script without rebooting.
 *
 * This runs the three boot stages ksud exposes to userspace, in the order the boot would:
 * `post-fs-data`, `services`, then `boot-completed`. It is the same sequence a soft reboot
 * performs, minus the reboot, so a module whose scripts were just edited can be picked up in
 * place. Returns the number of stages that completed without error, so the caller can tell a
 * clean run from a partial one.
 */
fun reloadModules(): Int = runCatching {
    val ksud = getKsuDaemonPath()
    val shell = getRootShell(globalMnt = true)
    var ok = 0
    for (stage in listOf("post-fs-data", "services", "boot-completed")) {
        val result = shell.newJob().add("$ksud $stage").exec()
        if (result.code == 0) ok++
    }
    ok
}.getOrDefault(0)

/**
 * Whether the kernel knows the `soft-reboot` command.
 *
 * `ksud --help` lists it on every build, so the command's presence is not evidence the kernel
 * will act on it. The manager only offers the button when the running kernel passes the uapi
 * version check the command itself performs.
 */
fun isSoftRebootSupported(): Boolean = runCatching {
    val out = ShellUtils.fastCmd(getRootShell(), "${getKsuDaemonPath()} soft-reboot --help")
    out.isNotEmpty() && !out.contains("unrecognized", ignoreCase = true)
}.getOrDefault(false)
/**
 * The name of the module providing an Xposed-compatible framework, or null when none is.
 *
 * As with Zygisk, the framework lives in a module rather than in the kernel, and which module that
 * is varies by how it was installed. The ids below cover the ones seen in the wild: LSPosed under
 * each of its packaging names, and the older Xposed installers. They are checked in order so the
 * most common answer comes back first.
 *
 * The daemon directory is checked as well, because LSPosed writes `/data/adb/lspd` whatever id its
 * module happens to use, and some builds ship under names not listed here. A disabled or
 * queued-for-removal module is skipped rather than reported, since it is not providing anything,
 * and the prop is read for its human name so the row shows what the module calls itself.
 */
fun xposedImplementation(): String? {
    val shell = getRootShell()
    val ids = listOf(
        "lsposed",
        "zygisk_lsposed",
        "riru-lsposed",
        "lsposed_mod",
        "xposed",
        "taichi",
    )
    for (id in ids) {
        val dir = "/data/adb/modules/$id"
        if (ShellUtils.fastCmd(shell, "test -f $dir/disable -o -f $dir/remove && echo y").trim() == "y") {
            continue
        }
        val name = ShellUtils.fastCmd(
            shell,
            "sed -n 's/^name=//p' $dir/module.prop 2>/dev/null | head -n 1",
        ).trim()
        if (name.isNotEmpty()) {
            return name
        }
    }
    // LSPosed keeps its daemon here regardless of the module id, so a build that ships under a
    // name not listed above is still found through it.
    val fromDaemon = runCatching {
        ShellUtils.fastCmd(
            shell,
            "sed -n 's/^name=//p' /data/adb/lspd/module.prop 2>/dev/null | head -n 1",
        ).trim()
    }.getOrDefault("")
    if (fromDaemon.isNotEmpty()) {
        return fromDaemon
    }
    return if (ShellUtils.fastCmd(shell, "test -d /data/adb/lspd && echo y").trim() == "y") {
        "LSPosed"
    } else {
        null
    }
}
