// Tests which services ServiceShellOwner marks for the local network hint, and the host a voice call's gateway
// failure checks. Hosts are .local names or IP literals, and a fake settings client answers, so nothing looks up
// DNS.
package com.fghbuild.gomode.ui.web

import android.Manifest
import android.net.ConnectivityManager
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsRepository
import com.fghbuild.gomode.service.ServiceSettingsClient
import com.fghbuild.gomode.service.credentialedHTTPClient
import com.fghbuild.gomode.testing.MemoryPreferences
import com.fghbuild.gomode.ui.ServiceBootstrapState
import com.fghbuild.gomode.voice.TestHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.net.ConnectException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LocalNetworkSuspectsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val access = (context as GoModeApplication).localNetworkAccess

    @Before
    fun denyAccess() {
        shadowOf(context).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        access.refresh()
    }

    // A working service never qualifies, so the happy path checks no address.
    @Test
    fun aServiceThatAnswersIsNoSuspect() =
        withService("http://printer.local:8765", answer = { 200 to settingsJSON() }) { owner, entry ->
            entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
            entry.updateLoad(WebShellLoadState.Ready)
            runCurrent()
            assertEquals(emptySet<ServiceShellKey>(), owner.localNetworkSuspects.value)
        }

    @Test
    fun anUnreachableLocalServiceIsASuspectUntilAGrantOrANetworkLoss() =
        withService("http://printer.local:8765", answer = { throw ConnectException("refused") }) { owner, entry ->
            assertEquals(setOf(entry.key), owner.localNetworkSuspects.value)
            shadowOf(context).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            access.refresh()
            runCurrent()
            assertEquals(emptySet<ServiceShellKey>(), owner.localNetworkSuspects.value)
            shadowOf(context).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
            access.refresh()
            runCurrent()
            assertEquals(setOf(entry.key), owner.localNetworkSuspects.value)
            // Without a network the failure is the missing network.
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            shadowOf(connectivity).networkCallbacks.single().onLost(checkNotNull(owner.network.value))
            runCurrent()
            assertEquals(emptySet<ServiceShellKey>(), owner.localNetworkSuspects.value)
        }

    @Test
    fun anUnreachablePublicServiceIsNoSuspect() =
        withService("http://203.0.113.1:8765", answer = { throw ConnectException("refused") }) { owner, entry ->
            assertTrue(entry.state.value.bootstrap.failure != null)
            assertEquals(emptySet<ServiceShellKey>(), owner.localNetworkSuspects.value)
        }

    // A host that cannot be resolved counts, since the block may be what stops it; this one does not even parse.
    @Test
    fun aHostThatCannotBeResolvedMayBeBlocked() {
        assertTrue(runBlocking { access.mayBlock("http://no_such_host:8765/") })
        assertFalse(runBlocking { access.mayBlock("http://203.0.113.1:8765/") })
    }

    // A voice call whose gateway fails checks the gateway's host, not the service's.
    @Test
    fun aGatewayFailureChecksTheGatewayHost() {
        for ((gateway, expected) in listOf("http://192.168.1.5:9000" to true, "/" to false)) {
            withService("http://203.0.113.1:8765", answer = { 200 to settingsJSON(gateway) }) { owner, entry ->
                entry.state.first { it.bootstrap is ServiceBootstrapState.Ready }
                assertEquals(
                    gateway,
                    expected,
                    owner.voiceStartMayBeLocalNetworkBlock(owner.state.value.settings, true),
                )
            }
        }
    }

    private fun withService(
        url: String,
        answer: () -> Pair<Int, String>,
        body: suspend TestScope.(ServiceShellOwner, ServiceShellSession) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val http = TestHttp(testScheduler) { answer() }
        val settings = SettingsRepository(MemoryPreferences(), backgroundScope)
        val owner =
            ServiceShellOwner(
                context,
                settings,
                glassesExtensions = { null },
                ServiceSettingsClient(http.client(credentialedHTTPClient)),
            )
        try {
            settings.addService("Service", url)
            owner.start()
            val entry =
                owner.state
                    .map { snapshot -> snapshot.entries.values.singleOrNull { it.key.url.isNotBlank() } }
                    .filterNotNull()
                    .first()
            entry.state.first { it.bootstrap.failure != null || it.bootstrap is ServiceBootstrapState.Ready }
            runCurrent()
            body(owner, entry)
        } finally {
            owner.close()
            Dispatchers.resetMain()
        }
    }

    private fun settingsJSON(gateway: String? = null) =
        """{"service":"fixture","apiVersion":1,"webShell":{"bridgeVersion":3,"toolGroups":[],""" +
            """"voiceGateway":{"required":false${gateway?.let { ""","url":"$it"""" }.orEmpty()}}}}"""
}
