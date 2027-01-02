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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import me.diksu.ultra.ui.BackgroundDim
import me.diksu.ultra.ui.theme.LocalAppSettings
import me.diksu.ultra.ui.theme.effectiveFor
import me.diksu.ultra.ui.util.rememberSecondaryWallpaperSeedColor
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.util.LocalWallpaperBackdrop
import me.diksu.ultra.ui.util.LocalPageWallpaperImage
import me.diksu.ultra.ui.util.LocalPageWallpaperDim
import me.diksu.ultra.ui.util.SecondaryWallpaperStore
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import com.materialkolor.dynamiccolor.ColorSpec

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
    // 二级页的莫奈取色以当前这张二级壁纸为准：主页壁纸的 seed 换到这张图上会跑调。
    // 只替换由 seed 派生的强调色与容器色，文字色和透明 surface 沿用外层主题已经按
    // 图片调过的结果，避免二级页的字失去对比度。
    val appSettings = LocalAppSettings.current
    val secondarySeed = rememberSecondaryWallpaperSeedColor()
    val isDark = baseColors.background.luminance() < 0.5f
    val secondaryColors = if (appSettings != null && appSettings.colorMode.isMonet && secondarySeed != null) {
        val paletteStyle = try {
            ThemePaletteStyle.valueOf(appSettings.paletteStyle.name)
        } catch (_: Exception) {
            ThemePaletteStyle.TonalSpot
        }
        val miuixSpec = if (appSettings.colorSpec.effectiveFor(appSettings.paletteStyle) == ColorSpec.SpecVersion.SPEC_2025) {
            ThemeColorSpec.Spec2025
        } else {
            ThemeColorSpec.Spec2021
        }
        val controller = remember(secondarySeed, paletteStyle, miuixSpec, isDark) {
            ThemeController(
                colorSchemeMode = if (isDark) ColorSchemeMode.MonetDark else ColorSchemeMode.MonetLight,
                keyColor = secondarySeed,
                colorSpec = miuixSpec,
                paletteStyle = paletteStyle,
                isDark = isDark,
            )
        }
        controller.currentColors()
    } else {
        null
    }
    // 同样不能 remember(baseColors, …)：baseColors 是原地更新的可变 Colors 对象，
    // 引用不变会让缓存配色停留在旧主题。每次按当前值计算，成本很低。
    val pageColors = (if (secondaryColors != null) {
        baseColors.copy(
            primary = secondaryColors.primary,
            onPrimary = secondaryColors.onPrimary,
            primaryVariant = secondaryColors.primaryVariant,
            onPrimaryVariant = secondaryColors.onPrimaryVariant,
            primaryContainer = secondaryColors.primaryContainer,
            onPrimaryContainer = secondaryColors.onPrimaryContainer,
            secondary = secondaryColors.secondary,
            onSecondary = secondaryColors.onSecondary,
            secondaryVariant = secondaryColors.secondaryVariant,
            onSecondaryVariant = secondaryColors.onSecondaryVariant,
            secondaryContainer = secondaryColors.secondaryContainer,
            onSecondaryContainer = secondaryColors.onSecondaryContainer,
            secondaryContainerVariant = secondaryColors.secondaryContainerVariant,
            onSecondaryContainerVariant = secondaryColors.onSecondaryContainerVariant,
            tertiaryContainer = secondaryColors.tertiaryContainer,
            onTertiaryContainer = secondaryColors.onTertiaryContainer,
            tertiaryContainerVariant = secondaryColors.tertiaryContainerVariant,
            surfaceVariant = secondaryColors.surfaceVariant,
            surfaceContainer = secondaryColors.surfaceContainer,
            surfaceContainerHigh = secondaryColors.surfaceContainerHigh,
            surfaceContainerHighest = secondaryColors.surfaceContainerHighest,
            outline = secondaryColors.outline,
            dividerLine = secondaryColors.dividerLine,
        )
    } else {
        baseColors
    }).copy(surface = Color.Transparent)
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
            LocalPageWallpaperImage provides wallpaper,
            LocalPageWallpaperDim provides BackgroundDim.value.floatValue,
        ) {
            MiuixTheme(colors = pageColors, textStyles = MiuixTheme.textStyles) {
                content()
            }
        }
    }
}
