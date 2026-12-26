package me.diksu.ultra.ui.screen.home
import android.content.Context


import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.filled.VolunteerActivism
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import me.diksu.ultra.ui.BackgroundDim
import me.diksu.ultra.KernelVersion
import me.diksu.ultra.Natives
import me.diksu.ultra.R
import me.diksu.ultra.ui.theme.LocalHomeCardBlur
import me.diksu.ultra.ui.theme.LocalSimpleMode
import me.diksu.ultra.ui.theme.LocalGlassNotice
import me.diksu.ultra.ui.theme.LocalGlassWallpaper
import me.diksu.ultra.ui.PanelMetrics
import me.diksu.ultra.ui.component.ManagerHiddenRecovery
import me.diksu.ultra.ui.component.WarningLevel
import me.diksu.ultra.ui.component.dialog.rememberConfirmDialog
import me.diksu.ultra.ui.component.miuix.SoftLightCardBackground
import me.diksu.ultra.ui.component.miuix.WarningCard
import me.diksu.ultra.ui.component.statustag.StatusTag
import me.diksu.ultra.ui.theme.LocalEnableBlur
import me.diksu.ultra.ui.util.module.LatestVersionInfo
import me.diksu.ultra.ui.util.HomeWallpaperStore
import me.diksu.ultra.ui.util.rememberWallpaperSet
import me.diksu.ultra.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun HomePagerMiuix(
    state: HomeUiState,
    actions: HomeActions,
    bottomInnerPadding: Dp,
) {
    val enableBlur = LocalEnableBlur.current
    val backdrop = rememberBlurBackdrop(enableBlur)
    Scaffold(
        popupHost = { },
        // 首页没有 topBar，内容直接顶到屏幕最上面。这里只取 Horizontal 的话，
        // 状态栏/挖孔那一块完全没有内边距，居中文字会被前摄挖孔压住。
        // 用 safeDrawing 的顶部而不是 systemBars：挖孔（displayCutout）比
        // 状态栏更高，只有 systemBars 仍然会差一截。
        contentWindowInsets = WindowInsets.systemBars
            .add(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxHeight()
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .padding(horizontal = 12.dp),
                contentPadding = innerPadding,
                overscrollEffect = null,
            ) {
                item {
                    // The notice cards are the same frosted panes as the status card below
                    // them, so they sample the very same wallpaper: read it here, once, and
                    // hand it down through LocalGlassWallpaper. When there is nothing to
                    // blur -- the switch is off, or no wallpaper is set -- glassed stays
                    // false and every card keeps its own tinted face.
                    val noticeContext = LocalContext.current
                    val noticeVersion = HomeWallpaperStore.version
                    val noticeWallpaper = remember(noticeContext, noticeVersion) {
                        HomeWallpaperStore.load(HomeWallpaperStore.file(noticeContext))
                    }
                    val noticeBlur = LocalHomeCardBlur.current
                    val noticeGlassed = noticeBlur && noticeWallpaper != null
                    Column(
                        modifier = Modifier.padding(top = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CompositionLocalProvider(
                            LocalGlassNotice provides noticeGlassed,
                            LocalGlassWallpaper provides if (noticeGlassed) noticeWallpaper else null,
                        ) {
                        // Simplicity mode keeps only the status card: no update prompt, no
                        // notices, no guard banner. The checks still run, so turning the
                        // switch back off reveals whatever is relevant at that moment.
                        val simpleMode = LocalSimpleMode.current
                        if (!simpleMode) {
                        if (state.checkUpdateEnabled) {
                            UpdateCard(state = state, actions = actions)
                        }
                        if (state.showManagerPrBuildWarning) {
                            WarningCard(stringResource(id = R.string.home_pr_build_warning), level = WarningLevel.Notice)
                        } else if (state.showKernelPrBuildWarning) {
                            WarningCard(stringResource(id = R.string.home_pr_kernel_warning), level = WarningLevel.Notice)
                        }
                        if (state.showGkiWarning) {
                            WarningCard(stringResource(id = R.string.home_gki_warning), level = WarningLevel.Notice)
                        }
                        if (state.requiresNewKernel) {
                            WarningCard(
                                stringResource(
                                    id = if (state.canInstallKernelUpdate) R.string.require_kernel_version else R.string.require_kernel_version_gki
                                ),
                                onClick = if (state.canInstallKernelUpdate) actions.onInstallClick else null
                            )
                        }
                        if (state.requiresNewManager) {
                            WarningCard(
                                stringResource(
                                    id = R.string.require_manager_version
                                )
                            )
                        }
                        if (state.showLkmUpdate) {
                            WarningCard(
                                message = stringResource(R.string.home_lkm_update_available),
                                level = WarningLevel.Notice,
                                onClick = actions.onInstallClick,
                            )
                        }
                        if (state.showRootWarning) {
                            WarningCard(stringResource(id = R.string.grant_root_failed))
                        }
                        if (state.isLateLoadMode) {
                            JailbreakGuardCard(modifier = Modifier.fillMaxWidth())
                        }
                        }
                        }
                        StatusCard(
                            state = state,
                            actions = actions,
                        )
                        // 状态卡下面的一条语录。简洁模式只留状态卡，这条也跟着走。
                        QuoteBanner(
                                modifier = Modifier.fillMaxWidth(),
                                onOpenSettings = actions.onOpenThemeSettings,
                            )
                        // 两块统计：已授权的超级用户数、已装的模块数。
                        HomeStatRow(
                            moduleCount = state.moduleCount,
                            superuserCount = state.superuserCount,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        InfoCard(
                            systemInfo = state.systemInfo,
                            zygiskImplementation = state.zygiskImplementation,
                            metaModuleImplementation = state.metaModuleImplementation,
                            xposedImplementation = state.xposedImplementation,
                            susfsVersion = state.susfsVersion,
                            hookType = state.hookType,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SupportLinks(
                            onOpenUrl = actions.onOpenUrl,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(
                            Modifier.height(
                                bottomInnerPadding +
                                    // A little more than the bars themselves, so the last card
                                    // does not come to rest against the navigation bar when the
                                    // list is scrolled all the way down.
                                    24.dp +
                                    if (!Natives.isFullFeatured())
                                        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                                    else 0.dp
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateCard(
    state: HomeUiState,
    actions: HomeActions,
) {
    val newVersion = state.latestVersionInfo
    val title = stringResource(id = R.string.module_changelog)
    val updateText = stringResource(id = R.string.module_update)
    val updateDialog = rememberConfirmDialog(onConfirm = { actions.onOpenUrl(newVersion.downloadUrl) })

    AnimatedVisibility(
        visible = state.hasUpdate,
        enter = fadeIn() + expandVertically(),
        exit = shrinkVertically() + fadeOut()
    ) {
        WarningCard(
            message = stringResource(id = R.string.new_version_available, newVersion.versionCode),
            level = WarningLevel.Notice,
            onClick = {
                if (newVersion.changelog.isEmpty()) {
                    actions.onOpenUrl(newVersion.downloadUrl)
                } else {
                    updateDialog.showConfirm(
                        title = title,
                        content = newVersion.changelog,
                        markdown = true,
                        confirm = updateText
                    )
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusCard(
    state: HomeUiState,
    actions: HomeActions,
) {
    Column {
        // While the manager and ksud disagree, a tap on the card opens this instead of the
        // install flow; otherwise the card behaves exactly as it did before.
        var showKsudDialog by remember { mutableStateOf(false) }
        // Also visible while the update is still running, so leaving and returning to the
        // home screen does not lose the outcome.
        if (showKsudDialog || state.ksudUpdate != KsudUpdateStatus.Idle) {
            KsudUpdateDialog(
                state = state,
                onConfirm = actions.onUpdateKsud,
                onDismiss = {
                    showKsudDialog = false
                    actions.onDismissKsudUpdate()
                },
            )
        }
        when {
            state.ksuVersion != null -> {
                val workingState = buildString {
                    if (state.isSafeMode) {
                        append(" [${stringResource(id = R.string.safe_mode)}]")
                    }
                    if (state.isLateLoadMode) {
                        append(" [${stringResource(id = R.string.jailbreak_mode)}]")
                    }
                }
                val workingMode = when (state.lkmMode) {
                    null -> null
                    true -> "LKM"
                    else -> "GKI"
                }
                val workingText = "${stringResource(id = R.string.home_working)}$workingState"

                // The status card may carry a picture of its own; re-read when it is replaced.
                val statusContext = LocalContext.current
                val statusVersion = HomeWallpaperStore.version
                val statusImage = remember(statusContext, statusVersion) {
                    HomeWallpaperStore.load(HomeWallpaperStore.statusFile(statusContext))
                }
                val homeWallpaper = remember(statusContext, statusVersion) {
                    HomeWallpaperStore.load(HomeWallpaperStore.file(statusContext))
                }
                // With no picture of its own, the card over a wallpaper is frosted glass: the
                // backdrop itself, aligned to the window and blurred under the same dimming, so
                // the card is a pane of the page rather than a colour sampled out of it.
                // The frost is opt-in: the home card blur switch has to be on, and
                // then a wallpaper has to be behind the card with no per-card image
                // of its own. Same shape as upstream, just gated on the setting.
                val homeCardBlur = LocalHomeCardBlur.current
                val glassBackdrop = homeCardBlur && statusImage == null && homeWallpaper != null
                // A video backdrop has no still to sample, but the card must not fall back to
                // the theme gradient over a photograph — a smoked pane suits the moving picture.
                val movingBackdrop = statusImage == null &&
                    remember(statusContext, statusVersion) {
                        HomeWallpaperStore.videoFile(statusContext).exists()
                    }
                // Over a picture (its own or the glass) the text is the same bright tint the info
                // card uses; on the theme's gradient it is plain black.
                val statusTitleColor = when {
                    statusImage != null || glassBackdrop || movingBackdrop ->
                        lerp(colorScheme.primary, Color.White, 0.65f)
                    else -> Color.Black
                }
                val statusSubColor = when {
                    statusImage != null || glassBackdrop || movingBackdrop ->
                        lerp(colorScheme.primary, Color.White, 0.8f)
                    else -> Color.Black
                }
                // A solid base under everything: the glass covers it when there is a wallpaper,
                // and without one this theme gradient is the card's own face.
                val cardBrush = if (movingBackdrop || glassBackdrop) {
                    Brush.verticalGradient(
                        listOf(
                            Color.Black.copy(alpha = 0.30f),
                            Color.Black.copy(alpha = 0.18f),
                        )
                    )
                } else {
                    Brush.verticalGradient(
                        listOf(
                            colorScheme.primaryContainer,
                            colorScheme.secondaryContainer,
                        )
                    )
                }

                val cardShape = RoundedCornerShape(16.dp)
                // 卡片只有一层：阴影留在外层负责压边，内容全部排进 Card 里。
                // 以前是一摞 fillMaxSize 的叠加层（标题、LKM、大图标各占满整张卡，
                // 再靠 offset 挪位置），行高一变就互相压到，装饰图标还会被卡片裁掉。
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        // shadow 不再 clip：按压反馈会把卡片稍微放大/倾斜，
                        // 一旦在原尺寸上裁剪，边缘就会被切掉一条。
                        .shadow(12.dp, cardShape, clip = false),
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.defaultColors(color = Color.Transparent),
                        onClick = {
                            if (state.hasVersionMismatch) {
                                showKsudDialog = true
                            } else if (!state.isLateLoadMode) {
                                actions.onInstallClick()
                            }
                        },
                        showIndication = state.hasVersionMismatch || !state.isLateLoadMode,
                        pressFeedbackType = PressFeedbackType.Tilt,
                    ) {
                        Box(modifier = Modifier.fillMaxWidth()) {
                            when {
                                // 页面有壁纸就磨砂：卡片是页面的一块玻璃，跟着卡片一起转。
                                glassBackdrop -> SoftLightCardBackground(shape = cardShape)
                                // 卡片自带图片时，图片本身就是底。
                                statusImage != null -> Image(
                                    bitmap = statusImage,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.matchParentSize(),
                                )
                                // 都没有就是主题渐变；视频背景沿用同一块烟熏板。
                                else -> Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(brush = cardBrush, shape = cardShape),
                                )
                            }
                            // 右下角的大圆是这张卡的设计：故意画到卡片外面一圈，由卡片
                            // 裁出一段弧。用 matchParentSize 让它不参与卡片尺寸计算，
                            // 卡片高度只由左边的文字决定。
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .offset(27.dp, 31.dp),
                                contentAlignment = Alignment.BottomEnd,
                            ) {
                                Icon(
                                    modifier = Modifier.size(110.dp),
                                    imageVector = Icons.Rounded.CheckCircleOutline,
                                    tint = colorScheme.primary.copy(alpha = 0.8f),
                                    contentDescription = null,
                                )
                            }
                            // 右下角大勾偏移 27/31 后仍会伸进卡片约 83dp；右侧留出 92dp，
                            // 让长标题、版本和自定义徽标只换行，不会被图标压住。
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, top = 14.dp, end = 92.dp, bottom = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = workingText,
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = statusTitleColor,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = stringResource(
                                                R.string.home_working_version,
                                                "${state.ksuVersion}-${state.kernelUAPIVersion}"
                                            ),
                                            fontSize = 15.sp,
                                            color = statusSubColor,
                                        )
                                        if (state.showCustomLkmBadge) {
                                            StatusTag(
                                                label = stringResource(R.string.home_lkm_custom),
                                                contentColor = colorScheme.onTertiaryContainer,
                                                backgroundColor = colorScheme.tertiaryContainer,
                                            )
                                        }
                                    }
                                    if (workingMode != null) {
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            text = workingMode,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = statusSubColor,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            state.kernelVersion.isGKI() -> {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Card(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (!state.isLateLoadMode) {
                                // Offer the exploit jailbreak or the ordinary install flow.
                                actions.onNotInstalledClick()
                            }
                        },
                        showIndication = !state.isLateLoadMode,
                        pressFeedbackType = PressFeedbackType.Tilt
                    ) {
                        BasicComponent(
                            title = stringResource(R.string.home_not_installed),
                            summary = stringResource(R.string.home_click_to_install),
                            startAction = {
                                Icon(
                                    Icons.Rounded.ErrorOutline,
                                    stringResource(R.string.home_not_installed),
                                    modifier = Modifier.padding(end = 6.dp),
                                    tint = colorScheme.onBackground,
                                )
                            },
                            endActions = {
                                if (state.isSELinuxPermissive) {
                                    TextButton(
                                        text = stringResource(R.string.home_jailbreak),
                                        onClick = actions.onJailbreakClick,
                                        colors = ButtonDefaults.textButtonColorsPrimary()
                                    )
                                }
                            }
                        )
                    }
                }
            }

            else -> {
                Card(
                    onClick = {
                        if (!state.isLateLoadMode) {
                            actions.onInstallClick()
                        }
                    },
                    showIndication = !state.isLateLoadMode,
                    pressFeedbackType = PressFeedbackType.Tilt
                ) {
                    BasicComponent(
                        title = stringResource(R.string.home_unsupported),
                        summary = stringResource(R.string.home_unsupported_reason),
                        startAction = {
                            Icon(
                                Icons.Rounded.ErrorOutline,
                                stringResource(R.string.home_unsupported),
                                modifier = Modifier.padding(end = 16.dp),
                                tint = colorScheme.onBackground,
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SupportLinks(
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val learnMoreUrl = stringResource(R.string.home_learn_kernelsu_url)
    val wallpaperSet = rememberWallpaperSet()
    // The card's own fill is the panel's, which is 0: these icons sit on the picture itself.
    // The theme's onBackground is the theme's own dark, so over a picture they were smudges.
    val iconColor = if (wallpaperSet) {
        lerp(colorScheme.primary, Color.White, 0.65f)
    } else {
        Color.Black
    }

    // 卡片直接用面板给的 surface：有图时它是全透明的，卡片只剩下文字压在照片上；没图时
    // 面板给它一层浅色，卡片重新有面，不再是一行行裸文字。透明度已在 MainActivity 里
    // 按有没有图设好，这里再乘一次就会把没图时的卡片又抹成透明。
    // 状态卡故意不跟这个规则：无论背景是什么，它都得保持自己的可读性。
    Card(
        modifier = modifier,
        colors = CardDefaults.defaultColors(
            color = colorScheme.surface
        ),
    ) {
        ArrowPreference(
            title = stringResource(R.string.home_support_title),
            summary = stringResource(R.string.home_support_content),
            startAction = {
                Icon(
                    imageVector = Icons.Filled.VolunteerActivism,
                    contentDescription = stringResource(R.string.home_support_title),
                    modifier = Modifier.padding(end = 6.dp),
                    tint = iconColor,
                )
            },
            onClick = { onOpenUrl("https://patreon.com/weishu") },
        )
        ArrowPreference(
            title = stringResource(R.string.home_learn_kernelsu),
            summary = stringResource(R.string.home_click_to_learn_kernelsu),
            startAction = {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.MenuBook,
                    contentDescription = stringResource(R.string.home_learn_kernelsu),
                    modifier = Modifier.padding(end = 6.dp),
                    tint = iconColor,
                )
            },
            onClick = { onOpenUrl(learnMoreUrl) },
        )
    }
}

@Composable
private fun InfoCard(
    systemInfo: SystemInfo,
    zygiskImplementation: String? = null,
    metaModuleImplementation: String? = null,
    xposedImplementation: String? = null,
    susfsVersion: String? = null,
    hookType: String? = null,
    modifier: Modifier = Modifier,
) {
    val wallpaperSet = rememberWallpaperSet()
    // Over a picture the icon has to be as bright as the text beside it: the theme's own
    // onSurface is a grey chosen for a solid surface, and on a photograph it is a smudge.
    val infoIconColor = if (wallpaperSet) {
        lerp(colorScheme.primary, Color.White, 0.65f)
    } else {
        Color.Black
    }

    @Composable
    fun InfoText(
        icon: ImageVector,
        title: String,
        content: String,
        bottomPadding: Dp = 24.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = bottomPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                modifier = Modifier
                    .padding(end = 12.dp)
                    .size(24.dp),
                tint = infoIconColor,
            )
            Column {
                Text(
                    text = title,
                    fontSize = MiuixTheme.textStyles.headline1.fontSize,
                    fontWeight = FontWeight.Medium,
                    // As bright as white gets while still carrying the theme's hue: over a picture
                    // the page's own dark text vanished, and plainly white text reads as a different
                    // app. Only the text moves 鈥?the components keep the scheme they had.
                    // With no picture the page is the plain light one, and there the text is black.
                    color = if (wallpaperSet) lerp(colorScheme.primary, Color.White, 0.65f) else Color.Black,
                )
                Text(
                    text = content,
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    color = if (wallpaperSet) {
                        lerp(colorScheme.primary, Color.White, 0.8f)
                    } else Color.Black,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }

    val selinuxDisplay = when (systemInfo.selinuxStatus) {
        "Enforcing" -> stringResource(R.string.selinux_status_enforcing)
        "Permissive" -> stringResource(R.string.selinux_status_permissive)
        "Disabled" -> stringResource(R.string.selinux_status_disabled)
        else -> stringResource(R.string.selinux_status_unknown)
    }
    val seccompDisplay = when (systemInfo.seccompStatus) {
        -1 -> stringResource(R.string.seccomp_status_not_supported)
        0 -> stringResource(R.string.seccomp_status_disabled)
        1 -> stringResource(R.string.seccomp_status_strict)
        2 -> stringResource(R.string.seccomp_status_filter)
        else -> stringResource(R.string.seccomp_status_unknown)
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(
                color = colorScheme.surface
            ),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                // Five taps on the manager-version row is the way back out of the disguise.
                // See ManagerHiddenRecovery for what it does and why the code comes first.
                ManagerHiddenRecovery {
                    InfoText(
                        icon = Icons.Filled.Tag,
                        title = stringResource(R.string.home_manager_version),
                        content = systemInfo.managerVersion,
                    )
                }
                InfoText(
                    icon = Icons.Filled.DeveloperBoard,
                    title = stringResource(R.string.home_kernel),
                    content = systemInfo.kernelVersion,
                )
                // 钩子类型：内核用哪种机制接管系统调用。内核不主动汇报这一项，
                // 读不出来时就不显示，而不是显示一个猜出来的答案。
                hookType?.let {
                    InfoText(
                        icon = Icons.Filled.AccountTree,
                        title = stringResource(R.string.home_hook_type),
                        content = it,
                    )
                }
                InfoText(
                    icon = Icons.Filled.Smartphone,
                    title = stringResource(R.string.home_device_model),
                    content = systemInfo.deviceModel,
                )
                // Zygisk and the metamodule live in modules, not in the kernel, so they are only
                // worth a row when a module is actually providing them. Both are null otherwise,
                // which is also the normal state on a device that uses neither.
                zygiskImplementation?.let {
                    InfoText(
                        icon = Icons.Filled.Extension,
                        title = stringResource(R.string.home_zygisk_implement),
                        content = it,
                    )
                }
                metaModuleImplementation?.let {
                    InfoText(
                        icon = Icons.Filled.Inventory2,
                        title = stringResource(R.string.home_meta_module_implement),
                        content = it,
                    )
                }
                xposedImplementation?.let {
                    InfoText(
                        icon = Icons.Filled.Extension,
                        title = stringResource(R.string.home_xposed_implement),
                        content = it,
                    )
                }
                susfsVersion?.let {
                    InfoText(
                        icon = Icons.Filled.Security,
                        title = stringResource(R.string.home_susfs_version),
                        content = it,
                    )
                }
                InfoText(
                    icon = Icons.Filled.Fingerprint,
                    title = stringResource(R.string.home_fingerprint),
                    content = systemInfo.fingerprint,
                    bottomPadding = 0.dp,
                )
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(
                color = colorScheme.surface
            ),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                InfoText(
                    icon = Icons.Filled.Security,
                    title = stringResource(R.string.home_selinux_status),
                    content = selinuxDisplay,
                )
                InfoText(
                    icon = Icons.Filled.FilterList,
                    title = stringResource(R.string.home_seccomp_status),
                    content = seccompDisplay,
                    bottomPadding = 0.dp,
                )
            }
        }
    }
}

@Preview(name = "Activated")
@Composable
private fun StatusCardActivatedPreview() {
    StatusCard(
        state = previewHomeScreenState(ksuVersion = 12345, lkmMode = true),
        actions = HomeActions({}, {})
    )
}

@Preview(name = "Not Activated")
@Composable
private fun StatusCardNotActivatedPreview() {
    StatusCard(state = previewHomeScreenState(ksuVersion = null, lkmMode = null), actions = HomeActions({}, {}))
}

@Preview(name = "Permissive")
@Composable
private fun StatusCardPermissivePreview() {
    StatusCard(
        state = previewHomeScreenState(ksuVersion = null, lkmMode = null, selinuxStatus = "Permissive"),
        actions = HomeActions({}, {})
    )
}

@Preview(name = "Jailbreak")
@Composable
private fun StatusCardJailbreakPreview() {
    StatusCard(
        state = previewHomeScreenState(ksuVersion = 12345, lkmMode = true, isLateLoadMode = true),
        actions = HomeActions({}, {})
    )
}

private val previewSystemInfo = SystemInfo(
    kernelVersion = "6.12.23-android16-5-g123456789000-abogki123456789-4k",
    managerVersion = "3.0.0 (30000)",
    deviceModel = "Xiaomi 17 Pro Max",
    fingerprint = "Xiaomi/popsicle/popsicle:16/BQ2A.250705.001-BP2A.250605.031.A3/OS3.0.313.0.WPBCNXM:user/release-keys",
    selinuxStatus = "Enforcing",
    seccompStatus = 2
)

private val previewUriHandler = object : UriHandler {
    override fun openUri(uri: String) {}
}

@Composable
private fun HomeScreenPreviewContent(
    ksuVersion: Int?,
    lkmMode: Boolean?,
    isSafeMode: Boolean = false,
    isLateLoadMode: Boolean = false,
    selinuxStatus: String = "Enforcing",
) {
    CompositionLocalProvider(LocalUriHandler provides previewUriHandler) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val actions = HomeActions({}, {})
            StatusCard(
                state = previewHomeScreenState(
                    ksuVersion = ksuVersion,
                    lkmMode = lkmMode,
                    isSafeMode = isSafeMode,
                    isLateLoadMode = isLateLoadMode,
                    selinuxStatus = selinuxStatus,
                ),
                actions = actions
            )
            InfoCard(
                systemInfo = previewSystemInfo.copy(selinuxStatus = selinuxStatus),
                modifier = Modifier.fillMaxWidth(),
            )
            SupportLinks(
                onOpenUrl = {},
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Preview(name = "Home Activated", showBackground = true)
@Composable
private fun HomeScreenActivatedPreview() {
    HomeScreenPreviewContent(ksuVersion = 12345, lkmMode = true)
}

@Preview(name = "Home Not Activated", showBackground = true)
@Composable
private fun HomeScreenNotActivatedPreview() {
    HomeScreenPreviewContent(ksuVersion = null, lkmMode = null)
}

@Preview(name = "Home Permissive", showBackground = true)
@Composable
private fun HomeScreenPermissivePreview() {
    HomeScreenPreviewContent(ksuVersion = null, lkmMode = null, selinuxStatus = "Permissive")
}

@Preview(name = "Home Jailbreak", showBackground = true)
@Composable
private fun HomeScreenJailbreakPreview() {
    HomeScreenPreviewContent(ksuVersion = 12345, lkmMode = true, isLateLoadMode = true)
}

private fun previewHomeScreenState(
    ksuVersion: Int?,
    lkmMode: Boolean?,
    isSafeMode: Boolean = false,
    isLateLoadMode: Boolean = false,
    selinuxStatus: String = "Enforcing",
) = HomeUiState(
    kernelVersion = KernelVersion(6, 1, 0),
    ksuVersion = ksuVersion,
    lkmMode = lkmMode,
    isLkmBundled = lkmMode == true,
    isManager = true,
    isManagerPrBuild = false,
    isKernelPrBuild = false,
    requiresNewKernel = false,
    requiresNewManager = false,
    isRootAvailable = ksuVersion != null,
    isSafeMode = isSafeMode,
    isLateLoadMode = isLateLoadMode,
    checkUpdateEnabled = false,
    latestVersionInfo = LatestVersionInfo(),
    currentManagerVersionCode = 10000,
    systemInfo = previewSystemInfo.copy(selinuxStatus = selinuxStatus),
    kernelUAPIVersion = 1,
    managerUAPIVersion = 1,
)

@Composable
private fun JailbreakGuardCard(modifier: Modifier = Modifier) {
    // Shown while jailbreak (late-load) mode is running. What actually guards the
    // partitions is the install-time three-level scan (red refused / yellow waits
    // for the volume keys / green installs) - there is no runtime write blocker,
    // so this card must not promise that a live root shell cannot touch a partition.
    // Sits inside the notice glass pane on the home screen, where the pane is the
    // background and this card has to keep off it.
    //
    // Over a picture the container tints are the wrong way round: onTertiaryContainer
    // is a dark brown meant for a pale container, and against a blurred photo it is
    // unreadable. Over the glass the card borrows the same bright tint and the same
    // type scale as every other card on the page.
    val glassed = LocalGlassNotice.current
    val onGlass = glassed
    // Same frosted face as the notice cards: sample the page's wallpaper, blur it
    // and dim it, so this banner is a pane of the page rather than a tint on top
    // of it. Null wallpaper means there is nothing to blur and the card keeps the
    // opaque tertiary container.
    val guardWallpaper = LocalGlassWallpaper.current
    val titleColor = if (onGlass) {
        lerp(colorScheme.primary, Color.White, 0.65f)
    } else {
        colorScheme.onTertiaryContainer
    }
    val summaryColor = if (onGlass) {
        lerp(colorScheme.primary, Color.White, 0.8f)
    } else {
        colorScheme.onTertiaryContainer.copy(alpha = 0.8f)
    }
    val guardShape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(8.dp, guardShape, clip = false)
            .background(
                color = if (onGlass) Color.Transparent else colorScheme.tertiaryContainer,
                shape = guardShape,
            ),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(
                color = Color.Transparent,
            ),
            showIndication = false,
            pressFeedbackType = PressFeedbackType.Sink,
        ) {
            Box {
                // 磨砂面画在 Card 里面：按压反馈是变换，底板若留在外面就不会跟着动。
                if (onGlass && guardWallpaper != null) {
                    SoftLightCardBackground(shape = guardShape)
                }
                Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Security,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(end = 12.dp)
                        .size(28.dp),
                    tint = if (onGlass) titleColor else colorScheme.onTertiaryContainer,
                )
                Column {
                    Text(
                        text = stringResource(R.string.jailbreak_guard_running_title),
                        fontSize = MiuixTheme.textStyles.headline1.fontSize,
                        fontWeight = FontWeight.Medium,
                        color = titleColor,
                    )
                    Text(
                        text = stringResource(R.string.jailbreak_guard_running_summary),
                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                        color = summaryColor,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
    }
}
