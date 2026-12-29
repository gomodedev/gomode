// The saved glasses' companion device association, through which Android wakes Go Mode when they come back.
package com.fghbuild.gomode.glasses

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.MacAddress
import android.os.Build
import android.util.Log
import com.fghbuild.gomode.data.GlassesDevice

/**
 * Associates the saved glasses with Go Mode through [CompanionDeviceManager] and observes their presence,
 * so that Android binds [GlassesCompanionService] when they come back and lets Go Mode start its
 * foreground service and open its call screen from the background. [GlassesOwner] owns it: the user's
 * connect asks for the association, the glasses screen offers it while it is [missing], and the owner keeps
 * only the saved glasses' association.
 *
 * Android's associations are the only record; matching is by the address of [companionAddress]. An Even G2
 * pair has one association, by its left arm, since both arms turn on together; one consent dialog per
 * arm would be worse for the user.
 *
 * The request filters by address with [BluetoothDeviceFilter] and asks for a single device. With such a
 * filter, Android's discovery first looks among bonded and GATT-connected devices and reports a match at
 * once (CompanionDeviceDiscoveryService.checkBoundDevicesIfNeeded in frameworks/base); otherwise its
 * dialog scans, and an Even G2 arm stops advertising while connected. So [associate] asks only while the
 * glasses are bonded or connected, which a connected link makes them.
 *
 * Without [PackageManager.FEATURE_COMPANION_DEVICE_SETUP], every call does nothing. Main thread only.
 */
internal class GlassesCompanion(
    context: Context,
) {
    private val manager: CompanionDeviceManager? =
        context
            .takeIf { it.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP) }
            ?.getSystemService(CompanionDeviceManager::class.java)
    private val executor = context.mainExecutor
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)

    /** Whether Android supports associations and has none for [device]. */
    fun missing(device: GlassesDevice): Boolean = manager != null && find(device) == null

    /** Whether the association [associationId] is [device]'s. */
    fun matches(
        associationId: Int,
        device: GlassesDevice,
    ): Boolean = find(device)?.id == associationId

    /**
     * Asks Android to associate [device], whose consent dialog [launchConsent] shows from the visible
     * Activity, then observes its presence. [onEnd] runs once the request ends: Android associated the device,
     * the user declined, or the request failed, for which the log has Android's reason. Asks nothing, and ends
     * at once, unless the device is bonded or connected.
     */
    fun associate(
        device: GlassesDevice,
        launchConsent: (IntentSender) -> Unit,
        onEnd: () -> Unit,
    ) {
        val manager = manager ?: return onEnd()
        val address = device.companionAddress
        if (!matchable(address)) {
            Log.i(
                GLASSES_LOG_TAG,
                "Companion association skipped: Android knows no bond or connection to the glasses",
            )
            onEnd()
            return
        }
        val request =
            AssociationRequest
                .Builder()
                .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(address).build())
                .setSingleDevice(true)
                .apply {
                    // On a Pixel 8 Pro with Android 17, the profile makes Go Mode the holder of
                    // android.app.role.COMPANION_DEVICE_GLASSES and its consent dialog lists Phone, SMS, Contacts,
                    // Microphone, and Nearby devices, yet grants only those the manifest requests:
                    // mExtraPermissions stays empty in `adb shell dumpsys companiondevice`.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        setDeviceProfile(AssociationRequest.DEVICE_PROFILE_GLASSES)
                    }
                }.build()
        Log.i(GLASSES_LOG_TAG, "Companion association requested")
        manager.associate(
            request,
            executor,
            object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) {
                    Log.i(GLASSES_LOG_TAG, "Companion association awaits consent")
                    launchConsent(intentSender)
                }

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    Log.i(GLASSES_LOG_TAG, "Companion association created: ${associationInfo.describe()}")
                    observe(manager, associationInfo)
                    onEnd()
                }

                override fun onFailure(error: CharSequence?) {
                    val reason = error?.toString().orEmpty().ifBlank { "unknown error" }
                    Log.w(GLASSES_LOG_TAG, "Companion association failed: $reason")
                    onEnd()
                }
            },
        )
    }

    /**
     * Keeps the association of [saved] and observes its presence again, and removes every other association
     * of Go Mode, which also ends their presence observing and the privileges they grant. Null removes all.
     */
    fun keepOnly(saved: GlassesDevice?) {
        val manager = manager ?: return
        val kept = saved?.let { find(it) }
        manager.myAssociations.filter { it.id != kept?.id }.forEach {
            Log.i(GLASSES_LOG_TAG, "Companion association removed: ${it.describe()}")
            manager.disassociate(it.id)
        }
        kept?.let { observe(manager, it) }
    }

    // Whether Android's discovery reports [address] at once; see the class comment.
    @SuppressLint("MissingPermission") // GlassesOwner connects, and so asks, only with BLUETOOTH_CONNECT.
    private fun matchable(address: String): Boolean {
        val manager = bluetooth ?: return false
        val devices = manager.adapter?.bondedDevices.orEmpty() + manager.getConnectedDevices(BluetoothProfile.GATT)
        return devices.any { it.address.equals(address, ignoreCase = true) }
    }

    /** The association [associationId] for the log, with its profile when Android still has it. */
    fun describe(associationId: Int): String =
        manager?.myAssociations?.firstOrNull { it.id == associationId }?.describe() ?: "id=$associationId"

    private fun find(device: GlassesDevice): AssociationInfo? {
        val address = MacAddress.fromString(device.companionAddress)
        return manager?.myAssociations?.firstOrNull { it.deviceMacAddress == address }
    }

    // Observing persists with the association, across process deaths and reboots; observing again is harmless.
    private fun observe(
        manager: CompanionDeviceManager,
        association: AssociationInfo,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            manager.startObservingDevicePresence(
                ObservingDevicePresenceRequest.Builder().setAssociationId(association.id).build(),
            )
        } else {
            val address = association.deviceMacAddress ?: return
            @Suppress("DEPRECATION") // API 36 replaced it with the request overload above.
            manager.startObservingDevicePresence(address.toString())
        }
        Log.i(GLASSES_LOG_TAG, "Companion presence observed: ${association.describe()}")
    }
}

/** The address of [GlassesDevice]'s companion association: a Halo's, or an Even G2's left arm. */
internal val GlassesDevice.companionAddress: String
    get() =
        when (this) {
            is GlassesDevice.Halo -> address
            is GlassesDevice.EvenG2 -> pair.left.address
        }

/** This association for the log, without the glasses' address, which identifies the user's own pair. */
internal fun AssociationInfo.describe(): String = "id=$id profile=$deviceProfile"
