package com.yifeplayte.gboardwetype.hook.utils.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class ClipboardMediaTest {
    @Test
    fun encryptDecryptRoundTrip() {
        val raw = "not-really-a-png".toByteArray() + ByteArray(256) { it.toByte() }
        val encrypted = ClipboardMedia.encryptImage(raw)
        assertFalse(encrypted.data.contentEquals(raw))
        assertEquals(ClipboardMedia.md5Hex(raw), encrypted.md5)
        assertArrayEquals(raw, ClipboardMedia.decryptImage(encrypted.data, encrypted.keyBase64))
        assertArrayEquals(raw, ClipboardMedia.decryptImage(raw, ""))
    }

    @Test
    fun sniffsCommonImageFormats() {
        assertEquals(
            ClipboardMedia.ImageKind("image/jpeg", "jpg"),
            ClipboardMedia.sniffImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())),
        )
        assertEquals(
            ClipboardMedia.ImageKind("image/png", "png"),
            ClipboardMedia.sniffImage(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            ),
        )
        assertEquals(
            ClipboardMedia.ImageKind("image/gif", "gif"),
            ClipboardMedia.sniffImage("GIF89a".toByteArray()),
        )
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()
        assertEquals(ClipboardMedia.ImageKind("image/webp", "webp"), ClipboardMedia.sniffImage(webp))
        assertNull(ClipboardMedia.sniffImage("hello".toByteArray()))
    }

    @Test
    fun rejectsInsecureCosUrls() {
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardMedia.get("http://example.com/file", 1024)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardMedia.put("http://example.com/upload", byteArrayOf(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardMedia.get("https://example.com/file", 1024)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardMedia.put("https://example.com/upload", byteArrayOf(1))
        }
    }

    @Test
    fun cancelledTransferStopsBeforeNetwork() {
        assertThrows(CancellationException::class.java) {
            ClipboardMedia.get("https://example.com/file", 1024) { true }
        }
        assertThrows(CancellationException::class.java) {
            ClipboardMedia.put("https://example.com/upload", byteArrayOf(1)) { true }
        }
    }

    @Test
    fun mapsMimeToExtension() {
        assertEquals("jpg", ClipboardMedia.mimeToExtension("image/jpeg"))
        assertEquals("png", ClipboardMedia.mimeToExtension("image/png; charset=binary"))
        assertEquals("webp", ClipboardMedia.mimeToExtension("IMAGE/WEBP"))
        assertNull(ClipboardMedia.mimeToExtension("text/plain"))
        assertTrue(ClipboardMedia.MAX_IMAGE_BYTES >= ClipboardMedia.MAX_TEXT_BYTES)
    }
}
