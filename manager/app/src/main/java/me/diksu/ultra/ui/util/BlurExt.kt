package me.diksu.ultra.ui.util

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.layer.drawLayer
import me.diksu.ultra.ui.component.LocalOpaqueSurface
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

/**
 * 当前页面正在显示的壁纸位图（主页或二级页）以及它的暗化程度。
 *
 * 搜索覆盖层会把页面内容淡出，所以它不能依赖页面里的壁纸层重新采样；
 * 直接把这张位图按屏幕铺满，搜索展开时背景才会和页面一致。
 */
val LocalPageWallpaperImage = compositionLocalOf<ImageBitmap?> { null }
val LocalPageWallpaperDim = compositionLocalOf { 0f }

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
    // 有壁纸的美化版页面：顶栏应该像二级页那样直接磨壁纸，不再压一层 87% 的
    // 不透明 surface（那正是顶栏看着发黑的原因）。没有壁纸时沿用原来的深色底，
    // 保证文字在主题渐变上仍然可读。
    val glassOverWallpaper = LocalWallpaperBackdrop.current != null && rememberWallpaperSet()
    val tint = if (glassOverWallpaper) {
        Color.Transparent
    } else {
        (LocalOpaqueSurface.current ?: MiuixTheme.colorScheme.surface).copy(0.87f)
    }
    // 顶栏盖在内容层上方，而内容层的 backdrop 从顶栏下方才开始录，采样顶栏位置会越界。
    // 页面壁纸层是整屏录制的，优先用它，顶栏才能磨到正确的画面。
    // 模糊总开关关着时调用方传进来的 backdrop 是 null，此时整条栏保持原样；
    // 开关打开时才换用整屏壁纸层采样。
    val sampleBackdrop = if (backdrop != null) {
        LocalWallpaperBackdrop.current ?: backdrop
    } else {
        null
    }
    Box(
        modifier = if (blurActive && sampleBackdrop != null) {
            Modifier.textureBlur(
                backdrop = sampleBackdrop,
                shape = RectangleShape,
                blurRadius = 25f,
                colors = BlurColors(
                    blendColors = listOf(
                        BlendColorEntry(color = tint),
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
