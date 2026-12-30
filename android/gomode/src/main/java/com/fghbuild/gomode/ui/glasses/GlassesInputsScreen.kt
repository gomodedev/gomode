// Compose screen for trying glasses input: the latest gestures, mirrored on the glasses, a recording, and the sensors.
package com.fghbuild.gomode.ui.glasses

import android.content.res.Resources
import android.media.MediaPlayer
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeDeviceError
import com.fghbuild.gomode.glasses.GLASSES_RECORDING_SECONDS
import com.fghbuild.gomode.glasses.GlassesGesture
import com.fghbuild.gomode.glasses.GlassesInput
import com.fghbuild.gomode.glasses.GlassesOwner
import com.fghbuild.gomode.glasses.GlassesSensor
import com.fghbuild.gomode.glasses.GlassesSensors
import com.fghbuild.gomode.glasses.recordGlassesMicrophone
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GlassesInputsScreen(
    owner: GlassesOwner,
    onNavigateBack: () -> Unit,
) {
    // Started, not composed: a screen left in the background must not keep gestures from their actions.
    LifecycleStartEffect(owner) {
        val inspection = owner.inspectInputs()
        onStopOrDispose { inspection.close() }
    }
    BackHandler(onBack = onNavigateBack)
    val inputs by owner.inputs.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.glasses_input_events)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_back),
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            InputList(owner, inputs, Modifier.weight(1f))
            SensorPanel(owner)
        }
    }
}

// The microphone recorder and the latest inputs, newest first, one line each.
@Composable
private fun InputList(
    owner: GlassesOwner,
    inputs: List<GlassesInput>,
    modifier: Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
                .testTag("gomode-glasses-inputs"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.glasses_inputs_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        MicrophoneRecorder(owner)
        if (inputs.isEmpty()) {
            Text(stringResource(R.string.glasses_inputs_empty), style = MaterialTheme.typography.bodyMedium)
        }
        inputs.forEach { InputRow(it) }
    }
}

// The latest reading of each sensor the connected glasses report, then their batteries. The sensors are
// collected only while this screen is started, so those that cost power, such as the accelerometer's
// stream, stop with it. Hidden while the glasses report neither.
// TODO: Cover sensor and battery readings in the Input Events instrumentation tests.
@Composable
private fun SensorPanel(owner: GlassesOwner) {
    val sensing by owner.sensing.collectAsStateWithLifecycle()
    val batteries =
        owner.state
            .collectAsStateWithLifecycle()
            .value.batteries
    // Keyed by connection, so a new one starts without the last one's readings.
    val sensors = sensing?.let { glasses -> key(glasses) { glasses.sensors.collectAsStateWithLifecycle(null).value } }
    if (sensors == null && batteries.isEmpty()) return
    HorizontalDivider()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("gomode-glasses-sensors"),
    ) {
        val resources = LocalResources.current
        sensors?.report?.forEach { SensorRow(stringResource(it.label), sensors.reading(it, resources) ?: NO_READING) }
        batteries.forEach { battery ->
            SensorRow(stringResource(battery.part.title), battery.level(resources))
        }
    }
}

// One line: the sensor's name, then its reading.
@Composable
private fun SensorRow(
    label: String,
    reading: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.testTag("gomode-glasses-sensor"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = reading,
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
    }
}

// The reading of [sensor] as the panel shows it, in the language of [resources]; null before its first.
private fun GlassesSensors.reading(
    sensor: GlassesSensor,
    resources: Resources,
): String? =
    when (sensor) {
        GlassesSensor.WORN -> {
            worn?.let { resources.getString(if (it) R.string.glasses_sensor_yes else R.string.glasses_sensor_no) }
        }

        GlassesSensor.HEAD -> {
            headUp?.let { resources.getString(if (it) R.string.glasses_sensor_up else R.string.glasses_sensor_down) }
        }

        GlassesSensor.ACCELEROMETER -> {
            acceleration?.let { resources.getString(R.string.glasses_sensor_acceleration, it.x, it.y, it.z) }
        }

        // Approximate: the unit is the firmware's, roughly a tenth of a lux.
        GlassesSensor.LIGHT -> {
            lux?.let { resources.getString(R.string.glasses_sensor_lux, it) }
        }

        GlassesSensor.HEADING -> {
            heading?.let { resources.getString(R.string.glasses_sensor_heading_degrees, it) }
        }
    }

// Records the glasses' microphone to a file that adb can pull; the log names its path. Play, shown once
// this screen has recorded audio, plays the latest recording; a playback failure has its own line.
@Composable
private fun MicrophoneRecorder(owner: GlassesOwner) {
    val microphone by owner.microphone.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember(context) { File(context.getExternalFilesDir(null) ?: context.filesDir, RECORDING_FILE) }
    var recording by remember { mutableStateOf(false) }
    var recorded by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val resources = LocalResources.current
    val recordingText = stringResource(R.string.glasses_recording)
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var playbackFailure by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { player?.release() } }
    val stop = {
        player?.release()
        player = null
    }
    Column(
        modifier = Modifier.padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val glasses = microphone ?: return@OutlinedButton
                    stop()
                    recording = true
                    recorded = false
                    playbackFailure = null
                    status = recordingText
                    scope.launch {
                        status =
                            try {
                                val seconds = recordGlassesMicrophone(glasses.microphone, file)
                                Log.i(TAG, "Saved %.1f s of the glasses microphone to %s".format(seconds, file))
                                recorded = seconds > 0.0
                                if (recorded) {
                                    resources.getString(R.string.glasses_recording_saved, seconds)
                                } else {
                                    resources.getString(R.string.glasses_recording_no_audio)
                                }
                            } catch (e: IOException) {
                                Log.w(TAG, "Glasses recording failed", e)
                                UserText
                                    .Failure(
                                        R.string.glasses_failed_record,
                                        e.describeDeviceError(),
                                    ).resolve(resources)
                            } finally {
                                recording = false
                            }
                    }
                },
                enabled = microphone != null && !recording,
                modifier = Modifier.testTag("gomode-glasses-record"),
            ) {
                Icon(painterResource(R.drawable.ic_mic), contentDescription = null, modifier = Modifier.size(18.dp))
                Text(
                    stringResource(R.string.glasses_record, GLASSES_RECORDING_SECONDS),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            if (recorded) {
                val playing = player != null
                IconButton(
                    onClick = {
                        if (playing) {
                            stop()
                        } else {
                            playbackFailure = null
                            player =
                                play(file, resources) { failure ->
                                    player = null
                                    playbackFailure = failure
                                }
                        }
                    },
                    modifier = Modifier.testTag("gomode-glasses-play"),
                ) {
                    Icon(
                        painterResource(if (playing) R.drawable.ic_stop else R.drawable.ic_play_arrow),
                        contentDescription =
                            stringResource(
                                if (playing) R.string.glasses_stop_playback else R.string.glasses_play_recording,
                            ),
                    )
                }
            }
        }
        val noMicrophone = stringResource(R.string.glasses_recording_no_microphone)
        val shown = status ?: noMicrophone.takeIf { microphone == null }
        shown?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("gomode-glasses-record-status"),
            )
        }
        playbackFailure?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("gomode-glasses-playback-status"),
            )
        }
    }
}

// Starts playing [file] and returns its player, which releases itself at the end; null when it cannot
// start. [onEnd] runs once playback ends, with the failure in the language of [resources] or null after
// the last sample.
private fun play(
    file: File,
    resources: Resources,
    onEnd: (failure: String?) -> Unit,
): MediaPlayer? {
    val player = MediaPlayer()
    player.setOnPreparedListener { it.start() }
    player.setOnCompletionListener {
        it.release()
        onEnd(null)
    }
    player.setOnErrorListener { it, what, extra ->
        Log.w(TAG, "Glasses recording playback failed: what $what, extra $extra")
        it.release()
        onEnd(resources.getString(R.string.glasses_failed_play))
        true
    }
    return try {
        player.setDataSource(file.path)
        player.prepareAsync()
        player
    } catch (e: IOException) {
        Log.w(TAG, "Glasses recording playback failed", e)
        player.release()
        onEnd(UserText.Failure(R.string.glasses_failed_play, e.describeDeviceError()).resolve(resources))
        null
    }
}

// One line: the gesture's icon and name, then its time.
@Composable
private fun InputRow(input: GlassesInput) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp).testTag("gomode-glasses-input"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(input.event.gesture.icon()), contentDescription = null)
        Text(
            text = input.event.label(LocalResources.current),
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = inputTime(input.atMillis),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@DrawableRes
private fun GlassesGesture.icon(): Int =
    when (this) {
        GlassesGesture.TAP -> R.drawable.ic_touch_app
        GlassesGesture.DOUBLE_TAP -> R.drawable.ic_ads_click
        GlassesGesture.HOLD -> R.drawable.ic_pan_tool
        GlassesGesture.RELEASE -> R.drawable.ic_do_not_touch
        GlassesGesture.TAP_THEN_HOLD -> R.drawable.ic_gesture
        GlassesGesture.SCROLL_UP -> R.drawable.ic_swipe_up
        GlassesGesture.SCROLL_DOWN -> R.drawable.ic_swipe_down
        GlassesGesture.HEAD_UP -> R.drawable.ic_north
        GlassesGesture.HEAD_DOWN -> R.drawable.ic_south
        GlassesGesture.HEAD_NOD -> R.drawable.ic_check
        GlassesGesture.HEAD_SHAKE -> R.drawable.ic_close
        GlassesGesture.RING_TOUCH -> R.drawable.ic_adjust
        GlassesGesture.WAKE_WORD -> R.drawable.ic_mic
        GlassesGesture.PAGE_SHOWN -> R.drawable.ic_visibility
        GlassesGesture.PAGE_HIDDEN -> R.drawable.ic_visibility_off
        GlassesGesture.PAGE_CLOSED -> R.drawable.ic_logout
        GlassesGesture.OTHER -> R.drawable.ic_question_mark
    }

private const val TAG = "GoModeGlasses"

// One file, replaced by each recording, so `adb pull` always finds the latest at the same path.
private const val RECORDING_FILE = "glasses-microphone.wav"

private const val NO_READING = "—"

// To the nearest 10 ms: one gesture sends several events within a few hundred milliseconds, and
// a BLE connection interval of 7.5 ms makes finer digits noise.
private val InputTime = DateTimeFormatter.ofPattern("HH:mm:ss.SS").withZone(ZoneId.systemDefault())

private fun inputTime(atMillis: Long): String = InputTime.format(Instant.ofEpochMilli((atMillis + 5) / 10 * 10))
