package me.diksu.ultra.data.zygisk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.diksu.ultra.ui.util.getKsuDaemonPath
import me.diksu.ultra.ui.util.getRootShell
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 注入状态。
 *
 * 这是整个页面最要紧的一个字段。**`UNVERIFIED` 不等于成功** ——
 * 它只说明「没有可信的当前状态」（没有状态文件、boot_id 对不上、
 * 监控进程已经不在）。界面绝不能把它渲染成「已启用」。
 *
 * `PARTIAL` 同理：一个 ABI 注入成功、另一个没有，也不叫成功。
 */
enum class InjectionState {
    /** 已确认：每个受支持的 ABI 都完成了注入，且进程身份核对通过。 */
    INJECTED,

    /** 库注入成功，但模块一个都没加载起来 —— 对用户来说等于没生效。 */
    MODULES_FAILED,

    /** 部分成功：只有一部分 ABI 注入了。 */
    PARTIAL,

    /** 进行中：监控已就绪，但 zygote 还没确认。 */
    STARTING,

    /** 失败：监控退出、就绪超时，或守护进程不在了。 */
    FAILED,

    /** 未验证：没有可信状态。**不代表成功。** */
    UNVERIFIED,
    ;

    /**
     * 是否可以对用户说「生效了」。
     *
     * 注意 [MODULES_FAILED] 不算：库注入进去了但模块没加载起来，
     * 用户看到的效果就是「没作用」。这种情况必须显式说出来。
     */
    val isConfirmed: Boolean get() = this == INJECTED

    companion object {
        fun parse(raw: String?): InjectionState = when (raw?.trim()?.lowercase()) {
            "injected" -> INJECTED
            "modules_failed" -> MODULES_FAILED
            "partial" -> PARTIAL
            "starting" -> STARTING
            "failed" -> FAILED
            // 认不出来的值一律当未验证。宁可说不知道，也不能猜成成功。
            else -> UNVERIFIED
        }
    }
}

/** 单个 ABI 的注入情况。 */
data class AbiStatus(
    val supported: Boolean,
    val daemonRunning: Boolean,
    val injected: Boolean,
    val reason: String,
    /** zygote 要求的模块数；null = 还没上报（不是 0）。 */
    val modulesRequested: Int?,
    /** 真正 dlopen 成功的模块数；null = 还没上报。 */
    val modulesLoaded: Int?,
)

/** 引擎运行时状态（`state.json` 校验过之后的结果）。 */
data class ZygiskRuntime(
    val ready: Boolean,
    val tracingState: Int,
    val reason: String,
    val abis: Map<String, AbiStatus>,
) {
    companion object {
        fun parse(json: JSONObject?): ZygiskRuntime? {
            if (json == null || json.isNull("ready")) return null
            val abis = mutableMapOf<String, AbiStatus>()
            // 用显式非空局部变量而不是 `array?.keys()?.forEach { array... }`：
            // 后者在闭包里对可空值做智能转换不可靠，编译期就可能报
            // "only safe calls are allowed on a nullable receiver"。
            val abisJson = json.optJSONObject("abis")
            if (abisJson != null) {
                abisJson.keys().forEach { key ->
                    val item = abisJson.optJSONObject(key) ?: return@forEach
                    abis[key] = AbiStatus(
                        supported = item.optBoolean("supported", false),
                        daemonRunning = item.optBoolean("daemon_running", false),
                        injected = item.optBoolean("injected", false),
                        reason = item.optString("reason").orEmpty(),
                        // 必须先判 isNull：optInt 对 null 返回 0，而 0 在这里
                        // 是一个有意义的值（「要求加载 0 个」）。把「没上报」
                        // 读成 0 会让界面把「不知道」显示成「加载失败」。
                        modulesRequested = if (item.isNull("modules_requested")) {
                            null
                        } else {
                            item.optInt("modules_requested")
                        },
                        modulesLoaded = if (item.isNull("modules_loaded")) {
                            null
                        } else {
                            item.optInt("modules_loaded")
                        },
                    )
                }
            }
            return ZygiskRuntime(
                ready = json.optBoolean("ready", false),
                tracingState = json.optInt("tracing_state", 0),
                reason = json.optString("reason").orEmpty(),
                abis = abis,
            )
        }
    }
}

/** 引擎安装状态。 */
data class EngineStatus(
    val installedVersion: String?,
    val matchesEmbedded: Boolean?,
    val canInstall: Boolean,
) {
    /** 缩短显示的版本号（sha256）。 */
    val shortVersion: String?
        get() = installedVersion?.let {
            if (it.length <= 16) it else "${it.take(8)}…${it.takeLast(6)}"
        }
}

/** denylist 策略，与引擎里的 `enum DenylistPolicy` 一一对应。 */
enum class DenylistPolicy(val wire: String) {
    /** 勾选的应用既不被注入、也回退挂载。最强的隐藏。 */
    ENFORCED("enforced"),

    /** 只回退挂载，仍然注入（模块还能作用于它）。 */
    UNMOUNT_ONLY("unmount_only"),

    /** 完全忽略 denylist。 */
    DISABLED("disabled"),
    ;

    companion object {
        fun parse(raw: String?): DenylistPolicy =
            entries.firstOrNull { it.wire == raw } ?: ENFORCED
    }
}

/** 引擎设置。改动都是下次开机生效（引擎在 daemon 启动时读配置）。 */
data class ZygiskSettings(
    val policy: DenylistPolicy,
    val nonrootAsDenylist: Boolean,
    val logToKernel: Boolean,
    val anonymousMemory: Boolean,
) {
    companion object {
        fun parse(text: String): ZygiskSettings {
            val json = JSONObject(text)
            return ZygiskSettings(
                policy = DenylistPolicy.parse(json.optString("denylist_policy")),
                nonrootAsDenylist = json.optBoolean("nonroot_as_denylist", false),
                logToKernel = json.optBoolean("log_to_kernel", false),
                anonymousMemory = json.optBoolean("anonymous_memory", true),
            )
        }
    }
}

/** 引擎会加载的一个 Zygisk 模块。 */
data class ZygiskModule(
    val id: String,
    val name: String,
    val abis: List<String>,
)

/**
 * `ksud zygisk status --json` 的完整结果。
 *
 * 几个字段的关系容易搞混，这里写清楚：
 *
 * - [enabled]：**下次开机**要不要启动内置引擎。它是配置，不是当前状态。
 * - [injectionState]：**本次开机**实际注入成什么样。它是事实。
 * - [engineAvailable]：引擎文件在不在、可不可执行。
 * - [externalProviders]：检测到的外部 Zygisk 实现。非空时内置引擎会**让位**。
 * - [startupBlocked]：开机守卫是否已 latch（连续失败太多次，停止自动重试）。
 *
 * 这五件事互相独立。最常见的一种误读是把 [enabled] 当成「现在生效了」——
 * 界面必须避免这种暗示。
 */
data class ZygiskStatus(
    val enabled: Boolean,
    val engineAvailable: Boolean,
    val enableBlockers: List<String>,
    val externalProviders: List<String>,
    val injectionState: InjectionState,
    /** 模块加载状态：loaded / partial / failed / none / unverified。 */
    val modulesState: String,
    val rebootRequired: Boolean?,
    val runtime: ZygiskRuntime?,
    val engine: EngineStatus,
    val modules: List<ZygiskModule>,
    val startupFailures: Int,
    val startupBlocked: Boolean,
    val startupFailureCode: String?,
    val startupFailureDetail: String?,
    val startupGeneration: Long,
) {
    /** 引擎被外部实现顶掉了：这时内置引擎不该显示任何注入状态。 */
    val steppedAside: Boolean get() = externalProviders.isNotEmpty()

    /** 有阻断项时不能启用。 */
    val canEnable: Boolean get() = enableBlockers.isEmpty()

    companion object {
        fun parse(text: String): ZygiskStatus {
            val json = JSONObject(text)

            fun readBlockers(): List<String> {
                val array: JSONArray = json.optJSONArray("enable_blockers") ?: return emptyList()
                return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
            }

            fun readProviders(): List<String> {
                val array: JSONArray = json.optJSONArray("external_providers") ?: return emptyList()
                return (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
            }

            fun readModules(): List<ZygiskModule> {
                val array: JSONArray = json.optJSONArray("modules") ?: return emptyList()
                return (0 until array.length()).mapNotNull { i ->
                    val item = array.optJSONObject(i) ?: return@mapNotNull null
                    val abis = mutableListOf<String>()
                    item.optJSONArray("abis")?.let { list ->
                        (0 until list.length()).forEach { abis.add(list.optString(it)) }
                    }
                    ZygiskModule(
                        id = item.optString("id"),
                        name = item.optString("name").ifBlank { item.optString("id") },
                        abis = abis,
                    )
                }
            }

            val engineJson = json.optJSONObject("engine")

            return ZygiskStatus(
                enabled = json.optBoolean("enabled", false),
                engineAvailable = json.optBoolean("engine_available", false),
                enableBlockers = readBlockers(),
                externalProviders = readProviders(),
                injectionState = InjectionState.parse(json.optString("injection_state")),
                modulesState = json.optString("modules_state").ifBlank { "unverified" },
                // 必须先判 isNull：optBoolean 对 JSON null 返回 false，
                // 会把「不知道」读成「不需要重启」。同一个坑在
                // EnvCheckResult.exposed 与 DynamicManagerState.kernelError
                // 上各踩过一次，这里提前防住。
                rebootRequired = if (json.isNull("reboot_required")) {
                    null
                } else {
                    json.optBoolean("reboot_required", false)
                },
                runtime = ZygiskRuntime.parse(json.optJSONObject("runtime")),
                engine = EngineStatus(
                    installedVersion = if (engineJson == null || engineJson.isNull("installed_version")) {
                        null
                    } else {
                        engineJson.optString("installed_version").takeIf(String::isNotBlank)
                    },
                    matchesEmbedded = if (engineJson == null || engineJson.isNull("matches_embedded_assets")) {
                        null
                    } else {
                        engineJson.optBoolean("matches_embedded_assets", false)
                    },
                    canInstall = engineJson?.optBoolean("can_install", false) ?: false,
                ),
                modules = readModules(),
                startupFailures = json.optInt("startup_failures", 0),
                startupBlocked = json.optBoolean("startup_blocked", false),
                // 同上：这两个都可能是 null，不能直接 optString。
                startupFailureCode = if (json.isNull("startup_failure_code")) {
                    null
                } else {
                    json.optString("startup_failure_code").takeIf(String::isNotBlank)
                },
                startupFailureDetail = if (json.isNull("startup_failure_detail")) {
                    null
                } else {
                    json.optString("startup_failure_detail").takeIf(String::isNotBlank)
                },
                startupGeneration = json.optLong("startup_generation", 0L),
            )
        }
    }
}

/**
 * 调 `ksud zygisk` 读写内置 Zygisk 的状态。
 *
 * 所有改动都是**下次开机生效**，页面上的文案必须说清楚这一点：
 * 用户点完开关不会立刻看到注入状态变化，假装它立刻生效只会让人困惑。
 */
class ZygiskRepository {

    suspend fun read(): Result<ZygiskStatus> = withContext(Dispatchers.IO) {
        val output = execute("zygisk status --json")
        val json = runCatching { JSONObject(output) }.getOrNull()
            ?: return@withContext Result.failure(
                IllegalStateException("输出不是 JSON：${output.take(160)}"),
            )
        if (!json.optBoolean("ok", false)) {
            val message = if (json.isNull("error")) "读取失败" else json.optString("error")
            return@withContext Result.failure(IllegalStateException(message.ifBlank { "读取失败" }))
        }
        runCatching { ZygiskStatus.parse(output) }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(IllegalStateException("解析失败：${it.message}")) },
        )
    }

    /** 为下次开机启用。引擎缺失或守卫已 latch 时会失败并给出原因。 */
    suspend fun enable(): Result<String> = withContext(Dispatchers.IO) {
        runWithOutput("zygisk enable")
    }

    /** 为下次开机关闭。不会停止已经在运行的监控进程。 */
    suspend fun disable(): Result<String> = withContext(Dispatchers.IO) {
        runWithOutput("zygisk disable")
    }

    /** 清除启动失败 latch。不启用、也不立刻注入。 */
    suspend fun resetFailures(): Result<String> = withContext(Dispatchers.IO) {
        runWithOutput("zygisk reset-failures")
    }

    /**
     * 恢复：装回缺失的引擎并重新启用，下次开机生效。
     *
     * 这是守卫 latch 之后给用户的唯一出路 —— 没有它，用户只能重刷内核模块。
     */
    suspend fun recover(): Result<String> = withContext(Dispatchers.IO) {
        runWithOutput("zygisk recover")
    }

    /** 只安装引擎，不改 provider 选择。 */
    suspend fun installEngine(): Result<String> = withContext(Dispatchers.IO) {
        runWithOutput("zygisk install-engine")
    }

    /** 停止引擎并删除已安装的引擎文件。 */
    suspend fun uninstallEngine(): Result<String> = withContext(Dispatchers.IO) {
        runWithOutput("zygisk uninstall-engine")
    }

    /** 读引擎设置。 */
    suspend fun readSettings(): Result<ZygiskSettings> = withContext(Dispatchers.IO) {
        val output = execute("zygisk settings --json")
        val json = runCatching { JSONObject(output) }.getOrNull()
            ?: return@withContext Result.failure(
                IllegalStateException("输出不是 JSON：${output.take(160)}"),
            )
        if (!json.optBoolean("ok", false)) {
            val message = if (json.isNull("error")) "读取设置失败" else json.optString("error")
            return@withContext Result.failure(IllegalStateException(message))
        }
        runCatching { ZygiskSettings.parse(output) }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(IllegalStateException("解析设置失败：${it.message}")) },
        )
    }

    /**
     * 改一项或多项设置。
     *
     * 每一项单独传，没传的保持原值 —— 界面上改一个开关不该把其它设置重置。
     */
    suspend fun writeSettings(
        policy: DenylistPolicy? = null,
        nonrootAsDenylist: Boolean? = null,
        logToKernel: Boolean? = null,
        anonymousMemory: Boolean? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        val parts = mutableListOf("zygisk", "settings")
        policy?.let { parts.add("--denylist"); parts.add(it.wire) }
        nonrootAsDenylist?.let { parts.add("--nonroot-as-denylist"); parts.add(it.toString()) }
        logToKernel?.let { parts.add("--log-to-kernel"); parts.add(it.toString()) }
        anonymousMemory?.let { parts.add("--anonymous-memory"); parts.add(it.toString()) }
        runWithOutput(parts.joinToString(" "))
    }

    /**
     * 跑一条改动命令，返回它的输出（给用户看具体版本号/提示）。
     *
     * 注意：命令失败时 ksud 会把原因写进 stderr 并以非零退出，
     * 这里把 stderr 也收集起来，不要吞掉。
     */
    private fun runWithOutput(args: String): Result<String> {
        val shell = getRootShell()
        val invocation = "${getKsuDaemonPath()} $args"
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val future = shell.newJob().add(invocation).to(out, err).enqueue()
        val result = runCatching { future.get(30, TimeUnit.SECONDS) }
            .getOrElse {
                future.cancel(false)
                return Result.failure(IllegalStateException("命令超时（30 秒）"))
            }
        val stdout = out.joinToString("\n").trim()
        val stderr = err.joinToString("\n").trim()
        return if (result.isSuccess) {
            Result.success(stdout)
        } else {
            // 失败时优先报 stderr，再退回 stdout，最后给一句兜底。
            Result.failure(IllegalStateException(stderr.ifBlank { stdout }.ifBlank { "命令失败" }))
        }
    }

    private fun execute(args: String): String {
        val shell = getRootShell()
        val invocation = "${getKsuDaemonPath()} $args"
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val future = shell.newJob().add(invocation).to(out, err).enqueue()
        val result = runCatching { future.get(30, TimeUnit.SECONDS) }
            .getOrElse {
                future.cancel(false)
                return ""
            }
        val text = out.joinToString("\n").trim()
        if (text.isEmpty() && !result.isSuccess) {
            return err.joinToString("\n").trim()
        }
        return text
    }
}
