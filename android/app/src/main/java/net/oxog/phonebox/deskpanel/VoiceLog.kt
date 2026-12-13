package net.oxog.phonebox.deskpanel

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/** The voice-chat widget's own on-phone log: one JSON line per turn, append-only, capped in size. */
object VoiceLog {
    private const val FILE_NAME = "voice-chat-log.jsonl"
    private const val MAX_BYTES = 2L * 1024 * 1024

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun voiceLogPath(context: Context): String = file(context).absolutePath

    /** Appends [lineJson] (expected to already be a JSON object) as one line, prefixed with the time received; drops it if it is not valid JSON. */
    @Synchronized
    fun append(context: Context, lineJson: String) {
        val parsed = try {
            JSONObject(lineJson)
        } catch (_: JSONException) {
            return
        }
        parsed.put("receivedAt", java.time.Instant.now().toString())
        val target = file(context)
        target.appendText(parsed.toString() + "\n")
        trimIfTooBig(target)
    }

    /** Drops whole lines from the start until the file is back under [MAX_BYTES]. */
    private fun trimIfTooBig(target: File) {
        if (target.length() <= MAX_BYTES) return
        val lines = target.readLines()
        var totalBytes = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
        var start = 0
        while (totalBytes > MAX_BYTES && start < lines.size) {
            totalBytes -= lines[start].toByteArray(Charsets.UTF_8).size + 1
            start++
        }
        target.writeText(lines.subList(start, lines.size).joinToString("") { it + "\n" })
    }
}
