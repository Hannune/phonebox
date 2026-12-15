package net.oxog.phonebox.deskpanel

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VoiceEnginesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun idsOf(array: org.json.JSONArray): List<String> = (0 until array.length()).map { array.getJSONObject(it).getString("id") }

    @Test
    fun fiveSttAndThreeTtsEnginesAreListedWithTheExactSpecIds() {
        val json = JSONObject(VoiceEngines.toJson(context))
        val stt = idsOf(json.getJSONArray("stt"))
        val tts = idsOf(json.getJSONArray("tts"))
        assertEquals(listOf("android_builtin", "whisper_tiny", "whisper_base", "whisper_small", "whisper_large_v3_turbo_q5_0"), stt)
        assertEquals(listOf("android_builtin", "supertonic2", "melotts_korean"), tts)
    }

    @Test
    fun melottsKoreanIsNeverAvailable() {
        val json = JSONObject(VoiceEngines.toJson(context))
        val melotts = json.getJSONArray("tts").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }.first { it.getString("id") == "melotts_korean" }
        assertFalse(melotts.getBoolean("available"))
        assertEquals("No official ONNX conversion to run on the phone", melotts.getString("unavailableReason"))
    }

    @Test
    fun selectedReflectsVoiceTtsPrefs() {
        VoiceTtsPrefs.setSttEngineId(context, "whisper_base")
        VoiceTtsPrefs.setTtsEngineId(context, "android_builtin")
        val json = JSONObject(VoiceEngines.toJson(context))
        val selected = json.getJSONObject("selected")
        assertEquals("whisper_base", selected.getString("stt"))
        assertEquals("android_builtin", selected.getString("tts"))
    }

    @Test
    fun supertonic2BytesAreTheSumOfItsFourFiles() {
        val json = JSONObject(VoiceEngines.toJson(context))
        val supertonic2 = json.getJSONArray("tts").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }.first { it.getString("id") == "supertonic2" }
        assertEquals(27_431_318L + 1_521_526L + 132_471_364L + 101_405_066L, supertonic2.getLong("bytes"))
    }

    @Test
    fun modelIdsForSupertonic2IsItsFourUnderlyingFiles() {
        val ids = VoiceEngines.modelIdsFor("tts", "supertonic2")
        assertEquals(
            listOf("supertonic2_text_encoder", "supertonic2_duration_predictor", "supertonic2_vector_estimator", "supertonic2_vocoder"),
            ids,
        )
    }

    @Test
    fun androidBuiltinNeedsNoDownloadAndIsAlwaysSelectable() {
        assertTrue(VoiceEngines.isSelectable(context, "stt", "android_builtin"))
        assertTrue(VoiceEngines.isSelectable(context, "tts", "android_builtin"))
    }

    @Test
    fun aNotYetDownloadedModelIsNotSelectable() {
        assertFalse(VoiceEngines.isSelectable(context, "stt", "whisper_tiny"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23])
class VoiceEnginesApi23Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun supertonic2IsUnavailableBelowApi24() {
        val json = JSONObject(VoiceEngines.toJson(context))
        val supertonic2 = json.getJSONArray("tts").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }.first { it.getString("id") == "supertonic2" }
        assertFalse(supertonic2.getBoolean("available"))
        assertEquals("Needs Android 7.0 or later", supertonic2.getString("unavailableReason"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
class VoiceEnginesApi24Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun supertonic2IsAvailableFromApi24() {
        val json = JSONObject(VoiceEngines.toJson(context))
        val supertonic2 = json.getJSONArray("tts").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }.first { it.getString("id") == "supertonic2" }
        assertTrue(supertonic2.getBoolean("available"))
        assertEquals("", supertonic2.getString("unavailableReason"))
    }
}
