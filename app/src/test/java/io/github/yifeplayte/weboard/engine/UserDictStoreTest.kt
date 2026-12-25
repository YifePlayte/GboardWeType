package io.github.yifeplayte.weboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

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
}
