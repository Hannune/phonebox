package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceChatRequestTest {
    @Test
    fun onlyAnAllowedPathIsAccepted() {
        assertTrue(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, "{\"text\":\"hi\"}", 40000))
        assertTrue(VoiceChatRequest.accepted(1, VoiceChatRequest.RELAY_PATH, "{\"text\":\"hi\"}", 40000))
        assertFalse(VoiceChatRequest.accepted(1, "/api/something-else", "{\"text\":\"hi\"}", 40000))
    }

    @Test
    fun requestIdMustBePositiveAndWithinRange() {
        assertFalse(VoiceChatRequest.accepted(0, VoiceChatRequest.PATH, "{\"text\":\"hi\"}", 40000))
        assertFalse(VoiceChatRequest.accepted(-1, VoiceChatRequest.PATH, "{\"text\":\"hi\"}", 40000))
        assertTrue(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, "{\"text\":\"hi\"}", 40000))
        assertFalse(VoiceChatRequest.accepted(VoiceChatRequest.MAX_REQUEST_ID + 1, VoiceChatRequest.PATH, "{\"text\":\"hi\"}", 40000))
    }

    @Test
    fun aBodyOverTheLimitIsRejected() {
        val okBody = "{\"text\":\"" + "a".repeat(100) + "\"}"
        assertTrue(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, okBody, 40000))
        val tooLong = "{\"text\":\"" + "a".repeat(VoiceChatRequest.MAX_BODY_LENGTH) + "\"}"
        assertFalse(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, tooLong, 40000))
        assertFalse(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, "", 40000))
    }

    @Test
    fun timeoutMustBeInTheAcceptedRange() {
        assertFalse(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, "{}", 3999))
        assertTrue(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, "{}", 4000))
        assertTrue(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, "{}", 40000))
        assertFalse(VoiceChatRequest.accepted(1, VoiceChatRequest.PATH, "{}", 40001))
    }

    @Test
    fun theResultScriptCarriesRequestIdStatusBodyAndMs() {
        val script = VoiceChatRequest.resultScript(7, 200, "{\"reply\":\"say \\\"hi\\\"\"}", 1234)
        assertTrue(script.startsWith("window.onVoiceChatResult && window.onVoiceChatResult("))
        assertTrue(script.contains("\"requestId\":7"))
        assertTrue(script.contains("\"status\":200"))
        assertTrue(script.contains("\"ms\":1234"))
        assertTrue(script.contains("hi"))
    }

    @Test
    fun aFailedRequestReportsStatusZero() {
        val script = VoiceChatRequest.resultScript(2, 0, "", 50)
        assertTrue(script.contains("\"status\":0"))
    }
}
