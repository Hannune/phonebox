package net.oxog.phonebox.deskpanel

import org.json.JSONObject

/** Talks to the agent's /api/bridge endpoints over whichever route is up (USB, or Wi-Fi after pairing). */
class BridgeClient(private val link: AgentLink) {
    /** Sends one notification (the JSON from [BridgeClip.notificationBody]). Never throws: a failure is [SendResult.UNREACHABLE]. */
    internal fun sendNotification(target: AgentLink.NotificationTarget, body: String): SendResult = try {
        val reply = link.requestNotification(target, body.toByteArray(Charsets.UTF_8))
        try { reply.body.close() } catch (_: Exception) {} // the agent already answered
        BridgeClip.resultFor(reply.code)
    } catch (_: Exception) {
        SendResult.UNREACHABLE
    }

    /** The agent's public config as text, or null when it cannot be reached. */
    internal fun fetchConfig(target: AgentLink.NotificationTarget): String? = try {
        val reply = link.requestNotification(target, null)
        if (reply.code != 200) { reply.body.close(); null } else reply.body.bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
        null
    }

    /**
     * A 30-second signed ticket turn-end-listen-v2's `/ws` accepts in place of a browser's session cookie (this
     * phone cannot send one): already-confirmed pairing mints it, TalkSession only carries it. Blocking: call off
     * the main thread. Null on any failure (offline, not configured on the PC side, bad response) — the caller
     * then connects without one and lets the server's own refusal surface as its usual "unreachable" error.
     */
    fun fetchTurnEndTicket(): String? = try {
        val reply = link.request("GET", "/api/bridge/turn-end-ticket")
        reply.body.use { body ->
            if (reply.code != 200) null
            else JSONObject(body.bufferedReader(Charsets.UTF_8).readText()).optString("ticket").takeIf { it.isNotEmpty() }
        }
    } catch (_: Exception) {
        null
    }

    /** Sends [text] to the computer's clipboard. Never throws: a failure is [SendResult.UNREACHABLE]. */
    fun sendClipboard(text: String): SendResult = try {
        val reply = link.request("POST", "/api/bridge/clipboard", BridgeClip.requestBody(text).toByteArray(Charsets.UTF_8), "application/json")
        try { reply.body.close() } catch (_: Exception) {} // a failed close is not a failed send: the agent already answered
        BridgeClip.resultFor(reply.code)
    } catch (_: Exception) {
        SendResult.UNREACHABLE
    }
}
