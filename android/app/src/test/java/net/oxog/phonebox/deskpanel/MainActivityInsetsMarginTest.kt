package net.oxog.phonebox.deskpanel

import android.graphics.Insets
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The WebView's own rendered page stays clear of the system bars and the keyboard by resizing the view itself
 *  (a margin on it), not by pushing a CSS variable into the page (#1341-style bugs: a widget that forgot to use
 *  the variable). This checks that margin, not the page's DOM, which a unit test cannot see into anyway. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class MainActivityInsetsMarginTest {
    @Test
    fun systemBarsAndKeyboardBecomeAMarginOnTheWebViewItself() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        try {
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            val web = content.getChildAt(0) as WebView

            val insets = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.systemBars(), Insets.of(7, 40, 9, 60))
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 0))
                .build()
            web.dispatchApplyWindowInsets(insets)

            val lp = web.layoutParams as ViewGroup.MarginLayoutParams
            assertEquals("left bar (3-button bar in landscape)", 7, lp.leftMargin)
            assertEquals("status bar", 40, lp.topMargin)
            assertEquals("right bar", 9, lp.rightMargin)
            assertEquals("nav bar, no keyboard up", 60, lp.bottomMargin)

            // The keyboard opening, with the bars unchanged: the bigger of the two wins, so a widget fixed to
            // the bottom of the (now smaller) page ends up right above the keyboard instead of under it.
            val withKeyboard = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.systemBars(), Insets.of(7, 40, 9, 60))
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 420))
                .build()
            web.dispatchApplyWindowInsets(withKeyboard)
            val lpWithKeyboard = web.layoutParams as ViewGroup.MarginLayoutParams
            assertEquals("the keyboard's own inset wins over the shorter nav bar", 420, lpWithKeyboard.bottomMargin)

            // Bars and keyboard both gone (hidden edge-to-edge, today's default): back to no margin at all.
            val none = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.systemBars(), Insets.NONE)
                .setInsets(WindowInsets.Type.ime(), Insets.NONE)
                .build()
            web.dispatchApplyWindowInsets(none)
            val lpNone = web.layoutParams as ViewGroup.MarginLayoutParams
            assertEquals(0, lpNone.leftMargin)
            assertEquals(0, lpNone.topMargin)
            assertEquals(0, lpNone.rightMargin)
            assertEquals(0, lpNone.bottomMargin)
        } finally {
            controller.destroy()
        }
    }
}
