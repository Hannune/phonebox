package net.oxog.phonebox.deskpanel

import org.json.JSONObject

/**
 * Validates and reports results for `postVoiceChat`, modeled on [HaVoiceRequest]/`postHaVoice`
 * (`MainActivity.kt:1637-1710`). The path is fixed to `/api/voicechat` (team lead's spec; the phone never
 * sends the path itself — see `voice-chat.js`'s `native('postVoiceChat', requestId, body, timeout)`).
 */
object VoiceChatRequest {
    const val PATH = "/api/voicechat"
    const val MAX_REQUEST_ID = 1_000_000_000

    /** History (up to 8 turns) can make the body noticeably longer than ha-voice's single-shot 4096. */
    const val MAX_BODY_LENGTH = 16_384

    fun accepted(requestId: Int, body: String, timeout: Int): Boolean =
        requestId in 1..MAX_REQUEST_ID &&
            body.isNotEmpty() && body.length <= MAX_BODY_LENGTH &&
            timeout in 4000..40000

    /** [ms] is the round trip measured on the phone (spec field D; `voice-chat.js` itself reads `elapsedMs` from the body). */
    fun resultScript(requestId: Int, status: Int, body: String, ms: Long): String =
        "window.onVoiceChatResult && window.onVoiceChatResult(" +
            JSONObject()
                .put("requestId", requestId)
                .put("status", status)
                .put("body", body)
                .put("ms", ms)
                .toString() +
            ")"
}
