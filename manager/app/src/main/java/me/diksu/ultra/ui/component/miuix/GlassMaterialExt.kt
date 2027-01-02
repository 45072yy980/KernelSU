package me.diksu.ultra.ui.component.miuix

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpSize
import top.yukonga.miuix.kmp.basic.BasicComponentColors
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog as MiuixGlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference as MiuixGlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassPopupVisuals
import top.yukonga.miuix.kmp.glass.GlassIconButton as MiuixGlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.GlassColorBlendMode
import top.yukonga.miuix.kmp.material.GlassColorLayer
import top.yukonga.miuix.kmp.material.GlassMaterial
import top.yukonga.miuix.kmp.material.GlassEdge
import top.yukonga.miuix.kmp.material.GlassMaterials
import top.yukonga.miuix.kmp.material.GlassReflect
import top.yukonga.miuix.kmp.material.GlassRefract
import top.yukonga.miuix.kmp.material.GlassStyle
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.GlassShadow
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassStyles
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 弹窗和下拉菜单的玻璃 tint 透明度。
 *
 * Miuix 默认的 dynamicGlassMaterial 会用 72% 不透明的 surfaceContainer 盖住模糊结果，
 * 在深色壁纸主题下看起来几乎就是一块实心深棕面板。这里压到 30%，让背景的模糊色真正透出来。
 */
private const val GlassTintAlpha = 0.30f

/**
 * 弹窗/下拉使用的玻璃风格：比默认样式更明显的边缘折射。
 *
 * 折射强度 ior 从 3.0 提到 4.0，并把边缘带加宽、厚度加大，这样小尺寸面板也能看到轮廓
 * 内侧的背景被弯折，而不是只有模糊。
 */
private val DialogRefractiveStyle: GlassStyle by lazy {
    GlassStyles.CommonMediumRegularLowLight.copy(
        edge = GlassEdge(width = 80f, pow = 3.5f, thickness = 120f, reflectOffset = 600f),
        reflect = GlassReflect(lighten = 1.0f, strength = 1.0f),
        refract = GlassRefract(ior = 4.0f),
    )
}

@Composable
fun rememberGlassPopupVisuals(): GlassPopupVisuals {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val tint = MiuixTheme.colorScheme.surfaceContainer
    val material = remember(isDark, tint) {
        // 菜单弹层用比弹窗更轻的材质：Miuix 默认 popupViewGlass 的第二层 Luminosity
        // 会把背景压成中灰，叠上暗色 tint 后整块菜单像实心深棕。这里只保留很轻的
        // 提亮与一层低透明度 tint，让菜单真正透出背后的模糊壁纸。
        GlassMaterial(
            blurRadius = 40.dp,
            first = GlassColorLayer(
                (if (isDark) Color.Black else Color.White).copy(alpha = 0.04f),
                GlassColorBlendMode.PlusDarker,
            ),
            second = GlassColorLayer(
                (if (isDark) Color.White else Color.Black).copy(alpha = 0.10f),
                GlassColorBlendMode.SoftLight,
            ),
            third = GlassColorLayer(
                tint.copy(alpha = 0.18f),
                GlassColorBlendMode.SrcOver,
            ),
        )
    }
    return GlassPopupDefaults.visuals(
        style = DialogRefractiveStyle,
        material = material,
    )
}

@Composable
fun rememberGlassDialogMaterial(): GlassMaterial {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val tint = MiuixTheme.colorScheme.surfaceContainer
    return remember(isDark, tint) {
        GlassMaterials.dialogGlass(isDark).let { base ->
            base.copy(
                third = GlassColorLayer(tint.copy(alpha = GlassTintAlpha), GlassColorBlendMode.SrcOver),
            )
        }
    }
}

@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    show: Boolean,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
    enableWindowDim: Boolean = true,
    defaultWindowInsetsPadding: Boolean = true,
    renderInRootScaffold: Boolean = true,
    largeScreen: Boolean? = null,
    title: String? = null,
    titleColor: Color = DialogDefaults.titleColor(),
    summary: String? = null,
    summaryColor: Color = DialogDefaults.summaryColor(),
    cornerRadius: Dp? = null,
    maxWidth: Dp = DialogDefaults.MaxWidth,
    outsideMargin: DpSize = DialogDefaults.outsideMargin,
    insideMargin: DpSize = DialogDefaults.insideMargin,
    material: GlassMaterial? = null,
    stroke: EdgeStroke? = GlassDialogDefaults.stroke(),
    containerColor: Color = GlassDialogDefaults.containerColor(),
    dimColor: Color = GlassDialogDefaults.ScrimColor,
    onDismissFinished: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val resolvedMaterial = material ?: rememberGlassDialogMaterial()
    MiuixGlassDialog(
        onDismissRequest = onDismissRequest,
        show = show,
        backdrop = backdrop,
        modifier = modifier,
        enableWindowDim = enableWindowDim,
        defaultWindowInsetsPadding = defaultWindowInsetsPadding,
        renderInRootScaffold = renderInRootScaffold,
        largeScreen = largeScreen,
        title = title,
        titleColor = titleColor,
        summary = summary,
        summaryColor = summaryColor,
        cornerRadius = cornerRadius,
        maxWidth = maxWidth,
        outsideMargin = outsideMargin,
        insideMargin = insideMargin,
        material = resolvedMaterial,
        stroke = stroke,
        containerColor = containerColor,
        dimColor = dimColor,
        onDismissFinished = onDismissFinished,
        content = content,
    )
}

@Composable
fun GlassDropdownPreference(
    onSelectedIndexChange: (Int) -> Unit,
    items: List<String>,
    selectedIndex: Int,
    title: String,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    showValue: Boolean = true,
    renderInRootScaffold: Boolean = true,
    titleColor: BasicComponentColors = BasicComponentDefaults.titleColor(),
    summary: String? = null,
    summaryColor: BasicComponentColors = BasicComponentDefaults.summaryColor(),
    startAction: @Composable (() -> Unit)? = null,
    bottomAction: (@Composable () -> Unit)? = null,
    insideMargin: PaddingValues = BasicComponentDefaults.InsideMargin,
    sizing: GlassPopupSizing = GlassPopupSizing(),
    visuals: GlassPopupVisuals? = null,
    onExpandedChange: ((Boolean) -> Unit)? = null,
) {
    val resolvedVisuals = visuals ?: rememberGlassPopupVisuals()
    MiuixGlassDropdownPreference(
        onSelectedIndexChange = onSelectedIndexChange,
        items = items,
        selectedIndex = selectedIndex,
        title = title,
        backdrop = backdrop,
        modifier = modifier,
        enabled = enabled,
        showValue = showValue,
        renderInRootScaffold = renderInRootScaffold,
        titleColor = titleColor,
        summary = summary,
        summaryColor = summaryColor,
        startAction = startAction,
        bottomAction = bottomAction,
        insideMargin = insideMargin,
        sizing = sizing,
        visuals = resolvedVisuals,
        onExpandedChange = onExpandedChange,
    )
}

/**
 * 顶栏圆形玻璃按钮的浅色材质。
 *
 * Miuix 默认 PuredThinGlassDark 的三层偏暗（第三层 0x993F3F3F Overlay），在高度玻璃化的
 * 页面上会显得像一颗实心黑按钮。这里把压暗层压到很轻，保留模糊和轻微轮廓，整体更接近
 * 周围卡片那种通透玻璃。
 */
@Composable
fun rememberGlassTopBarButtonMaterial(): GlassMaterial {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    return remember(isDark) {
        val base = GlassMaterials.puredThinGlass(isDark)
        base.copy(
            first = GlassColorLayer(
                (if (isDark) Color.Black else Color.White).copy(alpha = 0.04f),
                GlassColorBlendMode.PlusDarker,
            ),
            second = GlassColorLayer(
                (if (isDark) Color.White else Color.Black).copy(alpha = 0.08f),
                GlassColorBlendMode.SoftLight,
            ),
            third = GlassColorLayer(
                (if (isDark) Color.White else Color.Black).copy(alpha = 0.10f),
                GlassColorBlendMode.SrcOver,
            ),
        )
    }
}

@Composable
fun GlassIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    backdrop: Backdrop? = null,
    inheritTopBarMaterial: Boolean = false,
    surfaceAlpha: Float = 1f,
    style: GlassStyle = GlassDefaults.Style,
    material: GlassMaterial? = null,
    size: Dp = GlassTopAppBarDefaults.ButtonSize,
    shape: GlassShape? = null,
    fill: Color = MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.35f),
    stroke: EdgeStroke? = GlassTopAppBarDefaults.buttonStroke(),
    shadow: GlassShadow? = GlassShadows.Regular,
    content: @Composable () -> Unit,
) {
    val resolvedMaterial = material ?: rememberGlassTopBarButtonMaterial()
    MiuixGlassIconButton(
        onClick = onClick,
        modifier = modifier,
        inheritTopBarMaterial = inheritTopBarMaterial,
        backdrop = backdrop,
        surfaceAlpha = surfaceAlpha,
        style = style,
        material = resolvedMaterial,
        size = size,
        shape = shape ?: GlassShape(size / 2),
        fill = fill,
        stroke = stroke,
        shadow = shadow,
        content = content,
    )
}

/**
 * 页签轨道用的玻璃材质：比顶栏按钮更明显一点，保证整条胶囊在壁纸上能看出来。
 */
@Composable
fun rememberGlassTabTrackMaterial(): GlassMaterial {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val tint = MiuixTheme.colorScheme.surfaceContainer
    return remember(isDark, tint) {
        GlassMaterial(
            blurRadius = 28.dp,
            first = GlassColorLayer(
                (if (isDark) Color.Black else Color.White).copy(alpha = 0.08f),
                GlassColorBlendMode.PlusDarker,
            ),
            second = GlassColorLayer(
                (if (isDark) Color.White else Color.Black).copy(alpha = 0.16f),
                GlassColorBlendMode.SoftLight,
            ),
            third = GlassColorLayer(
                tint.copy(alpha = 0.22f),
                GlassColorBlendMode.SrcOver,
            ),
        )
    }
}
