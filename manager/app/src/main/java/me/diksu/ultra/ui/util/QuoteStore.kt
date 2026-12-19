package me.diksu.ultra.ui.util

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.edit
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.R
import kotlin.random.Random

/** 一条语录：正文，外加一个可有可无的出处。 */
data class Quote(val text: String, val author: String? = null)

/**
 * 多久换一条语录。
 *
 * [LAUNCH] 是「每次打开应用换一条」：进程起来的时刻记在 [QuoteStore.processStart]，
 * 只要上次换语录的时间早于它，就算过期。[MANUAL] 则永远不自动换，只由用户点刷新。
 */
enum class QuoteInterval(val minutes: Int) {
    LAUNCH(0),
    EVERY_HOUR(60),
    EVERY_6_HOURS(360),
    EVERY_DAY(1440),
    MANUAL(-1);

    companion object {
        fun fromName(name: String?): QuoteInterval =
            entries.firstOrNull { it.name == name } ?: EVERY_6_HOURS
    }
}

/**
 * 一言语录库。
 *
 * 内置一小份（[ASSET_NAME]），但更推荐用户自己导出一份模板、改好再导入：内置那几条
 * 只是让功能不至于空着，语录这种东西本来就该是用户自己的。
 *
 * 导入的库放在应用自己的目录里（[file]），一行一条，「——」后面是出处。设置和当前
 * 这一条都记在 [PREFS] 里；[version] 在库或设置变化时 +1，界面靠它重新取一条。
 */
object QuoteStore {
    private const val PREFS = "quote"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERVAL = "interval"
    private const val KEY_LAST_AT = "last_at"
    private const val KEY_INDEX = "index"

    private const val FILE_NAME = "quotes.txt"
    private const val ASSET_NAME = "quotes.txt"

    /** 正文与出处之间的分隔符。 */
    private const val SEPARATOR = "——"

    /** 进程启动的时刻，用来判断「这次是不是新开的应用」。 */
    private val processStart = System.currentTimeMillis()

    /** 语录库或者设置变了就 +1，界面据此重新取一条。 */
    var version by mutableIntStateOf(0)
        private set

    private var cache: List<Quote>? = null

    /** 导入的语录库所在的位置；没有导入过就是 false。 */
    fun isImported(context: Context): Boolean = file(context).exists()

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_ENABLED, enabled) }
        version++
    }

    fun interval(context: Context): QuoteInterval =
        QuoteInterval.fromName(prefs(context).getString(KEY_INTERVAL, null))

    fun setInterval(context: Context, interval: QuoteInterval) {
        prefs(context).edit { putString(KEY_INTERVAL, interval.name) }
        version++
    }

    /** 当前该显示哪一条：顺带按刷新频率判断要不要换一条。 */
    fun current(context: Context): Quote? {
        val list = quotes(context)
        if (list.isEmpty()) return null
        val stored = prefs(context)
        val index = stored.getInt(KEY_INDEX, -1)
        val lastAt = stored.getLong(KEY_LAST_AT, 0L)
        val now = System.currentTimeMillis()
        val interval = interval(context)
        val expired = when (interval) {
            QuoteInterval.LAUNCH -> lastAt < processStart
            QuoteInterval.MANUAL -> false
            else -> now - lastAt >= interval.minutes * 60_000L
        }
        if (index in list.indices && !expired) {
            return list[index]
        }
        return pick(context, list, index)
    }

    /** 立刻换一条：横幅上的刷新按钮。 */
    fun refresh(context: Context) {
        val list = quotes(context)
        if (list.isEmpty()) return
        pick(context, list, prefs(context).getInt(KEY_INDEX, -1))
        version++
    }

    /** 语录列表：优先用导入的库，没有就用内置的。 */
    fun quotes(context: Context): List<Quote> {
        cache?.let { return it }
        val imported = runCatching {
            val file = file(context)
            if (file.exists()) parse(file.readText()) else emptyList()
        }.getOrDefault(emptyList())
        val list = imported.ifEmpty {
            runCatching {
                parse(context.assets.open(ASSET_NAME).use { String(it.readBytes(), Charsets.UTF_8) })
            }.getOrDefault(emptyList())
        }
        cache = list
        return list
    }

    /**
     * 解析语录文本：一行一条，「——」后面是出处。
     *
     * 取的是**最后一个**分隔符：正文里也可能出现破折号，只有最后一个才是出处。
     */
    fun parse(text: String): List<Quote> = text.lineSequence()
        .map { it.trim().removePrefix("\uFEFF") }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .mapNotNull { line ->
            val index = line.lastIndexOf(SEPARATOR)
            if (index > 0) {
                val body = line.substring(0, index).trim()
                val author = line.substring(index + SEPARATOR.length).trim()
                if (body.isEmpty()) null else Quote(body, author.ifEmpty { null })
            } else {
                Quote(line)
            }
        }
        .toList()

    /** 导入语录库：写进应用自己的目录。解析不出东西就返回 0，库保持原样。 */
    fun import(context: Context, uri: Uri): Int {
        val text = runCatching {
            context.contentResolver.openInputStream(uri)?.use {
                String(it.readBytes(), Charsets.UTF_8)
            }
        }.getOrNull() ?: return 0
        val list = parse(text)
        if (list.isEmpty()) return 0
        if (runCatching { file(context).writeText(text) }.isFailure) return 0
        cache = list
        // 换库之后原来的下标没有意义了，让下一次重新挑一条。
        prefs(context).edit { putInt(KEY_INDEX, -1) }
        version++
        return list.size
    }

    /** 丢掉导入的库，回到内置的那一份。 */
    fun clear(context: Context) {
        runCatching { file(context).delete() }
        cache = null
        prefs(context).edit { putInt(KEY_INDEX, -1) }
        version++
    }

    /**
     * 导出的模板：带格式说明和示例，用户照着改就是自己的库。
     *
     * 末尾把当前用的那一份也附上：想微调内置语录的人可以直接从这里改起。
     */
    fun template(current: List<Quote>): String = buildString {
        appendLine("# 一言语录库模板")
        appendLine("# 每行一条语录，格式：内容——出处")
        appendLine("# 「——」后面是作者或篇名，可以省略；以 # 开头的行和空行会被忽略。")
        appendLine("# 改好之后用「导入语录库」选这个文件即可。")
        appendLine()
        appendLine("# 示例（可以删掉）：")
        appendLine("海纳百川，有容乃大。——林则徐")
        appendLine("千里之行，始于足下。——《道德经》")
        appendLine()
        appendLine("# 当前使用的语录库：")
        current.forEach { quote ->
            appendLine(
                if (quote.author.isNullOrEmpty()) quote.text else "${quote.text}——${quote.author}"
            )
        }
    }

    private fun pick(context: Context, list: List<Quote>, current: Int): Quote {
        var next = current
        if (list.size > 1) {
            // 别停在同一条上：连着两次看到同一句就没意思了。
            while (next == current) {
                next = Random.nextInt(list.size)
            }
        } else {
            next = 0
        }
        prefs(context).edit {
            putInt(KEY_INDEX, next)
            putLong(KEY_LAST_AT, System.currentTimeMillis())
        }
        return list[next]
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * 一言在设置里能改的那些东西：开关、刷新频率、语录库的导入导出。
 *
 * 首页横幅上的齿轮和设置页里的「一言」共用这一份，两边说的、做的才是同一件事。
 */
internal class QuoteSettingsState(
    val enabled: Boolean,
    val interval: QuoteInterval,
    val count: Int,
    val imported: Boolean,
    val status: String?,
    val setEnabled: (Boolean) -> Unit,
    val setInterval: (QuoteInterval) -> Unit,
    val importLibrary: () -> Unit,
    val exportTemplate: () -> Unit,
    val restoreBuiltin: () -> Unit,
)

/**
 * 设置面板要用的状态和动作。
 *
 * 导入和导出都走系统文件选择器：导入时读用户挑的文件，导出时让用户挑一个位置。
 * 语录库放在应用自己的目录里，卸载应用就一起没了，所以导出一份模板是有必要的。
 */
@Composable
internal fun rememberQuoteSettingsState(): QuoteSettingsState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = QuoteStore.version
    var status by remember { mutableStateOf<String?>(null) }
    // 内容先生成好放进状态，等选完位置再写 —— CreateDocument 的回调是异步的。
    var pendingExport by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val count = withContext(Dispatchers.IO) { QuoteStore.import(context, uri) }
            status = if (count > 0) {
                context.getString(R.string.quote_import_done, count)
            } else {
                context.getString(R.string.quote_import_failed)
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        val body = pendingExport
        pendingExport = null
        if (uri == null || body == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(body.toByteArray(Charsets.UTF_8))
                    } ?: error("cannot write")
                }.isSuccess
            }
            status = context.getString(
                if (ok) R.string.quote_export_done else R.string.quote_export_failed
            )
        }
    }

    return QuoteSettingsState(
        enabled = remember(version) { QuoteStore.enabled(context) },
        interval = remember(version) { QuoteStore.interval(context) },
        count = remember(version) { QuoteStore.quotes(context).size },
        imported = remember(version) { QuoteStore.isImported(context) },
        status = status,
        setEnabled = { QuoteStore.setEnabled(context, it) },
        setInterval = { QuoteStore.setInterval(context, it) },
        importLibrary = { importLauncher.launch(arrayOf("text/plain", "text/*", "*/*")) },
        exportTemplate = {
            pendingExport = QuoteStore.template(QuoteStore.quotes(context))
            exportLauncher.launch("quotes-template.txt")
        },
        restoreBuiltin = { QuoteStore.clear(context) },
    )
}

/** 刷新频率在界面上的说法。 */
@Composable
internal fun quoteIntervalLabel(interval: QuoteInterval): String = when (interval) {
    QuoteInterval.LAUNCH -> stringResource(R.string.quote_interval_launch)
    QuoteInterval.EVERY_HOUR -> stringResource(R.string.quote_interval_hour)
    QuoteInterval.EVERY_6_HOURS -> stringResource(R.string.quote_interval_6h)
    QuoteInterval.EVERY_DAY -> stringResource(R.string.quote_interval_day)
    QuoteInterval.MANUAL -> stringResource(R.string.quote_interval_manual)
}
