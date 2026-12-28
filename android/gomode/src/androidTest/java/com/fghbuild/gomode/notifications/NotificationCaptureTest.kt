// Grants notification access through the shell and checks capture follows the app blocklist and the grant.
package com.fghbuild.gomode.notifications

import com.fghbuild.gomode.notifications.ShellNotifications.PACKAGE
import com.fghbuild.gomode.notifications.ShellNotifications.allowListener
import com.fghbuild.gomode.notifications.ShellNotifications.block
import com.fghbuild.gomode.notifications.ShellNotifications.cancelAll
import com.fghbuild.gomode.notifications.ShellNotifications.disallowListener
import com.fghbuild.gomode.notifications.ShellNotifications.post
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
        block(false)
    }

    @After
    fun tearDown() {
        disallowListener()
        block(false)
        // Last: it throws when a notification stays.
        cancelAll()
    }

    @Test
    fun capturesEveryAppButBlockedOnesWhileAccessLasts() {
        // Access alone captures the shell, which nobody blocked.
        allowListener()
        awaitBinding(Binding.LIVE)
        post("first", "Hello")
        awaitTitles("first")

        // Blocking drops what the store holds and what the app posts next; the listener stays bound.
        block(true)
        awaitTitles()
        post("second", "Blocked")
        // Nothing signals a notification the store ignored; give the listener time to deliver it.
        runBlocking { delay(SETTLE_MS) }
        assertEquals(emptyList<String>(), titles())
        awaitBinding(Binding.LIVE)

        // Unblocking picks up the shade, newest first.
        block(false)
        awaitTitles("second", "first")

        // A revoked grant empties the store and stops capture; granting it again binds the listener, which
        // picks up the shade.
        disallowListener()
        awaitTitles()
        post("third", "After revoking")
        runBlocking { delay(SETTLE_MS) }
        assertEquals(emptyList<String>(), titles())
        allowListener()
        awaitTitles("third", "second", "first")
    }

    private enum class Binding { LIVE, UNBOUND }

    // Other apps on the emulator may post too; only the shell's notifications count.
    private fun titles(list: List<PhoneNotification> = store.notifications.value) =
        list.filter { it.packageName == PACKAGE }.map { it.title }

    private fun awaitTitles(vararg expected: String) {
        val reached =
            runBlocking {
                withTimeoutOrNull(TIMEOUT_MS) {
                    store.notifications.first { titles(it) == expected.toList() }
                }
            }
        if (reached == null) {
            throw AssertionError("Captured ${titles()} with the listener ${binding()}; expected ${expected.toList()}")
        }
    }

    // Only a listener that asked to unbind is listed as snoozed, by its short name; Go Mode never asks, so
    // UNBOUND names a regression that brings requestUnbind back.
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
