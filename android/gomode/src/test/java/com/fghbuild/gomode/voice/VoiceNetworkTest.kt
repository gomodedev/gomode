// Tests what voice sessions make of default network events: moves, reconnects, losses, and a late first network.

package com.fghbuild.gomode.voice

import android.net.ConnectivityManager
import com.fghbuild.gomode.service.DefaultNetworkMonitor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class VoiceNetworkTest {
    private val context = RuntimeEnvironment.getApplication()
    private val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))

    private class Follower(
        var connected: Boolean = true,
        var moves: Boolean = false,
    ) {
        val events = mutableListOf<String>()
    }

    private fun TestScope.follow(follower: Follower): DefaultNetworkMonitor {
        val monitor = DefaultNetworkMonitor(context)
        backgroundScope.followVoiceNetwork(
            monitor,
            "test",
            connected = { follower.connected },
            moveControl = {
                follower.events += "move"
                follower.moves
            },
            onLost = { follower.events += "lost" },
            onChanged = { follower.events += "changed" },
        )
        runCurrent()
        return monitor
    }

    private fun deliver(network: Int) =
        connectivity.networkCallbacks.single().onBlockedStatusChanged(ShadowNetwork.newInstance(network), false)

    @Test
    fun aChangeMovesTheControlSocketBeforeItReconnects() =
        runTest {
            val follower = Follower(moves = true)
            val monitor = follow(follower)
            deliver(42)
            runCurrent()
            follower.moves = false
            deliver(43)
            runCurrent()
            connectivity.networkCallbacks.single().onLost(ShadowNetwork.newInstance(43))
            runCurrent()
            assertEquals(listOf("move", "move", "changed", "lost"), follower.events)
            monitor.close()
        }

    @Test
    fun theFirstNetworkAfterAStartWithNoneKeepsAConnectedSession() =
        runTest {
            connectivity.setActiveNetworkInfo(null)
            val follower = Follower()
            val monitor = follow(follower)
            deliver(42)
            runCurrent()
            deliver(43)
            runCurrent()
            // Only the second network is a change.
            assertEquals(listOf("move", "changed"), follower.events)
            monitor.close()
        }

    @Test
    fun theFirstNetworkAfterAStartWithNoneReconnectsASessionNotYetConnected() =
        runTest {
            connectivity.setActiveNetworkInfo(null)
            val follower = Follower(connected = false)
            val monitor = follow(follower)
            deliver(42)
            runCurrent()
            assertEquals(listOf("move", "changed"), follower.events)
            monitor.close()
        }
}
