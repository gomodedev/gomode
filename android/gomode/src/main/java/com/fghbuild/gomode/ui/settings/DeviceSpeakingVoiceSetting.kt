// Local speaking-voice dropdown: the engine default first, then installed voices of the voice language.
//
// Mirrors the web's browser speaking-voice picker in web/src/VoiceSettings.tsx: "Local default"
// leaves the choice to the TextToSpeech engine; other items list the installed voices whose
// language matches the voice language, in any region. A saved voice that is no longer installed,
// or that no longer matches the language, shows as "Local default", which AndroidDeviceSpeech
// uses; the saved name stays until a pick replaces it.
package com.fghbuild.gomode.ui.settings

import android.speech.tts.Voice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.fghbuild.gomode.R
import com.fghbuild.gomode.voice.VoiceIssueKey
import com.fghbuild.gomode.voice.deviceVoiceMatchesLanguage
import com.fghbuild.gomode.voice.installedDeviceVoices

@Composable
internal fun DeviceSpeakingVoiceSetting(
    voiceName: String,
    languageTag: String,
    enabled: Boolean,
    save: suspend (voiceName: String) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    // Null until the engine lists its voices.
    val installed by produceState<List<Voice>?>(null, context) { value = installedDeviceVoices(context) }
    val voices = installed?.filter { deviceVoiceMatchesLanguage(it, languageTag) }
    // Until the engine lists its voices, the saved name stands for itself.
    val effective = if (voices == null) voiceName else voices.firstOrNull { it.name == voiceName }?.name.orEmpty()
    val saver = rememberPickerSave(R.string.failed_save_speaking_voice, VoiceIssueKey.SAVE_DEVICE_SPEAKING_VOICE)
    val localDefault = stringResource(R.string.settings_local_default)
    SettingsPicker(
        label = stringResource(R.string.settings_speaking_voice),
        value =
            when {
                effective.isEmpty() -> localDefault
                voices == null -> voiceName
                else -> voices.first { it.name == effective }.let(::voiceLabel)
            },
        enabled = enabled && voices != null && !saver.saving,
        tag = "gomode-device-speaking-voice",
        menuTag = "gomode-device-speaking-voices",
        error = saver.error,
        errorTag = "gomode-device-speaking-voice-error",
        items =
            listOf(
                SettingsPickerItem(
                    localDefault,
                    selected = effective.isEmpty(),
                    tag = "gomode-device-speaking-voice-default",
                ) {
                    saver.launch { save("") }
                },
            ) +
                voices.orEmpty().map { voice ->
                    SettingsPickerItem(
                        voiceLabel(voice),
                        selected = voice.name == effective,
                        tag = "gomode-device-speaking-voice-${voice.name}",
                    ) { saver.launch { save(voice.name) } }
                },
    )
}

private fun voiceLabel(voice: Voice): String = "${voice.name} (${voice.locale.toLanguageTag()})"
