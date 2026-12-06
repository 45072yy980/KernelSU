package me.diksu.ultra.i18n

import android.content.Context
import me.diksu.ultra.R
import org.json.JSONObject

/**
 * 一键生成语言包示例。
 *
 * 为什么需要它：手写语言包要先去 strings.xml 里翻资源名，翻错一个字母
 * 那条就静默不生效 —— 用户完全看不出哪里错了。这里直接把**当前语言**
 * 的全部词条导成一份可直接编辑的 JSON：改右边的值，改完导入即可。
 *
 * 用反射枚举 `R.string` 的所有字段，而不是维护一份清单：
 * 清单会和 strings.xml 漂移，反射不会。
 *
 * 只导出**实际能取到值**的词条；取不到的（比如被混淆掉的）跳过，
 * 不写空串 —— 空串在语言包里会被 parse 当作「没有这条」。
 */
object LanguagePackExporter {

    /** 生成示例 JSON 文本。 */
    fun build(context: Context, packName: String): String {
        val entries = mutableMapOf<String, String>()
        // R.string 的字段名就是资源名，值是编译期 id。
        R.string::class.java.fields.forEach { field ->
            val name = field.name
            val id = runCatching { field.getInt(null) }.getOrNull() ?: return@forEach
            // 资源合并会把第三方库的 string 也塞进 R.string；只导出我们自己的
            // 前缀会更干净，但前缀规则会变，所以改用「能取到名字且非空」判断。
            val value = runCatching { context.getString(id) }.getOrNull()
                ?: return@forEach
            if (value.isBlank()) return@forEach
            // 跳过 aapt 生成的占位条目。
            if (name.startsWith("abc_") || name.startsWith("androidx_")) return@forEach
            entries[name] = value
        }

        val strings = JSONObject()
        // 排序让生成的文件稳定：同样的内容每次导出的顺序一致，便于 diff。
        entries.toSortedMap().forEach { (key, value) -> strings.put(key, value) }

        // 标出「当前语言下仍是英文基准」的条目。
        //
        // 为什么需要：中文界面上有 28 条其实没翻译、直接显示英文（SUSFS 的
        // stat 字段、sulog 过滤器等）。用户导出一份模板想补齐，却看不出
        // 哪些是缺的 —— 英文文本本身不说明任何问题。把这些 key 单独列出来，
        // 用户才知道该补哪几条。
        // 当前语言本身就是英文时，「未翻译」没有意义 —— 整份都是英文，
        // 报出来只会是一张无用的长清单。这种情况跳过统计。
        // LocaleList 没有 getOrNull；空列表时 [0] 会抛，所以先判 size。
        val locales = context.resources.configuration.locales
        val currentIsEnglish = locales.size() > 0 && locales[0].language == "en"
        val untranslated: List<String> = if (currentIsEnglish) {
            emptyList()
        } else {
            entries
                .filter { (name, value) ->
                    // 值里没有中日韩字符，且与英文基准完全相同 → 没翻译。
                    !value.any { it.code in 0x4E00..0x9FFF } &&
                        enBaseline(context, name) == value
                }
                .keys
                .sorted()
        }

        return JSONObject().apply {
            put("name", packName)
            put("version", 1)
            // 写清条目数，用户一眼能看出这份模板覆盖了多少。
            // 之前没有这个字段，导出的条目数又少于 strings.xml 的总数
            // （有些资源被 R8 裁掉、有些取值为空被跳过），
            // 用户会以为导出不全。
            put("entry_count", entries.size)
            put(
                "note",
                "Exported from the current UI language. Edit only the values; " +
                    "the keys are resource names. Entries you leave out keep the " +
                    "built-in text, so a partial pack is fine.",
            )
            // 未翻译项清单：值为英文基准的条目，供补齐时对照。
            put("untranslated", org.json.JSONArray(untranslated))
            put("strings", strings)
        }.toString(2)
    }

    /**
     * 取英文基准（`values/strings.xml`）里同名的值，用于判断某条目是不是
     * 根本没翻译、直接沿用了英文。
     *
     * 做法是把资源配置切到英文再取一次。切不回去就算了 —— 这里失败只影响
     * 「未翻译」清单的准确度，不能让它拖垮整个导出。
     */
    private fun enBaseline(context: Context, name: String): String? = runCatching {
        val id = R.string::class.java.getField(name).getInt(null)
        val config = android.content.res.Configuration(context.resources.configuration)
        config.setLocale(java.util.Locale.ENGLISH)
        val localized = context.createConfigurationContext(config)
        localized.getString(id)
    }.getOrNull()

    /** 建议的文件名：带时间戳，多次导出不会互相覆盖。 */
    fun suggestedFileName(): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
            .format(java.util.Date())
        return "language-pack-example-$stamp.json"
    }
}
