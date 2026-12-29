// Drives the glasses voice gesture on a locked phone outside instrumentation, for scripts/android_e2e.py.
package com.fghbuild.gomode.glasses

import android.app.Activity
import android.app.ActivityManager
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.fghbuild.eveng2.G2Arm
import com.fghbuild.eveng2.G2InputEvent
import com.fghbuild.eveng2.G2Pair
import com.fghbuild.eveng2.G2Side
import com.fghbuild.eveng2.testing.FakeG2Firmware
import com.fghbuild.eveng2.testing.fakeG2Scanner
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import com.fghbuild.gomode.data.SpeechStage
import com.fghbuild.gomode.data.SpeechStageLocation
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.voice.GlassesVoiceOwner
import com.fghbuild.gomode.voice.VoiceAudioSource
import com.fghbuild.gomode.voice.VoiceCaller
import com.fghbuild.gomode.voice.VoiceForegroundLease
import com.fghbuild.gomode.voice.VoiceService
import com.fghbuild.halo.testing.FakeHaloTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "GoModeLockedVoice"
private const val TIMEOUT_MS = 30_000L
private const val HOST_TIMEOUT_MS = 120_000L
private const val G2_MICROPHONE_PACKET_BYTES = 205
private val PAIR =
    G2Pair(
        "7",
        G2Arm(G2Side.LEFT, "00:00:5E:00:53:18", "Even G2_7_L_005318"),
        G2Arm(G2Side.RIGHT, "00:00:5E:00:53:19", "Even G2_7_R_005319"),
    )

/**
 * Takes the microphone foreground while visible, as a voice call's screen does. Links fake Even G2 glasses
 * through the app's own glasses wiring while visible, as a user connect does, then finishes, so the scenario runs with no Activity and no instrumentation. It logs "SCENARIO <step>" under
 * [TAG] and waits for the host to create filesDir/locked-voice/<step>: "ready" once the host locked the
 * screen, "talking" once the host inspected the running call. It ends with "SCENARIO passed" or
 * "SCENARIO failed". The extra gatewayBaseUrl names the gateway fixture, which also serves the service.
 */
class LockedVoiceScenarioActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val gateway = requireNotNull(intent.getStringExtra("gatewayBaseUrl")) { "gatewayBaseUrl is missing" }
        // Asked while this Activity starts, so Android grants the microphone, as it does a voice call's screen.
        val visible = VoiceForegroundLease(this)
        visible.start(VoiceCaller("Fixture", "")) {
            Log.e(TAG, "SCENARIO failed", IllegalStateException("Android refused the visible Activity's microphone"))
        }
        val scenario = LockedVoiceScenario(application as GoModeApplication, gateway, visible)
        MainScope().launch {
            try {
                scenario.run { finish() }
                Log.i(TAG, "SCENARIO passed")
            } catch (failure: Throwable) {
                Log.e(TAG, "SCENARIO failed", failure)
            }
        }
    }
}

private class LockedVoiceScenario(
    private val app: GoModeApplication,
    private val gateway: String,
    private val visible: VoiceForegroundLease,
) {
    private val repository = app.settingsRepository
    private val firmware = FakeG2Firmware()
    private val flags = File(app.filesDir, "locked-voice")

    suspend fun run(onLinked: () -> Unit) {
        flags.deleteRecursively()
        val server = repository.addService("Fixture", gateway)
        repository.updateSavedVoiceSetup(null) {
            it.copy(preference = it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY))
        }
        repository.settings.first { it.activeServiceURL.isNotBlank() }
        val scope = MainScope()
        val glasses =
            GlassesOwner(
                scope,
                app,
                repository,
                FakeHaloTransport(app),
                fakeG2Scanner(),
                firmware.connector,
                app.voiceIssues,
            )
        val voice = app.attachGlasses(glasses)
        // The glasses speak every 50 ms while their microphone runs, as a pair does.
        scope.launch(Dispatchers.Default) {
            while (true) {
                // The microphone can stop between the check and the packet, which speak refuses.
                if (firmware.microphone) runCatching { firmware.speak(ByteArray(G2_MICROPHONE_PACKET_BYTES)) }
                delay(50)
            }
        }
        glasses.connect(GlassesDevice.EvenG2(PAIR))
        withTimeout(TIMEOUT_MS) { glasses.state.first { it.link is GlassesLink.Connected } }
        onLinked()
        withTimeout(TIMEOUT_MS) { app.activityStarted.first { !it } }
        val activityStopped = SystemClock.elapsedRealtime()
        handshake("ready")
        check(!app.activityStarted.value) { "an Activity started while the phone was locked" }
        microphoneForeground(activityStopped)

        // The emulator has no Bluetooth headset, so voice hears the glasses.
        withTimeout(TIMEOUT_MS) { app.voiceAudioInput.source.first { it is VoiceAudioSource.Stream } }

        repository.updateSavedVoiceSetup(null) {
            it.copy(preference = it.preference.withStage(SpeechStage.RECOGNITION, SpeechStageLocation.DEVICE))
        }
        repository.settings.first { it.voiceSetup.effectiveRecognition == SpeechStageLocation.DEVICE }
        gesture(app.getString(R.string.glasses_notice_open_app))
        repository.updateSavedVoiceSetup(null) {
            it.copy(preference = it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY))
        }
        repository.settings.first { it.voiceSetup.effectiveRecognition == SpeechStageLocation.GATEWAY }

        talk(voice, server)
        voice.close()
        glasses.disconnect()
        scope.cancel()
    }

    // On the locked, sleeping screen, the microphone service taken while visible keeps the foreground through a
    // retitle, and Android refuses a new one, which VoiceService reports rather than crashing; see VoiceService.kt.
    // Both wait out Android's grace after the Activity stopped at [activityStopped].
    private suspend fun microphoneForeground(activityStopped: Long) {
        val service = VoiceService::class.java.name
        check(foreground(service)) { "VoiceService did not take the foreground while the Activity showed" }
        // AOSP ActivityTaskManagerService.ACTIVITY_BG_START_GRACE_PERIOD_MS: until then, the Activity's recent stop
        // grants the microphone (ActiveServices "code:ACTIVITY_STARTER").
        delay(10_000 + 1_000 - (SystemClock.elapsedRealtime() - activityStopped))
        var refused = false
        visible.start(VoiceCaller("Fixture retitled", "")) { refused = true }
        // A refusal would arrive within one main-thread hop of the start's delivery.
        delay(1_000)
        check(!refused && foreground(service)) { "the retitle lost the microphone foreground" }
        visible.stop()
        withTimeout(TIMEOUT_MS) { while (running(service)) delay(100) }
        log("retitled while locked")

        val refusal = CompletableDeferred<Unit>()
        VoiceForegroundLease(app).start(VoiceCaller("Fixture", "")) { refusal.complete(Unit) }
        withTimeout(TIMEOUT_MS) { refusal.await() }
        withTimeout(TIMEOUT_MS) { while (running(service)) delay(100) }
        log("refused in the background")
    }

    // A gesture that [voice] refuses shows [notice] and opens no call.
    private suspend fun gesture(notice: String) {
        val setups = stats().getInt("rtcSetups")
        firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
        withTimeout(TIMEOUT_MS) { while (firmware.shownText() != notice) delay(100) }
        log("notice: $notice")
        delay(1_000)
        check(stats().getInt("rtcSetups") == setups) { "a refused gesture opened a call" }
    }

    // The gesture starts a call that sends the glasses' microphone to the gateway and reaches [server]'s
    // MCP and frontend tools; the next gesture ends it.
    private suspend fun talk(
        voice: GlassesVoiceOwner,
        server: String,
    ) {
        val before = stats()
        firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
        val session = checkNotNull(withTimeout(TIMEOUT_MS) { voice.session.first { it != null } })
        withTimeout(TIMEOUT_MS) { session.state.first { it.connected } }
        // The call's capture opens the glasses' microphone, and the gateway receives the frames that carry it.
        withTimeout(TIMEOUT_MS) { while (!firmware.microphone) delay(100) }
        val heard = stats().getInt("micFrames")
        withTimeout(TIMEOUT_MS) {
            while (stats().let { it.getInt("rtcActive") != 1 || it.getInt("micFrames") <= heard }) delay(200)
        }
        val prepared = stats()
        check(prepared.getInt("mcpToolLists") > before.getInt("mcpToolLists")) { "the call listed no MCP tools" }
        check(prepared.getInt("frontendPublished") > before.getInt("frontendPublished")) {
            "the service page published no frontend tools"
        }
        frontendTool(server)
        check(!running(VoiceService::class.java.name)) { "VoiceService runs" }
        check(!app.activityStarted.value) { "an Activity started during the call" }
        handshake("talking")
        firmware.touch(G2Side.RIGHT, G2InputEvent.DOUBLE_CLICK)
        withTimeout(TIMEOUT_MS) { voice.session.first { it == null } }
        withTimeout(TIMEOUT_MS) { while (stats().getInt("rtcActive") != 0) delay(200) }
        check(!voice.busy) { "the call did not end" }
        log("ended")
    }

    // The gateway calls a frontend tool of [server]'s page, which runs in its retained WebView.
    private suspend fun frontendTool(server: String) {
        val id = "locked-voice-frontend"
        val call =
            JSONObject()
                .put("id", id)
                .put("name", "dispatch_service_tool")
                .put(
                    "args",
                    JSONObject()
                        .put("server_id", server)
                        .put("kind", "frontend")
                        .put("tool", "fixture_state")
                        .put("arguments", JSONObject()),
                )
        request("/fixture/tool", call.toString())
        val result =
            withTimeout(TIMEOUT_MS) {
                var found: JSONObject? = null
                while (found == null) {
                    val results = stats().optJSONArray("toolResults") ?: JSONArray()
                    found =
                        (0 until results.length())
                            .map(results::getJSONObject)
                            .firstOrNull { it.getString("id") == id }
                    if (found == null) delay(200)
                }
                found.getJSONObject("result")
            }
        check(!result.has("error")) { "the frontend tool failed: $result" }
        log("frontend tool: $result")
    }

    // Logs "SCENARIO [step]" for the host, then waits for its answer: filesDir/locked-voice/[step].
    private suspend fun handshake(step: String) {
        log(step)
        val flag = File(flags, step)
        withTimeout(HOST_TIMEOUT_MS) { while (!flag.exists()) delay(200) }
    }

    private fun log(message: String) {
        Log.i(TAG, "SCENARIO $message")
    }

    private fun running(className: String) = services(className).any()

    private fun foreground(className: String) = services(className).any { it.foreground }

    @Suppress("DEPRECATION") // getRunningServices still lists the caller's own services.
    private fun services(className: String) =
        app
            .getSystemService(ActivityManager::class.java)
            .getRunningServices(Int.MAX_VALUE)
            .filter { it.uid == Process.myUid() && it.service.className == className }

    private suspend fun stats(): JSONObject = JSONObject(request("/fixture/stats"))

    // GETs [path] from the gateway fixture, or POSTs [body] to it, and returns the response.
    private suspend fun request(
        path: String,
        body: String? = null,
    ): String =
        withContext(Dispatchers.IO) {
            val connection = URL(gateway.trimEnd('/') + path).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = TIMEOUT_MS.toInt()
                connection.readTimeout = TIMEOUT_MS.toInt()
                if (body != null) {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.outputStream.use { it.write(body.toByteArray()) }
                }
                connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }
}
