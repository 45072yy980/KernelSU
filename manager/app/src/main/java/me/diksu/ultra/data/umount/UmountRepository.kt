package me.diksu.ultra.data.umount

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.diksu.ultra.ui.util.getKsuDaemonPath
import me.diksu.ultra.ui.util.getRootShell
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One persisted entry in the kernel's global try-umount list. */
data class UmountEntry(
    val path: String,
    val flags: Int = 0,
)

/**
 * 读写内核 umount 路径列表。
 *
 * 内核没有 get 接口，列表的权威副本是 ksud 的 `/data/adb/ksu/umount_paths.json`；
 * `kernel umount list` 只是把它打印成 JSON。增删改通过 `kernel umount ...` 同时
 * 更新内核与文件，开机和 late-load 后由 ksud 重放。
 */
class UmountRepository {

    suspend fun read(): List<UmountEntry>? = withContext(Dispatchers.IO) {
        val result = runCatching { execute("kernel umount list") }.getOrNull() ?: return@withContext null
        if (!result.first) return@withContext null
        runCatching {
            val array = JSONObject(result.second).optJSONArray("entries") ?: return@runCatching emptyList()
            (0 until array.length()).mapNotNull { index ->
                val obj = array.optJSONObject(index) ?: return@mapNotNull null
                val path = obj.optString("path")
                if (path.isEmpty()) null else UmountEntry(path, obj.optInt("flags", 0))
            }
        }.getOrNull()
    }

    suspend fun add(path: String, flags: Int): String? = withContext(Dispatchers.IO) {
        val result = runCatching {
            execute("kernel umount add ${quote(path)} --flags $flags")
        }.getOrNull() ?: return@withContext "命令执行失败"
        if (result.first) null else result.second.take(200)
    }

    suspend fun delete(path: String): String? = withContext(Dispatchers.IO) {
        val result = runCatching {
            execute("kernel umount del ${quote(path)}")
        }.getOrNull() ?: return@withContext "命令执行失败"
        if (result.first) null else result.second.take(200)
    }

    suspend fun wipe(): String? = withContext(Dispatchers.IO) {
        val result = runCatching { execute("kernel umount wipe") }.getOrNull()
            ?: return@withContext "命令执行失败"
        if (result.first) null else result.second.take(200)
    }

    /** 返回 (是否成功, 输出)。 */
    private fun execute(args: String): Pair<Boolean, String> {
        val shell = getRootShell()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val future = shell.newJob().add("${getKsuDaemonPath()} $args").to(out, err).enqueue()
        val result = runCatching { future.get(20, TimeUnit.SECONDS) }
            .getOrElse {
                future.cancel(false)
                return false to "命令超时"
            }
        val text = out.joinToString("\n").trim().ifEmpty { err.joinToString("\n").trim() }
        return result.isSuccess to text
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
