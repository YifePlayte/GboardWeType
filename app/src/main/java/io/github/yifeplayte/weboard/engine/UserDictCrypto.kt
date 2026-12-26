package io.github.yifeplayte.weboard.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Read-only support for the encrypted user-dictionary LevelDB introduced in
 * WeType 4.0.5 (`work/userdict/user_kv_encrypted_v1/`).
 *
 * `wxime_db.enc` wraps a 32-byte master secret with a built-in provider key;
 * HKDF-SHA256 derives the per-file metadata/data keys from that secret and the
 * 32-byte salt in every `WXKVENC1` header. Files are a sequence of `FRM1`
 * frames authenticated with HMAC-SHA256 and encrypted with AES-256-GCM.
 */
internal object UserDictCrypto {
    private const val ENCRYPTED_MAGIC = "WXKVENC1"
    private const val KEY_BLOB_MAGIC = "WXKVBK01"
    private const val DATA_INFO = "wxime/kv/env/v1/data"
    private const val METADATA_INFO = "wxime/kv/env/v1/metadata"
    private const val OUTER_KEY_INFO = "wxime-user-db-metadata-v1"

    // BuiltinUserDbKeyProvider's AES-256-GCM wrapping key in libwxhld.so (4.0.5).
    private val BUILTIN_KEY = hex("90bd33592fe3d6a99bea9780dc0d4d3bd78a734b273cf8ab9df0c0b4faa5b6d9")

    data class KeyMaterial(val keyId: ByteArray, val secret: ByteArray)

    fun loadKey(dbDir: File): KeyMaterial? {
        val file = File(dbDir, "wxime_db.enc")
        if (!file.isFile || file.length() > 1L shl 20) return null
        return runCatching { parseKeyMaterial(file.readBytes()) }.getOrNull()
    }

    fun decryptFile(bytes: ByteArray, key: KeyMaterial): ByteArray? =
        runCatching { decryptEncryptedFile(bytes, key) }.getOrNull()

    private fun parseKeyMaterial(data: ByteArray): KeyMaterial? {
        if (data.size < 56) return null
        val magic = String(data, 0, 8, StandardCharsets.UTF_8)
        val extra = when (magic) {
            "WXKVKEY3" -> 2
            "WXKVKEY2" -> 1
            "WXKVKEY1" -> 0
            else -> return null
        }
        if (data.size < 28 + extra + 28) return null
        val keyId = data.copyOfRange(8, 24)
        val blobLength = leInt(data, 24)
        if (blobLength !in 72..0x1000) return null
        val blobStart = 28 + extra
        val blobEnd = blobStart + blobLength
        if (blobEnd + 28 != data.size) return null

        val blob = data.copyOfRange(blobStart, blobEnd)
        if (blob.size != 72 || !startsWith(blob, KEY_BLOB_MAGIC.toByteArray(StandardCharsets.UTF_8))) return null
        if (blob[8] != 1.toByte() || blob[9] != 0.toByte() || blob[10] != 0.toByte() || blob[11] != 0.toByte()) {
            return null
        }
        val innerIv = blob.copyOfRange(12, 24)
        val innerCiphertext = blob.copyOfRange(24, 56)
        val innerTag = blob.copyOfRange(56, 72)
        val innerAad = blob.copyOfRange(0, 12) + keyId
        val secret = aesGcmDecrypt(BUILTIN_KEY, innerIv, innerCiphertext, innerTag, innerAad) ?: return null
        if (secret.size != 32) return null

        // Validate the outer authentication tag over header + wrapped key.
        val outerKey = hkdfSha256(secret, keyId, OUTER_KEY_INFO.toByteArray(StandardCharsets.UTF_8), 32)
        val outerIv = data.copyOfRange(blobEnd, blobEnd + 12)
        val outerTag = data.copyOfRange(blobEnd + 12, blobEnd + 28)
        val outerAad = data.copyOfRange(0, blobEnd)
        if (aesGcmDecrypt(outerKey, outerIv, ByteArray(0), outerTag, outerAad) == null) return null
        return KeyMaterial(keyId, secret)
    }

    private fun decryptEncryptedFile(data: ByteArray, key: KeyMaterial): ByteArray? {
        if (data.size < 96 || !startsWith(data, ENCRYPTED_MAGIC.toByteArray(StandardCharsets.UTF_8))) return null
        if (leInt(data, 8) != 1 || leInt(data, 12) != 0x10000) return null
        if (!contentEquals(data, 16, key.keyId)) return null

        val header = data.copyOfRange(0, 64)
        val salt = data.copyOfRange(32, 64)
        val metadataKey = hkdfSha256(
            key.secret,
            salt,
            METADATA_INFO.toByteArray(StandardCharsets.UTF_8) + key.keyId,
            32,
        )
        val dataKey = hkdfSha256(
            key.secret,
            salt,
            DATA_INFO.toByteArray(StandardCharsets.UTF_8) + key.keyId,
            32,
        )
        val headerMac = hmacSha256(
            metadataKey,
            "header-v1".toByteArray(StandardCharsets.UTF_8) + header,
        )
        if (!contentEquals(data, 64, headerMac)) return null

        val out = ByteArrayOutputStream()
        var position = 96
        while (position < data.size) {
            if (data.size - position < 68) return null
            val meta = data.copyOfRange(position, position + 36)
            if (!startsWith(meta, "FRM1".toByteArray(StandardCharsets.UTF_8))) return null
            val frameMac = hmacSha256(
                metadataKey,
                "frame-v1".toByteArray(StandardCharsets.UTF_8) + header + meta,
            )
            if (!contentEquals(data, position + 36, frameMac)) return null

            val plainLength = leInt(meta, 20).toLong() and 0xFFFFFFFFL
            if (plainLength > 64L * 1024L * 1024L) return null
            val cipherStart = position + 68
            val cipherEnd = cipherStart.toLong() + plainLength
            val frameEnd = cipherEnd + 16
            if (frameEnd > data.size) return null
            val ciphertext = data.copyOfRange(cipherStart, cipherEnd.toInt())
            val tag = data.copyOfRange(cipherEnd.toInt(), frameEnd.toInt())
            val plain = aesGcmDecrypt(
                dataKey,
                meta.copyOfRange(24, 36),
                ciphertext,
                tag,
                header + meta,
            ) ?: return null
            out.write(plain)
            position = frameEnd.toInt()
        }
        if (position != data.size) return null
        return out.toByteArray()
    }

    private fun aesGcmDecrypt(
        key: ByteArray,
        iv: ByteArray,
        ciphertext: ByteArray,
        tag: ByteArray,
        aad: ByteArray,
    ): ByteArray? = runCatching {
        require(key.size == 32 && iv.size == 12 && tag.size == 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        cipher.doFinal(ciphertext + tag)
    }.getOrNull()

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(actualSalt, ikm)
        val out = ByteArrayOutputStream()
        var previous = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            out.write(previous)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) {
            if (data[i] != prefix[i]) return false
        }
        return true
    }

    private fun contentEquals(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (offset < 0 || offset + expected.size > data.size) return false
        for (i in expected.indices) {
            if (data[offset + i] != expected[i]) return false
        }
        return true
    }

    private fun leInt(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { i ->
            value.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
}
