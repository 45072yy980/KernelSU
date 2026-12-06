package me.diksu.ultra.data.dynamicmanager

import me.diksu.ultra.R
import me.diksu.ultra.ksuApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.diksu.ultra.ui.util.getKsuDaemonPath
import me.diksu.ultra.ui.util.getRootShell
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 一条已登记的动态管理器签名。 */
data class ManagerSign(
    val size: Int,
    val sha256: String,
) {
    /** 缩短显示：前后各 8 位，中间省略。完整值只在需要核对时展开。 */
    val shortHash: String
        get() = if (sha256.length <= 20) sha256 else "${sha256.take(8)}…${sha256.takeLast(8)}"
}

/**
 * 动态签名表的完整状态。
 *
 * [configured] 是配置文件里登记的，[kernel] 是内核里实际生效的 ——
 * 两者不一致是真实会发生的故障（开机重放失败、内核版本不支持这个 ioctl），
 * 只看配置文件永远发现不了。界面必须把这件事显式说出来。
 */
data class DynamicManagerState(
    val configured: List<ManagerSign>,
    val kernel: List<ManagerSign>,
    val kernelError: String?,
    val inSync: Boolean,
    val max: Int,
) {
    /** 内核侧根本读不到（老内核没有这个 ioctl）。 */
    val kernelUnsupported: Boolean get() = kernelError != null

    companion object {
        fun parse(text: String): DynamicManagerState {
            val json = JSONObject(text)
            fun read(key: String): List<ManagerSign> {
                val array: JSONArray = json.optJSONArray(key) ?: return emptyList()
                return (0 until array.length()).mapNotNull { i ->
                    val item = array.optJSONObject(i) ?: return@mapNotNull null
                    ManagerSign(
                        size = item.optInt("size"),
                        sha256 = item.optString("sha256"),
                    )
                }
            }
            return DynamicManagerState(
                configured = read("configured"),
                kernel = read("kernel"),
                // 必须先判 isNull：org.json 的 optString 会把 JSON null
                // 转成字符串 "null"，于是「没有错误」会被读成「有错误」，
                // 界面就永远显示「内核不支持」。
                // 同一个坑在 EnvCheckResult 的 exposed 上踩过一次，
                // 这里又犯了一遍 —— 凡是可能为 null 的字段都得先判。
                kernelError = if (json.isNull("kernel_error")) {
                    null
                } else {
                    json.optString("kernel_error").takeIf { it.isNotBlank() }
                },
                inSync = json.optBoolean("in_sync", false),
                max = json.optInt("max", 8),
            )
        }
    }
}

/**
 * 调 `ksud dynamic-manager` 读写动态签名表。
 *
 * 这个功能解决的是「重签名管理器之后管理器失联」：内核只认编译期内置的
 * 那份签名，换了密钥就认不出来，表现为拿不到 root、面板全空。
 */
class DynamicManagerRepository {

    suspend fun read(): Result<DynamicManagerState> = withContext(Dispatchers.IO) {
        val output = execute("dynamic-manager list --json")
        val json = runCatching { JSONObject(output) }.getOrNull()
            ?: return@withContext Result.failure(
                IllegalStateException(
                    ksuApp.getString(R.string.misc_io_not_json, output.take(160)),
                ),
            )
        if (!json.optBoolean("ok", false)) {
            val message = json.optString("error").ifBlank { ksuApp.getString(R.string.misc_read_failed) }
            return@withContext Result.failure(IllegalStateException(message))
        }
        runCatching { DynamicManagerState.parse(output) }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(
                    IllegalStateException(
                        ksuApp.getString(R.string.misc_parse_failed, it.message.orEmpty()),
                    ),
                ) },
        )
    }

    /**
     * 从 APK 登记签名。
     *
     * 路径是应用从文件选择器拿到的真实路径，ksud 以 root 身份去读它。
     */
    suspend fun addFromApk(apkPath: String): Result<Unit> = withContext(Dispatchers.IO) {
        run("dynamic-manager add ${quote(apkPath)}")
    }

    /** 手动登记一条 `size:sha256`。管理器失联、文件选择器也用不了时的救援手段。 */
    suspend fun addManual(sign: String): Result<Unit> = withContext(Dispatchers.IO) {
        run("dynamic-manager add-manual ${quote(sign)}")
    }

    /** 删除第 [index] 条（从 0 开始，与列表顺序一致）。 */
    suspend fun remove(index: Int): Result<Unit> = withContext(Dispatchers.IO) {
        run("dynamic-manager remove ${index + 1}")
    }

    suspend fun clear(): Result<Unit> = withContext(Dispatchers.IO) {
        run("dynamic-manager clear")
    }

    private fun run(args: String): Result<Unit> {
        val output = execute(args)
        // 失败的命令可能没输出，此时把空当失败处理，不要假装成功。
        return if (output.isBlank()) {
            Result.failure(IllegalStateException(ksuApp.getString(R.string.misc_no_output)))
        } else {
            Result.success(Unit)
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

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
