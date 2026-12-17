package com.pp.jiocall

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.data.CallLogEntry
import com.pp.jiocall.sip.CallActionReceiver
import com.pp.jiocall.sip.CallService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Verifies missed-call notification, unread badge count, Call back/Video/Clear actions and seen state. */
@RunWith(AndroidJUnit4::class)
class MissedCallNotificationInstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: App get() = context.applicationContext as App
    private val nm: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val addedIds = mutableListOf<String>()

    @Before
    fun grantNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                InstrumentationRegistry.getInstrumentation().uiAutomation
                    .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun markSeenAndWait() {
        val latch = CountDownLatch(1)
        app.markMissedCallsSeen(sync = true) { latch.countDown() }
        latch.await(2, TimeUnit.SECONDS)
        app.store.markMissedSeen(sync = true)
    }

    @After
    fun cleanup() {
        for (id in addedIds) {
            runCatching { app.store.deleteCall(id) }
        }
        runCatching { markSeenAndWait() }
        runCatching { nm.cancel(44) }
    }

    private fun addMissed(number: String, name: String, at: Long): CallLogEntry {
        val entry = CallLogEntry(
            number = number,
            name = name,
            outgoing = false,
            missed = true,
            unread = true,
            startedAt = at,
            durationSeconds = 0,
        )
        app.store.addCall(entry)
        addedIds.add(entry.id)
        return entry
    }

    private fun missedNotification(): android.service.notification.StatusBarNotification? {
        val deadline = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < deadline) {
            val hit = nm.activeNotifications.firstOrNull { it.id == 44 }
            if (hit != null) return hit
            Thread.sleep(50)
        }
        return null
    }

    private fun awaitNoMissedNotification() {
        val deadline = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < deadline && nm.activeNotifications.any { it.id == 44 }) {
            Thread.sleep(50)
        }
    }

    private fun awaitNotificationCount(expected: Int): android.service.notification.StatusBarNotification? {
        val deadline = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < deadline) {
            val hit = nm.activeNotifications.firstOrNull { it.id == 44 }
            if (hit != null && hit.notification.number == expected) return hit
            Thread.sleep(50)
        }
        return nm.activeNotifications.firstOrNull { it.id == 44 }
    }

    @Test
    fun missedCallPostsGroupedNotificationAndClearActionMarksSeen() {
        // Start from a clean slate for this test.
        markSeenAndWait()
        nm.cancel(44)

        val entry = addMissed("+919876543210", "Priya Sharma", System.currentTimeMillis())
        CallService.refreshMissedNotification(context)

        val active = missedNotification()
        assertNotNull("Missed call notification (id 44) must be posted", active)
        val notif = active!!.notification
        assertEquals(1, notif.number)
        val extras = notif.extras
        assertEquals("Priya Sharma", extras.getCharSequence("android.title")?.toString())
        assertTrue(
            "Text must say Missed call",
            extras.getCharSequence("android.text")?.toString()?.contains("Missed call") == true,
        )
        val actions = notif.actions?.map { it.title.toString() }.orEmpty()
        assertTrue("Call back action missing: $actions", actions.contains("Call back"))
        assertTrue("Video action missing: $actions", actions.contains("Video"))
        assertTrue("Clear action missing: $actions", actions.contains("Clear"))

        // Recents open marks the missed call as seen and removes the notification/badge.
        markSeenAndWait()
        awaitNoMissedNotification()
        val stored = app.store.loadCalls().first { it.id == entry.id }
        assertFalse("Missed call must be marked seen after Recents opens", stored.unread)
        assertTrue("Missed notification must clear after Recents opens", nm.activeNotifications.none { it.id == 44 })

        // Clear action from the notification does the same without opening the app.
        val second = addMissed("+919812345678", "Rahul", System.currentTimeMillis())
        CallService.refreshMissedNotification(context)
        assertNotNull(missedNotification())
        CallActionReceiver().onReceive(
            context,
            Intent(context, CallActionReceiver::class.java).apply { action = CallService.ACTION_MISSED_CLEAR },
        )
        awaitNoMissedNotification()
        val deadline = System.currentTimeMillis() + 2000
        while (System.currentTimeMillis() < deadline && app.store.loadCalls().first { it.id == second.id }.unread) {
            Thread.sleep(50)
        }
        assertFalse(app.store.loadCalls().first { it.id == second.id }.unread)
        assertTrue(nm.activeNotifications.none { it.id == 44 })
    }

    @Test
    fun groupedMissedCallsShowCountAndInboxLines() {
        markSeenAndWait()
        nm.cancel(44)
        val now = System.currentTimeMillis()
        addMissed("+919800000001", "Amit", now)
        addMissed("+919800000002", "Neha", now + 1000)
        CallService.refreshMissedNotification(context)

        val active = awaitNotificationCount(2)
        assertNotNull("Grouped missed notification must be posted", active)
        val notif = active!!.notification
        assertEquals(2, notif.number)
        assertEquals("2 missed calls", notif.extras.getCharSequence("android.title")?.toString())
        val text = notif.extras.getCharSequence("android.text")?.toString().orEmpty()
        assertTrue("Should name the latest caller: $text", text.contains("Neha"))
    }

    @Test
    fun deleteLastUnreadMissedCancelsNotification() {
        markSeenAndWait()
        nm.cancel(44)
        val entry = addMissed("+919800000003", "Sohan", System.currentTimeMillis())
        CallService.refreshMissedNotification(context)
        assertNotNull(missedNotification())
        app.store.deleteCall(entry.id)
        addedIds.remove(entry.id)
        CallService.refreshMissedNotification(context)
        awaitNoMissedNotification()
        assertTrue("Deleting the last unread missed call must cancel notification", nm.activeNotifications.none { it.id == 44 })
    }
}
