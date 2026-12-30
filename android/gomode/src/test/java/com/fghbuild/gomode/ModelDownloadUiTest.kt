// Exercises model download controls, recovery and active-voice guards with controlled installation state.
package com.fghbuild.gomode

import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.fghbuild.gomode.data.LocalLlmModel
import com.fghbuild.gomode.errors.userText
import com.fghbuild.gomode.ui.settings.ModelDownloadControls
import com.fghbuild.gomode.ui.settings.ModelLoadDiagnosticsControls
import com.fghbuild.gomode.voice.LocalModelLoadDiagnostics
import com.fghbuild.gomode.voice.ModelDownloadState
import com.fghbuild.gomode.voice.ModelLoadStage
import com.fghbuild.gomode.voice.ModelTransferProgress
import com.fghbuild.gomode.voice.ModelTransferStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class ModelDownloadUiTest {
    @get:Rule
    val compose = LoadTolerantComposeRule()

    @Test
    fun downloadStatesOfferRecoveryAndRespectActiveVoice() {
        var state by mutableStateOf<ModelDownloadState>(ModelDownloadState.Missing(0))
        var enabled by mutableStateOf(true)
        var starts = 0
        var cancels = 0
        compose.setContent {
            MaterialTheme {
                Column(Modifier.statusBarsPadding().padding(24.dp)) {
                    ModelDownloadControls(
                        LocalLlmModel.GEMMA_4_E2B,
                        state,
                        enabled,
                        availableBytes = 8_000_000_000,
                        onRemove = { state = ModelDownloadState.Removing },
                        onDownload = {
                            starts++
                            state =
                                ModelDownloadState.Downloading(
                                    ModelTransferProgress(10_000_000, ModelTransferStage.DOWNLOADING),
                                    totalBytes = 2_588_147_712,
                                )
                        },
                        onCancel = {
                            cancels++
                            state = ModelDownloadState.Missing(0)
                        },
                    )
                }
            }
        }
        compose
            .onNodeWithTag(
                "gomode-model-download-status",
            ).assertTextContains(english(R.string.settings_model_missing))
        compose
            .onNodeWithTag(
                "gomode-model-download",
            ).assertContentDescriptionEquals(english(R.string.settings_model_download))
        compose.runOnIdle { enabled = false }
        compose.onNodeWithTag("gomode-model-download").assertIsNotEnabled()
        compose.runOnIdle { enabled = true }
        compose.onNodeWithTag("gomode-model-download").performClick()
        assertEquals(1, starts)
        compose.onNodeWithTag("gomode-model-download-progress").assertExists()
        compose
            .onNodeWithTag(
                "gomode-model-download-status",
            ).assertTextContains(english(R.string.voiceui_model_downloading, "0.4%"), substring = true)
        compose
            .onNodeWithTag(
                "gomode-model-download-cancel",
            ).assertContentDescriptionEquals(english(R.string.action_cancel_download))
        compose.runOnIdle { enabled = false }
        compose.onNodeWithTag("gomode-model-download-cancel").assertIsNotEnabled()
        compose.runOnIdle { enabled = true }
        compose.onNodeWithTag("gomode-model-download-cancel").performClick()
        assertEquals(1, cancels)
        compose
            .onNodeWithTag(
                "gomode-model-download-status",
            ).assertTextContains(english(R.string.settings_model_missing))
        compose.runOnIdle {
            state =
                ModelDownloadState.Failed(userText(R.string.voiceui_model_incomplete), 10_000_000)
        }
        compose
            .onNodeWithTag(
                "gomode-model-download",
            ).assertContentDescriptionEquals(english(R.string.settings_model_resume))
        compose
            .onNodeWithTag(
                "gomode-model-download-status",
            ).assertTextContains(english(R.string.voiceui_model_incomplete))
        compose.onNodeWithTag("gomode-model-download").performClick()
        assertEquals(2, starts)
        compose.runOnIdle { state = ModelDownloadState.Ready(2_588_147_712, true, removalError = null) }
        compose
            .onNodeWithTag(
                "gomode-model-download-status",
            ).assertTextContains(english(R.string.settings_model_installed, "2.59 GB"))
        compose
            .onNodeWithTag(
                "gomode-model-storage",
            ).assertTextContains(english(R.string.settings_model_storage, "8.00 GB"))
        compose.onNodeWithTag("gomode-model-download").assertDoesNotExist()
        compose.onNodeWithTag("gomode-model-download-cancel").assertDoesNotExist()
        compose.onNodeWithTag("gomode-model-download-progress").assertDoesNotExist()
        compose.runOnIdle { enabled = false }
        compose.onNodeWithTag("gomode-model-delete").assertIsNotEnabled()
        compose.runOnIdle { enabled = true }
        compose.onNodeWithTag("gomode-model-delete").performClick()
        compose.onNodeWithTag("gomode-model-delete-confirm").performClick()
        compose
            .onNodeWithTag(
                "gomode-model-download-status",
            ).assertTextContains(english(R.string.settings_model_removing))
        compose.onNodeWithTag("gomode-model-delete").assertDoesNotExist()
        compose.runOnIdle { state = ModelDownloadState.Missing(0) }
        compose
            .onNodeWithTag(
                "gomode-model-download-status",
            ).assertTextContains(english(R.string.settings_model_missing))
        compose.onNodeWithTag("gomode-model-download").assertExists()
        compose.runOnIdle { state = ModelDownloadState.Ready(2_588_147_712, false, removalError = null) }
        compose.onNodeWithTag("gomode-model-download-status").assertTextContains("developer-managed", substring = true)
        compose.onNodeWithTag("gomode-model-delete").assertDoesNotExist()
    }

    @Test
    fun modelsResolveBeforeShowingMeasuredDownloadProgress() {
        var model by mutableStateOf(LocalLlmModel.LFM_3_1_7B_32K)
        var state by mutableStateOf<ModelDownloadState>(ModelDownloadState.Missing(0))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.statusBarsPadding().padding(24.dp)) {
                    ModelDownloadControls(
                        model,
                        state,
                        enabled = true,
                        availableBytes = 8_000_000_000,
                        onRemove = { state = ModelDownloadState.Missing(0) },
                        onDownload = {
                            state =
                                ModelDownloadState.Downloading(
                                    ModelTransferProgress(0, ModelTransferStage.CHECKING),
                                    totalBytes = null,
                                )
                        },
                        onCancel = { state = ModelDownloadState.Missing(0) },
                    )
                }
            }
        }
        for (variant in LocalLlmModel.entries) {
            compose.runOnIdle { model = variant }
            compose.onNodeWithTag("gomode-model-download").performClick()
            compose
                .onNodeWithTag(
                    "gomode-model-download-status",
                ).assertTextContains(english(R.string.settings_model_resolving))
            compose.onNodeWithTag("gomode-model-download-progress").assertExists()
            compose.runOnIdle {
                state =
                    ModelDownloadState.Downloading(
                        ModelTransferProgress(18_000_000, ModelTransferStage.DOWNLOADING),
                        totalBytes = 1_800_000_000,
                    )
            }
            compose
                .onNodeWithTag("gomode-model-download-status")
                .assertTextContains(english(R.string.settings_model_downloading, "1.0%", "18.0 MB", "1.80 GB"))
            compose.onNodeWithTag("gomode-model-download-cancel").performClick()
            compose
                .onNodeWithTag(
                    "gomode-model-download-status",
                ).assertTextContains(english(R.string.settings_model_missing))
        }
    }

    @Test
    fun loadDiagnosticsDisclosureShowsRecordedAttempt() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir, "model-diagnostics-fixture-${UUID.randomUUID()}")
        val isolated =
            object : ContextWrapper(app) {
                override fun getNoBackupFilesDir(): File = directory
            }
        try {
            val history =
                runBlocking(Dispatchers.IO) {
                    LocalModelLoadDiagnostics(isolated).use { diagnostics ->
                        val id = diagnostics.begin(LocalLlmModel.LFM_3_1_7B_32K, "GPU")
                        diagnostics.stage(id, ModelLoadStage.CONVERSATION_CREATION)
                        diagnostics.finish(id)
                        diagnostics.history.value
                    }
                }
            compose.setContent {
                MaterialTheme {
                    Column(Modifier.statusBarsPadding().padding(24.dp)) {
                        ModelLoadDiagnosticsControls(history)
                    }
                }
            }
            compose.onNodeWithTag("gomode-model-diagnostics-details").assertDoesNotExist()
            compose.onNodeWithTag("gomode-model-diagnostics").performClick()
            compose
                .onNodeWithTag("gomode-model-diagnostics-details")
                .assertTextContains("LFM3 1.7B · 32K · 32768 tokens · GPU", substring = true)
                .assertTextContains("Peak sampled RSS:", substring = true)
            compose.onNodeWithTag("gomode-model-diagnostics").performClick()
            compose.onNodeWithTag("gomode-model-diagnostics-details").assertDoesNotExist()
        } finally {
            directory.deleteRecursively()
        }
    }
}
