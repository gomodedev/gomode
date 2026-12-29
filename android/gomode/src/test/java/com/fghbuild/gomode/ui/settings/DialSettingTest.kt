// Tests dial-to-start prerequisites, role selection, and role loss without Android's dialogs.
package com.fghbuild.gomode.ui.settings

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.fghbuild.gomode.LoadTolerantComposeRule
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.english
import com.fghbuild.gomode.voice.DialRedirectionService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowRoleManager

@RunWith(RobolectricTestRunner::class)
class DialSettingTest {
    @get:Rule
    val composeRule = LoadTolerantComposeRule()

    private val activity get() = composeRule.activity
    private val component get() = ComponentName(activity, DialRedirectionService::class.java)

    @Before
    fun setUp() {
        shadowOf(activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        // An empty holder makes the role available but held by no app, as Robolectric's addAvailableRole did.
        ShadowRoleManager.addRoleHolder(RoleManager.ROLE_CALL_REDIRECTION, "", Process.myUserHandle())
    }

    @Test
    fun refusingTheRoleChooserTurnsDialingOffAndExplainsWhy() {
        render(SettingsState(services = listOf(ServiceInstance("saved")), loadState = SettingsLoadState.Ready))
        dialSwitch().performClick()
        // The component must qualify before Android lists Go Mode in its role chooser.
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, componentState())
        val chooser = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("Role chooser was not requested", chooser)
        shadowOf(activity).receiveResult(chooser.intent, Activity.RESULT_CANCELED, null)
        composeRule
            .onNodeWithTag("gomode-dial-error")
            .assertIsDisplayed()
            .assertTextEquals(english(R.string.settings_dial_not_selected))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, componentState())
        dialSwitch().assertIsOff()
    }

    @Test
    fun enablingWaitsForASavedServer() {
        render(SettingsState(loadState = SettingsLoadState.Ready))
        composeRule.onNodeWithTag("gomode-dial-status").assertTextEquals(english(R.string.settings_dial_add_service))
        dialSwitch().assertIsNotEnabled()
    }

    @Test
    fun refusedMicrophoneKeepsDialingOffAndOffersToAllowIt() {
        shadowOf(activity.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        render(savedServer)
        composeRule.onNodeWithText(english(R.string.settings_dial_allow_microphone)).assertDoesNotExist()
        dialSwitch().performClick()
        answerMicrophoneRequest(PackageManager.PERMISSION_DENIED)
        dialSwitch().assertIsOff()
        assertNotEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, componentState())
        // Android prompts again after a first refusal.
        shadowOf(activity.packageManager)
            .setShouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO, true)
        composeRule.onNodeWithText(english(R.string.settings_dial_allow_microphone)).performClick()
        answerMicrophoneRequest(PackageManager.PERMISSION_DENIED)
        // After the second it no longer does, so only its settings can grant it.
        shadowOf(activity.packageManager)
            .setShouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO, false)
        composeRule.onNodeWithText(english(R.string.settings_dial_allow_microphone)).performClick()
        assertEquals(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            shadowOf(activity).nextStartedActivity.action,
        )
    }

    @Test
    fun grantedMicrophoneContinuesToTheRoleChooser() {
        shadowOf(activity.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        render(savedServer)
        dialSwitch().performClick()
        answerMicrophoneRequest(PackageManager.PERMISSION_GRANTED)
        composeRule.onNodeWithText(english(R.string.settings_dial_allow_microphone)).assertDoesNotExist()
        assertNotNull("Role chooser was not requested", shadowOf(activity).nextStartedActivityForResult)
    }

    private fun answerMicrophoneRequest(result: Int) {
        composeRule.waitForIdle()
        val request = requireNotNull(shadowOf(activity).lastRequestedPermission) { "Microphone was not requested" }
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), request.requestedPermissions.toList())
        // The user's answer in Android's dialog updates the permission before the result arrives.
        if (result == PackageManager.PERMISSION_GRANTED) {
            shadowOf(activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        }
        @Suppress("DEPRECATION") // Android delivers the answer here; the Activity Result registry reads it.
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(result))
    }

    @Test
    fun selectingTheRoleTurnsDialingOnAndDisablingTurnsItOff() {
        render(savedServer)
        dialSwitch().performClick()
        val chooser = shadowOf(activity).nextStartedActivityForResult
        assertNotNull("Role chooser was not requested", chooser)
        ShadowRoleManager.addRoleHolder(RoleManager.ROLE_CALL_REDIRECTION, activity.packageName, Process.myUserHandle())
        shadowOf(activity).receiveResult(chooser.intent, Activity.RESULT_OK, null)
        dialSwitch().assertIsOn()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, componentState())
        dialSwitch().performClick()
        dialSwitch().assertIsOff()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, componentState())
        // The role survives opting out, so enabling again needs no chooser.
        dialSwitch().performClick()
        dialSwitch().assertIsOn()
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun optedInWithoutTheRoleOffersReselection() {
        // Another app took the role after Go Mode opted in.
        activity.packageManager.setComponentEnabledSetting(
            component,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        render(savedServer)
        status(english(R.string.settings_dial_lost))
        dialSwitch().assertIsOff().performClick()
        assertNotNull("Role chooser was not requested", shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun revokingTheMicrophoneTurnsDialingOff() {
        ShadowRoleManager.addRoleHolder(RoleManager.ROLE_CALL_REDIRECTION, activity.packageName, Process.myUserHandle())
        activity.packageManager.setComponentEnabledSetting(
            component,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        shadowOf(activity.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        render(savedServer)
        dialSwitch().assertIsOff()
        // Telecom then stops handing dials to Go Mode, which could not answer them.
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, componentState())
    }

    private val savedServer =
        SettingsState(services = listOf(ServiceInstance("saved")), loadState = SettingsLoadState.Ready)

    private fun dialSwitch() = composeRule.onNodeWithTag("gomode-dial-switch")

    private fun status(text: String) {
        composeRule.onNodeWithTag("gomode-dial-status").assertTextEquals(text)
    }

    private fun render(settings: SettingsState) {
        // The settings screen's Column lays out the setting's siblings.
        composeRule.setContent { Column { DialSetting(settings, enabled = true) } }
    }

    private fun componentState() = activity.packageManager.getComponentEnabledSetting(component)
}
