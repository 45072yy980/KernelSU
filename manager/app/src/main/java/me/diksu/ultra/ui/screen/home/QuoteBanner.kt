package me.diksu.ultra.ui.screen.home

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.R
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.theme.LocalSimpleMode
import me.diksu.ultra.ui.util.QuoteInterval
import me.diksu.ultra.ui.util.QuoteStore
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card as MaterialCard
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.IconButton as MaterialIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch as MaterialSwitch
import androidx.compose.material3.Text as MaterialText
import androidx.compose.material3.TextButton as MaterialTextButton

/**
 * 状态卡片下面的一条语录。
 *
 * 语录库默认是内置的那一小份，但更推荐用户自己导入：先导出模板，改成自己的句子，再
 * 导入回来。横幅右边的齿轮就是改这些的地方——刷新频率、导入、导出模板、恢复内置。
 *
 * 简洁模式（只看状态卡）下不显示这条横幅：那个模式要的就是屏幕上尽量干净。
 */
@Composable
fun QuoteBanner(modifier: Modifier = Modifier) {
    when (LocalUiMode.current) {
        UiMode.Miuix, UiMode.MiuixStock -> QuoteBannerMiuix(modifier)
        UiMode.Material -> QuoteBannerMaterial(modifier)
    }
}

@Composable
private fun QuoteBannerMiuix(modifier: Modifier) {
    val context = LocalContext.current
    val version = QuoteStore.version
    val enabled = remember(version) { QuoteStore.enabled(context) }
    val quote = remember(version) { QuoteStore.current(context) }
    val titleColor = homeTitleColor()
    val summaryColor = homeSummaryColor()
    var showConfig by remember { mutableStateOf(false) }

    if (!enabled || quote == null || LocalSimpleMode.current) return

    // 美化版压在壁纸上时面板是透明的，横幅得自己有一层底（见 HomeCardFace），
    // 否则它就只是一行字浮在照片上，不是一张卡片。
    val shape = RoundedCornerShape(16.dp)
    val glass = LocalUiMode.current == UiMode.Miuix
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = if (glass) {
            CardDefaults.defaultColors(color = Color.Transparent)
        } else {
            CardDefaults.defaultColors()
        },
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            if (glass) {
                HomeCardFace(shape)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.FormatQuote,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = summaryColor,
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 10.dp, end = 4.dp),
                ) {
                    Text(
                        text = quote.text,
                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                        color = titleColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    quote.author?.let {
                        Text(
                            text = "—— $it",
                            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                            color = summaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                IconButton(
                    onClick = { QuoteStore.refresh(context) },
                    minWidth = 36.dp,
                    minHeight = 36.dp,
                    cornerRadius = 18.dp,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.quote_refresh),
                        modifier = Modifier.size(20.dp),
                        tint = summaryColor,
                    )
                }
                IconButton(
                    onClick = { showConfig = true },
                    minWidth = 36.dp,
                    minHeight = 36.dp,
                    cornerRadius = 18.dp,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = stringResource(R.string.quote_settings),
                        modifier = Modifier.size(20.dp),
                        tint = summaryColor,
                    )
                }
            }
        }
    }

    QuoteConfigDialog(show = showConfig, onDismiss = { showConfig = false })
}

@Composable
private fun QuoteBannerMaterial(modifier: Modifier) {
    val context = LocalContext.current
    val version = QuoteStore.version
    val enabled = remember(version) { QuoteStore.enabled(context) }
    val quote = remember(version) { QuoteStore.current(context) }
    var showConfig by remember { mutableStateOf(false) }

    if (!enabled || quote == null || LocalSimpleMode.current) return

    MaterialCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MaterialIcon(
                imageVector = Icons.Filled.FormatQuote,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp, end = 4.dp),
            ) {
                MaterialText(
                    text = quote.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                quote.author?.let {
                    MaterialText(
                        text = "—— $it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            MaterialIconButton(onClick = { QuoteStore.refresh(context) }) {
                MaterialIcon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.quote_refresh),
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            MaterialIconButton(onClick = { showConfig = true }) {
                MaterialIcon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.quote_settings),
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    QuoteConfigDialog(show = showConfig, onDismiss = { showConfig = false })
}

/**
 * 一言的设置：刷新频率、导入语录库、导出模板、恢复内置。
 *
 * 导入和导出都走系统文件选择器：导入时读用户挑的文件，导出时让用户挑一个位置，
 * 语录库放在应用自己的目录里，卸载应用就一起没了，所以导出一份模板是有必要的。
 */
@Composable
private fun QuoteConfigDialog(show: Boolean, onDismiss: () -> Unit) {
    when (LocalUiMode.current) {
        UiMode.Miuix, UiMode.MiuixStock -> QuoteConfigDialogMiuix(show, onDismiss)
        UiMode.Material -> QuoteConfigDialogMaterial(show, onDismiss)
    }
}

/** 设置面板要用的动作和提示语。两个界面共用一份，免得两边说的不是一件事。 */
private class QuoteConfigState(
    val status: String?,
    val importLibrary: () -> Unit,
    val exportTemplate: () -> Unit,
    val restoreBuiltin: () -> Unit,
    val setInterval: (QuoteInterval) -> Unit,
)

@Composable
private fun rememberQuoteConfigState(): QuoteConfigState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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

    return QuoteConfigState(
        status = status,
        importLibrary = { importLauncher.launch(arrayOf("text/plain", "text/*", "*/*")) },
        exportTemplate = {
            pendingExport = QuoteStore.template(QuoteStore.quotes(context))
            exportLauncher.launch("quotes-template.txt")
        },
        restoreBuiltin = { QuoteStore.clear(context) },
        setInterval = { QuoteStore.setInterval(context, it) },
    )
}

@Composable
private fun quoteIntervalLabel(interval: QuoteInterval): String = when (interval) {
    QuoteInterval.LAUNCH -> stringResource(R.string.quote_interval_launch)
    QuoteInterval.EVERY_HOUR -> stringResource(R.string.quote_interval_hour)
    QuoteInterval.EVERY_6_HOURS -> stringResource(R.string.quote_interval_6h)
    QuoteInterval.EVERY_DAY -> stringResource(R.string.quote_interval_day)
    QuoteInterval.MANUAL -> stringResource(R.string.quote_interval_manual)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuoteConfigDialogMiuix(show: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val state = rememberQuoteConfigState()
    val version = QuoteStore.version
    val enabled = remember(version) { QuoteStore.enabled(context) }
    val interval = remember(version) { QuoteStore.interval(context) }
    val count = remember(version) { QuoteStore.quotes(context).size }
    val imported = remember(version) { QuoteStore.isImported(context) }

    WindowDialog(
        show = show,
        title = stringResource(R.string.quote_settings),
        onDismissRequest = onDismiss,
        content = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.quote_show),
                        fontSize = MiuixTheme.textStyles.headline1.fontSize,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = enabled,
                        onCheckedChange = { QuoteStore.setEnabled(context, it) },
                    )
                }
                Text(
                    text = stringResource(R.string.quote_interval_label),
                    fontSize = MiuixTheme.textStyles.headline1.fontSize,
                    modifier = Modifier.padding(top = 12.dp),
                )
                FlowRow(
                    modifier = Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    QuoteInterval.entries.forEach { option ->
                        TextButton(
                            text = quoteIntervalLabel(option),
                            onClick = { state.setInterval(option) },
                            colors = if (option == interval) {
                                ButtonDefaults.textButtonColorsPrimary()
                            } else {
                                ButtonDefaults.textButtonColors()
                            },
                        )
                    }
                }
                Text(
                    text = stringResource(
                        if (imported) R.string.quote_library_custom else R.string.quote_library_builtin,
                        count,
                    ),
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    modifier = Modifier.padding(top = 12.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        text = stringResource(R.string.quote_import),
                        onClick = state.importLibrary,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = stringResource(R.string.quote_export_template),
                        onClick = state.exportTemplate,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (imported) {
                    TextButton(
                        text = stringResource(R.string.quote_restore_builtin),
                        onClick = state.restoreBuiltin,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(
                    text = stringResource(R.string.quote_import_hint),
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    modifier = Modifier.padding(top = 8.dp),
                )
                state.status?.let {
                    Text(
                        text = it,
                        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
    )
}

@Composable
private fun QuoteConfigDialogMaterial(show: Boolean, onDismiss: () -> Unit) {
    // 文件选择器的回调要在这段一直活着：先建好动作，再决定要不要画对话框。
    val context = LocalContext.current
    val state = rememberQuoteConfigState()
    val version = QuoteStore.version
    val enabled = remember(version) { QuoteStore.enabled(context) }
    val interval = remember(version) { QuoteStore.interval(context) }
    val count = remember(version) { QuoteStore.quotes(context).size }
    val imported = remember(version) { QuoteStore.isImported(context) }
    if (!show) return

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { MaterialText(stringResource(R.string.quote_settings)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MaterialText(
                        text = stringResource(R.string.quote_show),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    MaterialSwitch(
                        checked = enabled,
                        onCheckedChange = { QuoteStore.setEnabled(context, it) },
                    )
                }
                MaterialText(stringResource(R.string.quote_interval_label))
                Column(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    QuoteInterval.entries.forEach { option ->
                        MaterialTextButton(onClick = { state.setInterval(option) }) {
                            MaterialText(
                                text = quoteIntervalLabel(option),
                                color = if (option == interval) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(
                        if (imported) R.string.quote_library_custom else R.string.quote_library_builtin,
                        count,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 12.dp),
                )
                MaterialTextButton(onClick = state.importLibrary) {
                    MaterialText(stringResource(R.string.quote_import))
                }
                MaterialTextButton(onClick = state.exportTemplate) {
                    MaterialText(stringResource(R.string.quote_export_template))
                }
                if (imported) {
                    MaterialTextButton(onClick = state.restoreBuiltin) {
                        MaterialText(stringResource(R.string.quote_restore_builtin))
                    }
                }
                Text(
                    text = stringResource(R.string.quote_import_hint),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
                state.status?.let {
                    MaterialText(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
        confirmButton = {},
    )
}
