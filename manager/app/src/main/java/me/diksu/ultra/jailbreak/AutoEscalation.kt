package me.diksu.ultra.jailbreak

import android.content.Context
import android.util.Log
import me.diksu.ultra.R
import me.diksu.ultra.data.repository.SettingsRepositoryImpl
import me.diksu.ultra.ksuApp
import me.diksu.ultra.exploit.synopt.SynOptRunner
import me.diksu.ultra.exploit.ghostkey.GhostKeyRunner
import me.diksu.ultra.exploit.umh.UmhRunner
import me.diksu.ultra.ui.util.DirtyFragExploit
import me.diksu.ultra.ui.util.JailbreakExploit
import me.diksu.ultra.ui.util.rootAvailable

/**
 * 自动提权并越狱（4.0 重写）。
 *
 * 3.x 的"自动越狱"只有一个布尔开关，实现是开机时拉起一个 **空的**
 * [me.diksu.ultra.magica.MagicaService]（`onBind` 之外没有任何逻辑），
 * 于是开关拨了也不会发生任何事情。
 *
 * 4.0 改成真正的编排器：
 * - 用户可选**启用哪些提权方式**，并决定**尝试顺序**；
 * - 开机（或手动触发）时按顺序逐个尝试，第一个成功即停；
 * - 每次尝试都记录结果，面板里能看到"上一次是谁成功的、失败的原因是什么"。
 *
 * 目前可编排的方式：
 * - [METHOD_GHOSTLOCK]：ghostlock（CVE 链，按内核构建号定制，链条最短）
 * - [METHOD_DIRTYFRAG]：DirtyFrag（页缓存写，覆盖更广）
 *
 * 顺序保存在 [PREFS] 里，未列出的方式视为禁用。
 */
object AutoEscalation {
    private const val TAG = "AutoEscalation"

    /** 与 [SettingsRepositoryImpl.autoJailbreak] 共用同一份设置存储。 */
    private const val PREFS = "settings"

    const val METHOD_GHOSTKEY = "ghostkey"
    const val METHOD_GHOSTLOCK = "ghostlock"
    const val METHOD_DIRTYFRAG = "dirtyfrag"
    const val METHOD_SYNOPT = "synopt"
    const val METHOD_UMH = "umh"

    private const val KEY_ORDER = "auto_escalation_order"
    private const val KEY_LAST_AT = "auto_escalation_last_at"
    private const val KEY_LAST_OK = "auto_escalation_last_ok"
    private const val KEY_LAST_METHOD = "auto_escalation_last_method"
    private const val KEY_LAST_DETAIL = "auto_escalation_last_detail"
    private const val KEY_LAST_BOOT_ID = "auto_escalation_last_boot_id"
    private const val KEY_FAIL_STREAK = "auto_escalation_fail_streak"

    /*
     * 崩溃循环保护。
     *
     * 提权链会往内核里写东西：写错了就是 kernel panic，设备直接重启 ——
     * 下面的 run() 根本没机会执行到"失败计数 +1"那一行。于是每次开机
     * boot_id 都变了、`KEY_LAST_BOOT_ID` 也对不上，自动提权会再跑一遍，
     * 再 panic 一次，无限循环，直到 Android 的 RescueParty 跳出来把设备
     * 送去"系统修复"。
     *
     * 所以不能只在正常返回时记账：必须在**动手之前**把"正在尝试"落盘，
     * 用 commit() 而不是 apply()，保证 panic 前那一笔已经写进文件。
     * 下次开机看到这笔残留、且 boot_id 已经变了，就说明上次是崩掉的。
     */
    private const val KEY_IN_FLIGHT = "auto_escalation_in_flight"
    private const val KEY_IN_FLIGHT_BOOT = "auto_escalation_in_flight_boot"
    private const val KEY_IN_FLIGHT_METHOD = "auto_escalation_in_flight_method"
    private const val KEY_IN_FLIGHT_STAGE = "auto_escalation_in_flight_stage"
    private const val KEY_CRASH_STREAK = "auto_escalation_crash_streak"
    private const val KEY_LAST_CRASH = "auto_escalation_last_crash"

    /**
     * 连续崩这么多次就自动关掉自动提权。
     *
     * 一次可能是偶发（内存压力、别的模块），两次都崩在同一步基本就是这条链
     * 在这台设备上不通，再跑只会继续把设备拖进重启循环。
     */
    private const val MAX_CRASH_STREAK = 2

    /** 全部已知方式，顺序即默认优先级。 */
    /**
     * SynOpt 暂时不在自动提权里。
     *
     * 它会开 VpnService、喷几百个 user key、在竞态里反复发包；在写原语没有
     * 验证过之前，让它在每次开机时自动跑只会放大风险（用户实测出现重启循环）。
     * 只能从弹窗手动触发。
     */
    val ALL_METHODS: List<String> =
        listOf(METHOD_GHOSTKEY, METHOD_GHOSTLOCK, METHOD_DIRTYFRAG, METHOD_UMH)

    private fun releaseOf(): String = runCatching { android.system.Os.uname().release }.getOrDefault("")

    fun label(method: String): String = when (method) {
        METHOD_GHOSTKEY -> "GhostKey"
        METHOD_GHOSTLOCK -> "ghostlock"
        METHOD_DIRTYFRAG -> "DirtyFrag"
        METHOD_SYNOPT -> "SynOpt"
        METHOD_UMH -> "UMH"
        else -> method
    }

    fun description(method: String): String = when (method) {
        METHOD_GHOSTKEY -> ksuApp.getString(R.string.ae2_desc_ghostkey)
        METHOD_GHOSTLOCK -> ksuApp.getString(R.string.ae2_desc_ghostlock)
        METHOD_DIRTYFRAG -> ksuApp.getString(R.string.ae2_desc_dirtyfrag)
        METHOD_SYNOPT -> ksuApp.getString(R.string.ae2_desc_synopt)
        METHOD_UMH -> ksuApp.getString(R.string.ae2_desc_umh)
        else -> ""
    }

    private fun prefs() = ksuApp.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 总开关，与设置页里那个"自动提权并越狱"是同一个。 */
    var enabled: Boolean
        get() = SettingsRepositoryImpl().autoJailbreak
        set(value) {
            SettingsRepositoryImpl().autoJailbreak = value
        }

    /** 用户选中的方式，按尝试顺序排列；空表示一种都没选。 */
    var order: List<String>
        get() {
            val raw = prefs().getString(KEY_ORDER, null)
                ?: return ALL_METHODS
            val parsed = raw.split(",").map { it.trim() }.filter { it in ALL_METHODS }
            // 全都失效时退回默认顺序，避免用户升级后一个方式都不剩。
            return parsed.ifEmpty { ALL_METHODS }
        }
        set(value) {
            val cleaned = value.filter { it in ALL_METHODS }.distinct()
            prefs().edit().putString(KEY_ORDER, cleaned.joinToString(",")).apply()
        }

    data class LastAttempt(
        val atMillis: Long,
        val success: Boolean,
        val method: String,
        val detail: String,
    )

    fun lastAttempt(): LastAttempt? {
        val at = prefs().getLong(KEY_LAST_AT, 0L)
        if (at <= 0L) return null
        return LastAttempt(
            atMillis = at,
            success = prefs().getBoolean(KEY_LAST_OK, false),
            method = prefs().getString(KEY_LAST_METHOD, "").orEmpty(),
            detail = prefs().getString(KEY_LAST_DETAIL, "").orEmpty(),
        )
    }

    private fun record(success: Boolean, method: String, detail: String) {
        prefs().edit()
            .putLong(KEY_LAST_AT, System.currentTimeMillis())
            .putBoolean(KEY_LAST_OK, success)
            .putString(KEY_LAST_METHOD, method)
            .putString(KEY_LAST_DETAIL, detail)
            .apply()
    }

    /** 连续失败到这个次数就不再自动尝试，避免每次开机都去捅内核。 */
    private const val MAX_FAIL_STREAK = 3

    /** 当前这次开机的标识（重启后会变）。读不到时返回空串。 */
    fun bootId(): String = runCatching {
        java.io.File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrDefault("")

    /**
     * 开机时是否应该跳过自动提权；返回非 null 表示"跳过"并给出原因。
     *
     * 四个理由：
     * - 本次开机已经尝试过（避免开机广播重复派发时反复提权）；
     * - 上一次尝试把设备搞崩了（panic 重启，失败计数根本来不及写）；
     * - 连续失败次数到上限（说明这台设备当前链路不通，继续捅只会更不稳定）；
     * - 设备处于安全模式（此时用户明确要最小化启动，不该再注入内核模块）。
     */
    fun bootSkipReason(context: Context): String? {
        val bootId = bootId()

        // 先看有没有"上次动手后没走到收尾"的残留。这一条必须在 boot_id
        // 比对之前判：崩溃重启后 boot_id 必然变了，正是靠它才能认出来。
        val pendingCrash = takeCrashEvidence(bootId)
        if (pendingCrash != null) {
            val streak = prefs().getInt(KEY_CRASH_STREAK, 0)
            if (streak >= MAX_CRASH_STREAK) {
                // 直接关掉总开关：留着它下次开机还会再跑，用户不一定记得来关。
                enabled = false
                return ksuApp.getString(
                    R.string.ae2_crash_disabled,
                    streak,
                    pendingCrash.method + pendingCrash.stage.let { if (it.isBlank()) "" else "/$it" },
                )
            }
            return ksuApp.getString(
                R.string.ae2_crash_skip,
                pendingCrash.method + pendingCrash.stage.let { if (it.isBlank()) "" else "/$it" },
            )
        }

        val lastBoot = prefs().getString(KEY_LAST_BOOT_ID, "").orEmpty()
        if (bootId.isNotEmpty() && bootId == lastBoot) {
            return ksuApp.getString(R.string.ae2_tried_this_boot)
        }
        val streak = prefs().getInt(KEY_FAIL_STREAK, 0)
        if (streak >= MAX_FAIL_STREAK) {
            return ksuApp.getString(R.string.ae2_fail_paused, streak)
        }
        if (runCatching { me.diksu.ultra.Natives.isSafeMode }.getOrDefault(false)) {
            return ksuApp.getString(R.string.ae2_safe_mode)
        }
        return null
    }

    /** 一次崩溃的现场：停在哪个方式、哪个阶段。 */
    data class CrashEvidence(val method: String, val stage: String, val atMillis: Long)

    /**
     * 取出并消费"上次动手前留下的在途标记"。
     *
     * 标记里记着写下它时的 boot_id：与当前 boot_id 不同，说明设备在那之后
     * 重启过，而收尾代码没有执行 —— 也就是 panic。相同则说明只是进程被杀，
     * 不算内核崩溃，清掉标记正常继续。
     */
    private fun takeCrashEvidence(currentBootId: String): CrashEvidence? {
        val p = prefs()
        if (!p.getBoolean(KEY_IN_FLIGHT, false)) return null

        val markBoot = p.getString(KEY_IN_FLIGHT_BOOT, "").orEmpty()
        val method = p.getString(KEY_IN_FLIGHT_METHOD, "").orEmpty()
        val stage = p.getString(KEY_IN_FLIGHT_STAGE, "").orEmpty()
        val at = p.getLong(KEY_LAST_AT, 0L)

        val crashed = markBoot.isNotEmpty() && currentBootId.isNotEmpty() && markBoot != currentBootId
        p.edit().remove(KEY_IN_FLIGHT).remove(KEY_IN_FLIGHT_BOOT)
            .remove(KEY_IN_FLIGHT_METHOD).remove(KEY_IN_FLIGHT_STAGE).commit()

        if (!crashed) return null

        p.edit()
            .putInt(KEY_CRASH_STREAK, p.getInt(KEY_CRASH_STREAK, 0) + 1)
            .putString(KEY_LAST_CRASH, "$method|$stage|$at")
            .commit()
        return CrashEvidence(method, stage, at)
    }

    /** 上次崩溃的现场；没有就返回 null。 */
    fun lastCrash(): CrashEvidence? {
        val raw = prefs().getString(KEY_LAST_CRASH, "").orEmpty()
        if (raw.isBlank()) return null
        val parts = raw.split('|')
        return CrashEvidence(
            method = parts.getOrElse(0) { "" },
            stage = parts.getOrElse(1) { "" },
            atMillis = parts.getOrElse(2) { "" }.toLongOrNull() ?: 0L,
        )
    }

    /**
     * 动手之前落盘"我要开始了"。
     *
     * 用 commit()：apply() 是异步写，panic 会把它连人带缓冲一起带走，
     * 等于没写。这里宁可阻塞几毫秒。
     */
    private fun markInFlight(method: String, stage: String = "") {
        prefs().edit()
            .putBoolean(KEY_IN_FLIGHT, true)
            .putString(KEY_IN_FLIGHT_BOOT, bootId())
            .putString(KEY_IN_FLIGHT_METHOD, method)
            .putString(KEY_IN_FLIGHT_STAGE, stage)
            .commit()
    }

    /** 只更新阶段，不动方法名；值没变就不写盘。 */
    private fun updateInFlightStage(stage: String) {
        val p = prefs()
        if (!p.getBoolean(KEY_IN_FLIGHT, false)) return
        if (p.getString(KEY_IN_FLIGHT_STAGE, "") == stage) return
        p.edit().putString(KEY_IN_FLIGHT_STAGE, stage).commit()
    }

    /**
     * 从提权链的日志里认出"已经进入会写内核的阶段"。
     *
     * 崩在哪一步是排障最有用的信息：calibrate 阶段崩说明是只读探针出事，
     * exploit 阶段崩说明是越界写落点算错。两条日志前缀分别来自 GhostKey
     * 与 ghostlock 的实现，认不出就保持原样。
     */
    private fun stageOf(line: String): String? = when {
        line.contains("STAGEA_SUCCESS") -> "stageA"
        line.contains("STAGEB_TRIGGERED") -> "stageB"
        line.contains("STAGEC_TRIGGERED") -> "stageC"
        line.contains("exploit（注入") || line.contains("[uaf]") -> "exploit"
        line.contains("ksu-takeover") || line.contains("late-load") -> "ksu-takeover"
        line.contains("calibrate-a") -> "calibrate-a"
        line.contains("calibrate-b") -> "calibrate-b"
        line.contains("注入") || line.contains("inject") -> "inject"
        else -> null
    }

    /** 走到收尾（成功、失败、或正常跳过）就清掉在途标记。 */
    private fun clearInFlight() {
        prefs().edit().remove(KEY_IN_FLIGHT).remove(KEY_IN_FLIGHT_BOOT)
            .remove(KEY_IN_FLIGHT_METHOD).remove(KEY_IN_FLIGHT_STAGE).commit()
    }

    /** 记下"这次开机已经尝试过"。 */
    fun markBootAttempt() {
        val id = bootId()
        if (id.isNotEmpty()) {
            prefs().edit().putString(KEY_LAST_BOOT_ID, id).apply()
        }
    }

    /** 手动重试时把失败计数清零，让下一次开机重新有机会自动尝试。 */
    fun resetFailStreak() {
        prefs().edit().putInt(KEY_FAIL_STREAK, 0)
            .putInt(KEY_CRASH_STREAK, 0).apply()
    }

    /** 某个方式在这台设备上是否可用（二进制是否随包内置）。 */
    fun isAvailable(context: Context, method: String): Boolean = when (method) {
        METHOD_GHOSTKEY -> GhostKeyRunner(context).canRunAutomatically()
        METHOD_GHOSTLOCK -> JailbreakExploit.isAvailable(context)
        METHOD_DIRTYFRAG -> DirtyFragExploit.isAvailable(context)
        METHOD_SYNOPT -> false   // 见 ALL_METHODS 注释：不参与自动提权
        METHOD_UMH -> UmhRunner.isAvailable(context)
        else -> false
    }

    data class Outcome(
        val success: Boolean,
        val method: String,
        val message: String,
    )

    /**
     * 按用户设定的顺序逐个尝试，第一个成功即返回。
     *
     * 阻塞调用，务必放在 IO 线程；`onLog` 会在每次尝试前后收到一行说明，
     * 便于面板实时显示"现在在试哪一种"。
     */
    fun run(context: Context, onLog: (String) -> Unit = {}): Outcome {
        val methods = order.filter { isAvailable(context, it) }
        if (methods.isEmpty()) {
            val message = ksuApp.getString(R.string.ae2_no_methods)
            record(false, "", message)
            onLog(message)
            return Outcome(false, "", message)
        }
        if (runCatching { rootAvailable() }.getOrDefault(false)) {
            val message = ksuApp.getString(R.string.ae2_already_root)
            record(true, "", message)
            onLog(message)
            return Outcome(true, "", message)
        }

        onLog(ksuApp.getString(R.string.ae2_start_log, methods.joinToString(" → ") { label(it) }))
        var lastError = ""
        try {
            for ((index, method) in methods.withIndex()) {
                onLog(ksuApp.getString(R.string.ae2_try_log, index + 1, methods.size, label(method)))
                // 动手之前先落盘。提权链会写内核，写错就是 panic 重启 ——
                // 那时这行之后的代码一行都跑不到，只能靠这笔标记让下次开机知道
                // "上次是崩在这里的"。
                markInFlight(method)
                val ok = try {
                    // 包一层 onLog：链每打一行就顺手把"现在到哪一步"记下来，
                    // 这样 panic 后能看出崩在 calibrate 还是 exploit。
                    val stagedLog: (String) -> Unit = { line ->
                        stageOf(line)?.let { updateInFlightStage(it) }
                        onLog(line)
                    }
                    when (method) {
                        METHOD_GHOSTKEY -> {
                            val r = GhostKeyRunner(context).run(onLog = stagedLog)
                            if (r.ok) onLog(r.message)
                            // 临时 root / 别人的 KernelSU 都不算自动提权成功；
                            // 必须是这次用 DikSU 自带 ko 接管的才算。
                            if (r.foreignKsu) {
                                onLog(ksuApp.getString(R.string.ae2_foreign_ksu))
                            }
                            r.ok && !r.foreignKsu && r.ksuLoaded
                        }

                        METHOD_GHOSTLOCK -> JailbreakExploit.run(
                            context = context,
                            managerPackage = context.packageName,
                            onLog = stagedLog,
                        ).success

                        METHOD_DIRTYFRAG -> DirtyFragExploit.run(context) { line -> stagedLog(line) }.success

                        METHOD_UMH -> UmhRunner.run(
                            context = context,
                            managerPackage = context.packageName,
                            onLog = { line -> stagedLog(line) },
                        ).success

                        METHOD_SYNOPT -> {
                            val r = SynOptRunner(context).run(SynOptRunner.Phase.LEAK, onLog = stagedLog)
                            if (r.ok) onLog(ksuApp.getString(R.string.ae2_synopt_partial))
                            // 泄露不等于提权；ROOT 段没有实机验证前不在这里报成功。
                            false
                        }
                        else -> false
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "method $method crashed", t)
                    onLog(ksuApp.getString(R.string.ae2_exception, label(method), t.message.orEmpty()))
                    false
                }
                if (ok) {
                    val message = ksuApp.getString(R.string.ae2_method_ok, label(method))
                    prefs().edit().putInt(KEY_FAIL_STREAK, 0)
                        .putInt(KEY_CRASH_STREAK, 0).apply()
                    record(true, method, message)
                    onLog(message)
                    return Outcome(true, method, message)
                }
                lastError = ksuApp.getString(R.string.ae2_method_failed, label(method))
                onLog(ksuApp.getString(R.string.ae2_method_failed_log, label(method)))
            }
            val message = ksuApp.getString(R.string.ae2_all_failed, methods.joinToString("、") { label(it) })
            val streak = prefs().getInt(KEY_FAIL_STREAK, 0) + 1
            prefs().edit().putInt(KEY_FAIL_STREAK, streak).apply()
            record(false, methods.last(), message)
            onLog(message)
            return Outcome(false, methods.lastOrNull().orEmpty(), message.ifBlank { lastError })
        } finally {
            // 正常走到这里（成功/失败/异常）就说明没崩，把在途标记清掉，
            // 免得下次开机把一次普通失败误判成 panic。
            clearInFlight()
        }
    }
}
