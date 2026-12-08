// Notification listener that feeds every unblocked app's notifications to the application's in-memory store.
//
// Android binds it while the user grants Go Mode notification access, and a bound listener keeps the process
// alive. Between onListenerConnected and onListenerDisconnected it follows the saved blocklist and forwards
// posts and removals; the system delivers those callbacks and this collector on the main thread. A revoked
// grant disconnects the listener, which empties the store; the platform's onDestroy disconnects too, and
// Android binds the listener again when access returns. While connected it lends the store its
// cancelNotification, through which voice dismisses a notification as a swipe would; it logs no notification
// content. Android refuses the listener's calls as soon as it drops it, before onListenerDisconnected arrives.
package com.fghbuild.gomode.notifications

import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsLoadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class NotificationCaptureService : NotificationListenerService() {
    private val app get() = application as GoModeApplication

    // The connection's lifetime; null while disconnected.
    private var connection: CoroutineScope? = null

    override fun onListenerConnected() {
        connection?.cancel()
        connection =
            MainScope().also { scope ->
                scope.launch {
                    app.settingsRepository.settings
                        .filter { it.loadState == SettingsLoadState.Ready }
                        .map { it.notificationBlockedApps }
                        .distinctUntilChanged()
                        .collect { blocked ->
                            val active =
                                try {
                                    activeNotifications.orEmpty().toList()
                                } catch (_: SecurityException) {
                                    // Android already dropped the listener, as on a revoked grant.
                                    endConnection()
                                    return@collect
                                }
                            app.phoneNotifications.connect(blocked, active, ::cancelNotification, ::appName)
                        }
                }
            }
    }

    override fun onListenerDisconnected() {
        endConnection()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        app.phoneNotifications.post(sbn, ::appName)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        app.phoneNotifications.remove(sbn.key)
    }

    private fun endConnection() {
        connection?.cancel()
        connection = null
        app.phoneNotifications.disconnect()
    }

    private fun appName(packageName: String): String = packageManager.appLabel(packageName)
}

/** The app's label; the manifest's launcher <queries> make launchable apps visible, others read as their package. */
internal fun PackageManager.appLabel(packageName: String): String =
    try {
        getApplicationLabel(getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageName
    }
