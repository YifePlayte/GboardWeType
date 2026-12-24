package com.yifeplayte.gboardwetype.hook.utils.cloud

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CancellationException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Helpers for official WeType clipboard media:
 * - large text uses [WeChatPairing.CLIPBOARD_TYPE_TEXT_COS] with a COS URL;
 * - images use [WeChatPairing.CLIPBOARD_TYPE_IMAGE_COS] with a JSON payload
 *   `{version, path, md5, key}` and AES/CTR encrypted bytes when `key` is set.
 */
object ClipboardMedia {
    const val MAX_TEXT_BYTES = 1024 * 1024
    const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_REDIRECTS = 3

    data class ImageKind(val mime: String, val extension: String)
    data class EncryptedImage(val data: ByteArray, val md5: String, val keyBase64: String)

    private val random = SecureRandom()

    fun encryptImage(raw: ByteArray): EncryptedImage {
        val keyBytes = ByteArray(16).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            IvParameterSpec(keyBytes),
        )
        return EncryptedImage(
            data = cipher.doFinal(raw),
            md5 = md5Hex(raw),
            keyBase64 = Base64.getEncoder().encodeToString(keyBytes),
        )
    }

    fun decryptImage(data: ByteArray, keyBase64: String): ByteArray {
        if (keyBase64.isBlank()) return data
        val keyBytes = Base64.getDecoder().decode(keyBase64)
        require(keyBytes.size == 16 || keyBytes.size == 24 || keyBytes.size == 32) {
            "invalid clipboard image key"
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            IvParameterSpec(keyBytes.copyOf(16)),
        )
        return cipher.doFinal(data)
    }

    fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun mimeToExtension(mime: String?): String? = when (mime?.lowercase()?.substringBefore(';')?.trim()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/bmp", "image/x-ms-bmp" -> "bmp"
        "image/heic", "image/heif" -> "heic"
        "image/avif" -> "avif"
        else -> null
    }

    fun sniffImage(bytes: ByteArray): ImageKind? {
        fun startsWith(prefix: ByteArray): Boolean {
            if (bytes.size < prefix.size) return false
            for (i in prefix.indices) if (bytes[i] != prefix[i]) return false
            return true
        }
        if (startsWith(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))) {
            return ImageKind("image/jpeg", "jpg")
        }
        if (startsWith(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))) {
            return ImageKind("image/png", "png")
        }
        if (startsWith("GIF8".toByteArray(Charsets.US_ASCII))) {
            return ImageKind("image/gif", "gif")
        }
        if (bytes.size >= 12 &&
            String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) {
            return ImageKind("image/webp", "webp")
        }
        if (startsWith("BM".toByteArray(Charsets.US_ASCII))) {
            return ImageKind("image/bmp", "bmp")
        }
        if (bytes.size >= 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp") {
            val brand = String(bytes, 8, 4, Charsets.US_ASCII)
            if (brand in setOf("avif", "avis")) return ImageKind("image/avif", "avif")
            if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")) {
                return ImageKind("image/heic", "heic")
            }
        }
        return null
    }

    private fun requireHttps(url: String) {
        val parsed = URL(url)
        require(parsed.protocol.equals("https", ignoreCase = true)) {
            "only https clipboard URLs are allowed"
        }
        val host = parsed.host?.lowercase().orEmpty()
        require(host == "myqcloud.com" || host.endsWith(".myqcloud.com")) {
            "unexpected clipboard host: $host"
        }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException("clipboard transfer cancelled")
    }

    fun put(url: String, data: ByteArray, cancelled: () -> Boolean = { false }) {
        var currentUrl = url
        var redirects = 0
        while (true) {
            checkCancelled(cancelled)
            requireHttps(currentUrl)
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.requestMethod = "PUT"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.setFixedLengthStreamingMode(data.size)
                conn.outputStream.use { output ->
                    var offset = 0
                    while (offset < data.size) {
                        checkCancelled(cancelled)
                        val n = minOf(16 * 1024, data.size - offset)
                        output.write(data, offset, n)
                        offset += n
                    }
                }
                checkCancelled(cancelled)
                val code = conn.responseCode
                if (code == 307 || code == 308) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("COS upload redirect without Location")
                    if (++redirects > MAX_REDIRECTS) throw IOException("COS upload too many redirects")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) throw IOException("COS upload HTTP $code")
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    fun get(
        url: String,
        maxBytes: Int,
        cancelled: () -> Boolean = { false },
    ): ByteArray {
        var currentUrl = url
        var redirects = 0
        while (true) {
            checkCancelled(cancelled)
            requireHttps(currentUrl)
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.requestMethod = "GET"
                checkCancelled(cancelled)
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("COS download redirect without Location")
                    if (++redirects > MAX_REDIRECTS) throw IOException("COS download too many redirects")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) throw IOException("COS download HTTP $code")
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                conn.inputStream.use { input ->
                    while (true) {
                        checkCancelled(cancelled)
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > maxBytes) throw IOException("COS download too large")
                        out.write(buffer, 0, n)
                    }
                }
                return out.toByteArray()
            } finally {
                conn.disconnect()
            }
        }
    }
}
