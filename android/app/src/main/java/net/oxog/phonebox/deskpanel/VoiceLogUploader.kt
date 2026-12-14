package net.oxog.phonebox.deskpanel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Sends [VoiceLog]'s buffered lines to the agent's POST /api/voicechat/phonelog in batches, authenticated the same
 * way every other phone request is ([AgentLink] adds X-PhoneBox-Device; the agent's own request gate does the
 * rest, same as /api/voicechat). Runs on its own schedule so a batch goes out again after the agent was briefly
 * unreachable, or the app itself was restarted, without the voice-chat widget needing to be on screen. The agent
 * replies 404 while PHONEBOX_VOICECHAT_LOG_DIR is unset (the public default); that looks the same here as "offline"
 * (nothing marked uploaded, next tick tries again), so this never grows the agent's log files on its own.
 */
class VoiceLogUploader(private val context: Context, private val link: AgentLink) {
    private companion object {
        const val PATH = "/api/voicechat/phonelog"
        const val BATCH = 200
        const val FIRST_DELAY_SECONDS = 2L
        const val INTERVAL_SECONDS = 10L
        const val REQUEST_TIMEOUT_MS = 8000
    }

    private var executor: ScheduledExecutorService? = null

    @Synchronized
    fun start() {
        if (executor != null) return
        val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "voice-log-upload").apply { isDaemon = true } }
        executor = exec
        exec.scheduleWithFixedDelay({ tryUploadOnce() }, FIRST_DELAY_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    @Synchronized
    fun stop() {
        executor?.shutdownNow()
        executor = null
    }

    /** Called right after a voice chat round trip finishes, or a line is appended: worth trying at once rather than
     * waiting out the rest of the tick. Cheap to call when there is nothing pending (one file read). */
    fun kick() {
        val exec = executor ?: return
        exec.execute { tryUploadOnce() }
    }

    private fun tryUploadOnce() {
        try {
            while (uploadOneBatch()) { /* more pending, same connection already proven reachable this run */ }
        } catch (_: Exception) {
            // offline, or the agent refused: the next tick (or the next kick()) tries again; nothing is lost, since
            // VoiceLog only marks a line uploaded once a batch containing it actually got a 2xx back (see below)
        }
    }

    /** Returns true when a full batch went out successfully and there may be more waiting. */
    private fun uploadOneBatch(): Boolean {
        val pending = VoiceLog.pendingLines(context, BATCH)
        if (pending.isEmpty()) return false
        val lines = JSONArray()
        for ((_, line) in pending) lines.put(JSONObject(line))
        val body = JSONObject().put("lines", lines).toString().toByteArray(Charsets.UTF_8)
        val reply = link.request("POST", PATH, body, "application/json", REQUEST_TIMEOUT_MS)
        val ok = reply.code in 200..299
        try { reply.body.close() } catch (_: Exception) {}
        if (!ok) return false
        VoiceLog.markUploaded(context, pending.last().first)
        return pending.size >= BATCH
    }
}
