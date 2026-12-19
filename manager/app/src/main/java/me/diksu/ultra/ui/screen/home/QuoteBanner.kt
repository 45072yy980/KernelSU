package me.diksu.ultra.ui.screen.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.diksu.ultra.R
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.theme.LocalSimpleMode
import me.diksu.ultra.ui.util.QuoteStore
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.material3.Card as MaterialCard
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.IconButton as MaterialIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text as MaterialText

/**
 * 状态卡片下面的一条语录。
 *
 * 语录库默认是内置的那一小份，但更推荐用户自己导入：先导出模板，改成自己的句子，再
 * 导入回来。这些设置都在主题设置里（[me.diksu.ultra.ui.screen.colorpalette.QuoteThemeSettingsMiuix]），
 * 横幅上的齿轮直接把人带过去。
 *
 * 简洁模式（只看状态卡）下不显示这条横幅：那个模式要的就是屏幕上尽量干净。
 */
@Composable
fun QuoteBanner(
    modifier: Modifier = Modifier,
    onOpenSettings: () -> Unit = {},
) {
    when (LocalUiMode.current) {
        UiMode.Miuix, UiMode.MiuixStock -> QuoteBannerMiuix(modifier, onOpenSettings)
        UiMode.Material -> QuoteBannerMaterial(modifier, onOpenSettings)
    }
}

@Composable
private fun QuoteBannerMiuix(
    modifier: Modifier,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val version = QuoteStore.version
    val enabled = remember(version) { QuoteStore.enabled(context) }
    val quote = remember(version) { QuoteStore.current(context) }
    val titleColor = homeTitleColor()
    val summaryColor = homeSummaryColor()
    // 关掉状态下那条提示用暗一档的颜色：它在，但不该抢注意力。
    val dimColor = summaryColor.copy(alpha = 0.7f)

    // 简洁模式（只看状态卡）下整条横幅不出现。
    if (LocalSimpleMode.current) return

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
            if (!enabled || quote == null) {
                // 关掉的时候不能把入口一起关掉：这个开关要是一次性的，就等于再也开不回来。
                // 所以留一条细的提示，点它（或者点齿轮）就能回到设置里重新打开。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenSettings)
                        .padding(start = 16.dp, top = 4.dp, end = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.FormatQuote,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = dimColor,
                    )
                    Text(
                        text = stringResource(R.string.quote_off_hint),
                        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                        color = dimColor,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp),
                    )
                    IconButton(
                        onClick = onOpenSettings,
                        minWidth = 36.dp,
                        minHeight = 36.dp,
                        cornerRadius = 18.dp,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Settings,
                            contentDescription = stringResource(R.string.quote_settings),
                            modifier = Modifier.size(20.dp),
                            tint = dimColor,
                        )
                    }
                }
            } else {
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
                        // 语录不截断：这一条本来就是拿来读的，砍成三行加个省略号等于把话说一半。
                        // 卡片会长高，随它去。
                        Text(
                            text = quote.text,
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = titleColor,
                        )
                        quote.author?.let {
                            Text(
                                text = "—— $it",
                                fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                                color = summaryColor,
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
                        onClick = onOpenSettings,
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
    }
}

@Composable
private fun QuoteBannerMaterial(
    modifier: Modifier,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val version = QuoteStore.version
    val enabled = remember(version) { QuoteStore.enabled(context) }
    val quote = remember(version) { QuoteStore.current(context) }
    val dimColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)

    // 简洁模式（只看状态卡）下整条横幅不出现。
    if (LocalSimpleMode.current) return

    MaterialCard(modifier = modifier.fillMaxWidth()) {
        if (!enabled || quote == null) {
            // 关掉的时候不能把入口一起关掉：留一条细的提示，点它就能回到设置里。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenSettings)
                    .padding(start = 16.dp, top = 4.dp, end = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MaterialIcon(
                    imageVector = Icons.Filled.FormatQuote,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = dimColor,
                )
                MaterialText(
                    text = stringResource(R.string.quote_off_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = dimColor,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 8.dp),
                )
                MaterialIconButton(onClick = onOpenSettings) {
                    MaterialIcon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = stringResource(R.string.quote_settings),
                        modifier = Modifier.size(20.dp),
                        tint = dimColor,
                    )
                }
            }
        } else {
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
                    )
                    quote.author?.let {
                        MaterialText(
                            text = "—— $it",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                MaterialIconButton(onClick = onOpenSettings) {
                    MaterialIcon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = stringResource(R.string.quote_settings),
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
