package net.oxog.phonebox.deskpanel

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Supertonic 2, Supertone's multilingual on-device TTS, run through `onnxruntime-android`.
 *
 * Model and license: https://huggingface.co/Supertone/supertonic-2 — **BigScience Open RAIL-M**, not MIT.
 * The 4 weight files (`text_encoder.onnx`, `duration_predictor.onnx`, `vector_estimator.onnx`,
 * `vocoder.onnx`) are fetched by the phone itself through [VoiceModelStore]; none of them, and none of the
 * two small files below, ship in this app or its source, so this fork does not redistribute the model.
 *
 * Two more files from the same repository, not weights but needed to run it, are fetched the same way
 * (streamed to a `.part` file, kept only once their sha256 matches) into `voice-models/supertonic2-aux/`
 * the first time this engine prepares:
 * - `onnx/unicode_indexer.json` — a 65536-entry table, one per Unicode code point in the Basic Multilingual
 *   Plane, mapping it to the model's internal character id (or -1 if the model has no embedding for it).
 * - `voice_styles/F1.json` — one speaker's style vectors (`style_ttl`, 1x50x256; `style_dp`, 1x8x16); the
 *   model needs *some* style to speak with. F1 was picked as this engine's only, fixed voice.
 *
 * The preprocessing and inference steps below (normalize → wrap in a `<lang>...</lang>` tag → look up each
 * character → run duration predictor → run text encoder → iteratively denoise a random latent with the
 * vector estimator → run the vocoder) follow the official Python reference inference code at
 * https://github.com/supertone-oss-archive/supertonic/blob/main/py/helper.py (that GitHub organization
 * holds the project's archived, discontinued source; see this worker's report for how it was found) and
 * were checked against the 4 ONNX files' actual input/output tensor names via `onnx.load()`.
 */
class SupertonicTts(private val context: Context) : VoiceTtsEngine {
    override val id: String = "supertonic2"
    var callback: VoiceTtsCallback = { _, _, _, _, _ -> }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var stopped = false
    @Volatile private var ready = false
    @Volatile private var lastError: String = ""
    private val focusHeld = AtomicBoolean(false)

    private fun takeFocus() { if (focusHeld.compareAndSet(false, true)) AudioFocusGate.acquire(context, AudioFocusGate.Kind.TRANSIENT) }
    private fun dropFocus() { if (focusHeld.compareAndSet(true, false)) AudioFocusGate.release(context) }

    private var env: OrtEnvironment? = null
    private var durationSession: OrtSession? = null
    private var textEncoderSession: OrtSession? = null
    private var vectorEstimatorSession: OrtSession? = null
    private var vocoderSession: OrtSession? = null
    private var unicodeIndexer: IntArray? = null
    private var styleTtl: FloatArray? = null // flattened [1, 50, 256]
    private var styleDp: FloatArray? = null // flattened [1, 8, 16]
    private var audioTrack: AudioTrack? = null

    /** Why [prepare] returned false, for the settings screen. Empty once prepared. */
    fun lastPrepareError(): String = lastError

    override fun prepare(): Boolean {
        if (ready) return true
        val weightPaths = WEIGHT_MODEL_IDS.map { modelId ->
            VoiceModelStore.pathFor(context, modelId)?.takeIf { it.exists() }
                ?: run { lastError = "Download the model first: $modelId"; return false }
        }
        val auxDir = File(VoiceModelStore.baseDir(context), AUX_SUBDIR).apply { if (!exists()) mkdirs() }
        if (!ensureAuxFile(auxDir, UNICODE_INDEXER_FILE, UNICODE_INDEXER_URL, UNICODE_INDEXER_BYTES, UNICODE_INDEXER_SHA256)) return false
        if (!ensureAuxFile(auxDir, VOICE_STYLE_FILE, VOICE_STYLE_URL, VOICE_STYLE_BYTES, VOICE_STYLE_SHA256)) return false

        return try {
            unicodeIndexer = loadUnicodeIndexer(File(auxDir, UNICODE_INDEXER_FILE))
            val (ttl, dp) = loadVoiceStyle(File(auxDir, VOICE_STYLE_FILE))
            styleTtl = ttl
            styleDp = dp
            val environment = OrtEnvironment.getEnvironment()
            env = environment
            val opts = OrtSession.SessionOptions()
            durationSession = environment.createSession(weightPaths[0].absolutePath, opts)
            textEncoderSession = environment.createSession(weightPaths[1].absolutePath, opts)
            vectorEstimatorSession = environment.createSession(weightPaths[2].absolutePath, opts)
            vocoderSession = environment.createSession(weightPaths[3].absolutePath, opts)
            ready = true
            true
        } catch (e: Exception) {
            lastError = "Could not load the Supertonic 2 model: ${e.message}"
            release()
            false
        }
    }

    /** Downloads [name] into [dir] from [url] if not already there, blocking until done (or failed). */
    private fun ensureAuxFile(dir: File, name: String, url: String, bytes: Long, sha256: String): Boolean {
        val file = File(dir, name)
        if (file.exists()) return true
        val latch = CountDownLatch(1)
        var ok = false
        VoiceModelStore.downloadFile(context, "supertonic2-aux-$name", name, url, bytes, sha256, dir = dir,
            onProgress = { _, _, _ -> },
            onResult = { _, success, error -> ok = success; if (!success) lastError = error ?: "Download failed"; latch.countDown() })
        latch.await(DOWNLOAD_TIMEOUT_SEC, TimeUnit.SECONDS)
        return ok
    }

    override fun speak(utteranceId: String, text: String) {
        if (!ready) {
            callback(utteranceId, "error", "Supertonic 2 is not ready", id, 0L)
            return
        }
        val clean = text.trim()
        if (clean.isEmpty()) {
            callback(utteranceId, "error", "There is no text to read", id, 0L)
            return
        }
        stopped = false
        val startNanos = System.nanoTime()
        worker.execute {
            try {
                val wav = synthesize(clean)
                if (stopped) return@execute
                val ms = (System.nanoTime() - startNanos) / 1_000_000L
                takeFocus()
                main.post { callback(utteranceId, "start", "", id, ms) }
                playAndWaitUnlessStopped(wav)
                dropFocus()
                if (!stopped) main.post { callback(utteranceId, "done", "", id, 0L) }
            } catch (e: Exception) {
                dropFocus()
                if (!stopped) main.post { callback(utteranceId, "error", e.message ?: "Supertonic 2 synthesis error", id, 0L) }
            }
        }
    }

    private fun synthesize(text: String): FloatArray {
        val indexer = unicodeIndexer ?: throw IllegalStateException("Not ready")
        val ttl = styleTtl ?: throw IllegalStateException("Not ready")
        val dp = styleDp ?: throw IllegalStateException("Not ready")
        val environment = env ?: throw IllegalStateException("Not ready")

        val processed = preprocessText(text, LANG)
        val textIds = LongArray(processed.length) { i ->
            val codePoint = processed[i].code
            (if (codePoint < indexer.size) indexer[codePoint] else -1).toLong()
        }
        val textLen = textIds.size
        val textMask = FloatArray(textLen) { 1f }

        val textIdsTensor = OnnxTensor.createTensor(environment, arrayOf(textIds))
        val textMaskTensor = OnnxTensor.createTensor(environment, reshape3d(textMask, 1, 1, textLen))
        val styleDpTensor = OnnxTensor.createTensor(environment, reshape3d(dp, 1, 8, 16))
        val styleTtlTensor = OnnxTensor.createTensor(environment, reshape3d(ttl, 1, 50, 256))

        val durationArray: FloatArray
        try {
            durationSession!!.run(mapOf("text_ids" to textIdsTensor, "style_dp" to styleDpTensor, "text_mask" to textMaskTensor)).use { result ->
                durationArray = tensorFloats(result.get(0).value)
            }
        } finally {
            styleDpTensor.close()
        }
        val durationSeconds = (durationArray.firstOrNull() ?: 0f) / SPEED

        val textEmbFlat: FloatArray
        try {
            textEncoderSession!!.run(mapOf("text_ids" to textIdsTensor, "style_ttl" to styleTtlTensor, "text_mask" to textMaskTensor)).use { result ->
                textEmbFlat = tensorFloats(result.get(0).value)
            }
        } finally {
            textIdsTensor.close()
            textMaskTensor.close()
        }

        val sampleRate = SAMPLE_RATE
        val chunkSize = BASE_CHUNK_SIZE * CHUNK_COMPRESS_FACTOR
        val latentDim = LATENT_DIM * CHUNK_COMPRESS_FACTOR
        val wavLenMax = durationSeconds * sampleRate
        val latentLen = ceil(wavLenMax / chunkSize).toInt().coerceAtLeast(1)
        val latentMask = FloatArray(latentLen) { 1f }

        var xt = FloatArray(latentDim * latentLen) { gaussian() }
        for (step in 0 until TOTAL_STEP) {
            if (stopped) return FloatArray(0)
            val noisyLatentTensor = OnnxTensor.createTensor(environment, reshape3d(xt, 1, latentDim, latentLen))
            val textEmbTensor = OnnxTensor.createTensor(environment, reshape3d(textEmbFlat, 1, 256, textLen))
            val latentMaskTensor = OnnxTensor.createTensor(environment, reshape3d(latentMask, 1, 1, latentLen))
            val textMaskTensor2 = OnnxTensor.createTensor(environment, reshape3d(textMask, 1, 1, textLen))
            val currentStepTensor = OnnxTensor.createTensor(environment, floatArrayOf(step.toFloat()))
            val totalStepTensor = OnnxTensor.createTensor(environment, floatArrayOf(TOTAL_STEP.toFloat()))
            try {
                vectorEstimatorSession!!.run(
                    mapOf(
                        "noisy_latent" to noisyLatentTensor,
                        "text_emb" to textEmbTensor,
                        "style_ttl" to styleTtlTensor,
                        "latent_mask" to latentMaskTensor,
                        "text_mask" to textMaskTensor2,
                        "current_step" to currentStepTensor,
                        "total_step" to totalStepTensor,
                    ),
                ).use { result -> xt = tensorFloats(result.get(0).value) }
            } finally {
                noisyLatentTensor.close(); textEmbTensor.close(); latentMaskTensor.close()
                textMaskTensor2.close(); currentStepTensor.close(); totalStepTensor.close()
            }
        }
        styleTtlTensor.close()

        val latentTensor = OnnxTensor.createTensor(environment, reshape3d(xt, 1, latentDim, latentLen))
        val wav: FloatArray
        try {
            vocoderSession!!.run(mapOf("latent" to latentTensor)).use { result -> wav = tensorFloats(result.get(0).value) }
        } finally {
            latentTensor.close()
        }
        val trimmedLen = (sampleRate * durationSeconds).toInt().coerceIn(0, wav.size)
        return wav.copyOf(trimmedLen)
    }

    private fun playAndWaitUnlessStopped(wav: FloatArray) {
        if (wav.isEmpty()) return
        // AudioTrack.Builder needs API 23; below that, build the same static-mode track the old constructor way.
        val track = if (Build.VERSION.SDK_INT >= 23) {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(wav.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(AudioManager.STREAM_MUSIC, SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, wav.size * 2, AudioTrack.MODE_STATIC)
        }
        audioTrack = track
        val pcm = ShortArray(wav.size) { i -> (wav[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort() }
        track.write(pcm, 0, pcm.size)
        track.play()
        val durationMs = (wav.size.toDouble() / SAMPLE_RATE * 1000.0).toLong()
        val deadline = System.nanoTime() + durationMs * 1_000_000L
        while (!stopped && System.nanoTime() < deadline) Thread.sleep(20)
        track.stop()
        track.release()
        audioTrack = null
    }

    override fun stop() {
        stopped = true
        audioTrack?.let { try { it.stop() } catch (_: Exception) {} }
        dropFocus()
    }

    override fun release() {
        stop()
        dropFocus()
        worker.execute {
            durationSession?.close(); textEncoderSession?.close()
            vectorEstimatorSession?.close(); vocoderSession?.close()
            durationSession = null; textEncoderSession = null; vectorEstimatorSession = null; vocoderSession = null
            env = null
            ready = false
        }
    }

    companion object {
        private const val LANG = "ko"
        private const val SAMPLE_RATE = 44100
        private const val BASE_CHUNK_SIZE = 512
        private const val CHUNK_COMPRESS_FACTOR = 6
        private const val LATENT_DIM = 24
        private const val TOTAL_STEP = 8
        private const val SPEED = 1.05f
        private const val DOWNLOAD_TIMEOUT_SEC = 120L
        private const val AUX_SUBDIR = "supertonic2-aux"

        private val WEIGHT_MODEL_IDS = listOf(
            "supertonic2_duration_predictor", "supertonic2_text_encoder",
            "supertonic2_vector_estimator", "supertonic2_vocoder",
        )

        const val UNICODE_INDEXER_FILE = "unicode_indexer.json"
        const val UNICODE_INDEXER_URL = "https://huggingface.co/Supertone/supertonic-2/resolve/main/onnx/unicode_indexer.json"
        const val UNICODE_INDEXER_BYTES = 262_196L
        const val UNICODE_INDEXER_SHA256 = "b7662a73a0703f43b97c0f2e089f8e8325e26f5d841aca393b5a54c509c92df"

        const val VOICE_STYLE_FILE = "voice-style-F1.json"
        const val VOICE_STYLE_URL = "https://huggingface.co/Supertone/supertonic-2/resolve/main/voice_styles/F1.json"
        const val VOICE_STYLE_BYTES = 420_050L
        const val VOICE_STYLE_SHA256 = "6106950ebeb8a5da29ea22075f605db659cd07dbc288a68292543d9129aa250"

        /** Matches the official preprocessor (`UnicodeProcessor._preprocess_text` in the reference `helper.py`). */
        fun preprocessText(text: String, lang: String): String {
            var t = Normalizer.normalize(text, Normalizer.Form.NFKD)
            t = t.replace(Regex("[\\u0001f600-\\u0001f64f\\u0001f300-\\u0001f5ff\\u0001f680-\\u0001f6ff\\u0001f700-\\u0001f77f\\u0001f780-\\u0001f7ff\\u0001f800-\\u0001f8ff\\u0001f900-\\u0001f9ff\\u0001fa00-\\u0001fa6f\\u0001fa70-\\u0001faff\\u2600-\\u26ff\\u2700-\\u27bf\\u0001f1e6-\\u0001f1ff]+"), "")
            val replacements = mapOf(
                "–" to "-", "‑" to "-", "—" to "-", "_" to " ",
                "“" to "\"", "”" to "\"", "‘" to "'", "’" to "'",
                "´" to "'", "`" to "'", "[" to " ", "]" to " ", "|" to " ",
                "/" to " ", "#" to " ", "→" to " ", "←" to " ",
            )
            for ((k, v) in replacements) t = t.replace(k, v)
            t = t.replace(Regex("[♥☆♡©\\\\]"), "")
            val exprReplacements = mapOf("@" to " at ", "e.g.," to "for example, ", "i.e.," to "that is, ")
            for ((k, v) in exprReplacements) t = t.replace(k, v)
            t = t.replace(Regex(" ,"), ",").replace(Regex(" \\."), ".").replace(Regex(" !"), "!")
                .replace(Regex(" \\?"), "?").replace(Regex(" ;"), ";").replace(Regex(" :"), ":").replace(Regex(" '"), "'")
            while (t.contains("\"\"")) t = t.replace("\"\"", "\"")
            while (t.contains("''")) t = t.replace("''", "'")
            while (t.contains("``")) t = t.replace("``", "`")
            t = t.replace(Regex("\\s+"), " ").trim()
            if (!Regex("[.!?;:,'\")\\]}…。」』】〉》›»]$").containsMatchIn(t.takeLast(1))) t += "."
            return "<$lang>$t</$lang>"
        }

        /** Standard-normal sample (Box-Muller), standing in for `np.random.randn` for the noisy start latent. */
        private fun gaussian(): Float {
            val u1 = Random.nextDouble().coerceAtLeast(1e-9)
            val u2 = Random.nextDouble()
            return (sqrt(-2.0 * ln(u1)) * cos(2.0 * Math.PI * u2)).toFloat()
        }

        private fun reshape3d(flat: FloatArray, d0: Int, d1: Int, d2: Int): Array<Array<FloatArray>> =
            Array(d0) { i -> Array(d1) { j -> FloatArray(d2) { k -> flat[(i * d1 + j) * d2 + k] } } }

        private fun tensorFloats(value: Any?): FloatArray {
            val out = ArrayList<Float>()
            fun walk(v: Any?) {
                when (v) {
                    is FloatArray -> for (f in v) out.add(f)
                    is Array<*> -> for (e in v) walk(e)
                    is Float -> out.add(v)
                    else -> {}
                }
            }
            walk(value)
            return out.toFloatArray()
        }

        private fun loadUnicodeIndexer(file: File): IntArray {
            val array = JSONArray(file.readText())
            return IntArray(array.length()) { array.getInt(it) }
        }

        private fun loadVoiceStyle(file: File): Pair<FloatArray, FloatArray> {
            val root = JSONObject(file.readText())
            fun flatten(node: JSONObject): FloatArray {
                val out = ArrayList<Float>()
                fun walk(v: Any) {
                    when (v) {
                        is JSONArray -> for (i in 0 until v.length()) walk(v.get(i))
                        is Number -> out.add(v.toFloat())
                        else -> {}
                    }
                }
                walk(node.getJSONArray("data"))
                return out.toFloatArray()
            }
            return flatten(root.getJSONObject("style_ttl")) to flatten(root.getJSONObject("style_dp"))
        }
    }
}
