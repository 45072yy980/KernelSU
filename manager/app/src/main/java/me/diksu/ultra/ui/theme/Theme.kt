package me.diksu.ultra.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import com.materialkolor.dynamiccolor.ColorSpec
import me.diksu.ultra.data.repository.SettingsRepository
import me.diksu.ultra.data.repository.SettingsRepositoryImpl
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode

enum class ColorMode(val value: Int) {
    SYSTEM(0),
    LIGHT(1),
    DARK(2),
    MONET_SYSTEM(3),
    MONET_LIGHT(4),
    MONET_DARK(5),
    DARK_AMOLED(6);

    companion object {
        fun fromValue(value: Int) = entries.find { it.value == value } ?: SYSTEM
    }

    val isSystem: Boolean get() = value == 0 || value == 3
    val isDark: Boolean get() = value == 2 || value == 5 || value == 6
    val isAmoled: Boolean get() = value == 6
    val isMonet: Boolean get() = value >= 3

    fun toNonMonetMode(): Int = when (this) {
        MONET_SYSTEM -> 0
        MONET_LIGHT -> 1
        MONET_DARK, DARK_AMOLED -> 2
        else -> value
    }

    fun toMonetMode(): Int = when (this) {
        SYSTEM -> 3
        LIGHT -> 4
        DARK -> 5
        else -> value
    }
}

/**
 * 配色风格枚举。
 *
 * 上游从 material-kolor 6.x 起不再由库提供 PaletteStyle（库只留 dynamiccolor
 * 与 scheme 两套工具），改为在这里自己定义，名称与旧枚举保持一致，所以历史
 * 存下来的 `color_style` 字符串仍能直接 valueOf。
 */
enum class PaletteStyle {
    TonalSpot,
    Neutral,
    Vibrant,
    Expressive,
    Rainbow,
    FruitSalad,
    Monochrome,
    Fidelity,
    Content,
    Cmf,
}

data class AppSettings(
    val colorMode: ColorMode,
    val keyColor: Int,
    val paletteStyle: PaletteStyle,
    val colorSpec: ColorSpec.SpecVersion,
)

/**
 * The picture picks the mode, so there is nothing left for the colour-mode setting to say: with no
 * picture of the reader's own the app is the light one with plain black text, and with a picture it
 * is the dark one whose text the picture makes necessary. Whether the palette comes from Monet
 * stays the reader's call.
 */
fun AppSettings.withWallpaperMode(hasPicture: Boolean): AppSettings = copy(
    colorMode = when {
        hasPicture && colorMode.isMonet -> ColorMode.MONET_DARK
        hasPicture -> ColorMode.DARK
        colorMode.isMonet -> ColorMode.MONET_LIGHT
        else -> ColorMode.LIGHT
    }
)

val PaletteStyle.supportsSpec2025: Boolean
    get() = this == PaletteStyle.TonalSpot ||
            this == PaletteStyle.Neutral ||
            this == PaletteStyle.Vibrant ||
            this == PaletteStyle.Expressive

fun ColorSpec.SpecVersion.effectiveFor(style: PaletteStyle): ColorSpec.SpecVersion =
    if (this == ColorSpec.SpecVersion.SPEC_2025 && !style.supportsSpec2025) {
        ColorSpec.SpecVersion.SPEC_2021
    } else {
        this
    }

object ThemeController {
    fun getAppSettings(repo: SettingsRepository = SettingsRepositoryImpl()): AppSettings {
        val uiMode = repo.uiMode

        // colorMode and miuixMonet say overlapping things: isMonet() is true
        // exactly when Monet was chosen. Both are kept readable, so a caller
        // that only flipped the Monet switch still gets a Monet colour mode.
        // Each UI mode has its own pair now, so this only ever reconciles a
        // mode with itself and cannot leak a change into another mode.
        var colorModeValue = repo.themeMode
        if (uiMode != "material") {
            val miuixMonet = repo.miuixMonet
            val colorMode = ColorMode.fromValue(colorModeValue)
            colorModeValue = if (!miuixMonet && colorMode.isMonet) {
                colorMode.toNonMonetMode()
            } else if (miuixMonet && !colorMode.isMonet) {
                colorMode.toMonetMode()
            } else {
                colorModeValue
            }
        }

        val colorMode = ColorMode.fromValue(colorModeValue)
        val keyColor = repo.keyColor
        val paletteStyleStr = repo.colorStyle
        val paletteStyle = try {
            PaletteStyle.valueOf(paletteStyleStr)
        } catch (_: Exception) {
            PaletteStyle.TonalSpot
        }
        val colorSpecStr = repo.colorSpec
        val colorSpec = try {
            ColorSpec.SpecVersion.valueOf(colorSpecStr)
        } catch (_: Exception) {
            ColorSpec.SpecVersion.SPEC_2025
        }

        return AppSettings(colorMode, keyColor, paletteStyle, colorSpec)
    }
}

@Composable
fun KernelSUTheme(
    appSettings: AppSettings = ThemeController.getAppSettings(),
    uiMode: UiMode = LocalUiMode.current,
    content: @Composable () -> Unit
) {

    when (uiMode) {
        UiMode.Miuix, UiMode.MiuixStock -> MiuixKernelSUTheme(
            appSettings = appSettings,
            content = content
        )

        UiMode.Material -> MaterialKernelSUTheme(
            appSettings = appSettings,
            content = content
        )
    }
}

@Composable
@ReadOnlyComposable
fun isInDarkTheme(): Boolean {
    return when (LocalColorMode.current) {
        1, 4 -> false  // Force light mode
        2, 5, 6 -> true   // Force dark mode
        else -> isSystemInDarkTheme()  // Follow system (0 or default)
    }
}

val LocalColorMode = staticCompositionLocalOf { 0 }

/** 当前生效的外观设置，二级页据此判断是否处于莫奈模式并重建配色。 */
val LocalAppSettings = staticCompositionLocalOf<AppSettings?> { null }

val LocalEnableBlur = staticCompositionLocalOf { false }

val LocalEnableFloatingBottomBar = staticCompositionLocalOf { false }

val LocalEnableFloatingBottomBarBlur = staticCompositionLocalOf { false }

val LocalEnableNavigationBadge = staticCompositionLocalOf { true }

val LocalModuleDescriptionMaxLines = staticCompositionLocalOf { 4 }

/**
 * When true each module row also lists the module's id, update URL and on-disk
 * size. Off by default: the extra lines make the list noticeably taller, and
 * most readers never look at them.
 */
val LocalShowMoreModuleInfo = staticCompositionLocalOf { false }

/** When true the home pager ignores left/right swipes; the bottom bar still navigates. */
val LocalDisablePagerSwipe = staticCompositionLocalOf { false }

/** When true the home "working" card draws its background with a blur (frosted) effect. */
val LocalHomeCardBlur = staticCompositionLocalOf { false }

/**
 * When true the home screen hides everything except the status card: the update
 * card, the warning notices and the guard banner all go away. Intended for
 * readers who just want to see whether root is up.
 */
val LocalSimpleMode = staticCompositionLocalOf { false }

/**
 * When true a card is sitting inside the home notice glass pane: it must not
 * paint its own container, or it would cover the frosted background behind it.
 * The flag is on only for the notice cards, which is why it is separate from
 * [LocalHomeCardBlur] -- the setting can be on while some card is elsewhere.
 */
val LocalGlassNotice = staticCompositionLocalOf { false }

/**
 * The picture a frosted notice card should sample its backdrop from, or null
 * when there is nothing to blur and the card must keep its own opaque face.
 *
 * The home screen owns the wallpaper, but the cards that need it are shared
 * components, so the bitmap travels down through this local instead of every
 * card reaching back for it. Null is the safe default: a card rendered outside
 * the home notice area then simply behaves as before.
 */
val LocalGlassWallpaper = staticCompositionLocalOf<androidx.compose.ui.graphics.ImageBitmap?> { null }
