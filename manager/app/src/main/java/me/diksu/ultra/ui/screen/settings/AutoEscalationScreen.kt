package me.diksu.ultra.ui.screen.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.R
import me.diksu.ultra.jailbreak.AutoEscalation
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.isMiuixFamily
import me.diksu.ultra.ui.navigation3.LocalNavigator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import me.diksu.ultra.ui.component.miuix.MiuixGlassCard
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiuixIconButton
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch as MiuixSwitch
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.basic.TextButton as MiuixTextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout
import me.diksu.ultra.ui.component.FeatureTopBar
import me.diksu.ultra.ui.theme.LocalEnableBlur
import me.diksu.ultra.ui.util.rememberBlurBackdrop

/**
 * 自动提权并越狱。
 *
 * 3.x 只有设置页里一个布尔开关，背后是空的 magica 服务 —— 拨了不会发生任何
 * 事。这里把"开机自动提权"做成可编排的：选方式、定顺序、看结果。
 *
 * 交互上刻意把顺序做得可见：每个方式一行，上下箭头调整优先级，开关控制是否
 * 参与本次编排。第一个成功即停，失败自动尝试下一个 —— 顺序就是回退链。
 */
private val AccentOk = Color(0xFF2FA84F)
private val AccentWarn = Color(0xFFE53935)

@Composable
fun AutoEscalationScreen() {
    val navigator = LocalNavigator.current
    val onBack = { navigator.pop() }
    if (LocalUiMode.current.isMiuixFamily) {
        AutoEscalationMiuix(onBack)
    } else {
        AutoEscalationMaterial(onBack)
    }
}

// ── 共享状态 ────────────────────────────────────────────────────────────────

private class EscalationState(
    val enabled: Boolean,
    val order: List<String>,
    val last: AutoEscalation.LastAttempt?,
    val crash: AutoEscalation.CrashEvidence?,
    val running: Boolean,
    val log: List<String>,
    val availableMethods: List<String>,
)

@Composable
private fun rememberEscalationState(): Pair<EscalationState, EscalationActions> {
    var enabled by remember { mutableStateOf(AutoEscalation.enabled) }
    var order by remember { mutableStateOf(AutoEscalation.order) }
    var last by remember { mutableStateOf(AutoEscalation.lastAttempt()) }
    var crash by remember { mutableStateOf(AutoEscalation.lastCrash()) }
    var running by remember { mutableStateOf(false) }
    var log by remember { mutableStateOf(listOf<String>()) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val availableMethods = remember(context) { AutoEscalation.availableMethods(context) }

    // stringResource 只能在 @Composable 上下文里调。下面 onRun 是普通 lambda、
    // 里面还有 scope.launch 协程，都不是 Composable 上下文，所以文案在这里
    // （函数体顶层，本函数是 @Composable）取好，再由 lambda 捕获。
    val preparingText = stringResource(R.string.ae_preparing)
    val doneTemplate = stringResource(R.string.ae_log_done_template)
    val failedTemplate = stringResource(R.string.ae_log_failed_template)

    val actions = EscalationActions(
        onEnabledChange = { value ->
            enabled = value
            AutoEscalation.enabled = value
        },
        onToggleMethod = { method ->
            val next = if (method in order) order - method else order + method
            order = next
            AutoEscalation.order = next
        },
        onMove = { method, delta ->
            val index = order.indexOf(method)
            val target = index + delta
            if (index >= 0 && target in order.indices) {
                val mutable = order.toMutableList()
                val tmp = mutable[index]
                mutable[index] = mutable[target]
                mutable[target] = tmp
                order = mutable.toList()
                AutoEscalation.order = order
            }
        },
        onRun = {
            if (!running) {
                scope.launch {
                    running = true
                    // 手动重试意味着用户认为链路应该能通：把开机自动尝试的失败计数清零。
                    AutoEscalation.resetFailStreak()
                    log = listOf(preparingText)
                    val outcome = withContext(Dispatchers.IO) {
                        AutoEscalation.run(context) { line ->
                            log = log + line
                        }
                    }
                    log = log + (if (outcome.success) {
                        String.format(doneTemplate, outcome.message)
                    } else {
                        String.format(failedTemplate, outcome.message)
                    })
                    last = AutoEscalation.lastAttempt()
                    crash = AutoEscalation.lastCrash()
                    running = false
                }
            }
        },
    )

    val state = EscalationState(
        enabled = enabled,
        order = order,
        last = last,
        crash = crash,
        running = running,
        log = log,
        availableMethods = availableMethods,
    )
    return state to actions
}

private class EscalationActions(
    val onEnabledChange: (Boolean) -> Unit,
    val onToggleMethod: (String) -> Unit,
    val onMove: (String, Int) -> Unit,
    val onRun: () -> Unit,
)

private fun formatTime(millis: Long): String =
    runCatching { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis)) }.getOrDefault("")

private fun lastAttemptText(context: android.content.Context, last: AutoEscalation.LastAttempt?): String {
    if (last == null) return context.getString(R.string.ae_never_tried)
    val whenText = formatTime(last.atMillis)
    return if (last.success) {
        context.getString(
            R.string.ae_last_success,
            last.method.ifEmpty { context.getString(R.string.ae_already_root) },
            whenText,
        )
    } else {
        context.getString(R.string.ae_last_failed, whenText, last.detail)
    }
}

/**
 * 崩溃现场。
 *
 * 提权链会写内核，写错就是 panic 重启，run() 里的失败计数根本来不及写。
 * 所以崩溃是单独记的：开机时靠"动手前落盘的在途标记 + boot_id 变了"认出来。
 * 面板上要明确显示，否则用户只会觉得"莫名其妙重启"，不知道是哪一步干的。
 */
private fun crashText(context: android.content.Context, crash: AutoEscalation.CrashEvidence?): String? {
    if (crash == null) return null
    val stage = crash.stage.ifBlank { context.getString(R.string.ae_unknown_stage) }
    val whenText = if (crash.atMillis > 0) " · ${formatTime(crash.atMillis)}" else ""
    return context.getString(R.string.ae_crash_summary, crash.method, stage, whenText)
}

// ── Miuix 皮肤 ──────────────────────────────────────────────────────────────

@Composable
private fun AutoEscalationMiuix(onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val (state, actions) = rememberEscalationState()

    val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
    val scrollBehavior = MiuixScrollBehavior()

    MiuixScaffold(
            // 外层面板已 consume 垂直 inset，这里只留水平方向，
            // 否则顶栏拿到 0 会贴着屏幕最上沿、被挖孔切开。
            contentWindowInsets = WindowInsets.systemBars
                .add(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Horizontal),
        topBar = {
            FeatureTopBar(
                title = stringResource(R.string.ae_title),
                backdrop = backdrop,
                onBack = onBack,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            LazyColumn(
                modifier = Modifier
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = 12.dp),
                contentPadding = innerPadding,
            ) {
                item { Spacer(Modifier.height(12.dp)) }
                item {
                    MiuixGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                MiuixText(
                                    text = stringResource(R.string.ae_boot_enable),
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colorScheme.onSurface,
                                )
                                Spacer(Modifier.height(2.dp))
                                MiuixText(
                                    text = stringResource(R.string.ae_boot_enable_summary),
                                    fontSize = 12.sp,
                                    color = colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            MiuixSwitch(checked = state.enabled, onCheckedChange = actions.onEnabledChange)
                        }
                    }
                }

                item {
                    SmallTitle(
                        text = stringResource(R.string.ae_methods_title),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    MiuixGlassCard(modifier = Modifier.padding(top = 12.dp)) {
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                            MiuixText(
                                text = stringResource(R.string.ae_methods_summary),
                                fontSize = 11.sp,
                                color = colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        state.availableMethods.forEach { method ->
                            val index = state.order.indexOf(method)
                            val selected = index >= 0
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (selected) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(50))
                                                    .background(colorScheme.primary.copy(alpha = 0.14f))
                                                    .padding(horizontal = 6.dp, vertical = 1.dp),
                                            ) {
                                                MiuixText(
                                                    text = "#${index + 1}",
                                                    fontSize = 10.sp,
                                                    color = colorScheme.primary,
                                                    fontWeight = FontWeight.Medium,
                                                )
                                            }
                                            Spacer(Modifier.width(6.dp))
                                        }
                                        MiuixText(
                                            text = AutoEscalation.label(method),
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = colorScheme.onSurface,
                                        )
                                    }
                                    MiuixText(
                                        text = AutoEscalation.description(method),
                                        fontSize = 11.sp,
                                        color = colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                MiuixIconButton(onClick = { actions.onMove(method, -1) }) {
                                    MiuixIcon(
                                        imageVector = Icons.Filled.KeyboardArrowUp,
                                        contentDescription = stringResource(R.string.ae_move_up),
                                        tint = if (selected) colorScheme.onSurface else colorScheme.onSurfaceVariantSummary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                MiuixIconButton(onClick = { actions.onMove(method, 1) }) {
                                    MiuixIcon(
                                        imageVector = Icons.Filled.KeyboardArrowDown,
                                        contentDescription = stringResource(R.string.ae_move_down),
                                        tint = if (selected) colorScheme.onSurface else colorScheme.onSurfaceVariantSummary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                MiuixSwitch(checked = selected, onCheckedChange = { actions.onToggleMethod(method) })
                            }
                        }
                    }
                }

                item {
                    SmallTitle(
                        text = stringResource(R.string.ae_run_now),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    crashText(context, state.crash)?.let { line ->
                        MiuixGlassCard(modifier = Modifier.padding(top = 12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    MiuixText(
                                        text = stringResource(R.string.ae_crashed_before),
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = AccentWarn,
                                    )
                                    MiuixText(
                                        text = stringResource(R.string.ae_confirm_rerun, line),
                                        fontSize = 11.sp,
                                        color = colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                            }
                        }
                    }
                    MiuixGlassCard(modifier = Modifier.padding(top = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                MiuixText(
                                    text = stringResource(R.string.ae_run_chain),
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colorScheme.onSurface,
                                )
                                MiuixText(
                                    text = lastAttemptText(context, state.last),
                                    fontSize = 11.sp,
                                    color = if (state.last?.success == false) AccentWarn else colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            MiuixTextButton(
                                text = if (state.running) stringResource(R.string.ae_running) else stringResource(R.string.ae_start),
                                onClick = { actions.onRun() },
                            )
                        }
                        if (state.log.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .padding(horizontal = 16.dp)
                                    .padding(bottom = 12.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colorScheme.onSurface.copy(alpha = 0.04f))
                                    .padding(10.dp),
                            ) {
                                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                    state.log.forEach { line ->
                                        MiuixText(
                                            text = line,
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = colorScheme.onSurfaceVariantSummary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    MiuixGlassCard(modifier = Modifier.padding(top = 12.dp, bottom = 24.dp)) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            MiuixText(
                                text = stringResource(R.string.ae_notes_title),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colorScheme.onSurface,
                            )
                            MiuixText(
                                text = stringResource(R.string.ae_notes),
                                fontSize = 11.sp,
                                color = colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
            }

        }
    }
}

// ── Material 3 皮肤 ────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutoEscalationMaterial(onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val (state, actions) = rememberEscalationState()
    val scheme = MaterialTheme.colorScheme

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ae_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(MiuixIcons.Symbol.ChevronBackward.toImageVector(), contentDescription = null)
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.ae_boot_enable), style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = stringResource(R.string.ae_boot_enable_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = state.enabled, onCheckedChange = actions.onEnabledChange)
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
                ) {
                    Column {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(stringResource(R.string.ae_methods_title), style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = stringResource(R.string.ae_methods_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                        state.availableMethods.forEachIndexed { methodIndex, method ->
                            if (methodIndex > 0) {
                                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                            }
                            val index = state.order.indexOf(method)
                            val selected = index >= 0
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (selected) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(50))
                                                    .background(scheme.primary.copy(alpha = 0.14f))
                                                    .padding(horizontal = 6.dp, vertical = 1.dp),
                                            ) {
                                                Text(
                                                    text = "#${index + 1}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = scheme.primary,
                                                )
                                            }
                                            Spacer(Modifier.width(6.dp))
                                        }
                                        Text(
                                            text = AutoEscalation.label(method),
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                    }
                                    Text(
                                        text = AutoEscalation.description(method),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { actions.onMove(method, -1) }) {
                                    Icon(Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(R.string.ae_move_up))
                                }
                                IconButton(onClick = { actions.onMove(method, 1) }) {
                                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(R.string.ae_move_down))
                                }
                                Switch(checked = selected, onCheckedChange = { actions.onToggleMethod(method) })
                            }
                        }
                    }
                }
            }

            item {
                crashText(context, state.crash)?.let { line ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                            Text(
                                stringResource(R.string.ae_crashed_before),
                                style = MaterialTheme.typography.titleSmall,
                                color = scheme.error,
                            )
                            Text(
                                text = stringResource(R.string.ae_confirm_rerun, line),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
                ) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.ae_run_chain), style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = lastAttemptText(context, state.last),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (state.last?.success == false) scheme.error else scheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { actions.onRun() }) {
                                Text(if (state.running) stringResource(R.string.ae_running) else stringResource(R.string.ae_start))
                            }
                        }
                        if (state.log.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .padding(horizontal = 16.dp)
                                    .padding(bottom = 12.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(scheme.surfaceContainerHighest)
                                    .padding(10.dp),
                            ) {
                                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                    state.log.forEach { line ->
                                        Text(
                                            text = line,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.ae_notes_title), style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = stringResource(R.string.ae_notes),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }
    }
}
