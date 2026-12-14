package net.oxog.phonebox.deskpanel

import org.json.JSONObject

/**
 * Validates and reports results for `postVoiceChat`, modeled on [HaVoiceRequest]/`postHaVoice`
 * (`MainActivity.kt:1637-1710`). The path is one of [ALLOWED_PATHS] — the "Talk to Gemma directly" mode's own
 * `/api/voicechat` or the "Have Claude handle it" mode's `/api/voicechat/relay` — chosen by `voice-chat.js` and
 * checked again here so the bridge can never be made to call an arbitrary agent path.
 */
object VoiceChatRequest {
    const val PATH = "/api/voicechat"
    const val RELAY_PATH = "/api/voicechat/relay"
    val ALLOWED_PATHS = setOf(PATH, RELAY_PATH)
    const val MAX_REQUEST_ID = 1_000_000_000

    /** History (up to 8 turns) can make the body noticeably longer than ha-voice's single-shot 4096. */
    const val MAX_BODY_LENGTH = 16_384

    fun accepted(requestId: Int, path: String, body: String, timeout: Int): Boolean =
        requestId in 1..MAX_REQUEST_ID &&
            path in ALLOWED_PATHS &&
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
