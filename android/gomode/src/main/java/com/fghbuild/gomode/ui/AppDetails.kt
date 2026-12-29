// Opens Android's settings page for Go Mode, where the user changes permissions that Android no longer prompts for.
package com.fghbuild.gomode.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.net.toUri

/** Opens Android's App info page for Go Mode. It cannot open above keyguard. */
internal fun Context.openAppDetails() {
    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
}
