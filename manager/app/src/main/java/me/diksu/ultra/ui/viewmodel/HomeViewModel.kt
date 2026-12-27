package me.diksu.ultra.ui.viewmodel

import android.os.Build
import android.os.SystemClock
import android.system.Os
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.diksu.ultra.BuildConfig
import me.diksu.ultra.Natives
import me.diksu.ultra.data.repository.SettingsRepository
import me.diksu.ultra.data.repository.SettingsRepositoryImpl
import me.diksu.ultra.getKernelVersion
import me.diksu.ultra.ksuApp
import me.diksu.ultra.ui.screen.home.HomeUiState
import me.diksu.ultra.ui.screen.home.KsudUpdateStatus
import me.diksu.ultra.ui.screen.home.SystemInfo
import me.diksu.ultra.ui.screen.home.getManagerVersion
import me.diksu.ultra.ui.util.checkNewVersion
import me.diksu.ultra.ui.util.getSELinuxStatusRaw
import me.diksu.ultra.ui.util.install
import me.diksu.ultra.ui.util.module.LatestVersionInfo
import me.diksu.ultra.ui.util.resolveDeviceName
import me.diksu.ultra.ui.util.rootAvailable

class HomeViewModel(
    private val settingsRepo: SettingsRepository = SettingsRepositoryImpl()
) : ViewModel() {

    private companion object {
        const val UPDATE_CHECK_INTERVAL_MILLIS = 60 * 60 * 1_000L
        const val UPDATE_RETRY_INTERVAL_MILLIS = 5 * 60 * 1_000L
    }

    private val _uiState = MutableStateFlow(buildState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var updateCheckInProgress = false
    private var nextUpdateCheckAt = 0L

    fun refresh() {
        viewModelScope.launch {
            val baseState = withContext(Dispatchers.IO) { buildState() }
            _uiState.update { baseState.copy(latestVersionInfo = it.latestVersionInfo) }
            if (!baseState.checkUpdateEnabled || updateCheckInProgress ||
                SystemClock.elapsedRealtime() < nextUpdateCheckAt
            ) return@launch

            updateCheckInProgress = true
            try {
                val latestVersionInfo = checkNewVersion()
                val interval = if (latestVersionInfo.versionCode > 0) {
                    _uiState.update { it.copy(latestVersionInfo = latestVersionInfo) }
                    UPDATE_CHECK_INTERVAL_MILLIS
                } else {
                    UPDATE_RETRY_INTERVAL_MILLIS
                }
                nextUpdateCheckAt = SystemClock.elapsedRealtime() + interval
            } finally {
                updateCheckInProgress = false
            }
        }
    }

    /**
     * Re-installs the bundled ksud so the userspace binary matches this manager again.
     *
     * The whole point is that a jailbreak user does not have to reboot and re-exploit: the
     * install runs in the session that already has root. [install] reports whether `ksud
     * install` succeeded; either way the status is rebuilt so the card shows the truth, and
     * the outcome is kept in [HomeUiState.ksudUpdate] for the dialog to display.
     */
    fun updateKsud() {
        if (_uiState.value.ksudUpdate == KsudUpdateStatus.Running) return
        _uiState.update { it.copy(ksudUpdate = KsudUpdateStatus.Running) }
        viewModelScope.launch {
            val installed = withContext(Dispatchers.IO) {
                runCatching { install() }.getOrDefault(false)
            }
            val rebuilt = withContext(Dispatchers.IO) { buildState() }
            _uiState.update { previous ->
                rebuilt.copy(
                    latestVersionInfo = previous.latestVersionInfo,
                    ksudUpdate = if (installed) KsudUpdateStatus.Succeeded else KsudUpdateStatus.Failed,
                )
            }
        }
    }

    /** Clears the result of [updateKsud] so the next card tap starts from a clean dialog. */
    fun clearKsudUpdate() {
        if (_uiState.value.ksudUpdate == KsudUpdateStatus.Running) return
        _uiState.update { it.copy(ksudUpdate = KsudUpdateStatus.Idle) }
    }

    private fun buildState(): HomeUiState {
        val kernelVersion = getKernelVersion()
        // The disguise switch the web UI owns: while /data/adb/ksu/hide_manager exists, the home
        // screen reports the kernel as not installed. Read through su because /data/adb is
        // root-only, and read here rather than in the UI so every screen sees the same answer.
        val hidden = me.diksu.ultra.ui.util.isManagerHidden()
        val isManager = Natives.isManager && !hidden
        val ksuVersion = if (isManager) Natives.version else null
        val kernelUAPIVersion = if (isManager) Natives.kernelUAPIVersion else null
        val managerUAPIVersion = Natives.managerUAPIVersion
        val lkmMode = ksuVersion?.let { if (kernelVersion.isGKI()) Natives.isLkmMode else null }
        val isRootAvailable = rootAvailable()
        val managerVersion = getManagerVersion(ksuApp)
        // 开关关掉就一次 su 都不跑：这个检查只对越狱用户有意义，别人不该为它付代价。
        val ksudVersion = if (isManager && settingsRepo.ksudVersionCheck) {
            runCatching { me.diksu.ultra.ui.util.getInstalledKsudVersion() }.getOrNull()
        } else {
            null
        }

        return HomeUiState(
            kernelVersion = kernelVersion,
            ksuVersion = ksuVersion,
            lkmMode = lkmMode,
            isLkmBundled = lkmMode == true && Natives.isLkmBundled,
            isManager = isManager,
            isManagerPrBuild = BuildConfig.IS_PR_BUILD,
            isKernelPrBuild = Natives.isPrBuild,
            requiresNewKernel = isManager && Natives.managerUAPIVersion > Natives.kernelUAPIVersion,
            requiresNewManager = isManager && Natives.managerUAPIVersion < Natives.kernelUAPIVersion,
            kernelUAPIVersion = kernelUAPIVersion,
            managerUAPIVersion = managerUAPIVersion,
            isRootAvailable = isRootAvailable,
            isSafeMode = Natives.isSafeMode,
            isLateLoadMode = Natives.isLateLoadMode,
            checkUpdateEnabled = settingsRepo.checkUpdate,
            latestVersionInfo = LatestVersionInfo(),
            currentManagerVersionCode = managerVersion.versionCode,
            currentManagerVersionName = managerVersion.versionName,
            ksudVersion = ksudVersion,
            systemInfo = SystemInfo(
                kernelVersion = Os.uname().release,
                managerVersion = "${managerVersion.versionName} (${managerVersion.versionCode}-${managerUAPIVersion})",
                deviceModel = resolveDeviceName(),
                fingerprint = Build.FINGERPRINT,
                selinuxStatus = getSELinuxStatusRaw(),
                seccompStatus = runCatching {
                    Os.prctl(21 /* PR_GET_SECCOMP */, 0, 0, 0, 0)
                }.getOrDefault(-1),
            ),
            // Both read module.prop files under /data/adb, so they only mean anything once the
            // manager can see them; on a device without root there is nothing to report anyway.
            zygiskImplementation = if (isRootAvailable) {
                me.diksu.ultra.ui.util.zygiskImplementation()
            } else {
                null
            },
            metaModuleImplementation = if (isRootAvailable) {
                me.diksu.ultra.ui.util.metaModuleImplementation()
            } else {
                null
            },
            xposedImplementation = if (isRootAvailable) {
                me.diksu.ultra.ui.util.xposedImplementation()
            } else {
                null
            },
            // SuSFS lives in the kernel, so this is read through ksud rather than from a
            // module file. Null when nothing answers, which is the normal state on a device
            // that has neither the built-in implementation nor the LKM loaded.
            susfsVersion = if (isRootAvailable) {
                runCatching { me.diksu.ultra.ui.util.susfsVersion() }.getOrNull()
            } else {
                null
            },
            // 内核不向用户态汇报钩子类型，只能从日志和符号表反推；读不到就留空，
            // 那一行会不显示，而不是显示一个猜出来的答案。
            hookType = if (isManager) {
                runCatching { me.diksu.ultra.ui.util.hookType() }.getOrNull()
            } else {
                null
            },
            // 模块列表要 ksud 才读得到，所以和上面的内核信息一样，只在有 root 时才有。
            moduleCount = if (isRootAvailable) {
                runCatching {
                    org.json.JSONArray(
                        me.diksu.ultra.ui.util.listModules(requireSuccess = true)
                    ).length()
                }.getOrNull()
            } else {
                null
            },
            superuserCount = if (isManager) {
                runCatching { me.diksu.ultra.ui.util.getSuperuserCount() }.getOrNull()
            } else {
                null
            },
        )
    }
}
