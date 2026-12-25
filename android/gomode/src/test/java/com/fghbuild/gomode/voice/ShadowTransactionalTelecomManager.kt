// Accepts transactional Telecom calls, which Robolectric lacks, and records call-control requests and callbacks.
package com.fghbuild.gomode.voice

import android.os.Build
import android.os.OutcomeReceiver
import android.os.ParcelUuid
import android.os.ResultReceiver
import android.telecom.CallAttributes
import android.telecom.CallControl
import android.telecom.CallControlCallback
import android.telecom.CallEndpoint
import android.telecom.CallEventCallback
import android.telecom.CallException
import android.telecom.TelecomManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTelecomManager
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

// Call-control requests succeed; an added call is accepted unless a test refuses a held one. No
// connection reaches a network.
@Implements(TelecomManager::class)
class ShadowTransactionalTelecomManager : ShadowTelecomManager() {
    // ICallControl method names, such as sendEvent and disconnect, in request order.
    val controlRequests = CopyOnWriteArrayList<String>()

    // Telecom's callbacks into each added call, such as onSetInactive, in call order.
    val controlCallbacks = CopyOnWriteArrayList<CallControlCallback>()

    // Telecom's event callbacks into each added call, such as endpoint updates, in call order.
    val eventCallbacks = CopyOnWriteArrayList<CallEventCallback>()

    // Tests can disable initial endpoint callbacks to simulate AOSP's focus-before-bind race.
    var emitInitialEndpoints = true

    // While set, Telecom holds each added call's result until releaseHeldCalls, like a slow acceptance.
    var holdCalls = false
    private val heldCalls = CopyOnWriteArrayList<(Boolean) -> Unit>()

    // Accepts each held call, or refuses it as Telecom does while another call blocks it.
    fun releaseHeldCalls(accept: Boolean = true) {
        heldCalls.forEach { it(accept) }
        heldCalls.clear()
    }

    @Implementation(minSdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun addCall(
        attributes: CallAttributes,
        executor: Executor,
        receiver: OutcomeReceiver<CallControl, CallException>,
        controlCallback: CallControlCallback,
        eventCallback: CallEventCallback,
    ) {
        // The platform's server interface is hidden; CallControl only forwards to it.
        val serverType = Class.forName("com.android.internal.telecom.ICallControl")
        val server =
            Proxy.newProxyInstance(serverType.classLoader, arrayOf(serverType)) { _, method, arguments ->
                controlRequests += method.name
                arguments
                    ?.filterIsInstance<ResultReceiver>()
                    ?.singleOrNull()
                    ?.send(TELECOM_TRANSACTION_SUCCESS, null)
                null
            }
        val control =
            CallControl::class.java
                .getConstructor(String::class.java, serverType)
                .newInstance(attributes.displayName.toString(), server)
        // Telecom reports the starting route after adding a call; core-telecom waits for it.
        val earpiece = CallEndpoint("Earpiece", CallEndpoint.TYPE_EARPIECE, ParcelUuid(UUID.randomUUID()))
        controlCallbacks += controlCallback
        eventCallbacks += eventCallback
        val result = { accept: Boolean ->
            executor.execute {
                if (!accept) {
                    receiver.onError(CallException("refused", CallException.CODE_CALL_NOT_PERMITTED_AT_PRESENT_TIME))
                    return@execute
                }
                receiver.onResult(control)
                if (emitInitialEndpoints) {
                    eventCallback.onAvailableCallEndpointsChanged(listOf(earpiece))
                    eventCallback.onCallEndpointChanged(earpiece)
                }
            }
        }
        if (holdCalls) heldCalls += result else result(true)
    }

    private companion object {
        // Hidden TelecomManager.TELECOM_TRANSACTION_SUCCESS.
        const val TELECOM_TRANSACTION_SUCCESS = 0
    }
}
