package me.diksu.ultra.ui.component.miuix

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import me.diksu.ultra.ui.util.HomeWallpaperStore
import me.diksu.ultra.ui.util.LocalPageWallpaperImage
import me.diksu.ultra.ui.util.VideoBackdrop
import me.diksu.ultra.ui.util.LocalPageWallpaperDim
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import me.diksu.ultra.ui.theme.LocalEnableBlur
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import me.diksu.ultra.ui.component.SearchStatus
import me.diksu.ultra.ui.component.bottombar.miuixPageHorizontalInsets
import me.diksu.ultra.ui.component.bottombar.miuixSafeInsets
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.glass.GlassSearchOverlay
import top.yukonga.miuix.kmp.glass.GlassSearchOverlayDefaults
import top.yukonga.miuix.kmp.material.GlassColorBlendMode
import top.yukonga.miuix.kmp.material.GlassColorLayer
import top.yukonga.miuix.kmp.material.GlassMaterial
import top.yukonga.miuix.kmp.glass.rememberGlassSearchBarAlpha
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Like `padding(top = …)` but reads [top] in the layout phase, so a frame-rate value relayouts instead of recomposing. */
internal fun Modifier.deferredTopPadding(top: () -> Dp): Modifier = layout { measurable, constraints ->
    val topPx = top().roundToPx().coerceAtLeast(0)
    val placeable = measurable.measure(
        Constraints(
            minWidth = constraints.minWidth,
            maxWidth = constraints.maxWidth,
            minHeight = (constraints.minHeight - topPx).coerceAtLeast(0),
            maxHeight = if (constraints.maxHeight == Constraints.Infinity) {
                Constraints.Infinity
            } else {
                (constraints.maxHeight - topPx).coerceAtLeast(0)
            }
        )
    )
    val width = constraints.constrainWidth(placeable.width)
    val height = constraints.constrainHeight(placeable.height + topPx)
    layout(width, height) {
        placeable.place(0, topPx)
    }
}

private val LocalSearchRouteActive = compositionLocalOf { true }
internal val LocalSearchTopPadding = compositionLocalOf<() -> Dp> { { 0.dp } }

@Composable
internal fun GlassSearchRoute(active: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSearchRouteActive provides active) {
        // Stay above this route's chrome, but inside its navigation transform.
        GlassSearchHost(content)
    }
}

@Composable
internal fun SearchStatus.searchPageModifier(): Modifier {
    val expanded = shouldExpand()
    val alpha = rememberGlassSearchBarAlpha(expanded)
    return Modifier.graphicsLayer { this.alpha = alpha.value }
        .then(
            if (expanded) Modifier
                .focusProperties { onEnter = { cancelFocusChange() } }
                .focusGroup()
                .clearAndSetSemantics {}
            else Modifier
        )
}

@Composable
internal fun GlassSearchButton(label: String, onClick: () -> Unit) {
    GlassIconButton(onClick = onClick) {
        Icon(
            imageVector = MiuixIcons.Symbol.Search.toImageVector(),
            contentDescription = label.ifBlank { stringResource(android.R.string.search_go) },
            modifier = Modifier.size(28.dp),
        )
    }
}

/**
 * 搜索输入条 / 关闭按钮的浅色玻璃材质。
 *
 * 默认材质在深色模式会把第二、三层压成中灰和黑，叠在亮色壁纸上就是一块发暗的棕灰。
 * 这里只保留轻微提亮和 12% 的 surface tint，让玻璃跟着壁纸的亮色走。
 */
@Composable
private fun rememberGlassSearchBarMaterial(): GlassMaterial {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val tint = MiuixTheme.colorScheme.surfaceContainer
    return remember(isDark, tint) {
        GlassMaterial(
            blurRadius = 32.dp,
            first = GlassColorLayer(
                (if (isDark) Color.Black else Color.White).copy(alpha = 0.03f),
                GlassColorBlendMode.PlusDarker,
            ),
            second = GlassColorLayer(
                (if (isDark) Color.White else Color.Black).copy(alpha = 0.06f),
                GlassColorBlendMode.SoftLight,
            ),
            third = GlassColorLayer(
                tint.copy(alpha = 0.12f),
                GlassColorBlendMode.SrcOver,
            ),
        )
    }
}

@Composable
internal fun SearchStatus.SearchPager(
    onSearchStatusChange: (SearchStatus) -> Unit,
    defaultResult: @Composable (LazyListState, PaddingValues) -> Unit = { _, _ -> },
    result: @Composable (LazyListState, PaddingValues) -> Unit,
) {
    val routeActive = LocalSearchRouteActive.current
    val listState = rememberLazyListState()
    val status = this@SearchPager
    val queryState = rememberTextFieldState(status.searchText)
    val currentQuery by rememberUpdatedState(status.searchText)
    val updateStatus by rememberUpdatedState(onSearchStatusChange)
    LaunchedEffect(status.shouldExpand()) {
        if (status.shouldExpand()) {
            queryState.clearText()
            queryState.setTextAndPlaceCursorAtEnd(status.searchText)
        }
    }
    LaunchedEffect(queryState.text.toString()) {
        val text = queryState.text.toString()
        if (text != currentQuery) {
            listState.requestScrollToItem(0)
            updateStatus(status.copy(searchText = text))
        }
    }
    val railPadding = LocalSearchTopPadding.current
    val safeInsets = miuixSafeInsets()
    val horizontalInsets = Modifier.windowInsetsPadding(miuixPageHorizontalInsets())
    val safePadding = safeInsets.asPaddingValues()
    val searchPadding = remember(safePadding, railPadding) {
        object : PaddingValues {
            override fun calculateLeftPadding(layoutDirection: LayoutDirection) = 0.dp
            override fun calculateRightPadding(layoutDirection: LayoutDirection) = 0.dp
            override fun calculateTopPadding() = safePadding.calculateTopPadding() + railPadding() +
                GlassSearchOverlayDefaults.BarHeight + GlassSearchOverlayDefaults.VerticalPadding * 2
            override fun calculateBottomPadding() = 0.dp
        }
    }
    val expanded = status.shouldExpand() && routeActive
    // Miuix 的 GlassSearchOverlay 会用主题的 surface 铺满整页；本项目主页面的
    // surface 来自面板色，直接把页面盖成一整块深棕。搜索层只需要玻璃本身，
    // 这里临时把 surface 设透明，让底下的壁纸和页面内容透出来。
    // 不能 remember(baseScheme)：Miuix 的 Colors 是可变的 @Stable 对象，主题切换时
    // 只原地更新属性、对象引用不变。缓存下来的透明副本会停留在首次组合时的颜色
    // （深色主题下就是黑色 surface），搜索层于是永远铺一块纯黑。每次直接 copy 当前值。
    val searchColors = MiuixTheme.colorScheme.copy(surface = Color.Transparent)
    MiuixTheme(colors = searchColors, textStyles = MiuixTheme.textStyles) {
        SearchPagerContent(
            expanded = expanded,
            status = status,
            listState = listState,
            queryState = queryState,
            safeInsets = safeInsets,
            horizontalInsets = horizontalInsets,
            searchPadding = searchPadding,
            railPadding = railPadding,
            onDismiss = {
                listState.requestScrollToItem(0)
                updateStatus(status.copy(current = SearchStatus.Status.COLLAPSED, searchText = ""))
            },
            defaultResult = defaultResult,
            result = result,
        )
    }
}

@Composable
private fun SearchPagerContent(
    expanded: Boolean,
    status: SearchStatus,
    listState: LazyListState,
    queryState: TextFieldState,
    safeInsets: WindowInsets,
    horizontalInsets: Modifier,
    searchPadding: PaddingValues,
    railPadding: () -> Dp,
    onDismiss: () -> Unit,
    defaultResult: @Composable (LazyListState, PaddingValues) -> Unit,
    result: @Composable (LazyListState, PaddingValues) -> Unit,
) {
    val context = LocalContext.current
    val localWallpaperImage = LocalPageWallpaperImage.current
    val fallbackHomeImage = remember(context, HomeWallpaperStore.version, localWallpaperImage) {
        if (localWallpaperImage == null) {
            HomeWallpaperStore.load(HomeWallpaperStore.file(context))
        } else null
    }
    val wallpaperImage = localWallpaperImage ?: fallbackHomeImage
    val wallpaperDim = LocalPageWallpaperDim.current
    val videoPath = remember(context, HomeWallpaperStore.version) {
        HomeWallpaperStore.videoFile(context).absolutePath.takeIf {
            HomeWallpaperStore.videoFile(context).exists()
        }
    }
    Box(Modifier.fillMaxSize()) {
        GlassSearchOverlay(
            expanded = expanded,
            onDismissRequest = onDismiss,
            modifier = Modifier.zIndex(5f),
            horizontalInsetsModifier = horizontalInsets,
            label = status.label.ifBlank { stringResource(android.R.string.search_go) },
            scrollOffset = {
                when {
                    listState.layoutInfo.totalItemsCount == 0 -> 0f
                    listState.firstVisibleItemIndex > 0 -> Float.MAX_VALUE
                    else -> listState.firstVisibleItemScrollOffset.toFloat().coerceAtLeast(0f)
                }
            },
            topInsets = safeInsets.only(WindowInsetsSides.Top),
            searchTopPadding = railPadding,
            blurEnabled = LocalEnableBlur.current,
            material = rememberGlassSearchBarMaterial(),
            queryState = queryState,
        ) { query ->
            Box(Modifier.fillMaxSize()) {
                // 必须画在覆盖层内容里面、结果列表下面：GlassSearchOverlay 自己会在
                // 最底层按进度画一层 colors.surface 的遮罩，而 surface 被设成
                // Color.Transparent（RGB 为黑、alpha 为 0），它的 copy(alpha = progress)
                // 在展开时会变成不透明纯黑，把覆盖层外面的壁纸整块盖住。
                // 把壁纸放进内容层，位置就在遮罩之上、结果列表之下，黑屏才会真正消失。
                if (wallpaperImage != null) {
                    Image(
                        bitmap = wallpaperImage,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = wallpaperDim)),
                    )
                } else if (videoPath != null) {
                    VideoBackdrop(
                        path = videoPath,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = wallpaperDim)),
                    )
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(horizontalInsets)
                        .overScrollVertical(),
                ) {
                    if (query.isNotBlank()) {
                        result(listState, searchPadding)
                    } else {
                        defaultResult(listState, searchPadding)
                    }
                }
            }
        }
    }
}