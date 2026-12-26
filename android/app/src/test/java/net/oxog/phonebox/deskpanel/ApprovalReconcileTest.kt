package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ApprovalNotifyService.reconcile]: a pure comparison between what the server says is open and what the
 *  notification tray actually shows right now, with no Android dependency (2026-12-25, found after a notification
 *  stayed even though it had already been answered). */
class ApprovalReconcileTest {
    @Test
    fun newOpenCardIsShown() {
        val (toShow, toCancel) = ApprovalNotifyService.reconcile(setOf("a"), emptySet())
        assertEquals(listOf("a"), toShow)
        assertTrue(toCancel.isEmpty())
    }

    @Test
    fun cardGoneFromServerIsCancelled() {
        // missed "approval-done" (the stream was down) or the service forgot it ever shown it (process restarted):
        // either way, something on screen the server no longer lists must go.
        val (toShow, toCancel) = ApprovalNotifyService.reconcile(emptySet(), setOf("a"))
        assertTrue(toShow.isEmpty())
        assertEquals(listOf("a"), toCancel)
    }

    @Test
    fun matchingCardIsLeftAlone() {
        val (toShow, toCancel) = ApprovalNotifyService.reconcile(setOf("a"), setOf("a"))
        assertTrue(toShow.isEmpty())
        assertTrue(toCancel.isEmpty())
    }

    @Test
    fun mixOfNewGoneAndMatching() {
        val (toShow, toCancel) = ApprovalNotifyService.reconcile(setOf("a", "b"), setOf("b", "c"))
        assertEquals(listOf("a"), toShow)
        assertEquals(listOf("c"), toCancel)
    }

    @Test
    fun bothEmptyDoesNothing() {
        val (toShow, toCancel) = ApprovalNotifyService.reconcile(emptySet(), emptySet())
        assertTrue(toShow.isEmpty())
        assertTrue(toCancel.isEmpty())
    }

    // reconcileWithServer() does not call reconcile() with the raw tray alone as the second argument any more: it
    // passes (tray ∪ persisted notifiedIds ∪ recentlyAnswered) so a card dismissed (not answered) while still open,
    // or answered a moment before a fetch already in flight returns, is not shown again (2026-12-25 second round,
    // stale/repeat alerts still showing up after the first round's fix).

    @Test
    fun dismissedButStillOpenCardIsNotReshown() {
        // "a" was swiped away: gone from the tray, but the persisted notifiedIds (passed in here as part of the
        // second argument, standing in for the tray ∪ notifiedIds ∪ recentlyAnswered union) still remembers it.
        val (toShow, toCancel) = ApprovalNotifyService.reconcile(setOf("a"), setOf("a"))
        assertTrue(toShow.isEmpty())
        assertTrue(toCancel.isEmpty())
    }

    @Test
    fun recentlyAnsweredCardIsNotReshownEvenIfTheFetchStillListsIt() {
        // the fetch for "a" started before the app's own answer was accepted, so the server list it returned still
        // has "a" open; recentlyAnswered (folded into the second argument the same way) keeps it from popping back.
        val (toShow, toCancel) = ApprovalNotifyService.reconcile(setOf("a", "b"), setOf("a"))
        assertEquals(listOf("b"), toShow)
        assertTrue(toCancel.isEmpty())
    }
}

/** [ApprovalNotifyService.timeoutAfterOrNull]: a no-limit card's notification (2026-12-25, "just leave it
 *  open") must not silently vanish from the tray after a day the way a real, short timeout's notification does. */
class ApprovalNotifyTimeoutTest {
    @Test
    fun ordinaryUpcomingExpiryGetsATimeout() {
        val remaining = ApprovalNotifyService.timeoutAfterOrNull(expiresAt = 1_000_000 + 90_000, now = 1_000_000)
        assertEquals(90_000L + 10_000L, remaining) // + CLOCK_SKEW_GRACE_MS
    }

    @Test
    fun noLimitCardTenYearsOutGetsNoTimeout() {
        val tenYearsMs = 10L * 365 * 24 * 3600 * 1000
        assertEquals(null, ApprovalNotifyService.timeoutAfterOrNull(expiresAt = 1_000_000 + tenYearsMs, now = 1_000_000))
    }

    @Test
    fun missingExpiresAtGetsNoTimeout() {
        assertEquals(null, ApprovalNotifyService.timeoutAfterOrNull(expiresAt = 0, now = 1_000_000))
    }

    @Test
    fun alreadyPastExpiryGetsNoTimeout() {
        // still posted (the caller does that regardless), just with no further countdown of its own
        assertEquals(null, ApprovalNotifyService.timeoutAfterOrNull(expiresAt = 500, now = 1_000_000))
    }
}
