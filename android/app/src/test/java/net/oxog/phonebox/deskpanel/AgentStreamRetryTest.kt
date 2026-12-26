package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertEquals
import org.junit.Test

/** [AgentStream.retryWait]: pure backoff math, no Android dependency. */
class AgentStreamRetryTest {
    @Test
    fun aConnectionThatOpenedWaitsOnlyBriefly() {
        assertEquals(300L, AgentStream.retryWait(opened = true, failedWith = null, failures = 5, minMs = 2000, maxMs = 60000, refusedMs = 2000))
    }

    @Test
    fun a403WaitsTheRefusedTime() {
        assertEquals(2000L, AgentStream.retryWait(opened = false, failedWith = 403, failures = 0, minMs = 2000, maxMs = 60000, refusedMs = 2000))
    }

    @Test
    fun failuresDoubleUpToTheMax() {
        assertEquals(2000L, AgentStream.retryWait(opened = false, failedWith = null, failures = 0, minMs = 2000, maxMs = 60000, refusedMs = 2000))
        assertEquals(4000L, AgentStream.retryWait(opened = false, failedWith = null, failures = 1, minMs = 2000, maxMs = 60000, refusedMs = 2000))
        assertEquals(8000L, AgentStream.retryWait(opened = false, failedWith = null, failures = 2, minMs = 2000, maxMs = 60000, refusedMs = 2000))
        assertEquals(60000L, AgentStream.retryWait(opened = false, failedWith = null, failures = 10, minMs = 2000, maxMs = 60000, refusedMs = 2000))
    }
}
