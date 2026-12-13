package net.oxog.phonebox.deskpanel

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** display.showSystemBars defaults to hidden (today's behaviour, and what an agent too old to send the key gets),
 *  and a flip takes effect through hideSystemUi() alone, with no activity restart (#1360-ish, the phone side of it). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class MainActivitySystemBarsTest {
    @Test
    fun systemBarsDefaultToHiddenAndFollowTheFlagImmediately() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val showSystemBars = MainActivity::class.java.getDeclaredField("showSystemBars").apply { isAccessible = true }
            val hideSystemUi = MainActivity::class.java.getDeclaredMethod("hideSystemUi").apply { isAccessible = true }

            assertFalse("default is hidden, matching an agent that never sends the key", showSystemBars.getBoolean(activity))
            assertTrue((activity.window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_FULLSCREEN) != 0)

            showSystemBars.setBoolean(activity, true)
            hideSystemUi.invoke(activity)
            assertEquals(View.SYSTEM_UI_FLAG_LAYOUT_STABLE, activity.window.decorView.systemUiVisibility)

            showSystemBars.setBoolean(activity, false)
            hideSystemUi.invoke(activity)
            assertTrue((activity.window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_FULLSCREEN) != 0)
        } finally {
            controller.destroy()
        }
    }
}
