package me.diksu.ultra.ui.screen.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Layers
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.diksu.ultra.R
import me.diksu.ultra.ui.component.material.SegmentedColumn
import me.diksu.ultra.ui.component.material.SegmentedListItem
import me.diksu.ultra.ui.component.material.SegmentedSwitchItem
import me.diksu.ultra.ui.screen.home.QuoteConfigDialog
import me.diksu.ultra.ui.util.rememberQuoteSettingsState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.Text as MaterialText

/**
 * 「其他功能」里的「外观」分组：一言的开关和语录库入口。
 *
 * 首页横幅上的齿轮也能开这些，但那是顺带；真正该放设置的地方是这里——横幅一旦关掉，
 * 就没有别的入口了，用户会以为这个功能没了。
 *
 * 它不进设置的一级页：一级页放的是大块的东西（界面模式、主题、功能入口），为一个
 * 横幅单开一节太占排面。它跟伪装、守护、工具一样，是次级页里的一个分组，而且只占
 * 两行：一个开关，一个进语录库的入口。刷新频率、导入导出都在那个入口的对话框里。
 */
@Composable
fun QuoteSettingsGroupMiuix() {
    val state = rememberQuoteSettingsState()
    var showDialog by remember { mutableStateOf(false) }
    SmallTitle(
        text = stringResource(R.string.settings_group_appearance),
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
                    contentDescription = null,
                    tint = colorScheme.onBackground,
                )
            },
            checked = state.enabled,
            onCheckedChange = state.setEnabled,
        )
        ArrowPreference(
            title = stringResource(R.string.quote_library),
            summary = stringResource(
                if (state.imported) R.string.quote_library_custom else R.string.quote_library_builtin,
                state.count,
            ),
            startAction = {
                Icon(
                    Icons.Filled.Layers,
                    modifier = Modifier.padding(end = 6.dp),
                    contentDescription = null,
                    tint = colorScheme.onBackground,
                )
            },
            onClick = { showDialog = true },
        )
    }
    QuoteConfigDialog(show = showDialog, onDismiss = { showDialog = false })
}

@Composable
fun QuoteSettingsGroupMaterial() {
    val state = rememberQuoteSettingsState()
    var showDialog by remember { mutableStateOf(false) }
    SegmentedColumn(
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 13.dp, bottom = 13.dp),
        title = stringResource(R.string.settings_group_appearance),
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
                SegmentedListItem(
                    onClick = { showDialog = true },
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
                    leadingContent = { MaterialIcon(Icons.Filled.Layers, null) },
                    trailingContent = { MaterialIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                )
            }
        },
    )
    QuoteConfigDialog(show = showDialog, onDismiss = { showDialog = false })
}
