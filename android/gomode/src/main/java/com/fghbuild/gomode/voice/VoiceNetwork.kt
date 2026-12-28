// Decides what a voice session's default network events mean, for both the WebRTC and the device speech session.
//
// Android 17 re-files the app's network requests for its call policy when a Telecom call registers or ends
// (AppOptInDefaultNetworkController in logcat), and getActiveNetwork() returned null for about 40 ms on an emulator
// whose Wi-Fi stayed up. A monitor started in that gap takes the network's return for a change and restarts a
// connecting session, so sessions start their monitor before they register their call. A previous call's end can still
// cause a start with no network; the first network the monitor then reports carries a connected session already, so
// it is no change. A start with no network is logged so a capture shows when this happens.
package com.fghbuild.gomode.voice

import android.util.Log
import com.fghbuild.gomode.service.DefaultNetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Starts [monitor] and follows its network until the returned job is cancelled; the caller closes [monitor].
 * A lost network calls [onLost]. Another network first tries [moveControl], which moves a ready session to a new
 * control WebSocket and keeps its conversation, then calls [onChanged] when it cannot. [connected] tells whether
 * the session is connected. Main thread.
 */
internal fun CoroutineScope.followVoiceNetwork(
    monitor: DefaultNetworkMonitor,
    tag: String,
    connected: () -> Boolean,
    moveControl: () -> Boolean,
    onLost: () -> Unit,
    onChanged: () -> Unit,
): Job {
    monitor.start()
    return launch {
        var previous = monitor.network.value
        var seen = previous != null
        if (!seen) Log.i(tag, "Network monitor started with no network; connected=${connected()}")
        monitor.network.collect { network ->
            if (network == previous) return@collect
            val arrivedLate = !seen && network != null && connected()
            previous = network
            seen = true
            when {
                arrivedLate -> Log.i(tag, "First network arrived after the session connected; keeping it")
                network == null -> onLost()
                !moveControl() -> onChanged()
            }
        }
    }
}
