// Verifies foreground leases: release ownership, single promotion per run, retitles, and refusals.
package com.fghbuild.gomode.voice

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.os.Looper
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class VoiceForegroundLeaseTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun idleCloudControllerDisposalCannotStopDialForegroundOwnership() =
        runTest {
            // Settings publish in the test's background scope, in the test's time.
            val repository =
                SettingsRepository(
                    MemoryPreferences().apply { beforeWrite = { error("Idle controller must not write settings") } },
                    backgroundScope,
                )
            runCurrent()
            val idle =
                VoiceSession(
                    context,
                    repository,
                    conversation =
                        VoiceConversation(
                            repository,
                            ServiceSettingsClient(),
                            ServiceCatalog(
                                CoroutineScope(SupervisorJob() + Dispatchers.Main),
                                uses = MutableStateFlow(1),
                                glassesExtensions = { null },
                            ),
                            PhoneNotifications(),
                        ) { emptyMap() },
                    languageTag = "en-US",
                    issues = VoiceIssues(),
                )
            val dial = VoiceForegroundLease(context)
            dial.start(VoiceCaller("Dial server", "")) { error("Dial refused") }
            val service = Robolectric.buildService(VoiceService::class.java).create().get()
            service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
            idle.close()
            assertNull("Idle shell disposal stopped another call", shadowOf(context).nextStoppedService)
            dial.stop()
            assertEquals(VoiceService::class.java.name, shadowOf(context).nextStoppedService.component?.className)
        }

    @Test
    fun supersededLeaseCannotStopReplacementCall() {
        val old = VoiceForegroundLease(context)
        val replacement = VoiceForegroundLease(context)
        old.start(VoiceCaller("First server", "")) { error("First refused") }
        replacement.start(VoiceCaller("Replacement server", "")) { error("Replacement refused") }
        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        assertNull("A pending start was requested again", shadowOf(context).nextStartedService)
        assertEquals("Replacement server", caller(shadowOf(service).lastForegroundNotification))
        assertFalse(shadowOf(service).isStoppedBySelf)
        old.stop()
        assertNull(shadowOf(context).nextStoppedService)
        replacement.stop()
        assertEquals(VoiceService::class.java.name, shadowOf(context).nextStoppedService.component?.className)
    }

    @Test
    fun hangupBeforeStartDeliveryPromotesBeforeStopping() {
        val call = VoiceForegroundLease(context)
        call.start(VoiceCaller("Go Mode", "")) { error("Call refused") }
        call.start(VoiceCaller("Dial server", "")) { error("Call refused") }
        call.stop()
        assertNull(shadowOf(context).nextStoppedService)

        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        assertEquals("Dial server", caller(shadowOf(service).lastForegroundNotification))
        assertTrue(shadowOf(service).isStoppedBySelf)

        // The stopping instance is not retitled: the next call asks Android for a new one.
        call.start(VoiceCaller("Next server", "")) { error("Call refused") }
        val next = Robolectric.buildService(VoiceService::class.java).create().get()
        next.onStartCommand(checkNotNull(shadowOf(context).nextStartedService), 0, 1)
        assertEquals("Next server", caller(shadowOf(next).lastForegroundNotification))
        call.stop()
    }

    @Test
    fun reconnectBeforeStartDeliveryKeepsTheServiceRunning() {
        val call = VoiceForegroundLease(context)
        call.start(VoiceCaller("First server", "")) { error("Call refused") }
        call.stop()
        call.start(VoiceCaller("Replacement server", "")) { error("Call refused") }
        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        assertNull("A pending start was requested again", shadowOf(context).nextStartedService)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertNull(shadowOf(context).nextStoppedService)

        call.stop()
        assertEquals(VoiceService::class.java.name, shadowOf(context).nextStoppedService.component?.className)
    }

    // A second startForeground would make Android re-evaluate microphone access, which a sleeping locked
    // screen refuses; a retitle only posts the running service's notification again.
    @Test
    fun retitlingARunningServiceRequestsNoPromotion() {
        val call = VoiceForegroundLease(context)
        call.start(VoiceCaller("Go Mode", "")) { error("Call refused") }
        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        val promotion = shadowOf(service).lastForegroundNotification

        call.start(VoiceCaller("Dial server", "")) { error("Call refused") }
        assertNull("A retitle requested another promotion", shadowOf(context).nextStartedService)
        assertSame(promotion, shadowOf(service).lastForegroundNotification)
        val posted = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.single()
        assertEquals("Dial server", caller(posted))
        call.stop()
    }

    @Test
    fun refusedPromotionStopsTheServiceAndTellsTheLatestLease() {
        val old = VoiceForegroundLease(context)
        val call = VoiceForegroundLease(context)
        var refusals = 0
        old.start(VoiceCaller("First server", "")) { error("A superseded lease heard the refusal") }
        call.start(VoiceCaller("Dial server", "")) { refusals++ }
        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        shadowOf(service).setThrowInStartForeground(SecurityException("Starting FGS with type microphone"))
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, refusals)
        assertTrue(shadowOf(service).isStoppedBySelf)

        // The next start asks Android again, and a stop of the refused lease releases nothing.
        call.stop()
        assertNull(shadowOf(context).nextStoppedService)
        call.start(VoiceCaller("Dial server", "")) { refusals++ }
        val retry = Robolectric.buildService(VoiceService::class.java).create().get()
        retry.onStartCommand(checkNotNull(shadowOf(context).nextStartedService), 0, 1)
        assertEquals("Dial server", caller(shadowOf(retry).lastForegroundNotification))
        call.stop()
        assertEquals(1, refusals)
    }
}

// The caller that the voice notification's CallStyle names.
private fun caller(notification: Notification): String? =
    notification.extras
        .getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)
        ?.name
        ?.toString()
