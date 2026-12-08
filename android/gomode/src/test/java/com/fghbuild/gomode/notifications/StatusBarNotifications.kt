// Builds the StatusBarNotification Android would deliver for another app's post, for Robolectric tests.
package com.fghbuild.gomode.notifications

import android.app.Notification
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider

/** [packageName]'s notification [id], posted at [postTime] with what [build] sets. */
internal fun statusBarNotification(
    packageName: String,
    id: Int,
    postTime: Long,
    build: Notification.Builder.() -> Unit,
): StatusBarNotification {
    val notification = Notification.Builder(ApplicationProvider.getApplicationContext(), "channel").apply(build).build()
    // The system builds these; the only public constructor, deprecated with its score, is the test's way in.
    @Suppress("DEPRECATION")
    return StatusBarNotification(
        packageName,
        packageName,
        id,
        null,
        0,
        0,
        0,
        notification,
        Process.myUserHandle(),
        postTime,
    )
}
