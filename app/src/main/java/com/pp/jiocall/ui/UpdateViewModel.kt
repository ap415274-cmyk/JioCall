package com.pp.jiocall.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pp.jiocall.App
import com.pp.jiocall.update.UpdateChecker
import com.pp.jiocall.update.UpdateInfo
import com.pp.jiocall.update.UpdateNotifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val currentVersion: String) : UpdateState
    data class UpdateAvailable(val info: UpdateInfo) : UpdateState
    data class Downloading(
        val info: UpdateInfo,
        val percent: Int,
        val downloaded: Long,
        val total: Long,
    ) : UpdateState
    data class ReadyToInstall(
        val info: UpdateInfo,
        val file: File,
        val permissionNeeded: Boolean,
    ) : UpdateState
    data class Failed(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/** Shared update flow for the Settings card, background notification, and dialog. */
class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    private val context: Application get() = getApplication()
    private val store get() = (getApplication<Application>() as? App)?.store

    val currentVersion: String =
        UpdateChecker.installedVersionName(application).ifBlank { "1.15" }

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var downloadJob: Job? = null
    private var autoCheckStarted = false

    /**
     * Runs at most one automatic check per process. A pending release saved by
     * the background checker opens the update dialog immediately.
     *
     * The check itself always runs when the app opens: the six-hour background
     * throttle must not hide a release published after the last background
     * check (it used to, so a new version only showed after a manual check).
     */
    fun autoCheckOnce() {
        if (autoCheckStarted) return
        autoCheckStarted = true
        val pending = pendingUpdateIfNewer()
        if (pending != null) {
            UpdateNotifier.cancel(context)
            _state.value = UpdateState.UpdateAvailable(pending)
            return
        }
        checkInternal(manual = false)
    }

    fun check(manual: Boolean = true) {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading) return
        checkInternal(manual)
    }

    private fun checkInternal(manual: Boolean) {
        viewModelScope.launch {
            _state.value = UpdateState.Checking
            val result = UpdateChecker.checkLatest(currentVersion)
            val store = this@UpdateViewModel.store
            val now = System.currentTimeMillis()
            result.fold(
                onSuccess = { info ->
                    if (store != null) {
                        store.setUpdateLastCheckAt(now)
                        if (info != null) {
                            store.savePendingUpdate(info)
                        } else {
                            store.clearPendingUpdate()
                            store.setNotifiedUpdateVersion(null)
                        }
                    }
                    UpdateNotifier.cancel(context)
                    _state.value = when {
                        info != null -> UpdateState.UpdateAvailable(info)
                        manual -> UpdateState.UpToDate(currentVersion)
                        else -> UpdateState.Idle
                    }
                },
                onFailure = {
                    if (!manual && store != null) {
                        store.setUpdateLastCheckAt(
                            now - UpdateChecker.AUTO_CHECK_INTERVAL_MS + UpdateChecker.RETRY_INTERVAL_MS,
                        )
                    }
                    _state.value = if (manual) {
                        UpdateState.Failed("Could not check GitHub. Check your internet connection and try again.")
                    } else {
                        UpdateState.Idle
                    }
                },
            )
        }
    }

    /** Called when the user taps the update notification. */
    fun openUpdateFromNotification() {
        UpdateNotifier.cancel(context)
        val pending = pendingUpdateIfNewer()
        if (pending != null) {
            val current = _state.value
            if (current !is UpdateState.Checking && current !is UpdateState.Downloading) {
                _state.value = UpdateState.UpdateAvailable(pending)
            }
            return
        }
        check(manual = true)
    }

    private fun pendingUpdateIfNewer(): UpdateInfo? {
        val store = store ?: return null
        val pending = store.loadPendingUpdate() ?: return null
        if (UpdateChecker.isNewerVersion(pending.versionName, currentVersion)) return pending
        store.clearPendingUpdate()
        UpdateNotifier.cancel(context)
        return null
    }

    /** Starts the APK download, then opens the Android installer. */
    fun downloadAndInstall() {
        val info = when (val current = _state.value) {
            is UpdateState.UpdateAvailable -> current.info
            is UpdateState.Failed -> current.info
            else -> null
        } ?: return
        downloadJob?.cancel()
        downloadJob = viewModelScope.launch {
            _state.value = UpdateState.Downloading(info, 0, 0L, info.apkSize)
            try {
                val result = UpdateChecker.downloadApk(getApplication(), info) { downloaded, total ->
                    val percent = if (total > 0L) {
                        ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    _state.value = UpdateState.Downloading(info, percent, downloaded, total)
                }
                result.fold(
                    onSuccess = { file ->
                        downloadJob = null
                        afterDownload(info, file)
                    },
                    onFailure = { error ->
                        downloadJob = null
                        _state.value = UpdateState.Failed(
                            error.message ?: "Download failed. Try again.",
                            info,
                        )
                    },
                )
            } catch (cancel: CancellationException) {
                if (_state.value is UpdateState.Downloading) {
                    _state.value = UpdateState.Idle
                }
                throw cancel
            }
        }
    }

    private fun afterDownload(info: UpdateInfo, file: File) {
        if (!UpdateChecker.canInstallPackages(context)) {
            _state.value = UpdateState.ReadyToInstall(info, file, permissionNeeded = true)
            return
        }
        installFile(info, file)
    }

    private fun installFile(info: UpdateInfo, file: File) {
        UpdateChecker.installApk(context, file).fold(
            onSuccess = { _state.value = UpdateState.Idle },
            onFailure = { error ->
                _state.value = UpdateState.Failed(
                    error.message ?: "Could not open the Android installer.",
                    info,
                )
            },
        )
    }

    /** Opens the "install unknown apps" screen for JioCall. */
    fun openInstallPermissionSettings() {
        val current = _state.value as? UpdateState.ReadyToInstall ?: return
        if (!UpdateChecker.openInstallPermissionSettings(context)) {
            _state.value = UpdateState.Failed(
                "Open Settings > Apps > JioCall > Install unknown apps and allow it.",
                current.info,
            )
        }
    }

    /** Called when the app returns to the foreground; installs after the user grants access. */
    fun onResumeCheck() {
        val current = _state.value as? UpdateState.ReadyToInstall ?: return
        if (current.permissionNeeded && UpdateChecker.canInstallPackages(context)) {
            installFile(current.info, current.file)
        }
    }

    fun cancelDownload() {
        if (_state.value is UpdateState.Downloading) {
            downloadJob?.cancel()
            downloadJob = null
            _state.value = UpdateState.Idle
        }
    }

    fun dismiss() {
        when (_state.value) {
            is UpdateState.UpdateAvailable,
            is UpdateState.ReadyToInstall,
            is UpdateState.Failed,
            -> _state.value = UpdateState.Idle
            else -> Unit
        }
    }
}
