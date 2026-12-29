// Explains selected speech-language readiness and offers explicit installation and settings actions.
package com.fghbuild.gomode.voice

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.text
import com.fghbuild.gomode.ui.LabeledIconButton

@Composable
fun SpeechLanguageRecovery(
    state: SpeechLanguageState,
    languageTag: String,
    active: Boolean,
    onDownload: () -> Unit,
    onCheck: () -> Unit,
    onSettings: () -> Unit,
) {
    if (active && state !is SpeechLanguageState.Unverified) return
    val message =
        when (state) {
            SpeechLanguageState.Idle, SpeechLanguageState.Ready -> {
                return
            }

            SpeechLanguageState.Checking -> {
                stringResource(R.string.voiceui_speech_language_checking, languageTag)
            }

            SpeechLanguageState.Missing -> {
                stringResource(R.string.voiceui_speech_language_missing, languageTag)
            }

            SpeechLanguageState.Pending -> {
                stringResource(R.string.voiceui_speech_language_pending, languageTag)
            }

            is SpeechLanguageState.Downloading -> {
                state.percent?.let { stringResource(R.string.voiceui_speech_language_downloading, languageTag, it) }
                    ?: stringResource(R.string.voiceui_speech_language_requesting, languageTag)
            }

            SpeechLanguageState.Unsupported -> {
                stringResource(R.string.voiceui_speech_language_unsupported, languageTag)
            }

            is SpeechLanguageState.Unverified -> {
                val next =
                    if (active) {
                        R.string.voiceui_speech_language_unverified_active
                    } else {
                        R.string.voiceui_speech_language_unverified_idle
                    }
                "${state.message.text()} ${stringResource(next)}"
            }

            is SpeechLanguageState.Failed -> {
                state.message.text()
            }
        }
    val busy = state == SpeechLanguageState.Checking || state is SpeechLanguageState.Downloading
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("gomode-speech-language-recovery")) {
        Text(message, style = MaterialTheme.typography.bodyMedium)
        if (!active) {
            FlowRow {
                if (!busy) {
                    if (state != SpeechLanguageState.Unsupported && state != SpeechLanguageState.Pending) {
                        LabeledIconButton(
                            R.drawable.ic_download,
                            stringResource(R.string.voiceui_speech_language_download),
                            "gomode-speech-language-download",
                            onDownload,
                        )
                    }
                    LabeledIconButton(
                        R.drawable.ic_refresh,
                        stringResource(R.string.voiceui_speech_language_check),
                        "gomode-speech-language-check",
                        onCheck,
                    )
                }
                LabeledIconButton(
                    R.drawable.ic_settings,
                    stringResource(R.string.voiceui_voice_settings),
                    "gomode-speech-language-settings",
                    onSettings,
                )
            }
        }
    }
}
