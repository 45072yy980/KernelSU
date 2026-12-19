package me.diksu.ultra.ui.screen.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import me.diksu.ultra.R
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.util.rememberWallpaperSet
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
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
 * 两块并排，都只占半屏宽，图标在左、标题在中、数字在下。
 *
 * 半屏宽放不下四个字的标题：图标、间距和内边距一算，留给文字的只剩六十来 dp，
 * 「超级用户」按 16sp 是放不下的。所以标题用 14sp（正好一行），并且允许它换行而不是
 * 被截成「超级…」；两块卡的标题都占两行高度，数字才齐平。
 *
 * 数字才是这一块要说的，所以它最大；标题用次要色，数字用标题色。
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
    val shape = RoundedCornerShape(16.dp)
    // 美化版压在壁纸上时，面板是透明的，卡片得自己有一层底（见 HomeCardFace）。
    val glass = LocalUiMode.current == UiMode.Miuix
    Card(
        modifier = modifier,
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
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = summaryColor,
                )
                Column(modifier = Modifier.padding(start = 8.dp)) {
                    // 标题占两行的高度：半屏宽的卡里，「超级用户」四个字按 16sp 是放不下的，
                    // 缩到 14sp 刚好一行；真放不下时它换行，而不是被截成「超级…」。
                    // 两块卡都用两行的高度，数字才会齐平。
                    Text(
                        text = label,
                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                        color = summaryColor,
                        maxLines = 2,
                        minLines = 2,
                        softWrap = true,
                    )
                    Text(
                        text = value,
                        fontSize = MiuixTheme.textStyles.title3.fontSize,
                        fontWeight = FontWeight.Medium,
                        color = titleColor,
                    )
                }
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
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MaterialIcon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(modifier = Modifier.padding(start = 8.dp)) {
                    MaterialText(
                        text = stringResource(R.string.home_superuser_count),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        minLines = 2,
                    )
                    MaterialText(
                        text = superuserCount.toString(),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        MaterialCard(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MaterialIcon(
                    imageVector = Icons.Filled.Extension,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(modifier = Modifier.padding(start = 8.dp)) {
                    MaterialText(
                        text = stringResource(R.string.home_module_count),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        minLines = 2,
                    )
                    MaterialText(
                        text = moduleCount.toString(),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}
