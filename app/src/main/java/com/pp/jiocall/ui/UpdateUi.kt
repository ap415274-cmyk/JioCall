package com.pp.jiocall.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale

/** Settings card: shows the installed version and a manual GitHub check. */
@Composable
fun UpdateSection() {
    val viewModel: UpdateViewModel = viewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val checking = state is UpdateState.Checking
    val downloading = state is UpdateState.Downloading

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("App updates", style = MaterialTheme.typography.titleSmall)
            Text(
                "Installed version v${viewModel.currentVersion}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val status = when (val current = state) {
                is UpdateState.Checking -> "Checking GitHub for updates…"
                is UpdateState.UpToDate -> "You have the latest version."
                is UpdateState.UpdateAvailable -> "JioCall v${current.info.versionName} is available."
                is UpdateState.Downloading -> "Downloading v${current.info.versionName}… ${current.percent}%"
                is UpdateState.ReadyToInstall -> "Waiting to install v${current.info.versionName}."
                is UpdateState.Failed -> if (current.info == null) current.message else "Update failed. Try again."
                UpdateState.Idle -> null
            }
            if (status != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state is UpdateState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (state is UpdateState.Downloading) {
                val current = state as UpdateState.Downloading
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { current.percent / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { viewModel.check(manual = true) },
                enabled = !checking && !downloading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (checking) "Checking…" else "Check for updates")
            }
        }
    }
}

/** Shows the update dialogs and installs the update after permission is granted. */
@Composable
fun UpdateDialogHost(
    enabled: Boolean = true,
    viewModel: UpdateViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                // Every trip back to the app (cold start or return from
                // background) re-checks GitHub for a newer release.
                Lifecycle.Event.ON_START -> viewModel.autoCheckOnForeground()
                Lifecycle.Event.ON_RESUME -> viewModel.onResumeCheck()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        viewModel.autoCheckOnForeground()
    }
    if (!enabled) return

    when (val current = state) {
        is UpdateState.UpdateAvailable -> {
            val info = current.info
            AlertDialog(
                onDismissRequest = { viewModel.dismiss() },
                title = { Text("Update available") },
                text = {
                    Column {
                        Text("JioCall v${info.versionName} is ready to download from GitHub.")
                        if (info.apkSize > 0L) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "APK size: ${formatBytes(info.apkSize)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (info.releaseNotes.isNotBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Text("What's new", style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(6.dp))
                            Column(
                                Modifier
                                    .heightIn(max = 220.dp)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                Text(info.releaseNotes, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = { viewModel.downloadAndInstall() }) {
                        Text("Download & install")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismiss() }) { Text("Later") }
                },
            )
        }

        is UpdateState.Downloading -> {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Downloading update") },
                text = {
                    Column {
                        Text("JioCall v${current.info.versionName}")
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { current.percent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (current.total > 0L) {
                                "${current.percent}% · ${formatBytes(current.downloaded)} of ${formatBytes(current.total)}"
                            } else {
                                "${current.percent}% · ${formatBytes(current.downloaded)} downloaded"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Android will ask you to confirm the install when the download finishes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.cancelDownload() }) { Text("Cancel") }
                },
            )
        }

        is UpdateState.ReadyToInstall -> {
            if (current.permissionNeeded) {
                AlertDialog(
                    onDismissRequest = { viewModel.dismiss() },
                    title = { Text("Allow app installs") },
                    text = {
                        Text(
                            "JioCall downloaded v${current.info.versionName}. To install it, allow " +
                                "installs from JioCall, then come back to this screen.",
                        )
                    },
                    confirmButton = {
                        Button(onClick = { viewModel.openInstallPermissionSettings() }) {
                            Text("Open settings")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismiss() }) { Text("Later") }
                    },
                )
            }
        }

        is UpdateState.Failed -> {
            val info = current.info
            if (info != null) {
                AlertDialog(
                    onDismissRequest = { viewModel.dismiss() },
                    title = { Text("Update failed") },
                    text = { Text(current.message) },
                    confirmButton = {
                        Button(onClick = { viewModel.downloadAndInstall() }) {
                            Text("Try again")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { viewModel.dismiss() }) { Text("Later") }
                    },
                )
            }
        }

        else -> Unit
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}
