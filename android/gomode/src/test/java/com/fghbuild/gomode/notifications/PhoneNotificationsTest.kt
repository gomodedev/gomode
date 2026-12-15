// Tests the notification store: the blocklist, its bound, and the order of posts, updates, and removals.
package com.fghbuild.gomode.notifications

import android.app.Notification
import android.app.Person
import android.service.notification.StatusBarNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PhoneNotificationsTest {
    private val store = PhoneNotifications()

    @Test
    fun capturesEveryAppButBlockedOnesIncludingGoMode() {
        store.connect(emptySet(), listOf(posted(CHAT, 1, "Ana")), {}, ::label)
        assertEquals(listOf("Ana"), titles())
        store.connect(setOf(MAIL), listOf(posted(CHAT, 1, "Ana"), posted(MAIL, 2, "Invoice")), {}, ::label)
        store.post(posted(MAIL, 4, "Reminder"), ::label)
        assertEquals(listOf("Ana"), titles())
        val ana = store.notifications.value.single()
        assertEquals("Label of $CHAT", ana.appName)
        assertEquals(CHAT, ana.packageName)
        store.post(posted(GO_MODE, 3, "Build failed"), ::label)
        assertEquals(listOf("Build failed", "Ana"), titles())
        store.connect(setOf(GO_MODE), listOf(posted(CHAT, 1, "Ana"), posted(GO_MODE, 3, "Build failed")), {}, ::label)
        assertEquals(listOf("Ana"), titles())
    }

    @Test
    fun blockingAnAppDropsItsNotificationsAndUnblockingCapturesTheShade() {
        val chat = posted(CHAT, 1, "Ana")
        val mail = posted(MAIL, 2, "Invoice", postTime = 20)
        store.connect(emptySet(), listOf(chat, mail), {}, ::label)
        assertEquals(listOf("Invoice", "Ana"), titles())
        store.connect(setOf(MAIL), listOf(chat, mail), {}, ::label)
        assertEquals(listOf("Ana"), titles())
        store.connect(emptySet(), listOf(chat, mail), {}, ::label)
        assertEquals(listOf("Invoice", "Ana"), titles())
    }

    @Test
    fun anUpdateReplacesItsNotificationAndMovesItFirst() {
        store.connect(emptySet(), emptyList(), {}, ::label)
        store.post(posted(CHAT, 1, "Ana"), ::label)
        store.post(posted(CHAT, 2, "Bo"), ::label)
        store.post(posted(CHAT, 1, "Ana", text = "Two new messages"), ::label)
        assertEquals(listOf("Ana", "Bo"), titles())
        assertEquals(
            "Two new messages",
            store.notifications.value
                .first()
                .text,
        )
        store.remove(posted(CHAT, 1, "Ana").key)
        assertEquals(listOf("Bo"), titles())
        // A removal that arrives for a notification never captured changes nothing.
        store.remove(posted(MAIL, 9, "Unknown").key)
        assertEquals(listOf("Bo"), titles())
    }

    @Test
    fun anUpdateAlertsUnlessItAlertsOnceOrItsNotificationIsOngoing() {
        store.connect(emptySet(), listOf(posted(CHAT, 1, "Shade", onlyAlertOnce = true)), {}, ::label)
        store.post(posted(CHAT, 2, "Ana"), ::label)
        store.post(posted(CHAT, 2, "Ana", text = "Again"), ::label)
        store.post(posted(CHAT, 3, "Download", onlyAlertOnce = true), ::label)
        store.post(posted(CHAT, 3, "Download", text = "50%", onlyAlertOnce = true), ::label)
        store.post(posted(CHAT, 4, "Song", ongoing = true), ::label)
        store.post(posted(CHAT, 4, "Song", text = "Next", ongoing = true), ::label)
        store.post(posted(CHAT, 5, "Fresh", onlyAlertOnce = true), ::label)
        assertEquals(
            mapOf("Shade" to true, "Ana" to true, "Download" to false, "Song" to false, "Fresh" to true),
            store.notifications.value.associate { it.title to it.alerts },
        )
    }

    @Test
    fun ongoingNavigationAndLiveUpdatesAreLiveAndOtherNotificationsAreNot() {
        store.connect(emptySet(), emptyList(), {}, ::label)
        store.post(posted(MAPS, 1, "Turn left", ongoing = true, category = Notification.CATEGORY_NAVIGATION), ::label)
        store.post(posted(MAPS, 2, "Route saved", category = Notification.CATEGORY_NAVIGATION), ::label)
        store.post(posted(CHAT, 3, "Song", ongoing = true, category = Notification.CATEGORY_TRANSPORT), ::label)
        // Android sets the flag on the notifications it promotes; an app cannot.
        val ride = posted(CHAT, 4, "Driver arriving", ongoing = true)
        ride.notification.flags = ride.notification.flags or Notification.FLAG_PROMOTED_ONGOING
        store.post(ride, ::label)
        assertEquals(
            mapOf("Turn left" to true, "Route saved" to false, "Song" to false, "Driver arriving" to true),
            store.notifications.value.associate { it.title to it.live },
        )
    }

    @Test
    fun anUpdateTheStoreSkipsRemovesWhatItReplaces() {
        store.connect(emptySet(), emptyList(), {}, ::label)
        store.post(posted(CHAT, 1, "Ana"), ::label)
        store.post(posted(CHAT, 2, "Bo"), ::label)
        store.post(posted(CHAT, 1, "", text = ""), ::label)
        assertEquals(listOf("Bo"), titles())
        store.post(posted(CHAT, 2, "Bo", summary = true), ::label)
        assertEquals(emptyList<String>(), titles())
    }

    @Test
    fun keepsTheNewestWithinItsCapacity() {
        store.connect(emptySet(), emptyList(), {}, ::label)
        repeat(PhoneNotifications.CAPACITY + 2) { store.post(posted(CHAT, it, "n$it"), ::label) }
        val captured = titles()
        assertEquals(PhoneNotifications.CAPACITY, captured.size)
        assertEquals("n${PhoneNotifications.CAPACITY + 1}", captured.first())
        assertEquals("n2", captured.last())
    }

    @Test
    fun aFullShadeKeepsItsNewestOnConnect() {
        val active = (0..PhoneNotifications.CAPACITY).map { posted(CHAT, it, "n$it", postTime = it.toLong()) }
        store.connect(emptySet(), active.reversed(), {}, ::label)
        assertEquals("n${PhoneNotifications.CAPACITY}", titles().first())
        assertEquals("n1", titles().last())
    }

    @Test
    fun boundsLongFieldsAndSkipsSummariesAndEmptyNotifications() {
        store.connect(emptySet(), emptyList(), {}, ::label)
        store.post(posted(CHAT, 1, "Group", summary = true), ::label)
        store.post(posted(CHAT, 2, " ", text = ""), ::label)
        // Notification.Builder cuts long text itself; an app can still set extras directly.
        val long = posted(CHAT, 3, "Long")
        long.notification.extras.putCharSequence(Notification.EXTRA_TITLE, "x".repeat(1_000))
        long.notification.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, "y".repeat(10_000))
        store.post(long, ::label)
        val captured = store.notifications.value.single()
        assertEquals(PhoneNotifications.TITLE_LIMIT, captured.title.length)
        assertEquals(PhoneNotifications.TEXT_LIMIT, captured.text.length)
    }

    @Test
    fun disconnectingForgetsEverythingAndStopsCapture() {
        store.connect(emptySet(), listOf(posted(CHAT, 1, "Ana")), {}, ::label)
        store.disconnect()
        store.post(posted(CHAT, 2, "Bo"), ::label)
        assertEquals(emptyList<String>(), titles())
    }

    @Test
    fun anIdStaysWithItsNotificationAndIsNeverReused() {
        store.connect(emptySet(), listOf(posted(CHAT, 1, "Ana")), {}, ::label)
        store.post(posted(CHAT, 2, "Bo"), ::label)
        val ana = idOf("Ana")
        val bo = idOf("Bo")
        assertNotEquals(ana, bo)
        store.post(posted(CHAT, 1, "Ana", text = "Again"), ::label)
        // A new blocklist that still lets the notification through keeps its ID.
        store.connect(setOf(MAIL), listOf(posted(CHAT, 1, "Ana"), posted(CHAT, 2, "Bo")), {}, ::label)
        assertEquals(ana, idOf("Ana"))
        assertEquals(bo, idOf("Bo"))
        store.remove(posted(CHAT, 1, "Ana").key)
        store.post(posted(CHAT, 1, "Ana"), ::label)
        assertFalse(idOf("Ana") in setOf(ana, bo))
    }

    @Test
    fun recordsWhetherTheUserCanSwipeANotificationAway() {
        val noClear = posted(CHAT, 3, "Status")
        noClear.notification.flags = noClear.notification.flags or Notification.FLAG_NO_CLEAR
        store.connect(
            emptySet(),
            listOf(posted(CHAT, 1, "Ana"), posted(CHAT, 2, "Song", ongoing = true), noClear),
            {},
            ::label,
        )
        assertEquals(
            mapOf("Ana" to true, "Song" to false, "Status" to false),
            store.notifications.value.associate { it.title to it.clearable },
        )
    }

    @Test
    fun keepsTheLastMessagesOfAConversationWithTheirSenders() {
        val user = Person.Builder().setName("Me").build()
        val ana = Person.Builder().setName("Ana").build()
        val style =
            Notification
                .MessagingStyle(user)
                .setConversationTitle("Lunch")
                .addMessage("First", 1, ana)
                .addMessage("Second", 2, ana)
                .addMessage("Sure", 3, null as Person?)
                .addMessage(" ", 4, ana)
                .addMessage("At noon", 5, ana)
        store.connect(emptySet(), emptyList(), {}, ::label)
        store.post(statusBarNotification(CHAT, 1, 0) { setStyle(style) }, ::label)
        store.post(posted(CHAT, 2, "Plain"), ::label)
        val (plain, conversation) = store.notifications.value
        assertEquals(emptyList<PhoneMessage>(), plain.messages)
        assertEquals(
            listOf(PhoneMessage("Ana", "Second"), PhoneMessage(null, "Sure"), PhoneMessage("Ana", "At noon")),
            conversation.messages,
        )
    }

    private fun idOf(title: String) =
        store.notifications.value
            .single { it.title == title }
            .id

    private fun titles() = store.notifications.value.map { it.title }

    private fun label(packageName: String) = "Label of $packageName"

    private fun posted(
        packageName: String,
        id: Int,
        title: String,
        text: String = "Body",
        postTime: Long = 0,
        summary: Boolean = false,
        onlyAlertOnce: Boolean = false,
        ongoing: Boolean = false,
        category: String? = null,
    ): StatusBarNotification =
        statusBarNotification(packageName, id, postTime) {
            setContentTitle(title)
            setContentText(text)
            setGroup("group")
            setGroupSummary(summary)
            setOnlyAlertOnce(onlyAlertOnce)
            setOngoing(ongoing)
            setCategory(category)
        }

    private companion object {
        const val GO_MODE = "com.fghbuild.gomode"
        const val CHAT = "com.example.chat"
        const val MAIL = "com.example.mail"
        const val MAPS = "com.example.maps"
    }
}
