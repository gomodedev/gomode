// Discloses persisted model-load timing, sampled memory and correlated Android exit diagnostics.
package com.fghbuild.gomode.ui.settings

import android.annotation.SuppressLint
import android.app.ApplicationExitInfo
import android.content.res.Resources
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.voice.ModelDownloadFormat
import com.fghbuild.gomode.voice.ModelLoadHistory
import com.fghbuild.gomode.voice.ModelLoadOutcome
import com.fghbuild.gomode.voice.ModelLoadRecord
import com.fghbuild.gomode.voice.ModelLoadStage
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ModelLoadDiagnosticsSetting() {
    val diagnostics = (LocalContext.current.applicationContext as GoModeApplication).modelLoadDiagnostics
    val history by diagnostics.history.collectAsStateWithLifecycle()
    ModelLoadDiagnosticsControls(history)
}

@Composable
internal fun ModelLoadDiagnosticsControls(history: ModelLoadHistory) {
    var expanded by remember { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val format = remember(locale) { ModelDownloadFormat(locale) }
    if (history.latest == null) return
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("gomode-model-diagnostics")) {
        Text(stringResource(if (expanded) R.string.settings_diagnostics_hide else R.string.settings_diagnostics_show))
    }
    if (expanded) {
        val resources = LocalResources.current
        SelectionContainer {
            Text(
                listOfNotNull(history.latest, history.previous).joinToString("\n\n") { record ->
                    record.describe(resources, format)
                } +
                    "\n\n" +
                    stringResource(R.string.settings_diagnostics_memory_note),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("gomode-model-diagnostics-details"),
            )
        }
    }
}

private fun ModelLoadRecord.describe(
    resources: Resources,
    format: ModelDownloadFormat,
): String =
    buildString {
        val label = LocalLlmModel.entries.firstOrNull { it.name == model }?.label ?: model
        appendLine(
            resources.getQuantityString(
                R.plurals.settings_diagnostics_model,
                contextTokens,
                label,
                contextTokens,
                backend,
            ),
        )
        appendLine(DateFormat.getDateTimeInstance().format(Date(startedAtMs)))
        val outcomeLabel =
            when (outcome) {
                ModelLoadOutcome.LOADING -> R.string.settings_diagnostics_loading
                ModelLoadOutcome.INTERRUPTED -> R.string.settings_diagnostics_interrupted
                ModelLoadOutcome.READY -> R.string.settings_diagnostics_ready
                ModelLoadOutcome.FAILED -> R.string.settings_diagnostics_failed
            }
        val stageLabel =
            when (stage) {
                ModelLoadStage.ENGINE_CREATION -> R.string.settings_diagnostics_engine_creation
                ModelLoadStage.ENGINE_INITIALIZATION -> R.string.settings_diagnostics_engine_initialization
                ModelLoadStage.CONVERSATION_CREATION -> R.string.settings_diagnostics_conversation_creation
            }
        appendLine("${resources.getString(outcomeLabel)} · ${resources.getString(stageLabel)} · $durationMs ms")
        appendLine(resources.getString(R.string.settings_diagnostics_peak_rss, format.bytes(peakSampledRssBytes)))
        appendLine(resources.getString(R.string.settings_diagnostics_peak_pss, format.bytes(peakSampledPssBytes)))
        appendLine(
            resources.getString(
                R.string.settings_diagnostics_peak_native_heap,
                format.bytes(peakSampledNativeHeapBytes),
            ),
        )
        appendLine(
            resources.getString(
                R.string.settings_diagnostics_minimum_available,
                format.bytes(minimumAvailableBytes),
                format.bytes(totalMemoryBytes),
            ),
        )
        failureClass?.let { appendLine(resources.getString(R.string.settings_diagnostics_failure, it)) }
        exit?.let {
            val reason =
                exitReasons[it.reason]?.let(resources::getString)
                    ?: resources.getString(R.string.settings_exit_reason_code, it.reason)
            appendLine(resources.getString(R.string.settings_diagnostics_exit, pid, reason, it.status))
            appendLine(
                resources.getString(
                    R.string.settings_diagnostics_exit_memory,
                    format.bytes(it.rssBytes),
                    format.bytes(it.pssBytes),
                ),
            )
        }
        if (outcome == ModelLoadOutcome.INTERRUPTED && exit == null) {
            appendLine(resources.getString(R.string.settings_diagnostics_no_exit))
        }
    }.trimEnd()

// The name of each ApplicationExitInfo reason; another reason shows its code.
@SuppressLint("InlinedApi") // The reasons are compile-time constants; an older Android never reports the newer ones.
private val exitReasons =
    mapOf(
        ApplicationExitInfo.REASON_LOW_MEMORY to R.string.settings_exit_low_memory,
        ApplicationExitInfo.REASON_CRASH_NATIVE to R.string.settings_exit_crash_native,
        ApplicationExitInfo.REASON_CRASH to R.string.settings_exit_crash,
        ApplicationExitInfo.REASON_ANR to R.string.settings_exit_anr,
        ApplicationExitInfo.REASON_USER_REQUESTED to R.string.settings_exit_user_requested,
        ApplicationExitInfo.REASON_USER_STOPPED to R.string.settings_exit_user_stopped,
        ApplicationExitInfo.REASON_SIGNALED to R.string.settings_exit_signaled,
        ApplicationExitInfo.REASON_EXIT_SELF to R.string.settings_exit_self,
        ApplicationExitInfo.REASON_PACKAGE_UPDATED to R.string.settings_exit_package_updated,
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE to R.string.settings_exit_package_state_change,
        ApplicationExitInfo.REASON_PERMISSION_CHANGE to R.string.settings_exit_permission_change,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to R.string.settings_exit_initialization_failure,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to R.string.settings_exit_excessive_resource_usage,
        ApplicationExitInfo.REASON_DEPENDENCY_DIED to R.string.settings_exit_dependency_died,
        ApplicationExitInfo.REASON_FREEZER to R.string.settings_exit_freezer,
        ApplicationExitInfo.REASON_UNKNOWN to R.string.settings_exit_unknown,
        ApplicationExitInfo.REASON_OTHER to R.string.settings_exit_other,
    )
