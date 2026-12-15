package net.oxog.phonebox.deskpanel

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VoiceTtsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun unknownEngineIdReturnsNull() {
        assertNull(createTtsEngine(context, "not_a_real_engine"))
        assertTrue(VoiceTtsFactoryError.lastReason!!.isNotEmpty())
    }

    @Test fun melottsKoreanIsUnavailableByDesign() {
        assertNull(createTtsEngine(context, "melotts_korean"))
        assertEquals("No official ONNX conversion to run on the phone", VoiceTtsFactoryError.lastReason)
    }

    @Test fun pickedEngineRoundTripsThroughPrefs() {
        VoiceTtsPrefs.setTtsEngineId(context, "supertonic2")
        assertEquals("supertonic2", VoiceTtsPrefs.ttsEngineId(context))
        VoiceTtsPrefs.setSttEngineId(context, "whisper_base")
        assertEquals("whisper_base", VoiceTtsPrefs.sttEngineId(context))
    }

    @Test fun defaultEngineIsAndroidBuiltinWhenNothingChosenYet() {
        assertEquals("android_builtin", VoiceTtsPrefs.ttsEngineId(context))
        assertEquals("android_builtin", VoiceTtsPrefs.sttEngineId(context))
    }

    @Test fun textOverFourThousandCharsIsClipped() {
        val long = "a".repeat(5000)
        val clipped = AndroidTtsEngine.clipText(long)
        assertEquals(4000, clipped.length)
    }

    @Test fun shortTextIsNotClipped() {
        assertEquals("hello there", AndroidTtsEngine.clipText("  hello there  "))
    }
}
