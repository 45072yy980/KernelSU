package me.diksu.ultra.ui.screen.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Person
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.diksu.ultra.R
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.util.rememberWallpaperSet
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.material3.Card as MaterialCard
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text as MaterialText

/**
 * 首页信息区里，标题该用什么颜色。
 *
 * 玻璃版压着壁纸时，主题给的那套灰是给实心底准备的，放在照片上就是一团糊，所以标题
 * 改用页面那种亮色（和壁纸上的其它文字一个色）；别的情形用主题自己的角色。
 */
@Composable
internal fun homeTitleColor(): Color {
    if (LocalUiMode.current == UiMode.Miuix && rememberWallpaperSet()) {
        return lerp(MiuixTheme.colorScheme.primary, Color.White, 0.65f)
    }
    return MiuixTheme.colorScheme.onSurface
}

/** 首页信息区里，次要文字（数值、说明）该用什么颜色。 */
@Composable
internal fun homeSummaryColor(): Color {
    if (LocalUiMode.current == UiMode.Miuix && rememberWallpaperSet()) {
        return lerp(MiuixTheme.colorScheme.primary, Color.White, 0.8f)
    }
    return MiuixTheme.colorScheme.onSurfaceVariantSummary
}

/**
 * 状态卡下面的一行统计：左边是已授权的超级用户数，右边是已装的模块数。
 *
 * 两块并排，图标在左、标题在上、数字在下。数字才是这一块要说的，所以它比标题大一号；
 * 标题挤不下时省略，不换行——两块等宽，标题长短不一样也不会把版面撑歪。
 *
 * 任一数字读不到就不显示这一行：留一块写着「—」的卡片比不显示更让人以为出了错。
 */
@Composable
fun HomeStatRow(
    moduleCount: Int?,
    superuserCount: Int?,
    modifier: Modifier = Modifier,
) {
    if (moduleCount == null || superuserCount == null) return
    when (LocalUiMode.current) {
        UiMode.Miuix, UiMode.MiuixStock -> HomeStatRowMiuix(moduleCount, superuserCount, modifier)
        UiMode.Material -> HomeStatRowMaterial(moduleCount, superuserCount, modifier)
    }
}

@Composable
private fun HomeStatRowMiuix(
    moduleCount: Int,
    superuserCount: Int,
    modifier: Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatTile(
            icon = Icons.Filled.Person,
            label = stringResource(R.string.home_superuser_count),
            value = superuserCount.toString(),
            modifier = Modifier.weight(1f),
        )
        StatTile(
            icon = Icons.Filled.Extension,
            label = stringResource(R.string.home_module_count),
            value = moduleCount.toString(),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StatTile(
    icon: ImageVector,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val titleColor = homeTitleColor()
    val summaryColor = homeSummaryColor()
    Card(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = summaryColor,
            )
            Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(
                    text = label,
                    fontSize = MiuixTheme.textStyles.headline1.fontSize,
                    fontWeight = FontWeight.Medium,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = value,
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    color = summaryColor,
                )
            }
        }
    }
}

@Composable
private fun HomeStatRowMaterial(
    moduleCount: Int,
    superuserCount: Int,
    modifier: Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MaterialCard(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MaterialIcon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(modifier = Modifier.padding(start = 12.dp)) {
                    MaterialText(
                        text = stringResource(R.string.home_superuser_count),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    MaterialText(
                        text = superuserCount.toString(),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        MaterialCard(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MaterialIcon(
                    imageVector = Icons.Filled.Extension,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(modifier = Modifier.padding(start = 12.dp)) {
                    MaterialText(
                        text = stringResource(R.string.home_module_count),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    MaterialText(
                        text = moduleCount.toString(),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
