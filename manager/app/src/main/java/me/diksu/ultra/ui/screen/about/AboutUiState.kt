package me.diksu.ultra.ui.screen.about

import androidx.compose.runtime.Immutable

@Immutable
data class AboutUiState(
    val title: String,
    val appName: String,
    val versionName: String,
    val links: List<LinkInfo>,
    /** Where this build comes from: the fork, the baseline it forked from, and its author. */
    val provenance: List<LinkInfo> = emptyList(),
)

@Immutable
data class AboutScreenActions(
    val onBack: () -> Unit,
    val onOpenLink: (String) -> Unit,
    /** Opens the generated list of third-party libraries and their licences. */
    val onOpenLicences: () -> Unit = {},
    /** Opens the page listing manager / kernel module / ksud versions side by side. */
    val onOpenVersionDetails: () -> Unit = {},
    /** 连续点击图标进入隐藏小游戏。 */
    val onOpenEasterEgg: () -> Unit = {},
)
