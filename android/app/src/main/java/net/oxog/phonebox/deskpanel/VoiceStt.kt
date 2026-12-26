package net.oxog.phonebox.deskpanel

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File

/** One way to turn speech into text on the phone. Selected by id in [VoiceTtsPrefs.sttEngineId], built by [createSttEngine]. */
interface VoiceSttEngine {
    val id: String

    /** Loads whatever the engine needs (a model file, a recognizer instance...). True once ready to [start]. */
    fun prepare(): Boolean

    fun start(sessionId: String)

    /** The button was released: speech is over, so the engine should deliver its final text soon. */
    fun stop(sessionId: String)

    fun cancel(sessionId: String)

    /** Test-only path: recognizes [file] instead of the microphone. True if this engine can do that at all. */
    fun transcribeFile(sessionId: String, file: File): Boolean

    fun release()
}

/** `kind` is one of `"started"`, `"partial"`, `"final"`, `"error"`. `ms` (recognition time) is only meaningful for `"final"`. */
typealias VoiceSttCallback = (sessionId: String, kind: String, text: String, error: String, engineId: String, ms: Long) -> Unit

/** The reason the last [createSttEngine] call returned null, mirroring [VoiceTtsFactoryError]. */
object VoiceSttFactoryError {
    @Volatile var lastReason: String? = null
}

/** Builds the engine for [id], or null (with [VoiceSttFactoryError.lastReason] set) if [id] is unknown. */
fun createSttEngine(context: Activity, id: String, callback: VoiceSttCallback): VoiceSttEngine? {
    VoiceSttFactoryError.lastReason = null
    return when (id) {
        "android_builtin" -> AndroidSpeechSttEngine(context, callback)
        "whisper_tiny", "whisper_base", "whisper_small", "whisper_large_v3_turbo_q5_0" -> WhisperStt(context, id, callback)
        else -> {
            VoiceSttFactoryError.lastReason = "Unknown speech-to-text engine: $id"
            null
        }
    }
}

/**
 * The phone's own `SpeechRecognizer`, fixed to Korean (`ko-KR`). Modeled on [Dictation] (not reused directly:
 * that class is shared with the existing dictate/ha-voice widgets and must not change shape for them), with the
 * same on-device-above-API-31 rule (`Dictation.kt:86-93`).
 */
class AndroidSpeechSttEngine(
    private val activity: Activity,
    private val callback: VoiceSttCallback,
) : VoiceSttEngine {
    override val id: String = "android_builtin"
    /** sttspeed test build only (2026-12-19): lets the test screen time onRmsChanged/onEndOfSpeech without
     * adding a new [VoiceSttCallback] kind that every other caller would have to ignore. Null (no-op) otherwise. */
    var onRmsChanged: ((Float) -> Unit)? = null
    var onEndOfSpeechAt: ((Long) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var activeSession: String? = null
    private var waitingForPermission: String? = null
    private var focusHeld = false
    private val timeLimit = Runnable { recognizer?.stopListening() }

    override fun prepare(): Boolean = SpeechRecognizer.isRecognitionAvailable(activity)

    override fun start(sessionId: String) {
        main.post {
            if (!granted()) {
                val asking = waitingForPermission != null
                waitingForPermission = sessionId
                if (!asking) activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST)
                return@post
            }
            begin(sessionId)
        }
    }

    /** From MainActivity.onRequestPermissionsResult, for [PERMISSION_REQUEST]. */
    fun onPermission(granted: Boolean) {
        val sessionId = waitingForPermission ?: return
        waitingForPermission = null
        if (granted) begin(sessionId) else callback(sessionId, "error", "", "Microphone permission was not granted", id, 0L)
    }

    private fun granted() = Build.VERSION.SDK_INT < 23 ||
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun begin(sessionId: String) {
        if (recognizer != null) end()
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            callback(sessionId, "error", "", "Speech recognition is not available", id, 0L)
            return
        }
        val onDevice = Build.VERSION.SDK_INT >= 31
        val r = try {
            if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(activity) else SpeechRecognizer.createSpeechRecognizer(activity)
        } catch (_: UnsupportedOperationException) {
            callback(sessionId, "error", "", "On-device speech recognition is not available", id, 0L)
            return
        }
        recognizer = r
        activeSession = sessionId
        if (!focusHeld) { AudioFocusGate.acquire(activity, AudioFocusGate.Kind.EXCLUSIVE); focusHeld = true }
        val startedAt = System.nanoTime()
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = callback(sessionId, "started", "", "", id, 0L)
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { onRmsChanged?.invoke(rmsdB) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { onEndOfSpeechAt?.invoke(SystemClock.elapsedRealtime()) }
            override fun onError(error: Int) {
                if (activeSession == sessionId) end()
                callback(sessionId, "error", "", "Speech recognition error: $error", id, 0L)
            }
            override fun onResults(results: Bundle?) {
                val ms = (System.nanoTime() - startedAt) / 1_000_000L
                if (activeSession == sessionId) end()
                callback(sessionId, "final", first(results), "", id, ms)
            }
            override fun onPartialResults(partialResults: Bundle?) = callback(sessionId, "partial", first(partialResults), "", id, 0L)
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent().apply {
            action = RecognizerIntent.ACTION_RECOGNIZE_SPEECH
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            if (!onDevice) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        r.startListening(intent)
        main.postDelayed(timeLimit, MAX_MS)
    }

    override fun stop(sessionId: String) { main.post { if (sessionId == activeSession) recognizer?.stopListening() } }

    /** [sessionId] "" (used by MainActivity's onPause/onDestroy) cancels whatever is running, like [Dictation]'s id 0. */
    override fun cancel(sessionId: String) { main.post { if (sessionId.isEmpty() || sessionId == activeSession) end() } }

    override fun transcribeFile(sessionId: String, file: File): Boolean {
        callback(sessionId, "error", "", "The phone's built-in speech recognition cannot be fed a test audio file", id, 0L)
        return false
    }

    private fun end() {
        main.removeCallbacks(timeLimit)
        recognizer?.let { it.cancel(); it.destroy() }
        recognizer = null
        activeSession = null
        if (focusHeld) { AudioFocusGate.release(activity); focusHeld = false }
    }

    private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""

    override fun release() {
        main.post { end() }
    }

    companion object {
        const val PERMISSION_REQUEST = 42
        private const val MAX_MS = 60_000L
    }
}
