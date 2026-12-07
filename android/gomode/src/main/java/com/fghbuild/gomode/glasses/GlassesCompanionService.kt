// Android binds it when the saved glasses come back; it starts the glasses owner, which reconnects them.
package com.fghbuild.gomode.glasses

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.fghbuild.gomode.GoModeApplication

/**
 * Android binds this service when glasses that [GlassesCompanion] observes appear: in Bluetooth LE range or
 * connected, even after the process died or the phone restarted. Android unbinds it when they leave. An
 * appearance calls [GlassesOwner.appeared], which starts the owner for the saved glasses, and the owner's
 * auto-connect connects them; the link then holds [GlassesService], which outlasts this binding. This
 * service never ends a link and only logs disappearances: [GlassesOwner] keeps the only reconnection
 * policy. It never starts voice, since Android refuses a microphone foreground service from the background.
 *
 * API 36 delivers [onDevicePresenceEvent] to observers registered by association id; API 33 to 35 deliver
 * [onDeviceAppeared] to observers registered by address. A repeated appearance is harmless.
 */
class GlassesCompanionService : CompanionDeviceService() {
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        val association = GlassesCompanion(this).describe(event.associationId)
        Log.i(GLASSES_LOG_TAG, "Companion presence event ${event.event}: $association")
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BT_CONNECTED -> {
                appeared(event.associationId)
            }
        }
    }

    @Deprecated("API 36 delivers onDevicePresenceEvent instead")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        Log.i(GLASSES_LOG_TAG, "Companion device appeared: ${associationInfo.describe()}")
        appeared(associationInfo.id)
    }

    @Deprecated("API 36 delivers onDevicePresenceEvent instead")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        Log.i(GLASSES_LOG_TAG, "Companion device disappeared: ${associationInfo.describe()}")
    }

    private fun appeared(associationId: Int) {
        (application as GoModeApplication).glassesOwner.appeared(associationId)
    }
}
