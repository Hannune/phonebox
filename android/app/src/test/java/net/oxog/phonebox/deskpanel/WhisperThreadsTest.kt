package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertEquals
import org.junit.Test

class WhisperThreadsTest {
    @Test
    fun `x86_64 emulator stays at 1 thread`() {
        assertEquals(1, WhisperStt.whisperThreadsFor("x86_64", 4))
    }

    @Test
    fun `arm64 phone with 8 cores gets 4 threads`() {
        assertEquals(4, WhisperStt.whisperThreadsFor("arm64-v8a", 8))
    }

    @Test
    fun `arm64 phone with 2 cores gets 2 threads`() {
        assertEquals(2, WhisperStt.whisperThreadsFor("arm64-v8a", 2))
    }
}
