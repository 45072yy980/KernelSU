package me.diksu.ultra.ui.util

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.drawLayer
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

val LocalPageBackdrop = compositionLocalOf<LayerBackdrop?> { null }

/**
 * 当前页面面板的壁纸层（MainActivity / SecondaryPageBackground 记录）。
 *
 * 页面的顶栏、按钮和卡片都在页面内容层里，它们自己的 backdrop 只能录到内容，
 * 录不到作为兄弟节点的壁纸；把这个层作为 underlay 叠在内容 backdrop 下面，
 * 玻璃就能同时采到壁纸和滚动内容。
 */
val LocalWallpaperBackdrop = compositionLocalOf<LayerBackdrop?> { null }

@Composable
fun rememberBlurBackdrop(enableBlur: Boolean): LayerBackdrop? {
    if (!enableBlur || !isRuntimeShaderSupported()) return null
    val wallpaper = LocalWallpaperBackdrop.current
    val underlay: (DrawScope.() -> Unit)? = if (wallpaper != null) {
        { drawLayer(wallpaper.graphicsLayer) }
    } else {
        null
    }
    return rememberLayerBackdrop(
        backgroundColor = MiuixTheme.colorScheme.surface,
        onDrawUnderlay = underlay,
    )
}

/**
 * 美化版（UiMode.Miuix）用的整条磨砂栏。
 *
 * 上游在 0.9.5 系列把原来的 shader 包合并进 material，并删掉了这个封装 ——
 * 它只服务自己的 Glass 组件，不再需要「给任意内容套一层磨砂」。我们的美化版
 * 是自己画的界面，仍然需要它，所以留在这里。
 */
@Composable
fun BlurredBar(
    backdrop: LayerBackdrop?,
    blurActive: Boolean = true,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = if (blurActive && backdrop != null) {
            Modifier.textureBlur(
                backdrop = backdrop,
                shape = RectangleShape,
                blurRadius = 25f,
                colors = BlurColors(
                    blendColors = listOf(
                        BlendColorEntry(color = MiuixTheme.colorScheme.surface.copy(0.87f)),
                    ),
                ),
            )
        } else {
            Modifier
        },
    ) {
        content()
    }
}
