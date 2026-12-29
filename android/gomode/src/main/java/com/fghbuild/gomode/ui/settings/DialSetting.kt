// Offers explicit system call-redirection selection and reports its current prerequisites.
package com.fghbuild.gomode.ui.settings

import android.Manifest
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsState
import com.fghbuild.gomode.ui.openAppDetails
import com.fghbuild.gomode.voice.DialRedirectionService
import kotlinx.coroutines.delay

@Composable
internal fun DialSetting(
    settings: SettingsState,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val role = remember(context) { context.getSystemService(RoleManager::class.java) }
    val component = remember(context) { ComponentName(context, DialRedirectionService::class.java) }
    val owner = (context.applicationContext as GoModeApplication).voiceCallOwner

    fun componentEnabled() =
        context.packageManager.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun microphoneGranted() =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    var selected by remember { mutableStateOf(role.isRoleHeld(RoleManager.ROLE_CALL_REDIRECTION)) }
    var optedIn by remember { mutableStateOf(componentEnabled()) }
    var microphone by remember { mutableStateOf(microphoneGranted()) }
    var microphoneRefused by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    fun setOptIn(value: Boolean) {
        if (!value) owner.cancel()
        context.packageManager.setComponentEnabledSetting(
            component,
            if (value) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            },
            PackageManager.DONT_KILL_APP,
        )
        optedIn = componentEnabled()
    }
    val chooseRole =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            selected = role.isRoleHeld(RoleManager.ROLE_CALL_REDIRECTION)
            if (!selected) {
                setOptIn(false)
                error = R.string.settings_dial_not_selected
            }
        }

    fun turnOn() {
        // The component must qualify before Android presents the role chooser.
        setOptIn(true)
        selected = role.isRoleHeld(RoleManager.ROLE_CALL_REDIRECTION)
        if (selected) return
        try {
            chooseRole.launch(role.createRequestRoleIntent(RoleManager.ROLE_CALL_REDIRECTION))
        } catch (_: ActivityNotFoundException) {
            setOptIn(false)
            error = R.string.settings_dial_no_chooser
        }
    }
    val requestMicrophone =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            microphone = microphoneGranted()
            microphoneRefused = !microphone
            if (microphone) turnOn()
        }
    LaunchedEffect(lifecycle, context) {
        // Role-holder change listeners require privileged access. Refresh only while visible,
        // including after returning from Android Settings or its role/permission dialogs.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                selected = role.isRoleHeld(RoleManager.ROLE_CALL_REDIRECTION)
                optedIn = componentEnabled()
                microphone = microphoneGranted()
                // Without the microphone the switch reads off, so stop intercepting dials that could not start voice.
                if (!microphone && optedIn) setOptIn(false)
                if (!selected || !optedIn) owner.cancel()
                delay(500)
            }
        }
    }
    val available = role.isRoleAvailable(RoleManager.ROLE_CALL_REDIRECTION)
    val saved = settings.loadState == SettingsLoadState.Ready && settings.services.isNotEmpty()
    val on = optedIn && selected && microphone
    SwitchRow(
        stringResource(R.string.settings_dial_title),
        checked = on,
        // Turning it off needs no saved service, which may be deleted while it is on.
        enabled = enabled && (on || (available && saved)),
        tag = "gomode-dial-switch",
        heading = true,
    ) { value ->
        error = null
        when {
            !value -> setOptIn(false)
            microphoneGranted() -> turnOn()
            else -> requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val obstacle =
        when {
            !available -> R.string.settings_dial_unavailable
            !saved -> R.string.settings_dial_add_service
            optedIn && !selected -> R.string.settings_dial_lost
            else -> null
        }
    obstacle?.let { Text(stringResource(it), modifier = Modifier.testTag("gomode-dial-status")) }
    if (microphoneRefused && !microphone) {
        TextButton(
            enabled = enabled,
            onClick = {
                // Without a rationale to show, Android may answer a request without prompting.
                if (activity != null &&
                    ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
                ) {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    context.openAppDetails()
                }
            },
        ) { Text(stringResource(R.string.settings_dial_allow_microphone)) }
    }
    error?.let { Text(stringResource(it), modifier = Modifier.testTag("gomode-dial-error")) }
}
