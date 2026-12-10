package com.example.updater

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.util.rememberSafeClick
import kotlinx.coroutines.launch
import java.io.File

sealed interface UpdaterUiState {
    data object Idle : UpdaterUiState
    data object Checking : UpdaterUiState
    data class UpToDate(val currentVersion: String, val currentCode: Long) : UpdaterUiState
    data class Available(val manifest: UpdateManifest) : UpdaterUiState
    data class Downloading(val manifest: UpdateManifest, val progress: Float?) : UpdaterUiState
    data class ReadyToInstall(val apkFile: File, val manifest: UpdateManifest) : UpdaterUiState
    data class Error(val message: String) : UpdaterUiState
}

@Composable
fun UpdaterDialog(
    initialAvailableUpdate: UpdateManifest? = null,
    onDismiss: () -> Unit,
    onUpdateAvailableDiscovered: (UpdateManifest?) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val (installedCode, installedName) = remember {
        com.example.BuildConfig.VERSION_CODE.toLong() to com.example.BuildConfig.VERSION_NAME
    }

    var uiState by remember(initialAvailableUpdate) {
        mutableStateOf<UpdaterUiState>(
            if (initialAvailableUpdate != null) {
                UpdaterUiState.Available(initialAvailableUpdate)
            } else {
                UpdaterUiState.Checking
            }
        )
    }

    var showManifestConfig by remember { mutableStateOf(false) }
    var manifestUrlInput by remember { mutableStateOf(AppUpdater.getDefaultManifestUrl()) }
    var pendingInstallFile by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(Unit) {
        val loadedUrl = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            AppUpdater.getEffectiveManifestUrl(context)
        }
        manifestUrlInput = loadedUrl
    }

    fun launchInstaller(apkFile: File) {
        try {
            if (!AppUpdater.canRequestPackageInstalls(context)) {
                pendingInstallFile = apkFile
                return
            }
            val intent = AppUpdater.buildInstallIntent(context, apkFile)
            context.startActivity(intent)
        } catch (e: Exception) {
            uiState = UpdaterUiState.Error(
                "Could not open Android package installer: ${e.message ?: "unknown error"}"
            )
        }
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val queuedFile = pendingInstallFile
        if (queuedFile != null && queuedFile.exists() && AppUpdater.canRequestPackageInstalls(context)) {
            pendingInstallFile = null
            launchInstaller(queuedFile)
        }
    }

    fun runCheck() {
        if (uiState is UpdaterUiState.Downloading) return
        uiState = UpdaterUiState.Checking
        scope.launch {
            val outcome = AppUpdater.checkForUpdate(context)
            uiState = when (outcome) {
                is UpdateCheckOutcome.UpToDate -> {
                    onUpdateAvailableDiscovered(null)
                    UpdaterUiState.UpToDate(outcome.currentVersionName, outcome.currentVersionCode)
                }

                is UpdateCheckOutcome.UpdateAvailable -> {
                    onUpdateAvailableDiscovered(outcome.manifest)
                    UpdaterUiState.Available(outcome.manifest)
                }

                is UpdateCheckOutcome.Error -> UpdaterUiState.Error(outcome.message)
            }
        }
    }

    fun runDownload(manifest: UpdateManifest) {
        if (uiState is UpdaterUiState.Downloading) return
        uiState = UpdaterUiState.Downloading(manifest, null)
        scope.launch {
            val outcome = AppUpdater.downloadAndVerifyApk(context, manifest) { progress ->
                uiState = UpdaterUiState.Downloading(manifest, progress)
            }
            when (outcome) {
                is UpdateDownloadOutcome.VerifiedReadyToInstall -> {
                    uiState = UpdaterUiState.ReadyToInstall(outcome.apkFile, outcome.manifest)
                    if (AppUpdater.canRequestPackageInstalls(context)) {
                        launchInstaller(outcome.apkFile)
                    } else {
                        pendingInstallFile = outcome.apkFile
                    }
                }

                is UpdateDownloadOutcome.Error -> {
                    uiState = UpdaterUiState.Error(outcome.message)
                }
            }
        }
    }

    LaunchedEffect(initialAvailableUpdate) {
        if (initialAvailableUpdate == null) {
            runCheck()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onBackground,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        icon = {
            Icon(
                imageVector = Icons.Rounded.SystemUpdate,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.updater_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                val safeToggleConfig = rememberSafeClick { showManifestConfig = !showManifestConfig }
                IconButton(
                    onClick = safeToggleConfig,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("toggle_manifest_config_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "Configure update manifest URL",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Installed: v$installedName (code $installedCode)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (showManifestConfig) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Release Manifest URL (HTTPS latest.json)",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            OutlinedTextField(
                                value = manifestUrlInput,
                                onValueChange = { manifestUrlInput = it },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("manifest_url_input"),
                                textStyle = MaterialTheme.typography.bodySmall
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val safeResetUrl = rememberSafeClick {
                                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                        AppUpdater.saveManifestUrlOverride(context, null)
                                    }
                                    manifestUrlInput = AppUpdater.getDefaultManifestUrl()
                                    runCheck()
                                }
                                val safeSaveAndCheck = rememberSafeClick {
                                    if (AppUpdater.isValidHttpsUrl(manifestUrlInput)) {
                                        val inputCopy = manifestUrlInput
                                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                            AppUpdater.saveManifestUrlOverride(context, inputCopy)
                                        }
                                        runCheck()
                                    } else {
                                        Toast.makeText(
                                            context,
                                            "Manifest URL must start with https://",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                                OutlinedButton(
                                    onClick = safeResetUrl,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Reset", fontSize = 12.sp)
                                }
                                Button(
                                    onClick = safeSaveAndCheck,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Save & Check", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }

                when (val state = uiState) {
                    UpdaterUiState.Idle -> Unit

                    UpdaterUiState.Checking -> {
                        Text(
                            text = "Checking latest.json over HTTPS...",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    is UpdaterUiState.UpToDate -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.tertiary
                            )
                            Text(
                                text = "You are on the latest verified build (v${state.currentVersion}).",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }

                    is UpdaterUiState.Available -> {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f))
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "Update Ready: v${state.manifest.versionName} (code ${state.manifest.versionCode})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                if (!state.manifest.releaseNotes.isNullOrBlank()) {
                                    Text(
                                        text = state.manifest.releaseNotes,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Rounded.Security,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.tertiary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "SHA-256: ${state.manifest.sha256.take(16)}...",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    is UpdaterUiState.Downloading -> {
                        Text(
                            text = "Downloading & verifying SHA-256 + signing key...",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (state.progress != null) {
                            LinearProgressIndicator(
                                progress = { state.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "${(state.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }

                    is UpdaterUiState.ReadyToInstall -> {
                        val needsPermission = !AppUpdater.canRequestPackageInstalls(context)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.tertiary
                            )
                            Text(
                                text = if (needsPermission) {
                                    "APK verified! Allow My Weather to install updates in Android Settings to continue."
                                } else {
                                    "APK SHA-256 and signing certificate verified. Ready to install v${state.manifest.versionName}."
                                },
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }

                    is UpdaterUiState.Error -> {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f))
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = state.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when (val state = uiState) {
                is UpdaterUiState.Available -> {
                    val safeDownload = rememberSafeClick { runDownload(state.manifest) }
                    Button(
                        onClick = safeDownload,
                        modifier = Modifier.testTag("updater_download_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.updater_download_install))
                    }
                }

                is UpdaterUiState.ReadyToInstall -> {
                    if (!AppUpdater.canRequestPackageInstalls(context)) {
                        val safePermClick = rememberSafeClick {
                            pendingInstallFile = state.apkFile
                            unknownSourcesLauncher.launch(
                                AppUpdater.buildUnknownSourcesSettingsIntent(context)
                            )
                        }
                        Button(
                            onClick = safePermClick,
                            modifier = Modifier.testTag("updater_permission_button")
                        ) {
                            Text(stringResource(R.string.updater_allow_unknown_sources))
                        }
                    } else {
                        val safeInstallClick = rememberSafeClick { launchInstaller(state.apkFile) }
                        Button(
                            onClick = safeInstallClick,
                            modifier = Modifier.testTag("updater_install_button")
                        ) {
                            Text(stringResource(R.string.updater_install_now))
                        }
                    }
                }

                is UpdaterUiState.UpToDate, is UpdaterUiState.Error, UpdaterUiState.Idle -> {
                    val safeRecheck = rememberSafeClick { runCheck() }
                    Button(
                        onClick = safeRecheck,
                        modifier = Modifier.testTag("updater_recheck_button")
                    ) {
                        Text(stringResource(R.string.updater_check_now))
                    }
                }

                UpdaterUiState.Checking, is UpdaterUiState.Downloading -> Unit
            }
        },
        dismissButton = {
            val safeDismiss = rememberSafeClick(onClick = onDismiss)
            TextButton(onClick = safeDismiss) {
                Text("Close")
            }
        }
    )
}
