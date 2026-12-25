package io.github.yifeplayte.weboard.hook.utils.cloud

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
    fun validatesCosHostsAndRedirects() {
        ClipboardMedia.validateCosUrl("https://myqcloud.com/file")
        ClipboardMedia.validateCosUrl("https://bucket.cos.ap.example.myqcloud.com/file")
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardMedia.validateCosUrl("http://bucket.myqcloud.com/file")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardMedia.validateCosUrl("https://myqcloud.com.evil.example/file")
        }
        assertEquals(
            "https://bucket.myqcloud.com/next",
            ClipboardMedia.resolveCosRedirect(
                "https://bucket.myqcloud.com/start",
                "/next",
                0,
                "download",
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardMedia.resolveCosRedirect(
                "https://bucket.myqcloud.com/start",
                "https://evil.example/next",
                0,
                "upload",
            )
        }
        assertThrows(java.io.IOException::class.java) {
            ClipboardMedia.resolveCosRedirect(
                "https://bucket.myqcloud.com/start",
                null,
                0,
                "upload",
            )
        }
        assertThrows(java.io.IOException::class.java) {
            ClipboardMedia.resolveCosRedirect(
                "https://bucket.myqcloud.com/start",
                "/next",
                3,
                "download",
            )
        }
    }

    @Test
    fun retriesTransientNetworkErrorsOnly() {
        var attempts = 0
        val result = ClipboardMedia.retryNetwork(
            attempts = 3,
            delayMs = 0,
        ) {
            attempts++
            if (attempts < 3) throw java.io.IOException("transient")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)

        var apiAttempts = 0
        assertThrows(WeChatPairing.ApiException::class.java) {
            ClipboardMedia.retryNetwork(attempts = 3, delayMs = 0) {
                apiAttempts++
                throw WeChatPairing.ApiException(10013, "not in group")
            }
        }
        assertEquals(1, apiAttempts)

        var cancelledAttempts = 0
        assertThrows(CancellationException::class.java) {
            ClipboardMedia.retryNetwork(
                attempts = 3,
                delayMs = 0,
                isCancelled = { true },
            ) {
                cancelledAttempts++
                "never"
            }
        }
        assertEquals(0, cancelledAttempts)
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
