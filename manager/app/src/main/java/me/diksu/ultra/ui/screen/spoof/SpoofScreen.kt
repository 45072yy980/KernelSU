package me.diksu.ultra.ui.screen.spoof

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import me.diksu.ultra.data.spoof.AppCompatEntry
import me.diksu.ultra.data.spoof.CpuIdentity
import me.diksu.ultra.data.spoof.CpuIdentityReader
import me.diksu.ultra.data.spoof.CpuSpoofEntry
import me.diksu.ultra.data.spoof.SpoofRepository
import me.diksu.ultra.data.spoof.VersionSpoofState
import me.diksu.ultra.ksuApp
import me.diksu.ultra.ui.component.AppSearchField
import me.diksu.ultra.ui.component.AppToggleRow
import me.diksu.ultra.ui.component.FeatureActionButton
import me.diksu.ultra.ui.component.FeatureCard
import me.diksu.ultra.ui.component.FeatureMessage
import me.diksu.ultra.ui.component.FeatureProgress
import me.diksu.ultra.ui.component.FeatureRadioRow
import me.diksu.ultra.ui.component.FeatureScaffold
import me.diksu.ultra.ui.component.FeatureSectionTitle
import me.diksu.ultra.ui.component.FeatureSwitchRow
import me.diksu.ultra.ui.component.FeatureText
import me.diksu.ultra.ui.component.FeatureValueRow
import me.diksu.ultra.ui.component.PickedApp
import me.diksu.ultra.ui.navigation3.LocalNavigator
import me.diksu.ultra.ui.screen.susfs.SusfsTextField

private const val MAX_SEARCH_RESULTS = 80

internal data class SpoofUiState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val cpu: CpuIdentity = CpuIdentity(),
    val cpuIndex: String = "0",
    val allCores: Boolean = true,
    val midr: String = "",
    val bogomips: String = "",
    val hwcap: String = "0x0",
    val hwcap2: String = "0x0",
    val savedCpu: List<CpuSpoofEntry> = emptyList(),
    val version: VersionSpoofState = VersionSpoofState(),
    val globalVersion: String = "",
    val globalUapi: String = "",
    val apps: List<PickedApp> = emptyList(),
    val query: String = "",
    val selectedApp: PickedApp? = null,
    val appVersion: String = "",
    val appUapi: String = "",
    val message: String? = null,
    val messageIsError: Boolean = false,
)

internal class SpoofViewModel : ViewModel() {
    private val repository = SpoofRepository()
    private val _state = MutableStateFlow(SpoofUiState())
    val state = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, message = null, messageIsError = false) }
            val cpu = withContext(Dispatchers.IO) { CpuIdentityReader.read() }
            val savedCpu = withContext(Dispatchers.IO) { repository.readCpuConfig().getOrDefault(emptyList()) }
            val version = withContext(Dispatchers.IO) { repository.readVersion() }
            val apps = withContext(Dispatchers.IO) { loadApps() }
            version.onSuccess { info ->
                _state.update {
                    it.copy(
                        loading = false,
                        cpu = cpu,
                        savedCpu = savedCpu,
                        midr = "0x" + cpu.midr.toUInt().toString(16),
                        bogomips = cpu.bogomips.toString(),
                        hwcap = "0x" + cpu.hwcap.toULong().toString(16),
                        hwcap2 = "0x" + cpu.hwcap2.toULong().toString(16),
                        version = info,
                        globalVersion = info.globalVersion?.toString().orEmpty(),
                        globalUapi = info.globalUapi?.toString().orEmpty(),
                        apps = apps,
                        message = null,
                        messageIsError = false,
                    )
                }
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        loading = false,
                        cpu = cpu,
                        savedCpu = savedCpu,
                        apps = apps,
                        message = error.message ?: error::class.java.simpleName,
                        messageIsError = true,
                    )
                }
            }
        }
    }

    fun setCpuIndex(value: String) = _state.update { it.copy(cpuIndex = value.filter { c -> c.isDigit() }, message = null) }
    fun setAllCores(value: Boolean) = _state.update { it.copy(allCores = value) }
    fun setMidr(value: String) = _state.update { it.copy(midr = value, message = null) }
    fun setBogomips(value: String) = _state.update { it.copy(bogomips = value.filter { c -> c.isDigit() }, message = null) }
    fun setHwcap(value: String) = _state.update { it.copy(hwcap = value, message = null) }
    fun setHwcap2(value: String) = _state.update { it.copy(hwcap2 = value, message = null) }
    fun setGlobalVersion(value: String) = _state.update { it.copy(globalVersion = value.filter { c -> c.isDigit() }, message = null) }
    fun setGlobalUapi(value: String) = _state.update { it.copy(globalUapi = value.filter { c -> c.isDigit() }, message = null) }
    fun setQuery(value: String) = _state.update { it.copy(query = value) }
    fun selectApp(app: PickedApp?) = _state.update { it.copy(selectedApp = app, message = null) }
    fun setAppVersion(value: String) = _state.update { it.copy(appVersion = value.filter { c -> c.isDigit() }, message = null) }
    fun setAppUapi(value: String) = _state.update { it.copy(appUapi = value.filter { c -> c.isDigit() }, message = null) }

    fun applyCpu() {
        val current = _state.value
        if (current.busy || current.loading) return
        val midr = parseHexInt(current.midr)
        val hwcap = parseHexLong(current.hwcap)
        val hwcap2 = parseHexLong(current.hwcap2)
        if (midr == null || hwcap == null || hwcap2 == null) {
            fail(ksuApp.getString(R.string.spoof_invalid_number))
            return
        }
        val indices = if (current.allCores) {
            (0 until current.cpu.coreCount.coerceAtLeast(1)).toList()
        } else {
            listOfNotNull(current.cpuIndex.toIntOrNull())
        }
        if (indices.isEmpty() || indices.any { it !in 0 until current.cpu.coreCount.coerceAtLeast(1) }) {
            fail(ksuApp.getString(R.string.spoof_invalid_cpu_index))
            return
        }
        val bogomips = current.bogomips.toIntOrNull() ?: 0
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            var error: String? = null
            withContext(Dispatchers.IO) {
                for (index in indices) {
                    val result = repository.spoofCpu(index, midr, bogomips, hwcap, hwcap2)
                    if (result != null) {
                        error = result
                        break
                    }
                }
            }
            val savedCpu = withContext(Dispatchers.IO) {
                repository.readCpuConfig().getOrDefault(_state.value.savedCpu)
            }
            _state.update {
                it.copy(
                    busy = false,
                    savedCpu = savedCpu,
                    message = error ?: ksuApp.getString(R.string.spoof_cpu_applied, indices.size),
                    messageIsError = error != null,
                )
            }
        }
    }

    fun removeSavedCpu(entry: CpuSpoofEntry) {
        if (_state.value.busy || _state.value.loading) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) { repository.cpuDel(entry.cpu) }
            val savedCpu = withContext(Dispatchers.IO) {
                repository.readCpuConfig().getOrDefault(_state.value.savedCpu)
            }
            _state.update {
                it.copy(
                    busy = false,
                    savedCpu = savedCpu,
                    message = error ?: ksuApp.getString(R.string.spoof_cpu_deleted),
                    messageIsError = error != null,
                )
            }
        }
    }

    fun resetSavedCpu() {
        if (_state.value.busy || _state.value.loading) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) { repository.cpuReset() }
            val savedCpu = withContext(Dispatchers.IO) {
                repository.readCpuConfig().getOrDefault(emptyList())
            }
            _state.update {
                it.copy(
                    busy = false,
                    savedCpu = savedCpu,
                    message = error ?: ksuApp.getString(R.string.spoof_cpu_reset_done),
                    messageIsError = error != null,
                )
            }
        }
    }

    fun saveGlobal() {
        val current = _state.value
        if (current.busy || current.loading) return
        val version = current.globalVersion.toIntOrNull() ?: 0
        val uapi = current.globalUapi.toIntOrNull() ?: 0
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) { repository.setGlobal(version, uapi) }
            val reloaded = withContext(Dispatchers.IO) { repository.readVersion() }
            _state.update {
                reloaded.fold(
                    onSuccess = { info ->
                        it.copy(
                            busy = false,
                            version = info,
                            globalVersion = info.globalVersion?.toString().orEmpty(),
                            globalUapi = info.globalUapi?.toString().orEmpty(),
                            message = error ?: ksuApp.getString(R.string.spoof_version_saved),
                            messageIsError = error != null,
                        )
                    },
                    onFailure = { failure ->
                        it.copy(busy = false, message = failure.message, messageIsError = true)
                    },
                )
            }
        }
    }

    fun resetAll() {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) { repository.reset() }
            val reloaded = withContext(Dispatchers.IO) { repository.readVersion() }
            _state.update {
                reloaded.fold(
                    onSuccess = { info ->
                        it.copy(
                            busy = false,
                            version = info,
                            globalVersion = "",
                            globalUapi = "",
                            message = error ?: ksuApp.getString(R.string.spoof_reset_done),
                            messageIsError = error != null,
                        )
                    },
                    onFailure = { failure ->
                        it.copy(busy = false, message = failure.message, messageIsError = true)
                    },
                )
            }
        }
    }

    fun addAppCompat() {
        val current = _state.value
        if (current.busy || current.loading) return
        val app = current.selectedApp
        if (app == null) {
            fail(ksuApp.getString(R.string.spoof_select_app))
            return
        }
        val version = current.appVersion.toIntOrNull() ?: 0
        val uapi = current.appUapi.toIntOrNull() ?: 0
        if (version == 0 && uapi == 0) {
            fail(ksuApp.getString(R.string.spoof_app_needs_value))
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) {
                repository.appSet(app.uid % 100000, app.packageName, version, uapi)
            }
            val reloaded = withContext(Dispatchers.IO) { repository.readVersion() }
            _state.update {
                reloaded.fold(
                    onSuccess = { info ->
                        it.copy(
                            busy = false,
                            version = info,
                            selectedApp = null,
                            appVersion = "",
                            appUapi = "",
                            message = error ?: ksuApp.getString(R.string.spoof_app_saved),
                            messageIsError = error != null,
                        )
                    },
                    onFailure = { failure ->
                        it.copy(busy = false, message = failure.message, messageIsError = true)
                    },
                )
            }
        }
    }

    fun removeAppCompat(entry: AppCompatEntry) {
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, message = null, messageIsError = false) }
            val error = withContext(Dispatchers.IO) { repository.appDel(entry.appid) }
            val reloaded = withContext(Dispatchers.IO) { repository.readVersion() }
            _state.update {
                reloaded.fold(
                    onSuccess = { info ->
                        it.copy(
                            busy = false,
                            version = info,
                            message = error ?: ksuApp.getString(R.string.spoof_app_deleted),
                            messageIsError = error != null,
                        )
                    },
                    onFailure = { failure ->
                        it.copy(busy = false, message = failure.message, messageIsError = true)
                    },
                )
            }
        }
    }

    private fun fail(message: String) {
        _state.update { it.copy(message = message, messageIsError = true) }
    }

    private fun loadApps(): List<PickedApp> {
        val pm = ksuApp.packageManager
        return pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .asSequence()
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { PickedApp(it.packageName, pm.getApplicationLabel(it).toString(), it.uid, it) }
            .sortedBy { it.label.lowercase() }
            .toList()
    }
}

private fun parseHexInt(text: String): Int? {
    val value = text.trim()
    return runCatching {
        if (value.startsWith("0x", true)) value.substring(2).toUInt(16).toInt()
        else value.toInt()
    }.getOrNull()
}

private fun parseHexLong(text: String): Long? {
    val value = text.trim()
    return runCatching {
        if (value.startsWith("0x", true)) value.substring(2).toULong(16).toLong()
        else value.toLong()
    }.getOrNull()
}

@Composable
internal fun SpoofContent(
    vm: SpoofViewModel,
    state: SpoofUiState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    val canEdit = !state.loading && !state.busy
    val canEditCpu = canEdit && state.cpu.supported
    val visibleApps = remember(state.apps, state.query) {
        if (state.query.isBlank()) state.apps.take(MAX_SEARCH_RESULTS)
        else state.apps.filter {
            it.label.contains(state.query, ignoreCase = true) || it.packageName.contains(state.query, ignoreCase = true)
        }.take(MAX_SEARCH_RESULTS)
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = contentPadding,
    ) {
            item {
                Spacer(Modifier.height(4.dp))
                FeatureProgress(state.loading)
            }
            state.message?.let { message ->
                item { FeatureMessage(text = message, error = state.messageIsError) }
            }

            item {
                FeatureSectionTitle(stringResource(R.string.spoof_cpu_title))
                FeatureCard {
                    FeatureValueRow(stringResource(R.string.spoof_field_midr), state.midr.ifBlank { "—" })
                    FeatureValueRow(stringResource(R.string.spoof_field_bogomips), state.bogomips.ifBlank { "—" })
                    FeatureValueRow(stringResource(R.string.spoof_field_hwcap), state.hwcap)
                    FeatureValueRow(stringResource(R.string.spoof_field_hwcap2), state.hwcap2)
                    FeatureValueRow(stringResource(R.string.spoof_field_cores), state.cpu.coreCount.toString())
                }
            }
            item {
                FeatureCard {
                    if (!state.cpu.supported) {
                        FeatureMessage(text = stringResource(R.string.spoof_cpu_unsupported), error = true)
                    }
                    SusfsTextField(
                        value = state.midr,
                        onValueChange = vm::setMidr,
                        label = stringResource(R.string.spoof_field_midr),
                        enabled = canEditCpu,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    SusfsTextField(
                        value = state.bogomips,
                        onValueChange = vm::setBogomips,
                        label = stringResource(R.string.spoof_field_bogomips),
                        enabled = canEditCpu,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    SusfsTextField(
                        value = state.hwcap,
                        onValueChange = vm::setHwcap,
                        label = stringResource(R.string.spoof_field_hwcap),
                        enabled = canEditCpu,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    SusfsTextField(
                        value = state.hwcap2,
                        onValueChange = vm::setHwcap2,
                        label = stringResource(R.string.spoof_field_hwcap2),
                        enabled = canEditCpu,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    FeatureSwitchRow(
                        title = stringResource(R.string.spoof_all_cores),
                        summary = stringResource(R.string.spoof_all_cores_summary),
                        checked = state.allCores,
                        enabled = canEditCpu,
                        onCheckedChange = vm::setAllCores,
                    )
                    if (!state.allCores) {
                        SusfsTextField(
                            value = state.cpuIndex,
                            onValueChange = vm::setCpuIndex,
                            label = stringResource(R.string.spoof_cpu_index),
                            enabled = canEditCpu,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                    FeatureText(
                        text = stringResource(R.string.spoof_cpu_global_hint),
                        muted = true,
                        size = 12,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    FeatureActionButton(
                        text = stringResource(R.string.spoof_cpu_apply),
                        onClick = vm::applyCpu,
                        enabled = canEditCpu,
                        modifier = Modifier.padding(8.dp),
                    )
                    FeatureText(
                        text = stringResource(R.string.spoof_cpu_warning),
                        muted = true,
                        size = 12,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }

            item {
                FeatureSectionTitle(stringResource(R.string.spoof_cpu_presets_title))
                FeatureCard {
                    listOf(
                        "Cortex-A76" to "0x410fd0b0",
                        "Cortex-A55" to "0x410fd050",
                        "Neoverse-N1" to "0x410fd0c0",
                    ).forEach { (name, midr) ->
                        FeatureRadioRow(
                            title = name,
                            summary = midr,
                            selected = state.midr.equals(midr, ignoreCase = true),
                            enabled = canEditCpu,
                            onClick = { vm.setMidr(midr) },
                        )
                    }
                }
            }

            item {
                FeatureSectionTitle(stringResource(R.string.spoof_cpu_saved_title))
                FeatureCard {
                    if (state.savedCpu.isEmpty()) {
                        FeatureText(
                            text = stringResource(R.string.spoof_cpu_saved_empty),
                            muted = true,
                            size = 13,
                            modifier = Modifier.padding(16.dp),
                        )
                    } else {
                        state.savedCpu.forEach { entry ->
                            FeatureValueRow(
                                label = "CPU ${entry.cpu}",
                                value = "0x" + entry.midr.toUInt().toString(16),
                            )
                            FeatureActionButton(
                                text = stringResource(R.string.spoof_cpu_delete),
                                onClick = { vm.removeSavedCpu(entry) },
                                enabled = canEdit,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        FeatureActionButton(
                            text = stringResource(R.string.spoof_cpu_reset),
                            onClick = vm::resetSavedCpu,
                            enabled = canEdit,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }

            item {
                FeatureSectionTitle(stringResource(R.string.spoof_version_title))
                FeatureCard {
                    FeatureValueRow(stringResource(R.string.spoof_field_kernel_version), state.version.version.toString())
                    FeatureValueRow(stringResource(R.string.spoof_field_uapi), state.version.uapi.toString())
                    SusfsTextField(
                        value = state.globalVersion,
                        onValueChange = vm::setGlobalVersion,
                        label = stringResource(R.string.spoof_global_version),
                        enabled = canEdit,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    SusfsTextField(
                        value = state.globalUapi,
                        onValueChange = vm::setGlobalUapi,
                        label = stringResource(R.string.spoof_global_uapi),
                        enabled = canEdit,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    FeatureText(
                        text = stringResource(R.string.spoof_version_hint),
                        muted = true,
                        size = 12,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    FeatureActionButton(
                        text = stringResource(R.string.spoof_save),
                        onClick = vm::saveGlobal,
                        enabled = canEdit,
                        modifier = Modifier.padding(8.dp),
                    )
                    FeatureActionButton(
                        text = stringResource(R.string.spoof_reset),
                        onClick = vm::resetAll,
                        enabled = canEdit,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }

            item {
                FeatureSectionTitle(stringResource(R.string.spoof_app_title))
                FeatureCard {
                    if (state.version.apps.isEmpty()) {
                        FeatureText(
                            text = stringResource(R.string.spoof_app_empty),
                            muted = true,
                            size = 13,
                            modifier = Modifier.padding(16.dp),
                        )
                    } else {
                        state.version.apps.forEach { entry ->
                            FeatureValueRow(
                                label = entry.packageName,
                                value = "v=${entry.version} uapi=${entry.uapi}",
                            )
                            FeatureActionButton(
                                text = stringResource(R.string.spoof_app_delete),
                                onClick = { vm.removeAppCompat(entry) },
                                enabled = canEdit,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
            item {
                FeatureCard {
                    AppSearchField(
                        value = state.query,
                        onValueChange = vm::setQuery,
                        label = stringResource(R.string.feature_app_search),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                    if (visibleApps.isEmpty()) {
                        FeatureText(
                            text = stringResource(R.string.feature_app_no_match),
                            muted = true,
                            size = 13,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    } else {
                        visibleApps.forEach { app ->
                            AppToggleRow(
                                app = app,
                                checked = state.selectedApp?.uid == app.uid,
                                enabled = canEdit,
                                onCheckedChange = { on -> vm.selectApp(if (on) app else null) },
                            )
                        }
                    }
                    SusfsTextField(
                        value = state.appVersion,
                        onValueChange = vm::setAppVersion,
                        label = stringResource(R.string.spoof_app_version),
                        enabled = canEdit,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    SusfsTextField(
                        value = state.appUapi,
                        onValueChange = vm::setAppUapi,
                        label = stringResource(R.string.spoof_app_uapi),
                        enabled = canEdit,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    FeatureActionButton(
                        text = stringResource(R.string.spoof_app_save),
                        onClick = vm::addAppCompat,
                        enabled = canEdit && state.selectedApp != null,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
fun SpoofScreen() {
    val vm: SpoofViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val navigator = LocalNavigator.current

    FeatureScaffold(
        title = stringResource(R.string.spoof_title),
        onBack = { navigator.pop() },
        onRefresh = vm::refresh,
        refreshEnabled = !state.loading && !state.busy,
    ) { padding ->
        SpoofContent(vm, state, Modifier.padding(horizontal = 12.dp), padding)
    }
}
