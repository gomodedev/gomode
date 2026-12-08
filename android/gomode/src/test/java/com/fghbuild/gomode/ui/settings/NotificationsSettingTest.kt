// Tests the notification setting: access state on resume, Android's grant pages, and the app picker.
package com.fghbuild.gomode.ui.settings

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.notifications.NotificationCaptureService
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NotificationsSettingTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val activity get() = composeRule.activity
    private val component get() = ComponentName(activity, NotificationCaptureService::class.java)

    @Test
    fun withoutAccessItOpensGoModesGrantPageAndAppInfo() {
        render(SettingsState(loadState = SettingsLoadState.Ready)) { _, _ -> }
        composeRule.onNodeWithTag("gomode-notifications-status").assertTextEquals("Notification access is off.")
        composeRule.onNodeWithTag("gomode-notifications-access").performClick()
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
        composeRule
            .onNodeWithTag("gomode-notifications-status")
            .assertTextEquals(
                "Go Mode reads notifications from the apps you select. Voice reads them to you when you ask; " +
                    "a voice gateway keeps what it reads in its activity log for 90 days.",
            )
    }

    @Test
    fun thePickerListsLaunchableAppsAndSelectsThem() {
        installLaunchable("com.example.chat", "Chat")
        installLaunchable("com.example.mail", "Mail")
        var settings by mutableStateOf(SettingsState(loadState = SettingsLoadState.Ready))
        val selections = mutableListOf<Pair<String, Boolean>>()
        composeRule.setContent {
            Column {
                NotificationsSetting(settings) { app, selected ->
                    selections += app to selected
                    settings =
                        settings.copy(
                            notificationApps =
                                if (selected) settings.notificationApps + app else settings.notificationApps - app,
                        )
                }
            }
        }
        composeRule
            .onNodeWithTag(
                "gomode-notification-apps-summary",
                useUnmergedTree = true,
            ).assertTextEquals("None selected")
        // The risk of selecting an app shows where the user selects it.
        composeRule
            .onNodeWithTag("gomode-notification-apps-trust")
            .assertTextContains("steer the voice assistant", substring = true)
        composeRule.onNodeWithTag("gomode-notification-apps").performClick()
        composeRule.waitUntil {
            composeRule.onAllNodesWithTag("gomode-notification-app-com.example.mail").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("gomode-notification-app-com.example.mail").assertIsOff().performClick()
        composeRule.onNodeWithTag("gomode-notification-app-com.example.mail").assertIsOn()
        composeRule.onNodeWithTag("gomode-notification-apps-search").performTextInput("cha")
        composeRule.onNodeWithTag("gomode-notification-app-com.example.chat").performClick()
        composeRule.onNodeWithTag("gomode-notification-apps-done").performClick()
        assertEquals(listOf("com.example.mail" to true, "com.example.chat" to true), selections)
        composeRule
            .onNodeWithTag(
                "gomode-notification-apps-summary",
                useUnmergedTree = true,
            ).assertTextEquals("Chat, Mail")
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
        onSelect: (String, Boolean) -> Unit,
    ) {
        composeRule.setContent { Column { NotificationsSetting(settings, onSelect) } }
    }
}
