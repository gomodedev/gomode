// Grants notification access through the shell and checks capture follows the app selection and the grant.
//
// The instrumentation APK runs in Go Mode's process and uid, so Android refuses notifications it posts under
// its own package; the shell's `cmd notification post` stands in for another app, as com.android.shell.
package com.fghbuild.gomode.notifications

import android.content.ComponentName
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsLoadState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class NotificationCaptureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as GoModeApplication
    private val listenerComponent = ComponentName(app, NotificationCaptureService::class.java)
    private val listener = listenerComponent.flattenToString()
    private val store = app.phoneNotifications

    @Before
    fun setUp() {
        cancelShellNotifications()
        shell("cmd notification disallow_listener $listener")
        select(false)
    }

    @After
    fun tearDown() {
        shell("cmd notification disallow_listener $listener")
        cancelShellNotifications()
        select(false)
    }

    @Test
    fun capturesASelectedAppOnlyWhileSelectedAndWhileAccessLasts() {
        // With nothing selected, the granted listener asks Android to unbind it, so the process can end.
        shell("cmd notification allow_listener $listener")
        awaitBinding(Binding.UNBOUND)

        select(true)
        awaitBinding(Binding.LIVE)
        post("first", "Hello")
        awaitTitles("first")

        // Selecting again after the listener saw an empty selection binds it again.
        select(false)
        awaitTitles()
        select(true)
        post("again", "Reselected")
        awaitTitles("again", "first")

        // Selections that arrive while an unbind may be in flight. The selection flow can conflate the two
        // writes, so this checks only that capture resumes without the listener crashing or staying unbound.
        select(false)
        select(true)
        post("race", "Quick")
        awaitTitles("race", "again", "first")

        select(false)
        awaitTitles()
        awaitBinding(Binding.UNBOUND)
        post("second", "Unselected")
        // Nothing signals a notification the store ignored; give the listener time to deliver it.
        runBlocking { delay(SETTLE_MS) }
        assertEquals(emptyList<String>(), titles())

        // Selecting the app again binds the listener, which picks up the shade, newest first.
        select(true)
        awaitTitles("second", "race", "again", "first")
        cancelShellNotifications()
        awaitTitles()

        // Android keeps an unbound listener snoozed through a revoked grant; selecting an app without access
        // must still clear that, or granting access again would not bind it.
        select(false)
        awaitTitles()
        awaitBinding(Binding.UNBOUND)
        shell("cmd notification disallow_listener $listener")
        select(true)
        shell("cmd notification allow_listener $listener")
        post("granted", "Again")
        awaitTitles("granted")

        post("third", "Before revoking")
        awaitTitles("third", "granted")
        shell("cmd notification disallow_listener $listener")
        awaitTitles()
        post("fourth", "After revoking")
        runBlocking { delay(SETTLE_MS) }
        assertEquals(emptyList<String>(), titles())
    }

    private enum class Binding { LIVE, UNBOUND }

    private fun titles() = store.notifications.value.map { it.title }

    private fun awaitTitles(vararg expected: String) {
        val reached =
            runBlocking {
                withTimeoutOrNull(TIMEOUT_MS) {
                    store.notifications.first { list -> list.map { it.title } == expected.toList() }
                }
            }
        if (reached == null) {
            throw AssertionError("Captured ${titles()} with the listener ${binding()}; expected ${expected.toList()}")
        }
    }

    // A listener that asked to unbind is listed as snoozed, by its short name, until something requests a rebind.
    private fun awaitBinding(expected: Binding) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var last: Binding? = null
        while (System.currentTimeMillis() < deadline) {
            last = binding()
            if (last == expected) return
            Thread.sleep(POLL_MS)
        }
        throw AssertionError("Listener binding stayed $last; expected $expected")
    }

    private fun binding(): Binding? {
        val names = listOf(listenerComponent.toString(), listenerComponent.flattenToShortString())
        var section: Binding? = null
        for (line in shell("dumpsys notification").lines()) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("Live notification listeners") -> section = Binding.LIVE
                trimmed.startsWith("Snoozed notification listeners") -> section = Binding.UNBOUND
                line.isNotBlank() && line.length - line.trimStart().length <= 4 -> section = null
                section != null && names.any { it in line } -> return section
            }
        }
        return null
    }

    private fun select(selected: Boolean) =
        runBlocking {
            app.settingsRepository.settings.first { it.loadState == SettingsLoadState.Ready }
            selectNotificationApp(app, app.settingsRepository, SHELL, selected)
        }

    // executeShellCommand splits on spaces without quoting, so tags and texts are single words.
    private fun post(
        title: String,
        text: String,
    ) = shell("cmd notification post -t $title gomode-$title ${text.replace(' ', '_')}")

    // INotificationManager's first transaction is cancelAllNotifications(pkg, userId); the shell may cancel its own.
    // Android cancels asynchronously, so wait until the list holds none of this test's tags.
    private fun cancelShellNotifications() {
        shell("service call notification 1 s16 $SHELL i32 0")
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var left = shellNotifications()
        while (left.isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
            left = shellNotifications()
        }
        assertEquals("Shell notifications left after cancelling", emptyList<String>(), left)
    }

    private fun shellNotifications() = shell("cmd notification list").lines().filter { "|gomode-" in it }

    // Reading the output to its end waits for the command to finish.
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
            it.readBytes().decodeToString()
        }

    private companion object {
        const val SHELL = "com.android.shell"
        const val TIMEOUT_MS = 10_000L
        const val SETTLE_MS = 1_000L
        const val POLL_MS = 100L
    }
}
