package me.diksu.ultra.ui.component.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.diksu.ultra.R
import me.diksu.ultra.ui.util.LocalPageBackdrop
import me.diksu.ultra.exploit.ExploitSupport
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.UiMode
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.basic.TextButton as MiuixTextButton
import me.diksu.ultra.ui.component.miuix.GlassDialog

/**
 * Chooses how to gain root when the kernel is not installed yet.
 *
 * Unlike a plain confirm dialog, tapping outside or the back gesture only
 * dismisses the dialog - it does not fall through to the manual install page.
 * The two buttons are the only way to actually proceed.
 */
@Composable
fun JailbreakDialog(
    show: Boolean,
    onExploit: () -> Unit,
    onDirtyFrag: () -> Unit,
    onUmh: () -> Unit,
    onGhostKey: () -> Unit,
    onManualInstall: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val chains = buildList {
        if (ExploitSupport.isGhostLockAvailable(context)) add(JailbreakChain.GHOSTLOCK)
        if (ExploitSupport.isDirtyFragAvailable(context)) add(JailbreakChain.DIRTYFRAG)
        if (ExploitSupport.isUmhAvailable(context)) add(JailbreakChain.UMH)
        if (ExploitSupport.isGhostKeyAvailable(context)) add(JailbreakChain.GHOSTKEY)
    }
    when (LocalUiMode.current) {
        UiMode.Miuix, UiMode.MiuixStock ->
            JailbreakDialogMiuix(show, chains, onExploit, onDirtyFrag, onUmh, onGhostKey, onManualInstall, onCancel)
        UiMode.Material -> JailbreakDialogMaterial(show, chains, onExploit, onDirtyFrag, onUmh, onGhostKey, onManualInstall, onCancel)
    }
}

enum class JailbreakChain { GHOSTLOCK, DIRTYFRAG, UMH, GHOSTKEY }

@Composable
private fun JailbreakDialogMiuix(
    show: Boolean,
    chains: List<JailbreakChain>,
    onExploit: () -> Unit,
    onDirtyFrag: () -> Unit,
    onUmh: () -> Unit,
    onGhostKey: () -> Unit,
    onManualInstall: () -> Unit,
    onCancel: () -> Unit,
) {
    GlassDialog(
        backdrop = LocalPageBackdrop.current,
        show = show,
        title = stringResource(R.string.jailbreak_choose_title),
        onDismissRequest = onCancel,
        content = {
            Column(modifier = Modifier.fillMaxWidth()) {
                MiuixText(text = stringResource(R.string.jailbreak_choose_message))
                // 只列出当前内核适配的提权链；都不可用时仍保留手动安装。
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 12.dp)
                ) {
                    chains.forEachIndexed { index, chain ->
                        val label = when (chain) {
                            JailbreakChain.GHOSTLOCK -> R.string.jailbreak_engine_ghostlock
                            JailbreakChain.DIRTYFRAG -> R.string.jailbreak_engine_dirtyfrag
                            JailbreakChain.UMH -> R.string.jailbreak_engine_umh
                            JailbreakChain.GHOSTKEY -> R.string.jailbreak_engine_ghostkey
                        }
                        MiuixTextButton(
                            text = stringResource(label),
                            onClick = when (chain) {
                                JailbreakChain.GHOSTLOCK -> onExploit
                                JailbreakChain.DIRTYFRAG -> onDirtyFrag
                                JailbreakChain.UMH -> onUmh
                                JailbreakChain.GHOSTKEY -> onGhostKey
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = if (index == 0) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors()
                        )
                    }
                    MiuixTextButton(
                        text = stringResource(R.string.jailbreak_manual_action),
                        onClick = onManualInstall,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    )
}

@Composable
private fun JailbreakDialogMaterial(
    show: Boolean,
    chains: List<JailbreakChain>,
    onExploit: () -> Unit,
    onDirtyFrag: () -> Unit,
    onUmh: () -> Unit,
    onGhostKey: () -> Unit,
    onManualInstall: () -> Unit,
    onCancel: () -> Unit,
) {
    if (!show) return
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.jailbreak_choose_title)) },
        text = {
            Column {
                Text(stringResource(R.string.jailbreak_choose_message))
                // 所有可用链一列排开：挤在 confirm/dismiss 三个位里放不下，
                // 也会让主次看不出来。
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 12.dp),
                ) {
                    val entries = chains.map { chain ->
                        when (chain) {
                            JailbreakChain.GHOSTLOCK -> stringResource(R.string.jailbreak_engine_ghostlock) to onExploit
                            JailbreakChain.DIRTYFRAG -> stringResource(R.string.jailbreak_engine_dirtyfrag) to onDirtyFrag
                            JailbreakChain.UMH -> stringResource(R.string.jailbreak_engine_umh) to onUmh
                            JailbreakChain.GHOSTKEY -> stringResource(R.string.jailbreak_engine_ghostkey) to onGhostKey
                        }
                    } + (stringResource(R.string.jailbreak_manual_action) to onManualInstall)
                    entries.forEachIndexed { index, (label, action) ->
                        TextButton(onClick = action, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = label,
                                color = if (index == 0) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {}
    )
}
