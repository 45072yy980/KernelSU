package me.diksu.ultra.ui.screen.colorpalette

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Upload
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.diksu.ultra.R
import me.diksu.ultra.ui.util.LocalPageBackdrop
import me.diksu.ultra.ui.component.material.SegmentedColumn
import me.diksu.ultra.ui.component.miuix.MiuixGlassCard
import me.diksu.ultra.ui.component.material.SegmentedDropdownItem
import me.diksu.ultra.ui.component.material.SegmentedListItem
import me.diksu.ultra.ui.component.material.SegmentedSwitchItem
import me.diksu.ultra.ui.util.QuoteInterval
import me.diksu.ultra.ui.util.quoteIntervalLabel
import me.diksu.ultra.ui.util.rememberQuoteSettingsState
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import me.diksu.ultra.ui.component.miuix.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.Text as MaterialText

/**
 * 主题设置里的「一言」：显示开关、刷新频率、语录库的导入导出。
 *
 * 它就该待在这儿：一言是外观的一部分（首页状态卡下面挂一条语录），和壁纸、界面模式、
 * 配色是同一类东西。首页横幅上的齿轮也指到这里——两边说的是同一件事。
 *
 * 导入/导出都走系统文件选择器；语录库放在应用自己的目录里，卸载应用就没了，所以
 * 导出一份模板是有必要的。
 */
@Composable
fun QuoteThemeSettingsMiuix() {
    val state = rememberQuoteSettingsState()
    MiuixGlassCard(
        modifier = Modifier
            .padding(top = 12.dp)
            .fillMaxWidth(),
    ) {
        SwitchPreference(
            title = stringResource(R.string.quote_show),
            summary = stringResource(R.string.quote_show_summary),
            startAction = {
                Icon(
                    Icons.Filled.FormatQuote,
                    modifier = Modifier.padding(end = 6.dp),
                    contentDescription = null,
                    tint = colorScheme.onBackground,
                )
            },
            checked = state.enabled,
            onCheckedChange = state.setEnabled,
        )
        GlassDropdownPreference(
            backdrop = LocalPageBackdrop.current,
            title = stringResource(R.string.quote_interval_label),
            summary = quoteIntervalLabel(state.interval),
            items = QuoteInterval.entries.map { quoteIntervalLabel(it) },
            startAction = {
                Icon(
                    Icons.Filled.Refresh,
                    modifier = Modifier.padding(end = 6.dp),
                    contentDescription = null,
                    tint = colorScheme.onBackground,
                )
            },
            selectedIndex = QuoteInterval.entries.indexOf(state.interval),
            onSelectedIndexChange = { index ->
                QuoteInterval.entries.getOrNull(index)?.let { state.setInterval(it) }
            },
        )
        ArrowPreference(
            title = stringResource(R.string.quote_library),
            summary = stringResource(
                if (state.imported) R.string.quote_library_custom else R.string.quote_library_builtin,
                state.count,
            ),
            startAction = {
                Icon(
                    Icons.Filled.Upload,
                    modifier = Modifier.padding(end = 6.dp),
                    contentDescription = null,
                    tint = colorScheme.onBackground,
                )
            },
            onClick = state.importLibrary,
        )
        ArrowPreference(
            title = stringResource(R.string.quote_export_template),
            summary = stringResource(R.string.quote_export_template_summary),
            startAction = {
                Icon(
                    Icons.Filled.Save,
                    modifier = Modifier.padding(end = 6.dp),
                    contentDescription = null,
                    tint = colorScheme.onBackground,
                )
            },
            onClick = state.exportTemplate,
        )
        if (state.imported) {
            ArrowPreference(
                title = stringResource(R.string.quote_restore_builtin),
                startAction = {
                    Icon(
                        Icons.Filled.RestartAlt,
                        modifier = Modifier.padding(end = 6.dp),
                        contentDescription = null,
                        tint = colorScheme.onBackground,
                    )
                },
                onClick = state.restoreBuiltin,
            )
        }
        state.status?.let {
            Text(
                text = it,
                fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
fun QuoteThemeSettingsMaterial() {
    val state = rememberQuoteSettingsState()
    SegmentedColumn(
        modifier = Modifier.padding(horizontal = 16.dp),
        content = buildList {
            add {
                SegmentedSwitchItem(
                    icon = Icons.Filled.FormatQuote,
                    title = stringResource(R.string.quote_show),
                    summary = stringResource(R.string.quote_show_summary),
                    checked = state.enabled,
                    onCheckedChange = state.setEnabled,
                )
            }
            add {
                SegmentedDropdownItem(
                    icon = Icons.Filled.Refresh,
                    title = stringResource(R.string.quote_interval_label),
                    summary = quoteIntervalLabel(state.interval),
                    items = QuoteInterval.entries.map { quoteIntervalLabel(it) },
                    selectedIndex = QuoteInterval.entries.indexOf(state.interval),
                    onItemSelected = { index ->
                        QuoteInterval.entries.getOrNull(index)?.let { state.setInterval(it) }
                    },
                )
            }
            add {
                SegmentedListItem(
                    onClick = state.importLibrary,
                    headlineContent = { MaterialText(stringResource(R.string.quote_library)) },
                    supportingContent = {
                        MaterialText(
                            stringResource(
                                if (state.imported) R.string.quote_library_custom
                                else R.string.quote_library_builtin,
                                state.count,
                            )
                        )
                    },
                    leadingContent = { MaterialIcon(Icons.Filled.Upload, null) },
                )
            }
            add {
                SegmentedListItem(
                    onClick = state.exportTemplate,
                    headlineContent = { MaterialText(stringResource(R.string.quote_export_template)) },
                    supportingContent = {
                        MaterialText(stringResource(R.string.quote_export_template_summary))
                    },
                    leadingContent = { MaterialIcon(Icons.Filled.Save, null) },
                )
            }
            if (state.imported) {
                add {
                    SegmentedListItem(
                        onClick = state.restoreBuiltin,
                        headlineContent = { MaterialText(stringResource(R.string.quote_restore_builtin)) },
                        leadingContent = { MaterialIcon(Icons.Filled.RestartAlt, null) },
                    )
                }
            }
        },
    )
}
