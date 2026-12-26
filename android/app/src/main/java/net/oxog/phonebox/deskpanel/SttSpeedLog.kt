package net.oxog.phonebox.deskpanel

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Event log for the ha-voice widget's STT speed test screen ([SttSpeedTest]). Per the 2026-12-19 spec, the numbers
 * in the table depend on no event being lost, so every event (listen_start, last_sound, end_of_speech, stt_final,
 * verdict_sent, verdict_recv, cut, error) is appended to a file as soon as it happens and only removed once
 * `/sttspeed/log` has accepted it; a failed POST leaves it queued for the next flush.
 */
object SttSpeedLog {
    private const val QUEUE_FILE = "sttspeed_log_queue.jsonl"
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient()
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var serverBase: String = ""

    fun setServerBase(base: String) {
        serverBase = base.trimEnd('/')
    }

    private fun nowIso(): String = if (Build.VERSION.SDK_INT >= 26) {
        java.time.Instant.now().toString()
    } else {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        fmt.format(Date())
    }

    /** Builds one event of the common shape (spec section 4) and queues it for upload. */
    fun event(
        context: Context, type: String, mode: String, net: String,
        sessionId: String, uttId: Int, sentenceId: Int, extra: JSONObject? = null,
    ) {
        val o = JSONObject()
            .put("ts", nowIso())
            .put("t_ms", SystemClock.elapsedRealtime())
            .put("mode", mode)
            .put("net", net)
            .put("session_id", sessionId)
            .put("utt_id", uttId)
            .put("sentence_id", sentenceId)
            .put("type", type)
        if (extra != null) {
            val keys = extra.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                o.put(k, extra.get(k))
            }
        }
        queue(context, o)
    }

    private fun queue(context: Context, o: JSONObject) {
        val file = File(context.filesDir, QUEUE_FILE)
        synchronized(this) { file.appendText(o.toString() + "\n") }
        flush(context)
    }

    /** Tries to send everything queued, oldest first; stops at the first failure so order (and nothing lost) is kept. */
    fun flush(context: Context) {
        executor.execute {
            val file = File(context.filesDir, QUEUE_FILE)
            if (!file.exists()) return@execute
            val lines = synchronized(this) { file.readLines() }
            var sentThrough = 0
            for (line in lines) {
                if (!postLog(line)) break
                sentThrough++
            }
            if (sentThrough > 0) {
                // Re-read inside the lock instead of reusing `lines`: an event may have been queued (and
                // appended by another thread) while postLog()'s network calls above were still running, and
                // writing back the stale `lines` snapshot would silently drop that new event.
                synchronized(this) {
                    val current = file.readLines()
                    file.writeText(current.drop(sentThrough).joinToString("") { it + "\n" })
                }
            }
        }
    }

    private fun postLog(bodyJson: String): Boolean {
        val base = serverBase
        if (base.isEmpty()) return false
        return try {
            val req = Request.Builder().url("$base/sttspeed/log").post(bodyJson.toRequestBody(JSON)).build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    /** POST /sttspeed/verdict (mode A). Returns (verdict, gemma_ms) or null on any failure. */
    fun postVerdict(sessionId: String, uttId: Int, mode: String, net: String, sentenceId: Int, text: String): Pair<String, Int>? {
        val base = serverBase
        if (base.isEmpty()) return null
        val body = JSONObject()
            .put("session_id", sessionId)
            .put("utt_id", uttId)
            .put("mode", mode)
            .put("net", net)
            .put("sentence_id", sentenceId)
            .put("text", text)
            .toString()
        return try {
            val req = Request.Builder().url("$base/sttspeed/verdict").post(body.toRequestBody(JSON)).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string() ?: return null)
                obj.optString("verdict", "") to obj.optInt("gemma_ms", -1)
            }
        } catch (_: Exception) {
            null
        }
    }
}
