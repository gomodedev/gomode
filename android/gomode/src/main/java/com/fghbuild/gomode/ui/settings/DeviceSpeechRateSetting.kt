// Device speaking-speed dropdown with the web's speed steps and persistence errors.
package com.fghbuild.gomode.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.DEVICE_SPEECH_RATES
import com.fghbuild.gomode.voice.VoiceIssueKey

internal fun deviceSpeechRateLabel(rate: Float): String = "${rate.toString().removeSuffix(".0")}×"

@Composable
internal fun DeviceSpeechRateSetting(
    rate: Float,
    enabled: Boolean,
    save: suspend (rate: Float) -> Unit,
) {
    val saver = rememberPickerSave(R.string.failed_save_speaking_speed, VoiceIssueKey.SAVE_DEVICE_SPEECH_RATE)
    SettingsPicker(
        label = stringResource(R.string.settings_speaking_speed),
        value = deviceSpeechRateLabel(rate),
        enabled = enabled && !saver.saving,
        tag = "gomode-device-speech-rate",
        menuTag = "gomode-device-speech-rates",
        error = saver.error,
        errorTag = "gomode-device-speech-rate-error",
        items =
            DEVICE_SPEECH_RATES.map { choice ->
                SettingsPickerItem(
                    deviceSpeechRateLabel(choice),
                    selected = choice == rate,
                    tag = "gomode-device-speech-rate-$choice",
                ) { saver.launch { save(choice) } }
            },
    )
}
