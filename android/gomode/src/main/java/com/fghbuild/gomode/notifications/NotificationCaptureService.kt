// Notification listener that feeds the selected apps' notifications to the application's in-memory store.
//
// Android binds it only while the user grants Go Mode notification access, and a bound listener keeps the
// process alive. So while no app is selected the listener ends its connection and asks Android to unbind it,
// and Go Mode runs as it does without access. selectNotificationApp asks Android to bind it again whenever an
// app is selected, which does nothing while it is bound; a disconnect with an app still selected asks again.
// Android keeps that unbind request in memory only, so after a boot it binds the listener once, starting the
// process, and the listener then unbinds on an empty selection.
//
// Between onListenerConnected and onListenerDisconnected it follows the saved app selection and forwards
// posts and removals; the system delivers those callbacks and this collector on the main thread. A revoked
// grant or an unbind disconnects the listener, which empties the store; the platform's onDestroy disconnects
// too. While connected it lends the store its cancelNotification, through which voice dismisses a notification
// as a swipe would; it logs no notification content. Android refuses the listener's calls as soon as it drops
// it, before onListenerDisconnected arrives.
package com.fghbuild.gomode.notifications

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.data.SettingsLoadState
import com.fghbuild.gomode.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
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
                        .map { it.notificationApps }
                        .distinctUntilChanged()
                        .collect { apps ->
                            if (apps.isEmpty()) {
                                // Android refuses this listener's calls once it asks to unbind, before
                                // onListenerDisconnected arrives, so the connection ends here.
                                endConnection()
                                requestUnbind()
                                return@collect
                            }
                            val active =
                                try {
                                    activeNotifications.orEmpty().toList()
                                } catch (_: SecurityException) {
                                    // Android already dropped the listener, as on a revoked grant.
                                    endConnection()
                                    return@collect
                                }
                            app.phoneNotifications.connect(apps, active, ::cancelNotification, ::appName)
                        }
                }
            }
    }

    override fun onListenerDisconnected() {
        endConnection()
        // An app selected while this unbind was in flight asked for a rebind that Android ignored, since the
        // listener was still bound; ask again so it does not stay unbound with an app selected.
        if (app.settingsRepository.settings.value.notificationApps
                .isNotEmpty()
        ) {
            requestCapture(this)
        }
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

/**
 * Saves whether Go Mode captures [packageName]'s notifications. Selecting an app asks Android to bind the
 * listener again, since the listener unbinds while no app is selected.
 */
internal suspend fun selectNotificationApp(
    context: Context,
    repository: SettingsRepository,
    packageName: String,
    selected: Boolean,
) {
    repository.updateNotificationApp(packageName, selected)
    if (!selected) return
    // Android ignores a rebind while the listener is bound, so an unbind on an older, empty selection can land
    // after this rebind. Once this flow shows the app, onListenerDisconnected reads it and binds again; that
    // rebind, not this wait, is what restores capture.
    repository.settings.first { it.loadState is SettingsLoadState.Failed || packageName in it.notificationApps }
    requestCapture(context)
}

// Clears an unbind request and binds the listener if Go Mode has notification access; it does nothing while
// bound. It skips no call without access: Android keeps the unbind request through a revoked grant, and only
// this clears it, so the listener binds when access returns. Android checks only the caller's package here.
private fun requestCapture(context: Context) {
    NotificationListenerService.requestRebind(ComponentName(context, NotificationCaptureService::class.java))
}

/** The app's label; the manifest's launcher <queries> make launchable apps visible, others read as their package. */
internal fun PackageManager.appLabel(packageName: String): String =
    try {
        getApplicationLabel(getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageName
    }
