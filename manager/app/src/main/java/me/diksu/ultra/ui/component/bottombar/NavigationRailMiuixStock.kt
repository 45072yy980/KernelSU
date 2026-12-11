package me.diksu.ultra.ui.component.bottombar

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import me.diksu.ultra.R
import me.diksu.ultra.data.repository.SettingsRepositoryImpl
import me.diksu.ultra.ui.capability.NavGate
import me.diksu.ultra.ui.capability.rememberNavGates
import me.diksu.ultra.ui.LocalMainPagerState
import top.yukonga.miuix.kmp.basic.NavigationRail
import top.yukonga.miuix.kmp.basic.NavigationRailItem
import top.yukonga.miuix.kmp.basic.NavigationRailValue
import top.yukonga.miuix.kmp.basic.rememberNavigationRailState
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun NavigationRailMiuixStock(
    navigationBadge: NavigationBadgeState,
    modifier: Modifier = Modifier,
) {
    val mainState = LocalMainPagerState.current
    // 4.2：逐入口判定。不可用的条目只置灰自己，其余条目照常点击；整条导航不再降级。
    val gates = rememberNavGates()
    var pendingGate by remember { mutableStateOf<NavGate?>(null) }
    val destinations = BottomBarDestination.entries

    val items = destinations.map { destination ->
        Pair(stringResource(destination.label), destination.icon)
    }
    val settingsRepo = remember { SettingsRepositoryImpl() }
    val state = rememberNavigationRailState(
        initialValue = if (settingsRepo.navigationRailExpanded) {
            NavigationRailValue.Expanded
        } else {
            NavigationRailValue.Collapsed
        },
    )
    LaunchedEffect(state.currentValue) {
        settingsRepo.navigationRailExpanded = state.isExpanded
    }

    NavigationRail(
        modifier = modifier,
        state = state,
        color = MiuixTheme.colorScheme.surface,
        expandContentDescription = stringResource(R.string.nav_rail_expand),
        collapseContentDescription = stringResource(R.string.nav_rail_collapse),
    ) {
        items.forEachIndexed { index, (label, icon) ->
            val gate = gates[destinations[index].navEntry] ?: NavGate.Open
            NavigationRailItem(
                modifier = Modifier.alpha(if (gate.available) 1f else NavGateDisabledAlpha),
                selected = mainState.selectedPage == index,
                onClick = {
                    if (gate.available) {
                        mainState.animateToPage(index)
                    } else {
                        pendingGate = gate
                    }
                },
                icon = icon,
                label = label,
                badge = navigationBadgeFor(index, navigationBadge),
            )
        }
    }

    NavGateDialog(
        gate = pendingGate,
        onDismiss = { pendingGate = null },
        onGoHome = {
            pendingGate = null
            mainState.animateToPage(0)
        },
    )
}

// ── 页面安全区工具 ─────────────────────────────────────────────────────────
// 上游 0.9.5 把导航栏改成「容器包内容」的形态，这几个函数会额外叠加 rail
// 占用的宽度（LocalRailInsets）。我们的底栏仍是并列布局，rail 不覆盖内容，
// 所以这里只保留真正的系统安全区部分。

@Composable
internal fun miuixSafeInsets(): WindowInsets =
    WindowInsets.systemBars.union(WindowInsets.captionBar).union(WindowInsets.displayCutout)

@Composable
internal fun miuixPageHorizontalInsets(): WindowInsets {
    val safeInsets = miuixSafeInsets().only(WindowInsetsSides.Horizontal)
    return LocalRailInsets.current?.let { safeInsets.add(it) } ?: safeInsets
}

@Composable
internal fun Modifier.miuixPageTopBarInsets(): Modifier =
    windowInsetsPadding(miuixPageHorizontalInsets())
        .windowInsetsPadding(miuixSafeInsets().only(WindowInsetsSides.Top))

/**
 * 页面与侧边导航栏共用的几个局部状态。
 *
 * 上游 0.9.5 把导航栏改成「容器包内容」的形态，页面通过这几个
 * CompositionLocal 感知侧栏的宽度与标题透明度。我们的底栏仍是并列布局，
 * rail 不覆盖内容，所以 [LocalRailInsets] 永远为 null —— 这里保留完整的
 * 类型定义，让上游同步过来的页面代码能原样编译，行为上退化成纯系统安全区。
 */
internal val LocalRailTitleAlpha = compositionLocalOf<() -> Float> { { 1f } }
internal val LocalRailCenterObstructionStart = compositionLocalOf<() -> Dp> { { Dp.Unspecified } }
private val LocalRailInsets = compositionLocalOf<RailInsets?> { null }

private class RailInsets(private val start: () -> Dp) : WindowInsets {
    override fun getLeft(density: Density, layoutDirection: LayoutDirection): Int =
        if (layoutDirection == LayoutDirection.Ltr) with(density) { start().roundToPx() } else 0

    override fun getRight(density: Density, layoutDirection: LayoutDirection): Int =
        if (layoutDirection == LayoutDirection.Rtl) with(density) { start().roundToPx() } else 0

    override fun getTop(density: Density) = 0
    override fun getBottom(density: Density) = 0
}
