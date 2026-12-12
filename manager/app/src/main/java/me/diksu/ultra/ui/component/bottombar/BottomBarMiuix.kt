package me.diksu.ultra.ui.component.bottombar

import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.diksu.ultra.R
import me.diksu.ultra.ui.capability.NavEntry
import me.diksu.ultra.ui.capability.NavGate
import me.diksu.ultra.ui.capability.rememberNavGates
import me.diksu.ultra.ui.LocalMainPagerState
import me.diksu.ultra.ui.component.FloatingBottomBar
import me.diksu.ultra.ui.component.FloatingBottomBarItem
import me.diksu.ultra.ui.theme.LocalEnableFloatingBottomBar
import top.yukonga.miuix.kmp.basic.Badge
import top.yukonga.miuix.kmp.basic.BadgedBox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.NavigationItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AppSettings
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.OuterScreenApps
import top.yukonga.miuix.kmp.icon.symbol.PrivacySecurity
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun BottomBarMiuix(
    blurBackdrop: LayerBackdrop?,
    backdrop: Backdrop,
    navigationBadge: NavigationBadgeState,
    modifier: Modifier,
) {
    // 4.2：逐入口判定。不可用的条目只置灰自己，其余条目照常点击；整条导航不再降级。
    // 注意：这里**不能**写 `if (!Natives.isFullFeatured()) return` —— 内核未激活时
    // 整条底栏会消失，用户就再也进不去设置页改回来。判定交给下面的 rememberNavGates()。
    val mainState = LocalMainPagerState.current
    val gates = rememberNavGates()
    var pendingGate by remember { mutableStateOf<NavGate?>(null) }
    val destinations = BottomBarDestination.entries

    val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current

    val items = destinations.map { destination ->
        NavigationItem(
            label = stringResource(destination.label),
            icon = destination.icon,
        )
    }
    val guardedModifier = modifier.pointerInput(Unit) {
        detectTapGestures { }
    }
    if (!enableFloatingBottomBar) {
        GlassNavigationBar(
            items = items.mapIndexed { index, item ->
                GlassNavigationItem(
                    icon = item.icon,
                    label = item.label,
                    badge = rememberNavigationBadge(index, navigationBadge),
                )
            },
            selectedIndex = mainState.selectedPage,
            // The glass bar has one onSelect for the whole row, so gate it here: an
            // unavailable entry must not be reachable by tapping it either.
            onSelect = { index ->
                val gate = gates[destinations[index].navEntry] ?: NavGate.Open
                if (gate.available) {
                    mainState.animateToPage(index)
                } else {
                    pendingGate = gate
                }
            },
            backdrop = blurBackdrop.takeIf { isRuntimeShaderSupported() },
            modifier = guardedModifier.padding(horizontal = 24.dp).widthIn(max = 400.dp),
        )
    } else {
        val bottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            .let { inset -> if (inset != 0.dp) 8.dp + inset else 28.dp }
        FloatingBottomBar(
            modifier = guardedModifier
                .padding(start = 28.dp, end = 28.dp, bottom = bottomPadding),
            selectedIndex = mainState.selectedPage,
            // 悬浮栏支持横向拖动切换，拖动结束会直接回调这里；逐项判定不能只挂在 onClick 上。
            onSelected = { index ->
                val gate = gates[destinations[index].navEntry] ?: NavGate.Open
                if (gate.available) {
                    mainState.animateToPage(index)
                } else {
                    pendingGate = gate
                }
            },
            backdrop = backdrop,
            tabsCount = items.size,
            isBlurEnabled = isRuntimeShaderSupported(),
        ) { activateTab ->
            items.forEachIndexed { index, item ->
                val gate = gates[destinations[index].navEntry] ?: NavGate.Open
                FloatingBottomBarItem(
                    selected = mainState.selectedPage == index,
                    onClick = {
                        if (gate.available) {
                            activateTab(index)
                        } else {
                            pendingGate = gate
                        }
                    },
                    modifier = Modifier
                        .defaultMinSize(minWidth = 76.dp)
                        .alpha(if (gate.available) 1f else NavGateDisabledAlpha)
                ) {
                    // Icon and label take LocalContentColor so the FloatingBottomBar backdrop copy
                    // can recolor them to the accent tone inside the indicator pill.
                    val badge = navigationBadgeFor(index, navigationBadge, floating = true)
                    val icon: @Composable () -> Unit = {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                        )
                    }
                    if (badge != null) {
                        BadgedBox(badge = { badge() }) { icon() }
                    } else {
                        icon()
                    }
                    Text(
                        text = item.label,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Visible
                    )
                }
            }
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

enum class BottomBarDestination(
    @get:StringRes val label: Int,
    val icon: ImageVector,
) {
    Home(R.string.home, MiuixIcons.Symbol.HomeScreen.toImageVector()),
    SuperUser(R.string.superuser, MiuixIcons.Symbol.PrivacySecurity.toImageVector()),
    Module(R.string.module, MiuixIcons.Symbol.OuterScreenApps.toImageVector(weight = SymbolWeights.Max)),
    Setting(R.string.settings, MiuixIcons.Symbol.AppSettings.toImageVector())
}

/** 底栏入口与导航门禁入口一一对应；两者顺序都与 Pager 页序一致。 */
internal val BottomBarDestination.navEntry: NavEntry
    get() = when (this) {
        BottomBarDestination.Home -> NavEntry.Home
        BottomBarDestination.SuperUser -> NavEntry.SuperUser
        BottomBarDestination.Module -> NavEntry.Module
        BottomBarDestination.Setting -> NavEntry.Setting
    }

@Composable
internal fun rememberNavigationBadge(index: Int, state: NavigationBadgeState): (@Composable () -> Unit)? {
    if (index != BottomBarDestination.SuperUser.ordinal && index != BottomBarDestination.Module.ordinal) return null
    val currentState by rememberUpdatedState(state)
    return remember(index) { { navigationBadgeFor(index, currentState)?.invoke() } }
}

internal fun navigationBadgeFor(
    index: Int,
    state: NavigationBadgeState,
    floating: Boolean = false,
): (@Composable () -> Unit)? {
    val badge = badgeFor(index, state) ?: return null
    return when (badge.tone) {
        BadgeTone.Alert -> {
            {
                Badge {
                    Text(badge.count.toString())
                }
            }
        }

        BadgeTone.Accent -> {
            {
                Badge(
                    containerColor = if (floating) MiuixTheme.colorScheme.primaryContainer else MiuixTheme.colorScheme.primary,
                    contentColor = if (floating) MiuixTheme.colorScheme.onPrimaryContainer else MiuixTheme.colorScheme.onPrimary,
                ) {
                    Text(badge.count.toString())
                }
            }
        }
    }
}
