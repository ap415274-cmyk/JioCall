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

    /**
     * Runs an automatic check every time the app comes to the foreground, at
     * most once per [UpdateChecker.AUTO_CHECK_INTERVAL_MS]. A pending release
     * saved by the background checker opens the update dialog immediately,
     * without waiting for the network — and the check still runs afterwards
     * (when the floor allows) so a *newer* release replaces the shown one
     * instead of being shadowed by it (pending 1.17 while GitHub has 1.18).
     *
     * The five-minute floor (not the old six hours) exists only to stay under
     * GitHub's rate limit — it can never hide a release for more than five
     * minutes, and the background service checks on the same floor anyway.
     */
    fun autoCheckOnForeground() {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading) return
        val pending = pendingUpdateIfNewer()
        if (pending != null) {
            UpdateNotifier.cancel(context)
            _state.value = UpdateState.UpdateAvailable(pending)
            // Fall through: refresh against GitHub so a newer release wins.
        }
        val last = store?.updateLastCheckAt() ?: 0L
        if (System.currentTimeMillis() - last < UpdateChecker.AUTO_CHECK_INTERVAL_MS) return
        checkInternal(manual = false)
    }

    fun check(manual: Boolean = true) {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading) return
        checkInternal(manual)
    }

    private var checkInFlight = false

    private fun checkInternal(manual: Boolean) {
        if (checkInFlight) return
        checkInFlight = true
        // An auto refresh that arrives while the dialog is already up must not
        // blank it: its job is to replace the shown release with a newer one.
        val refreshingShown = !manual && _state.value is UpdateState.UpdateAvailable
        viewModelScope.launch {
            if (!refreshingShown) _state.value = UpdateState.Checking
            val result = UpdateChecker.checkLatest(currentVersion)
            val store = this@UpdateViewModel.store
            val now = System.currentTimeMillis()
            result.fold(
                onSuccess = { info ->
                    checkInFlight = false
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
                    checkInFlight = false
                    if (!manual && store != null) {
                        store.setUpdateLastCheckAt(
                            now - UpdateChecker.AUTO_CHECK_INTERVAL_MS + UpdateChecker.RETRY_INTERVAL_MS,
                        )
                    }
                    _state.value = when {
                        manual -> UpdateState.Failed(
                            "Could not check GitHub. Check your internet connection and try again.",
                        )
                        // Keep the dialog that is already showing; a failed
                        // refresh must not hide a known update.
                        refreshingShown -> _state.value
                        else -> UpdateState.Idle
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
