package me.diksu.ultra.ui.screen.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.Calculate
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.dropUnlessResumed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.Natives
import me.diksu.ultra.R
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import me.diksu.ultra.ui.component.FeatureTopBar
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.component.dialog.AppAlertDialog
import me.diksu.ultra.ui.component.material.SegmentedColumn
import me.diksu.ultra.ui.component.material.SegmentedListItem
import me.diksu.ultra.ui.component.material.SegmentedSwitchItem
import me.diksu.ultra.ui.navigation3.LocalNavigator
import me.diksu.ultra.ui.navigation3.Route
import me.diksu.ultra.ui.screen.susfs.SusfsTextField
import me.diksu.ultra.ui.util.CalculatorLauncher
import me.diksu.ultra.ui.util.HideAppList
import me.diksu.ultra.ui.util.isStealthEnabled
import me.diksu.ultra.ui.util.isStealthSupported
import me.diksu.ultra.ui.util.setStealthEnabled
import me.diksu.ultra.data.repository.isPartitionGuardEnabled
import me.diksu.ultra.data.repository.setPartitionGuardEnabled
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiuixIconButton
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout

/** The two extras that came over from DikSU: the one-tap Hide My Applist config, and the keyMint panel. */
@Composable
fun OtherFeaturesScreen() {
    val navigator = LocalNavigator.current
    val onBack = dropUnlessResumed { navigator.pop() }
    val onOpenKeymint = dropUnlessResumed { navigator.push(Route.Keymint) }
    val onOpenShizuku = dropUnlessResumed { navigator.push(Route.Shizuku) }
    val onOpenBackup = dropUnlessResumed { navigator.push(Route.Backup) }
    val onOpenUts = dropUnlessResumed { navigator.push(Route.Uts) }
    val onOpenNetisolate = dropUnlessResumed { navigator.push(Route.Netisolate) }
    val onOpenUmountPaths = dropUnlessResumed { navigator.push(Route.UmountPaths) }
    val onOpenSpoof = dropUnlessResumed { navigator.push(Route.Spoof) }
    val onOpenEnvCheck = dropUnlessResumed { navigator.push(Route.EnvCheck) }
    val onOpenDynamicManager = dropUnlessResumed { navigator.push(Route.DynamicManager) }
    val onOpenMaintenance = dropUnlessResumed { navigator.push(Route.Maintenance) }
    val onOpenLanguage = dropUnlessResumed { navigator.push(Route.Language) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 维护三项（重载模块、两个软重启）已收进 Route.Maintenance 子页面。
    // System-partition guard: forced on (locked) in jailbreak/late-load mode,
    // otherwise it follows the user setting.
    val isLateLoad = Natives.isLateLoadMode
    var guardEnabled by remember { mutableStateOf(isPartitionGuardEnabled()) }
    val onGuardChange: (Boolean) -> Unit = { value ->
        setPartitionGuardEnabled(value)
        guardEnabled = isPartitionGuardEnabled()
    }

    // Kernel stealth mode: with it on, GET_INFO stops reporting the manager and
    // late-load flags, so nothing outside can tell this device is rooted. The
    // switch is only offered when the running kernel knows the command.
    var stealthSupported by remember { mutableStateOf(false) }
    var stealthEnabled by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            stealthSupported = isStealthSupported()
            if (stealthSupported) {
                stealthEnabled = isStealthEnabled()
            }
        }
    }
    val onStealthChange: (Boolean) -> Unit = { value ->
        scope.launch {
            val ok = withContext(Dispatchers.IO) { setStealthEnabled(value) }
            // Re-read rather than trusting the request, so the switch never
            // shows a state the kernel did not accept.
            stealthEnabled = withContext(Dispatchers.IO) { isStealthEnabled() }
            if (!ok) {
                stealthEnabled = false
            }
            // Say where the way back is, once, at the moment it starts to matter. Turning
            // stealth on hides this screen along with the rest of the app, so the reminder
            // has to be given now or not at all. The code itself is not printed: whoever is
            // looking over a shoulder should not learn it from a toast.
            if (stealthEnabled) {
                Toast.makeText(
                    context,
                    R.string.settings_stealth_enabled_toast,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    var phase by remember { mutableStateOf<HideAppListPhase?>(null) }

    // Calculator launcher: a small calculator that doubles as the way to open the web UI on
    // demand. The code is asked for first, because it is what the calculator watches for and it
    // is written as part of installing. The install itself can fail (the name may be taken, or
    // the asset may be missing from the build), so the message says which.
    var calcInstalled by remember { mutableStateOf(false) }
    var codeDialogShown by remember { mutableStateOf(false) }
    var codeText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            calcInstalled = CalculatorLauncher.isInstalled(context)
        }
    }
    val onCalculatorChange: (Boolean) -> Unit = { value ->
        if (value) {
            scope.launch {
                codeText = withContext(Dispatchers.IO) {
                    CalculatorLauncher.readTriggerCode()
                }.ifEmpty { "1234" }
                codeDialogShown = true
            }
        } else {
            scope.launch {
                val installed = withContext(Dispatchers.IO) {
                    CalculatorLauncher.uninstall(context)
                    CalculatorLauncher.isInstalled(context)
                }
                calcInstalled = installed
            }
        }
    }
    val onCalculatorCodeConfirmed: () -> Unit = {
        codeDialogShown = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                CalculatorLauncher.setTriggerCode(codeText)
                // install() reports whether the install itself succeeded; isInstalled() is the
                // verdict afterwards. A silent failure here is what made this switch look broken,
                // so both are checked and the reader is told which one failed.
                val reported = CalculatorLauncher.install(context)
                val present = CalculatorLauncher.isInstalled(context)
                reported to present
            }
            val (reported, present) = result
            calcInstalled = present
            if (!present) {
                Toast.makeText(
                    context,
                    if (reported) {
                        R.string.calculator_install_failed
                    } else {
                        R.string.calculator_install_no_apk
                    },
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    val onHideAppList = { phase = HideAppListPhase.Pick }
    val onRunHideAppList: (Boolean) -> Unit = { scene ->
        phase = HideAppListPhase.Running
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val script = context.assets.open(HideAppList.SCRIPT_ASSET).use {
                        it.readBytes().toString(Charsets.UTF_8)
                    }
                    HideAppList.run(scene, script)
                }
            }
            phase = HideAppListPhase.Done(
                result.getOrElse { it.message ?: context.getString(R.string.hide_applist_failed) }
            )
        }
    }

    when (LocalUiMode.current) {
        UiMode.Material -> OtherFeaturesMaterial(
            onBack = onBack,
            onOpenKeymint = onOpenKeymint,
            onHideAppList = onHideAppList,
            guardEnabled = guardEnabled,
            guardLocked = isLateLoad,
            onGuardChange = onGuardChange,
            stealthSupported = stealthSupported,
            stealthEnabled = stealthEnabled,
            onStealthChange = onStealthChange,
            calculatorInstalled = calcInstalled,
            onCalculatorChange = onCalculatorChange,
            onOpenShizuku = onOpenShizuku,
            onOpenBackup = onOpenBackup,
            onOpenUts = onOpenUts,
            onOpenNetisolate = onOpenNetisolate,
            onOpenUmountPaths = onOpenUmountPaths,
            onOpenSpoof = onOpenSpoof,
            onOpenEnvCheck = onOpenEnvCheck,
            onOpenDynamicManager = onOpenDynamicManager,
            onOpenMaintenance = onOpenMaintenance,
            onOpenLanguage = onOpenLanguage,
        )
        UiMode.Miuix, UiMode.MiuixStock -> OtherFeaturesMiuix(
            onBack = onBack,
            onOpenKeymint = onOpenKeymint,
            onHideAppList = onHideAppList,
            guardEnabled = guardEnabled,
            guardLocked = isLateLoad,
            onGuardChange = onGuardChange,
            stealthSupported = stealthSupported,
            stealthEnabled = stealthEnabled,
            onStealthChange = onStealthChange,
            calculatorInstalled = calcInstalled,
            onCalculatorChange = onCalculatorChange,
            onOpenShizuku = onOpenShizuku,
            onOpenBackup = onOpenBackup,
            onOpenUts = onOpenUts,
            onOpenNetisolate = onOpenNetisolate,
            onOpenUmountPaths = onOpenUmountPaths,
            onOpenSpoof = onOpenSpoof,
            onOpenEnvCheck = onOpenEnvCheck,
            onOpenDynamicManager = onOpenDynamicManager,
            onOpenMaintenance = onOpenMaintenance,
            onOpenLanguage = onOpenLanguage,
        )
    }

    val open = phase
    if (open != null) {
        HideAppListDialog(
            phase = open,
            onDismiss = { phase = null },
            onRun = onRunHideAppList,
        )
    }

    if (codeDialogShown) {
        AppAlertDialog(
            title = stringResource(R.string.calculator_code_title),
            onDismissRequest = { codeDialogShown = false },
            confirmText = stringResource(android.R.string.ok),
            onConfirm = onCalculatorCodeConfirmed,
            dismissText = stringResource(android.R.string.cancel),
        ) {
            Column {
                FeatureText(text = stringResource(R.string.calculator_code_summary), size = 13, muted = true)
                SusfsTextField(
                    value = codeText,
                    onValueChange = { typed -> codeText = typed.filter { it.isDigit() } },
                    label = stringResource(R.string.calculator_code_label),
                    modifier = Modifier.padding(top = 12.dp).fillMaxWidth(),
                )
            }
        }
    }

}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OtherFeaturesMaterial(
    onBack: () -> Unit,
    onOpenKeymint: () -> Unit,
    onHideAppList: () -> Unit,
    guardEnabled: Boolean,
    guardLocked: Boolean,
    onGuardChange: (Boolean) -> Unit,
    stealthSupported: Boolean,
    stealthEnabled: Boolean,
    onStealthChange: (Boolean) -> Unit,
    calculatorInstalled: Boolean,
    onCalculatorChange: (Boolean) -> Unit,
    onOpenShizuku: () -> Unit = {},
    onOpenBackup: () -> Unit = {},
    onOpenUts: () -> Unit = {},
    onOpenNetisolate: () -> Unit = {},
    onOpenUmountPaths: () -> Unit = {},
    onOpenSpoof: () -> Unit = {},
    onOpenEnvCheck: () -> Unit = {},
    onOpenDynamicManager: () -> Unit = {},
    onOpenMaintenance: () -> Unit = {},
    onOpenLanguage: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_other)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 13.dp),
                title = stringResource(R.string.settings_group_disguise),
                content = buildList<@Composable () -> Unit> {
                    add {
                        val hide = stringResource(R.string.settings_hide_applist)
                        SegmentedListItem(
                            onClick = onHideAppList,
                            headlineContent = { Text(hide) },
                            supportingContent = {
                                Text(stringResource(R.string.settings_hide_applist_summary))
                            },
                            leadingContent = { Icon(Icons.Filled.VisibilityOff, hide) },
                            trailingContent = {
                                Icon(
                                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = null
                                )
                            },
                        )
                    }
                    add {
                        val keymint = stringResource(R.string.settings_keymint_config)
                        SegmentedListItem(
                            onClick = onOpenKeymint,
                            headlineContent = { Text(keymint) },
                            supportingContent = {
                                Text(stringResource(R.string.settings_keymint_config_summary))
                            },
                            leadingContent = { Icon(Icons.Filled.Security, keymint) },
                            trailingContent = {
                                Icon(
                                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = null
                                )
                            },
                        )
                    }
                    // Only offered when the kernel knows the command; an older
                    // kernel would take the switch and do nothing with it.
                    if (stealthSupported) add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.VisibilityOff,
                            title = stringResource(R.string.settings_stealth),
                            summary = stringResource(R.string.settings_stealth_summary),
                            checked = stealthEnabled,
                            onCheckedChange = onStealthChange,
                        )
                    }
                    add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.Calculate,
                            title = stringResource(R.string.calculator_title),
                            summary = stringResource(
                                if (calculatorInstalled) R.string.calculator_installed_summary
                                else R.string.calculator_not_installed_summary
                            ),
                            checked = calculatorInstalled,
                            onCheckedChange = onCalculatorChange,
                        )
                    }
                },
            )

            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 13.dp),
                title = stringResource(R.string.settings_group_guard),
                content = buildList<@Composable () -> Unit> {
                    add {
                        val guardTitle = stringResource(R.string.settings_partition_guard)
                        val guardSummary = stringResource(
                            if (guardLocked) R.string.settings_partition_guard_summary_jailbreak
                            else R.string.settings_partition_guard_summary
                        )
                        SegmentedSwitchItem(
                            icon = Icons.Filled.Security,
                            title = guardTitle,
                            summary = guardSummary,
                            enabled = !guardLocked,
                            checked = guardEnabled,
                            onCheckedChange = onGuardChange,
                        )
                    }
                },
            )

            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 13.dp, bottom = 13.dp),
                title = stringResource(R.string.settings_group_tools),
                content = buildList<@Composable () -> Unit> {
                    add {
                        SegmentedListItem(
                            onClick = onOpenShizuku,
                            headlineContent = { Text("Shizuku") },
                            supportingContent = { Text(stringResource(R.string.misc_shizuku_service)) },
                            leadingContent = { Icon(Icons.Filled.WaterDrop, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenUts,
                            headlineContent = { Text(stringResource(R.string.uts_title)) },
                            supportingContent = { Text(stringResource(R.string.uts_summary)) },
                            leadingContent = { Icon(Icons.Filled.Terminal, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenNetisolate,
                            headlineContent = { Text(stringResource(R.string.netisolate_title)) },
                            supportingContent = { Text(stringResource(R.string.netisolate_summary)) },
                            leadingContent = { Icon(Icons.Filled.WifiOff, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenUmountPaths,
                            headlineContent = { Text(stringResource(R.string.umount_paths_title)) },
                            supportingContent = { Text(stringResource(R.string.umount_paths_summary)) },
                            leadingContent = { Icon(Icons.Filled.Layers, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenSpoof,
                            headlineContent = { Text(stringResource(R.string.spoof_title)) },
                            supportingContent = { Text(stringResource(R.string.spoof_summary)) },
                            leadingContent = { Icon(Icons.Filled.Badge, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenEnvCheck,
                            headlineContent = { Text(stringResource(R.string.envcheck_title)) },
                            supportingContent = { Text(stringResource(R.string.envcheck_summary)) },
                            leadingContent = { Icon(Icons.Filled.Search, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenDynamicManager,
                            headlineContent = { Text(stringResource(R.string.dynamic_manager_title)) },
                            supportingContent = { Text(stringResource(R.string.dynamic_manager_summary)) },
                            leadingContent = { Icon(Icons.Filled.Badge, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenBackup,
                            headlineContent = { Text(stringResource(R.string.backup_title)) },
                            supportingContent = { Text(stringResource(R.string.backup_summary)) },
                            leadingContent = { Icon(Icons.Filled.Security, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenMaintenance,
                            headlineContent = { Text(stringResource(R.string.maintenance_title)) },
                            supportingContent = { Text(stringResource(R.string.maintenance_summary)) },
                            leadingContent = { Icon(Icons.Filled.RestartAlt, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = onOpenLanguage,
                            headlineContent = { Text(stringResource(R.string.language_title)) },
                            supportingContent = { Text(stringResource(R.string.language_summary)) },
                            leadingContent = { Icon(Icons.Filled.Translate, null) },
                        )
                    }
                },
            )

        }
    }
}


@Composable
private fun OtherFeaturesMiuix(
    onBack: () -> Unit,
    onOpenKeymint: () -> Unit,
    onHideAppList: () -> Unit,
    guardEnabled: Boolean,
    guardLocked: Boolean,
    onGuardChange: (Boolean) -> Unit,
    stealthSupported: Boolean,
    stealthEnabled: Boolean,
    onStealthChange: (Boolean) -> Unit,
    calculatorInstalled: Boolean,
    onCalculatorChange: (Boolean) -> Unit,
    onOpenShizuku: () -> Unit = {},
    onOpenBackup: () -> Unit = {},
    onOpenUts: () -> Unit = {},
    onOpenNetisolate: () -> Unit = {},
    onOpenUmountPaths: () -> Unit = {},
    onOpenSpoof: () -> Unit = {},
    onOpenEnvCheck: () -> Unit = {},
    onOpenDynamicManager: () -> Unit = {},
    onOpenMaintenance: () -> Unit = {},
    onOpenLanguage: () -> Unit = {},
) {
    MiuixScaffold(
            // 外层面板已 consume 垂直 inset，这里只留水平方向，
            // 否则顶栏拿到 0 会贴着屏幕最上沿、被挖孔切开。
            contentWindowInsets = WindowInsets.systemBars
                .add(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Horizontal),
        topBar = {
            FeatureTopBar(
                title = stringResource(R.string.settings_other),
                onBack = onBack,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.padding(horizontal = 12.dp),
            contentPadding = innerPadding,
        ) {
            item {
                SmallTitle(
                    text = stringResource(R.string.settings_group_disguise),
                    modifier = Modifier.padding(top = 12.dp),
                )
                Card(modifier = Modifier.padding(top = 12.dp)) {
                    ArrowPreference(
                        title = stringResource(R.string.settings_hide_applist),
                        summary = stringResource(R.string.settings_hide_applist_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.VisibilityOff,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onHideAppList,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.settings_keymint_config),
                        summary = stringResource(R.string.settings_keymint_config_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Security,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenKeymint,
                    )
                    if (stealthSupported) {
                        SwitchPreference(
                            title = stringResource(R.string.settings_stealth),
                            summary = stringResource(R.string.settings_stealth_summary),
                            startAction = {
                                MiuixIcon(
                                    imageVector = Icons.Filled.VisibilityOff,
                                    contentDescription = null,
                                    tint = colorScheme.onBackground,
                                    modifier = Modifier.padding(end = 6.dp),
                                )
                            },
                            checked = stealthEnabled,
                            onCheckedChange = onStealthChange,
                        )
                    }
                    SwitchPreference(
                        title = stringResource(R.string.calculator_title),
                        summary = stringResource(
                            if (calculatorInstalled) R.string.calculator_installed_summary
                            else R.string.calculator_not_installed_summary
                        ),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Calculate,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        checked = calculatorInstalled,
                        onCheckedChange = onCalculatorChange,
                    )
                }
            }
            item {
                SmallTitle(
                    text = stringResource(R.string.settings_group_guard),
                    modifier = Modifier.padding(top = 12.dp),
                )
                Card(modifier = Modifier.padding(top = 12.dp)) {
                    SwitchPreference(
                        title = stringResource(R.string.settings_partition_guard),
                        summary = stringResource(
                            if (guardLocked) R.string.settings_partition_guard_summary_jailbreak
                            else R.string.settings_partition_guard_summary
                        ),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Security,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        enabled = !guardLocked,
                        checked = guardEnabled,
                        onCheckedChange = onGuardChange,
                    )
                }
            }
            item {
                SmallTitle(
                    text = stringResource(R.string.settings_group_tools),
                    modifier = Modifier.padding(top = 12.dp),
                )
                Card(modifier = Modifier.padding(top = 12.dp)) {
                    ArrowPreference(
                        title = "Shizuku",
                        summary = stringResource(R.string.misc_shizuku_service),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.WaterDrop,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenShizuku,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.uts_title),
                        summary = stringResource(R.string.uts_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Terminal,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenUts,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.netisolate_title),
                        summary = stringResource(R.string.netisolate_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.WifiOff,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenNetisolate,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.umount_paths_title),
                        summary = stringResource(R.string.umount_paths_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Layers,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenUmountPaths,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.spoof_title),
                        summary = stringResource(R.string.spoof_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Badge,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenSpoof,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.envcheck_title),
                        summary = stringResource(R.string.envcheck_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Search,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenEnvCheck,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.dynamic_manager_title),
                        summary = stringResource(R.string.dynamic_manager_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Badge,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenDynamicManager,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.backup_title),
                        summary = stringResource(R.string.backup_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Security,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenBackup,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.maintenance_title),
                        summary = stringResource(R.string.maintenance_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.RestartAlt,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenMaintenance,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.language_title),
                        summary = stringResource(R.string.language_summary),
                        startAction = {
                            MiuixIcon(
                                imageVector = Icons.Filled.Translate,
                                contentDescription = null,
                                tint = colorScheme.onBackground,
                                modifier = Modifier.padding(end = 6.dp),
                            )
                        },
                        onClick = onOpenLanguage,
                    )
                }
            }
        }
    }
}
