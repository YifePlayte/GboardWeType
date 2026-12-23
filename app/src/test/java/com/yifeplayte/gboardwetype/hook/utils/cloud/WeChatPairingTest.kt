package com.yifeplayte.gboardwetype.hook.utils.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WeChatPairingTest {
    @Test
    fun parsesClipboardPush() {
        val message = concat(
            varintField(1, 42),
            varintField(2, 1),
            bytesField(3, "ignored".toByteArray()),
            varintField(4, 1_700_000_000L),
            varintField(5, 60),
            bytesField(6, "你好".toByteArray()),
            varintField(7, 999),
            bytesField(8, byteArrayOf(1, 2, 3)),
            bytesField(9, "trace-1".toByteArray()),
        )
        val payload = concat(
            varintField(1, 1234567),
            bytesField(2, message),
        )
        val push = WeChatPairing.parsePushClipboard(payload)!!
        assertEquals(1234567L, push.groupId)
        with(push.message) {
            assertEquals(42L, version)
            assertEquals(1, type)
            assertEquals("ignored", data)
            assertArrayEquals("你好".toByteArray(), binaryData)
            assertArrayEquals(byteArrayOf(1, 2, 3), extraInfo)
            assertEquals(999L, fromUin)
            assertEquals(1_700_000_000L, expireAt)
            assertEquals(60L, expiration)
            assertEquals("trace-1", traceId)
        }
    }

    @Test
    fun parsesGroupFuncSwitchPush() {
        val payload = concat(varintField(1, 1234567), varintField(2, 47))
        val push = WeChatPairing.parsePushGroupFuncSwitch(payload)!!
        assertEquals(1234567L, push.groupId)
        assertEquals(47L, push.funcSwitch)
    }

    @Test
    fun emptyGroupUsesFallbackMessage() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            WeChatPairing.sendClipboardText("{}", "test", 0L, "hi")
        }
        assertEquals("Device group is empty", error.message)
    }

    @Test
    fun malformedPushPayloadReturnsNull() {
        assertNull(WeChatPairing.parsePushClipboard(ByteArray(0)))
        assertNull(WeChatPairing.parsePushClipboard(byteArrayOf(0x08, 0x01)))
        assertNull(WeChatPairing.parsePushGroupFuncSwitch(ByteArray(0)))
        assertEquals(402, WeChatPairing.PROTOCOL)
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    private fun varintField(field: Int, value: Long): ByteArray =
        concat(varint((field shl 3).toLong()), varint(value))

    private fun bytesField(field: Int, value: ByteArray): ByteArray =
        concat(varint(((field shl 3) or 2).toLong()), varint(value.size.toLong()), value)

    private fun varint(value: Long): ByteArray {
        val out = ArrayList<Byte>()
        var current = value
        while (current >= 0x80) {
            out.add(((current and 0x7F) or 0x80).toByte())
            current = current ushr 7
        }
        out.add(current.toByte())
        return out.toByteArray()
    }
}
