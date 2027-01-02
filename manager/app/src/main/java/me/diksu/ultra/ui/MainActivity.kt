package me.diksu.ultra.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults.flingBehavior
import androidx.compose.foundation.pager.PagerDefaults.pageNestedScrollConnection
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.diksu.ultra.R
import me.diksu.ultra.Natives
import me.diksu.ultra.shizuku.ShizukuAutostart
import me.diksu.ultra.ui.component.miuix.GlassMenuHost
import me.diksu.ultra.ui.util.LocalPageBackdrop
import me.diksu.ultra.ui.util.LocalWallpaperBackdrop
import me.diksu.ultra.ui.util.LocalPageWallpaperImage
import me.diksu.ultra.ui.util.LocalPageWallpaperDim
import me.diksu.ultra.ui.component.miuix.PageBackdrop
import me.diksu.ultra.ui.component.bottombar.BottomBar
import me.diksu.ultra.ui.component.bottombar.MainPagerState
import me.diksu.ultra.ui.component.bottombar.NavigationBadgeState
import me.diksu.ultra.ui.component.bottombar.SideRail
import me.diksu.ultra.ui.component.bottombar.rememberMainPagerState
import me.diksu.ultra.ui.component.SecondaryPageBackground
import me.diksu.ultra.ui.component.bottombar.useNavigationRail
import me.diksu.ultra.ui.navigation3.IntentDispatcher
import me.diksu.ultra.ui.navigation3.LocalNavigator
import me.diksu.ultra.ui.navigation3.Navigator
import me.diksu.ultra.ui.navigation3.Route
import me.diksu.ultra.ui.navigation3.rememberNavigator
import me.diksu.ultra.ui.screen.about.AboutScreen
import me.diksu.ultra.ui.screen.easteregg.EasterEggGameScreen
import me.diksu.ultra.ui.screen.about.OpenSourceLicenseScreen
import me.diksu.ultra.ui.screen.about.VersionDetailsScreen
import me.diksu.ultra.ui.screen.backup.BackupScreen
import me.diksu.ultra.ui.screen.envcheck.EnvCheckScreen
import me.diksu.ultra.ui.screen.dynamicmanager.DynamicManagerScreen
import me.diksu.ultra.ui.screen.netisolate.NetisolateScreen
import me.diksu.ultra.ui.screen.umount.UmountPathsScreen
import me.diksu.ultra.ui.screen.spoof.SpoofScreen
import me.diksu.ultra.ui.screen.kerneltools.KernelToolsScreen
import me.diksu.ultra.ui.screen.uts.UtsScreen
import me.diksu.ultra.ui.screen.appprofile.AppProfileScreen
import me.diksu.ultra.ui.screen.colorpalette.ColorPaletteScreen
import me.diksu.ultra.ui.screen.executemoduleaction.ExecuteModuleActionScreen
import me.diksu.ultra.ui.screen.flash.FlashScreen
import me.diksu.ultra.ui.screen.home.HomePager
import me.diksu.ultra.ui.screen.install.InstallScreen
import me.diksu.ultra.ui.screen.module.ModulePager
import me.diksu.ultra.ui.screen.modulerepo.ModuleRepoDetailScreen
import me.diksu.ultra.ui.screen.modulerepo.ModuleRepoScreen
import me.diksu.ultra.ui.screen.scriptrun.ScriptRunScreen
import me.diksu.ultra.ui.screen.settings.SettingPager
import me.diksu.ultra.ui.screen.settings.AutoEscalationScreen
import me.diksu.ultra.ui.screen.settings.BasicSettingsScreen
import me.diksu.ultra.ui.screen.settings.KeymintScreen
import me.diksu.ultra.ui.screen.language.LanguageScreen
import me.diksu.ultra.ui.screen.settings.MaintenanceScreen
import me.diksu.ultra.ui.screen.settings.OtherFeaturesScreen
import me.diksu.ultra.ui.screen.susfs.SusfsScreen
import me.diksu.ultra.ui.screen.shizuku.ShizukuScreen
import me.diksu.ultra.ui.screen.shizuku.ShizukuLogScreen
import me.diksu.ultra.ui.screen.sulog.SulogScreen
import me.diksu.ultra.ui.screen.superuser.SuperUserPager
import me.diksu.ultra.ui.screen.template.AppProfileTemplateScreen
import me.diksu.ultra.ui.screen.templateeditor.TemplateEditorScreen
import me.diksu.ultra.ui.theme.LocalHomeCardBlur
import me.diksu.ultra.ui.theme.LocalSimpleMode
import me.diksu.ultra.ui.theme.LocalShowMoreModuleInfo
import me.diksu.ultra.ui.theme.LocalDisablePagerSwipe
import me.diksu.ultra.ui.theme.KernelSUTheme
import me.diksu.ultra.ui.theme.LocalAppSettings
import me.diksu.ultra.ui.theme.LocalColorMode
import me.diksu.ultra.ui.theme.LocalEnableBlur
import me.diksu.ultra.ui.theme.LocalEnableFloatingBottomBar
import me.diksu.ultra.ui.theme.LocalEnableFloatingBottomBarBlur
import me.diksu.ultra.ui.theme.LocalEnableNavigationBadge
import me.diksu.ultra.ui.theme.LocalModuleDescriptionMaxLines
import me.diksu.ultra.ui.theme.withWallpaperMode
import me.diksu.ultra.ui.util.getSuperuserCount
import me.diksu.ultra.ui.util.install
import me.diksu.ultra.ui.util.ManagerHider
import me.diksu.ultra.ui.util.rememberBlurBackdrop
import me.diksu.ultra.ui.util.rememberContentReady
import me.diksu.ultra.ui.viewmodel.MainActivityViewModel
import me.diksu.ultra.ui.viewmodel.MainPagerConfig
import me.diksu.ultra.ui.viewmodel.ModuleViewModel
import me.diksu.ultra.ui.viewmodel.SuperUserViewModel
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import top.yukonga.miuix.kmp.theme.TextStyles
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import me.diksu.ultra.ui.util.HomeWallpaperStore
import me.diksu.ultra.ui.util.rememberPanelFill
import me.diksu.ultra.ui.util.rememberWallpaperSet
import me.diksu.ultra.ui.util.VideoBackdrop
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PagerGestureNestedScrollConnection
import top.yukonga.miuix.kmp.utils.PagerInterceptionMode
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec
import top.yukonga.miuix.kmp.utils.pagerGestureOverride

open class MainActivity : ComponentActivity() {
    /** 语言包与内置语种都在这里落地，Compose 与 Toast 都走同一份资源。 */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(me.diksu.ultra.i18n.AppLanguage.wrap(newBase))
    }


    private val intentChannel = Channel<Intent>(capacity = Channel.BUFFERED)
    private var contentReady = false
    private var splashStartedAt = 0L
    /**
     * 启动屏停留时长。系统关了动画（开发者选项把动画时长设为 0）时立刻放行，
     * 否则用户会觉得"点了图标要愣一下"。
     */
    private val splashAnimationDurationMs: Long
        get() = if (systemAnimationsEnabled(this)) 500L else 0L


    @SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        splashStartedAt = SystemClock.uptimeMillis()
        super.onCreate(savedInstanceState)
        HomeWallpaperStore.loadVideoCrop(this)
        BackgroundDim.load(this)
        splashScreen.setKeepOnScreenCondition {
            !contentReady || SystemClock.uptimeMillis() - splashStartedAt < splashAnimationDurationMs
        }

        val isManager = Natives.isManager
        if (isManager && Natives.kernelUAPIVersion == Natives.managerUAPIVersion) install()

        // The hide flow grants its own copy root so that copy can finish the job. Once this app IS
        // the manager that grant is redundant, so drop it rather than leave an entry behind in the
        // Superuser list.
        if (isManager) {
            val self = packageName
            lifecycleScope.launch(Dispatchers.IO) { ManagerHider.revokeTemporaryGrant(self) }
            // 越狱/软重启后 ksud 会把管理器重新拉起；此时 root 已经回来，
            // 不能等下一次 BOOT_COMPLETED，所以在这里补一次 Shizuku 自启。
            lifecycleScope.launch(Dispatchers.IO) { ShizukuAutostart.runOnAppStart(this@MainActivity) }
        }

        // A renamed copy is launched with the rest of the hide to do: drop the package that still
        // holds the manager seat, then reinstall itself, which is the package event the kernel
        // searches on. It needs the root the old install granted it before launching this.
        if (savedInstanceState == null) {
            intent?.getStringExtra(ManagerHider.EXTRA_HIDDEN_FROM)?.let { previous ->
                val staged = intent?.getStringExtra(ManagerHider.EXTRA_HIDDEN_APK).orEmpty()
                if (previous.isNotEmpty() && staged.isNotEmpty()) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val original = intent?.getStringExtra(ManagerHider.EXTRA_HIDDEN_ORIGINAL)
                        ManagerHider.finishHide(this@MainActivity, previous, staged, original)
                    }
                }
            }
        }

        if (savedInstanceState == null) intent?.let { intentChannel.trySend(it) }

        setContent {
            val viewModel = viewModel<MainActivityViewModel>()
            val moduleViewModel = viewModel<ModuleViewModel>()
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val selectedMainPage by viewModel.selectedMainPage.collectAsStateWithLifecycle()
            val appSettings = uiState.appSettings
            val uiMode = uiState.uiMode
            // The picture is the mode: no picture is the light app, a picture is the dark one.
            val hasWallpaper = rememberWallpaperSet()
            val themeSettings = if (uiMode == UiMode.Miuix) appSettings.withWallpaperMode(hasWallpaper) else appSettings
            val darkMode = themeSettings.colorMode.isDark || (themeSettings.colorMode.isSystem && isSystemInDarkTheme())

            DisposableEffect(darkMode) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    ) { darkMode },
                    navigationBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    ) { darkMode },
                )
                window.isNavigationBarContrastEnforced = false
                onDispose { }
            }

            // 状态栏保持显示：美化版以前会把系统状态栏收起来，导致顶部内容和
            // 挖孔/状态栏图标打架，也让页面顶栏高度不稳定。现在所有模式都保留
            // 系统状态栏，只在离开时确保它没有被隐藏。
            val rootView = LocalView.current
            val hostActivity = LocalActivity.current
            DisposableEffect(uiMode, rootView) {
                val window = hostActivity?.window
                val controller = window?.let { WindowCompat.getInsetsController(it, rootView) }
                controller?.show(WindowInsetsCompat.Type.statusBars())
                onDispose { }
            }

            val navigator = rememberNavigator(Route.Main)
            val context = LocalContext.current
            val uriHandler = LocalUriHandler.current
            val systemDensity = LocalDensity.current
            val density = remember(systemDensity, uiState.pageScale) {
                Density(systemDensity.density * uiState.pageScale, systemDensity.fontScale)
            }

            CompositionLocalProvider(
                LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) {
                        try {
                            uriHandler.openUri(uri)
                        } catch (_: IllegalArgumentException) {
                            Toast.makeText(context, R.string.external_link_open_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                LocalNavigator provides navigator,
                LocalDensity provides density,
                LocalColorMode provides themeSettings.colorMode.value,
                LocalAppSettings provides themeSettings,
                LocalEnableBlur provides uiState.enableBlur,
                LocalEnableFloatingBottomBar provides uiState.enableFloatingBottomBar,
                LocalEnableFloatingBottomBarBlur provides uiState.enableFloatingBottomBarBlur,
                LocalEnableNavigationBadge provides uiState.enableNavigationBadge,
                LocalModuleDescriptionMaxLines provides uiState.moduleDescriptionMaxLines,
                LocalDisablePagerSwipe provides uiState.disablePagerSwipe,
                LocalHomeCardBlur provides uiState.homeCardBlur,
                LocalSimpleMode provides uiState.simpleMode,
                LocalShowMoreModuleInfo provides uiState.showMoreModuleInfo,
                LocalUiMode provides uiMode,
            ) {
                KernelSUTheme(appSettings = themeSettings, uiMode = uiMode) {
                    IntentDispatcher(intentChannel = intentChannel)
                    val swipeDismiss = if (uiState.enableSwipeDismiss) {
                        if (LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl) {
                            NavSwipeDirection.RightToLeft
                        } else {
                            NavSwipeDirection.LeftToRight
                        }
                    } else {
                        NavSwipeDirection.None
                    }
                    val flashRoute = navigator.current() as? Route.Flash
                    var flashBackEnabled by remember(flashRoute) { mutableStateOf(false) }
                    val scriptRunRoute = navigator.current() as? Route.ScriptRun
                    var scriptRunBackEnabled by remember(scriptRunRoute) { mutableStateOf(true) }
                    // Read here, not inside the NavDisplay builder: NavDisplay only rebuilds its entries
                    // (and their swipeDismiss) when the builder lambda changes, so it must capture the value.
                    val scriptRunSwipeDismiss = if (scriptRunBackEnabled) swipeDismiss else NavSwipeDirection.None
                    val mainScreenEntry = @Composable {
                        MainScreen(
                            initialPage = selectedMainPage,
                            moduleViewModel = moduleViewModel,
                            pagerInterceptionMode = uiState.pagerInterceptionMode,
                            onPageChanged = viewModel::setSelectedMainPage,
                        )
                    }

                    // 模块仓库页要把「已安装的模块」与仓库列表对照，所以这个
                    // ViewModel 得在导航作用域外先取出来，再传进两个 entry。
                    val repoModuleViewModel = moduleViewModel
                    val navDisplay = @Composable {
                        NavDisplay(
                            backStack = navigator.backStack,
                            effects = NavDisplayEffects(cornerClipRadius = rememberNavSystemCornerRadius()),
                            onBack = {
                                when (val top = navigator.current()) {
                                    is Route.TemplateEditor -> {
                                        if (!top.readOnly) {
                                            navigator.setResult("template_edit", true)
                                        } else {
                                            navigator.pop()
                                        }
                                    }

                                    else -> navigator.pop()
                                }
                            }) {
                            entry<Route.Main>(swipeDismiss = swipeDismiss) { mainScreenEntry() }
                            entry<Route.About>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { AboutScreen() } }
                            entry<Route.EasterEggGame>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { EasterEggGameScreen() } }
                            entry<Route.VersionDetails>(swipeDismiss = swipeDismiss) {
                                SecondaryPageBackground { VersionDetailsScreen() }
                            }
                            entry<Route.Backup>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { BackupScreen() } }
                            entry<Route.Uts>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { UtsScreen() } }
                            entry<Route.Netisolate>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { NetisolateScreen() } }
                            entry<Route.UmountPaths>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { UmountPathsScreen() } }
                            entry<Route.Spoof>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { SpoofScreen() } }
                            entry<Route.KernelTools>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { KernelToolsScreen() } }
                            entry<Route.EnvCheck>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { EnvCheckScreen() } }

                            entry<Route.DynamicManager>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { DynamicManagerScreen() } }
                            entry<Route.Maintenance>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { MaintenanceScreen() } }
                            entry<Route.Language>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { LanguageScreen() } }
                            entry<Route.OpenSourceLicense>(swipeDismiss = swipeDismiss) {
                                SecondaryPageBackground { OpenSourceLicenseScreen() }
                            }
                            entry<Route.Sulog>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { SulogScreen() } }
                            entry<Route.ColorPalette>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { ColorPaletteScreen() } }
                            entry<Route.AppProfileTemplate>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { AppProfileTemplateScreen() } }
                            entry<Route.TemplateEditor>(swipeDismiss = swipeDismiss) { key ->
                                SecondaryPageBackground { TemplateEditorScreen(key.template, key.readOnly) }
                            }
                            entry<Route.AppProfile>(swipeDismiss = swipeDismiss) { key ->
                                SecondaryPageBackground { AppProfileScreen(key.uid) }
                            }
                            entry<Route.ModuleRepo>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { ModuleRepoScreen(repoModuleViewModel) } }
                            entry<Route.ModuleRepoDetail>(swipeDismiss = swipeDismiss) { key ->
                                SecondaryPageBackground { ModuleRepoDetailScreen(key.module, repoModuleViewModel) }
                            }
                            entry<Route.Install>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { InstallScreen() } }
                            entry<Route.Flash>(swipeDismiss = if (flashBackEnabled) swipeDismiss else NavSwipeDirection.None) { key ->
                                SecondaryPageBackground {
                                    FlashScreen(
                                        key.flashIt,
                                        onBackEnabledChange = { enabled ->
                                            if (navigator.current() == key) flashBackEnabled = enabled
                                        },
                                        onModuleFlashFinished = {
                                            moduleViewModel.markNeedRefresh()
                                            moduleViewModel.fetchModuleList()
                                        },
                                    )
                                }
                            }
                            entry<Route.ExecuteModuleAction>(swipeDismiss = swipeDismiss) { key ->
                                SecondaryPageBackground {
                                    ExecuteModuleActionScreen(
                                        key.moduleId,
                                        key.fromShortcut
                                    )
                                }
                            }
                            entry<Route.ScriptRun>(swipeDismiss = scriptRunSwipeDismiss) { key ->
                                SecondaryPageBackground {
                                    ScriptRunScreen(
                                        key.arg,
                                        onBackEnabledChange = { enabled ->
                                            if (navigator.current() == key) scriptRunBackEnabled = enabled
                                        },
                                    )
                                }
                            }
                            entry<Route.Home>(swipeDismiss = swipeDismiss) { mainScreenEntry() }
                            entry<Route.SuperUser>(swipeDismiss = swipeDismiss) { mainScreenEntry() }
                            entry<Route.Module>(swipeDismiss = swipeDismiss) { mainScreenEntry() }
                            entry<Route.Settings>(swipeDismiss = swipeDismiss) { mainScreenEntry() }
                            entry<Route.BasicSettings>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { BasicSettingsScreen() } }
                            entry<Route.OtherFeatures>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { OtherFeaturesScreen() } }
                            entry<Route.Keymint>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { KeymintScreen() } }
                            entry<Route.Susfs>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { SusfsScreen() } }
                            entry<Route.Shizuku>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { ShizukuScreen() } }
                            entry<Route.ShizukuLog>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { ShizukuLogScreen() } }
                            entry<Route.AutoEscalation>(swipeDismiss = swipeDismiss) { SecondaryPageBackground { AutoEscalationScreen() } }
                        }
                    }

                    when (uiMode) {
                        UiMode.Material -> androidx.compose.material3.Scaffold(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer
                        ) { navDisplay() }

                        UiMode.Miuix, UiMode.MiuixStock -> {
                            // GlassMenuHost 是 GlassMenuButton 锚点定位的宿主：
                            // 缺了它，GlassMenuLayer 会退化成原地 Box 裸渲染，重启菜单
                            // 这类 GlassTransformPopup 会失去锚点、跑到左上角。
                            //
                            // LocalPageBackdrop 还必须真的挂到 layerBackdrop 上才会采到
                            // 页面画面；只提供 CompositionLocal 而不挂 modifier，玻璃层
                            // 是空的，弹窗就变成透明文字直接贴在页面上。
                            //
                            // 这个 provider 必须包在 Scaffold 外面：下拉菜单和弹窗默认
                            // 由根 Scaffold 的 popupHost 承载，如果 provider 只写在
                            // Scaffold 的内容里，popupHost 就取不到 backdrop，玻璃会退化成
                            // 不透明的 containerColor。
                            val menuBackdrop = rememberBlurBackdrop(uiState.enableBlur)
                            CompositionLocalProvider(LocalPageBackdrop provides menuBackdrop) {
                                Scaffold {
                                    GlassMenuHost {
                                        Box(
                                            Modifier.then(
                                                if (menuBackdrop != null) Modifier.layerBackdrop(menuBackdrop) else Modifier
                                            )
                                        ) {
                                            navDisplay()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    SideEffect { contentReady = true }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intentChannel.trySend(intent)
    }
}

val LocalMainPagerState = staticCompositionLocalOf<MainPagerState> { error("LocalMainPagerState not provided") }

/**
 * Backdrop dimming for the picture/video behind the pages, tuned live from the theme settings
 * slider. One value drives every background sheet — outer frame and panel — so they never drift.
 */
object BackgroundDim {
    private const val PREF = "background_dim"
    val value = mutableFloatStateOf(0.35f)

    fun load(context: android.content.Context) {
        val sp = context.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
        value.floatValue = sp.getFloat("dim", 0.35f)
    }

    fun save(context: android.content.Context, dim: Float) {
        value.floatValue = dim
        context.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE).edit()
            .putFloat("dim", dim)
            .apply()
    }
}

/**
 * 页面面板的真实像素尺寸和窗口位置。磨砂卡片按这组数字裁壁纸，取到的就是面板自己
 * 展示的那一块，因此卡片里的画面和页面严丝合缝，不需要任何手工微调。
 */
object PanelMetrics {
    val size = mutableStateOf(IntSize.Zero)
    val pos = mutableStateOf(Offset.Zero)
}

/** The page panel's edge shading: how wide the band is, and how dark it starts out. */
private val EDGE_SHADE = 12.dp
private val EDGE_SHADOW = Color.Black.copy(alpha = 0.12f)
private val PANEL_CORNER = 24.dp

/**
 * 美化版（Miuix）会把状态栏收起来，此时 `safeDrawing` 的顶部 inset 变成 0，
 * `displayCutout` 在部分设备上给出的高度也不足以让标题避开挖孔 ——
 * 实测 Redmi Turbo 4 上标题仍会压在摄像头上。
 *
 * 所以再兜一个最小间距：大约是一个状态栏的高度。状态栏可见时 inset 通常
 * 比它大，maxOf 会取 inset，这里不会生效；只有状态栏被收起时才由它保底。
 */
private val MIN_PANEL_TOP = 32.dp

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun MainScreen(
    initialPage: Int = 0,
    moduleViewModel: ModuleViewModel,
    pagerInterceptionMode: Int = PagerInterceptionMode.Native.ordinal,
    onPageChanged: (Int) -> Unit = {},
) {
    val navController = LocalNavigator.current
    val enableBlur = LocalEnableBlur.current
    val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current
    val enableFloatingBottomBarBlur = LocalEnableFloatingBottomBarBlur.current
    val useNavigationRail = useNavigationRail(enableFloatingBottomBar)
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { MainPagerConfig.PAGE_COUNT })
    val context = LocalContext.current
    val animationsEnabled = remember(context) { systemAnimationsEnabled(context) }
    val mainPagerState = rememberMainPagerState(
        pagerState = pagerState,
        animatePageChanges = !useNavigationRail && animationsEnabled,
    )
    val isFullFeatured = Natives.isFullFeatured()
    val pagerMode = PagerInterceptionMode.entries.getOrElse(pagerInterceptionMode) {
        PagerInterceptionMode.Native
    }
    val interceptPagerGestures = pagerMode == PagerInterceptionMode.CrossAxis
    // The "disable pager swipe" switch: read it here and fold it into the pager's
    // scroll flag, otherwise the setting is stored and provided but never acted on.
    // 1C：保留 4 页和设置入口（设置永远可达），但内核未就绪时关闭滑动手势，
    // 防止用户滑进被 NavGate 置灰的超级用户/模块页；底部导航仍可按入口判定跳转。
    val disablePagerSwipe = LocalDisablePagerSwipe.current
    val userScrollEnabled = isFullFeatured && !disablePagerSwipe

    val enableNavigationBadge = LocalEnableNavigationBadge.current
    // 徽标同样只跟用户设置走：内核没加载时计数本来就是 0，没必要把整个徽标关掉。
    val badgeEnabled = enableNavigationBadge
    val moduleUiState by moduleViewModel.uiState.collectAsStateWithLifecycle()

    val superUserViewModel = viewModel<SuperUserViewModel>()
    val grantedUidCount by remember(superUserViewModel) {
        superUserViewModel.uiState
            .map { state -> state.groupedApps.count { it.anyAllowSu } }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(0)

    /*
     * 预加载模块与授权列表。
     *
     * 原来用 `rememberSaveable { startupPreloadStarted }` 做「只跑一次」的闸门。
     * 那个闸门在**进程被杀后重建**时会从保存的状态里恢复成 true，可 ViewModel
     * 里的列表已经没了 —— 于是页面永远停在空列表，用户必须手动下拉刷新。
     *
     * 改成看 ViewModel 的实际状态（hasLoaded / isRefreshing），并用
     * LifecycleResumeEffect：每次回到前台都检查一次，缺就补，不依赖任何
     * 会跨进程存活的标记。
     */
    LifecycleResumeEffect(isFullFeatured, moduleViewModel, superUserViewModel) {
        if (isFullFeatured) {
            val moduleState = moduleViewModel.uiState.value
            if (!moduleState.hasLoaded && !moduleState.isRefreshing) {
                moduleViewModel.fetchModuleList()
            }
            val superUserState = superUserViewModel.uiState.value
            if (!superUserState.hasLoaded && !superUserState.isRefreshing) {
                superUserViewModel.initializePreferences()
                superUserViewModel.loadAppList()
            }
        }
        onPauseOrDispose {}
    }

    // Loading the app list just for a badge is too expensive; read the kernel allowlist instead.
    var superuserCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(badgeEnabled, grantedUidCount) {
        superuserCount = if (badgeEnabled) withContext(Dispatchers.IO) { getSuperuserCount() } else 0
    }

    val navigationBadge = if (badgeEnabled) {
        NavigationBadgeState(
            superuserCount = superuserCount,
            moduleEnabledCount = moduleUiState.modules.count { it.enabled },
            moduleUpdatableCount = moduleUiState.updateInfo.count { it.value.downloadUrl.isNotBlank() },
        )
    } else {
        NavigationBadgeState()
    }
    val uiMode = LocalUiMode.current
    val surfaceColor = when (uiMode) {
        UiMode.Material -> MaterialTheme.colorScheme.surface // Blur is not used in Material, this is just a placeholder
        UiMode.Miuix, UiMode.MiuixStock -> MiuixTheme.colorScheme.surface
    }
    // 0.9.5 起 rememberLayerBackdrop 只收底色，不再跑绘制 lambda：
    // 原来 drawRect(surfaceColor) + drawContent() 的写法等价于 backgroundColor。
    val backdrop = rememberLayerBackdrop(backgroundColor = surfaceColor)

    // 页面壁纸那一层的记录。卡片上的磨砂直接取这一层，位置交给 backdrop 自己换算，
    // 不再靠「面板坐标 − 卡片坐标」去猜，显示缩放和应用内留白都不会再让它错位。
    val pageBackdrop = rememberLayerBackdrop(backgroundColor = Color.Transparent)
    SideEffect { PageBackdrop.layer.value = if (uiMode == UiMode.Miuix) pageBackdrop else null }

    // 搜索层需要一张整屏壁纸图来铺底；这里直接读主页壁纸，二级页会用自己的
    // LocalPageWallpaperImage 覆盖它。
    val searchWallpaperContext = LocalContext.current
    val searchWallpaperVersion = HomeWallpaperStore.version
    val searchHomeWallpaper = remember(searchWallpaperContext, searchWallpaperVersion) {
        runCatching {
            val file = HomeWallpaperStore.file(searchWallpaperContext)
            if (!file.exists()) return@runCatching null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 1080) sample *= 2
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )?.asImageBitmap()
        }.getOrNull()
    }

    val settledPage = mainPagerState.pagerState.settledPage
    LaunchedEffect(settledPage) {
        onPageChanged(settledPage)
    }

    val currentPage = mainPagerState.pagerState.currentPage
    LaunchedEffect(currentPage) {
        mainPagerState.syncPage()
    }

    MainScreenBackHandler(mainPagerState, navController)

    CompositionLocalProvider(
        LocalMainPagerState provides mainPagerState,
        LocalWallpaperBackdrop provides if (uiMode == UiMode.Miuix) pageBackdrop else null,
        LocalPageWallpaperImage provides if (uiMode == UiMode.Miuix) searchHomeWallpaper else null,
        LocalPageWallpaperDim provides BackgroundDim.value.floatValue,
    ) {
        // 必须在 LocalWallpaperBackdrop 的作用域里创建：它要把面板的壁纸层当作
        // underlay，否则 rememberBlurBackdrop 只能退回不透明 surface 底色，整块
        // 面板会被这层 backdrop 盖成纯黑。
        val blurBackdrop = rememberBlurBackdrop(enableBlur)
        val contentReady = rememberContentReady()
        // 新版 pagerGestureOverride 要求显式传入 flingBehavior（自己接管翻页时用它
        // 决定松手后的吸附动画），这里用 miuix 提供的弹簧曲线。
        val pagerFlingBehavior = flingBehavior(
            state = mainPagerState.pagerState,
            snapAnimationSpec = PagerNavigationSpringSpec,
        )
        val pagerContent = @Composable { bottomInnerPadding: Dp ->
            Box(modifier = if (blurBackdrop != null) Modifier.layerBackdrop(blurBackdrop) else Modifier) {
                HorizontalPager(
                    modifier = Modifier
                        .pagerGestureOverride(
                            pagerState = mainPagerState.pagerState,
                            flingBehavior = pagerFlingBehavior,
                            mode = pagerMode,
                            enabled = userScrollEnabled,
                        )
                        .then(if (enableFloatingBottomBar && enableFloatingBottomBarBlur) Modifier.layerBackdrop(backdrop) else Modifier),
                    state = mainPagerState.pagerState,
                    beyondViewportPageCount = if (contentReady) 3 else 0,
                    overscrollEffect = null,
                    userScrollEnabled = userScrollEnabled && !interceptPagerGestures,
                    pageNestedScrollConnection = if (interceptPagerGestures) {
                        PagerGestureNestedScrollConnection
                    } else {
                        pageNestedScrollConnection(
                            state = mainPagerState.pagerState,
                            orientation = androidx.compose.foundation.gestures.Orientation.Horizontal,
                        )
                    },
                    flingBehavior = pagerFlingBehavior,
                ) { page ->
                    val isCurrentPage = page == settledPage
                    when (page) {
                        0 -> if (contentReady || isCurrentPage) HomePager(navController, bottomInnerPadding, isCurrentPage)
                        1 -> if (contentReady || isCurrentPage) SuperUserPager(navController, bottomInnerPadding, isCurrentPage)
                        2 -> if (contentReady || isCurrentPage) ModulePager(bottomInnerPadding, isCurrentPage, moduleViewModel)
                        3 -> if (contentReady || isCurrentPage) SettingPager(navController, bottomInnerPadding, isCurrentPage)
                    }
                }
            }
        }

        if (useNavigationRail) {
            val startInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Start)
            val navBarBottomPadding = WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
            // 面板底部要避开键盘（二级页有内联输入框），但 WindowInsets.safeDrawing
            // 含 ime，在组合期读取会让整个 MainScreen（所有玻璃卡片、backdrop、
            // 页面内容）在键盘动画的每一帧重组。这里只把稳定的系统栏/挖孔留在
            // 组合期，键盘高度改在布局期读取，保持原有视觉与避让行为不变。
            val panelInsets = WindowInsets.systemBars
                .union(WindowInsets.displayCutout)
                .union(WindowInsets.captionBar)
                .only(WindowInsetsSides.Vertical)
                .asPaddingValues()

            when (uiMode) {
                UiMode.Material -> androidx.compose.material3.Scaffold(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Row {
                        SideRail(navigationBadge)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .consumeWindowInsets(startInsets)
                        ) {
                            pagerContent(navBarBottomPadding)
                        }
                    }
                }

                UiMode.MiuixStock -> Scaffold { _ ->
                    Row {
                        SideRail(navigationBadge)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .consumeWindowInsets(startInsets)
                        ) {
                            pagerContent(navBarBottomPadding)
                        }
                    }
                }
                UiMode.Miuix -> Scaffold { _ ->
                    // The home's backdrop, re-read whenever the picture is replaced.
                    val wallpaperContext = LocalContext.current
                    val wallpaperVersion = HomeWallpaperStore.version
                    val videoPath = remember(wallpaperVersion) {
                        HomeWallpaperStore.videoFile(wallpaperContext).absolutePath.takeIf {
                            HomeWallpaperStore.videoFile(wallpaperContext).exists()
                        }
                    }
                    val homeWallpaper = remember(wallpaperContext, wallpaperVersion) {
                        runCatching {
                            val file = HomeWallpaperStore.file(wallpaperContext)
                            if (!file.exists()) return@runCatching null
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(file.absolutePath, bounds)
                            var sample = 1
                            while (bounds.outWidth / sample > 1080) sample *= 2
                            BitmapFactory.decodeFile(
                                file.absolutePath,
                                BitmapFactory.Options().apply { inSampleSize = sample },
                            )?.asImageBitmap()
                        }.getOrNull()
                    }
                    // The rail's pill refracts this frame, so the frame needs a layer of its own:
                    // the pager's backdrop stops at the panel, which is exactly where the rail is not.
                    // This rail glass is independent from the app-wide blur preference.
                    val railBackdrop = rememberLayerBackdrop(backgroundColor = surfaceColor)
                    // The frame around the page, built the way Aster builds its scene: a backdrop
                    // that is blurred and darkened, a plate under the rail so the icons keep their
                    // contrast, and the page panel on top of all of it — blurred outside, sharp in.
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .layerBackdrop(railBackdrop),
                        ) {
                            Box(
                                modifier = Modifier.fillMaxSize().background(
                                    Brush.verticalGradient(
                                        listOf(
                                            MiuixTheme.colorScheme.primaryContainer,
                                            MiuixTheme.colorScheme.secondaryContainer,
                                            MiuixTheme.colorScheme.background,
                                        )
                                    )
                                )
                            )
                            if (homeWallpaper != null) {
                                Image(
                                    bitmap = homeWallpaper,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    // Lighter than before: 32dp blurred a photograph into a smear rather
                                    // than a backdrop.
                                    modifier = Modifier.fillMaxSize().blur(12.dp),
                                )
                                Box(
                                    modifier = Modifier.fillMaxSize()
                                        .background(Color.Black.copy(alpha = BackgroundDim.value.floatValue))
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .width(84.dp)
                                    .background(
                                        Brush.horizontalGradient(
                                            listOf(Color.Black.copy(alpha = 0.25f), Color.Transparent)
                                        )
                                    )
                            )
                        }
                    Row {
                        SideRail(navigationBadge, railBackdrop)
                        // The page rides in a rounded panel inset from the top, the end and the
                        // bottom, so the rail's divider reads as the frame the app is wrapped in.
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .consumeWindowInsets(startInsets)
                                // Nothing the page draws may spill past the frame: a shadow that
                                // escaped below the panel read as a second card poking out.
                                .clipToBounds()
                                // Consumed in full so the pages still see no status bar of their
                                // own; the padding below is what is left once the line is raised.
                                .consumeWindowInsets(
                                    WindowInsets.systemBars
                                        .union(WindowInsets.displayCutout)
                                        .union(WindowInsets.captionBar)
                                        .union(WindowInsets.ime)
                                        .only(WindowInsetsSides.Vertical)
                                ),
                        ) {
                            // Rounded on the rail side only: the panel runs to the end of the screen,
                            // so the two corners out there would be a curve against the bezel for no
                            // reason — the page owns that area all the way over.
                            // 挖孔/刘海的顶部高度：状态栏收起来后它是唯一的顶部安全距离。
                            val cutoutTopPadding = WindowInsets.displayCutout
                                .asPaddingValues()
                                .calculateTopPadding()

                            val pagePanelShape = RoundedCornerShape(
                                topStart = PANEL_CORNER,
                                topEnd = 0.dp,
                                bottomEnd = 0.dp,
                                bottomStart = PANEL_CORNER,
                            )
                            // The top line sits just under the status-bar icons: left at the
                            // raw inset it stood 165px off the top against 74px at the bottom.
                            //
                            // 但「减 20dp」只在状态栏可见时成立。美化版会把状态栏收起来，
                            // 此时 inset 变成 0，`0 + 8 - 20` 是**负 padding** —— 内容会被
                            // 顶出屏幕上方，正好压在挖孔摄像头上。所以这里必须夹到非负，
                            // 并且把挖孔本身也算进顶部安全距离。
                            val panelTop = maxOf(
                                panelInsets.calculateTopPadding() + 8.dp - 20.dp,
                                cutoutTopPadding,
                                MIN_PANEL_TOP,
                            )
                            val panelBottomInset = panelInsets.calculateBottomPadding()
                            val panelBottom = panelBottomInset + 8.dp
                            // 键盘高度在布局期读取：组合期读 WindowInsets.ime 会让整个
                            // 面板（连同壁纸、卡片与全部 backdrop）随键盘动画逐帧重组。
                            // 布局期读取只重排面板，视觉与避让行为不变。
                            // 原实现用 safeDrawing 的 bottom = max(系统栏, 键盘)，这里
                            // 同样只补足超出的那部分，避免键盘弹出时多缩一截导航栏。
                            val imeInsets = WindowInsets.ime
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .layout { measurable, constraints ->
                                        val imePx = imeInsets.getBottom(this)
                                        val navPx = panelBottomInset.roundToPx()
                                        val extraBottom = (imePx - navPx).coerceAtLeast(0)
                                        val reduced = constraints.copy(
                                            minHeight = (constraints.minHeight - extraBottom).coerceAtLeast(0),
                                            maxHeight = if (constraints.maxHeight == Constraints.Infinity) Constraints.Infinity
                                                else (constraints.maxHeight - extraBottom).coerceAtLeast(0),
                                        )
                                        val placeable = measurable.measure(reduced)
                                        layout(placeable.width, placeable.height + extraBottom) {
                                            placeable.place(0, 0)
                                        }
                                    }
                                    .padding(top = panelTop, bottom = panelBottom)
                                    .clip(pagePanelShape)
                                    .border(
                                        width = 1.dp,
                                        color = MiuixTheme.colorScheme.dividerLine,
                                        shape = pagePanelShape,
                                    )
                                    .onGloballyPositioned { coords ->
                                        PanelMetrics.size.value = coords.size
                                        PanelMetrics.pos.value = coords.positionInWindow()
                                    },
                            ) {
                                // The same picture inside the line, sharp: the blur belongs to the
                                // frame outside it, and the page sits on the untouched photograph.
                                // 壁纸这一层单独记录成 backdrop：卡片的磨砂取的就是它，
                                // 所以卡片里的画面永远和页面上的位置一致。
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .layerBackdrop(pageBackdrop),
                                ) {
                                if (videoPath != null) {
                                    // Sharp inside the panel, like the still: the blur belongs to
                                    // the outer frame, not the page the reader looks at.
                                    VideoBackdrop(
                                        path = videoPath,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    Box(
                                        modifier = Modifier.fillMaxSize().background(
                                            Color.Black.copy(alpha = BackgroundDim.value.floatValue)
                                        )
                                    )
                                } else if (homeWallpaper != null) {
                                    Image(
                                        bitmap = homeWallpaper,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    // Dimmed a little: light text needs something to sit on, and the
                                    // picture is still the picture at this much.
                                    Box(
                                        modifier = Modifier.fillMaxSize().background(
                                            Color.Black.copy(alpha = BackgroundDim.value.floatValue)
                                        )
                                    )
                                }
                                }
                                // One scheme for the whole page instead of a colour at every card:
                                // the Miuix surfaces are what the reader sees, so handing them the
                                // panel's opacity makes every list, row and card follow the slider.
                                val baseColors = MiuixTheme.colorScheme
                                // 有图时面板全透明，卡片直接压在照片上；没图时给一层浅色，
                                // 否则卡片和文字一起浮在主题渐变上，连卡片的边都看不见。
                                val panelFill = rememberPanelFill()
                                val translucentColors = baseColors.copy(
                                    surface = baseColors.surfaceContainer.copy(
                                        alpha = panelFill
                                    ),
                                    surfaceContainer = baseColors.surfaceContainer.copy(
                                        alpha = panelFill
                                    ),
                                    surfaceContainerHigh = baseColors.surfaceContainerHigh.copy(
                                        alpha = panelFill
                                    ),
                                )
                                MiuixTheme(
                                    colors = translucentColors,
                                    textStyles = run {
                                        val styles = MiuixTheme.textStyles
                                        val halo = Shadow(
                                            color = Color.Black.copy(alpha = 0.95f),
                                            offset = Offset.Zero,
                                            blurRadius = 1.5f,
                                        )
                                        // The halo is off: an outline around every glyph read worse
                                        // than the glare it was meant to fix.
                                        fun TextStyle.outlined() = this
                                        TextStyles(
                                            styles.main.outlined(),
                                            styles.paragraph.outlined(),
                                            styles.body1.outlined(),
                                            styles.body2.outlined(),
                                            styles.button.outlined(),
                                            styles.footnote1.outlined(),
                                            styles.footnote2.outlined(),
                                            styles.headline1.outlined(),
                                            styles.headline2.outlined(),
                                            styles.subtitle.outlined(),
                                            styles.title1.outlined(),
                                            styles.title2.outlined(),
                                            styles.title3.outlined(),
                                            styles.title4.outlined(),
                                        )
                                    },
                                ) {
                                    // The panel already reserves this much below the page, but the
                                    // page does not know it: its own bottom spacer is what decides
                                    // how far the last card can be scrolled, and with 0.dp the list
                                    // simply ran out of room and refused to reach the end. Hand it
                                    // the same inset the panel is padded by.
                                    pagerContent(panelInsets.calculateBottomPadding() + 8.dp)
                                }
                                // Depth painted straight onto the canvas: one open path down the top,
                                // around the two rounded corners and along the bottom — the right edge
                                // is simply not part of it — stroked with a real blur and clipped to
                                // the panel, so the shading is soft, even, and never leaves the card.
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .drawWithContent {
                                            val radius = PANEL_CORNER.toPx()
                                            val shadowPath = Path().apply {
                                                moveTo(size.width, 0f)
                                                lineTo(radius, 0f)
                                                quadraticTo(0f, 0f, 0f, radius)
                                                lineTo(0f, size.height - radius)
                                                quadraticTo(0f, size.height, radius, size.height)
                                                lineTo(size.width, size.height)
                                            }
                                            val paint = android.graphics.Paint().apply {
                                                isAntiAlias = true
                                                style = android.graphics.Paint.Style.STROKE
                                                // One shade wide, not two: a stroke of twice the
                                                // shade with a blur inside it dimmed the whole panel
                                                // instead of just its edge.
                                                strokeWidth = EDGE_SHADE.toPx()
                                                color = android.graphics.Color.BLACK
                                                // Heavier over a photograph: at 0.12 the edge is
                                                // simply not there on a bright picture.
                                                alpha = (
                                                    if (homeWallpaper != null) 0.18f else EDGE_SHADOW.alpha
                                                ).times(255).toInt()
                                                maskFilter = android.graphics.BlurMaskFilter(
                                                    EDGE_SHADE.toPx() * 0.7f,
                                                    android.graphics.BlurMaskFilter.Blur.NORMAL,
                                                )
                                            }
                                            clipPath(shadowPath) {
                                                drawIntoCanvas { canvas ->
                                                    canvas.nativeCanvas.drawPath(
                                                        shadowPath.asAndroidPath(),
                                                        paint,
                                                    )
                                                }
                                            }
                                            drawContent()
                                        },
                                )
                            }
                        }
                    }
                    }
                }
            }
        } else {
            val bottomBar = @Composable {
                Box(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    BottomBar(
                        blurBackdrop = blurBackdrop,
                        backdrop = backdrop,
                        navigationBadge = navigationBadge,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }

            when (uiMode) {
                UiMode.Material -> androidx.compose.material3.Scaffold(
                    bottomBar = bottomBar,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ) { innerPadding ->
                    pagerContent(innerPadding.calculateBottomPadding())
                }

                UiMode.Miuix, UiMode.MiuixStock -> Scaffold(bottomBar = bottomBar) { innerPadding ->
                    pagerContent(innerPadding.calculateBottomPadding())
                }
            }
        }
    }
}


@Composable
private fun MainScreenBackHandler(
    mainState: MainPagerState,
    navController: Navigator,
) {
    val isPagerBackHandlerEnabled by remember {
        derivedStateOf {
            navController.current() is Route.Main && navController.backStackSize() == 1 && mainState.selectedPage != 0
        }
    }

    val navEventState = rememberNavigationEventState(NavigationEventInfo.None)

    NavigationBackHandler(
        state = navEventState,
        isBackEnabled = isPagerBackHandlerEnabled,
        onBackCompleted = {
            mainState.animateToPage(0)
        }
    )
}

/**
 * 系统是否允许动画：开发者选项把「动画时长」设为 0（或直接关闭动画）时返回 false。
 *
 * 系统级开关应该被尊重——别的应用都瞬切，只有我们还滑一下，会显得卡。
 */
private fun systemAnimationsEnabled(context: Context): Boolean {
    val scale = Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
    return scale > 0f
}
