// Shows local-model downloads, storage, confirmed deletion and load diagnostics in native settings.
package com.fghbuild.gomode.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.voice.ModelDownloadFormat
import com.fghbuild.gomode.voice.ModelDownloadState
import com.fghbuild.gomode.voice.ModelTransferStage

@Composable
internal fun ModelDownloadSetting(
    model: LocalLlmModel,
    enabled: Boolean,
) {
    val downloads = (LocalContext.current.applicationContext as GoModeApplication).modelDownloads
    val states by downloads.states.collectAsStateWithLifecycle()
    val availableBytes by downloads.availableBytes.collectAsStateWithLifecycle()
    LifecycleResumeEffect(model) {
        downloads.refreshStorage()
        onPauseOrDispose { }
    }
    ModelDownloadControls(
        model,
        checkNotNull(states[model]),
        enabled,
        onDownload = { downloads.download(model) },
        onCancel = { downloads.cancel(model) },
        onRemove = { downloads.remove(model) },
        availableBytes = availableBytes,
    )
    ModelLoadDiagnosticsSetting()
}

@Composable
internal fun ModelDownloadControls(
    model: LocalLlmModel,
    state: ModelDownloadState,
    enabled: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
    availableBytes: Long?,
) {
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { ModelDownloadFormat(locale) }
    val size = (state as? ModelDownloadState.Downloading)?.totalBytes
    val sizeLabel = size?.let(format::bytes)
    var confirmRemoval by remember(model) { mutableStateOf(false) }
    if (confirmRemoval) {
        AlertDialog(
            onDismissRequest = { confirmRemoval = false },
            // Dialogs open their own window, which does not inherit the screen's flag.
            modifier = Modifier.semantics { testTagsAsResourceId = true },
            title = { Text(stringResource(R.string.settings_delete_title, model.label)) },
            text = { Text(stringResource(R.string.settings_model_delete_text)) },
            confirmButton = {
                TextButton(
                    enabled = enabled && state is ModelDownloadState.Ready,
                    onClick = {
                        confirmRemoval = false
                        onRemove()
                    },
                    modifier = Modifier.testTag("gomode-model-delete-confirm"),
                ) { Text(stringResource(R.string.settings_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoval = false }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
    val partial =
        when (state) {
            is ModelDownloadState.Missing -> state.partialBytes
            is ModelDownloadState.Failed -> state.partialBytes
            else -> 0L
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            // The Language model picker above names the model; only the transfer size adds to it.
            sizeLabel?.let {
                Text(
                    stringResource(R.string.settings_model_download_size, it),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            val status =
                when (state) {
                    ModelDownloadState.Checking -> {
                        stringResource(R.string.settings_model_checking)
                    }

                    is ModelDownloadState.Queued -> {
                        if (state.retrying) {
                            stringResource(R.string.settings_model_resuming)
                        } else {
                            stringResource(R.string.settings_model_queued)
                        }
                    }

                    ModelDownloadState.Cancelling -> {
                        stringResource(R.string.settings_model_cancelling)
                    }

                    is ModelDownloadState.Ready -> {
                        state.removalError?.text() ?: stringResource(
                            if (state.removable) {
                                R.string.settings_model_installed
                            } else {
                                R.string.settings_model_installed_developer
                            },
                            format.bytes(state.bytes),
                        )
                    }

                    ModelDownloadState.Removing -> {
                        stringResource(R.string.settings_model_removing)
                    }

                    is ModelDownloadState.Missing -> {
                        if (partial > 0) {
                            stringResource(R.string.settings_model_partial, format.bytes(partial))
                        } else {
                            stringResource(R.string.settings_model_missing)
                        }
                    }

                    is ModelDownloadState.Failed -> {
                        state.message.text()
                    }

                    is ModelDownloadState.Downloading -> {
                        if (size == null) {
                            stringResource(R.string.settings_model_resolving)
                        } else {
                            val percent = format.percent(state.progress.bytes, size)
                            if (state.progress.stage == ModelTransferStage.CHECKING) {
                                stringResource(R.string.settings_model_verifying, percent)
                            } else {
                                val received = format.bytes(state.progress.bytes)
                                stringResource(
                                    R.string.settings_model_downloading,
                                    percent,
                                    received,
                                    format.bytes(size),
                                )
                            }
                        }
                    }
                }
            Text(
                status,
                color =
                    if (state is ModelDownloadState.Failed ||
                        (state is ModelDownloadState.Ready && state.removalError != null)
                    ) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                modifier = Modifier.testTag("gomode-model-download-status"),
            )
            availableBytes?.let {
                Text(
                    stringResource(R.string.settings_model_storage, format.bytes(it)),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("gomode-model-storage"),
                )
            }
            if (state is ModelDownloadState.Downloading) {
                if (size == null) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().testTag("gomode-model-download-progress"),
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { (state.progress.bytes.toFloat() / size).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().testTag("gomode-model-download-progress"),
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state is ModelDownloadState.Ready && state.removable) {
                IconButton(
                    onClick = { confirmRemoval = true },
                    enabled = enabled,
                    modifier = Modifier.testTag("gomode-model-delete"),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_delete),
                        contentDescription = stringResource(R.string.settings_model_delete),
                    )
                }
            }
            if (state is ModelDownloadState.Missing || state is ModelDownloadState.Failed) {
                IconButton(
                    onClick = onDownload,
                    enabled = enabled,
                    modifier = Modifier.testTag("gomode-model-download"),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_download),
                        contentDescription =
                            stringResource(
                                if (partial > 0) {
                                    R.string.settings_model_resume
                                } else if (state is ModelDownloadState.Failed) {
                                    R.string.settings_model_retry
                                } else {
                                    R.string.settings_model_download
                                },
                            ),
                    )
                }
                if (partial > 0) {
                    IconButton(
                        onClick = onCancel,
                        enabled = enabled,
                        modifier = Modifier.testTag("gomode-model-download-cancel"),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_cancel),
                            contentDescription = stringResource(R.string.settings_model_discard),
                        )
                    }
                }
            }
            if (state is ModelDownloadState.Downloading ||
                state is ModelDownloadState.Queued ||
                state == ModelDownloadState.Cancelling
            ) {
                IconButton(
                    onClick = onCancel,
                    enabled = enabled && state != ModelDownloadState.Cancelling,
                    modifier = Modifier.testTag("gomode-model-download-cancel"),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_cancel),
                        contentDescription = stringResource(R.string.settings_model_cancel),
                    )
                }
            }
        }
    }
}
