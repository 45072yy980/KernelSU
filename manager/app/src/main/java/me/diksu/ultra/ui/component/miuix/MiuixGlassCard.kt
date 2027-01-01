package me.diksu.ultra.ui.component.miuix

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.theme.LocalEnableBlur
import me.diksu.ultra.ui.util.LocalWallpaperBackdrop
import me.diksu.ultra.ui.util.rememberWallpaperSet
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/**
 * 美化版卡片：在普通 Miuix Card 上垫一层取页面 backdrop 的柔光玻璃。
 *
 * 只有 UiMode.Miuix、模糊开关开启且页面确实有壁纸时透明化卡片底色；其它皮肤、
 * 关闭模糊或没有壁纸时保持原来的实心 Card，外观不变。
 */
@Composable
fun MiuixGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    showIndication: Boolean = false,
    pressFeedbackType: PressFeedbackType = PressFeedbackType.None,
    insideMargin: PaddingValues = PaddingValues(0.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val backdrop = LocalWallpaperBackdrop.current
    val glass = LocalUiMode.current == UiMode.Miuix &&
        LocalEnableBlur.current &&
        rememberWallpaperSet() &&
        backdrop != null
    val shape = RoundedCornerShape(cornerRadius)
    Card(
        modifier = if (glass && backdrop != null) {
            modifier.softLightGlass(backdrop = backdrop, shape = shape)
        } else {
            modifier
        },
        cornerRadius = cornerRadius,
        colors = CardDefaults.defaultColors(
            color = if (glass) Color.Transparent else MiuixTheme.colorScheme.surfaceContainer,
            contentColor = MiuixTheme.colorScheme.onSurfaceContainer,
        ),
        pressFeedbackType = pressFeedbackType,
        showIndication = showIndication,
        onClick = onClick,
        onLongPress = onLongPress,
        insideMargin = insideMargin,
        content = content,
    )
}
