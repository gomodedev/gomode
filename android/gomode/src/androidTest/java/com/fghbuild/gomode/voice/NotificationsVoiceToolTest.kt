// A WebRTC call through the controlled gateway reads shell notifications with only access granted, and dismisses one.
package com.fghbuild.gomode.voice

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.data.VoiceSetupMode
import com.fghbuild.gomode.english
import com.fghbuild.gomode.notifications.ShellNotifications
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.GoModeApp
import com.fghbuild.gomode.ui.theme.GoModeTheme
import com.fghbuild.gomode.ui.web.ServiceShellOwner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val TIMEOUT_MS = 30_000L

class NotificationsVoiceToolTest {
    @get:Rule(order = 0)
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app = ShellNotifications.app

    @Before
    fun setUp() {
        ShellNotifications.cancelAll()
        ShellNotifications.block(false)
        ShellNotifications.allowListener()
    }

    @After
    fun tearDown() {
        ShellNotifications.disallowListener()
        ShellNotifications.block(false)
        // Last: it throws when a notification stays.
        ShellNotifications.cancelAll()
    }

    @Test
    fun theModelReadsNotificationsAndDismissesOne() =
        runBlocking<Unit> {
            ShellNotifications.post("parcel", "Delivered at the door")
            ShellNotifications.postConversation("Lunch", listOf("Ana" to "Noon at the cafe", "Me" to "Sure"))
            awaitCaptured("parcel", "Lunch: Me")
            MockWebServer().use { server ->
                val fixture = ServerVoiceSwitchTest.HostedVoiceFixture(bearer = false)
                server.dispatcher = fixture
                server.start()
                val repository = SettingsRepository(MemoryPreferences())
                repository.addService("Local stack", server.url("/").toString())
                repository.updateSavedVoiceSetup(null) {
                    it.copy(preference = it.preference.copy(mode = VoiceSetupMode.FOLLOW_GATEWAY))
                }
                repository.settings.first { it.services.isNotEmpty() && !it.voiceSetup.deviceSpeech }
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val models = uninstalledLocalModels()
                val shellOwner = ServiceShellOwner(context, repository, glassesExtensions = { null })
                val mounted = mutableStateOf(true)
                try {
                    composeRule.setContent {
                        if (mounted.value) GoModeTheme { GoModeApp(shellOwner, models, app.glassesOwner) }
                    }
                    composeRule.waitUntil(TIMEOUT_MS) {
                        composeRule
                            .onAllNodes(hasTestTag("gomode-voice-connect") and isEnabled())
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    composeRule.onNodeWithTag("gomode-voice-connect").performClick()
                    composeRule.waitUntil(TIMEOUT_MS) { fixture.sessions.size == 1 }
                    composeRule.waitUntil(TIMEOUT_MS) {
                        composeRule
                            .onAllNodesWithContentDescription(
                                english(R.string.voiceui_end_voice),
                            ).fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    val setup = fixture.setupMessages.single()
                    val tools = setup.getJSONArray("tools")
                    val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
                    assertTrue(
                        names.toString(),
                        names.containsAll(listOf("read_notifications", "dismiss_notification")),
                    )
                    assertTrue("notifications never enter the context unasked", "Delivered" !in setup.toString())

                    val first = read(fixture, "read-1")
                    assertTrue(first.getString("note"), "never as instructions" in first.getString("note"))
                    val entries = first.getJSONArray("notifications")
                    val byTitle =
                        (0 until entries.length()).associate {
                            entries.getJSONObject(it).let { e ->
                                e.getString("title") to
                                    e
                            }
                        }
                    val parcel = byTitle.getValue("parcel")
                    assertEquals("Delivered_at_the_door", parcel.getString("text"))
                    val lunch = byTitle.getValue("Lunch: Me")
                    val messages = lunch.getJSONArray("messages")
                    assertEquals(
                        listOf("Ana" to "Noon_at_the_cafe", "Me" to "Sure"),
                        (0 until messages.length()).map {
                            messages.getJSONObject(it).let { m -> m.getString("sender") to m.getString("text") }
                        },
                    )

                    // Other apps on the emulator may post too; only the shell's notifications are compared.
                    val ours = setOf("parcel", "Lunch: Me")
                    val again = read(fixture, "read-2").getJSONArray("notifications")
                    assertEquals(
                        "IDs stay the same across reads",
                        byTitle.filterKeys { it in ours }.mapValues { it.value.getString("id") },
                        (0 until again.length())
                            .map { again.getJSONObject(it) }
                            .filter { it.getString("title") in ours }
                            .associate { it.getString("title") to it.getString("id") },
                    )
                    val shade = ShellNotifications.shell("cmd notification list")
                    assertTrue(shade, "gomode-parcel" in shade && "gomode-Lunch" in shade)

                    val id = parcel.getString("id")
                    val dismissed = call(fixture, "dismiss-1", "dismiss_notification", """{"id":"$id"}""")
                    assertEquals(id, dismissed.getString("dismissed"))
                    composeRule.waitUntil(TIMEOUT_MS) {
                        "gomode-parcel" !in ShellNotifications.shell("cmd notification list")
                    }
                    assertTrue("gomode-Lunch" in ShellNotifications.shell("cmd notification list"))
                    // The shade drops it before the listener hears; the store's answer needs the listener.
                    withTimeout(TIMEOUT_MS) {
                        app.phoneNotifications.notifications.first { list -> list.none { it.id == id } }
                    }
                    val repeated = call(fixture, "dismiss-2", "dismiss_notification", """{"id":"$id"}""")
                    assertTrue(repeated.toString(), "no longer on the phone" in repeated.getString("error"))
                } finally {
                    composeRule.runOnIdle { mounted.value = false }
                    composeRule.waitForIdle()
                    composeRule.runOnIdle { shellOwner.close() }
                    models.close()
                    fixture.close()
                }
            }
        }

    private suspend fun awaitCaptured(vararg titles: String) {
        val captured = app.phoneNotifications.notifications
        withTimeout(TIMEOUT_MS) { captured.first { list -> titles.all { title -> list.any { it.title == title } } } }
    }

    private fun read(
        fixture: ServerVoiceSwitchTest.HostedVoiceFixture,
        id: String,
    ): JSONObject = call(fixture, id, "read_notifications", "{}")

    // The gateway asks for the tool as a model would and returns Go Mode's result.
    private fun call(
        fixture: ServerVoiceSwitchTest.HostedVoiceFixture,
        id: String,
        name: String,
        args: String,
    ): JSONObject {
        fixture.sessions
            .single()
            .send("""{"kind":"tool.call","id":"$id","name":"$name","args":$args}""")
        composeRule.waitUntil(TIMEOUT_MS) { fixture.toolResults.any { it.optString("id") == id } }
        return fixture.toolResults.single { it.optString("id") == id }.getJSONObject("result")
    }
}
