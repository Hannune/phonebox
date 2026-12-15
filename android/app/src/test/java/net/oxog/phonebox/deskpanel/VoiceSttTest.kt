package net.oxog.phonebox.deskpanel

import android.app.Activity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VoiceSttTest {
    private val activity: Activity get() = Robolectric.buildActivity(Activity::class.java).get()

    @Test
    fun unknownEngineIdReturnsNull() {
        val engine = createSttEngine(activity, "not_a_real_engine") { _, _, _, _, _, _ -> }
        assertNull(engine)
        assertTrue(VoiceSttFactoryError.lastReason!!.isNotEmpty())
    }

    @Test
    fun androidBuiltinTranscribeFileAlwaysFailsWithTheFixedMessage() {
        var reported: String? = null
        val engine = AndroidSpeechSttEngine(activity) { _, kind, _, error, _, _ -> if (kind == "error") reported = error }
        val ok = engine.transcribeFile("1", File("/does/not/matter"))
        assertFalse(ok)
        assertEquals("The phone's built-in speech recognition cannot be fed a test audio file", reported)
    }

}

/** No Robolectric here (unlike [VoiceSttTest] above): plain JVM, so it isn't blocked by the android-all jar 429. */
class WhisperSttWavReaderTest {
    @Test
    fun wavHeaderReadingRejectsAnySampleRateOtherThan16000() {
        val wav = writeWav(sampleRate = 44100, mono = true)
        val error = runCatching { WhisperStt.readWavMono16k(wav) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("16000"))
    }

    @Test
    fun wavHeaderReadingRejectsStereo() {
        val wav = writeWav(sampleRate = 16000, mono = false)
        val error = runCatching { WhisperStt.readWavMono16k(wav) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun wavHeaderReadingAcceptsSixteenKhzMonoAndConvertsSamplesToFloats() {
        val wav = writeWav(sampleRate = 16000, mono = true, samples = shortArrayOf(0, 16384, -16384, 32767))
        val floats = WhisperStt.readWavMono16k(wav)
        assertEquals(4, floats.size)
        assertEquals(0f, floats[0], 0.001f)
        assertEquals(0.5f, floats[1], 0.001f)
        assertEquals(-0.5f, floats[2], 0.001f)
    }

    /** A minimal 44-byte-header PCM WAV, enough for [WhisperStt.readWavMono16k]'s own reader. */
    private fun writeWav(sampleRate: Int, mono: Boolean, samples: ShortArray = shortArrayOf(0, 0, 0, 0)): File {
        val channels = if (mono) 1 else 2
        val bitsPerSample = 16
        val dataBytes = samples.size * 2
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val file = File.createTempFile("voice-stt-test", ".wav")
        file.deleteOnExit()
        java.io.RandomAccessFile(file, "rw").use { raf ->
            val bb = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray(Charsets.US_ASCII))
            bb.putInt(36 + dataBytes)
            bb.put("WAVE".toByteArray(Charsets.US_ASCII))
            bb.put("fmt ".toByteArray(Charsets.US_ASCII))
            bb.putInt(16)
            bb.putShort(1) // PCM
            bb.putShort(channels.toShort())
            bb.putInt(sampleRate)
            bb.putInt(byteRate)
            bb.putShort(blockAlign.toShort())
            bb.putShort(bitsPerSample.toShort())
            bb.put("data".toByteArray(Charsets.US_ASCII))
            bb.putInt(dataBytes)
            raf.write(bb.array())
            val db = java.nio.ByteBuffer.allocate(dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            samples.forEach { db.putShort(it) }
            raf.write(db.array())
        }
        return file
    }
}
