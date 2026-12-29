// Full-screen call notification that opens the call screen over a locked, sleeping, or dreaming phone.
//
// DialRedirectionService launches MainActivity while Telecom's binding allows a background start,
// but a launched Activity stays under the screensaver of a charging phone: on a Pixel 11 Pro with
// Android 17, a dial's call screen resumed only when the dialer's own call screen for the
// cancelled attempt happened to wake the phone, and otherwise never did. A full-screen intent is
// Android's way for a calling app to take over that screen, so the request posts one until the call
// screen starts the call or shows why it failed. Without USE_FULL_SCREEN_INTENT it is a heads-up notification, and without
// notification permission nothing; the plain launch remains either way. On an unlocked phone in use,
// SystemUI shows it as a heads-up until the call screen starts, so there only the plain launch opens the
// call screen without a tap. Whoever requests the call makes that launch with callScreenIntent:
// DialRedirectionService for a dial, GlassesVoiceOwner for the glasses' voice gesture.
package com.fghbuild.gomode.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.annotation.StringRes
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.ServiceInstance
import com.fghbuild.gomode.notifications.NotificationId

/** Opens the call screen for the request [identity] that [VoiceCallOwner.request] accepted. */
internal fun callScreenIntent(
    context: Context,
    identity: String,
): Intent = MainActivity.showIntent(context).putExtra(MainActivity.EXTRA_CALL_REQUEST, identity)

/** Posts and removes the call screen's full-screen notification. Main thread only. */
internal class CallScreenAlert(
    private val context: Context,
) {
    private val notifications = context.getSystemService(NotificationManager::class.java)

    /** Shows the call screen for request [identity], under [server]'s name and icon and with [text]. */
    fun show(
        identity: String,
        server: ServiceInstance,
        @StringRes text: Int,
    ) {
        // Android 13 grants USE_FULL_SCREEN_INTENT at install; Android 14 lets the user or store revoke it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !notifications.canUseFullScreenIntent()) {
            Log.w("GoModeCall", "Full-screen intents are not allowed; the call screen may stay hidden")
        }
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.call_screen_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { setShowBadge(false) },
        )
        // Its own request code: other MainActivity notifications use 0, and Android would share one
        // PendingIntent, with this request's extras and flags, among them.
        val screen =
            PendingIntent.getActivity(
                context,
                NotificationId.CALL_SCREEN,
                callScreenIntent(context, identity),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        notifications.notify(
            NotificationId.CALL_SCREEN,
            Notification
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon((context.applicationContext as GoModeApplication).serviceIcons.icon(server.url))
                .setContentTitle(server.label)
                .setContentText(context.getString(text))
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(screen)
                .setFullScreenIntent(screen, true)
                .setOngoing(true)
                .setTimeoutAfter(CALL_REQUEST_MS)
                .build(),
        )
    }

    fun dismiss() {
        notifications.cancel(NotificationId.CALL_SCREEN)
    }

    private companion object {
        const val CHANNEL_ID = "gomode_call_screen"
    }
}
