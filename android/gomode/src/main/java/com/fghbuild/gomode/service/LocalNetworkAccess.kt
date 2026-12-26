// Tracks whether Android lets the app reach the local network: ACCESS_LOCAL_NETWORK on API 37 and later.
//
// The grant changes in Android's settings while the app runs, so the shell refreshes it on each resume and
// after its request; see LocalNetworkPermission.kt.
package com.fghbuild.gomode.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Any thread may call it. */
internal class LocalNetworkAccess(
    private val context: Context,
) {
    private val mutableGranted = MutableStateFlow(currentlyGranted())

    /** Whether the app may reach the local network; always true below API 37. [refresh] updates it. */
    val granted: StateFlow<Boolean> = mutableGranted.asStateFlow()

    /** Rereads the grant. */
    fun refresh() {
        mutableGranted.value = currentlyGranted()
    }

    private fun currentlyGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
}
