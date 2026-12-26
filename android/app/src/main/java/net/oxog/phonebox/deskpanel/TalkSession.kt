package net.oxog.phonebox.deskpanel

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

/**
 * talk.js widget: a hands-free Gemma conversation (2026-12-19 — meant for use while driving, so there must be
 * no hold-to-talk button). One tap starts a session that keeps listening, asking and reading answers aloud
 * on its own until the user taps "End conversation" or leaves the page; this class is the whole loop.
 *
 * Mic PCM streams to turn-end-listen-v2's `/ws` (same protocol SttSpeedTest's mode B drives for its one-shot
 * timing test; here it drives a real multi-turn conversation). That server judges when a turn ends, transcribes
 * it, and answers `{"type":"ask",...}` with Gemma — this class never runs its own VAD or STT. Answers are read
 * with the phone's own TTS ([VoiceTtsPrefs]'s pick, via [ttsEngineProvider] — the same factory MainActivity's
 * `voiceSpeak` bridge method uses), not through that bridge's `window.onVoiceTts`: that global is already
 * voice-chat.js's own, module-load-order-dependent hook, and a second widget writing to it would silently lose
 * whichever one's module imported last. [js] instead delivers everything over a single `window.onTalkEvent`.
 *
 * Barge-in (if someone talks while TTS is reading, stop and listen instead): the mic is never closed while reading an answer, only
 * routed away from the websocket. A sustained loud frame flips back to listening and flushes the frames held
 * since just before the TTS output a preroll (mirrors turn-end-listen's index.html `bargeHeld`), without the
 * speaker-verification step that index.html adds on top — this screen has no profile to verify against.
 *
 * [mode] EXTERNAL is voice-chat.js's own "mic on/off" loop (2026-12-20): same mic capture / turn-end-listen-v2
 * websocket / barge-in as talk.js's default INTERNAL mode below, reused as-is per instruction, but the turn's
 * text is handed to the caller instead of this class asking Gemma itself over the websocket, and nothing is
 * spoken by this class's own TTS engine — voice-chat.js keeps answering through its existing agent path (Gemma
 * direct or Claude relay) and keeps reading answers through its existing `Android.voiceSpeak` bridge call (the
 * phone's configured TTS engine), so [setSpeaking] is how that caller tells this session's mic/barge-in logic
 * when a reply is being read aloud, in place of this class's own [speakAnswer].
 */
class TalkSession(
    private val activity: Activity,
    private val ttsEngineProvider: () -> VoiceTtsEngine?,
    private val setKeepAwake: (Boolean) -> Unit,
    private val mode: Mode = Mode.INTERNAL,
    private val permissionRequestCode: Int = PERMISSION_REQUEST,
    /** The paired PC's address ([AgentLink.pairedHost]), same one the text chat already uses. Null (not yet
     *  paired, or the link not ready) falls back to [FALLBACK_SERVER]. */
    private val pairedHost: () -> String? = { null },
    /** Blocking (runs on a background thread, not the caller's): a 30-second ticket turn-end-listen-v2's `/ws`
     *  takes in place of a cookie (see [BridgeClient.fetchTurnEndTicket]). Null skips it — the server then refuses
     *  the handshake itself and [onFailure] reports the usual "can't reach the server". */
    private val fetchTicket: () -> String? = { null },
    private val js: (String) -> Unit,
) {
    enum class Mode { INTERNAL, EXTERNAL }
    private val main = Handler(Looper.getMainLooper())
    private val wsClient = OkHttpClient()
    private val ttsExecutor = Executors.newSingleThreadExecutor()
    private val ticketExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var active = false
    @Volatile private var speaking = false
    private var ws: WebSocket? = null
    private var audioThread: Thread? = null
    @Volatile private var currentEngine: VoiceTtsEngine? = null
    private var history = JSONArray() // {"role":"user"|"assistant","content":text}, exactly the shape of the server's /ws "ask" message
    private var waitingForPermission = false

    fun available(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return minBuf > 0
    }

    /** True once a session actually started (connecting); events then arrive via `window.onTalkEvent`. False
     *  only means nothing started at all (already active, or the mic permission prompt just went up). */
    fun start(): Boolean {
        if (active) return false
        if (Build.VERSION.SDK_INT >= 23 &&
            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            val asking = waitingForPermission
            waitingForPermission = true
            if (!asking) activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), permissionRequestCode)
            return false
        }
        main.post { reallyStart() }
        return true
    }

    /** From MainActivity.onRequestPermissionsResult, for [PERMISSION_REQUEST]. */
    fun onPermission(granted: Boolean) {
        if (!waitingForPermission) return
        waitingForPermission = false
        if (granted) main.post { reallyStart() } else deliverError("Could not use the microphone")
    }

    /** "End conversation" button: ends the session cleanly, same end state the user can start over from. */
    fun stop() {
        main.post {
            if (!active) return@post
            endSession()
            deliver("ended")
        }
    }

    /** From MainActivity.onPause/onDestroy/focus-loss: drops whatever is running, no event needed — the widget
     *  only shows "End conversation" while [active], and the activity going away is the panel losing that screen too. */
    fun cancel() {
        main.post { if (active) endSession() }
    }

    private fun reallyStart() {
        active = true
        speaking = false
        history = JSONArray()
        AudioFocusGate.acquire(activity, AudioFocusGate.Kind.EXCLUSIVE)
        setKeepAwake(true)
        deliver("listening")
        connectWs()
    }

    private fun endSession() {
        active = false
        speaking = false
        currentEngine?.stop()
        currentEngine = null
        audioThread?.interrupt()
        audioThread = null
        ws?.close(1000, null)
        ws = null
        setKeepAwake(false)
        AudioFocusGate.release(activity)
    }

    private fun connectWs() {
        val server = pairedHost()?.let { "http://$it:$SERVER_PORT" } ?: FALLBACK_SERVER
        val wsUrl = server.replaceFirst(Regex("^http"), "ws") + "/ws"
        // fetchTicket() blocks on a network call (see BridgeClient.fetchTurnEndTicket): off the main thread, then
        // back on it (matching every other callback here) to open the socket.
        ticketExecutor.execute {
            val ticket = fetchTicket()
            main.post { if (active) openWs(wsUrl, ticket) }
        }
    }

    private fun openWs(wsUrl: String, ticket: String?) {
        val finalUrl = if (ticket != null) wsUrl + "?ticket=" + java.net.URLEncoder.encode(ticket, "UTF-8") else wsUrl
        val req = Request.Builder().url(finalUrl).build()
        ws = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val start = JSONObject()
                    .put("type", "start")
                    .put("mode", "chat")
                    .put("turn_mode", "auto")
                    .put("ask_at_ms", JSONArray(listOf(500, 1000, 1700)))
                    .put("force_end_ms", 2500)
                    .put("rms_threshold", RMS_VOICE_THRESHOLD)
                webSocket.send(start.toString())
                beginAudioCapture(webSocket)
            }
            override fun onMessage(webSocket: WebSocket, text: String) = onServerMessage(text)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post {
                    if (!active) return@post
                    endSession()
                    deliverError("Could not reach the server")
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (active) { endSession(); deliverError("Connection lost") } }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (active) { endSession(); deliverError("Connection lost") } }
            }
        })
    }

    private fun onServerMessage(text: String) {
        val obj = try { JSONObject(text) } catch (_: Exception) { return }
        when (obj.optString("type")) {
            "final" -> main.post {
                if (!active) return@post
                val said = obj.optString("text").trim()
                if (said.isEmpty()) return@post // nothing came of this turn; keep listening as-is
                if (mode == Mode.EXTERNAL) {
                    // The caller (voice-chat.js) owns what happens next — which agent path to ask, its own
                    // "thinking"/"speaking" phase display, and reading the reply with the phone's configured
                    // TTS — so only the recognized text is handed over here, nothing is asked over this websocket.
                    deliver("final", text = said)
                    return@post
                }
                pushHistory("user", said)
                deliver("final", text = said)
                deliver("thinking")
                ws?.send(JSONObject().put("type", "ask").put("messages", history).toString())
            }
            "answer" -> main.post {
                if (!active) return@post
                val said = obj.optString("text").trim()
                pushHistory("assistant", said)
                deliver("answer", text = said)
                speakAnswer(said)
            }
            "error" -> main.post {
                if (!active) return@post
                endSession()
                deliverError("Could not reach the server")
            }
            // "session" / "level" / "pause" / "partial" / "verdict" / "stopped": server bookkeeping this
            // screen has no use for — the widget shows only listening/thinking/speaking, not mid-turn detail.
        }
    }

    private fun pushHistory(role: String, content: String) {
        history.put(JSONObject().put("role", role).put("content", content))
        while (history.length() > MAX_HISTORY_MESSAGES) history.remove(0)
    }

    private fun speakAnswer(text: String) {
        speaking = true
        deliver("speaking", text = text)
        if (text.isEmpty()) { main.post { onTtsDone() }; return }
        ttsExecutor.execute {
            val engine = ttsEngineProvider()
            if (engine == null) { main.post { onTtsDone() }; return@execute }
            wireTtsCallback(engine) { _, kind, _, _, _ -> if (kind == "done" || kind == "error") main.post { onTtsDone() } }
            currentEngine = engine
            if (!engine.prepare()) { main.post { onTtsDone() }; return@execute }
            engine.speak(SPEAK_UTTERANCE_ID, text)
        }
    }

    /** TTS finished on its own (not interrupted) or failed to: either way there is nothing left to read, so go
     *  back to listening. A barge-in ([onBargeIn], from the audio thread) already did this once — [speaking] is
     *  the guard against doing it twice when the TTS engine's own "done"/"error" callback lands right after. */
    private fun onTtsDone() {
        if (!active || !speaking) return
        speaking = false
        currentEngine = null
        deliver("listening")
    }

    /** From the audio-capture thread: a loud-enough frame held through [BARGE_IN_HOLD_MS] while [speaking]. */
    private fun onBargeIn() {
        if (!active) return
        if (mode == Mode.EXTERNAL) {
            // currentEngine is never set in EXTERNAL mode (nothing is spoken here) — the caller is reading
            // the reply through its own TTS bridge call and must stop that itself on this event.
            if (speaking) { speaking = false; deliver("bargein") }
            return
        }
        currentEngine?.stop()
        if (speaking) { speaking = false; currentEngine = null; deliver("listening") }
    }

    /** EXTERNAL mode only: the caller tells this session when it starts/stops reading a reply aloud through its
     *  own TTS bridge call, so the audio thread's barge-in / preroll logic (identical to INTERNAL mode's own
     *  [speaking] guard) runs for that caller-driven TTS the same way it already does for this class's own. */
    fun setSpeaking(value: Boolean) {
        if (mode != Mode.EXTERNAL) return
        main.post { if (active) speaking = value }
    }

    private fun beginAudioCapture(webSocket: WebSocket) {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { main.post { if (active) { endSession(); deliverError("Could not use the microphone") } }; return }
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
        } catch (e: SecurityException) {
            main.post { if (active) { endSession(); deliverError("Could not use the microphone") } }
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            main.post { if (active) { endSession(); deliverError("Could not use the microphone") } }
            record.release()
            return
        }
        // VOICE_COMMUNICATION (not plain MIC, see SttSpeedTest) so the platform's own echo canceller/noise
        // suppressor can run: this mic stays open and reading while the phone's speaker plays the TTS answer
        // (barge-in needs that), and without them the TTS leaking back into the mic would read as the user
        // talking and barge-in on every single answer.
        val echoCanceler = if (AcousticEchoCanceler.isAvailable()) {
            try { AcousticEchoCanceler.create(record.audioSessionId)?.also { it.enabled = true } } catch (_: Exception) { null }
        } else null
        val noiseSuppressor = if (NoiseSuppressor.isAvailable()) {
            try { NoiseSuppressor.create(record.audioSessionId)?.also { it.enabled = true } } catch (_: Exception) { null }
        } else null
        record.startRecording()
        val thread = Thread({
            val shortBuf = ShortArray(minBuf / 2)
            val bargeHeld = ArrayList<ByteArray>()
            var bargeHeldMs = 0.0
            var bargeMs = 0.0
            var wasSpeaking = false
            while (!Thread.currentThread().isInterrupted && active) {
                val n = record.read(shortBuf, 0, shortBuf.size)
                if (n <= 0) continue
                var sumSq = 0.0
                val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until n) {
                    val s = shortBuf[i]
                    bb.putShort(s)
                    sumSq += (s.toDouble() / 32768.0) * (s.toDouble() / 32768.0)
                }
                val bytes = bb.array()
                val rms = Math.sqrt(sumSq / n)
                val frameMs = n * 1000.0 / SAMPLE_RATE
                val isSpeaking = speaking
                if (wasSpeaking && !isSpeaking) { bargeHeld.clear(); bargeHeldMs = 0.0; bargeMs = 0.0 }
                if (!isSpeaking) {
                    try { webSocket.send(bytes.toByteString()) } catch (_: Exception) { break }
                } else {
                    bargeHeld.add(bytes)
                    bargeHeldMs += frameMs
                    if (bargeMs == 0.0) {
                        while (bargeHeld.size > 1 && bargeHeldMs - bargeHeld[0].size * 1000.0 / 2 / SAMPLE_RATE >= BARGE_PREROLL_MS) {
                            bargeHeldMs -= bargeHeld.removeAt(0).size * 1000.0 / 2 / SAMPLE_RATE
                        }
                    }
                    if (rms >= BARGE_IN_RMS) bargeMs += frameMs else bargeMs = 0.0
                    if (bargeMs >= BARGE_IN_HOLD_MS) {
                        for (held in bargeHeld) { try { webSocket.send(held.toByteString()) } catch (_: Exception) { break } }
                        bargeHeld.clear(); bargeHeldMs = 0.0; bargeMs = 0.0
                        main.post { onBargeIn() }
                    }
                }
                wasSpeaking = isSpeaking
            }
            record.stop()
            record.release()
            echoCanceler?.release()
            noiseSuppressor?.release()
        }, "talk-mic")
        audioThread = thread
        thread.start()
    }

    // Mode.EXTERNAL uses its own window global: window.onTalkEvent is talk.js's module-scoped hook (see its own
    // comment on why it is not shared), and a second TalkSession instance writing to the same global would
    // silently lose whichever widget's module happened to import last.
    private val jsEventFn = if (mode == Mode.EXTERNAL) "onVoiceChatListenEvent" else "onTalkEvent"

    private fun deliver(kind: String, text: String = "") {
        val o = JSONObject().put("kind", kind)
        if (text.isNotEmpty() || kind == "final" || kind == "answer") o.put("text", text)
        js("window.$jsEventFn && window.$jsEventFn($o)")
    }

    private fun deliverError(message: String) {
        js("window.$jsEventFn && window.$jsEventFn(${JSONObject().put("kind", "error").put("message", message)})")
    }

    companion object {
        const val PERMISSION_REQUEST = 7004
        // voice-chat.js's own Mode.EXTERNAL session (a second, independent TalkSession instance) needs its own
        // requestPermissions() code so MainActivity.onRequestPermissionsResult can tell its answer apart from
        // talk.js's session above.
        const val PERMISSION_REQUEST_VOICE_CHAT = 7006
        // turn-end-listen-v2 runs on the paired PC itself (see pairedHost), at this fixed port; only used as-is
        // when nothing is paired yet, same host:LAN convention as SttSpeedTest's DEFAULT_SERVER.
        private const val FALLBACK_SERVER = "http://192.168.1.50:31020"
        private const val SERVER_PORT = 31020
        private const val SAMPLE_RATE = 16000
        private const val SPEAK_UTTERANCE_ID = "talk"
        // Matches server.py's own default rms_threshold, so this screen's "voiced frame" judgement agrees with
        // the server's turn-end VAD (see SttSpeedTest.RMS_VOICE_THRESHOLD, same value, same reason).
        private const val RMS_VOICE_THRESHOLD = 0.008
        // Barge-in uses a higher threshold+hold than plain VAD: this mic has no acoustic separation from the
        // phone's own speaker beyond AcousticEchoCanceler, so a lower bar would catch the TTS's own echo.
        private const val BARGE_IN_RMS = 0.02
        private const val BARGE_IN_HOLD_MS = 300.0
        private const val BARGE_PREROLL_MS = 1000.0
        // Caps the "ask" prompt's history to the most recent turns (voice-chat.js's MAX_HISTORY_TURNS=8, doubled
        // for the two messages — user + assistant — each turn adds), so a long drive's conversation never grows
        // the request without bound.
        private const val MAX_HISTORY_MESSAGES = 16
    }
}
