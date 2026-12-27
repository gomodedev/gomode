// Connection feedback that native settings show on one saved service.
package com.fghbuild.gomode.ui.settings

import androidx.annotation.StringRes
import com.fghbuild.gomode.errors.ErrorDescription

/**
 * The [failure]'s cause replaces the [readiness] on the status line. A [localNetworkHint] shows on its own line
 * under it; see ServiceShellOwner.localNetworkSuspects.
 */
internal data class ServiceStatus(
    @param:StringRes val readiness: Int? = null,
    val failure: ErrorDescription? = null,
    val localNetworkHint: Boolean = false,
    @param:StringRes val retryLabel: Int? = null,
    val needsAttention: Boolean = false,
)
