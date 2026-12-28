// Asks once for local network access on Android 17 and later, as soon as a service is saved.
//
// Measured on a Pixel 11 Pro with Android 17, 2026-12-26: Android gates a connection by the interface it leaves
// through, not by its destination. A host on the Wi-Fi subnet was blocked through Wi-Fi and reachable with no grant
// once a VPN route carried that subnet, and an app holding BLUETOOTH_CONNECT got the grant from a dialog that closed
// with no input. Asking everyone once is simpler than predicting which destination needs it. The request shows only
// while the shell is resumed, unlocked, and no car call starts or runs, so it never shows above keyguard. A refusal
// raises nothing by itself: a failure that happens while access is missing, that mayBeLocalNetworkBlock classifies as
// one a grant may fix, and whose host resolves to a local network address (LocalNetworkAccess.mayBlock) carries a
// hint, and ServiceShellOwner retries what failed once access is granted. Only a failure resolves the host. A LAN
// address that a VPN routes still gets the hint, which then names a cause that does not apply.
package com.fghbuild.gomode.ui

import android.Manifest
import android.annotation.SuppressLint
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.ErrorCause
import com.fghbuild.gomode.ui.web.ServiceShellState
import com.fghbuild.gomode.ui.web.WebShellLoadState

/**
 * Asks while [canAsk] and [hasService], unless the user refused before: Android's rationale flag holds after
 * a first refusal, and a second one makes Android refuse with no dialog. Below API 37 access is granted.
 */
@Composable
internal fun RequestLocalNetworkAccess(
    hasService: Boolean,
    canAsk: Boolean,
) {
    val activity = LocalActivity.current
    val access = (LocalContext.current.applicationContext as GoModeApplication).localNetworkAccess
    val granted by access.granted.collectAsStateWithLifecycle()
    var asked by rememberSaveable { mutableStateOf(false) }
    // The resume that follows Android's dialog refreshes the grant.
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    // Android's settings can grant or revoke it while the shell is stopped.
    LifecycleResumeEffect(access) {
        access.refresh()
        onPauseOrDispose {}
    }
    LaunchedEffect(granted, hasService, canAsk, asked) {
        // granted is true below API 37, where the inlined name is unknown, so neither a granted shell nor an
        // older release reads the rationale flag or asks.
        @SuppressLint("InlinedApi")
        val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
        if (!granted &&
            hasService &&
            canAsk &&
            !asked &&
            activity != null &&
            !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        ) {
            asked = true
            launcher.launch(permission)
        }
    }
}

/**
 * Whether a grant of local network access may fix this page load failure: a WebView network error, as
 * WebShellLoadState.Failed.networkFailure classifies it for ServiceShellOwner's grant recovery, or a page
 * that reconnects. Certificate errors, renderer loss, account changes, and other WebView errors are not.
 */
internal fun WebShellLoadState.mayBeLocalNetworkBlock(): Boolean =
    this == WebShellLoadState.Reconnecting || (this as? WebShellLoadState.Failed)?.networkFailure == true

/**
 * The local network hint on its own line, which opens Android's settings for the app through
 * [onOpenAppSettings], with its action words underlined. Null leaves plain text, as above keyguard, where those
 * settings cannot open.
 */
@Composable
internal fun LocalNetworkHint(
    onOpenAppSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val action = stringResource(R.string.local_network_hint_action)
    val hint = stringResource(R.string.local_network_hint, action)
    val text =
        buildAnnotatedString {
            val start = hint.indexOf(action)
            append(hint)
            // The underline marks the action words; the whole line takes the one click.
            if (onOpenAppSettings != null && start >= 0) {
                addStyle(SpanStyle(textDecoration = TextDecoration.Underline), start, start + action.length)
            }
        }
    // The whole line takes the touch, so the link keeps a native target when it wraps or the text is short.
    val target =
        if (onOpenAppSettings == null) {
            Modifier
        } else {
            // TODO: Pass role = Role.Button, or expose the action words as a LinkAnnotation, so that TalkBack
            // announces the line as an action and not as plain text.
            Modifier.heightIn(min = 48.dp).clickable(onClickLabel = action, onClick = onOpenAppSettings)
        }
    Box(modifier.then(target), contentAlignment = Alignment.CenterStart) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
    }
}

/**
 * Whether a grant of local network access may fix this voice settings failure: a fetch that got no response, which
 * ErrorCause.UNREACHABLE classifies. An HTTP status, a response that does not parse, a certificate problem, an
 * incompatible service, or an invalid URL is not.
 */
internal fun ServiceBootstrapState?.mayBeLocalNetworkBlock(): Boolean =
    (this as? ServiceBootstrapState.Unvalidated)?.failure?.cause == ErrorCause.UNREACHABLE

/** Whether a grant may fix the failure a service shows: its page load's when that failed, else its voice settings'. */
internal fun ServiceShellState.mayBeLocalNetworkBlock(): Boolean =
    if (load is WebShellLoadState.Failed) load.mayBeLocalNetworkBlock() else bootstrap.mayBeLocalNetworkBlock()
