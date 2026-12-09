// Verifies disposing idle or superseded controllers cannot release another native surface's foreground call.
package com.fghbuild.gomode.voice

import android.app.Application
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.notifications.PhoneNotifications
import com.fghbuild.gomode.service.ServiceCatalog
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.testing.MemoryPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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
                                glassesExtensions = { null },
                            ),
                            PhoneNotifications("com.fghbuild.gomode"),
                        ) { emptyMap() },
                    languageTag = "en-US",
                    issues = VoiceIssues(),
                )
            val dial = VoiceForegroundLease(context)
            dial.start("Dial server")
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
        old.start("First server")
        replacement.start("Replacement server")
        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 2)
        assertFalse(shadowOf(service).isStoppedBySelf)
        old.stop()
        assertNull(shadowOf(context).nextStoppedService)
        replacement.stop()
        assertEquals(VoiceService::class.java.name, shadowOf(context).nextStoppedService.component?.className)
    }

    @Test
    fun hangupBeforeStartDeliveryPromotesBeforeStopping() {
        val call = VoiceForegroundLease(context)
        call.start("Go Mode")
        call.start("Dial server")
        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        val initialNotification = shadowOf(service).lastForegroundNotification

        call.stop()
        assertNull(shadowOf(context).nextStoppedService)

        service.onStartCommand(shadowOf(context).nextStartedService, 0, 2)
        assertNotNull(shadowOf(service).lastForegroundNotification)
        assertNotSame(initialNotification, shadowOf(service).lastForegroundNotification)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun reconnectBeforeStartDeliveryKeepsTheServiceRunning() {
        val call = VoiceForegroundLease(context)
        call.start("First server")
        call.stop()
        call.start("Replacement server")
        val service = Robolectric.buildService(VoiceService::class.java).create().get()
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 1)
        service.onStartCommand(shadowOf(context).nextStartedService, 0, 2)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertNull(shadowOf(context).nextStoppedService)

        call.stop()
        assertEquals(VoiceService::class.java.name, shadowOf(context).nextStoppedService.component?.className)
    }
}
