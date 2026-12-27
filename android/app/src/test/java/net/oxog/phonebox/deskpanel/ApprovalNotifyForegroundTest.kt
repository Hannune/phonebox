package net.oxog.phonebox.deskpanel

import android.app.NotificationManager
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A request that arrives while the panel is on screen must not pop a loud heads-up over the in-app card that
 *  already shows it (2026-12-27): it still reaches the tray (so the allow/deny diff this service does against the
 *  tray still works), just quietly. One that arrives while the phone is elsewhere, asleep or locked still pops as
 *  before — [MainActivity.isForeground] is false in all three (onPause fires for each). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ApprovalNotifyForegroundTest {
    private val manager
        get() = RuntimeEnvironment.getApplication()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @After
    fun resetForeground() { MainActivity.isForeground = false }

    private fun approval(id: String) = ApprovalNotifyService.PendingApproval(id, "Claude Code", "project", "Run a command", 0L)

    @Test
    fun panelOnScreenPostsQuietlyToTheQuietChannel() {
        MainActivity.isForeground = true
        val service = Robolectric.buildService(ApprovalNotifyService::class.java).create().get()
        service.postNotification(approval("quiet-1"))

        val posted = manager.activeNotifications.single { it.tag == ApprovalNotifyService.NOTIFICATION_TAG }
        assertEquals(ApprovalNotifyService.QUIET_CHANNEL, posted.notification.channelId)
        val channel = manager.getNotificationChannel(ApprovalNotifyService.QUIET_CHANNEL)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNull("a quiet card must not vibrate", channel.vibrationPattern)
    }

    @Test
    fun panelAwayOrLockedPopsLoudlyOnTheLoudChannel() {
        MainActivity.isForeground = false
        val service = Robolectric.buildService(ApprovalNotifyService::class.java).create().get()
        service.postNotification(approval("loud-1"))

        val posted = manager.activeNotifications.single { it.tag == ApprovalNotifyService.NOTIFICATION_TAG }
        assertEquals(ApprovalNotifyService.CHANNEL, posted.notification.channelId)
        val channel = manager.getNotificationChannel(ApprovalNotifyService.CHANNEL)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertTrue("a loud card vibrates", channel.shouldVibrate())
    }

    @Test
    fun answeringClearsEitherKindFromTheTray() {
        val context: Context = RuntimeEnvironment.getApplication()

        MainActivity.isForeground = true
        val quiet = Robolectric.buildService(ApprovalNotifyService::class.java).create().get()
        quiet.postNotification(approval("quiet-2"))
        assertTrue(manager.activeNotifications.any { it.tag == ApprovalNotifyService.NOTIFICATION_TAG })
        ApprovalNotifyService.answered(context, "quiet-2")
        assertTrue(manager.activeNotifications.none { it.tag == ApprovalNotifyService.NOTIFICATION_TAG })

        MainActivity.isForeground = false
        val loud = Robolectric.buildService(ApprovalNotifyService::class.java).create().get()
        loud.postNotification(approval("loud-2"))
        assertTrue(manager.activeNotifications.any { it.tag == ApprovalNotifyService.NOTIFICATION_TAG })
        ApprovalNotifyService.answered(context, "loud-2")
        assertTrue(manager.activeNotifications.none { it.tag == ApprovalNotifyService.NOTIFICATION_TAG })
    }
}
