package me.diksu.ultra.data.spoof

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.diksu.ultra.ui.util.getKsuDaemonPath
import me.diksu.ultra.ui.util.getRootShell
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AppCompatEntry(
    val appid: Int,
    val packageName: String,
    val version: Int = 0,
    val uapi: Int = 0,
)

data class VersionSpoofState(
    val version: Int = 0,
    val uapi: Int = 0,
    val defaultVersion: Int = 0,
    val defaultUapi: Int = 0,
    val globalVersion: Int? = null,
    val globalUapi: Int? = null,
    val apps: List<AppCompatEntry> = emptyList(),
) {
    val hasGlobalOverride: Boolean get() = globalVersion != null || globalUapi != null
    val hasOverrides: Boolean get() = hasGlobalOverride || apps.isNotEmpty()
}

data class CpuSpoofEntry(
    val cpu: Int,
    val midr: Int,
    val bogomips: Int = 0,
    val hwcap: Long = 0,
    val hwcap2: Long = 0,
)

/** 读当前 CPU 身份（/proc/cpuinfo + /proc/self/auxv）。 */
data class CpuIdentity(
    val coreCount: Int = 1,
    val midr: Int = 0,
    val bogomips: Int = 0,
    val hwcap: Long = 0,
    val hwcap2: Long = 0,
    val supported: Boolean = true,
)

object CpuIdentityReader {
    fun read(): CpuIdentity {
        val text = runCatching { java.io.File("/proc/cpuinfo").readText() }.getOrDefault("")
        val first = text.split("\n\n").firstOrNull().orEmpty()
        fun field(name: String): String? = first.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name\t") || it.startsWith("$name :") || it.startsWith("$name:") }
            ?.substringAfter(':')
            ?.trim()

        fun hex(name: String): Int? = field(name)?.removePrefix("0x")?.toIntOrNull(16)
        val implementer = hex("CPU implementer") ?: 0
        val architecture = hex("CPU architecture") ?: 0
        val variant = hex("CPU variant") ?: 0
        val part = hex("CPU part") ?: 0
        val revision = hex("CPU revision") ?: 0
        val midr = (implementer shl 24) or (variant shl 20) or (architecture shl 16) or (part shl 4) or revision
        val bogomips = field("BogoMIPS")?.substringBefore('.')?.toIntOrNull() ?: 0
        val coreCount = text.lineSequence().count { it.trim().startsWith("processor") }.coerceAtLeast(1)
        val auxv = readAuxv()
        val supported = android.os.Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
        return CpuIdentity(
            coreCount = coreCount,
            midr = midr,
            bogomips = bogomips,
            hwcap = auxv.first,
            hwcap2 = auxv.second,
            supported = supported,
        )
    }

    private fun readAuxv(): Pair<Long, Long> {
        return runCatching {
            val bytes = java.io.File("/proc/self/auxv").readBytes()
            val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.nativeOrder())
            var hwcap = 0L
            var hwcap2 = 0L
            var i = 0
            while (i + 16 <= bytes.size) {
                val type = buffer.getLong(i)
                val value = buffer.getLong(i + 8)
                if (type == 0L) break
                if (type == 16L) hwcap = value
                if (type == 26L) hwcap2 = value
                i += 16
            }
            hwcap to hwcap2
        }.getOrDefault(0L to 0L)
    }
}

class SpoofRepository {
    suspend fun readVersion(): Result<VersionSpoofState> = withContext(Dispatchers.IO) {
        runCatching {
            val json = JSONObject(execute("version-spoof get"))
            val config = json.optJSONObject("config") ?: JSONObject()
            val apps = config.optJSONArray("apps")?.let { array ->
                (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    AppCompatEntry(
                        appid = item.optInt("appid"),
                        packageName = item.optString("package"),
                        version = item.optInt("version", 0),
                        uapi = item.optInt("uapi", 0),
                    )
                }
            }.orEmpty()
            VersionSpoofState(
                version = json.optInt("version", 0),
                uapi = json.optInt("uapi", 0),
                defaultVersion = json.optInt("default_version", 0),
                defaultUapi = json.optInt("default_uapi", 0),
                globalVersion = config.optInt("version", 0).takeIf { it != 0 && !config.isNull("version") },
                globalUapi = config.optInt("uapi", 0).takeIf { it != 0 && !config.isNull("uapi") },
                apps = apps,
            )
        }
    }

    suspend fun setGlobal(version: Int, uapi: Int): String? = withContext(Dispatchers.IO) {
        runCommand("version-spoof set --version $version --uapi $uapi")
    }

    suspend fun reset(): String? = withContext(Dispatchers.IO) {
        runCommand("version-spoof set --reset")
    }

    suspend fun appSet(appid: Int, packageName: String, version: Int, uapi: Int): String? =
        withContext(Dispatchers.IO) {
            runCommand("version-spoof app-set $appid ${quote(packageName)} --version $version --uapi $uapi")
        }

    suspend fun appDel(appid: Int): String? = withContext(Dispatchers.IO) {
        runCommand("version-spoof app-del $appid")
    }

    suspend fun spoofCpu(
        cpu: Int,
        midr: Int,
        bogomips: Int,
        hwcap: Long,
        hwcap2: Long,
    ): String? = withContext(Dispatchers.IO) {
        runCommand(
            "spoof-cpu set $cpu ${hex(midr)} --bogomips $bogomips --hwcap ${hex(hwcap)} --hwcap2 ${hex(hwcap2)}"
        )
    }

    suspend fun readCpuConfig(): Result<List<CpuSpoofEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val json = JSONObject(execute("spoof-cpu get"))
            val array = json.optJSONArray("entries")
            if (array == null) emptyList()
            else (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                CpuSpoofEntry(
                    cpu = item.optInt("cpu"),
                    midr = item.optLong("midr").toInt(),
                    bogomips = item.optInt("bogomips"),
                    hwcap = item.optLong("hwcap"),
                    hwcap2 = item.optLong("hwcap2"),
                )
            }
        }
    }

    suspend fun cpuDel(cpu: Int): String? = withContext(Dispatchers.IO) {
        runCommand("spoof-cpu del $cpu")
    }

    suspend fun cpuReset(): String? = withContext(Dispatchers.IO) {
        runCommand("spoof-cpu reset")
    }

    private fun runCommand(args: String): String? {
        val shell = getRootShell()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val future = shell.newJob().add("${getKsuDaemonPath()} $args").to(out, err).enqueue()
        val result = runCatching { future.get(20, TimeUnit.SECONDS) }
            .getOrElse {
                future.cancel(false)
                return "命令超时"
            }
        val text = out.joinToString("\n").trim().ifEmpty { err.joinToString("\n").trim() }
        return if (result.isSuccess) null else text.ifBlank { "命令执行失败" }
    }

    private fun execute(args: String): String {
        val shell = getRootShell()
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val future = shell.newJob().add("${getKsuDaemonPath()} $args").to(out, err).enqueue()
        val result = runCatching { future.get(20, TimeUnit.SECONDS) }
            .getOrElse {
                future.cancel(false)
                throw IllegalStateException("命令超时")
            }
        if (!result.isSuccess) {
            throw IllegalStateException(err.joinToString("\n").trim().ifBlank { "命令执行失败" })
        }
        return out.joinToString("\n").trim()
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    private fun hex(value: Int): String = "0x" + value.toUInt().toString(16)
    private fun hex(value: Long): String = "0x" + value.toULong().toString(16)
}
