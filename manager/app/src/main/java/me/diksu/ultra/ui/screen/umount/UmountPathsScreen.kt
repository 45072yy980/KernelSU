package me.diksu.ultra.ui.screen.umount

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.R
import me.diksu.ultra.data.umount.UmountEntry
import me.diksu.ultra.data.umount.UmountRepository
import me.diksu.ultra.ksuApp
import me.diksu.ultra.ui.LocalUiMode
import me.diksu.ultra.ui.component.FeatureActionButton
import me.diksu.ultra.ui.component.FeatureCard
import me.diksu.ultra.ui.component.FeatureMessage
import me.diksu.ultra.ui.component.FeatureProgress
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.component.FeatureSectionTitle
import me.diksu.ultra.ui.component.FeatureSwitchRow
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.component.dialog.AppAlertDialog
import me.diksu.ultra.ui.isMiuixFamily
import me.diksu.ultra.ui.navigation3.LocalNavigator
import me.diksu.ultra.ui.screen.susfs.SusfsTextField
import top.yukonga.miuix.kmp.basic.TextButton as MiuixTextButton

private const val MAX_PATH_BYTES = 255
private const val FLAG_MNT_DETACH = 2

internal data class UmountPathsUiState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val supported: Boolean = true,
    val entries: List<UmountEntry> = emptyList(),
    val input: String = "",
    val detach: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
)

internal class UmountPathsViewModel : ViewModel() {
    private val repository = UmountRepository()
    private val _state = MutableStateFlow(UmountPathsUiState())
    val state = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, message = null, messageIsError = false) }
            val entries = withContext(Dispatchers.IO) { repository.read() }
            if (entries == null) {
                _state.update {
                    it.copy(
                        loading = false,
                        supported = false,
                        entries = emptyList(),
                        message = ksuApp.getString(R.string.umount_paths_unsupported),
                        messageIsError = true,
                    )
                }
            } else {
                _state.update {
                    it.copy(
                        loading = false,
                        supported = true,
                        entries = entries,
                        message = null,
                        messageIsError = false,
                    )
                }
            }
        }
    }

    fun setInput(value: String) {
        _state.update { it.copy(input = value, message = null) }
    }

    fun setDetach(value: Boolean) {
        _state.update { it.copy(detach = value) }
    }

    fun add() {
        val current = _state.value
        if (current.busy || current.loading || !current.supported) return
        val path = current.input.trim()
        val validation = validatePath(path)
        if (validation != null) {
            _state.update { it.copy(message = ksuApp.getString(validation), messageIsError = true) }
            return
        }
        if (current.entries.any { it.path == path }) {
            _state.update {
                it.copy(message = ksuApp.getString(R.string.umount_paths_duplicate), messageIsError = true)
            }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val flags = if (current.detach) FLAG_MNT_DETACH else 0
            val error = withContext(Dispatchers.IO) { repository.add(path, flags) }
            _state.update {
                if (error == null) {
                    it.copy(
                        busy = false,
                        input = "",
                        entries = it.entries + UmountEntry(path, flags),
                        message = ksuApp.getString(R.string.umount_paths_added),
                        messageIsError = false,
                    )
                } else {
                    it.copy(busy = false, message = error, messageIsError = true)
                }
            }
        }
    }

    fun remove(entry: UmountEntry) {
        if (_state.value.busy || _state.value.loading) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) { repository.delete(entry.path) }
            _state.update {
                if (error == null) {
                    it.copy(
                        busy = false,
                        entries = it.entries.filterNot { item -> item.path == entry.path },
                        message = ksuApp.getString(R.string.umount_paths_deleted),
                        messageIsError = false,
                    )
                } else {
                    it.copy(busy = false, message = error, messageIsError = true)
                }
            }
        }
    }

    fun wipe() {
        if (_state.value.busy || _state.value.loading) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) { repository.wipe() }
            _state.update {
                if (error == null) {
                    it.copy(
                        busy = false,
                        entries = emptyList(),
                        message = ksuApp.getString(R.string.umount_paths_cleared),
                        messageIsError = false,
                    )
                } else {
                    it.copy(busy = false, message = error, messageIsError = true)
                }
            }
        }
    }

    private fun validatePath(path: String): Int? {
        if (path.isEmpty() || !path.startsWith('/') || path.toByteArray().size > MAX_PATH_BYTES ||
            path.any { it == '\n' || it == '\r' || it == '\u0000' }
        ) {
            return R.string.umount_paths_invalid_path
        }
        return null
    }
}

@Composable
internal fun UmountContent(
    vm: UmountPathsViewModel,
    state: UmountPathsUiState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val canEdit = state.supported && !state.loading && !state.busy
    var confirmWipe by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier,
        contentPadding = contentPadding,
    ) {
            item {
                Spacer(Modifier.height(4.dp))
                FeatureProgress(state.loading)
            }
            item {
                FeatureSectionTitle(stringResource(R.string.umount_paths_list))
                FeatureCard {
                    if (state.entries.isEmpty()) {
                        FeatureText(
                            text = stringResource(R.string.umount_paths_empty),
                            muted = true,
                            size = 13,
                            modifier = Modifier.padding(16.dp),
                        )
                    } else {
                        state.entries.forEach { entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    FeatureText(text = entry.path)
                                    FeatureText(
                                        text = "flags=${entry.flags}",
                                        muted = true,
                                        size = 12,
                                    )
                                }
                                DeleteButton(enabled = canEdit, onClick = { vm.remove(entry) })
                            }
                        }
                    }
                }
            }
            if (state.entries.isNotEmpty()) {
                item {
                    FeatureActionButton(
                        text = stringResource(R.string.umount_paths_wipe),
                        onClick = { confirmWipe = true },
                        enabled = canEdit,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
            item {
                FeatureSectionTitle(stringResource(R.string.umount_paths_add_title))
                FeatureCard {
                    SusfsTextField(
                        value = state.input,
                        onValueChange = vm::setInput,
                        label = stringResource(R.string.umount_paths_path_label),
                        enabled = canEdit,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    FeatureText(
                        text = stringResource(R.string.umount_paths_path_hint),
                        muted = true,
                        size = 12,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    FeatureSwitchRow(
                        title = stringResource(R.string.umount_paths_detach),
                        summary = stringResource(R.string.umount_paths_detach_summary),
                        checked = state.detach,
                        enabled = canEdit,
                        onCheckedChange = vm::setDetach,
                    )
                    FeatureActionButton(
                        text = stringResource(R.string.umount_paths_add),
                        onClick = vm::add,
                        enabled = canEdit && state.input.isNotBlank(),
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
            item {
                state.message?.let { message ->
                    FeatureMessage(text = message, error = state.messageIsError)
                }
            }
            item {
                FeatureSectionTitle(stringResource(R.string.umount_paths_note_title))
                FeatureCard {
                    FeatureText(
                        text = stringResource(R.string.umount_paths_note),
                        muted = true,
                        size = 13,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
    }

    if (confirmWipe) {
        AppAlertDialog(
            title = stringResource(R.string.umount_paths_wipe),
            onDismissRequest = { confirmWipe = false },
            confirmText = stringResource(R.string.umount_paths_wipe),
            onConfirm = {
                confirmWipe = false
                vm.wipe()
            },
            dismissText = stringResource(android.R.string.cancel),
        ) {
            FeatureText(text = stringResource(R.string.umount_paths_wipe_summary))
        }
    }
}

@Composable
fun UmountPathsScreen() {
    val vm: UmountPathsViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val navigator = LocalNavigator.current

    FeatureScaffold(
        title = stringResource(R.string.umount_paths_title),
        onBack = { navigator.pop() },
        onRefresh = vm::refresh,
        refreshEnabled = !state.loading && !state.busy,
    ) { padding ->
        UmountContent(vm, state, Modifier.padding(horizontal = 12.dp), padding)
    }
}

@Composable
private fun DeleteButton(enabled: Boolean, onClick: () -> Unit) {
    val text = stringResource(R.string.umount_paths_delete)
    if (LocalUiMode.current.isMiuixFamily) {
        MiuixTextButton(text = text, onClick = onClick, enabled = enabled)
    } else {
        TextButton(onClick = onClick, enabled = enabled) {
            Text(text)
        }
    }
}
