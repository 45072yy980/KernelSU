package me.diksu.ultra.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowInsetsControllerCompat
import com.materialkolor.dynamiccolor.ColorSpec
import me.diksu.ultra.ui.util.rememberWallpaperSeedColor
import me.diksu.ultra.ui.util.rememberWallpaperSet
import me.diksu.ultra.ui.webui.MonetColorsProvider
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle

@Composable
fun MiuixKernelSUTheme(
    appSettings: AppSettings,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val systemDarkTheme = isSystemInDarkTheme()
    val hasPicture = rememberWallpaperSet()
    val darkTheme = appSettings.colorMode.isDark || (appSettings.colorMode.isSystem && systemDarkTheme)
    val colorStyle = appSettings.paletteStyle
    val colorSpec = appSettings.colorSpec

    val miuixPaletteStyle = try {
        ThemePaletteStyle.valueOf(colorStyle.name)
    } catch (_: Exception) {
        ThemePaletteStyle.TonalSpot
    }

    val miuixColorSpec = if (colorSpec.effectiveFor(colorStyle) == ColorSpec.SpecVersion.SPEC_2025) {
        ThemeColorSpec.Spec2025
    } else {
        ThemeColorSpec.Spec2021
    }

    // The polished build's Monet follows the picture the app draws, not the system wallpaper:
    // the two are different images, and a palette seeded from one reads as unrelated to the
    // other sitting right behind the cards. With no picture there is nothing to match and the
    // system colour stays. A picture with no colour of its own (a greyscale shot) also keeps
    // the system colour rather than seeding a palette from nothing.
    val pictureSeed = if (LocalUiMode.current == UiMode.Miuix) rememberWallpaperSeedColor() else null

    val resolvedKeyColor: Color? = when {
        appSettings.keyColor != 0 -> Color(appSettings.keyColor)
        // Only a Monet palette is re-seeded: with the switch off the reader asked for the stock
        // colours, and tinting those to the picture would be a change they did not make.
        appSettings.colorMode.isMonet && pictureSeed != null -> pictureSeed
        appSettings.colorMode.isMonet ->
            if (darkTheme) dynamicDarkColorScheme(context).primary
            else dynamicLightColorScheme(context).primary

        else -> null
    }

    val controller = ThemeController(
        when (appSettings.colorMode) {
            ColorMode.SYSTEM -> ColorSchemeMode.System
            ColorMode.LIGHT -> ColorSchemeMode.Light
            ColorMode.DARK -> ColorSchemeMode.Dark
            ColorMode.MONET_SYSTEM -> ColorSchemeMode.MonetSystem
            ColorMode.MONET_LIGHT -> ColorSchemeMode.MonetLight
            ColorMode.MONET_DARK, ColorMode.DARK_AMOLED -> ColorSchemeMode.MonetDark
        },
        keyColor = resolvedKeyColor,
        isDark = darkTheme,
        paletteStyle = miuixPaletteStyle,
        colorSpec = miuixColorSpec,
    )

    MiuixTheme(
        controller = controller,
        content = {
            LaunchedEffect(darkTheme) {
                val window = (context as? Activity)?.window ?: return@LaunchedEffect
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            MonetColorsProvider.UpdateCss()
            if (LocalUiMode.current == UiMode.Miuix) {
                // The picture decides how the text reads, and it does so for everything the app draws —
                // a page, a pushed screen, a dialog. With one the app is the dark one, where the greys
                // the theme hands out are too dim: the text climbs to the bright tint the home's own
                // text uses, white with the key colour still in it. With no picture the app is the light
                // one, and there the text is plain black rather than the theme's own brown-black. Only
                // the text colours move; a component that paints its own container keeps the colour
                // meant for it, so the bright ones stay bright.
                // The panel the page sits on has no fill of its own (HomeWallpaperStore
                // .PANEL_FILL is pinned at 0), so every text role lands on the picture or on the
                // theme's own gradient, never on a surface it was chosen for. That is why the
                // secondary roles below have to move with the picture too: the theme's greys are
                // tuned for a solid surface, and on a photograph a dark grey simply disappears.
                val base = MiuixTheme.colorScheme
                val litText = lerp(base.primary, Color.White, 0.65f)
                val litSummary = lerp(base.primary, Color.White, 0.8f)
                val textColors = if (hasPicture) {
                    base.copy(
                        onSurface = lerp(base.onSurface, litText, 0.5f),
                        onBackground = lerp(base.onBackground, litText, 0.5f),
                        onBackgroundVariant = lerp(base.onBackgroundVariant, litSummary, 0.6f),
                        onSurfaceVariantSummary = lerp(base.onSurfaceVariantSummary, litSummary, 0.6f),
                        onSurfaceVariantActions = lerp(base.onSurfaceVariantActions, litSummary, 0.5f),
                        onSurfaceSecondary = lerp(base.onSurfaceSecondary, litText, 0.5f),
                        onSurfaceContainer = lerp(base.onSurfaceContainer, litText, 0.5f),
                        onSurfaceContainerVariant = lerp(base.onSurfaceContainerVariant, litSummary, 0.6f),
                        onSurfaceContainerHigh = lerp(base.onSurfaceContainerHigh, litSummary, 0.6f),
                        // A divider between two rows on the picture has to be visible against
                        // the picture itself; the theme's hairline is tuned for a solid surface.
                        dividerLine = Color.White.copy(alpha = 0.18f),
                    )
                } else {
                    base.copy(
                        onSurface = Color.Black,
                        onBackground = Color.Black,
                        onBackgroundVariant = Color.Black.copy(alpha = 0.6f),
                        onSurfaceVariantSummary = Color.Black.copy(alpha = 0.6f),
                        onSurfaceVariantActions = Color.Black.copy(alpha = 0.4f),
                        onSurfaceSecondary = Color.Black.copy(alpha = 0.8f),
                        onSurfaceContainer = Color.Black,
                        onSurfaceContainerVariant = Color.Black.copy(alpha = 0.6f),
                        onSurfaceContainerHigh = Color.Black.copy(alpha = 0.6f),
                    )
                }
                MiuixTheme(colors = textColors, textStyles = MiuixTheme.textStyles) {
                    CompositionLocalProvider(
                        LocalContentColor provides MiuixTheme.colorScheme.onBackground,
                    ) {
                        content()
                    }
                }
            } else {
                CompositionLocalProvider(
                    LocalContentColor provides MiuixTheme.colorScheme.onBackground,
                ) {
                    content()
                }
            }
        }
    )
}
