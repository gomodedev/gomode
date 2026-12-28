// Full-screen call notification that opens the car call screen over a locked, sleeping, or dreaming phone.
//
// CarDialRedirectionService launches MainActivity while Telecom's binding allows a background start,
// but a launched Activity stays under the screensaver of a charging phone: on a Pixel 11 Pro with
// Android 17, a car dial's call screen resumed only when the dialer's own call screen for the
// cancelled attempt happened to wake the phone, and otherwise never did. A full-screen intent is
// Android's way for a calling app to take over that screen, so the request posts one until the call
// screen starts the call. Without USE_FULL_SCREEN_INTENT it is a heads-up notification, and without
// notification permission nothing; the plain launch remains either way. On an unlocked phone in use,
// SystemUI shows it as a heads-up until the call screen starts, so there only the plain launch opens the
// call screen without a tap. Whoever requests the call makes that launch with callScreenIntent:
// CarDialRedirectionService for a dial, GlassesVoiceOwner for the glasses' voice gesture.
package com.fghbuild.gomode.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R

/** Opens the call screen for the request [identity] that [CarDialVoiceOwner.request] accepted. */
internal fun callScreenIntent(
    context: Context,
    identity: String,
): Intent =
    Intent(context, MainActivity::class.java)
        .putExtra(MainActivity.EXTRA_CAR_REQUEST, identity)
        .addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )

/** Posts and removes the car call screen's full-screen notification. Main thread only. */
internal class CarCallScreenAlert(
    private val context: Context,
) {
    private val notifications = context.getSystemService(NotificationManager::class.java)

    /** Shows the call screen for request [identity], named [label]. */
    fun show(
        identity: String,
        label: String,
    ) {
        // Android 13 grants USE_FULL_SCREEN_INTENT at install; Android 14 lets the user or store revoke it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !notifications.canUseFullScreenIntent()) {
            Log.w("GoModeCarDial", "Full-screen intents are not allowed; the call screen may stay hidden")
        }
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.car_dial_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { setShowBadge(false) },
        )
        // Its own request code: other MainActivity notifications use 0, and Android would share one
        // PendingIntent, with this request's extras and flags, among them.
        val screen =
            PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                callScreenIntent(context, identity),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        notifications.notify(
            NOTIFICATION_ID,
            Notification
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(label)
                .setContentText(context.getString(R.string.car_dial_connecting))
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(screen)
                .setFullScreenIntent(screen, true)
                .setOngoing(true)
                .setTimeoutAfter(CAR_DIAL_REQUEST_MS)
                .build(),
        )
    }

    fun dismiss() {
        notifications.cancel(NOTIFICATION_ID)
    }

    private companion object {
        const val CHANNEL_ID = "gomode_car_call"
        const val NOTIFICATION_ID = 22
    }
}
