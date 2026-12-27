// Connection feedback that native settings show on one saved service.
package com.fghbuild.gomode.ui.settings

import com.fghbuild.gomode.service.ServiceFailure

/**
 * The [failure]'s cause replaces the [readiness] on the status line. A [localNetworkHint] shows on its own line
 * under it; see ServiceShellOwner.localNetworkSuspects.
 */
internal data class ServiceStatus(
    val readiness: String? = null,
    val failure: ServiceFailure? = null,
    val localNetworkHint: Boolean = false,
    val retryLabel: String? = null,
    val needsAttention: Boolean = false,
)
