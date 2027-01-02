package me.diksu.ultra.ui.screen.kerneltools

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import me.diksu.ultra.R
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.component.dialog.AppAlertDialog
import me.diksu.ultra.ui.component.material.ExpressiveTabRow
import me.diksu.ultra.ui.theme.LocalEnableBlur
import me.diksu.ultra.ui.util.rememberBlurBackdrop
import me.diksu.ultra.ui.isMiuixFamily
import me.diksu.ultra.ui.navigation3.LocalNavigator
import me.diksu.ultra.ui.screen.spoof.SpoofContent
import me.diksu.ultra.ui.screen.spoof.SpoofViewModel
import me.diksu.ultra.ui.screen.umount.UmountContent
import me.diksu.ultra.ui.screen.umount.UmountPathsViewModel
import me.diksu.ultra.ui.screen.uts.UtsContent
import me.diksu.ultra.ui.screen.uts.UtsViewModel
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow

/**
 * UTS 视图、CPU/版本伪装、Umount 路径管理的统一入口。
 *
 * 三个子页保留各自的 ViewModel 和状态；顶部只保留一个返回/刷新。
 * UTS 有未保存更改时，返回或刷新会先确认，切换 tab 不会丢状态。
 */
@Composable
fun KernelToolsScreen() {
    val navigator = LocalNavigator.current
    val utsVm: UtsViewModel = viewModel()
    val spoofVm: SpoofViewModel = viewModel()
    val umountVm: UmountPathsViewModel = viewModel()
    val utsState by utsVm.state.collectAsStateWithLifecycle()
    val spoofState by spoofVm.state.collectAsStateWithLifecycle()
    val umountState by umountVm.state.collectAsStateWithLifecycle()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var confirmBack by remember { mutableStateOf(false) }
    var confirmRefresh by remember { mutableStateOf(false) }
    val tabs = listOf(
        stringResource(R.string.kernel_tools_tab_uts),
        stringResource(R.string.kernel_tools_tab_spoof),
        stringResource(R.string.kernel_tools_tab_umount),
    )
    val utsDirty = utsState.hasChanges
    val enableBlur = LocalEnableBlur.current
    val tabBackdrop = rememberBlurBackdrop(enableBlur) ?: rememberLayerBackdrop()
    val refreshEnabled = when (selectedTab) {
        0 -> !utsState.loading && !utsState.busy
        1 -> !spoofState.loading && !spoofState.busy
        else -> !umountState.loading && !umountState.busy
    }

    FeatureScaffold(
        title = stringResource(R.string.kernel_tools_title),
        onBack = {
            if (selectedTab == 0 && utsDirty) confirmBack = true else navigator.pop()
        },
        onRefresh = {
            when (selectedTab) {
                0 -> if (utsDirty) confirmRefresh = true else utsVm.refresh()
                1 -> spoofVm.refresh()
                else -> umountVm.refresh()
            }
        },
        refreshEnabled = refreshEnabled,
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (LocalUiMode.current.isMiuixFamily) {
                GlassSegmentedTabRow(
                    tabs = tabs,
                    selectedIndex = selectedTab,
                    onSelect = { selectedTab = it },
                    backdrop = tabBackdrop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            } else {
                ExpressiveTabRow(
                    selectedTabIndex = selectedTab,
                    tabs = tabs,
                    onTabClick = { selectedTab = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                val contentModifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)
                val contentPadding = PaddingValues(bottom = 24.dp)
                when (selectedTab) {
                    0 -> UtsContent(utsVm, utsState, contentModifier, contentPadding)
                    1 -> SpoofContent(spoofVm, spoofState, contentModifier, contentPadding)
                    else -> UmountContent(umountVm, umountState, contentModifier, contentPadding)
                }
            }
        }
    }

    if (confirmBack) {
        AppAlertDialog(
            title = stringResource(R.string.feature_discard_title),
            onDismissRequest = { confirmBack = false },
            confirmText = stringResource(R.string.feature_discard),
            onConfirm = { confirmBack = false; navigator.pop() },
            dismissText = stringResource(R.string.feature_keep_editing),
        ) {
            FeatureText(text = stringResource(R.string.feature_discard_summary))
        }
    }
    if (confirmRefresh) {
        AppAlertDialog(
            title = stringResource(R.string.feature_discard_title),
            onDismissRequest = { confirmRefresh = false },
            confirmText = stringResource(R.string.feature_refresh),
            onConfirm = { confirmRefresh = false; utsVm.refresh() },
            dismissText = stringResource(R.string.feature_keep_editing),
        ) {
            FeatureText(text = stringResource(R.string.feature_refresh_warning))
        }
    }
}
