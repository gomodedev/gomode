// Saved services as cards that edit in place, with unique aliases and URLs and confirmed deletion.
package com.fghbuild.gomode.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.errors.details
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.ui.FailureDetails
import com.fghbuild.gomode.ui.LocalNetworkHint
import com.fghbuild.gomode.ui.serviceText
import kotlinx.coroutines.launch

/**
 * ServicesSetting lists saved services and edits each one inside its own card.
 *
 * A new service draft opens directly below the heading's add action. [finish] flushes the open
 * draft before running its action; [commitURL] saves a completed URL when its field loses focus.
 * While [voiceSessionActive], services cannot be added or deleted: the conversation declares the
 * saved server IDs once, when its model session starts. With several services, a radio button on each card
 * selects the active one, also during a voice session, as the voice bar's switch does; it is the way off a
 * service whose failure hides the voice bar.
 */
@Composable
internal fun ServicesSetting(
    settings: SettingsState,
    edits: SettingsEdits,
    voiceSessionActive: Boolean,
    status: Map<String, ServiceStatus>,
    finish: (suspend () -> Unit) -> Unit,
    commitURL: () -> Unit,
    onRetry: (String) -> Unit,
    onAdded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pendingDelete by rememberSaveable { mutableStateOf<String?>(null) }
    val draft = edits.service
    // A voice session that starts while the dialog is open closes it.
    LaunchedEffect(voiceSessionActive) { if (voiceSessionActive) pendingDelete = null }
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.settings_services),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            if (settings.services.isNotEmpty()) {
                IconButton(
                    onClick = { finish { edits.editService(null) } },
                    enabled = !voiceSessionActive && (draft == null || draft.id != null),
                    modifier = Modifier.testTag("gomode-add-service"),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_add),
                        contentDescription = stringResource(R.string.settings_new_service),
                    )
                }
            }
        }
        if (voiceSessionActive) Text(stringResource(R.string.settings_end_session_to_edit_services))
        if (draft != null && draft.id == null) {
            ServiceEditor(
                draft = draft,
                edits = edits,
                aliasTaken = edits.aliasTaken,
                urlTaken = edits.urlTaken,
                commitURL = commitURL,
                actions = {
                    if (settings.services.isNotEmpty()) {
                        IconButton(
                            onClick = { edits.service = null },
                            modifier = Modifier.testTag("gomode-cancel-service"),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.settings_cancel),
                            )
                        }
                    }
                    IconButton(
                        onClick = { finish { if (edits.addService()) onAdded() } },
                        enabled =
                            !voiceSessionActive &&
                                draft.normalizedURL != null &&
                                !edits.aliasTaken &&
                                !edits.urlTaken &&
                                settings.loadState == SettingsLoadState.Ready,
                        modifier = Modifier.testTag("gomode-create-service"),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_check),
                            contentDescription = stringResource(R.string.settings_add_service),
                        )
                    }
                },
            )
        }
        settings.services.forEach { service ->
            if (draft?.id == service.id) {
                ServiceEditor(
                    draft = draft,
                    edits = edits,
                    aliasTaken = edits.aliasTaken,
                    urlTaken = edits.urlTaken,
                    commitURL = commitURL,
                    actions = {
                        IconButton(
                            onClick = { finish { edits.service = null } },
                            enabled = !edits.aliasTaken && !edits.urlTaken,
                            modifier = Modifier.testTag("gomode-service-done"),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_check),
                                contentDescription = stringResource(R.string.settings_done),
                            )
                        }
                    },
                )
            } else {
                ServiceCard(
                    service = service,
                    // A single service is active by definition, so it shows no choice.
                    selected = (service.id == settings.activeServiceId).takeIf { settings.services.size > 1 },
                    onSelect = { finish { edits.switchService(service.id) } },
                    status = status[service.id] ?: ServiceStatus(),
                    onRetry = { onRetry(service.id) },
                    onEdit = { finish { edits.editService(service) } },
                    deletable = !voiceSessionActive,
                    onDelete = { pendingDelete = service.id },
                )
            }
        }
    }
    val deleting = settings.services.firstOrNull { it.id == pendingDelete }?.takeUnless { voiceSessionActive }
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            // Dialogs open their own window, which does not inherit the screen's flag.
            modifier = Modifier.semantics { testTagsAsResourceId = true },
            title = { Text(stringResource(R.string.settings_delete_title, deleting.label)) },
            text = { Text(stringResource(R.string.settings_delete_service_text, deleting.url)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        scope.launch { edits.removeService(deleting.id) }
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("gomode-confirm-delete-service"),
                ) { Text(stringResource(R.string.settings_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}

@Composable
private fun ServiceEditor(
    draft: ServiceEdit,
    edits: SettingsEdits,
    aliasTaken: Boolean,
    urlTaken: Boolean,
    commitURL: () -> Unit,
    actions: @Composable () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth().testTag("gomode-service-editor"),
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (draft.id ==
                null
            ) {
                Text(stringResource(R.string.settings_new_service), style = MaterialTheme.typography.titleSmall)
            }
            OutlinedTextField(
                value = draft.label,
                onValueChange = { edits.service = edits.service?.copy(label = it) },
                modifier = Modifier.fillMaxWidth().testTag("gomode-service-label"),
                singleLine = true,
                label = { Text(stringResource(R.string.settings_alias)) },
                isError = aliasTaken,
                supportingText = if (aliasTaken) ({ Text(stringResource(R.string.settings_alias_taken)) }) else null,
            )
            val urlError =
                when {
                    draft.url.isNotBlank() && draft.normalizedURL == null -> {
                        stringResource(
                            R.string.settings_invalid_service_url,
                        )
                    }

                    urlTaken -> {
                        stringResource(R.string.settings_url_taken)
                    }

                    else -> {
                        null
                    }
                }
            // The field reports no focus as it appears, which must not commit an address that a call interrupted.
            var urlFocused by remember { mutableStateOf(false) }
            OutlinedTextField(
                value = draft.url,
                onValueChange = { edits.service = edits.service?.copy(url = it) },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .onFocusChanged {
                            if (urlFocused && !it.isFocused) commitURL()
                            urlFocused = it.isFocused
                        }.testTag("gomode-service-url"),
                singleLine = true,
                label = { Text(stringResource(R.string.settings_server_url)) },
                isError = urlError != null,
                supportingText = urlError?.let { { Text(it) } },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) { actions() }
        }
    }
}

@Composable
private fun ServiceCard(
    service: ServiceInstance,
    // Null shows no choice.
    selected: Boolean?,
    onSelect: () -> Unit,
    status: ServiceStatus,
    onRetry: () -> Unit,
    onEdit: () -> Unit,
    deletable: Boolean,
    onDelete: () -> Unit,
) {
    // The URL and failure use the full card width; only the title and status rows hold actions.
    OutlinedCard(Modifier.fillMaxWidth().testTag("gomode-service-${service.id}")) {
        Column(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val title = service.label.ifBlank { service.url }
                if (selected == null) {
                    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                } else {
                    // The radio and title select together; the label names the choice for assistive technology.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier =
                            Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
                                .testTag("gomode-select-service-${service.id}"),
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Text(
                            title,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                IconButton(onClick = onEdit, modifier = Modifier.testTag("gomode-edit-service-${service.id}")) {
                    Icon(
                        painterResource(R.drawable.ic_edit),
                        contentDescription = stringResource(R.string.settings_edit_service),
                    )
                }
                IconButton(
                    onClick = onDelete,
                    enabled = deletable,
                    modifier = Modifier.testTag("gomode-delete-service-${service.id}"),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_delete_filled),
                        contentDescription = stringResource(R.string.settings_delete_service),
                    )
                }
            }
            Column(Modifier.padding(end = 8.dp)) {
                Text(
                    service.url,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // One status line: the failure's cause when there is one, else the readiness.
                val statusText = status.failure?.serviceText()?.text() ?: status.readiness?.let { stringResource(it) }
                if (statusText != null || status.retryLabel != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        statusText?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodyMedium,
                                color =
                                    if (status.failure != null) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                modifier =
                                    Modifier
                                        .weight(
                                            1f,
                                            fill = false,
                                        ).testTag("gomode-service-status-${service.id}"),
                            )
                        }
                        status.retryLabel?.let {
                            IconButton(onClick = onRetry, modifier = Modifier.testTag("gomode-retry-${service.id}")) {
                                Icon(painterResource(R.drawable.ic_refresh), contentDescription = stringResource(it))
                            }
                        }
                    }
                }
                if (status.localNetworkHint) {
                    // Settings never shows above keyguard, so Android's settings for the app can open.
                    val context = LocalContext.current
                    LocalNetworkHint(
                        onOpenAppSettings = {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    "package:${context.packageName}".toUri(),
                                ),
                            )
                        },
                        modifier = Modifier.testTag("gomode-service-local-network-hint-${service.id}"),
                    )
                }
                status.failure?.let {
                    FailureDetails(
                        it.details(),
                        listOf(it.cause, service.id),
                        tag = "gomode-service-details-${service.id}",
                    )
                }
                if (status.needsAttention) {
                    Text(
                        stringResource(R.string.settings_needs_attention),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
