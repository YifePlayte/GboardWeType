package io.github.yifeplayte.weboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class UserDictStoreTest {
    @Test
    fun readsLearnedWordsAndSyncInfo() {
        val work = Files.createTempDirectory("userdict").toFile()
        try {
            val db = File(work, "userdict/5/1000").apply { mkdirs() }
            val word = "微信输入法"
            val value = record(word, timestamp = 1_700_000_123L)
            val sync = syncInfo(
                localMsgId = 11,
                cloudMsgId = 22,
                groupId = 1234567,
                funcSwitch = 47,
                pushAt = 1_700_000_000_000L,
                pullAt = 1_700_000_100_000L,
            )
            val batch = writeBatch(
                sequence = 10,
                puts = listOf(
                    "!v2u!weixin".toByteArray() to value,
                    "!dcsc!CurrentInfoV3".toByteArray() to sync,
                ),
            )
            File(db, "000001.log").writeBytes(logRecord(batch))

            val snapshot = UserDictStore.read(work)!!
            assertEquals(1, snapshot.total)
            assertEquals(1, snapshot.words.size)
            with(snapshot.words[0]) {
                assertEquals(word, this.word)
                assertEquals("weixin", pinyin)
                assertEquals(1_700_000_123L, timestamp)
            }
            val info = snapshot.syncInfo!!
            assertEquals(11L, info.localMsgId)
            assertEquals(22L, info.cloudMsgId)
            assertEquals(1234567L, info.groupId)
            assertEquals(47L, info.funcSwitch)
            assertEquals(1_700_000_000_000L, info.lastPushOkTime)
            assertEquals(1_700_000_100_000L, info.lastPullOkTime)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun deletedWordWinsOverEarlierPut() {
        val work = Files.createTempDirectory("userdict").toFile()
        try {
            val db = File(work, "userdict/5/1000").apply { mkdirs() }
            val key = "!v2u!nihao".toByteArray()
            File(db, "a.log").writeBytes(
                logRecord(writeBatch(1, puts = listOf(key to record("你好", 1_700_000_000L)))),
            )
            File(db, "b.log").writeBytes(
                logRecord(writeBatch(2, deletes = listOf(key))),
            )
            val snapshot = UserDictStore.read(work)!!
            assertEquals(0, snapshot.total)
            assertTrue(snapshot.words.isEmpty())
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun truncatedLogTailStillReadsCommittedRecords() {
        val work = Files.createTempDirectory("userdict").toFile()
        try {
            val db = File(work, "userdict/5/1000").apply { mkdirs() }
            val key = "!v2u!ceshi".toByteArray()
            val record = logRecord(
                writeBatch(1, puts = listOf(key to record("测试", 1_700_000_200L))),
            )
            // Simulate an engine append that was interrupted mid-header.
            File(db, "000001.log").writeBytes(record + byteArrayOf(0x12, 0x34, 0x56))
            val snapshot = UserDictStore.read(work)!!
            assertEquals(1, snapshot.total)
            assertEquals("测试", snapshot.words.single().word)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun readsEncryptedLearnedWordsAndSyncInfo() {
        val work = Files.createTempDirectory("userdict-encrypted").toFile()
        try {
            val db = File(work, "userdict/user_kv_encrypted_v1/words/import_test").apply { mkdirs() }
            val words = File(work, "userdict/user_kv_encrypted_v1/words").apply { mkdirs() }
            File(words, "active.conf").writeText("import_test\n")
            val keyId = ByteArray(16) { (0x10 + it).toByte() }
            val secret = ByteArray(32) { (0x40 + it).toByte() }
            File(db, "wxime_db.enc").writeBytes(encryptedKeyFile(keyId, secret))
            val sync = syncInfo(
                localMsgId = 979,
                cloudMsgId = 524,
                groupId = 4158390,
                funcSwitch = 47,
                pushAt = 1_798_264_063_287L,
                pullAt = 1_798_265_781_992L,
            )
            val batch = writeBatch(
                sequence = 31528,
                puts = listOf(
                    "!v2u!mo,xing".toByteArray() to record("模范", 1_798_264_064_000L),
                    "!dcsc!CurrentInfoV3".toByteArray() to sync,
                ),
            )
            File(db, "000001.log").writeBytes(
                encryptedFile(keyId, secret, logRecord(batch)),
            )
            val unused = File(work, "userdict/user_kv_encrypted_v1/words/import_other").apply { mkdirs() }
            File(unused, "active.conf").writeText("")

            val snapshot = UserDictStore.read(work)!!
            assertEquals(1, snapshot.total)
            assertEquals("模范", snapshot.words.single().word)
            assertEquals("mo,xing", snapshot.words.single().pinyin)
            val info = snapshot.syncInfo!!
            assertEquals(979L, info.localMsgId)
            assertEquals(524L, info.cloudMsgId)
            assertEquals(4158390L, info.groupId)
            assertEquals(47L, info.funcSwitch)
            assertEquals(1_798_264_063_287L, info.lastPushOkTime)
            assertEquals(1_798_265_781_992L, info.lastPullOkTime)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun encryptedDatabaseWithMissingKeyIsUnavailable() {
        val work = Files.createTempDirectory("userdict-encrypted-nokey").toFile()
        try {
            val db = File(work, "userdict/user_kv_encrypted_v1/words/import_test").apply { mkdirs() }
            File(db, "000001.log").writeBytes(byteArrayOf(1, 2, 3))
            assertNull(UserDictStore.read(work))
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun missingDatabaseReturnsNull() {
        val work = Files.createTempDirectory("userdict").toFile()
        try {
            assertNull(UserDictStore.read(work))
            assertFalse(File(work, "userdict").exists())
        } finally {
            work.deleteRecursively()
        }
    }

    private fun record(word: String, timestamp: Long): ByteArray {
        val bytes = word.toByteArray(Charsets.UTF_8)
        val header = ByteArray(51)
        header[1] = (bytes.size and 0xFF).toByte()
        header[2] = ((bytes.size ushr 8) and 0xFF).toByte()
        writeIntLE(header, 7, timestamp.toInt())
        return header + bytes
    }

    private fun syncInfo(
        localMsgId: Long,
        cloudMsgId: Long,
        groupId: Long,
        funcSwitch: Long,
        pushAt: Long,
        pullAt: Long,
    ): ByteArray {
        val out = ByteArray(56)
        writeLongLE(out, 8, localMsgId)
        writeLongLE(out, 16, cloudMsgId)
        writeLongLE(out, 24, groupId)
        writeLongLE(out, 32, funcSwitch)
        writeLongLE(out, 40, pushAt)
        writeLongLE(out, 48, pullAt)
        return out
    }

    private fun writeBatch(
        sequence: Long,
        puts: List<Pair<ByteArray, ByteArray>> = emptyList(),
        deletes: List<ByteArray> = emptyList(),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(longLE(sequence))
        out.write(intLE(puts.size + deletes.size))
        for ((key, value) in puts) {
            out.write(1)
            out.write(varint(key.size.toLong()))
            out.write(key)
            out.write(varint(value.size.toLong()))
            out.write(value)
        }
        for (key in deletes) {
            out.write(0)
            out.write(varint(key.size.toLong()))
            out.write(key)
        }
        return out.toByteArray()
    }

    private fun logRecord(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ByteArray(4)) // crc is not checked by the reader
        val length = payload.size
        out.write(length and 0xFF)
        out.write((length ushr 8) and 0xFF)
        out.write(1) // FULL
        out.write(payload)
        return out.toByteArray()
    }

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var current = value
        while (current >= 0x80) {
            out.write(((current and 0x7F) or 0x80).toInt())
            current = current ushr 7
        }
        out.write(current.toInt())
        return out.toByteArray()
    }

    private fun intLE(value: Int): ByteArray = ByteArray(4) { i ->
        ((value ushr (i * 8)) and 0xFF).toByte()
    }

    private fun longLE(value: Long): ByteArray = ByteArray(8) { i ->
        ((value ushr (i * 8)) and 0xFF).toByte()
    }

    private fun writeIntLE(out: ByteArray, offset: Int, value: Int) {
        for (i in 0 until 4) out[offset + i] = ((value ushr (i * 8)) and 0xFF).toByte()
    }

    private fun writeLongLE(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) out[offset + i] = ((value ushr (i * 8)) and 0xFF).toByte()
    }
    private fun encryptedKeyFile(keyId: ByteArray, secret: ByteArray): ByteArray {
        val builtinKey = hex("90bd33592fe3d6a99bea9780dc0d4d3bd78a734b273cf8ab9df0c0b4faa5b6d9")
        val blobHead = "WXKVBK01".toByteArray(StandardCharsets.UTF_8) + byteArrayOf(1, 0, 0, 0)
        val innerIv = ByteArray(12) { (0x20 + it).toByte() }
        val inner = aesGcmEncrypt(builtinKey, innerIv, secret, blobHead + keyId)
        val blob = blobHead + innerIv + inner
        val header = "WXKVKEY3".toByteArray(StandardCharsets.UTF_8) + keyId + intLE(72) +
            byteArrayOf(2, 1) + blob
        val outerKey = hkdfSha256(secret, keyId, "wxime-user-db-metadata-v1".toByteArray())
        val outerIv = ByteArray(12) { (0x60 + it).toByte() }
        val outerTag = aesGcmEncrypt(outerKey, outerIv, ByteArray(0), header).copyOfRange(0, 16)
        return header + outerIv + outerTag
    }

    private fun encryptedFile(keyId: ByteArray, secret: ByteArray, plain: ByteArray): ByteArray {
        val salt = ByteArray(32) { (0x80 + it).toByte() }
        val header64 = "WXKVENC1".toByteArray(StandardCharsets.UTF_8) +
            intLE(1) + intLE(0x10000) + keyId + salt
        val metadataKey = hkdfSha256(
            secret,
            salt,
            "wxime/kv/env/v1/metadata".toByteArray(StandardCharsets.UTF_8) + keyId,
        )
        val dataKey = hkdfSha256(
            secret,
            salt,
            "wxime/kv/env/v1/data".toByteArray(StandardCharsets.UTF_8) + keyId,
        )
        val headerMac = hmacSha256(metadataKey, "header-v1".toByteArray() + header64)
        val meta = "FRM1".toByteArray(StandardCharsets.UTF_8) + longLE(0) + longLE(0) +
            intLE(plain.size) + ByteArray(12) { (0xa0 + it).toByte() }
        val frameMac = hmacSha256(metadataKey, "frame-v1".toByteArray() + header64 + meta)
        val frameBody = aesGcmEncrypt(dataKey, meta.copyOfRange(24, 36), plain, header64 + meta)
        return header64 + headerMac + meta + frameMac + frameBody
    }

    private fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        return hmacSha256(prk, info + byteArrayOf(1))
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { i ->
            value.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

}
