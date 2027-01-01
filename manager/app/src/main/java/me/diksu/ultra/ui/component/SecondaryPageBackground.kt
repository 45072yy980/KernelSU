package me.diksu.ultra.ui.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import me.diksu.ultra.ui.BackgroundDim
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.util.LocalWallpaperBackdrop
import me.diksu.ultra.ui.util.SecondaryWallpaperStore
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 二级界面把 surface 设成透明后，仍需要原始不透明 surface 给预览卡等组件使用。 */
val LocalOpaqueSurface = compositionLocalOf<Color?> { null }

/**
 * 美化版二级界面的背景图容器。
 *
 * 只包在当前路由条目里，而不是包在整个 NavDisplay 外面：二级页面在导航栈里
 * 会叠在主页面/上一页上面，如果把整个外层主题的 surface 变透明，上一页也会
 * 一起透出来，出现叠影。这里给当前页铺一张不透明图片，并只对当前页把
 * surface 设为透明，让该页自己的 MiuixScaffold 透出图片；卡片仍用
 * surfaceContainer 保持可读。
 */
@Composable
fun SecondaryPageBackground(content: @Composable () -> Unit) {
    if (LocalUiMode.current != UiMode.Miuix) {
        content()
        return
    }
    val context = LocalContext.current
    val version = SecondaryWallpaperStore.version
    val wallpaper = remember(context, version) {
        SecondaryWallpaperStore.load(context)
    }
    if (wallpaper == null) {
        content()
        return
    }
    val baseColors = MiuixTheme.colorScheme
    val pageColors = baseColors.copy(surface = Color.Transparent)
    val wallpaperBackdrop = rememberLayerBackdrop(backgroundColor = Color.Transparent)
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(wallpaperBackdrop),
        ) {
            Image(
                bitmap = wallpaper,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = BackgroundDim.value.floatValue))
            )
        }
        CompositionLocalProvider(
            LocalOpaqueSurface provides baseColors.surface,
            LocalWallpaperBackdrop provides wallpaperBackdrop,
        ) {
            MiuixTheme(colors = pageColors, textStyles = MiuixTheme.textStyles) {
                content()
            }
        }
    }
}
