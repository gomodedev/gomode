// Posts and cancels notifications as com.android.shell, and grants Go Mode's notification listener, for emulator tests.
//
// The instrumentation APK runs in Go Mode's process and uid, so Android refuses notifications it posts under
// its own package; the shell's `cmd notification post` stands in for another app.
package com.fghbuild.gomode.notifications

import android.content.ComponentName
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsLoadState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals

internal object ShellNotifications {
    const val PACKAGE = "com.android.shell"
    private const val TIMEOUT_MS = 10_000L
    private const val POLL_MS = 100L
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val app get() = instrumentation.targetContext.applicationContext as GoModeApplication
    val listenerComponent get() = ComponentName(app, NotificationCaptureService::class.java)
    private val listener get() = listenerComponent.flattenToString()

    fun allowListener() = shell("cmd notification allow_listener $listener")

    fun disallowListener() = shell("cmd notification disallow_listener $listener")

    /** Selects or deselects the shell's notifications for capture, as the app picker does. */
    fun select(selected: Boolean) =
        runBlocking {
            app.settingsRepository.settings.first { it.loadState == SettingsLoadState.Ready }
            selectNotificationApp(app, app.settingsRepository, PACKAGE, selected)
        }

    // executeShellCommand splits on spaces without quoting, so tags and texts are single words.
    fun post(
        title: String,
        text: String,
    ) = shell("cmd notification post -t $title gomode-$title ${text.replace(' ', '_')}")

    /** Posts a messaging-style conversation whose [messages] are sender to text, oldest first. */
    fun postConversation(
        title: String,
        messages: List<Pair<String, String>>,
    ) = shell(
        "cmd notification post -S messaging --conversation $title " +
            messages.joinToString(" ") { (sender, text) -> "--message $sender:${text.replace(' ', '_')}" } +
            " gomode-$title ${messages.last().second.replace(' ', '_')}",
    )

    // INotificationManager's first transaction is cancelAllNotifications(pkg, userId); the shell may cancel its own.
    // Android cancels asynchronously, so wait until the list holds none of these tests' tags.
    fun cancelAll() {
        shell("service call notification 1 s16 $PACKAGE i32 0")
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var left = posted()
        while (left.isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
            left = posted()
        }
        assertEquals("Shell notifications left after cancelling", emptyList<String>(), left)
    }

    private fun posted() = shell("cmd notification list").lines().filter { "|gomode-" in it }

    // Reading the output to its end waits for the command to finish.
    fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
            it.readBytes().decodeToString()
        }
}
