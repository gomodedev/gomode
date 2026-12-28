// Makes the app Android's call redirection app for one test, which dials to Go Mode require.
package com.fghbuild.gomode.voice

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.uiautomator.UiDevice
import com.fghbuild.gomode.RestoreRule

internal fun RestoreRule.holdCallRedirectionRole(
    context: Context,
    device: UiDevice,
) {
    val component = ComponentName(context, DialRedirectionService::class.java)
    val originalEnabled = context.packageManager.getComponentEnabledSetting(component)
    val role = RoleManager.ROLE_CALL_REDIRECTION
    val previousHolders =
        device.executeShellCommand("cmd role get-role-holders $role").lines().filter(String::isNotBlank)
    undoLater { previousHolders.forEach { device.executeShellCommand("cmd role add-role-holder $role $it") } }
    undoLater {
        context.packageManager.setComponentEnabledSetting(component, originalEnabled, PackageManager.DONT_KILL_APP)
    }
    undoLater { device.executeShellCommand("cmd role remove-role-holder $role ${context.packageName}") }
    context.packageManager.setComponentEnabledSetting(
        component,
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        PackageManager.DONT_KILL_APP,
    )
    device.executeShellCommand("cmd role add-role-holder $role ${context.packageName}")
}
