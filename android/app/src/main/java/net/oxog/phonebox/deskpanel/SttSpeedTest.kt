package net.oxog.phonebox.deskpanel

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * Drives the ha-voice widget's "speech recognition speed test" screen (2026-12-19 spec). Times, for each of 5 fixed sentences,
 * how long it takes after the user stops talking to get an end-of-turn verdict, for two STT paths: mode A (the
 * phone's own [AndroidSpeechSttEngine], then `/sttspeed/verdict` judges the text with Gemma) and mode B (mic PCM
 * streamed to the test server's `/ws`, which transcribes with Cohere Nano and judges with Gemma). Every event also
 * goes to [SttSpeedLog] for `sttspeed_report.py`. Replaces the throwaway sttspeed flavor's SttSpeedActivity: same
 * logic, driven by the web widget (bridge calls) instead of its own native screen.
 */
class SttSpeedTest(private val activity: Activity, private val js: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val sessionId: String = System.currentTimeMillis().toString(36) + "_" + UUID.randomUUID().toString().take(8)
    private var uttId = 0

    private val recording = AtomicBoolean(false)
    private var sttEngine: AndroidSpeechSttEngine? = null
    private var ws: WebSocket? = null
    private var audioThread: Thread? = null
    private val wsClient = OkHttpClient()

    private var mode = "A"
    private var sentenceId = 1
    private var net = "wifi"
    @Volatile private var lastSoundAtMs: Long = 0L
    @Volatile private var lastSoundRms: Double = 0.0
    @Volatile private var listenStartAtMs: Long = 0L
    private var waitingForPermission = false
    private var stopTimeoutRunnable: Runnable? = null
    private var maxListenRunnable: Runnable? = null

    init {
        SttSpeedLog.setServerBase(DEFAULT_SERVER)
    }

    fun available(): Boolean = android.speech.SpeechRecognizer.isRecognitionAvailable(activity)

    /** True if an utterance started; the caller then waits for `window.onSttSpeedEvent`. False only means nothing
     * started at all (already recording, or the mic permission prompt just went up). */
    fun start(modeArg: String, sentenceIdArg: Int): Boolean {
        if (modeArg != "A" && modeArg != "B") return false
        if (sentenceIdArg !in 1..5) return false
        if (recording.get()) return false
        if (Build.VERSION.SDK_INT >= 23 &&
            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            val asking = waitingForPermission
            waitingForPermission = true
            mode = modeArg
            sentenceId = sentenceIdArg
            if (!asking) activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST)
            return false
        }
        main.post { startUtterance(modeArg, sentenceIdArg) }
        return true
    }

    /** From MainActivity.onRequestPermissionsResult, for [PERMISSION_REQUEST]. */
    fun onPermission(granted: Boolean) {
        if (!waitingForPermission) return
        waitingForPermission = false
        if (granted) main.post { startUtterance(mode, sentenceId) }
        else deliverError("Could not use the microphone")
    }

    /** Manual early stop; mode A's recognizer and mode B's server still deliver a result soon after, which is
     * what gets logged and timed (same as the retired SttSpeedActivity). */
    fun stop() {
        main.post {
            if (!recording.get()) return@post
            if (mode == "A") sttEngine?.stop(sessionId) else ws?.send(JSONObject().put("type", "end_turn").put("stop", true).toString())
            scheduleStopTimeout()
        }
    }

    /** From MainActivity.onPause/onDestroy: drops whatever is running without delivering a result. Must still
     * tell the JS widget (if it's still around) that the test stopped — the widget's own `svRunning` flag was
     * already flipped true by the tap that started it, and with nothing to reset it the "Stop" button/disabled
     * mode buttons would stay stuck like that the next time the screen (or app) is reopened, since there's
     * no native event left to wait for. */
    fun cancel() {
        main.post {
            if (!markEnded()) return@post
            sttEngine?.cancel(sessionId)
            stopModeBStreaming()
            deliverError(CANCELLED_MESSAGE)
        }
    }

    /** After [stop], give the server/recognizer [STOP_TIMEOUT_MS] to answer; if nothing comes, end the
     * utterance ourselves so the screen never gets stuck on "Listening…". Any definite end (final/error/stopped/
     * closed) cancels this via [markEnded]. */
    private fun scheduleStopTimeout() {
        cancelStopTimeout()
        val r = Runnable { onNoResult() }
        stopTimeoutRunnable = r
        main.postDelayed(r, STOP_TIMEOUT_MS)
    }

    private fun cancelStopTimeout() {
        stopTimeoutRunnable?.let { main.removeCallbacks(it) }
        stopTimeoutRunnable = null
    }

    /** Backstop for never pressing Stop at all and nothing ever arriving either (mode B has no local
     * turn-end detection of its own — it all depends on the test server's VAD/verdict — so a hung or silent
     * server left the screen on "Listening…" forever before this). Mode A's own recognizer already forces itself
     * to stop around 60s ([AndroidSpeechSttEngine.MAX_MS]), so this is mostly a safety net there. */
    private fun scheduleMaxListenTimeout() {
        cancelMaxListenTimeout()
        val r = Runnable { onNoResult() }
        maxListenRunnable = r
        main.postDelayed(r, MAX_LISTEN_MS)
    }

    private fun cancelMaxListenTimeout() {
        maxListenRunnable?.let { main.removeCallbacks(it) }
        maxListenRunnable = null
    }

    /** Clears both timeouts and flips [recording] off in one place so neither is ever left running past the
     * utterance that scheduled it. */
    private fun markEnded(): Boolean {
        cancelStopTimeout()
        cancelMaxListenTimeout()
        return recording.getAndSet(false)
    }

    /** The utterance ended with no verdict: server said "stopped" with nothing to judge, the ws closed
     * unexpectedly, or a timeout ([scheduleStopTimeout]/[scheduleMaxListenTimeout]) fired. Returns the screen to
     * "ready to try again" without advancing the sentence (the caller re-does the same sentence). */
    private fun onNoResult() {
        if (!markEnded()) return
        log("cut", JSONObject().put("reason", "no_result"))
        if (mode == "A") sttEngine?.cancel(sessionId) else stopModeBStreaming()
        deliverError(NO_RESULT_MESSAGE)
    }

    @Suppress("DEPRECATION") // getNetworkInfo: minSdk 21 has no ConnectivityManager.getActiveNetwork (API 23)
    private fun networkKind(): String {
        val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "unknown"
        if (Build.VERSION.SDK_INT >= 23) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "unknown"
            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> "unknown"
            }
        }
        val info = cm.activeNetworkInfo ?: return "unknown"
        return when (info.type) {
            ConnectivityManager.TYPE_WIFI -> "wifi"
            ConnectivityManager.TYPE_MOBILE -> "cellular"
            else -> "unknown"
        }
    }

    private fun startUtterance(modeArg: String, sentenceIdArg: Int) {
        mode = modeArg
        sentenceId = sentenceIdArg
        net = networkKind()
        uttId += 1
        lastSoundAtMs = 0L
        lastSoundRms = 0.0
        listenStartAtMs = SystemClock.elapsedRealtime()
        recording.set(true)
        scheduleMaxListenTimeout()
        log("listen_start")
        deliver("listening")
        if (mode == "A") startModeA() else startModeB()
    }

    private fun log(type: String, extra: JSONObject? = null) =
        SttSpeedLog.event(activity, type, mode, net, sessionId, uttId, sentenceId, extra)

    // ---------------- mode A: phone's own recognizer, then POST /sttspeed/verdict ----------------

    private fun startModeA() {
        val engine = AndroidSpeechSttEngine(activity) { _, kind, text, error, _, _ -> onModeAResult(kind, text, error) }
        engine.onRmsChanged = { rmsdB ->
            if (rmsdB >= RMS_DB_VOICE_THRESHOLD) { lastSoundAtMs = SystemClock.elapsedRealtime(); lastSoundRms = rmsdB.toDouble() }
        }
        engine.onEndOfSpeechAt = { at -> if (lastSoundAtMs == 0L) lastSoundAtMs = at }
        sttEngine = engine
        if (!engine.prepare()) { onModeAResult("error", "", "This phone does not support speech recognition"); return }
        engine.start(sessionId)
    }

    private fun onModeAResult(kind: String, text: String, error: String) {
        main.post {
            when (kind) {
                "final" -> {
                    cancelStopTimeout()
                    cancelMaxListenTimeout() // recognizer is done; what's left is just the verdict HTTP call, which has its own timeout
                    if (lastSoundAtMs == 0L) lastSoundAtMs = SystemClock.elapsedRealtime()
                    log("end_of_speech")
                    log("last_sound", JSONObject().put("rms", lastSoundRms))
                    log("stt_final", JSONObject().put("text", text))
                    deliver("stt_final", text = text)
                    val sentAt = SystemClock.elapsedRealtime()
                    log("verdict_sent")
                    Thread({
                        val verdict = SttSpeedLog.postVerdict(sessionId, uttId, mode, net, sentenceId, text)
                        val recvAt = SystemClock.elapsedRealtime()
                        main.post {
                            recording.set(false) // stop/max-listen timeouts already cleared when the "final" kind came in, above
                            if (verdict == null) {
                                log("error", JSONObject().put("message", "verdict request failed"))
                                deliverError("Could not reach the test server (check VPN)")
                            } else {
                                val (v, gemmaMs) = verdict
                                log("verdict_recv", JSONObject().put("verdict", v).put("rtt_ms", (recvAt - sentAt).toInt()).put("gemma_ms", gemmaMs))
                                deliver("done", text = text, verdict = v, latencyMs = recvAt - lastSoundAtMs)
                            }
                        }
                    }, "sttspeed-verdict").start()
                }
                "error" -> {
                    markEnded()
                    log("cut", JSONObject().put("reason", error))
                    deliverError(friendlyError(error))
                }
                else -> {} // "started" / "partial": nothing to record per spec
            }
        }
    }

    // ---------------- mode B: stream mic PCM16 to the test server's /ws ----------------

    private fun startModeB() {
        val wsUrl = DEFAULT_SERVER.replaceFirst(Regex("^http"), "ws") + "/ws"
        val req = Request.Builder().url(wsUrl).build()
        ws = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val start = JSONObject()
                    .put("session_id", sessionId).put("utt_id", uttId)
                    .put("mode", "B").put("net", net).put("sentence_id", sentenceId)
                webSocket.send(start.toString())
                beginAudioCapture(webSocket)
            }
            override fun onMessage(webSocket: WebSocket, text: String) = onModeBMessage(text)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post {
                    if (!markEnded()) return@post
                    log("error", JSONObject().put("message", t.message ?: "ws connection failed"))
                    deliverError("Could not reach the test server (check VPN)")
                }
            }
            // Server-initiated close (e.g. it gives up after "stopped") or a dropped connection with no
            // "stopped"/"error" message first: if we're still waiting on a result, there won't be one.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (recording.get()) onNoResult() }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (recording.get()) onNoResult() }
            }
        })
    }

    private fun onModeBMessage(text: String) {
        val obj = try { JSONObject(text) } catch (_: Exception) { return }
        when (obj.optString("type")) {
            "final" -> {
                val recvAt = SystemClock.elapsedRealtime()
                val sttText = obj.optString("text")
                log("stt_final", JSONObject().put("text", sttText))
                main.post {
                    markEnded()
                    val base = if (lastSoundAtMs != 0L) lastSoundAtMs else listenStartAtMs
                    deliver("done", text = sttText, verdict = "ended", latencyMs = recvAt - base)
                }
                stopModeBStreaming()
            }
            "verdict" -> {
                val recvAt = SystemClock.elapsedRealtime()
                val base = if (lastSoundAtMs != 0L) lastSoundAtMs else listenStartAtMs
                log("verdict_recv", JSONObject().put("verdict", obj.optString("verdict")).put("rtt_ms", (recvAt - base).toInt()))
            }
            // Server had nothing left to judge (e.g. after our "end_turn stop" with no trailing speech):
            // no verdict is coming, so end the utterance as a "no result" rather than leaving it hanging.
            "stopped" -> main.post { onNoResult() }
            "error" -> {
                log("error", JSONObject().put("message", obj.optString("message")))
                main.post {
                    markEnded()
                    deliverError(friendlyError(obj.optString("message")))
                }
                stopModeBStreaming()
            }
            // "session" / "level" / "pause" / "partial": server bookkeeping, not in the log spec.
        }
    }

    private fun beginAudioCapture(webSocket: WebSocket) {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { main.post { markEnded(); deliverError("Could not use the microphone") }; return }
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
        } catch (e: SecurityException) {
            main.post { markEnded(); deliverError("Could not use the microphone") }
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            main.post { markEnded(); deliverError("Could not use the microphone") }
            record.release()
            return
        }
        record.startRecording()
        AudioFocusGate.acquire(activity, AudioFocusGate.Kind.EXCLUSIVE)
        val thread = Thread({
            val shortBuf = ShortArray(minBuf / 2)
            while (!Thread.currentThread().isInterrupted && recording.get()) {
                val n = record.read(shortBuf, 0, shortBuf.size)
                if (n <= 0) continue
                var sumSq = 0.0
                val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n) {
                    val s = shortBuf[i]
                    bb.putShort(s)
                    sumSq += (s.toDouble() / 32768.0) * (s.toDouble() / 32768.0)
                }
                val rms = Math.sqrt(sumSq / n)
                if (rms >= RMS_VOICE_THRESHOLD) lastSoundAtMs = SystemClock.elapsedRealtime()
                try { webSocket.send(bb.array().toByteString()) } catch (_: Exception) { break }
            }
            record.stop()
            record.release()
            AudioFocusGate.release(activity)
        }, "sttspeed-mic")
        audioThread = thread
        thread.start()
    }

    private fun stopModeBStreaming() {
        audioThread?.interrupt()
        audioThread = null
        ws?.close(1000, null)
        ws = null
    }

    // AndroidSpeechSttEngine (VoiceStt.kt) reports SpeechRecognizer.onError as "Speech recognition error: <code>";
    // this pulls out that code so unmapped ones don't leak the English text to the screen (found on the emulator,
    // which has no STT language pack installed and raises code 12/ERROR_LANGUAGE_NOT_SUPPORTED).
    private fun friendlyError(raw: String): String {
        val r = raw.lowercase()
        val code = Regex("error:\\s*(\\d+)").find(r)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            raw.isEmpty() -> "An error occurred"
            r.contains("permission") || code == 9 -> "Could not use the microphone"
            r.contains("refused") || r.contains("unreachable") || r.contains("failed to connect") ||
                r.contains("timed out") || r.contains("timeout") || r.contains("no route") ->
                "Could not reach the test server (check VPN)"
            r.contains("not supported") || r.contains("available") || code == 12 || code == 13 || code == 14 ->
                "This phone does not support speech recognition"
            code != null -> "An error occurred"
            else -> "Error: $raw"
        }
    }

    private fun deliver(kind: String, text: String = "", verdict: String = "", latencyMs: Long = -1) {
        val o = JSONObject()
            .put("kind", kind)
            .put("mode", mode)
            .put("net", net)
            .put("sentenceId", sentenceId)
            .put("text", text)
            .put("verdict", verdict)
        if (latencyMs >= 0) o.put("latencyMs", latencyMs)
        js("window.onSttSpeedEvent && window.onSttSpeedEvent(${o})")
    }

    private fun deliverError(message: String) {
        val o = JSONObject().put("kind", "error").put("mode", mode).put("net", net)
            .put("sentenceId", sentenceId).put("message", message)
        js("window.onSttSpeedEvent && window.onSttSpeedEvent($o)")
    }

    companion object {
        const val PERMISSION_REQUEST = 7003
        private const val DEFAULT_SERVER = "http://192.168.1.50:31040"
        private const val SAMPLE_RATE = 16000
        private const val STOP_TIMEOUT_MS = 8000L
        // Backstop for stop() never being pressed and no result ever arriving either (mostly mode B, which has
        // no local turn-end detection of its own); kept above AndroidSpeechSttEngine.MAX_MS (60s) so mode A's own
        // forced-stop-and-report has time to finish first in the common case.
        private const val MAX_LISTEN_MS = 75_000L
        private const val NO_RESULT_MESSAGE = "No speech detected. Try again"
        private const val CANCELLED_MESSAGE = "Test stopped because the screen was left. Try again"
        // SpeechRecognizer's onRmsChanged dB-like scale is roughly 0 (silence) to ~10 (loud), unlike the server's
        // 0..1 PCM RMS threshold below; picked empirically (matches the retired SttSpeedActivity).
        private const val RMS_DB_VOICE_THRESHOLD = 2.0f
        // Matches server.py's default rms_threshold so mode A/B "voiced frame" judgement is comparable.
        private const val RMS_VOICE_THRESHOLD = 0.008
    }
}
