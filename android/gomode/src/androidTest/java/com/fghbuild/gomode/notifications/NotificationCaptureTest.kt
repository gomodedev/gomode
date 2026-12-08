// Grants notification access through the shell and checks capture follows the app selection and the grant.
package com.fghbuild.gomode.notifications

import com.fghbuild.gomode.notifications.ShellNotifications.allowListener
import com.fghbuild.gomode.notifications.ShellNotifications.cancelAll
import com.fghbuild.gomode.notifications.ShellNotifications.disallowListener
import com.fghbuild.gomode.notifications.ShellNotifications.post
import com.fghbuild.gomode.notifications.ShellNotifications.select
import com.fghbuild.gomode.notifications.ShellNotifications.shell
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class NotificationCaptureTest {
    private val listenerComponent = ShellNotifications.listenerComponent
    private val store = ShellNotifications.app.phoneNotifications

    @Before
    fun setUp() {
        cancelAll()
        disallowListener()
        select(false)
    }

    @After
    fun tearDown() {
        disallowListener()
        cancelAll()
        select(false)
    }

    @Test
    fun capturesASelectedAppOnlyWhileSelectedAndWhileAccessLasts() {
        // With nothing selected, the granted listener asks Android to unbind it, so the process can end.
        allowListener()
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
        cancelAll()
        awaitTitles()

        // Android keeps an unbound listener snoozed through a revoked grant; selecting an app without access
        // must still clear that, or granting access again would not bind it.
        select(false)
        awaitTitles()
        awaitBinding(Binding.UNBOUND)
        disallowListener()
        select(true)
        allowListener()
        post("granted", "Again")
        awaitTitles("granted")

        post("third", "Before revoking")
        awaitTitles("third", "granted")
        disallowListener()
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

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val SETTLE_MS = 1_000L
        const val POLL_MS = 100L
    }
}
