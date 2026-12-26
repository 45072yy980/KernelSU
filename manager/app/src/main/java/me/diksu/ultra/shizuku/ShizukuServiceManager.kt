package me.diksu.ultra.shizuku

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Parcel
import android.util.Base64
import android.util.Log
import me.diksu.ultra.ksuApp
import me.diksu.ultra.ui.util.getRootShell
import rikka.parcelablelist.ParcelableListSlice
import rikka.shizuku.Shizuku
import rikka.shizuku.server.ServerConstants

/**
 * Shizuku 服务管理器（KernelSU Manager 内置版）。
 *
 * 管理内置 Shizuku Server 的生命周期：
 * - 通过 root 以 app_process 启动 [rikka.shizuku.server.ShizukuService]
 * - 授权界面由 [ShizukuPermissionActivity] 提供
 * - 授权记录存储于 /data/user_de/0/com.android.shell/shizuku.json
 *
 * 与 FolkPatch 版本的差异：
 * - root shell 使用 KernelSU 的 [getRootShell]
 * - 配置存储使用 KernelSU Application 的 SharedPreferences
 * - fpdrop 降权工具随 assets 内置（源码见 FolkPatch app/src/main/cpp/fpdrop）
 */
object ShizukuServiceManager {
    private const val TAG = "ShizukuMgr"

    /** 开关持久化 key */
    const val PREF_SHIZUKU_ENABLED = "shizuku_service_enabled"
    private const val PREF_SHELL_ONLY_UIDS = "shizuku_shell_only_uids"

    /** shizuku server 进程名（app_process --nice-name） */
    private const val SERVER_PROCESS_NAME = "shizuku_server"

    /** server 入口类 */
    private const val SERVER_CLASS = "rikka.shizuku.server.ShizukuService"

    private const val SERVER_START_LOG = "/data/local/tmp/shizuku_ksu.log"
    private const val FLAG_ALLOWED = 1 shl 1
    private const val FLAG_DENIED = 1 shl 2
    private const val MASK_PERMISSION = FLAG_ALLOWED or FLAG_DENIED

    /** 防并发启动：快速反复拨动开关时避免重复拉起多个 server */
    private val startLock = Any()

    private const val SERVER_START_TIMEOUT_MS = 10_000L
    private const val SERVER_POLL_INTERVAL_MS = 200L

    private fun prefs() = ksuApp.getSharedPreferences("shizuku_settings", Context.MODE_PRIVATE)

    // ==================== 启动诊断 ====================

    /**
     * Manager 侧启动诊断缓冲。
     *
     * 历史顽疾：server 进程秒崩时 shell 重定向的日志文件可能根本不生成
     * （su 路径不存在 / 嵌套 su 被拒 / 类被混淆等），面板里完全看不到原因。
     * 这里把每次启动尝试的命令、退出码、stderr 全部留在 manager 进程内，
     * 并持久化到 SharedPreferences，面板日志查看器无条件可读。
     */
    private val startDiagnostics = StringBuilder()

    @Synchronized
    private fun logDiag(msg: String) {
        Log.i(TAG, msg)
        startDiagnostics.append(msg).append('\n')
        // 内存缓冲最多保留 64KB，防止长期运行膨胀
        if (startDiagnostics.length > 64 * 1024) {
            startDiagnostics.delete(0, startDiagnostics.length - 32 * 1024)
        }
        // 异步持久化，供崩溃后/跨进程查看
        prefs().edit().putString("shizuku_start_diagnostics", startDiagnostics.toString()).apply()
    }

    /** 读取 manager 侧启动诊断（含历史持久化内容）。 */
    fun getStartDiagnostics(): String {
        val persisted = prefs().getString("shizuku_start_diagnostics", "").orEmpty()
        if (persisted.isNotBlank() && persisted != startDiagnostics.toString()) return persisted
        return startDiagnostics.toString()
    }

    fun isEnabled(): Boolean = prefs().getBoolean(PREF_SHIZUKU_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(PREF_SHIZUKU_ENABLED, enabled).apply()
    }

    /** Shizuku Server 是否已建立可用 Binder。仅检查进程会把卡死进程误判为可用。 */
    fun isServerRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 读取 server 进程的 pid，读不到返回 null。
     * 面板用它展示"进程还活着但 binder 没起来"这类半死状态。
     */
    fun serverPid(): Int? {
        return try {
            val out = ArrayList<String>()
            getRootShell().newJob()
                .add("/system/bin/pidof $SERVER_PROCESS_NAME")
                .to(out, null)
                .exec()
            out.joinToString(" ").trim().split(" ")
                .firstOrNull { it.isNotBlank() }
                ?.toIntOrNull()
        } catch (t: Throwable) {
            Log.w(TAG, "serverPid failed", t)
            null
        }
    }

    /** server 的运行身份：0=root，2000=shell，null=未运行。 */
    fun serverUid(): Int? {
        return try {
            if (!Shizuku.pingBinder()) null else Shizuku.getUid()
        } catch (t: Throwable) {
            null
        }
    }

    /** 通过 root 检查 shizuku_server 进程是否存活。 */
    private fun isServerProcessAlive(): Boolean {
        return try {
            val out = ArrayList<String>()
            val err = ArrayList<String>()
            val result = getRootShell()
                .newJob()
                .add("/system/bin/pidof $SERVER_PROCESS_NAME")
                .to(out, err)
                .exec()
            result.isSuccess && out.isNotEmpty()
        } catch (t: Throwable) {
            Log.e(TAG, "checkServerProcess failed", t)
            false
        }
    }

    private fun killServerProcess() {
        try {
            getRootShell().newJob()
                .add("kill -9 \$(/system/bin/pidof $SERVER_PROCESS_NAME) 2>/dev/null || true")
                .exec()
            Thread.sleep(200L)
        } catch (t: Throwable) {
            Log.w(TAG, "killServerProcess failed", t)
        }
    }

    private fun waitForBinder(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        do {
            if (isServerRunning()) return true
            Thread.sleep(SERVER_POLL_INTERVAL_MS)
        } while (System.currentTimeMillis() < deadline)
        return isServerRunning()
    }

    /**
     * 启动 Shizuku Server。
     *
     * 以 root 身份通过 app_process 运行内置 server（与官方 Shizuku root 模式一致）：
     * - 首选 root (uid 0)：命令具备 root 权限，app_process 处于全局 mount namespace，
     *   config（/data/user_de/0/com.android.shell/shizuku.json）读写正常；
     * - 降级到 shell (uid 2000)：用 -M 进入全局 namespace 以保证 config 可写。
     *
     * @return true 表示 server 已就绪（binder 可达）
     */
    fun start(context: Context): Boolean {
        synchronized(startLock) {
            return startInternal(context)
        }
    }

    private fun startInternal(context: Context): Boolean {
        return try {
            if (isServerRunning()) return true
            if (!waitForRoot(15_000L)) {
                logDiag("[start] failed: root not available within 15s")
                return false
            }
            // A process with no usable binder is a failed or stuck previous launch.
            killServerProcess()
            // 部署降权工具 fpdrop（与 FolkPatch 对齐）。失败不阻塞启动：
            // server 端在 fpdrop 缺失时降级为直接以当前身份执行命令。
            if (!ensureFpDrop()) {
                logDiag("[start] fpdrop deploy failed, continuing without per-app demotion")
            }

            val apkPath = context.applicationInfo.sourceDir
            if (apkPath.isBlank()) {
                logDiag("[start] failed: apk path is blank")
                return false
            }
            val libraryPath = context.applicationInfo.nativeLibraryDir
            // 隐藏管理器（随机包名）场景：编译时 BuildConfig.APPLICATION_ID 与
            // 实际安装包名不一致，server 端的 ServerConstants.MANAGER_APPLICATION_ID
            // 是编译时常量，会导致 server 找不到管理器而退出。
            // 通过 -Dshizuku.manager.packageName 把 context.packageName（实际运行包名）
            // 传入 server，由 ShizukuService.main() 在初始化前覆盖常量。
            val actualPackageName = context.packageName
            val inner = "/system/bin/setsid -d /system/bin/env CLASSPATH=\"$apkPath\" /system/bin/app_process " +
                "-Djava.class.path=\"$apkPath\" " +
                "-Dshizuku.library.path=\"$libraryPath\" " +
                "-Dshizuku.manager.packageName=\"$actualPackageName\" " +
                "/system/bin --nice-name=$SERVER_PROCESS_NAME $SERVER_CLASS " +
                ">$SERVER_START_LOG 2>&1 </dev/null &"

            // 候选启动策略，与 FolkPatch 对齐：
            // - 固定使用 /system/bin/su 绝对路径。KernelSU 的 su 由内核 execve 钩子
            //   提供，文件在磁盘上不存在也能执行；之前用 `command -v su` 探测会
            //   误判为不存在，导致只剩"直接执行"一个候选、一次失败即整体失败。
            // - 首选 root (uid 0)：与官方 Shizuku root 模式一致，命令具备 root 权限；
            // - 降级 shell (uid 2000)：-M 进入全局 mount namespace 保证 config 可写；
            // - 动态解析到的 su 路径与裸 root shell 直跑作为额外兜底。
            val suPath = resolveSuPath()
            logDiag("[start] resolved su path: ${suPath ?: "<none>"} (not authoritative, /system/bin/su is still tried)")

            val candidates = buildList {
                add("/system/bin/su -c '$inner'")
                add("/system/bin/su 2000 -M -c '$inner'")
                add("/system/bin/su -M 2000 -c '$inner'")
                add("/system/bin/su 2000 -c '$inner'")
                add("/system/bin/su - 2000 -c '$inner'")
                if (suPath != null && suPath != "/system/bin/su") {
                    add("$suPath -c '$inner'")
                    add("$suPath 2000 -M -c '$inner'")
                }
                add(inner)
            }
            for ((index, cmd) in candidates.withIndex()) {
                try {
                    getRootShell().newJob()
                        .add("/system/bin/rm -f $SERVER_START_LOG")
                        .exec()
                    val out = ArrayList<String>()
                    val err = ArrayList<String>()
                    val result = getRootShell().newJob().add(cmd).to(out, err).exec()
                    logDiag(
                        "[start] attempt #${index + 1} exit=${result.code} " +
                            "out=${out.joinToString()} err=${err.joinToString()}"
                    )
                    if (!result.isSuccess) continue
                    if (waitForBinder(SERVER_START_TIMEOUT_MS)) {
                        logDiag("[start] attempt #${index + 1} succeeded, binder is ready")
                        // 恢复管理器做过、但可能因 shizuku.json 被删/坏掉的
                        // 「降级为 shell」分权记录；普通授权仍以 server 配置为准。
                        reapplyShellOnlyBackup()
                        return true
                    }
                    // binder 未就绪：把 server 侧日志文件内容抓回来，秒崩也能看到原因
                    val serverLog = readLogFileViaRoot()
                    logDiag(
                        "[start] attempt #${index + 1} produced no usable binder; " +
                            "server log: ${serverLog.ifBlank { "<empty>" }}"
                    )
                    killServerProcess()
                } catch (t: Throwable) {
                    logDiag("[start] attempt #${index + 1} crashed: ${t.message}")
                    killServerProcess()
                }
            }
            logDiag("[start] failed: no launch strategy produced a usable binder")
            // 全部失败时附一份 logcat 摘要进诊断：ART abort / SELinux denial 只在
            // 系统日志里可见，面板"服务日志"视图可直接看到，不用切 Logcat 来源。
            val logcatSnapshot = getLogcat()
            if (logcatSnapshot.isNotBlank()) {
                logDiag("[start] recent logcat snapshot:\n$logcatSnapshot")
            }
            false
        } catch (t: Throwable) {
            logDiag("[start] failed with exception: ${t.message}")
            killServerProcess()
            false
        }
    }

    /**
     * 部署降权工具 fpdrop 到 /data/local/tmp（与 FolkPatch 对齐）。
     * 用 base64 经内存直写，避免 root shell 读取 app 私有目录被 SELinux 拒绝。
     */
    private fun ensureFpDrop(): Boolean {
        return try {
            val bytes = ksuApp.assets.open("fpdrop").readBytes()
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val result = getRootShell().newJob()
                .add("mkdir -p /data/local/tmp")
                .add("echo '$b64' | base64 -d > /data/local/tmp/fpdrop")
                .add("chmod 755 /data/local/tmp/fpdrop")
                .exec()
            if (result.isSuccess) {
                Log.i(TAG, "fpdrop deployed (${bytes.size} bytes)")
            } else {
                Log.w(TAG, "ensureFpDrop failed: ${result.err.joinToString()}")
            }
            result.isSuccess
        } catch (t: Throwable) {
            Log.w(TAG, "ensureFpDrop crashed", t)
            false
        }
    }

    /** 在 root shell 里解析 su 的实际路径；找不到返回 null。仅作补充候选，
     *  不作为 /system/bin/su 是否可用的判据（KernelSU 的 su 由内核钩子提供，
     *  磁盘上没有文件，command -v 探测不到）。 */
    private fun resolveSuPath(): String? {
        return try {
            val out = ArrayList<String>()
            getRootShell().newJob()
                .add("command -v su || which su")
                .to(out, null)
                .exec()
            out.firstOrNull { it.isNotBlank() }?.trim()
        } catch (t: Throwable) {
            Log.w(TAG, "resolveSuPath failed", t)
            null
        }
    }

    /** 等待 root 可用（开机早期 root shell 可能尚未就绪）。 */
    fun waitForRoot(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                if (getRootShell().isRoot) return true
            } catch (t: Throwable) {
                Log.w(TAG, "root not ready", t)
            }
            try {
                Thread.sleep(500L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return try {
            getRootShell().isRoot
        } catch (t: Throwable) {
            false
        }
    }

    /** 停止 Shizuku Server。优先走 Manager 通道优雅退出，再以 root 强杀兜底。 */
    fun stop(): Boolean {
        return try {
            if (Shizuku.pingBinder()) {
                try {
                    Shizuku.exit()
                } catch (t: Throwable) {
                    Log.w(TAG, "Shizuku.exit() failed, falling back to kill", t)
                }
                if (waitStopped()) return true
            }
            getRootShell().newJob()
                .add("kill -9 \$(/system/bin/pidof $SERVER_PROCESS_NAME) 2>/dev/null || true")
                .exec()
            waitStopped()
        } catch (t: Throwable) {
            Log.e(TAG, "stop failed", t)
            false
        }
    }

    /** 轮询等待 server 完全停止，最多 5 秒。 */
    private fun waitStopped(): Boolean {
        repeat(20) {
            Thread.sleep(250L)
            if (!isServerRunning() && !isServerProcessAlive()) return true
        }
        Log.w(TAG, "stop timed out waiting for server to exit")
        return false
    }

    /** 最近一次 getApplications 失败的原因；成功时清空。 */
    @Volatile
    var lastAppsError: String? = null
        private set

    /** Returns Shizuku-compatible applications exposed by the embedded server. */
    fun getApplications(): List<PackageInfo>? {
        if (!isServerRunning()) return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(-1)
            Shizuku.getBinder()!!.transact(ServerConstants.BINDER_TRANSACTION_getApplications, data, reply, 0)
            reply.readException()
            @Suppress("UNCHECKED_CAST")
            val list = (ParcelableListSlice.CREATOR.createFromParcel(reply)
                as ParcelableListSlice<PackageInfo>).list.orEmpty()
            lastAppsError = null
            list
        } catch (t: Throwable) {
            Log.e(TAG, "getApplications failed", t)
            // 把原因留给界面：列表为空时面板能直接说明是「binder 调用失败」
            // 还是「server 端没有匹配到应用」，否则只能靠猜。
            lastAppsError = "${t.javaClass.simpleName}: ${t.message}"
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    fun isAllowed(uid: Int): Boolean {
        return try {
            (Shizuku.getFlagsForUid(uid, MASK_PERMISSION) and FLAG_ALLOWED) != 0
        } catch (t: Throwable) {
            Log.e(TAG, "isAllowed failed for uid $uid", t)
            false
        }
    }

    fun setAllowed(uid: Int, allowed: Boolean) {
        if (!isServerRunning()) {
            throw IllegalStateException("Shizuku service is not running")
        }
        Shizuku.updateFlagsForUid(uid, MASK_PERMISSION, if (allowed) FLAG_ALLOWED else 0)
    }

    /** server 是否以 root (uid 0) 运行。 */
    /**
     * 清空授权记录并重启 server。
     *
     * 用途：shizuku.json 被删过、或被外部工具改坏之后，客户端会握着陈旧的
     * 授权判断（binder 已在，不再重新请求），表现为“面板里一个应用都没有，
     * 应用也用不了权限”。删掉配置文件再重启，客户端下次启动就会重新走
     * requestPermission()。
     *
     * 注意：这会清掉**所有**应用的历史授权，需要重新授权一遍。
     */
    fun resetPermissions(context: Context): Boolean {
        return try {
            clearShellOnlyBackup()
            // server 以 root/shell 身份运行，配置文件在 shell 的 de 目录。
            val file = "/data/user_de/0/com.android.shell/shizuku.json"
            val out = ArrayList<String>()
            val err = ArrayList<String>()
            getRootShell().newJob()
                .add("rm -f $file")
                .to(out, err)
                .exec()
            Log.i(TAG, "resetPermissions: removed $file (out=$out err=$err)")

            stop()
            start(context)
        } catch (t: Throwable) {
            Log.w(TAG, "resetPermissions failed", t)
            false
        }
    }

    fun isRootServer(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.getUid() == 0
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 分权控制：该 uid 的应用是否降级为 shell (uid 2000) 执行。
     * 仅当 server 以 root 运行时才有区分意义；shell 模式下所有命令天然是 shell 权限。
     */
    fun getShellOnly(uid: Int): Boolean {
        if (!Shizuku.pingBinder()) return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(uid)
            Shizuku.getBinder()!!.transact(ServerConstants.BINDER_TRANSACTION_getShellOnly, data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (t: Throwable) {
            Log.e(TAG, "getShellOnly failed", t)
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    fun setShellOnly(uid: Int, shellOnly: Boolean) {
        if (transactSetShellOnly(uid, shellOnly)) {
            rememberShellOnly(uid, shellOnly)
        }
    }

    private fun transactSetShellOnly(uid: Int, shellOnly: Boolean): Boolean {
        if (!Shizuku.pingBinder()) return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(uid)
            data.writeInt(if (shellOnly) 1 else 0)
            Shizuku.getBinder()!!.transact(ServerConstants.BINDER_TRANSACTION_setShellOnly, data, reply, 0)
            reply.readException()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "setShellOnly failed", t)
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 「降级为 shell」的 uid 集合在管理器侧留一份备份。
     *
     * 真正的权威仍然是 server 的 shizuku.json；但该文件属于 shell 用户、目录
     * 与权限都在系统侧，硬重启/重装 shell 环境后可能被清掉。分权开关是用户
     * 在管理器里做的选择，丢一次会很难受，所以这里额外记一份，server 启动
     * 后重新下发。普通允许/拒绝授权不在这里备份，避免覆盖客户端主动请求。
     */
    private fun rememberShellOnly(uid: Int, shellOnly: Boolean) {
        val current = prefs().getStringSet(PREF_SHELL_ONLY_UIDS, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        val changed = if (shellOnly) {
            current.add(uid.toString())
        } else {
            current.remove(uid.toString())
        }
        if (changed) {
            prefs().edit().putStringSet(PREF_SHELL_ONLY_UIDS, current).commit()
        }
    }

    private fun clearShellOnlyBackup() {
        prefs().edit().remove(PREF_SHELL_ONLY_UIDS).commit()
    }

    private fun reapplyShellOnlyBackup() {
        val uids = prefs().getStringSet(PREF_SHELL_ONLY_UIDS, emptySet()).orEmpty()
        for (raw in uids) {
            val uid = raw.toIntOrNull() ?: continue
            if (!transactSetShellOnly(uid, true)) {
                Log.w(TAG, "reapply shellOnly failed for uid $uid")
            }
        }
    }

    // ==================== Log reading ====================

    private const val SERVER_LOG_FILE = "/data/user_de/0/com.android.shell/shizuku_ksu.log"
    private const val SERVER_LOG_FILE_BACKUP = "/data/user_de/0/com.android.shell/shizuku_ksu.log.1"

    private val LOGCAT_TAGS = arrayOf(
        "Service", "ConfigManager", "ClientManager", "UserServiceManager",
        "ShizukuService", "Starter", "AppProcess",
    )

    fun getServerLog(): String {
        if (Shizuku.pingBinder()) {
            val viaBinder = getLogViaBinder()
            if (viaBinder != null) return viaBinder
        }
        return readLogFileViaRoot()
    }

    private fun getLogViaBinder(): String? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            Shizuku.getBinder()!!.transact(ServerConstants.BINDER_TRANSACTION_getLog, data, reply, 0)
            reply.readException()
            reply.readString().orEmpty()
        } catch (t: Throwable) {
            Log.e(TAG, "getLog via binder failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * binder 不可达时的回退读取：manager 侧启动诊断 + server 持久化日志文件。
     * 诊断在最前面——进程秒崩时文件可能为空，诊断里一定有原因。
     */
    private fun readLogFileViaRoot(): String {
        val diag = getStartDiagnostics()
        val fileLog = try {
            val out = ArrayList<String>()
            val err = ArrayList<String>()
            getRootShell().newJob()
                .add(
                    "cat $SERVER_START_LOG 2>/dev/null; " +
                        "cat $SERVER_LOG_FILE_BACKUP 2>/dev/null; " +
                        "cat $SERVER_LOG_FILE 2>/dev/null"
                )
                .to(out, err)
                .exec()
            out.joinToString("\n")
        } catch (t: Throwable) {
            Log.e(TAG, "readLogFileViaRoot failed", t)
            ""
        }
        return buildString {
            if (diag.isNotBlank()) {
                append("===== 启动诊断（Manager 侧） =====\n")
                append(diag).append('\n')
            }
            if (fileLog.isNotBlank()) {
                append("===== 服务端日志 =====\n")
                append(fileLog)
            }
        }
    }

    fun getLogcat(): String {
        return try {
            val out = ArrayList<String>()
            val err = ArrayList<String>()
            val filter = LOGCAT_TAGS.joinToString(" ") { "$it:V" }
            getRootShell().newJob()
                .add("logcat -d -v time -t 2000 $filter *:S 2>/dev/null")
                .to(out, err)
                .exec()
            out.joinToString("\n")
        } catch (t: Throwable) {
            Log.e(TAG, "getLogcat failed", t)
            ""
        }
    }

    fun clearServerLog(): Boolean {
        startDiagnostics.clear()
        prefs().edit().remove("shizuku_start_diagnostics").apply()
        var cleared = false
        if (Shizuku.pingBinder()) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
                Shizuku.getBinder()!!.transact(ServerConstants.BINDER_TRANSACTION_clearLog, data, reply, 0)
                reply.readException()
                cleared = true
            } catch (t: Throwable) {
                Log.e(TAG, "clearLog via binder failed", t)
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
        // 启动日志（/data/local/tmp/shizuku_ksu.log）由 shell 重定向产生，
        // server 侧 clearLog 管不到它；无论 binder 是否可达都统一经 root 删除，
        // 否则面板上点"清除"后旧的启动日志仍会重新出现。
        return try {
            getRootShell().newJob()
                .add("rm -f $SERVER_START_LOG $SERVER_LOG_FILE $SERVER_LOG_FILE_BACKUP")
                .exec()
                .isSuccess || cleared
        } catch (t: Throwable) {
            Log.e(TAG, "clearServerLog via root failed", t)
            cleared
        }
    }
}
