package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileAccessTest {
    @Test fun parsesWrappedSseRequest() {
        assertEquals("r1", FileAccessProtocol.parseEvent("""{"seq":7,"text":"{\"req\":\"r1\",\"op\":\"list\"}"}""")?.req)
    }

    @Test fun parsesBareSseRequest() {
        assertEquals("r2", FileAccessProtocol.parseEvent("""{"req":"r2","op":"recent"}""")?.req)
    }

    @Test fun encodesMimeNotification() {
        assertEquals("""{"req":"r1","mime":"text/plain"}""", FileAccessProtocol.mimeBody("r1", "text/plain"))
        assertEquals("""{"req":"r1","mime":"application/octet-stream"}""", FileAccessProtocol.mimeBody("r1", null))
    }

    @Test fun parsesRequestFields() {
        val request = FileAccessProtocol.parseRequest("""{"req":"r1","op":"recent","folder":"content://tree","count":12,"chunk":4096,"maxBytes":5000}""")
        assertEquals("r1", request?.req)
        assertEquals("recent", request?.op)
        assertEquals("content://tree", request?.folder)
        assertEquals(12, request?.count)
        assertEquals(4096, request?.chunk)
        assertEquals(5000L, request?.maxBytes)
        assertEquals("content://document", FileAccessProtocol.parseRequest("""{"req":"r2","op":"get","path":"content://document"}""")?.path)
        assertNull(FileAccessProtocol.parseRequest("""{"req":"r2","op":"get","path":"content://document"}""")?.maxBytes)
        assertNull(FileAccessProtocol.parseRequest("""{"req":"r3","op":"get"}"""))
        assertNull(FileAccessProtocol.parseRequest("""{"req":"r4","op":"unknown"}"""))
    }

    @Test fun classifiesMime() {
        assertEquals("text", FileAccessProtocol.kind("application/json"))
        assertEquals("text", FileAccessProtocol.kind("text/plain"))
        assertEquals("text", FileAccessProtocol.kind("application/atom+xml"))
        assertEquals("image", FileAccessProtocol.kind("image/jpeg"))
        assertEquals("audio", FileAccessProtocol.kind("audio/mpeg"))
        assertEquals("video", FileAccessProtocol.kind("video/mp4"))
        assertEquals("other", FileAccessProtocol.kind("application/pdf"))
    }

    @Test fun overridesKnownAudioAndVideoExtensions() {
        assertEquals("audio/mp4", FileAccessProtocol.mimeOverride("m4a"))
        assertEquals("audio/mp4", FileAccessProtocol.mimeOverride("M4A"))
        assertEquals("audio/mp4", FileAccessProtocol.mimeOverride("m4b"))
        assertEquals("audio/aac", FileAccessProtocol.mimeOverride("aac"))
        assertEquals("audio/opus", FileAccessProtocol.mimeOverride("opus"))
        assertEquals("video/mp4", FileAccessProtocol.mimeOverride("mp4"))
        assertEquals("video/mp4", FileAccessProtocol.mimeOverride("m4v"))
        assertNull(FileAccessProtocol.mimeOverride("pdf"))
        assertNull(FileAccessProtocol.mimeOverride(""))
    }

    @Test fun checksAllowedPrefix() {
        val folder = "content://provider/tree/primary%3AFiles"
        assertTrue(FileAccessProtocol.allowed("$folder/document/primary%3AFiles%2Fa.txt", listOf(folder)))
        assertFalse(FileAccessProtocol.allowed("content://provider/tree/other/document/x", listOf(folder)))
        assertFalse(FileAccessProtocol.allowed("anything", emptyList()))
    }

    @Test fun calculatesChunkParts() {
        assertEquals(1L, FileAccessProtocol.chunkCount(0, 1024))
        assertEquals(0, FileAccessProtocol.lastChunkSize(0, 1024))
        assertEquals(3L, FileAccessProtocol.chunkCount(2050, 1024))
        assertEquals(2, FileAccessProtocol.lastChunkSize(2050, 1024))
        assertEquals(1024, FileAccessProtocol.lastChunkSize(2048, 1024))
    }

    @Test fun outsideSwitchWinsOverMissingPermission() {
        assertEquals("outside-disabled", FileAccessProtocol.outsideDecision(outsideEnabled = false, hasOutsidePermission = false))
        assertEquals("outside-disabled", FileAccessProtocol.outsideDecision(outsideEnabled = false, hasOutsidePermission = true))
    }

    @Test fun outsidePermissionIsCheckedOnceTheSwitchIsOn() {
        assertEquals("outside-no-permission", FileAccessProtocol.outsideDecision(outsideEnabled = true, hasOutsidePermission = false))
    }

    @Test fun outsideRequestProceedsOnlyWithSwitchAndPermission() {
        assertNull(FileAccessProtocol.outsideDecision(outsideEnabled = true, hasOutsidePermission = true))
    }

    @Test fun sizeCapPrefersThePcsOwnLimitOverThePhonesFallback() {
        assertFalse(FileAccessProtocol.tooBig(size = 100, requestMaxBytes = 200, fallback = 1))
        assertTrue(FileAccessProtocol.tooBig(size = 100, requestMaxBytes = 50, fallback = 1_000))
        assertFalse(FileAccessProtocol.tooBig(size = 100, requestMaxBytes = null, fallback = 1_000))
        assertTrue(FileAccessProtocol.tooBig(size = 100, requestMaxBytes = null, fallback = 50))
    }

    @Test fun encodesChunkQuery() {
        assertEquals("/api/phone/files/up/chunk?req=a+b%26c&index=2&total=2050&name=a+b%23.txt&last=1",
            FileAccessProtocol.chunkPath("a b&c", 2, 2050, "a b#.txt", true))
    }
}
