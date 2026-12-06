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
        return JSONObject().apply {
            put("name", packName)
            put("version", 1)
            put("strings", strings)
        }.toString(2)
    }

    /** 建议的文件名：带时间戳，多次导出不会互相覆盖。 */
    fun suggestedFileName(): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
            .format(java.util.Date())
        return "language-pack-example-$stamp.json"
    }
}
