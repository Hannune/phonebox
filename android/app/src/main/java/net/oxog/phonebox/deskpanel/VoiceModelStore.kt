package net.oxog.phonebox.deskpanel

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads and keeps the voice model files (speech-to-text and text-to-speech) in the app's own
 * folder (`filesDir/voice-models/`), never on external storage. Both the dictation worker and the
 * speech workers share this: the model table below lists every file either one needs.
 */
object VoiceModelStore {
    /** [downloadFile]/[storeStream]'s error string for a cancelled download; callers compare against this
     *  instead of the literal so the two sides can never drift apart. */
    const val STATE_CANCELED = "canceled"

    data class ModelInfo(
        val id: String,
        val fileName: String,
        val url: String,
        val bytes: Long,
        val sha256: String,
    )

    /** The 8 downloadable models (4 speech-to-text, 4 text-to-speech). `android_builtin` needs none of these. */
    val MODELS: List<ModelInfo> = listOf(
        ModelInfo(
            "whisper_tiny", "ggml-tiny.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin",
            77_691_713L, "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21",
        ),
        ModelInfo(
            "whisper_base", "ggml-base.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin",
            147_951_465L, "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe",
        ),
        ModelInfo(
            "whisper_small", "ggml-small.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.bin",
            487_601_967L, "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b",
        ),
        ModelInfo(
            "whisper_large_v3_turbo_q5_0", "ggml-large-v3-turbo-q5_0.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin",
            574_041_195L, "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2",
        ),
        ModelInfo(
            "supertonic2_text_encoder", "supertonic2-text_encoder.onnx",
            "https://huggingface.co/Supertone/supertonic-2/resolve/main/onnx/text_encoder.onnx",
            27_431_318L, "dd5f535ed629f7df86071043e15f541ce1b2ab7f1bdbce4c7892b307bca79fa3",
        ),
        ModelInfo(
            "supertonic2_duration_predictor", "supertonic2-duration_predictor.onnx",
            "https://huggingface.co/Supertone/supertonic-2/resolve/main/onnx/duration_predictor.onnx",
            1_521_526L, "6d556b3691165c364be91dc0bd894656b5949f5acd2750d8ec2f954010845011",
        ),
        ModelInfo(
            "supertonic2_vector_estimator", "supertonic2-vector_estimator.onnx",
            "https://huggingface.co/Supertone/supertonic-2/resolve/main/onnx/vector_estimator.onnx",
            132_471_364L, "105e9d66fd8756876b210a6b4aa03fc393b1eaca3a8dadcc8d9a3bc785c86a35",
        ),
        ModelInfo(
            "supertonic2_vocoder", "supertonic2-vocoder.onnx",
            "https://huggingface.co/Supertone/supertonic-2/resolve/main/onnx/vocoder.onnx",
            101_405_066L, "19bd51f47a186069c752403518a40f7ea4c647455056d2511f7249691ecddf7c",
        ),
    )

    private val executor = Executors.newCachedThreadPool()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    fun baseDir(context: Context): File {
        val dir = File(context.filesDir, "voice-models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun fileFor(context: Context, fileName: String): File = File(baseDir(context), fileName)

    fun modelInfo(id: String): ModelInfo? = MODELS.find { it.id == id }

    fun pathFor(context: Context, id: String): File? = modelInfo(id)?.let { fileFor(context, it.fileName) }

    fun isDownloaded(context: Context, id: String): Boolean = pathFor(context, id)?.exists() == true

    /** Bytes received so far: the full file's size if done, the `.part` file's size while downloading, else 0. */
    fun downloadedBytes(context: Context, id: String): Long {
        val info = modelInfo(id) ?: return 0
        val done = fileFor(context, info.fileName)
        if (done.exists()) return done.length()
        val part = File(baseDir(context), info.fileName + ".part")
        return if (part.exists()) part.length() else 0
    }

    /** Starts downloading model [id] in the background. Progress and the result both come through [onProgress]/[onResult]. */
    fun download(
        context: Context,
        id: String,
        onProgress: (id: String, receivedBytes: Long, totalBytes: Long) -> Unit,
        onResult: (id: String, ok: Boolean, error: String?) -> Unit,
    ) {
        val info = modelInfo(id)
        if (info == null) {
            onResult(id, false, "Unknown model: $id")
            return
        }
        downloadFile(context, id, info.fileName, info.url, info.bytes, info.sha256, onProgress, onResult)
    }

    /**
     * The generic worker behind [download]: any caller (including a TTS engine that needs a file not in
     * [MODELS], such as Supertonic 2's small preprocessing tables) can use this with its own id/name/url/hash.
     */
    fun downloadFile(
        context: Context,
        id: String,
        fileName: String,
        url: String,
        expectedBytes: Long,
        sha256: String,
        onProgress: (id: String, receivedBytes: Long, totalBytes: Long) -> Unit,
        onResult: (id: String, ok: Boolean, error: String?) -> Unit,
        dir: File = baseDir(context),
    ) {
        val cancelled = AtomicBoolean(false)
        cancelFlags[id] = cancelled
        executor.execute {
            val (ok, error) = try {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                }
                connection.connect()
                try {
                    if (connection.responseCode !in 200..299) {
                        false to "Download failed (HTTP ${connection.responseCode})"
                    } else {
                        connection.inputStream.use { input ->
                            storeStream(dir, fileName, input, expectedBytes, sha256, cancelled) { received, total ->
                                onProgress(id, received, total)
                            }
                        }
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (e: IOException) {
                File(dir, "$fileName.part").delete()
                false to (e.message ?: "Download error")
            } catch (e: SecurityException) {
                File(dir, "$fileName.part").delete()
                false to (e.message ?: "Download error")
            } finally {
                cancelFlags.remove(id)
            }
            onResult(id, ok, error)
        }
    }

    /**
     * Writes [input] to `fileName.part` under [dir], checked against [sha256] once the whole stream is read:
     * kept as [fileName] only when the hash matches, deleted otherwise. Takes a plain [InputStream] (not a
     * URL) so a unit test can pass a fake one without reaching the network.
     */
    internal fun storeStream(
        dir: File,
        fileName: String,
        input: InputStream,
        expectedBytes: Long,
        sha256: String,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (received: Long, total: Long) -> Unit = { _, _ -> },
    ): Pair<Boolean, String?> {
        val dest = File(dir, fileName)
        val part = File(dir, "$fileName.part")
        val digest = MessageDigest.getInstance("SHA-256")
        part.outputStream().use { output -> copyWithProgress(input, output, digest, expectedBytes, cancelled, onProgress) }
        if (cancelled.get()) {
            part.delete()
            return false to STATE_CANCELED
        }
        val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualHash.equals(sha256, ignoreCase = true)) {
            part.delete()
            return false to "The downloaded file's sha256 does not match"
        }
        if (dest.exists()) dest.delete()
        return if (part.renameTo(dest)) true to null else false to "Could not save the file"
    }

    private fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        digest: MessageDigest,
        totalBytes: Long,
        cancelled: AtomicBoolean,
        onProgress: (received: Long, total: Long) -> Unit,
    ) {
        val buffer = ByteArray(64 * 1024)
        var received = 0L
        var lastCallbackAt = System.nanoTime()
        var lastCallbackBytes = 0L
        while (!cancelled.get()) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            digest.update(buffer, 0, n)
            received += n
            val now = System.nanoTime()
            if (now - lastCallbackAt >= 500_000_000L || received - lastCallbackBytes >= 1_000_000L) {
                onProgress(received, totalBytes)
                lastCallbackAt = now
                lastCallbackBytes = received
            }
        }
        onProgress(received, totalBytes)
    }

    /** Stops a download started by [download] or [downloadFile] with this same [id], if one is running. */
    fun cancelDownload(id: String) {
        cancelFlags[id]?.set(true)
    }

    /** Deletes a downloaded model file. Only an [id] listed in [MODELS] can be removed this way. */
    fun delete(context: Context, id: String): Boolean {
        val info = modelInfo(id) ?: return false
        val file = fileFor(context, info.fileName)
        val part = File(baseDir(context), info.fileName + ".part")
        var removed = false
        if (file.exists()) removed = file.delete() || removed
        if (part.exists()) removed = part.delete() || removed
        return removed
    }
}
