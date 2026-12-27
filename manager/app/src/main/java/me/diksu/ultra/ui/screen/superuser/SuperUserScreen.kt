package me.diksu.ultra.ui.screen.superuser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import me.diksu.ultra.Natives
import me.diksu.ultra.ui.component.SearchStatus
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.navigation3.Navigator
import me.diksu.ultra.ui.navigation3.Route
import me.diksu.ultra.ui.viewmodel.SuperUserViewModel

@Composable
fun SuperUserPager(
    navigator: Navigator,
    bottomInnerPadding: Dp,
    isCurrentPage: Boolean = true,
) {
    val viewModel = viewModel<SuperUserViewModel>()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val latestIsCurrentPage by rememberUpdatedState(isCurrentPage)
    val initialResumeHandled = rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(isCurrentPage) {
        if (isCurrentPage) {
            val state = viewModel.uiState.value
            if (!state.hasLoaded && !state.isRefreshing) {
                viewModel.initializePreferences()
                viewModel.loadAppList()
            }
        } else if (!uiState.searchStatus.isCollapsed()) {
            viewModel.updateSearchStatus(uiState.searchStatus.copy(searchText = "", current = SearchStatus.Status.COLLAPSED))
        }
    }

    // 方案 3C：snapshot 为主；只在本页可见时临时打开 UID policy event fd，
    // 离开页面或退到后台立即关闭，避免长期持有一个会被 ksud unload 清理的 fd。
    LifecycleResumeEffect(isCurrentPage) {
        if (isCurrentPage && Natives.isFullFeatured()) {
            viewModel.startPolicyWatch()
        }
        onPauseOrDispose { viewModel.stopPolicyWatch() }
    }

    LifecycleResumeEffect(Unit) {
        if (initialResumeHandled.value && latestIsCurrentPage) {
            val state = viewModel.uiState.value
            if (!state.isRefreshing) {
                if (!state.hasLoaded) {
                    viewModel.initializePreferences()
                    viewModel.loadAppList()
                } else {
                    // Always re-query profiles on resume: the kernel profile may have
                    // changed outside the app (e.g. granted via the WebUI), which the
                    // isNeedRefresh flag cannot observe.
                    viewModel.loadAppList(resort = false)
                }
            }
        }
        initialResumeHandled.value = true
        onPauseOrDispose {}
    }

    // The panel is recreated on every search-status update. Remembering this
    // object keeps the heavy main list's parameters equal across those
    // recompositions, so Compose can skip it while the search transition runs.
    val actions = remember(viewModel, navigator) {
        SuperUserActions(
            onRefresh = { viewModel.loadAppList(force = true) },
            onOpenSulog = { navigator.push(Route.Sulog) },
            onSearchTextChange = { viewModel.updateSearchText(it) },
            onSearchStatusChange = { viewModel.updateSearchStatus(it) },
            onClearSearch = { viewModel.updateSearchText("") },
            onToggleShowSystemApps = { viewModel.toggleShowSystemApps() },
            onToggleShowOnlyPrimaryUserApps = { viewModel.toggleShowOnlyPrimaryUserApps() },
            onUpdateSortConfig = { viewModel.updateSortConfig(it) },
            onOpenProfile = { group ->
                navigator.push(Route.AppProfile(group.uid))
                viewModel.markNeedRefresh()
            },
        )
    }

    when (LocalUiMode.current) {
        UiMode.Miuix, UiMode.MiuixStock -> SuperUserPagerMiuix(
            uiState = uiState,
            actions = actions,
            bottomInnerPadding = bottomInnerPadding,
        )

        UiMode.Material -> SuperUserPagerMaterial(
            uiState = uiState,
            actions = actions,
            bottomInnerPadding = bottomInnerPadding,
        )
    }
}
