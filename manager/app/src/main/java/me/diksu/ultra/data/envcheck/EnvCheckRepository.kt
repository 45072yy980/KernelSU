package me.diksu.ultra.data.envcheck

import me.diksu.ultra.R
import me.diksu.ultra.ksuApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.diksu.ultra.ui.util.getKsuDaemonPath
import me.diksu.ultra.ui.util.getRootShell
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 一项探测的结果。
 *
 * [exposed] 是**三态**，这是本模块最要紧的约定：
 * - `true`  未授权视角下确实看到了痕迹
 * - `false` 未授权视角下确实看不到
 * - `null`  **没能验证**（降权失败、域切换失败、探测本身出错）
 *
 * 第三态绝不能被渲染成「安全」。宁可说「未验证」，也不能给用户一个
 * 伪造的「全部干净」。
 */
data class EnvCheckItem(
    val id: String,
    val label: String,
    val exposed: Boolean?,
    val detail: String,
) {
    val verified: Boolean get() = exposed != null
}

/** 一次环境检测的完整结果。 */
data class EnvCheckResult(
    /** 探针实际使用的 UID（内核确认它未被授予 root）。 */
    val uid: Int,
    val items: List<EnvCheckItem>,
    val exposedCount: Int,
    val unverifiedCount: Int,
    /** 域切换失败时为 true，此时所有结果都应视为未验证。 */
    val selinuxLimited: Boolean,
    val context: String,
    val checkedAt: String,
) {
    /** 只有全部验证过、且一项都没暴露，才算真正干净。 */
    val clean: Boolean get() = !selinuxLimited && items.all { it.verified && it.exposed == false }

    companion object {
        fun parse(text: String): EnvCheckResult {
            val json = JSONObject(text)
            val array = json.optJSONArray("items")
            val items = buildList {
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i) ?: continue
                        add(
                            EnvCheckItem(
                                id = item.optString("id"),
                                label = item.optString("label"),
                                // 关键：JSON null / 缺失 都要读成 null，不能读成 false。
                                exposed = if (item.isNull("exposed")) {
                                    null
                                } else {
                                    item.optBoolean("exposed", false)
                                },
                                detail = item.optString("detail"),
                            ),
                        )
                    }
                }
            }
            return EnvCheckResult(
                uid = json.optInt("uid"),
                items = items,
                exposedCount = json.optInt("exposed_count"),
                unverifiedCount = json.optInt("unverified_count"),
                selinuxLimited = json.optBoolean("selinux_limited", false),
                context = json.optString("context"),
                checkedAt = json.optString("checked_at"),
            )
        }
    }
}

/** 检测失败的原因，直接展示给用户。 */
data class EnvCheckFailure(val message: String)

/**
 * 调 `ksud envcheck` 并解析结果。
 *
 * 命令自己负责输出唯一的 JSON 对象；失败时也是 `{"ok":false,...}` 形状，
 * 所以这里只做「有没有 ok」和「解析得出来吗」两层判断。
 */
class EnvCheckRepository {

    suspend fun run(): Result<EnvCheckResult> = withContext(Dispatchers.IO) {
        val output = runCatching { execute() }.getOrNull()
            ?: return@withContext Result.failure(
                IllegalStateException(ksuApp.getString(R.string.misc_exec_failed)),
            )
        val json = runCatching { JSONObject(output) }.getOrNull()
            ?: return@withContext Result.failure(
                IllegalStateException(
                    ksuApp.getString(R.string.misc_io_not_json, output.take(160)),
                ),
            )
        if (!json.optBoolean("ok", false)) {
            val message = json.optString("error").ifBlank { ksuApp.getString(R.string.misc_check_failed) }
            return@withContext Result.failure(IllegalStateException(message))
        }
        runCatching { EnvCheckResult.parse(output) }
            .fold(
                onSuccess = { Result.success(it) },
                onFailure = { Result.failure(
                    IllegalStateException(
                        ksuApp.getString(R.string.misc_parse_result_failed, it.message.orEmpty()),
                    ),
                ) },
            )
    }

    /** 返回 ksud 的原始 stdout。 */
    private fun execute(): String {
        val shell = getRootShell()
        val invocation = "${getKsuDaemonPath()} envcheck"
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val future = shell.newJob().add(invocation).to(out, err).enqueue()
        // 探针自己有 15s alarm，父进程最多等它一会儿；这里留足余量。
        val result = runCatching { future.get(60, TimeUnit.SECONDS) }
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
