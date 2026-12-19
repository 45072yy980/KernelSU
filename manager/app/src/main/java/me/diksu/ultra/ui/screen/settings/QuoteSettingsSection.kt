package me.diksu.ultra.ui.screen.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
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
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.component.material.SegmentedColumn
import me.diksu.ultra.ui.component.material.SegmentedDropdownItem
import me.diksu.ultra.ui.component.material.SegmentedListItem
import me.diksu.ultra.ui.component.material.SegmentedSwitchItem
import me.diksu.ultra.ui.util.QuoteInterval
import me.diksu.ultra.ui.util.quoteIntervalLabel
import me.diksu.ultra.ui.util.rememberQuoteSettingsState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text as MaterialText

/**
 * 设置里的「一言」。
 *
 * 首页横幅上的齿轮也能开这些，但那是顺带；真正该放设置的地方是这里——横幅一旦关掉，
 * 就没有别的入口了，用户会以为这个功能没了。
 *
 * 三套界面都放这一节：这不是美化版独有的东西，是应用的一个功能。
 */
@Composable
fun QuoteSettingsSection() {
    when (LocalUiMode.current) {
        UiMode.Miuix, UiMode.MiuixStock -> QuoteSettingsMiuix()
        UiMode.Material -> QuoteSettingsMaterial()
    }
}

@Composable
private fun QuoteSettingsMiuix() {
    val state = rememberQuoteSettingsState()
    SmallTitle(
        text = stringResource(R.string.quote_settings),
        modifier = Modifier.padding(top = 12.dp),
    )
    Card(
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
                    contentDescription = stringResource(R.string.quote_show),
                    tint = colorScheme.onBackground,
                )
            },
            checked = state.enabled,
            onCheckedChange = state.setEnabled,
        )
        OverlayDropdownPreference(
            title = stringResource(R.string.quote_interval_label),
            summary = quoteIntervalLabel(state.interval),
            items = QuoteInterval.entries.map { quoteIntervalLabel(it) },
            startAction = {
                Icon(
                    Icons.Filled.Refresh,
                    modifier = Modifier.padding(end = 6.dp),
                    contentDescription = stringResource(R.string.quote_interval_label),
                    tint = colorScheme.onBackground,
                )
            },
            selectedIndex = QuoteInterval.entries.indexOf(state.interval),
            onSelectedIndexChange = { index ->
                QuoteInterval.entries.getOrNull(index)?.let { state.setInterval(it) }
            },
        )
        ArrowPreference(
            title = stringResource(R.string.quote_import),
            summary = stringResource(
                if (state.imported) R.string.quote_library_custom else R.string.quote_library_builtin,
                state.count,
            ),
            startAction = {
                Icon(
                    Icons.Filled.Upload,
                    modifier = Modifier.padding(end = 6.dp),
                    contentDescription = stringResource(R.string.quote_import),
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
                    contentDescription = stringResource(R.string.quote_export_template),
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
                        contentDescription = stringResource(R.string.quote_restore_builtin),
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
private fun QuoteSettingsMaterial() {
    val state = rememberQuoteSettingsState()
    MaterialText(
        text = stringResource(R.string.quote_settings),
        modifier = Modifier.padding(start = 24.dp, top = 16.dp, bottom = 6.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
    SegmentedColumn(
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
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
                    headlineContent = { MaterialText(stringResource(R.string.quote_import)) },
                    supportingContent = {
                        MaterialText(
                            stringResource(
                                if (state.imported) R.string.quote_library_custom
                                else R.string.quote_library_builtin,
                                state.count,
                            )
                        )
                    },
                    leadingContent = { MaterialIcon(Icons.Filled.Upload, stringResource(R.string.quote_import)) },
                    trailingContent = { MaterialIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                )
            }
            add {
                SegmentedListItem(
                    onClick = state.exportTemplate,
                    headlineContent = { MaterialText(stringResource(R.string.quote_export_template)) },
                    supportingContent = {
                        MaterialText(stringResource(R.string.quote_export_template_summary))
                    },
                    leadingContent = {
                        MaterialIcon(Icons.Filled.Save, stringResource(R.string.quote_export_template))
                    },
                    trailingContent = { MaterialIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                )
            }
            if (state.imported) {
                add {
                    SegmentedListItem(
                        onClick = state.restoreBuiltin,
                        headlineContent = { MaterialText(stringResource(R.string.quote_restore_builtin)) },
                        leadingContent = {
                            MaterialIcon(Icons.Filled.RestartAlt, stringResource(R.string.quote_restore_builtin))
                        },
                        trailingContent = { MaterialIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                    )
                }
            }
        },
    )
    state.status?.let {
        MaterialText(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(start = 24.dp, end = 16.dp, bottom = 8.dp),
        )
    }
}
