package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Back (2026-12-25): only an exact "true" from window.onAndroidBack() means the web side closed something. */
class BackShouldLeaveAppTest {
    @Test
    fun trueMeansTheWebSideClosedSomething() {
        assertFalse(backShouldLeaveApp("true"))
    }

    @Test
    fun falseMeansNothingWasLeftToClose() {
        assertTrue(backShouldLeaveApp("false"))
    }

    @Test
    fun nullResultMeansNothingWasLeftToClose() {
        assertTrue(backShouldLeaveApp("null"))
        assertTrue(backShouldLeaveApp(null))
    }

    @Test
    fun anyOtherValueIsTreatedTheSameAsNothingToClose() {
        assertTrue(backShouldLeaveApp("undefined"))
        assertTrue(backShouldLeaveApp(""))
    }
}
