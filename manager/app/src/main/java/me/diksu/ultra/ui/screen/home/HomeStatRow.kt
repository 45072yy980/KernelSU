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
import androidx.compose.ui.text.style.TextOverflow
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
 * 两块并排，都只占半屏宽。图标在上、标题在中、数字在下：横排放的话，标题只剩两个字
 * 的位置（「超级用户」会被截成「超级…」），竖着放标题就有整行的宽度。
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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = summaryColor,
                )
                Text(
                    text = label,
                    fontSize = MiuixTheme.textStyles.body1.fontSize,
                    color = summaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Text(
                    text = value,
                    fontSize = MiuixTheme.textStyles.title2.fontSize,
                    fontWeight = FontWeight.Medium,
                    color = titleColor,
                    modifier = Modifier.padding(top = 2.dp),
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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MaterialIcon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MaterialText(
                    text = stringResource(R.string.home_superuser_count),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
                MaterialText(
                    text = superuserCount.toString(),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        MaterialCard(modifier = Modifier.weight(1f)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MaterialIcon(
                    imageVector = Icons.Filled.Extension,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MaterialText(
                    text = stringResource(R.string.home_module_count),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
                MaterialText(
                    text = moduleCount.toString(),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}
