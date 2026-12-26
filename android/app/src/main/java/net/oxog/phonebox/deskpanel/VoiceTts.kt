package net.oxog.phonebox.deskpanel

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One way to turn text into speech on the phone. Selected by id in [VoiceTtsPrefs], built by [createTtsEngine]. */
interface VoiceTtsEngine {
    val id: String

    /** Loads whatever the engine needs (a native TTS instance, an ONNX model...). True once ready to [speak]. */
    fun prepare(): Boolean

    fun speak(utteranceId: String, text: String)
    fun stop()
    fun release()
}

/** `kind` is one of `"start"`, `"done"`, `"error"`. `msToFirstSoundMs` is only meaningful for `"start"`. */
typealias VoiceTtsCallback = (utteranceId: String, kind: String, error: String, engineId: String, msToFirstSoundMs: Long) -> Unit

/**
 * Remembers which speech-to-text/text-to-speech engine the owner picked, in the same `SharedPreferences`
 * ("bridge") that [BridgePrefs] uses for the phone's own switches — but that file is [BridgePrefs]'s, so this
 * object opens it by name itself rather than adding to it.
 */
object VoiceTtsPrefs {
    private const val PREFS_NAME = "bridge"
    private const val KEY_TTS_ENGINE = "voice_tts_engine"
    private const val KEY_STT_ENGINE = "voice_stt_engine"
    const val DEFAULT_ENGINE_ID = "android_builtin"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun ttsEngineId(context: Context): String = prefs(context).getString(KEY_TTS_ENGINE, DEFAULT_ENGINE_ID) ?: DEFAULT_ENGINE_ID

    fun setTtsEngineId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_TTS_ENGINE, id).apply()
    }

    fun sttEngineId(context: Context): String = prefs(context).getString(KEY_STT_ENGINE, DEFAULT_ENGINE_ID) ?: DEFAULT_ENGINE_ID

    fun setSttEngineId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_STT_ENGINE, id).apply()
    }
}

/**
 * The reason the last [createTtsEngine] call returned null, for a caller that wants to show it (the factory's
 * return type itself has no room for a message, since it mirrors a fixed signature several workers call).
 */
object VoiceTtsFactoryError {
    @Volatile var lastReason: String? = null
}

/** Wires [callback] onto whichever concrete engine [engine] is, if any. VoiceTtsEngine itself carries no
 *  callback slot (most callers of [createTtsEngine] don't need one), so each concrete type is handled here
 *  once for every caller that does (MainActivity's own `voiceSpeak` bridge method, [TalkSession]'s hands-free
 *  conversation loop) instead of each writing its own `when`. */
fun wireTtsCallback(engine: VoiceTtsEngine?, callback: VoiceTtsCallback) {
    when (engine) {
        is AndroidTtsEngine -> engine.callback = callback
        is SupertonicTts -> engine.callback = callback
        null -> {}
    }
}

/** Builds the engine for [id], or null (with [VoiceTtsFactoryError.lastReason] set) if [id] is unknown or unusable. */
fun createTtsEngine(context: Context, id: String): VoiceTtsEngine? {
    VoiceTtsFactoryError.lastReason = null
    return when (id) {
        "android_builtin" -> AndroidTtsEngine(context)
        "supertonic2" -> SupertonicTts(context)
        "melotts_korean" -> {
            VoiceTtsFactoryError.lastReason = "No official ONNX conversion to run on the phone"
            null
        }
        else -> {
            VoiceTtsFactoryError.lastReason = "Unknown text-to-speech engine: $id"
            null
        }
    }
}

/** The phone's own `android.speech.tts.TextToSpeech`, in Korean when available. Modeled on [HaVoiceTts]. */
class AndroidTtsEngine(private val context: Context) : VoiceTtsEngine {
    override val id: String = "android_builtin"
    var callback: VoiceTtsCallback = { _, _, _, _, _ -> }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var speakStartNanos = 0L
    private val focusHeld = AtomicBoolean(false)

    private fun takeFocus() { if (focusHeld.compareAndSet(false, true)) AudioFocusGate.acquire(context, AudioFocusGate.Kind.TRANSIENT) }
    private fun dropFocus() { if (focusHeld.compareAndSet(true, false)) AudioFocusGate.release(context) }

    override fun prepare(): Boolean {
        val latch = CountDownLatch(1)
        val ready = AtomicBoolean(false)
        main.post {
            val engine = TextToSpeech(context) { status ->
                ready.set(status == TextToSpeech.SUCCESS)
                if (ready.get()) tts?.let { configure(it) }
                latch.countDown()
            }
            tts = engine
        }
        latch.await(PREPARE_TIMEOUT_SEC, TimeUnit.SECONDS)
        return ready.get() && tts != null
    }

    private fun configure(engine: TextToSpeech) {
        val wanted = listOf(Locale.KOREAN, Locale("ko", "KR"))
        val picked = wanted.firstOrNull { engine.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE }
        val result = if (picked != null) engine.setLanguage(picked) else -1
        if (picked == null || result < 0) engine.setLanguage(Locale.getDefault())
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val ms = (System.nanoTime() - speakStartNanos) / 1_000_000L
                callback(utteranceId.orEmpty(), "start", "", id, ms)
            }
            override fun onDone(utteranceId: String?) {
                dropFocus()
                callback(utteranceId.orEmpty(), "done", "", id, 0L)
            }
            override fun onError(utteranceId: String?) {
                dropFocus()
                callback(utteranceId.orEmpty(), "error", "Text-to-speech error", id, 0L)
            }
        })
    }

    override fun speak(utteranceId: String, text: String) {
        val clean = clipText(text)
        if (clean.isEmpty()) {
            callback(utteranceId, "error", "There is no text to read", id, 0L)
            return
        }
        main.post {
            val engine = tts
            if (engine == null) {
                callback(utteranceId, "error", "Text-to-speech is not ready", id, 0L)
                return@post
            }
            speakStartNanos = System.nanoTime()
            takeFocus()
            if (engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId) != TextToSpeech.SUCCESS) {
                dropFocus()
                callback(utteranceId, "error", "Could not start text-to-speech", id, 0L)
            }
        }
    }

    override fun stop() {
        main.post { tts?.stop(); dropFocus() }
    }

    override fun release() {
        main.post {
            tts?.stop()
            tts?.shutdown()
            tts = null
            dropFocus()
        }
    }

    companion object {
        const val MAX_CHARS = 4000
        private const val PREPARE_TIMEOUT_SEC = 5L

        /** The text actually sent to speech, trimmed and capped at [MAX_CHARS] (same cap as [HaVoiceTts]). */
        fun clipText(text: String): String = text.trim().take(MAX_CHARS)
    }
}
