// Tests that saving an app selection asks Android to bind the notification listener on every selection.
package com.fghbuild.gomode.notifications

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.testing.MemoryPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowNotificationListenerService

@RunWith(RobolectricTestRunner::class)
class SelectNotificationAppTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val repository = SettingsRepository(MemoryPreferences())

    @Before
    fun setUp() {
        ShadowNotificationListenerService.reset()
    }

    @Test
    fun withoutAccessASelectionStillClearsAnUnbindRequest() =
        runBlocking {
            selectNotificationApp(context, repository, CHAT, selected = true)
            assertEquals(setOf(CHAT), savedApps())
            assertEquals(1, ShadowNotificationListenerService.getRebindRequestCount())
        }

    @Test
    fun everySelectionRequestsBindingSoADeselectAndSelectDoesNotLeaveItUnbound() =
        runBlocking {
            selectNotificationApp(context, repository, CHAT, selected = true)
            selectNotificationApp(context, repository, CHAT, selected = false)
            assertEquals(1, ShadowNotificationListenerService.getRebindRequestCount())
            selectNotificationApp(context, repository, CHAT, selected = true)
            selectNotificationApp(context, repository, MAIL, selected = true)
            assertEquals(3, ShadowNotificationListenerService.getRebindRequestCount())
            assertEquals(setOf(CHAT, MAIL), savedApps())
        }

    private suspend fun savedApps() =
        repository.settings
            .first { it.loadState == SettingsLoadState.Ready && it.notificationApps.isNotEmpty() }
            .notificationApps

    private companion object {
        const val CHAT = "com.example.chat"
        const val MAIL = "com.example.mail"
    }
}
