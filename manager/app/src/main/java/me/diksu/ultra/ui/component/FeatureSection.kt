package me.diksu.ultra.ui.component

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.component.material.SegmentedRadioItem
import me.diksu.ultra.ui.component.material.SegmentedSwitchItem
import me.diksu.ultra.ui.component.material.TopBarBackButton
import me.diksu.ultra.ui.isMiuixFamily
import me.diksu.ultra.ui.component.miuix.MiuixGlassCard
import me.diksu.ultra.ui.theme.LocalEnableBlur
import me.diksu.ultra.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import me.diksu.ultra.ui.component.miuix.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiuixIconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.basic.TextButton as MiuixTextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.preference.RadioButtonLocation
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme as miuixColors

/** 特性页共用的顶栏与页面骨架。 */
/**
 * 特性页顶栏。
 *
 * 之前这里自绘了一个 20sp 左对齐的大标题顶栏（ae7c7944），观感与系统其它
 * 页面不一致。现在恢复成标准的 miuix 顶栏 —— 改动前是 MiuixTopAppBar，
 * 0.9.5 起改名为 GlassTopAppBar。
 *
 * 保留这个函数名和签名，是为了让 11 个调用页不必逐个改；外观统一由这里
 * 决定。Material 皮肤不走这个函数（它本来就是左对齐的 M3 TopAppBar）。
 */
@Composable
fun FeatureTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = true,
    backdrop: LayerBackdrop? = null,
    scrollBehavior: ScrollBehavior? = null,
    // 额外动作槽位。GlassTopAppBar 没有直接的 actions 尾槽，这里放进
    // navigationIcon 之后用一个空 Row 承载，保持调用方签名不变。
    actions: @Composable RowScope.() -> Unit = {},
) {
    GlassTopAppBar(
        title = title,
        backdrop = backdrop,
        progressiveBlur = backdrop != null,
        scrollBehavior = scrollBehavior,
        navigationIcon = {
            if (onBack != null) {
                GlassIconButton(onClick = onBack) {
                    MiuixIcon(
                        imageVector = MiuixIcons.Symbol.ChevronBackward.toImageVector(),
                        contentDescription = null,
                        tint = miuixColors.onBackground,
                    )
                }
            }
        },
        actions = {
            Row { actions() }
            if (onRefresh != null) {
                GlassIconButton(onClick = { if (refreshEnabled) onRefresh() }) {
                    MiuixIcon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        tint = miuixColors.onBackground.copy(
                            alpha = if (refreshEnabled) 1f else 0.38f,
                        ),
                    )
                }
            }
        },
    )
}

@Composable
fun FeatureScaffold(
    title: String,
    onBack: () -> Unit,
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = true,
    content: @Composable (PaddingValues) -> Unit,
) {
    if (LocalUiMode.current.isMiuixFamily) {
        val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
        val scrollBehavior = MiuixScrollBehavior()
        MiuixScaffold(
            // 外层面板（MainActivity 的圆角面板）已经把垂直方向的 inset
            // consume 掉了，Scaffold 再用默认的 safeDrawing 会拿到 0。
            // 与 AboutMiuix / AppProfileMiuix 的既有做法保持一致。
            contentWindowInsets = WindowInsets.systemBars
                .add(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Horizontal),
            topBar = {
                FeatureTopBar(
                    title = title,
                    onBack = onBack,
                    onRefresh = onRefresh,
                    refreshEnabled = refreshEnabled,
                    backdrop = backdrop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            Box(
                modifier = (if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
            ) {
                content(padding)
            }
        }
    } else {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(title) },
                    navigationIcon = { TopBarBackButton(onClick = onBack) },
                    actions = {
                        if (onRefresh != null) {
                            androidx.compose.material3.IconButton(
                                onClick = onRefresh,
                                enabled = refreshEnabled,
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null)
                            }
                        }
                    },
                )
            },
        ) { padding -> content(padding) }
    }
}

@Composable
fun FeatureSectionTitle(text: String) {
    if (LocalUiMode.current.isMiuixFamily) {
        SmallTitle(text = text, modifier = Modifier.padding(top = 12.dp))
    } else {
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 2.dp),
        )
    }
}

@Composable
fun FeatureCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    if (LocalUiMode.current.isMiuixFamily) {
        MiuixGlassCard(modifier = modifier.padding(top = 12.dp).fillMaxWidth()) {
            Column { content() }
        }
    } else {
        Card(modifier = modifier.padding(top = 8.dp).fillMaxWidth()) {
            Column { content() }
        }
    }
}

@Composable
fun FeatureRadioRow(
    title: String,
    summary: String?,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    if (LocalUiMode.current.isMiuixFamily) {
        RadioButtonPreference(
            title = title,
            summary = summary.orEmpty(),
            radioButtonLocation = RadioButtonLocation.End,
            selected = selected,
            onClick = { if (enabled) onClick() },
        )
    } else {
        SegmentedRadioItem(
            title = title,
            summary = summary,
            selected = selected,
            enabled = enabled,
            onClick = onClick,
        )
    }
}

@Composable
fun FeatureSwitchRow(
    title: String,
    summary: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    if (LocalUiMode.current.isMiuixFamily) {
        SwitchPreference(
            title = title,
            summary = summary.orEmpty(),
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    } else {
        SegmentedSwitchItem(
            title = title,
            summary = summary,
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

/** 页面主操作，不使用带右箭头的导航行充当提交按钮。 */
@Composable
fun FeatureActionButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (LocalUiMode.current.isMiuixFamily) {
        MiuixTextButton(
            text = text,
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary(),
        )
    } else {
        Button(onClick = onClick, enabled = enabled, modifier = modifier.fillMaxWidth()) {
            Text(text)
        }
    }
}

@Composable
fun FeatureProgress(visible: Boolean, modifier: Modifier = Modifier) {
    if (!visible) return
    Box(
        modifier = modifier.fillMaxWidth().padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (LocalUiMode.current.isMiuixFamily) {
            InfiniteProgressIndicator()
        } else {
            CircularProgressIndicator()
        }
    }
}

@Composable
fun FeatureValueRow(label: String, value: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FeatureText(text = label, muted = true, modifier = Modifier.weight(1f))
        FeatureText(text = value)
    }
}

@Composable
fun FeatureMessage(text: String, error: Boolean = false, modifier: Modifier = Modifier) {
    FeatureText(
        text = text,
        size = 13,
        color = if (LocalUiMode.current.isMiuixFamily) {
            if (error) miuixColors.error else miuixColors.primary
        } else if (error) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        },
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
fun FeatureText(
    text: String,
    muted: Boolean = false,
    size: Int = 14,
    modifier: Modifier = Modifier,
    color: Color? = null,
) {
    if (LocalUiMode.current.isMiuixFamily) {
        MiuixText(
            text = text,
            fontSize = size.sp,
            color = color ?: if (muted) miuixColors.onSurfaceVariantSummary else miuixColors.onSurface,
            modifier = modifier,
        )
    } else {
        Text(
            text = text,
            fontSize = size.sp,
            color = color ?: if (muted) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = modifier,
        )
    }
}
