package net.oxog.phonebox.deskpanel

import android.content.Context
import android.os.Build
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The voice-chat widget's own on-phone log: one JSON object per line, append-only, each one a moment the widget's
 * code (`voice-chat.js`) or its native bridge methods already knew about (a turn's summary, a recording, a model
 * load, a chat round trip, playback, a dropped connection, an uncaught error). [append] gives every line its own
 * increasing [uploadThroughSeq]-comparable sequence number so [VoiceLogUploader] can send only what it has not sent
 * yet and the same line is never re-sent after an app restart.
 *
 * Normal trimming ([MAX_BYTES]) only ever drops lines already confirmed uploaded (`seq` at or below
 * [uploadedThroughSeq]), per spec. [HARD_MAX_BYTES] is a backstop: if the agent's `PHONEBOX_VOICECHAT_LOG_DIR` is
 * never set (the public default), nothing is ever confirmed uploaded, and without a backstop this file would grow
 * forever; past the hard limit the oldest lines are dropped regardless, same as this file's trimming did before
 * uploading existed.
 */
object VoiceLog {
    private const val FILE_NAME = "voice-chat-log.jsonl"
    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val HARD_MAX_BYTES = 8L * 1024 * 1024
    private const val PREFS_NAME = "voice_log"
    private const val KEY_NEXT_SEQ = "next_seq"
    private const val KEY_UPLOADED_THROUGH = "uploaded_through_seq"

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Current time as an Instant#toString()-style UTC timestamp. java.time needs API 26; below that, format it by hand. */
    private fun nowIso(): String = if (Build.VERSION.SDK_INT >= 26) {
        java.time.Instant.now().toString()
    } else {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        fmt.format(Date())
    }

    fun voiceLogPath(context: Context): String = file(context).absolutePath

    /**
     * Appends [lineJson] (expected to already be a JSON object, as `logEvent()`/`logTurn()` in `voice-chat.js` build
     * it) as one line, with "seq" (this file's own increasing counter, survives an app restart) and "receivedAt"
     * (when the phone wrote it) added; drops it if it is not valid JSON.
     */
    @Synchronized
    fun append(context: Context, lineJson: String) {
        val parsed = try {
            JSONObject(lineJson)
        } catch (_: JSONException) {
            return
        }
        val p = prefs(context)
        val seq = p.getLong(KEY_NEXT_SEQ, 1L)
        p.edit().putLong(KEY_NEXT_SEQ, seq + 1).apply()
        parsed.put("seq", seq)
        parsed.put("receivedAt", nowIso())
        val target = file(context)
        target.appendText(parsed.toString() + "\n")
        trimIfTooBig(context, target)
    }

    /** Lines with seq greater than what has been uploaded so far, oldest first, at most [limit] of them. */
    @Synchronized
    fun pendingLines(context: Context, limit: Int): List<Pair<Long, String>> {
        val uploadedThrough = prefs(context).getLong(KEY_UPLOADED_THROUGH, 0L)
        val out = ArrayList<Pair<Long, String>>(limit)
        for (line in file(context).let { if (it.exists()) it.readLines() else emptyList() }) {
            val seq = try { JSONObject(line).getLong("seq") } catch (_: Exception) { continue }
            if (seq > uploadedThrough) {
                out.add(seq to line)
                if (out.size >= limit) break
            }
        }
        return out
    }

    /** Records that every line up to and including [seq] has reached the agent; never moves backwards. */
    @Synchronized
    fun markUploaded(context: Context, seq: Long) {
        val p = prefs(context)
        if (seq > p.getLong(KEY_UPLOADED_THROUGH, 0L)) p.edit().putLong(KEY_UPLOADED_THROUGH, seq).apply()
    }

    /** True once at least one line is older than [uploadedThroughSeq] (so a batch is worth trying). */
    @Synchronized
    fun hasPending(context: Context): Boolean = pendingLines(context, 1).isNotEmpty()

    /**
     * Drops whole lines from the start: first only ones already uploaded, until the file is back under [MAX_BYTES];
     * if that alone is not enough (feature never confirmed as uploaded, see class doc), drops the oldest lines
     * regardless of upload state until the file is under [MAX_BYTES], but only once [HARD_MAX_BYTES] was exceeded.
     */
    private fun trimIfTooBig(context: Context, target: File) {
        if (target.length() <= MAX_BYTES) return
        val uploadedThrough = prefs(context).getLong(KEY_UPLOADED_THROUGH, 0L)
        val lines = target.readLines()
        val seqOf = lines.map { line -> try { JSONObject(line).optLong("seq", -1L) } catch (_: Exception) { -1L } }
        var totalBytes = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
        var start = 0
        // pass 1: only lines already uploaded
        while (totalBytes > MAX_BYTES && start < lines.size && seqOf[start] in 0..uploadedThrough) {
            totalBytes -= lines[start].toByteArray(Charsets.UTF_8).size + 1
            start++
        }
        // pass 2 (backstop): past the hard cap, drop the oldest regardless of upload state
        if (target.length() > HARD_MAX_BYTES) {
            while (totalBytes > MAX_BYTES && start < lines.size) {
                totalBytes -= lines[start].toByteArray(Charsets.UTF_8).size + 1
                start++
            }
        }
        if (start == 0) return
        target.writeText(lines.subList(start, lines.size).joinToString("") { it + "\n" })
    }
}
