// Tests the notification setting: access state on resume, Android's grant pages, and the app blocklist.
package com.fghbuild.gomode.ui.settings

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.LoadTolerantComposeRule
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.english
import com.fghbuild.gomode.notifications.NotificationCaptureService
import com.fghbuild.gomode.notifications.statusBarNotification
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NotificationsSettingTest {
    @get:Rule
    val composeRule = LoadTolerantComposeRule()

    private val activity get() = composeRule.activity
    private val component get() = ComponentName(activity, NotificationCaptureService::class.java)

    @Test
    fun withoutAccessItOpensGoModesGrantPageAndAppInfo() {
        render(SettingsState(loadState = SettingsLoadState.Ready)) { _, _ -> }
        // Only Android's page changes access, so a tap leaves the switch off.
        composeRule.onNodeWithTag("gomode-notifications-access").performClick().assertIsOff()
        val grant = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, grant.action)
        assertEquals(
            component.flattenToString(),
            grant.getStringExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME),
        )
        composeRule.onNodeWithTag("gomode-notifications-app-info").performClick()
        val appInfo = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appInfo.action)
        assertEquals("package:${activity.packageName}", appInfo.dataString)
    }

    @Test
    fun accessGrantedInAndroidSettingsShowsOnReturn() {
        render(SettingsState(loadState = SettingsLoadState.Ready)) { _, _ -> }
        val manager = activity.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationListenerAccessGranted(component, true)
        // Returning from Android settings pauses and resumes the screen.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.onNodeWithTag("gomode-notifications-access").assertIsOn()
        composeRule
            .onNodeWithTag("gomode-notifications-status")
            .assertTextEquals(english(R.string.settings_notifications_logged))
    }

    @Test
    fun theDialogBlocksAndUnblocksApps() {
        installLaunchable("com.example.chat", "Chat")
        installLaunchable("com.example.mail", "Mail")
        var settings by mutableStateOf(SettingsState(loadState = SettingsLoadState.Ready))
        val changes = mutableListOf<Pair<String, Boolean>>()
        composeRule.setContent {
            Column {
                NotificationsSetting(settings) { app, blocked ->
                    changes += app to blocked
                    val apps = settings.notificationBlockedApps
                    settings = settings.copy(notificationBlockedApps = if (blocked) apps + app else apps - app)
                }
            }
        }
        val summary = composeRule.onNodeWithTag("gomode-notification-apps-summary", useUnmergedTree = true)
        summary.assertTextEquals(english(R.string.settings_notifications_all_apps))
        // The risk of an app the user does not block shows where the user blocks it.
        composeRule
            .onNodeWithTag("gomode-notification-apps-trust")
            .assertTextContains("steer the assistant", substring = true)
        openDialog("com.example.mail")
        composeRule
            .onNodeWithTag("gomode-notification-app-com.example.mail")
            .assertIsOn()
            .performClick()
            .assertIsOff()
            .assertTextContains(english(R.string.settings_notifications_blocked))
        composeRule.onNodeWithTag("gomode-notification-apps-search").performTextInput("cha")
        composeRule.onNodeWithTag("gomode-notification-app-com.example.chat").performClick()
        composeRule.onNodeWithTag("gomode-notification-apps-done").performClick()
        summary.assertTextEquals(english(R.string.settings_notifications_all_except, "Chat, Mail"))

        openDialog("com.example.mail")
        composeRule
            .onNodeWithTag("gomode-notification-app-com.example.mail")
            .performClick()
            .assertIsOn()
        composeRule.onNodeWithTag("gomode-notification-apps-done").performClick()
        summary.assertTextEquals(english(R.string.settings_notifications_all_except, "Chat"))
        assertEquals(
            listOf("com.example.mail" to true, "com.example.chat" to true, "com.example.mail" to false),
            changes,
        )
    }

    @Test
    fun theDialogOffersAnAppThatIsNotLaunchableWhileItsNotificationIsCaptured() {
        val store = (activity.application as GoModeApplication).phoneNotifications
        store.connect(emptySet(), emptyList(), {}) { it }
        store.post(
            statusBarNotification("com.example.service", 1, 0) {
                setContentTitle("Sync")
                setContentText("Done")
            },
        ) { it }
        render(SettingsState(loadState = SettingsLoadState.Ready)) { _, _ -> }
        openDialog("com.example.service")
        composeRule.onNodeWithTag("gomode-notification-app-com.example.service").assertIsOn()
    }

    private fun openDialog(waitFor: String) {
        composeRule.onNodeWithTag("gomode-notification-apps").performClick()
        composeRule.waitUntil {
            composeRule.onAllNodesWithTag("gomode-notification-app-$waitFor").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun installLaunchable(
        packageName: String,
        label: String,
    ) {
        val app =
            ApplicationInfo().apply {
                this.packageName = packageName
                nonLocalizedLabel = label
            }
        val packages = shadowOf(activity.packageManager)
        packages.installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                applicationInfo = app
            },
        )
        val main = ComponentName(packageName, "$packageName.Main")
        packages.addActivityIfNotPresent(main)
        packages.addIntentFilterForActivity(
            main,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
    }

    private fun render(
        settings: SettingsState,
        onBlock: (String, Boolean) -> Unit,
    ) {
        composeRule.setContent { Column { NotificationsSetting(settings, onBlock) } }
    }
}
