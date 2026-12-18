// Tests active-service and WebView-origin checks for in-memory auth messages.
package com.fghbuild.gomode.ui.web

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ServiceBearerStoreTest {
    private val serviceURL = "https://service.test:8443/mobile"
    private val origin = Uri.parse("https://service.test:8443")

    @Test
    fun acceptsOnlyMainFrameMessagesFromTheActiveService() {
        val store = ServiceBearerStore(serviceURL)
        assertFalse(store.receive(origin, true, serviceURL, token("before-navigation")))
        store.onNavigation(serviceURL)
        assertFalse(store.receive(origin, false, serviceURL, token("iframe")))
        assertFalse(store.receive(Uri.parse("https://evil.test"), true, serviceURL, token("evil")))
        assertFalse(store.receive(origin, true, "https://evil.test", token("redirect")))
        assertNull(store.tokenFor(serviceURL))

        assertTrue(store.receive(origin, true, serviceURL, token("valid")))
        assertEquals("valid", store.tokenFor("https://service.test:8443/api/mcp"))
        assertNull(store.tokenFor("https://evil.test/api/mcp"))
        assertNull(store.tokenFor("https://service.test/api/mcp"))
    }

    @Test
    fun clearsOnLogoutServiceSwitchAndNavigationAway() {
        val store = ServiceBearerStore(serviceURL)
        store.onNavigation(serviceURL)
        assertTrue(store.receive(origin, true, serviceURL, token("first")))
        store.onNavigation("https://service.test:8443/other")
        assertEquals("first", store.tokenFor(serviceURL))
        assertEquals(1L, store.authEpoch.value)
        store.onNavigation("https://evil.test")
        assertNull(store.tokenFor(serviceURL))
        assertEquals(2L, store.authEpoch.value)
        assertFalse(store.receive(origin, true, serviceURL, token("in-flight")))

        store.onNavigation(serviceURL)
        assertTrue(store.receive(origin, true, serviceURL, token("second")))
        assertTrue(store.receive(origin, true, serviceURL, """{"bearerToken":null}"""))
        assertNull(store.tokenFor(serviceURL))

        assertTrue(store.receive(origin, true, serviceURL, token("third")))
        store.deactivate()
        assertNull(store.tokenFor(serviceURL))
        assertFalse(store.receive(origin, true, serviceURL, token("stale")))
    }

    @Test
    fun acceptedBearerTransitionsAdvanceEpochSynchronouslyEvenWhenTheTokenReturnsToItsOriginalValue() {
        val store = ServiceBearerStore(serviceURL)
        store.onNavigation(serviceURL)
        assertTrue(store.receive(origin, true, serviceURL, token("account")))
        val originalEpoch = store.authEpoch.value
        assertTrue(store.receive(origin, true, serviceURL, """{"bearerToken":null}"""))
        assertTrue(store.authEpoch.value > originalEpoch)
        val logoutEpoch = store.authEpoch.value
        assertTrue(store.receive(origin, true, serviceURL, token("account")))
        assertTrue(store.authEpoch.value > logoutEpoch)
        val currentEpoch = store.authEpoch.value
        assertTrue(store.receive(origin, true, serviceURL, token("account")))
        assertEquals(currentEpoch, store.authEpoch.value)
    }

    @Test
    fun rejectsMalformedOrUnsafeTokens() {
        val store = ServiceBearerStore(serviceURL)
        store.onNavigation(serviceURL)
        for (payload in listOf("{}", "not-json", """{"bearerToken":23}""", token("a\\nb"), token(""))) {
            assertFalse(store.receive(origin, true, serviceURL, payload))
        }
        assertNull(store.tokenFor(serviceURL))
    }

    @Test
    fun authChangeSignalRequiresTheTrustedMainFrame() {
        val store = ServiceBearerStore(serviceURL)
        val changed = settled(true)
        assertFalse(store.receive(origin, true, serviceURL, changed))
        store.onNavigation(serviceURL)
        assertFalse(store.receive(origin, false, serviceURL, changed))
        assertFalse(store.receive(Uri.parse("https://evil.test"), true, serviceURL, changed))
        assertFalse(store.receive(origin, true, "https://evil.test", changed))
        assertFalse(store.receive(origin, true, serviceURL, """{"authChanged":false}"""))
        assertFalse(store.receive(origin, true, serviceURL, """{"authChanged":true}"""))
        assertFalse(store.receive(origin, true, serviceURL, """{"authChanged":true,"nativeAccess":"true"}"""))
        assertEquals(0L, store.authEpoch.value)

        assertTrue(store.receive(origin, true, serviceURL, changed))
        assertEquals(1L, store.authEpoch.value)
        assertTrue(store.receive(origin, true, serviceURL, changed))
        assertEquals(2L, store.authEpoch.value)
        store.deactivate()
        assertFalse(store.receive(origin, true, serviceURL, changed))
        assertEquals(2L, store.authEpoch.value)
    }

    @Test
    fun acceptedAuthChangeStopsNativeConsumersBeforeReturningToWebView() {
        val store = ServiceBearerStore(serviceURL)
        val invalidations = mutableListOf<Long>()
        val handler =
            ServiceAuthMessageHandler(store, onIdentityChanged = {}) { invalidations += store.authEpoch.value }
        handler.onNavigation(serviceURL)

        assertFalse(handler.receive(origin, false, serviceURL, settled(true)))
        assertTrue(invalidations.isEmpty())
        assertTrue(handler.receive(origin, true, serviceURL, settled(true)))
        assertEquals(listOf(1L), invalidations)

        handler.onNavigation("https://evil.test")
        assertEquals(listOf(1L, 2L), invalidations)
        handler.onNavigation("https://evil.test/again")
        assertEquals(listOf(1L, 2L), invalidations)
    }

    @Test
    fun bearerReplacementInvalidatesSynchronouslyOnlyWhenItChanges() {
        val store = ServiceBearerStore(serviceURL)
        var invalidations = 0
        val handler = ServiceAuthMessageHandler(store, onIdentityChanged = {}) { invalidations += 1 }
        handler.onNavigation(serviceURL)

        assertTrue(handler.receive(origin, true, serviceURL, token("account-a")))
        assertEquals(1, invalidations)
        assertTrue(handler.receive(origin, true, serviceURL, token("account-a")))
        assertEquals(1, invalidations)
        assertTrue(handler.receive(origin, true, serviceURL, token("account-b")))
        assertEquals(2, invalidations)
        assertTrue(handler.receive(origin, true, serviceURL, """{"bearerToken":null}"""))
        assertEquals(3, invalidations)
    }

    @Test
    fun cookieLogoutPausesNativeAuthUntilSettledIdentityArrives() {
        val store = ServiceBearerStore(serviceURL)
        var invalidations = 0
        val handler = ServiceAuthMessageHandler(store, onIdentityChanged = {}) { invalidations += 1 }
        handler.onNavigation(serviceURL)
        assertFalse(store.authReady.value)

        assertTrue(handler.receive(origin, true, serviceURL, settled(true)))
        assertTrue(store.authReady.value)
        assertEquals(1, invalidations)
        assertTrue(handler.receive(origin, true, serviceURL, """{"authChanging":true}"""))
        assertFalse(store.authReady.value)
        assertEquals(2, invalidations)

        // The host's logout request is pending; no settled message has arrived.
        assertFalse(handler.receive(origin, true, serviceURL, """{"authChanged":false}"""))
        assertFalse(store.authReady.value)
        assertEquals(2, invalidations)

        assertTrue(handler.receive(origin, true, serviceURL, settled(false)))
        assertFalse(store.authReady.value)
        assertEquals(3, invalidations)

        assertTrue(handler.receive(origin, true, serviceURL, settled(true)))
        assertTrue(store.authReady.value)
        assertEquals(4, invalidations)
    }

    @Test
    fun loggedOutBootstrapDoesNotEnableNativeAccess() {
        val store = ServiceBearerStore(serviceURL)
        store.onNavigation(serviceURL)

        assertTrue(store.receive(origin, true, serviceURL, settled(false)))
        assertFalse(store.authReady.value)
        assertNull(store.tokenFor("https://service.test:8443/api/mcp"))
    }

    @Test
    fun replacementBearerAfterPageUnavailabilityInvalidatesSharedIdentitySynchronously() {
        val store = ServiceBearerStore(serviceURL)
        var sharedChanges = 0
        val handler = ServiceAuthMessageHandler(store, { sharedChanges++ }) {}
        handler.onNavigation(serviceURL)
        assertTrue(handler.receive(origin, true, serviceURL, token("account-a")))
        assertEquals(0, sharedChanges)
        handler.onNavigation(null)
        assertEquals(0, sharedChanges)
        handler.onNavigation(serviceURL)
        assertTrue(handler.receive(origin, true, serviceURL, token("account-b")))
        assertEquals(1, sharedChanges)
    }

    @Test
    fun aRebuiltPageKeepsADiscardedCookieIdentityUntilItChangesIt() {
        // Each case: the rebuilt page's first document starts, then [change] runs; whether access stays retained.
        val cases =
            listOf<Triple<String, Boolean, (ServiceBearerStore) -> Unit>>(
                Triple("same identity", true, { it.receive(origin, true, serviceURL, settled(true)) }),
                Triple("signed out", false, { it.receive(origin, true, serviceURL, settled(false)) }),
                Triple(
                    "account changing",
                    false,
                    { it.receive(origin, true, serviceURL, """{"authChanging":true}""") },
                ),
                Triple("bearer", false, { it.receive(origin, true, serviceURL, token("bearer")) }),
                Triple("untrusted navigation", false, { it.onNavigation("https://evil.test") }),
                Triple("shared account change", false, { it.invalidateIdentity(accountChanged = true) }),
                Triple("next document", false, {
                    it.receive(origin, true, serviceURL, settled(true))
                    it.startDocument()
                }),
                Triple("account switch on the page", false, {
                    it.receive(origin, true, serviceURL, settled(true))
                    it.receive(origin, true, serviceURL, settled(true))
                }),
            )
        for ((name, retained, change) in cases) {
            val store = ServiceBearerStore(serviceURL)
            store.onNavigation(serviceURL)
            assertTrue(store.receive(origin, true, serviceURL, settled(true)))
            store.discard()
            assertTrue(name, store.retainedAccess.value)
            val epoch = store.authEpoch.value
            val identity = store.identityEpoch.value
            store.startDocument()
            store.onNavigation(serviceURL)
            assertTrue(name, store.authReady.value && store.retainedAccess.value && store.authEpoch.value == epoch)
            change(store)
            assertEquals(name, retained, store.retainedAccess.value)
            assertEquals(name, retained, store.authEpoch.value == epoch && store.identityEpoch.value == identity)
            if (retained) assertTrue(name, store.authReady.value && store.tokenFor(serviceURL) == null)
        }
    }

    @Test
    fun aDiscardedBearerIsNotRetained() {
        val store = ServiceBearerStore(serviceURL)
        store.onNavigation(serviceURL)
        assertTrue(store.receive(origin, true, serviceURL, settled(true)))
        assertTrue(store.receive(origin, true, serviceURL, token("bearer")))
        store.discard()
        assertFalse(store.retainedAccess.value)
        assertFalse(store.authReady.value)
    }

    private fun token(value: String): String = """{"bearerToken":"$value"}"""

    private fun settled(nativeAccess: Boolean): String = """{"authChanged":true,"nativeAccess":$nativeAccess}"""
}
