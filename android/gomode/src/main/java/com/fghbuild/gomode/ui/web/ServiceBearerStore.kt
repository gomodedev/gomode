// Holds hosted-service auth signals in memory for native requests to the active service origin.
//
// Go Mode requires a cookie-backed identity, which the app-wide CookieManager keeps for app start and
// for a page rebuilt after a discard. A bearer only supplements it, for MCP and voice requests; a
// service that signs in with a bearer alone is not supported. The cookies are the identity: a page
// that switches accounts without changing them, such as through browser storage, must still send
// {"authChanging": true}, or native requests keep the previous account.
//
// window.gomodeAuth is exposed to the exact service origin through AndroidX WebView's message
// listener and accepts messages only from the main frame while the page stays on that origin. Every
// message also carries the captured frontendDocument and a fresh frontendRequest:
//
// - {"bearerToken": "token"} stores an in-memory bearer for MCP and voice and enables native access
//   after validation.
// - {"bearerToken": null} clears the bearer and pauses native access.
// - {"authChanging": true} pauses this participant before logout or account switching; revoking the
//   gateway sponsor ends shared voice.
// - {"authChanged": true, "nativeAccess": bool} reports a settled cookie-backed identity.
//
// Access-granting messages receive an acknowledgement; revocations receive none. An unknown result
// keeps access paused until the host validates the identity. No token is stored on disk.
//
// Discarding the page clears its bearer and page trust as a reload does. A settled cookie identity
// keeps native access: its cookies live in the app-wide CookieManager, which native requests read,
// and an account change on a same-host page still revokes it. The first document of the page rebuilt
// after the discard keeps that access while it signs in, since it reads the same cookies: its
// {"authChanged":true,"nativeAccess":true} confirms the identity without changing authEpoch, and any
// other auth message, an untrusted navigation, or a later document revokes it as on a live page.
// retainedAccess holds while access continues from the discard; the catalog then keeps the
// service's MCP session, whose requests carry only the unchanged cookies.
package com.fghbuild.gomode.ui.web

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal class ServiceBearerStore(
    private val serviceURL: String,
) {
    private var active = true
    private var trustedPageActive = false
    private var cookieIdentitySettled = false

    private val _token = MutableStateFlow<String?>(null)
    val token: StateFlow<String?> = _token.asStateFlow()
    private val _authEpoch = MutableStateFlow(0L)
    val authEpoch: StateFlow<Long> = _authEpoch.asStateFlow()
    private val _authReady = MutableStateFlow(false)
    val authReady: StateFlow<Boolean> = _authReady.asStateFlow()

    private val _identityEpoch = MutableStateFlow(0L)
    val identityEpoch: StateFlow<Long> = _identityEpoch.asStateFlow()
    private var lastBearer: String? = null

    // Native access continues unchanged from a discarded page's settled cookie identity.
    private val _retainedAccess = MutableStateFlow(false)
    val retainedAccess: StateFlow<Boolean> = _retainedAccess.asStateFlow()

    // No document started since the discard that retained access.
    private var awaitingDocument = false

    // The current page settled a cookie identity without native access, such as a signed-out account.
    val signedOut: Boolean get() = trustedPageActive && cookieIdentitySettled && !_authReady.value

    fun invalidateIdentity(accountChanged: Boolean = false) {
        endRetainedAccess()
        if (accountChanged) _identityEpoch.value++
        trustedPageActive = false
        _token.value = null
        _authReady.value = false
        _authEpoch.value += 1
    }

    fun discard() {
        trustedPageActive = false
        if (cookieIdentitySettled && _authReady.value && _token.value == null) {
            _retainedAccess.value = true
            awaitingDocument = true
            return
        }
        invalidateIdentity()
    }

    // A trusted main-frame document started. Only the first one after a discard keeps retained access.
    fun startDocument() {
        if (awaitingDocument && _retainedAccess.value) {
            awaitingDocument = false
            return
        }
        invalidateIdentity()
    }

    private fun endRetainedAccess() {
        _retainedAccess.value = false
        awaitingDocument = false
    }

    fun deactivate() {
        endRetainedAccess()
        lastBearer = null
        active = false
        trustedPageActive = false
        _token.value = null
        _authReady.value = false
    }

    fun onNavigation(pageURL: String?) {
        if (!active) return
        val wasTrusted = trustedPageActive
        cookieIdentitySettled = false
        trustedPageActive = pageURL?.let { trustedPage(it, serviceURL) } == true
        if (!trustedPageActive) {
            endRetainedAccess()
            _token.value = null
            _authReady.value = false
            if (wasTrusted) _authEpoch.value += 1
        }
    }

    fun receive(
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        currentPageURL: String?,
        payload: String,
    ): Boolean {
        if (!active || !trustedPageActive || !isMainFrame) return false
        if (!isTrustedPermissionOrigin(sourceOrigin, serviceURL)) return false
        if (currentPageURL?.let { trustedPage(it, serviceURL) } != true) return false
        val message = runCatching { JSONObject(payload) }.getOrNull() ?: return false
        if (message.opt("authChanging") == true &&
            !message.has("authChanged") &&
            !message.has("nativeAccess") &&
            !message.has("bearerToken")
        ) {
            endRetainedAccess()
            _authReady.value = false
            _token.value = null
            cookieIdentitySettled = false
            _identityEpoch.value++
            _authEpoch.value += 1
            return true
        }
        if (message.opt("authChanged") == true &&
            !message.has("authChanging") &&
            !message.has("bearerToken") &&
            message.opt("nativeAccess") is Boolean
        ) {
            val nativeAccess = message.getBoolean("nativeAccess")
            // The rebuilt page's first settlement finds the identity its discarded page left.
            val confirmsRetained = _retainedAccess.value && nativeAccess && !cookieIdentitySettled
            if (cookieIdentitySettled || !nativeAccess) {
                _identityEpoch.value++
            }
            cookieIdentitySettled = true
            if (confirmsRetained) return true
            endRetainedAccess()
            // Observers may run inside each write: granting access before the new epoch would prepare the
            // old authority, then the new one.
            _authEpoch.value += 1
            _token.value = null
            _authReady.value = nativeAccess
            return true
        }
        if (!message.has("bearerToken") ||
            message.has("authChanging") ||
            message.has("authChanged") ||
            message.has("nativeAccess")
        ) {
            return false
        }
        val value = message.opt("bearerToken")
        val token =
            when {
                value == JSONObject.NULL -> {
                    null
                }

                value is String -> {
                    value.takeIf {
                        it.isNotBlank() &&
                            it.length <= MAX_TOKEN_LENGTH &&
                            it.none(::isUnsafeHeaderChar)
                    }
                        ?: return false
                }

                else -> {
                    return false
                }
            }
        if ((lastBearer != null && token != lastBearer) || (token == null && _authReady.value)) {
            _identityEpoch.value++
        }
        if (token != null) lastBearer = token
        endRetainedAccess()
        val ready = token != null
        // StateFlow can conflate logout followed by the same token; authority must change before observers run.
        if (_token.value != token || _authReady.value != ready) _authEpoch.value += 1
        _token.value = token
        _authReady.value = ready
        return true
    }

    fun tokenFor(endpointURL: String): String? {
        if (!active || !trustedPageActive || !_authReady.value) return null
        if (!trustedPage(endpointURL, serviceURL)) return null
        return _token.value
    }
}

// Invokes native invalidation in the same WebView callback that accepts an auth change.
internal class ServiceAuthMessageHandler(
    private val store: ServiceBearerStore,
    private val onIdentityChanged: () -> Unit,
    private val onInvalidated: () -> Unit,
) {
    fun onNavigation(url: String?) {
        val priorEpoch = store.authEpoch.value
        store.onNavigation(url)
        if (store.authEpoch.value != priorEpoch) onInvalidated()
    }

    fun receive(
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        currentPageURL: String?,
        payload: String,
    ): Boolean {
        val priorEpoch = store.authEpoch.value
        val priorToken = store.token.value
        val priorIdentityEpoch = store.identityEpoch.value
        val priorReady = store.authReady.value
        val accepted = store.receive(sourceOrigin, isMainFrame, currentPageURL, payload)
        if (store.identityEpoch.value != priorIdentityEpoch) {
            onIdentityChanged()
        }
        if (store.authEpoch.value != priorEpoch ||
            store.token.value != priorToken ||
            store.authReady.value != priorReady
        ) {
            onInvalidated()
        }
        return accepted
    }
}

private const val MAX_TOKEN_LENGTH = 8192

private fun isUnsafeHeaderChar(char: Char): Boolean = char == '\r' || char == '\n'

private fun trustedPage(
    pageURL: String,
    serviceURL: String,
): Boolean = runCatching { isTrustedPermissionOrigin(pageURL.toUri(), serviceURL) }.getOrDefault(false)
