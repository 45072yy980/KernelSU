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
import top.yukonga.miuix.kmp.basic.CardColors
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
    /** 调用方自带的底色；非空时覆盖玻璃默认透明色，便于从普通 Card 平滑迁移。 */
    colors: CardColors? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val backdrop = LocalWallpaperBackdrop.current
    val glass = LocalUiMode.current == UiMode.Miuix &&
        LocalEnableBlur.current &&
        rememberWallpaperSet() &&
        backdrop != null
    val shape = RoundedCornerShape(cornerRadius)
    val explicitColors = colors
    // 调用方传了不透明自定义底色时以它为准；传的若是透明底色，仍然按
    // 玻璃卡处理，避免首页那种本来就是透明底的卡片漏掉玻璃。
    val useGlass = glass && backdrop != null &&
        (explicitColors == null || explicitColors.color.alpha < 1f)
    Card(
        modifier = if (useGlass && backdrop != null) {
            modifier.softLightGlass(backdrop = backdrop, shape = shape)
        } else {
            modifier
        },
        cornerRadius = cornerRadius,
        colors = explicitColors ?: CardDefaults.defaultColors(
            color = if (useGlass) Color.Transparent else MiuixTheme.colorScheme.surfaceContainer,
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
