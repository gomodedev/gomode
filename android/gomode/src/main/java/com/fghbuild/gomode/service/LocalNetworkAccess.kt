// Tracks whether Android lets the app reach the local network: ACCESS_LOCAL_NETWORK on API 37 and later.
//
// The grant changes in Android's settings while the app runs, so the shell refreshes it on each resume and
// after its request; see LocalNetworkPermission.kt.
package com.fghbuild.gomode.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

// A resolver that stalls is itself a sign of the block, so the answer does not wait on it longer.
private const val RESOLVE_TIMEOUT_MS = 2_000L

// InetAddress lookups ignore interruption, so one that outlives its caller finishes here.
private val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    /**
     * Whether missing access may block a connection to [url]: false once access is granted, else whether its
     * host may be on the local network. Call it only after a failure, so a connection that works resolves
     * nothing.
     */
    suspend fun mayBlock(url: String): Boolean {
        refresh()
        if (granted.value) return false
        val host = runCatching { URI(url).host }.getOrNull() ?: return true
        return mayBeLocalNetworkHost(host)
    }

    private fun currentlyGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
}

/**
 * Whether [host] may be on the local network: a name under ".local", or one that resolves to a local network
 * address. A host that does not resolve within RESOLVE_TIMEOUT_MS counts, since the block may be the cause.
 */
internal suspend fun mayBeLocalNetworkHost(host: String): Boolean {
    if (host.trimEnd('.').endsWith(".local", ignoreCase = true)) return true
    // getAllByName parses an address literal without a lookup. The deadline runs on Dispatchers.IO, so it is
    // wall-clock time whatever clock the caller's dispatcher keeps.
    val addresses =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                // getAllByName ignores interruption, so it runs apart from the deadline that abandons it.
                resolverScope.async { runCatching { InetAddress.getAllByName(host) }.getOrNull() }.await()
            }
        } ?: return true
    return addresses.any { it.isLocalNetworkAddress() }
}

/**
 * IPv4 private ranges and link-local addresses, and IPv6 link-local and unique local fc00::/7 addresses.
 * Neither loopback nor the shared address space 100.64.0.0/10, which Tailscale uses, counts.
 */
internal fun InetAddress.isLocalNetworkAddress(): Boolean =
    isSiteLocalAddress ||
        isLinkLocalAddress ||
        (this is Inet6Address && address[0].toInt() and 0xfe == 0xfc)
