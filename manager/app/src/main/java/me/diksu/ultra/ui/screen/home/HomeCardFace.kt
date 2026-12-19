package me.diksu.ultra.ui.screen.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.matchParentSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.component.miuix.SoftLightCardBackground
import me.diksu.ultra.ui.theme.LocalHomeCardBlur
import me.diksu.ultra.ui.util.rememberWallpaperSet
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

/**
 * 首页新卡片的那层底。
 *
 * 美化版的面板自己是透明的（[me.diksu.ultra.ui.util.HomeWallpaperStore.PANEL_FILL]
 * 钉在 0），那是给信息区准备的：那一块本来就该让文字直接落在照片上。可新加的卡片不一样
 * ——「一块统计」和「一条语录」首先得是**卡片**，透明了就只剩几行字浮在照片上，没有边、
 * 没有底，按压也没有反馈，看着就不像卡片。
 *
 * 所以美化版这里跟状态卡走同一套：能开磨砂就磨砂（[SoftLightCardBackground]，和状态卡
 * 同一块玻璃），没开磨砂就压一层半透明的面板色，一样有边有底。原版和 Material 用卡片
 * 自己的底色，这一层不参与。
 */
@Composable
fun BoxScope.HomeCardFace(shape: Shape) {
    if (LocalUiMode.current != UiMode.Miuix) return
    val wallpaper = rememberWallpaperSet()
    val blurOn = LocalHomeCardBlur.current
    if (wallpaper && blurOn) {
        SoftLightCardBackground(shape = shape)
    } else {
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(colorScheme.surface.copy(alpha = 0.85f), shape),
        )
    }
}
