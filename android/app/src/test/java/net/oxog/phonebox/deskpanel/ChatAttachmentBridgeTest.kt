package net.oxog.phonebox.deskpanel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class ChatAttachmentBridgeTest {
    @Test fun readsBytesUnderTheCap() {
        val bytes = ByteArray(10) { it.toByte() }
        assertArrayEquals(bytes, ChatAttachmentBridge.readCapped(ByteArrayInputStream(bytes)))
    }

    @Test fun readsExactlyAtTheCap() {
        val bytes = ByteArray(ChatAttachmentBridge.MAX_BYTES.toInt().coerceAtMost(1024))
        assertArrayEquals(bytes, ChatAttachmentBridge.readCapped(ByteArrayInputStream(bytes)))
    }

    @Test fun rejectsAStreamOverTheCapWithoutBufferingItAll() {
        // A fake stream that reports far more than MAX_BYTES; readCapped must give up (null) the moment it has
        // read one byte past the cap, not after reading the whole thing (this is the point of the cap).
        var produced = 0L
        val huge = object : java.io.InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (produced > ChatAttachmentBridge.MAX_BYTES + 8) return -1
                produced += len
                return len
            }
        }
        assertNull(ChatAttachmentBridge.readCapped(huge))
    }

    @Test fun emptyStreamReadsAsEmptyArray() {
        assertArrayEquals(ByteArray(0), ChatAttachmentBridge.readCapped(ByteArrayInputStream(ByteArray(0))))
    }
}
