// Tests that the shell asks for local network access once a service is saved, only where it may, and never
// below API 37.
package com.fghbuild.gomode.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.fghbuild.gomode.GoModeApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
class LocalNetworkPermissionTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val activity get() = composeRule.activity
    private val hasService = mutableStateOf(false)
    private val canAsk = mutableStateOf(false)

    @Test
    fun theShellAsksOnceWhenAServiceIsSavedAndItMayAsk() {
        render()
        // Neither a shell without a service, nor one above keyguard or during a voice call, asks.
        hasService.value = true
        composeRule.waitForIdle()
        assertNull(shadowOf(activity).lastRequestedPermission)
        hasService.value = false
        canAsk.value = true
        composeRule.waitForIdle()
        assertNull(shadowOf(activity).lastRequestedPermission)
        hasService.value = true
        composeRule.waitForIdle()
        val request = requireNotNull(shadowOf(activity).lastRequestedPermission) { "Access was not requested" }
        assertEquals(listOf(Manifest.permission.ACCESS_LOCAL_NETWORK), request.requestedPermissions.toList())
        @Suppress("DEPRECATION") // Android delivers the answer here; the Activity Result registry reads it.
        activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        // A refusal is not asked again in this Activity, even before Android sets its rationale flag.
        canAsk.value = false
        composeRule.waitForIdle()
        canAsk.value = true
        composeRule.waitForIdle()
        assertSame(request, shadowOf(activity).lastRequestedPermission)
    }

    // Android's rationale flag holds after a refusal in an earlier launch; before any request it does not.
    @Test
    fun aUserWhoRefusedBeforeIsNotAskedAgain() {
        shadowOf(activity.packageManager)
            .setShouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK, true)
        hasService.value = true
        canAsk.value = true
        render()
        assertNull(shadowOf(activity).lastRequestedPermission)
    }

    // The tests carry only the API 37 runtime, so Build.VERSION stands in for an older release.
    @Test
    fun belowApi37NothingIsAsked() {
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.BAKLAVA)
        try {
            hasService.value = true
            canAsk.value = true
            render()
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertTrue((activity.application as GoModeApplication).localNetworkAccess.granted.value)
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
    }

    private fun render() {
        composeRule.setContent { RequestLocalNetworkAccess(hasService.value, canAsk.value) }
        composeRule.waitForIdle()
    }
}
