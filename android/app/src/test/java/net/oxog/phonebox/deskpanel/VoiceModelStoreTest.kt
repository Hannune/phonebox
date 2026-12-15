package net.oxog.phonebox.deskpanel

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VoiceModelStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun modelTableHasAllEightModelsWithUniqueIds() {
        assertEquals(8, VoiceModelStore.MODELS.size)
        assertEquals(8, VoiceModelStore.MODELS.map { it.id }.toSet().size)
        val expectedIds = setOf(
            "whisper_tiny", "whisper_base", "whisper_small", "whisper_large_v3_turbo_q5_0",
            "supertonic2_text_encoder", "supertonic2_duration_predictor",
            "supertonic2_vector_estimator", "supertonic2_vocoder",
        )
        assertEquals(expectedIds, VoiceModelStore.MODELS.map { it.id }.toSet())
    }

    @Test fun wrongSha256MeansTheFileIsNotKept() {
        val dir = VoiceModelStore.baseDir(context)
        val bytes = "not the real model".toByteArray()
        val (ok, error) = VoiceModelStore.storeStream(dir, "fake.bin", ByteArrayInputStream(bytes), bytes.size.toLong(), "0".repeat(64))
        assertFalse(ok)
        assertTrue(error!!.contains("sha256"))
        assertFalse(java.io.File(dir, "fake.bin").exists())
        assertFalse(java.io.File(dir, "fake.bin.part").exists())
    }

    @Test fun matchingSha256KeepsTheFile() {
        val dir = VoiceModelStore.baseDir(context)
        val bytes = "a real model, pretend".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val (ok, error) = VoiceModelStore.storeStream(dir, "real.bin", ByteArrayInputStream(bytes), bytes.size.toLong(), hash)
        assertTrue(ok)
        assertEquals(null, error)
        val kept = java.io.File(dir, "real.bin")
        assertTrue(kept.exists())
        assertEquals(bytes.size.toLong(), kept.length())
    }

    @Test fun deleteRefusesANameNotInTheModelTable() {
        val dir = VoiceModelStore.baseDir(context)
        java.io.File(dir, "whatever.bin").writeText("not a model")
        assertFalse(VoiceModelStore.delete(context, "whatever.bin"))
        assertTrue(java.io.File(dir, "whatever.bin").exists())
    }

    @Test fun cancellingADownloadReportsTheCanceledState() {
        val dir = VoiceModelStore.baseDir(context)
        val bytes = "a real model, pretend".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(true)
        val (ok, error) = VoiceModelStore.storeStream(
            dir, "cancelled.bin", ByteArrayInputStream(bytes), bytes.size.toLong(), hash, cancelled,
        )
        assertFalse(ok)
        assertEquals(VoiceModelStore.STATE_CANCELED, error)
        assertFalse(java.io.File(dir, "cancelled.bin").exists())
        assertFalse(java.io.File(dir, "cancelled.bin.part").exists())
    }

    @Test fun downloadedBytesReadsThePartFileWhileDownloadingAndTheFullFileWhenDone() {
        val dir = VoiceModelStore.baseDir(context)
        val info = VoiceModelStore.MODELS.first { it.id == "whisper_tiny" }
        assertEquals(0L, VoiceModelStore.downloadedBytes(context, info.id))

        java.io.File(dir, info.fileName + ".part").writeBytes(ByteArray(12345))
        assertEquals(12345L, VoiceModelStore.downloadedBytes(context, info.id))

        java.io.File(dir, info.fileName + ".part").delete()
        java.io.File(dir, info.fileName).writeBytes(ByteArray(999))
        assertEquals(999L, VoiceModelStore.downloadedBytes(context, info.id))
    }
}
